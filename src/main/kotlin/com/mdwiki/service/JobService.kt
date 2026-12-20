package com.mdwiki.service

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.mdwiki.dto.JobPerItemError
import com.mdwiki.dto.JobProgress
import com.mdwiki.dto.JobResponse
import com.mdwiki.error.ConflictException
import com.mdwiki.error.NotFoundException
import com.mdwiki.model.Job
import com.mdwiki.model.JobStatus
import com.mdwiki.model.JobType
import com.mdwiki.service.jobs.JobHandler
import com.mdwiki.config.JobsRunnerConfig
import com.mdwiki.repository.JobClaimRepository
import com.mdwiki.repository.JobRepository
import com.mdwiki.util.PersistentInstant
import org.springframework.data.domain.PageRequest
import org.springframework.data.domain.Sort
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Instant
import java.util.UUID

/**
 * Сервис durable-задач (таблица `jobs`, changelog 015).
 *
 * Пользовательская часть (create/get/list/requestCancel) идёт через JPA с RBAC «owner или ADMIN»:
 * чужая задача неотличима от несуществующей (404 без утечки факта существования).
 *
 * Runner-хелперы (markRunning/reportProgress/updateCursor/appendPerItemError/finish) —
 * однотабличные UPDATE через [JobClaimRepository]: каждый heartbeat продлевает `lease_until`
 * (от часов БД), записи действуют только для RUNNING и сверяют fencing-токен `attempt`.
 * Runner (claim/recovery/dispatch) — [com.mdwiki.service.jobs.JobRunner].
 */
@Service
class JobService(
    private val jobs: JobRepository,
    private val claims: JobClaimRepository,
    private val mapper: ObjectMapper,
    private val config: JobsRunnerConfig
) {

    @Transactional
    fun create(type: JobType, params: Map<String, Any?>, username: String): Job =
        jobs.saveAndFlush(Job(type = type, ownerUsername = username, params = mapper.valueToTree(params)))

    @Transactional(readOnly = true)
    fun get(id: UUID, requester: String, isAdmin: Boolean): JobResponse =
        toResponse(visible(id, requester, isAdmin, forUpdate = false), detailed = true)

    @Transactional(readOnly = true)
    fun list(requester: String, isAdmin: Boolean, status: JobStatus? = null, limit: Int = 50): List<JobResponse> {
        // createdAt обрезается до микросекунд (PersistentInstant) — задачи, созданные в одну микросекунду,
        // иначе идут в порядке, который PostgreSQL волен менять; id DESC делает порядок стабильным.
        val page = PageRequest.of(0, limit.coerceIn(1, MAX_LIMIT), Sort.by(Sort.Direction.DESC, "createdAt", "id"))
        val found = if (isAdmin) {
            if (status == null) jobs.findAllByOrderByCreatedAtDescIdDesc(page)
            else jobs.findAllByStatusOrderByCreatedAtDescIdDesc(status, page)
        } else {
            if (status == null) jobs.findAllByOwnerUsernameOrderByCreatedAtDescIdDesc(requester, page)
            else jobs.findAllByOwnerUsernameAndStatusOrderByCreatedAtDescIdDesc(requester, status, page)
        }
        return found.map { toResponse(it, detailed = false) }
    }

    /**
     * Кооперативная отмена: QUEUED завершается сразу (воркер его больше не подхватит),
     * RUNNING получает `cancel_requested=true`, который обработчик проверяет в цикле.
     * Завершённая задача → 409.
     */
    @Transactional
    fun requestCancel(id: UUID, requester: String, isAdmin: Boolean): JobResponse {
        val job = visible(id, requester, isAdmin, forUpdate = true)
        when (job.status) {
            JobStatus.QUEUED -> {
                job.status = JobStatus.CANCELLED
                job.finishedAt = PersistentInstant.now()
            }
            JobStatus.RUNNING -> job.cancelRequested = true
            else -> throw ConflictException("Job already finished with status ${job.status}")
        }
        return toResponse(jobs.saveAndFlush(job), detailed = true)
    }

    // ---- Внутреннее для runner'а/хендлеров; lease продлевают markRunning/reportProgress/updateCursor,
    // appendPerItemError и finish lease не трогают (finish только обнуляет его) ----
    //
    // Контракт вызова: вызывать строго вне внешней транзакции — каждый вызов = отдельная короткая tx
    // (TransactionTemplate per step, как в DeferredPageIndexer); handler-тело без @Transactional.
    // Долгая handler-транзакция держала бы строку/connection и не давала бы heartbeat'ам коммититься,
    // а zombie-воркер не отличался бы от живого по lease. Guard на isActualTransactionActive —
    // в JobRunner (перед claim/dispatch).
    //
    // [attempt] — fencing-токен попытки. Его инкрементирует и возвращает только claimNext
    // (JobClaimRepository.claimNext); воркер передаёт токен во все вызовы, и записи zombie-воркера
    // с устаревшим токеном (пережившего recovery, когда задачу перехватил новый воркер) отклоняются:
    // он не может затереть прогресс/курсор/ошибки живого воркера и не может завершить задачу частично.

    /**
     * Первый шаг после claim/recovery; повторный вызов на живой lease вернёт false (см. [JobClaimRepository.markRunning]).
     *
     * Без дефолта у [leaseSeconds]: бин проксирован (@Transactional), а default-arg в Kotlin
     * читает поле receiver'а напрямую — у CGLIB-прокси поля не инициализированы, дефолтный
     * вызов падал бы NPE.
     */
    @Transactional
    fun markRunning(id: UUID, leaseSeconds: Long): Boolean =
        claims.markRunning(id, leaseSeconds = leaseSeconds)

    /** [failed] и [currentItem] = null оставляют прежние значения; lease продлевается. `currentItem` обрезается до `varchar(512)`. */
    @Transactional
    fun reportProgress(
        id: UUID,
        attempt: Int,
        done: Int,
        total: Int,
        currentItem: String? = null,
        failed: Int? = null
    ): Boolean = claims.updateProgress(
        id, attempt, done, total, failed, currentItem?.take(MAX_ITEM_LENGTH), config.leaseSeconds
    )

    /** Курсор resumable-обработчика + heartbeat; обрезается до 512 символов (курсоры короткие — page-id'ы). */
    @Transactional
    fun updateCursor(id: UUID, attempt: Int, cursor: String): Boolean =
        claims.updateCursor(id, attempt, cursor.take(MAX_CURSOR_LENGTH), config.leaseSeconds)

    /**
     * Чекпоинт resumable-состояния, не помещающегося в короткий курсор (план импорта bundle:
     * slug-маппинг, id папок, имена вложений): перезаписывает `jobs.params` целиком + heartbeat,
     * fencing по [attempt]. `params` не входит в [JobResponse] — пользовательского контракта не ломает.
     *
     * Единственное исключение из «строго вне внешней tx»: handler может вызвать его ИЗНУТРИ tx шага
     * (REQUIRED присоединяется), чтобы чекпоинт коммитился атомарно с данными шага — иначе краш между
     * коммитом шага и чекпоинтом оставил бы данные без плана. Цена: UPDATE держит строку `jobs` до конца
     * шага, и `requestCancel` (SELECT … FOR UPDATE) ждёт его завершения; поэтому так делают только для
     * коротких шагов (папки + вложения bundle, объём ограничен `mdwiki.bundle.max-size`).
     */
    @Transactional
    fun updateParams(id: UUID, attempt: Int, params: JsonNode): Boolean =
        claims.updateParams(id, attempt, mapper.writeValueAsString(params), config.leaseSeconds)

    /** SELECT `cancel_requested` для кооперативной отмены; отсутствующий attempt (zombie) → true. */
    @Transactional(readOnly = true)
    fun isCancelRequested(id: UUID, attempt: Int): Boolean = claims.isCancelRequested(id, attempt)

    /** Возвращает false, если задача не RUNNING/attempt устарел; при достижении cap запись молча не добавляется. */
    @Transactional
    fun appendPerItemError(id: UUID, attempt: Int, item: String, message: String): Boolean = claims.appendPerItemError(
        id,
        attempt,
        mapper.writeValueAsString(JobPerItemError(item.take(MAX_ITEM_LENGTH), message.take(MAX_ERROR_LENGTH))),
        config.perItemErrorsCap
    )

    /**
     * Терминальный переход; `false`, если задача уже завершена, attempt устарел (поздний zombie-handler)
     * либо из QUEUED приходит не-FAILED статус (незапускавшаяся задача не может SUCCEEDED/CANCELLED).
     * [stripParamKeys] — чекпоинты handler'а ([JobHandler.checkpointParamKeys]), которые снимаются из
     * `params` этим же UPDATE: после terminal-перехода resume невозможен, а params грузится eagerly.
     */
    @Transactional
    fun finish(
        id: UUID,
        attempt: Int,
        status: JobStatus,
        result: JsonNode? = null,
        error: String? = null,
        stripParamKeys: Set<String> = emptySet()
    ): Boolean {
        require(status.isTerminal) { "finish() requires a terminal job status, got $status" }
        return claims.finish(
            id,
            attempt,
            status,
            result?.let(mapper::writeValueAsString),
            error?.take(MAX_ERROR_LENGTH),
            PersistentInstant.now(),
            stripParamKeys
        )
    }

    /**
     * Retention: удаляет terminal-задачи (SUCCEEDED/FAILED/CANCELLED), завершившиеся раньше [cutoff];
     * QUEUED/RUNNING не трогает. Батчами по [RETENTION_BATCH_SIZE] до пустого батча
     * ([JobClaimRepository.deleteTerminalFinishedBeforeBatch]) — каждый батч в собственной короткой tx,
     * поэтому метод не @Transactional и вызывать его надо вне внешней tx (иначе батчи сольются в одну
     * длинную). Возвращает суммарное число удалённых строк. Вызывает ежедневный
     * [com.mdwiki.service.jobs.JobRetentionTask] с cutoff = now − retention-days.
     */
    fun purgeTerminalJobsOlderThan(cutoff: Instant): Int {
        var purged = 0
        while (true) {
            val deleted = claims.deleteTerminalFinishedBeforeBatch(cutoff, RETENTION_BATCH_SIZE)
            if (deleted == 0) return purged
            purged += deleted
        }
    }

    // ---- helpers ----

    private fun visible(id: UUID, requester: String, isAdmin: Boolean, forUpdate: Boolean): Job {
        val job = (if (forUpdate) jobs.findByIdForUpdate(id) else jobs.findById(id).orElse(null))
            ?: throw NotFoundException(NOT_FOUND_MESSAGE)
        if (!isAdmin && job.ownerUsername != requester) throw NotFoundException(NOT_FOUND_MESSAGE)
        return job
    }

    private fun toResponse(job: Job, detailed: Boolean) = JobResponse(
        id = requireNotNull(job.id) { "Job is not persisted" },
        type = job.type,
        status = job.status,
        cancelRequested = job.cancelRequested,
        ownerUsername = job.ownerUsername,
        progress = JobProgress(job.progressTotal, job.progressDone, job.progressFailed),
        currentItem = job.currentItem,
        createdAt = job.createdAt,
        startedAt = job.startedAt,
        finishedAt = job.finishedAt,
        error = job.error,
        // Jackson 3 (HTTP) рендерит jackson-2 JsonNode как bean — отдаём plain JSON (см. JobResponse.result).
        result = PropertyJsonValues.toWire(job.result),
        perItemErrors = if (detailed) {
            job.perItemErrors.map { JobPerItemError(it.path("item").asText(), it.path("message").asText()) }
        } else {
            null
        }
    )

    companion object {
        private const val NOT_FOUND_MESSAGE = "Job not found"
        private const val MAX_LIMIT = 200
        private const val MAX_ITEM_LENGTH = 512
        private const val MAX_CURSOR_LENGTH = 512
        private const val MAX_ERROR_LENGTH = 4000
        /** Строк на один retention-батч ([purgeTerminalJobsOlderThan]): 1000 коротких DELETE вместо одного длинного. */
        const val RETENTION_BATCH_SIZE = 1000
    }
}
