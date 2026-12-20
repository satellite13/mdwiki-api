package com.mdwiki.repository

import com.mdwiki.model.JobStatus
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Repository
import java.sql.Timestamp
import java.time.Instant
import java.util.UUID

/**
 * JdbcTemplate-доступ к `jobs` для runner'а: однотабличные UPDATE, не зависящие от JPA-сессии,
 * поэтому безопасны из потоков воркера. Возвращают `true`, если строка была в ожидаемом статусе.
 *
 * Fencing: каждый UPDATE после [markRunning] дополнительно сверяет `attempt` — токен попытки,
 * который воркер получает от claim'а. Счётчик инкрементирует только `claimNext` (Этап 2) и
 * возвращает новое значение; записи zombie-воркера, пережившего recovery (его попытка уже
 * заменена новой), не находят строку и возвращают false, не затирая прогресс/курсор/результат
 * живого воркера. Тот же приём, что `request_version` в [PageIndexQueueRepository].
 *
 * Часы: `lease_until` всегда вычисляется в SQL от `now()` БД, чтобы skew часов JVM не укорачивал
 * lease относительно `claim`-запросов других воркеров.
 *
 * Claim (`FOR UPDATE SKIP LOCKED`), renewLease и requeueExpired добавляются в Этапе 2 (JobRunner).
 */
@Repository
class JobClaimRepository(private val jdbc: JdbcTemplate) {

    /**
     * QUEUED → RUNNING; RUNNING с истёкшим lease → RUNNING (recovery). `started_at` фиксируется при
     * первом запуске и переживает повторные попытки; `attempt` не меняется — счётчик ведёт только
     * `claimNext`.
     *
     * Контракт: вызывается только как первый шаг после claim/recovery (в той же короткой tx, что и
     * claim). Повторный вызов на живой lease вернёт false — задачу живого воркера нельзя «переподнять».
     */
    fun markRunning(id: UUID, startedAt: Instant, leaseSeconds: Long): Boolean = jdbc.update(
        """
        UPDATE jobs
        SET status = 'RUNNING', started_at = COALESCE(started_at, ?),
            lease_until = now() + (? * interval '1 second')
        WHERE id = ? AND (status = 'QUEUED' OR (status = 'RUNNING' AND lease_until < now()))
        """.trimIndent(),
        Timestamp.from(startedAt), leaseSeconds, id
    ) == 1

    /** Прогресс + heartbeat: `failed`/`currentItem` = null оставляют прежнее значение. Только для RUNNING с тем же [attempt]. */
    fun updateProgress(
        id: UUID,
        attempt: Int,
        done: Int,
        total: Int,
        failed: Int?,
        currentItem: String?,
        leaseSeconds: Long
    ): Boolean = jdbc.update(
        """
        UPDATE jobs
        SET progress_done = ?, progress_total = ?, progress_failed = COALESCE(?, progress_failed),
            current_item = COALESCE(?, current_item), lease_until = now() + (? * interval '1 second')
        WHERE id = ? AND status = 'RUNNING' AND attempt = ?
        """.trimIndent(),
        done, total, failed, currentItem, leaseSeconds, id, attempt
    ) == 1

    /** Курсор resumable-обработчика + heartbeat. Только для RUNNING с тем же [attempt]. */
    fun updateCursor(id: UUID, attempt: Int, cursor: String, leaseSeconds: Long): Boolean = jdbc.update(
        """
        UPDATE jobs
        SET last_cursor = ?, lease_until = now() + (? * interval '1 second')
        WHERE id = ? AND status = 'RUNNING' AND attempt = ?
        """.trimIndent(),
        cursor, leaseSeconds, id, attempt
    ) == 1

    /** Атомарно дописывает `[{item, message}]`, пока массив не достиг [cap]; только для RUNNING с тем же [attempt]. */
    fun appendPerItemError(id: UUID, attempt: Int, entryJson: String, cap: Int): Boolean = jdbc.update(
        """
        UPDATE jobs
        SET per_item_errors = CASE
              WHEN jsonb_array_length(per_item_errors) < ? THEN per_item_errors || ?::jsonb
              ELSE per_item_errors
            END
        WHERE id = ? AND status = 'RUNNING' AND attempt = ?
        """.trimIndent(),
        cap, entryJson, id, attempt
    ) == 1

    /**
     * Терминальный статус; снимает lease. Fencing по статусу и [attempt]: уже завершённая задача не
     * переписывается (защита от zombie-handler'а). Из QUEUED (завершение до первого запуска, напр.
     * pre-flight проверка runner'а) разрешён только FAILED — SUCCEEDED/CANCELLED для незапускавшейся
     * задачи невозможны (отмена QUEUED идёт через `JobService.requestCancel`).
     *
     * `cancel_requested` вычисляется из итогового статуса: CANCELLED фиксирует флаг кооперативной
     * отмены, поздний SUCCEEDED/FAILED его снимает.
     */
    fun finish(
        id: UUID,
        attempt: Int,
        status: JobStatus,
        resultJson: String?,
        error: String?,
        finishedAt: Instant
    ): Boolean = jdbc.update(
        """
        UPDATE jobs
        SET status = ?, finished_at = ?, lease_until = NULL, result = ?::jsonb, error = ?,
            cancel_requested = (? = 'CANCELLED')
        WHERE id = ? AND attempt = ?
          AND (status = 'RUNNING' OR (status = 'QUEUED' AND ? = 'FAILED'))
        """.trimIndent(),
        status.name, Timestamp.from(finishedAt), resultJson, error, status.name, id, attempt, status.name
    ) == 1
}
