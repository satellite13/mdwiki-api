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
 */
@Repository
class JobClaimRepository(private val jdbc: JdbcTemplate) {

    /** Данные одной попытки из `RETURNING *` claim'а; [type] — сырое имя типа (может не иметь handler'а). */
    data class ClaimedJob(
        val id: UUID,
        val type: String,
        val attempt: Int,
        val paramsJson: String,
        val cursor: String?
    )

    /**
     * Единственная точка инкремента `attempt`: QUEUED или RUNNING с истёкшим lease → RUNNING
     * с новым lease от часов БД, `attempt = attempt + 1` возвращается как fencing-токен.
     * Взаимоисключение по типу (один RUNNING на type): NOT EXISTS видит только закоммиченные
     * данные, поэтому перекрывающиеся claim-tx считали бы друг друга ещё незакоммиченным
     * RUNNING как QUEUED (commit-window гонка → два RUNNING одного type). Окно закрывает
     * `pg_try_advisory_xact_lock` по type: try-lock не блокирует и держится до конца короткой
     * claim-tx — конкурент того же type получает пустой результат (а не «второй» RUNNING),
     * другой type не задерживается; после коммита NOT EXISTS видит закоммиченный RUNNING.
     * FOR UPDATE окно не закрывает — блокирует конкретные строки, а конкурент ищет среди
     * других строк; конкуренты на одной строке расходятся через FOR UPDATE SKIP LOCKED.
     * `attempt > maxAttempts` не claim'ится: такие задачи завершает recovery ([requeueExpired]).
     */
    fun claimNext(leaseSeconds: Long, maxAttempts: Int): ClaimedJob? = jdbc.query(
        """
        UPDATE jobs
        SET status = 'RUNNING', started_at = now(), attempt = attempt + 1,
            lease_until = now() + make_interval(secs => ?)
        WHERE id = (
          SELECT id FROM jobs j
          WHERE (j.status = 'QUEUED' OR (j.status = 'RUNNING' AND j.lease_until < now()))
            AND j.attempt <= ?
            AND NOT EXISTS (SELECT 1 FROM jobs r WHERE r.type = j.type AND r.status = 'RUNNING' AND r.id <> j.id)
            AND pg_try_advisory_xact_lock(hashtextextended(j.type, 0))
          ORDER BY j.created_at, j.id
          FOR UPDATE SKIP LOCKED
          LIMIT 1
        )
        RETURNING *
        """.trimIndent(),
        { rs, _ -> ClaimedJob(
            rs.getObject("id", UUID::class.java),
            rs.getString("type"),
            rs.getInt("attempt"),
            rs.getString("params"),
            rs.getString("last_cursor")
        ) },
        // make_interval(secs => int4) — биндим Int, чтобы тип параметра совпал с сигнатурой функции
        leaseSeconds.toInt(),
        maxAttempts
    ).firstOrNull()

    /**
     * Startup-recovery: возвращает RUNNING с истёкшим lease в работу или в терминальный статус,
     * БЕЗ инкремента attempt — счётчик растёт только в [claimNext]. Приоритет веток (порядок
     * UPDATE важен): `cancel_requested` → CANCELLED («не заново в работу», result — как при
     * кооперативной отмене), `attempt > maxAttempts` → FAILED `exceeded max attempts`,
     * остальные → QUEUED; их поднимет следующий claim с attempt+1.
     * Каждый UPDATE атомарен, поэтому три отдельных стейтмента без общей транзакции консистентны.
     */
    fun requeueExpired(maxAttempts: Int): Int {
        val cancelled = jdbc.update(
            """
            UPDATE jobs
            SET status = 'CANCELLED', finished_at = now(), lease_until = NULL,
                result = jsonb_build_object('cancelledAt',
                    jsonb_build_object('done', progress_done, 'total', progress_total))
            WHERE status = 'RUNNING' AND lease_until < now() AND cancel_requested
            """.trimIndent()
        )
        val exceeded = jdbc.update(
            """
            UPDATE jobs
            SET status = 'FAILED', finished_at = now(), lease_until = NULL, error = 'exceeded max attempts'
            WHERE status = 'RUNNING' AND lease_until < now() AND attempt > ?
            """.trimIndent(),
            maxAttempts
        )
        val requeued = jdbc.update(
            """
            UPDATE jobs
            SET status = 'QUEUED', lease_until = NULL
            WHERE status = 'RUNNING' AND lease_until < now()
            """.trimIndent()
        )
        return cancelled + exceeded + requeued
    }

    /**
     * SELECT `cancel_requested` для кооперативной отмены ([com.mdwiki.service.jobs.JobHandle.checkCancelled]).
     * Строки с этим attempt нет (воркер стал zombie и его попытку перехватили) → `true`:
     * handler'у пора остановиться, его записи всё равно отклоняются.
     */
    fun isCancelRequested(id: UUID, attempt: Int): Boolean = jdbc.query(
        "SELECT cancel_requested FROM jobs WHERE id = ? AND attempt = ?",
        { rs, _ -> rs.getBoolean("cancel_requested") },
        id, attempt
    ).firstOrNull() ?: true

    /**
     * QUEUED → RUNNING; RUNNING с истёкшим lease → RUNNING (recovery). `started_at` здесь не
     * трогается: его проставляет только claim (`started_at = now()` от часов БД на каждую
     * попытку), JVM-часы в lease/жизненный цикл не участвуют. `attempt` не меняется —
     * счётчик ведёт только [claimNext].
     *
     * Контракт: вызывается только как первый шаг после claim/recovery (в той же короткой tx, что и
     * claim). Повторный вызов на живой lease вернёт false — задачу живого воркера нельзя «переподнять».
     */
    fun markRunning(id: UUID, leaseSeconds: Long): Boolean = jdbc.update(
        """
        UPDATE jobs
        SET status = 'RUNNING', lease_until = now() + (? * interval '1 second')
        WHERE id = ? AND (status = 'QUEUED' OR (status = 'RUNNING' AND lease_until < now()))
        """.trimIndent(),
        leaseSeconds, id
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
