package com.mdwiki.controller

import com.mdwiki.dto.JobResponse
import com.mdwiki.error.NotFoundException
import com.mdwiki.service.JobService
import org.slf4j.LoggerFactory
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.security.core.Authentication
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter
import tools.jackson.databind.json.JsonMapper
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * SSE-стрим прогресса одной задачи: `GET /api/jobs/{id}/events` (Этап 4).
 *
 * Per-job стрим вместо глобального broadcast через TreeEventsService: RBAC проверяется тем же
 * [JobService.get], что и GET /api/jobs/{id} (owner или ADMIN, чужая задача неотличима от
 * несуществующей — 404), а каждое событие несёт полный снапшот — не нужны payload-less
 * уведомления, in-memory fan-out и статусные записи в `jobs` (только чтение, фенсинг не нужен).
 *
 * Реализация — тик-поллинг на daemon-потоке подписки:
 * - первый снапшот отправляется сразу при подписке (до возврата emitter'а, MVC буферизует
 *   отправки до инициализации стрима);
 * - каждые [TICK_MS] короткий read-only вызов [JobService.get]: снапшот изменился → событие
 *   `snapshot`, не изменился → комментарий-keepalive против прокси-таймаутов;
 * - терминальный статус → финальный `snapshot` + событие `end` + [SseEmitter.complete]:
 *   стрим не держится открытым; уже завершённая задача подписывается одним снапшотом + `end`;
 * - клиентский дисконнект/таймаут/ошибка → onCompletion/onTimeout/onError снимают подписку
 *   через флаг [cancelled], поллер перестаёт читать `jobs`.
 *
 * 404 отдаётся пустым телом (как в [EventsController]): JSON-ошибку нельзя согласовать с
 * `Accept: text/event-stream` — ExceptionHandler дал бы HttpMediaTypeNotAcceptableException (406).
 */
@RestController
class JobEventsController(
    private val jobService: JobService,
    /** Jackson 3 mapper — тот же, что Spring MVC использует для HTTP-тел. */
    private val wire: JsonMapper
) {

    private val log = LoggerFactory.getLogger(JobEventsController::class.java)

    @GetMapping("/api/jobs/{id}/events", produces = [MediaType.TEXT_EVENT_STREAM_VALUE])
    fun events(@PathVariable id: UUID, auth: Authentication): ResponseEntity<SseEmitter> {
        val requester = auth.name
        val isAdmin = isAdmin(auth)

        // RBAC идентично GET /api/jobs/{id}: только чтение через JobService.get.
        val first = try {
            jobService.get(id, requester, isAdmin)
        } catch (_: NotFoundException) {
            return ResponseEntity.notFound().build()
        }

        val emitter = SseEmitter(0L) // 0 = без таймаута контейнера, дисконнект ловят колбэки
        val cancelled = AtomicBoolean(false)
        emitter.onCompletion { cancelled.set(true) }
        emitter.onTimeout { cancelled.set(true) }
        emitter.onError { cancelled.set(true) }

        // Первый снапшот — сразу при подписке.
        var lastJson = try {
            val json = snapshotJson(first)
            emitter.send(SseEmitter.event().name(EVENT_SNAPSHOT).data(json.toByteArray()))
            json
        } catch (_: IOException) {
            emitter.complete()
            return okStream(emitter)
        } catch (_: IllegalStateException) {
            // Гонка с MVC-complete (onError снял cancelled / MVC закрыл ответ между тиком и send):
            // это штатный путь дисконнекта, не ошибка — complete() идемпотентен, стрим уже закрыт.
            emitter.complete()
            return okStream(emitter)
        }

        if (first.status.isTerminal) {
            // Завершённая задача: один снапшот + end, без поллера и висящего соединения.
            finishStream(emitter, lastJson)
            return okStream(emitter)
        }

        Thread(
            { pollUntilTerminal(id, requester, isAdmin, emitter, cancelled, lastJson) },
            "job-events-$id"
        ).apply { isDaemon = true }.start()

        return okStream(emitter)
    }

    private fun pollUntilTerminal(
        id: UUID,
        requester: String,
        isAdmin: Boolean,
        emitter: SseEmitter,
        cancelled: AtomicBoolean,
        initialJson: String
    ) {
        var lastJson = initialJson
        while (!cancelled.get()) {
            Thread.sleep(TICK_MS)
            if (cancelled.get()) return // клиент отвалился во время сна — чистая отмена

            val snapshot = try {
                jobService.get(id, requester, isAdmin)
            } catch (e: Exception) {
                log.warn("Job events stream for {} stopping: read failed", id, e)
                emitter.complete() // стрим закрывается, клиент переподписывается
                return
            }

            val json = snapshotJson(snapshot)
            try {
                if (json != lastJson) {
                    emitter.send(SseEmitter.event().name(EVENT_SNAPSHOT).data(json.toByteArray()))
                } else {
                    // Тик без изменений — heartbeat-комментарий против прокси-таймаутов.
                    emitter.send(SseEmitter.event().comment(HEARTBEAT))
                }
            } catch (_: IOException) {
                return // клиент отвалился; MVC сообщит onError/onCompletion
            } catch (_: IllegalStateException) {
                // Гонка с MVC-complete: ответ уже закрыт — штатный дисконнект, не ошибка
                return
            }

            if (snapshot.status.isTerminal) {
                finishStream(emitter, json)
                return
            }
            lastJson = json
        }
    }

    /** Терминальный переход: финальный `snapshot` уже отправлен — `end` дублирует его payload и закрывает стрим. */
    private fun finishStream(emitter: SseEmitter, finalJson: String) {
        try {
            emitter.send(SseEmitter.event().name(EVENT_END).data(finalJson.toByteArray()))
            emitter.complete()
        } catch (_: IOException) {
            // клиент отвалился до end — стрим закроет MVC-обработка ошибки
        } catch (_: IllegalStateException) {
            // Гонка с MVC-complete между последним send-тиком и close: штатный дисконнект
        }
    }

    /**
     * Payload тика: `{status, progress, currentItem, error, result}`. `result` уже прогнан через
     * PropertyJsonValues.toWire в [JobService] — plain JSON value, сериализация детерминирована
     * (строка снапшота сравнивается с прошлым тиком для решения «снапшот или keepalive»).
     */
    private fun snapshotJson(response: JobResponse): String = wire.writeValueAsString(
        mapOf(
            "status" to response.status.name,
            "progress" to mapOf(
                "total" to response.progress.total,
                "done" to response.progress.done,
                "failed" to response.progress.failed
            ),
            "currentItem" to response.currentItem,
            "error" to response.error,
            "result" to response.result
        )
    )

    private fun okStream(emitter: SseEmitter): ResponseEntity<SseEmitter> =
        ResponseEntity.ok().contentType(MediaType.TEXT_EVENT_STREAM).body(emitter)

    private fun isAdmin(auth: Authentication): Boolean =
        auth.authorities.any { it.authority == "ROLE_ADMIN" }

    companion object {
        /** Тик-поллинг ~500мс-1s: живость прогресса против нагрузки на БД. */
        private const val TICK_MS = 500L
        private const val EVENT_SNAPSHOT = "snapshot"
        private const val EVENT_END = "end"
        private const val HEARTBEAT = "keepalive"
    }
}
