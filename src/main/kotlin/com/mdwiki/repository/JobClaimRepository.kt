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
 * Claim (`FOR UPDATE SKIP LOCKED`), renewLease и requeueExpired добавляются в Этапе 2 (JobRunner).
 */
@Repository
class JobClaimRepository(private val jdbc: JdbcTemplate) {

    /** QUEUED/RUNNING → RUNNING; `started_at` фиксируется при первом запуске и переживает повторные попытки. */
    fun markRunning(id: UUID, startedAt: Instant, leaseUntil: Instant): Boolean = jdbc.update(
        """
        UPDATE jobs
        SET status = 'RUNNING', started_at = COALESCE(started_at, ?), lease_until = ?, attempt = attempt + 1
        WHERE id = ? AND status IN ('QUEUED', 'RUNNING')
        """.trimIndent(),
        Timestamp.from(startedAt), Timestamp.from(leaseUntil), id
    ) == 1

    /** Прогресс + heartbeat: `failed`/`currentItem` = null оставляют прежнее значение. Только для RUNNING. */
    fun updateProgress(
        id: UUID,
        done: Int,
        total: Int,
        failed: Int?,
        currentItem: String?,
        leaseUntil: Instant
    ): Boolean = jdbc.update(
        """
        UPDATE jobs
        SET progress_done = ?, progress_total = ?, progress_failed = COALESCE(?, progress_failed),
            current_item = COALESCE(?, current_item), lease_until = ?
        WHERE id = ? AND status = 'RUNNING'
        """.trimIndent(),
        done, total, failed, currentItem, Timestamp.from(leaseUntil), id
    ) == 1

    /** Курсор resumable-обработчика + heartbeat. Только для RUNNING. */
    fun updateCursor(id: UUID, cursor: String, leaseUntil: Instant): Boolean = jdbc.update(
        "UPDATE jobs SET last_cursor = ?, lease_until = ? WHERE id = ? AND status = 'RUNNING'",
        cursor, Timestamp.from(leaseUntil), id
    ) == 1

    /** Атомарно дописывает `[{item, message}]`, пока массив не достиг [cap]; только для RUNNING. */
    fun appendPerItemError(id: UUID, entryJson: String, cap: Int): Boolean = jdbc.update(
        """
        UPDATE jobs
        SET per_item_errors = CASE
              WHEN jsonb_array_length(per_item_errors) < ? THEN per_item_errors || ?::jsonb
              ELSE per_item_errors
            END
        WHERE id = ? AND status = 'RUNNING'
        """.trimIndent(),
        cap, entryJson, id
    ) == 1

    /** Терминальный статус; снимает lease. Уже завершённая задача не переписывается (защита от zombie-handler'а). */
    fun finish(id: UUID, status: JobStatus, resultJson: String?, error: String?, finishedAt: Instant): Boolean =
        jdbc.update(
            """
            UPDATE jobs
            SET status = ?, finished_at = ?, lease_until = NULL, result = ?::jsonb, error = ?
            WHERE id = ? AND status IN ('QUEUED', 'RUNNING')
            """.trimIndent(),
            status.name, Timestamp.from(finishedAt), resultJson, error, id
        ) == 1
}
