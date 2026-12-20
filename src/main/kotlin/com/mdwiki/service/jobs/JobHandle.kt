package com.mdwiki.service.jobs

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ObjectNode
import com.mdwiki.service.JobService
import org.slf4j.LoggerFactory
import java.util.UUID

/**
 * Дескриптор выполнения, который runner передаёт в [JobHandler.run]: записи через
 * [JobService]-хелперы с fencing-токеном [attempt], каждый вызов — отдельная короткая tx.
 *
 * Контракт вызова: handler исполняется ВНЕ внешней транзакции (guard раннера), поэтому
 * каждый шаг коммитится сразу и продлевает lease от часов БД. Отказы с устаревшим
 * attempt-токеном (воркер пережил recovery и его попытку перехватил новый воркер) —
 * штатный путь: методы возвращают `false`, [JobHandle] предупреждает WARN'ом один раз,
 * а не на каждый heartbeat.
 */
class JobHandle(
    /** Идентификатор задачи (для логики handler'а, напр. самозапроса отмены в тестах). */
    val jobId: UUID,
    /** Fencing-токен попытки: инкрементирует и возвращает только claimNext. */
    val attempt: Int,
    /** Владелец задачи (`jobs.owner_username`): от его имени handler создаёт данные (страницы импорта и т.п.). */
    val ownerUsername: String,
    /** Параметры задачи (`jobs.params`): пользовательский ввод на входе, далее — как записал [updateParams]. */
    params: JsonNode,
    cursor: String?,
    private val service: JobService
) {
    private val log = LoggerFactory.getLogger(JobHandle::class.java)

    /**
     * Курсор resumable-обработчика: на входе — что успел записать предыдущий воркер
     * (переживает recovery), далее обновляется [updateCursor].
     */
    var cursor: String? = cursor
        private set

    /** Параметры задачи — снимок с claim'а (как [cursor], переживают recovery); обновляется [updateParams]. */
    var params: JsonNode = params
        private set

    /** Итоговый результат задачи — пишется в `jobs.result` при SUCCEEDED-финишe runner'ом. */
    var result: JsonNode? = null

    /** `true`, если handler уже наблюдал запрос отмены через [checkCancelled]. */
    var cancelObserved: Boolean = false
        private set

    /** Прогресс, который handler успел отчитать в этой попытке (для `{cancelledAt: {done, total}}`). */
    val reportedProgress: Pair<Int, Int> get() = lastDone to lastTotal

    private var lastDone = 0
    private var lastTotal = 0
    private var warnedRefusal = false

    /**
     * Прогресс + heartbeat (продлевает lease от часов БД). `false` = запись отклонена
     * (устаревший attempt) — handler'у стоит завершить цикл. [failed] = null оставляет
     * прежнее значение `progress_failed` (инкрементирующие handler'ы передают счётчик сами).
     */
    fun progress(done: Int, total: Int, currentItem: String? = null, failed: Int? = null): Boolean {
        lastDone = done
        lastTotal = total
        return refusing { service.reportProgress(jobId, attempt, done, total, currentItem, failed) }
    }

    /**
     * Кооперативная отмена: SELECT `cancel_requested` из БД на каждый вызов (дёшево на фоне
     * минутных операций). `true` — прервать цикл: runner запишет CANCELLED. Отсутствие строки
     * с этим attempt (воркер стал zombie) тоже означает «остановиться».
     */
    fun checkCancelled(): Boolean {
        val requested = refusing { service.isCancelRequested(jobId, attempt) }
        if (requested) cancelObserved = true
        return requested
    }

    /** Сохраняет курсор resumable-обработчика (+ heartbeat); `false` = запись отклонена. */
    fun updateCursor(cursor: String): Boolean {
        this.cursor = cursor
        return refusing { service.updateCursor(jobId, attempt, cursor) }
    }

    /**
     * Чекпоинт resumable-состояния, не помещающегося в короткий курсор ([cursor] ≤ 512 симв.): перезаписывает
     * `jobs.params` целиком (+ heartbeat) и локальный снимок [params]. Может вызываться внутри tx шага
     * handler'а — тогда чекпоинт коммитится атомарно с данными шага (см. [JobService.updateParams]).
     * `false` = запись отклонена (устаревший attempt).
     */
    fun updateParams(params: ObjectNode): Boolean {
        val accepted = refusing { service.updateParams(jobId, attempt, params) }
        if (accepted) this.params = params
        return accepted
    }

    /** Дописывает `{item, message}` в capped-массив `per_item_errors`; `false` = запись отклонена/cap. */
    fun appendError(item: String, message: String): Boolean =
        refusing { service.appendPerItemError(jobId, attempt, item, message) }

    /** Контракт zombie-воркера: первый отказ — одноразовый WARN, последующие молча. */
    private inline fun refusing(block: () -> Boolean): Boolean {
        val accepted = block()
        if (!accepted && !warnedRefusal) {
            warnedRefusal = true
            log.warn("Job {} attempt {}: helper write refused (lease lost or attempt superseded) — worker is stale", jobId, attempt)
        }
        return accepted
    }
}
