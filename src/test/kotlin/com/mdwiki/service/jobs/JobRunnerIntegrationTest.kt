package com.mdwiki.service.jobs

import com.fasterxml.jackson.databind.ObjectMapper
import com.mdwiki.config.JobsRunnerConfig
import com.mdwiki.model.JobStatus
import com.mdwiki.model.JobType
import com.mdwiki.repository.JobClaimRepository
import com.mdwiki.repository.JobRepository
import com.mdwiki.service.JobService
import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.sql.Timestamp
import java.time.Duration
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * JobRunner против реальной БД (по образцу PageIndexQueueIntegrationTest).
 *
 * Контекстный runner не стартует (глобально в тестах `MDWIKI_JOBS_STARTUP_ENABLED=false`),
 * иначе boot-drain общего контекста разбирал бы очереди чужих тестов. Каждый тест получает
 * выделенный экземпляр раннера с фоновыми поллерами, засыпающими на час: claim'ы управляются
 * детерминированно через [JobRunner.processDueNow]/[JobRunner.processOne]/[JobRunner.recovery],
 * а ApplicationReadyEvent-путь (recovery + пул) проверяется отдельным тестом с быстрым poll.
 */
@SpringBootTest
class JobRunnerIntegrationTest {
    @Autowired lateinit var claims: JobClaimRepository
    @Autowired lateinit var service: JobService
    @Autowired lateinit var jobs: JobRepository
    @Autowired lateinit var jdbc: JdbcTemplate
    @Autowired lateinit var mapper: ObjectMapper
    @Autowired lateinit var transactionManager: PlatformTransactionManager

    /**
     * Тестовый handler: поведение задаётся per-job из теста (единый JobType.REINDEX_ALL в enum).
     * НЕ бин контекста: контекстный [JobRunner] уже собрал [ReindexAllJobHandler] — второй handler
     * типа REINDEX_ALL уронил бы старт контекста дубликатом (check в реестре раннера).
     */
    private lateinit var testHandler: TestJobHandler

    /** Тестовый handler: поведение задаётся per-job из теста (единый JobType.REINDEX_ALL в enum). */
    class TestJobHandler : JobHandler {
        override val type: JobType = JobType.REINDEX_ALL
        private val behaviors = ConcurrentHashMap<UUID, (JobHandle) -> Unit>()

        fun register(jobId: UUID, behavior: (JobHandle) -> Unit) {
            behaviors[jobId] = behavior
        }

        fun reset() = behaviors.clear()

        override fun run(handle: JobHandle) {
            // фоновый поллер может claim'ить между create() и register() — ждём поведение недолго
            val behavior = awaitBehavior(handle.jobId)
                ?: throw IllegalStateException("no test behavior registered for job ${handle.jobId}")
            behavior(handle)
        }

        private fun awaitBehavior(jobId: UUID): ((JobHandle) -> Unit)? {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (System.nanoTime() < deadline) {
                behaviors.remove(jobId)?.let { return it }
                Thread.sleep(10)
            }
            return behaviors.remove(jobId)
        }
    }

    /** Выделенный раннер теста: claim'ы только по явному вызову, фоновые поллеры не просыпаются. */
    private lateinit var runner: JobRunner

    @BeforeEach
    fun cleanJobs() {
        jdbc.update("delete from jobs")
        testHandler = TestJobHandler()
        runner = JobRunner(claims, service, listOf(testHandler), JobsRunnerConfig(pollIntervalMs = 3_600_000), mapper, transactionManager)
    }

    @Test
    fun `lifecycle - runner claims queued job and records progress, cursor, result and attempt`() {
        val job = service.create(JobType.REINDEX_ALL, mapOf("iterations" to 3), "alice")
        testHandler.register(job.id!!) { handle ->
            val total = handle.params.path("iterations").asInt(1)
            repeat(total) { index ->
                val step = index + 1
                assertThat(handle.checkCancelled()).isFalse()
                handle.progress(step, total, "page-$step.md")
                handle.updateCursor("page-$step")
            }
            handle.result = mapper.createObjectNode().put("iterations", total)
        }

        runner.processDueNow()

        val done = jobs.findById(job.id!!).orElseThrow()
        assertThat(done.status).isEqualTo(JobStatus.SUCCEEDED)
        assertThat(done.attempt).isEqualTo(1)
        assertThat(done.startedAt).isNotNull()
        assertThat(done.finishedAt).isNotNull()
        assertThat(done.leaseUntil).isNull()
        assertThat(done.progressTotal).isEqualTo(3)
        assertThat(done.progressDone).isEqualTo(3)
        assertThat(done.currentItem).isEqualTo("page-3.md")
        assertThat(done.lastCursor).isEqualTo("page-3")
        assertThat(done.result?.path("iterations")?.asInt()).isEqualTo(3)
        assertThat(done.error).isNull()
    }

    @Test
    fun `cancel - handler observes checkCancelled and runner records CANCELLED with partial progress`() {
        val job = service.create(JobType.REINDEX_ALL, emptyMap(), "alice")
        testHandler.register(job.id!!) { handle ->
            for (step in 1..5) {
                // отмена приходит по ходу работы (кооперативная): флаг выставляется рядом с handler'ом
                if (step == 3) service.requestCancel(handle.jobId, "alice", isAdmin = false)
                handle.progress(step, 5, "item-$step")
                if (handle.checkCancelled()) break
            }
        }

        runner.processDueNow()

        val cancelled = jobs.findById(job.id!!).orElseThrow()
        assertThat(cancelled.status).isEqualTo(JobStatus.CANCELLED)
        assertThat(cancelled.cancelRequested).isTrue()
        assertThat(cancelled.startedAt).isNotNull()
        assertThat(cancelled.finishedAt).isNotNull()
        assertThat(cancelled.leaseUntil).isNull()
        assertThat(cancelled.progressDone).isEqualTo(3)
        assertThat(cancelled.progressTotal).isEqualTo(5)
        assertThat(cancelled.result?.path("cancelledAt")?.path("done")?.asInt()).isEqualTo(3)
        assertThat(cancelled.result?.path("cancelledAt")?.path("total")?.asInt()).isEqualTo(5)
    }

    @Test
    fun `crash-resume - recovery requeues expired RUNNING without attempt increment and rerun finishes as attempt 2`() {
        val job = service.create(JobType.REINDEX_ALL, mapOf("resume" to true), "alice")
        // «падение» воркера после первого claim: строка осталась RUNNING с истёкшим lease
        jdbc.update(
            "update jobs set status = 'RUNNING', attempt = 1, started_at = now(), lease_until = now() - interval '1 hour' where id = ?",
            job.id
        )

        assertThat(runner.recovery()).isEqualTo(1)

        val requeued = jobs.findById(job.id!!).orElseThrow()
        assertThat(requeued.status).isEqualTo(JobStatus.QUEUED)
        // recovery НЕ инкрементирует attempt — счётчик растёт только в claimNext
        assertThat(requeued.attempt).isEqualTo(1)
        assertThat(requeued.leaseUntil).isNull()

        testHandler.register(job.id!!) { handle ->
            assertThat(handle.attempt).isEqualTo(2)
            assertThat(handle.cursor).isNull()
            handle.progress(1, 1)
        }
        runner.processDueNow()

        val done = jobs.findById(job.id!!).orElseThrow()
        assertThat(done.status).isEqualTo(JobStatus.SUCCEEDED)
        assertThat(done.attempt).isEqualTo(2)
    }

    @Test
    fun `crash-resume - recovery fails a job whose attempt already exceeded max attempts`() {
        val job = service.create(JobType.REINDEX_ALL, emptyMap(), "alice")
        jdbc.update(
            "update jobs set status = 'RUNNING', attempt = 4, lease_until = now() - interval '1 hour' where id = ?",
            job.id
        )

        assertThat(runner.recovery()).isEqualTo(1)

        val failed = jobs.findById(job.id!!).orElseThrow()
        assertThat(failed.status).isEqualTo(JobStatus.FAILED)
        assertThat(failed.error).isEqualTo("exceeded max attempts")
        assertThat(failed.finishedAt).isNotNull()
        assertThat(failed.leaseUntil).isNull()
    }

    @Test
    fun `recovery cancels an expired RUNNING job with cancel_requested instead of rerunning it`() {
        val job = service.create(JobType.REINDEX_ALL, emptyMap(), "alice")
        jdbc.update(
            "update jobs set status = 'RUNNING', attempt = 1, progress_done = 2, progress_total = 7, " +
                "cancel_requested = true, lease_until = now() - interval '1 hour' where id = ?",
            job.id
        )

        runner.recovery()

        val cancelled = jobs.findById(job.id!!).orElseThrow()
        assertThat(cancelled.status).isEqualTo(JobStatus.CANCELLED)
        assertThat(cancelled.finishedAt).isNotNull()
        assertThat(cancelled.result?.path("cancelledAt")?.path("done")?.asInt()).isEqualTo(2)
        assertThat(cancelled.result?.path("cancelledAt")?.path("total")?.asInt()).isEqualTo(7)
        assertThat(cancelled.cancelRequested).isTrue()
    }

    @Test
    fun `mutual exclusion - second job of the same type is not claimed while the first is running`() {
        val first = service.create(JobType.REINDEX_ALL, emptyMap(), "alice")
        val second = service.create(JobType.REINDEX_ALL, emptyMap(), "alice")
        val latch = CountDownLatch(1)
        testHandler.register(first.id!!) { handle ->
            handle.progress(1, 2)
            latch.await(10, TimeUnit.SECONDS)
            handle.progress(2, 2)
        }
        testHandler.register(second.id!!) { handle -> handle.progress(1, 1) }

        val worker = thread(start = true) { runner.processDueNow() }
        try {
            await { statusOf(first.id!!) == JobStatus.RUNNING }
            // второй воркер (тестовый поток) не берёт second: NOT EXISTS — один RUNNING на type
            assertThat(runner.processOne()).isFalse()
            assertThat(statusOf(second.id!!)).isEqualTo(JobStatus.QUEUED)
            assertThat(jobs.findById(second.id!!).orElseThrow().attempt).isZero()
        } finally {
            latch.countDown()
        }
        await { statusOf(first.id!!) == JobStatus.SUCCEEDED }
        worker.join(TimeUnit.SECONDS.toMillis(5))

        // освободившийся тип снова claim'ится — drain воркера или ручной прогон доберёт second
        runner.processDueNow()
        assertThat(statusOf(second.id!!)).isEqualTo(JobStatus.SUCCEEDED)
    }

    @Test
    fun `pre-flight - claimed job of a type without a handler bean fails with no handler`() {
        val id = UUID.randomUUID()
        // тип вне enum JobType: сырая строка в varchar(64), JPA-чтение такой строки невозможно —
        // поэтому исход проверяем через jdbc
        jdbc.update("insert into jobs(id, type, owner_username) values (?, ?, ?)", id, "MYSTERY_TYPE", "alice")

        runner.processDueNow()

        val failed = jdbc.queryForMap("select status, error, finished_at, lease_until from jobs where id = ?", id)
        assertThat(failed["status"]).isEqualTo("FAILED")
        assertThat(failed["error"]).isEqualTo("no handler for job type MYSTERY_TYPE")
        assertThat(failed["finished_at"]).isNotNull()
        assertThat(failed["lease_until"]).isNull()
    }

    @Test
    fun `handler crash - runner finishes the job as FAILED and preserves reported progress and per-item errors`() {
        val job = service.create(JobType.REINDEX_ALL, emptyMap(), "alice")
        testHandler.register(job.id!!) { handle ->
            handle.progress(1, 3, "a.md")
            handle.appendError("a.md", "boom")
            throw IllegalStateException("handler exploded")
        }

        runner.processDueNow()

        val failed = jobs.findById(job.id!!).orElseThrow()
        assertThat(failed.status).isEqualTo(JobStatus.FAILED)
        assertThat(failed.error).isEqualTo("handler exploded")
        assertThat(failed.progressDone).isEqualTo(1)
        assertThat(failed.perItemErrors.first().path("item").asText()).isEqualTo("a.md")
        assertThat(failed.leaseUntil).isNull()
    }

    @Test
    fun `guard - handler dispatch inside an active transaction fails fast with IllegalStateException`() {
        val job = service.create(JobType.REINDEX_ALL, emptyMap(), "alice")

        assertThatThrownBy {
            TransactionTemplate(transactionManager).executeWithoutResult {
                runner.processOne()
            }
        }.isInstanceOf(IllegalStateException::class.java)

        // guard срабатывает до claim'а: задача осталась нетронутой
        val stored = jobs.findById(job.id!!).orElseThrow()
        assertThat(stored.status).isEqualTo(JobStatus.QUEUED)
        assertThat(stored.attempt).isZero()
        assertThat(stored.startedAt).isNull()
    }

    @Test
    fun `application-ready path - started runner polls the queue and finishes the job in background`() {
        val startedRunner = JobRunner(
            claims, service, listOf(testHandler),
            JobsRunnerConfig(pollIntervalMs = 100), mapper, transactionManager
        )
        try {
            startedRunner.onApplicationReady() // recovery + запуск пула поллеров (тот же путь, что у слушателя)
            assertThat(startedRunner.awaitIdle(Duration.ofSeconds(2))).isTrue()

            val job = service.create(JobType.REINDEX_ALL, emptyMap(), "alice")
            testHandler.register(job.id!!) { handle -> handle.progress(1, 1) }

            await { statusOf(job.id!!) == JobStatus.SUCCEEDED }
            val done = jobs.findById(job.id!!).orElseThrow()
            assertThat(done.attempt).isEqualTo(1)
            assertThat(done.result).isNull()
        } finally {
            startedRunner.shutdown()
        }
    }

    @Test
    fun `shutdown with an active RUNNING job leaves it untouched - lease is frozen and next start's recovery picks it up`() {
        val job = service.create(JobType.REINDEX_ALL, emptyMap(), "alice")
        testHandler.register(job.id!!) { handle ->
            handle.progress(1, 2)
            // «жёсткая» гибель воркера (Error): dispatch ловит только Exception, поэтому задача
            // не проваливается FAILED'ом, а остаётся RUNNING — как при shutdown/JVM-exit
            throw AssertionError("simulated hard worker death")
        }
        val startedRunner = JobRunner(
            claims, service, listOf(testHandler),
            JobsRunnerConfig(runnerThreads = 1, pollIntervalMs = 100), mapper, transactionManager
        )
        startedRunner.onApplicationReady()
        await { jdbc.queryForObject("select progress_done from jobs where id = ?", Int::class.java, job.id) == 1 }

        val frozenLease = jdbc.queryForObject("select lease_until from jobs where id = ?", Timestamp::class.java, job.id)
        startedRunner.shutdown()

        // shutdown не завершает активную задачу и не переписывает её состояние:
        // RUNNING остаётся, lease не продлевается — recovery подхватит на следующем старте
        assertThat(statusOf(job.id!!)).isEqualTo(JobStatus.RUNNING)
        assertThat(attemptOf(job.id!!)).isEqualTo(1)
        Thread.sleep(200) // пуллер за это время успел бы опросить очередь — записей по задаче больше нет
        assertThat(jdbc.queryForObject("select lease_until from jobs where id = ?", Timestamp::class.java, job.id))
            .isEqualTo(frozenLease)

        // следующий старт: recovery возвращает задачу в очередь, новый воркер добирает её как attempt 2
        val resumedRunner = JobRunner(
            claims, service, listOf(testHandler),
            JobsRunnerConfig(pollIntervalMs = 3_600_000), mapper, transactionManager
        )
        jdbc.update("update jobs set lease_until = now() - interval '1 hour' where id = ?", job.id)
        assertThat(resumedRunner.recovery()).isEqualTo(1)
        assertThat(statusOf(job.id!!)).isEqualTo(JobStatus.QUEUED)

        testHandler.register(job.id!!) { handle ->
            assertThat(handle.attempt).isEqualTo(2)
            handle.progress(1, 2)
        }
        resumedRunner.processDueNow()

        val resumed = jobs.findById(job.id!!).orElseThrow()
        assertThat(resumed.status).isEqualTo(JobStatus.SUCCEEDED)
        assertThat(resumed.attempt).isEqualTo(2)
    }

    @Test
    fun `fencing refusal warns once per handle - repeated stale writes with the same attempt stay silent`() {
        val job = service.create(JobType.REINDEX_ALL, emptyMap(), "alice")
        // первая попытка становится zombie: lease истёк, задача перехвачена новым воркером
        val zombie = claims.claimNext(leaseSeconds = 60, maxAttempts = 3)!!.attempt
        jdbc.update("update jobs set lease_until = now() - interval '1 hour' where id = ?", job.id)
        val live = claims.claimNext(leaseSeconds = 60, maxAttempts = 3)!!.attempt
        assertThat(live).isEqualTo(zombie + 1)

        val zombieHandle = JobHandle(job.id!!, zombie, ownerUsername = "alice", params = mapper.createObjectNode(), cursor = null, service = service)
        val liveHandle = JobHandle(job.id!!, live, ownerUsername = "alice", params = mapper.createObjectNode(), cursor = null, service = service)

        val logger = LoggerFactory.getLogger(JobHandle::class.java) as Logger
        val appender = ListAppender<ILoggingEvent>()
        // без start() AppenderBase.doAppend молча отбрасывает события
        appender.start()
        logger.addAppender(appender)
        try {
            assertThat(zombieHandle.progress(1, 1)).isFalse()
            assertThat(zombieHandle.updateCursor("zombie-cursor")).isFalse()
            assertThat(zombieHandle.appendError("z.md", "boom")).isFalse()
            // живой воркер пишет успешно — без WARN
            assertThat(liveHandle.progress(2, 2)).isTrue()
            assertThat(liveHandle.updateCursor("live-cursor")).isTrue()
        } finally {
            logger.detachAppender(appender)
        }

        val warns = appender.list.filter { it.level == Level.WARN }
        assertThat(warns).hasSize(1)
        assertThat(warns.single().formattedMessage).contains("helper write refused")
    }

    @Test
    fun `markRunning right after a real claim is a no-op returning false - claim already set RUNNING with a live lease`() {
        val job = service.create(JobType.REINDEX_ALL, emptyMap(), "alice")

        val claimed = claims.claimNext(leaseSeconds = 120, maxAttempts = 3)!!
        assertThat(claimed.id).isEqualTo(job.id)
        // runner вызывает markRunning как первый шаг claim-tx; claim уже поставил RUNNING
        // с живым lease, поэтому ветка QUEUED/RUNNING-expired не матчится — штатный false
        assertThat(service.markRunning(claimed.id, leaseSeconds = 120)).isFalse()

        val stored = jobs.findById(job.id!!).orElseThrow()
        assertThat(stored.status).isEqualTo(JobStatus.RUNNING)
        assertThat(stored.attempt).isEqualTo(1)
        assertThat(stored.startedAt).isNotNull() // started_at проставлен claim'ом (now() БД)
        // false-ветка ничего не записала: lease остался от claim'а
        val leaseLeft = jdbc.queryForObject(
            "select extract(epoch from (lease_until - now()))::double precision from jobs where id = ?",
            Double::class.java,
            job.id
        )
        assertThat(leaseLeft).isBetween(115.0, 120.5)
    }

    @Test
    fun `concurrent claimNext of one type claims at most one job - different types claim independently`() {
        // один type: два конкурентных claim'а → максимум один воркер получает задачу
        val first = service.create(JobType.REINDEX_ALL, emptyMap(), "alice")
        val second = service.create(JobType.REINDEX_ALL, emptyMap(), "alice")
        val (a, b) = claimConcurrently()
        val claimed = listOfNotNull(a, b).single()
        assertThat(claimed.attempt).isEqualTo(1)
        val notClaimedId = if (claimed.id == first.id!!) second.id!! else first.id!!
        val untouched = jdbc.queryForMap("select status, attempt from jobs where id = ?", notClaimedId)
        assertThat(untouched["status"]).isEqualTo("QUEUED")
        assertThat(untouched["attempt"]).isEqualTo(0)

        jdbc.update("delete from jobs")

        // разные type: advisory-локи по типу не пересекаются — оба воркера получают задачу
        val sameType = service.create(JobType.REINDEX_ALL, emptyMap(), "alice")
        val otherTypeId = UUID.randomUUID()
        jdbc.update(
            "insert into jobs(id, type, owner_username) values (?, ?, ?)",
            otherTypeId, "MYSTERY_TYPE", "alice"
        )
        val (c, d) = claimConcurrently()
        assertThat(listOfNotNull(c, d)).hasSize(2)
        assertThat(listOfNotNull(c?.type, d?.type)).containsExactlyInAnyOrder("REINDEX_ALL", "MYSTERY_TYPE")
        assertThat(listOfNotNull(c?.id, d?.id)).containsExactlyInAnyOrder(sameType.id!!, otherTypeId)
    }

    // ---- helpers ----

    /** Два конкурентных [JobClaimRepository.claimNext] со стартовым гейтом; возвращает оба исхода. */
    private fun claimConcurrently(): Pair<JobClaimRepository.ClaimedJob?, JobClaimRepository.ClaimedJob?> {
        val startGate = CountDownLatch(1)
        var first: JobClaimRepository.ClaimedJob? = null
        var second: JobClaimRepository.ClaimedJob? = null
        val workerA = thread { startGate.await(); first = claims.claimNext(leaseSeconds = 120, maxAttempts = 3) }
        val workerB = thread { startGate.await(); second = claims.claimNext(leaseSeconds = 120, maxAttempts = 3) }
        startGate.countDown()
        workerA.join(TimeUnit.SECONDS.toMillis(10))
        workerB.join(TimeUnit.SECONDS.toMillis(10))
        return first to second
    }

    private fun statusOf(id: UUID): JobStatus =
        JobStatus.valueOf(requireNotNull(jdbc.queryForObject("select status from jobs where id = ?", String::class.java, id)))

    private fun attemptOf(id: UUID): Int =
        requireNotNull(jdbc.queryForObject("select attempt from jobs where id = ?", Int::class.java, id))

    private fun await(condition: () -> Boolean) {
        val deadline = System.nanoTime() + Duration.ofSeconds(12).toNanos()
        while (System.nanoTime() < deadline) {
            if (condition()) return
            Thread.sleep(50)
        }
        assertThat(condition()).isTrue()
    }
}
