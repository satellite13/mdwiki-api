package com.mdwiki.controller

import com.mdwiki.config.JobsRunnerConfig
import com.mdwiki.dto.JobResponse
import com.mdwiki.error.NotFoundException
import com.mdwiki.repository.UserRepository
import com.mdwiki.security.JwtAuthDetails
import com.mdwiki.security.JwtScopes
import com.mdwiki.service.JobService
import com.mdwiki.service.JwtService
import jakarta.servlet.http.HttpServletRequest
import org.slf4j.LoggerFactory
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.core.Authentication
import org.springframework.security.core.authority.SimpleGrantedAuthority
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter
import tools.jackson.databind.json.JsonMapper
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * SSE-стрим прогресса одной задачи: `GET /api/jobs/{id}/events` (Этап 4).
 *
 * Per-job стрим вместо глобального broadcast через TreeEventsService: RBAC проверяется тем же
 * [JobService.get], что и GET /api/jobs/{id} (owner или ADMIN, чужая задача неотличима от
 * несуществующей — 404), а каждое событие несёт полный снапшот — не нужны payload-less
 * уведомления, in-memory fan-out и статусные записи в `jobs` (только чтение, фенсинг не нужен).
 *
 * Аутентификация (Этап 7) — два пути, как у tree-SSE ([EventsController.subscribeTree]):
 * - `Authorization: Bearer` — основной: [com.mdwiki.security.JwtAuthenticationFilter] уже выставил
 *   Authentication. Precedence строгая: если заголовок присутствует, `?token=` игнорируется, а
 *   пустой SecurityContext (токен невалиден/истёк/пользователь удалён — фильтр молча пропускает
 *   запрос дальше по `permitAll`) → 401 без fallback. Иначе невалидный Bearer маскировался бы
 *   любым чужим валидным query-токеном;
 * - `?token=` query-param — fallback для native EventSource (не умеет заголовки), только при
 *   полном отсутствии заголовка: путь в SecurityConfig `permitAll`, токен парсится тем же
 *   [JwtService.parseToken] одной попыткой (любое исключение — подпись, истёк, в т.ч. между
 *   проверкой и parse — → 401 пустым телом). Токен в URL попадает в access-логи и историю браузера,
 *   поэтому новым клиентам, умеющим ставить заголовки, следует использовать Bearer.
 *   Отличие от tree-SSE: тот стрим глобальный и личность не нужна, а здесь RBAC по владельцу —
 *   поэтому query-токен ещё резолвится в Authentication теми же шагами, что
 *   [com.mdwiki.security.JwtAuthenticationFilter] (пользователь из БД, роль → `ROLE_*`), а
 *   scope-токен проверяется через [JwtScopes.allows], как [com.mdwiki.security.ScopedJwtAuthorizationFilter]
 *   для заголовка (иначе 403): `?token=` даёт ровно те же права, что Bearer, и не больше.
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
 * Эксплуатационные лимиты (Этап 5):
 * - таймаут emitter'а конечный ([JobsRunnerConfig.sseTimeoutSeconds]): по истечении контейнер
 *   закрывает соединение (onTimeout), клиент переподписывается — «вечных» стримов нет;
 * - параллельных стримов на пользователя не больше [JobsRunnerConfig.sseMaxStreamsPerUser],
 *   а суммарно по всем пользователям — [JobsRunnerConfig.sseMaxStreamsTotal]; превышение → 503 +
 *   `Retry-After` (без тела — см. 404 ниже). Слот снимается ровно один раз (`release` идемпотентен):
 *   колбэки контейнера не однократны и приходят в разных сочетаниях (timeout → completion, error
 *   без completion), а complete() до инициализации стрима вовсе не вешает колбэки (см.
 *   [acquireStream]) — поэтому явные выходы контроллера и выход поллера снимают слот сами;
 * - исключение до старта поллера (Jackson-сериализация снапшота, OOM при создании потока) тоже
 *   снимает слот: поллера и инициализированного контейнером emitter'а ещё нет, снимать больше некому.
 *
 * 404 отдаётся пустым телом (как в [EventsController]): JSON-ошибку нельзя согласовать с
 * `Accept: text/event-stream` — ExceptionHandler дал бы HttpMediaTypeNotAcceptableException (406).
 */
@RestController
class JobEventsController(
    private val jobService: JobService,
    /** Jackson 3 mapper — тот же, что Spring MVC использует для HTTP-тел. */
    private val wire: JsonMapper,
    private val config: JobsRunnerConfig,
    /** Только для `?token=` (EventSource-fallback, Этап 7): Bearer-путь аутентифицируется фильтром. */
    private val jwtService: JwtService,
    private val userRepository: UserRepository
) {

    private val log = LoggerFactory.getLogger(JobEventsController::class.java)

    /** Открытые стримы по username; лимит — [JobsRunnerConfig.sseMaxStreamsPerUser]. */
    private val activeStreams = ConcurrentHashMap<String, AtomicInteger>()

    /** Открытые стримы суммарно по всем пользователям; лимит — [JobsRunnerConfig.sseMaxStreamsTotal]. */
    private val activeStreamsTotal = AtomicInteger(0)

    @GetMapping(EVENTS_PATH, produces = [MediaType.TEXT_EVENT_STREAM_VALUE])
    fun events(
        @PathVariable id: UUID,
        @RequestParam token: String?,
        auth: Authentication?,
        request: HttpServletRequest
    ): ResponseEntity<SseEmitter> {
        // Bearer-заголовок — основной путь; `?token=` — только при ПОЛНОМ отсутствии заголовка.
        // Заголовок есть, а SecurityContext пуст → JwtAuthenticationFilter не смог его
        // аутентифицировать (невалиден, истёк, пользователь удалён) и молча пропустил запрос по
        // permitAll: 401 без fallback, иначе невалидный Bearer маскировался бы чужим query-токеном.
        val authentication = when {
            auth != null -> auth
            request.getHeader(HttpHeaders.AUTHORIZATION) != null -> return unauthorized()
            else -> queryTokenAuth(token) ?: return unauthorized()
        }
        // Scope-токен из query-param не проходит ScopedJwtAuthorizationFilter (тот смотрит только
        // SecurityContext) — та же проверка здесь, чтобы ?token= не расширял права Bearer-пути.
        val scope = (authentication.details as? JwtAuthDetails)?.scope
        if (!scope.isNullOrBlank() &&
            !JwtScopes.allows(scope, "GET", EVENTS_PATH.replace("{id}", id.toString()))
        ) {
            return forbidden()
        }
        val requester = authentication.name
        val isAdmin = isAdmin(authentication)

        // RBAC идентично GET /api/jobs/{id}: только чтение через JobService.get.
        val first = try {
            jobService.get(id, requester, isAdmin)
        } catch (_: NotFoundException) {
            return ResponseEntity.notFound().build()
        }

        // Слот занимается после RBAC: 404 не расходует лимит и не раскрывает его чужим jobId.
        val release = acquireStream(requester) ?: return tooManyStreams()

        // Всё до старта поллера — под одним catch: исключение здесь (JacksonException — RuntimeException,
        // OOM при создании потока) иначе оставляло бы слот занятым навсегда — его снимают только
        // поллер и колбэки контейнера, которых ещё нет.
        try {
            return subscribe(id, requester, isAdmin, first, release)
        } catch (e: Throwable) {
            release()
            throw e
        }
    }

    /** Подписка после занятия слота: emitter, первый снапшот, поллер (или закрытие терминальной задачи). */
    private fun subscribe(
        id: UUID,
        requester: String,
        isAdmin: Boolean,
        first: JobResponse,
        release: () -> Unit
    ): ResponseEntity<SseEmitter> {
        val emitter = SseEmitter(config.sseTimeoutSeconds * 1000)
        val cancelled = AtomicBoolean(false)
        fun close() {
            cancelled.set(true)
            release()
        }
        emitter.onCompletion { close() }
        emitter.onTimeout { close() }
        emitter.onError { close() }

        // Первый снапшот — сразу при подписке.
        var lastJson = try {
            val json = snapshotJson(first)
            emitter.send(SseEmitter.event().name(EVENT_SNAPSHOT).data(json.toByteArray()))
            json
        } catch (_: IOException) {
            emitter.complete()
            release()
            return okStream(emitter)
        } catch (_: IllegalStateException) {
            // Гонка с MVC-complete (onError снял cancelled / MVC закрыл ответ между тиком и send):
            // это штатный путь дисконнекта, не ошибка — complete() идемпотентен, стрим уже закрыт.
            emitter.complete()
            release()
            return okStream(emitter)
        }

        if (first.status.isTerminal) {
            // Завершённая задача: один снапшот + end, без поллера и висящего соединения.
            // Слот снимаем сами: complete() до возврата emitter'а не вешает колбэки на DeferredResult.
            finishStream(emitter, lastJson)
            release()
            return okStream(emitter)
        }

        Thread(
            {
                try {
                    pollUntilTerminal(id, requester, isAdmin, emitter, cancelled, lastJson)
                } finally {
                    // Поллер живёт, пока открыт стрим: любой его выход (терминал, дисконнект, timeout,
                    // ошибка чтения) означает, что соединение закрыто или сломано — слот свободен.
                    release()
                }
            },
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

    /**
     * Занимает слот стрима для [username] — персональный и глобальный; `null` — лимит превышен.
     * Глобальный проверяется после персонального: при отказе по глобальному персональный слот
     * возвращается, а отказ по персональному глобальный счётчик не трогает. Возвращает идемпотентное
     * снятие: слот снимают и колбэки контейнера, и явные выходы контроллера/поллера, поэтому
     * декремент выполняется однократно (compareAndSet) — иначе счётчик уходил бы в минус и лимит
     * переставал действовать. Записи пользователей не удаляются: remove(key, counter) гонился бы с
     * acquire того же counter'а и сбрасывал бы лимит.
     */
    private fun acquireStream(username: String): (() -> Unit)? {
        val active = activeStreams.computeIfAbsent(username) { AtomicInteger(0) }
        if (active.incrementAndGet() > config.sseMaxStreamsPerUser) {
            active.decrementAndGet()
            return null
        }
        if (activeStreamsTotal.incrementAndGet() > config.sseMaxStreamsTotal) {
            activeStreamsTotal.decrementAndGet()
            active.decrementAndGet()
            return null
        }
        val released = AtomicBoolean(false)
        return {
            if (released.compareAndSet(false, true)) {
                active.decrementAndGet()
                activeStreamsTotal.decrementAndGet()
            }
        }
    }

    /** 503 без тела (как 404 выше) + `Retry-After`: клиент переподписывается, закрыв лишние стримы. */
    private fun tooManyStreams(): ResponseEntity<SseEmitter> =
        ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
            .header(HttpHeaders.RETRY_AFTER, RETRY_AFTER_SECONDS)
            .build()

    private fun okStream(emitter: SseEmitter): ResponseEntity<SseEmitter> =
        ResponseEntity.ok().contentType(MediaType.TEXT_EVENT_STREAM).body(emitter)

    private fun isAdmin(auth: Authentication): Boolean =
        auth.authorities.any { it.authority == "ROLE_ADMIN" }

    /**
     * `?token=` → Authentication, или `null` (→ 401), если токена нет, он пуст, не парсится
     * (невалидная подпись, истёк — в т.ч. между validateToken и parseToken, поэтому вместо связки
     * «validate → parse» один guard) или пользователь не существует. Шаги — как в
     * [com.mdwiki.security.JwtAuthenticationFilter] (parse → пользователь из БД → роль → `ROLE_*`),
     * плюс [JwtAuthDetails.scope] в details — как у заголовочного пути.
     */
    private fun queryTokenAuth(token: String?): Authentication? {
        val rawToken = token?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val parsed = runCatching { jwtService.parseToken(rawToken) }.getOrNull() ?: return null
        val user = userRepository.findByUsername(parsed.username) ?: return null
        val authorities = listOf(SimpleGrantedAuthority("ROLE_${user.role.name}"))
        return UsernamePasswordAuthenticationToken(parsed.username, null, authorities).apply {
            details = JwtAuthDetails(scope = parsed.scope)
        }
    }

    /** 401 без тела (как 404 и 503 выше; JSON-ошибка несогласуема с `Accept: text/event-stream`). */
    private fun unauthorized(): ResponseEntity<SseEmitter> =
        ResponseEntity.status(HttpStatus.UNAUTHORIZED).build()

    /** 403 без тела для scope-токена, которому [JwtScopes] не разрешает этот маршрут. */
    private fun forbidden(): ResponseEntity<SseEmitter> =
        ResponseEntity.status(HttpStatus.FORBIDDEN).build()

    companion object {
        /** Маршрут стрима; `{id}` — тот же placeholder, что и в шаблонах [JwtScopes.Route]. */
        private const val EVENTS_PATH = "/api/jobs/{id}/events"

        /** Тик-поллинг ~500мс-1s: живость прогресса против нагрузки на БД. */
        private const val TICK_MS = 500L
        private const val EVENT_SNAPSHOT = "snapshot"
        private const val EVENT_END = "end"
        private const val HEARTBEAT = "keepalive"
        private const val RETRY_AFTER_SECONDS = "5"
    }
}
