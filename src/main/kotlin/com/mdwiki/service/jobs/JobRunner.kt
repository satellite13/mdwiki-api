package com.mdwiki.service.jobs

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.mdwiki.config.JobsRunnerConfig
import com.mdwiki.model.JobStatus
import com.mdwiki.repository.JobClaimRepository
import com.mdwiki.service.JobService
import jakarta.annotation.PreDestroy
import org.slf4j.LoggerFactory
import org.springframework.boot.context.event.ApplicationReadyEvent
import org.springframework.context.event.EventListener
import org.springframework.stereotype.Component
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionSynchronizationManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.Duration
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Runner durable-jobs: пул воркеров-поллеров разбирает очередь через
 * [JobClaimRepository.claimNext] (`FOR UPDATE SKIP LOCKED`, взаимоисключение по типу —
 * NOT EXISTS + advisory-лок) и dispatch'ит handler'ы ([JobHandler] — Spring-бины).
 *
 * Транзакционный контракт (ревью Этапа 1):
 * - claim + markRunning — одна короткая tx ([TransactionTemplate] REQUIRES_NEW, по образцу
 *   DeferredPageIndexer.processOne); markRunning после claim'а на живом lease возвращает
 *   `false` — штатный no-op, claim уже поставил RUNNING с новым lease;
 * - хелперы [JobService] вызываются строго ВНЕ внешней транзакции (одна короткая tx на шаг);
 *   guard [processOne] падает [IllegalStateException], если на входе активна транзакция;
 * - единственная точка инкремента attempt — claimNext; его RETURNING — fencing-токен,
 *   который воркер передаёт во все записи через [JobHandle];
 * - recovery на старте ([recovery]): RUNNING с истёкшим lease → cancel_requested → CANCELLED,
 *   attempt > maxAttempts → FAILED `exceeded max attempts`, остальные → QUEUED без инкремента.
 *
 * Отключение: lease задач, застрявших в RUNNING на момент shutdown, не продлевается —
 * следующий старт завершит их recovery'ем (checkpoint не нужен).
 */
@Component
class JobRunner(
    private val claims: JobClaimRepository,
    private val service: JobService,
    handlerBeans: List<JobHandler>,
    private val config: JobsRunnerConfig,
    private val mapper: ObjectMapper,
    transactionManager: PlatformTransactionManager
) {
    private val log = LoggerFactory.getLogger(JobRunner::class.java)
    private val transactionTemplate = TransactionTemplate(transactionManager).apply {
        propagationBehavior = TransactionDefinition.PROPAGATION_REQUIRES_NEW
    }

    /** Реестр по имени типа; отсутствие handler'а → pre-flight FAILED 'no handler' (finish из RUNNING). */
    private val handlers: Map<String, JobHandler> = buildMap {
        for (handler in handlerBeans) {
            val previous = put(handler.type.name, handler)
            check(previous == null) { "Duplicate JobHandler for type ${handler.type}: ${previous?.javaClass} and ${handler::class.java}" }
        }
    }

    private val threadCounter = AtomicInteger()
    private val executor = Executors.newFixedThreadPool(config.runnerThreads) { task ->
        Thread(task, "jobs-runner-${threadCounter.incrementAndGet()}").apply { isDaemon = true }
    }
    /** Воркеры, исполняющие handler в данный момент (для [awaitIdle]). */
    private val busy = AtomicInteger()
    private val started = AtomicBoolean(false)
    @Volatile private var shuttingDown = false

    @EventListener(ApplicationReadyEvent::class)
    fun onApplicationReady() {
        if (config.startupEnabled && !shuttingDown) start()
    }

    /** Recovery + запуск поллеров; идемпотентно (повторный вызов — no-op), доступен тестам. */
    fun start() {
        if (shuttingDown || !started.compareAndSet(false, true)) return
        recovery()
        repeat(config.runnerThreads) { executor.execute(::pollLoop) }
    }

    /**
     * Startup-recovery: RUNNING с истёкшим lease в QUEUED/терминальные статусы (без инкремента
     * attempt); возвращает число обработанных строк. Доступен тестам напрямую.
     */
    fun recovery(): Int = claims.requeueExpired(config.maxAttempts).also {
        if (it > 0) log.info("Job recovery reprocessed {} expired RUNNING jobs", it)
    }

    /**
     * Обрабатывает все доступные задачи синхронно на вызывающем потоке — тест-хелпер и ручной
     * прогон очереди (по образцу DeferredPageIndexer.processDueNow).
     */
    fun processDueNow() {
        while (!shuttingDown && processOne()) {
            // drain доступных задач
        }
    }

    /** Claim + dispatch одной задачи; `false`, если очередь пуста (или закрыта взаимоисключением). */
    fun processOne(): Boolean {
        // Guard ревью: handler-хелперы обязаны работать вне внешней транзакции (одна короткая tx
        // на шаг, иначе heartbeat'ы не коммитятся и lease не отличает живого воркера от zombie).
        // Падаем до claim'а: fail fast без захвата задачи.
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw IllegalStateException(
                "JobRunner must be called outside an active transaction — helpers run one short tx per step"
            )
        }
        val claimed = transactionTemplate.execute {
            val job = claims.claimNext(leaseSeconds = config.leaseSeconds, maxAttempts = config.maxAttempts)
            if (job != null) {
                // markRunning — первый шаг в той же короткой tx, что и claim; claim уже перевёл
                // строку в RUNNING с живым lease, поэтому повторный вызов вернёт false — не ошибка.
                service.markRunning(job.id, leaseSeconds = config.leaseSeconds)
            }
            job
        } ?: return false
        busy.incrementAndGet()
        try {
            dispatch(claimed)
        } finally {
            busy.decrementAndGet()
        }
        return true
    }

    /** Ждёт, пока ни один воркер не исполняет handler (dispatch в полёте). */
    fun awaitIdle(timeout: Duration): Boolean {
        val deadline = System.nanoTime() + timeout.toNanos()
        while (System.nanoTime() < deadline) {
            if (busy.get() == 0) return true
            try {
                Thread.sleep(10)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return busy.get() == 0
            }
        }
        return busy.get() == 0
    }

    @PreDestroy
    fun shutdown() {
        shuttingDown = true
        started.set(false)
        executor.shutdown()
        if (!executor.awaitTermination(10, TimeUnit.SECONDS)) {
            executor.shutdownNow()
        }
    }

    // ---- workers ----

    private fun pollLoop() {
        while (!shuttingDown) {
            try {
                while (!shuttingDown && processOne()) {
                    // последовательный drain доступных задач
                }
                if (shuttingDown) break
                Thread.sleep(config.pollIntervalMs)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return
            } catch (error: Throwable) {
                // Throwable, а не Exception: Error из handler'а (OOM, NoClassDefFoundError,
                // AssertionError) не должен молча убивать поток воркера — иначе fixed pool
                // деградирует 2→1→0, а очередь перестаёт разбираться.
                log.error("JobRunner poll cycle failed; next attempt in {} ms", config.pollIntervalMs, error)
                try {
                    Thread.sleep(config.pollIntervalMs)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return
                }
            }
        }
    }

    private fun dispatch(claimed: JobClaimRepository.ClaimedJob) {
        val handler = handlers[claimed.type]
        if (handler == null) {
            // Pre-flight: finish из RUNNING разрешает FAILED (как из QUEUED — см. JobClaimRepository.finish).
            finishSafely(claimed, JobStatus.FAILED, result = null, error = "no handler for job type ${claimed.type}")
            return
        }
        try {
            // construction внутри try: ошибка парсинга params (битый JSON) — это FAILED задачи,
            // а не крэш поллера из error-цикла
            val handle = JobHandle(
                jobId = claimed.id,
                attempt = claimed.attempt,
                ownerUsername = claimed.ownerUsername,
                params = mapper.readTree(claimed.paramsJson),
                cursor = claimed.cursor,
                service = service
            )
            handler.run(handle)
            // Чекпоинты handler'а (план импорта и т.п.) из params снимаются terminal-переходом
            val checkpointParamKeys = handler.checkpointParamKeys
            if (handle.cancelObserved) {
                val (done, total) = handle.reportedProgress
                val cancelResult = mapper.createObjectNode()
                // putObject/put возвращают ребёнка — собираем корень явно, иначе wrapper теряется
                cancelResult.putObject("cancelledAt").put("done", done).put("total", total)
                finishSafely(
                    claimed, JobStatus.CANCELLED,
                    result = cancelResult,
                    error = null,
                    stripParamKeys = checkpointParamKeys
                )
            } else {
                finishSafely(claimed, JobStatus.SUCCEEDED, result = handle.result, error = null, stripParamKeys = checkpointParamKeys)
            }
        } catch (error: Exception) {
            log.error("Job {} attempt {} handler failed", claimed.id, claimed.attempt, error)
            // per_item_errors уже записаны handler'ом до падения; retry не автоматический.
            finishSafely(
                claimed, JobStatus.FAILED, result = null, error = error.message ?: error.javaClass.simpleName,
                stripParamKeys = handler.checkpointParamKeys
            )
        }
    }

    /** Fencing-finish: `false` (устаревший attempt) — штатный путь zombie-воркера, одноразовый WARN. */
    private fun finishSafely(
        claimed: JobClaimRepository.ClaimedJob,
        status: JobStatus,
        result: JsonNode?,
        error: String?,
        stripParamKeys: Set<String> = emptySet()
    ) {
        if (!service.finish(claimed.id, claimed.attempt, status, result = result, error = error, stripParamKeys = stripParamKeys)) {
            log.warn(
                "Job {} attempt {}: finish as {} refused — superseded by another worker",
                claimed.id, claimed.attempt, status
            )
        }
    }
}
