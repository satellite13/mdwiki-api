package com.mdwiki.controller

import com.mdwiki.dto.JobProgress
import com.mdwiki.dto.JobResponse
import com.mdwiki.error.NotFoundException
import com.mdwiki.model.JobStatus
import com.mdwiki.model.JobType
import com.mdwiki.model.User
import com.mdwiki.model.UserRole
import com.mdwiki.repository.UserRepository
import com.mdwiki.security.JwtScopes
import com.mdwiki.service.JobService
import com.mdwiki.service.JwtService
import com.mdwiki.service.ParsedJwt
import io.jsonwebtoken.ExpiredJwtException
import io.jsonwebtoken.JwtException
import jakarta.servlet.AsyncEvent
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.eq
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.mock.web.MockAsyncContext
import org.springframework.security.test.context.support.WithMockUser
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.MvcResult
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders
import org.springframework.test.web.servlet.result.MockMvcResultMatchers
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.content
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.header
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import java.io.IOException
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean

/**
 * SSE `/api/jobs/{id}/events`: RBAC идентичен GET /api/jobs/{id} (чужая/несуществующая → 404),
 * первый снапшот — сразу, переход RUNNING→CANCELLED виден подписчику, терминальная задача
 * закрывает стрим одним снапшотом + end. Ожидание — по факту завершения асинхронного запроса
 * (emitter.complete() снимает asyncStarted, ждём его бbounded-поллингом — latch-семантика,
 * не тайминг): мок [JobService] отдаёт статусы детерминированно, по порядку вызовов.
 *
 * Query-token fallback (Этап 7, native EventSource не умеет заголовки) — механизм tree-SSE
 * ([EventsController]): пустой/невалидный токен и токен без пользователя → 401 пустым телом;
 * валидный токен резолвится в identity, и дальше RBAC тот же, что у Bearer: своя задача стримится
 * от имени пользователя токена, чужая → 404, ADMIN-токен видит всё, scope-токен → 403 как по заголовку.
 * Precedence строгая и проверяется реальным заголовком (не @WithMockUser): «Bearer невалидный» +
 * валидный `?token=` → 401 (query не подхватывается), валидный Bearer + валидный query → 200 от
 * имени Bearer-пользователя; истёкший между validate и parse query-токен → 401, а не 500.
 * [JwtService]/[UserRepository] замоканы — они нужны только этому пути.
 *
 * Лимиты Этапа 5 (дефолтный конфиг контекста: 8 стримов на пользователя, 32 суммарно): открытые
 * стримы держатся на latch (RUNNING, пока замкнут; CANCELLED после), поэтому «8 параллельных»,
 * «девятый получает 503» и «33-й получает 503» — не тайминговые допущения, а состояние мока.
 * Таймаут и дисконнект контейнера эмулируются стрельбой AsyncListener'а из MockAsyncContext —
 * именно его регистрирует StandardServletAsyncWebRequest в реальном контейнере.
 */
@SpringBootTest
@AutoConfigureMockMvc
class JobEventsControllerTest {

    @Autowired
    private lateinit var mockMvc: MockMvc

    @MockitoBean
    private lateinit var jobService: JobService

    @MockitoBean
    private lateinit var jwtService: JwtService

    // Нужен JwtAuthenticationFilter (header-путь) и контроллеру для `?token=`.
    @MockitoBean
    private lateinit var userRepository: UserRepository

    private val jobId = UUID.randomUUID()

    @Test
    fun `events without authentication is 401`() {
        mockMvc.get("/api/jobs/$jobId/events") {
            accept = MediaType.TEXT_EVENT_STREAM
        }.andExpect {
            status { isUnauthorized() }
        }
    }

    @Test
    fun `events with blank query token are 401 with empty body`() {
        mockMvc.get("/api/jobs/$jobId/events") {
            accept = MediaType.TEXT_EVENT_STREAM
            param("token", "   ")
        }.andExpect {
            status { isUnauthorized() }
            content { string("") }
        }

        verify(jobService, never()).get(any(), any(), any())
    }

    @Test
    fun `events with invalid query token are 401 with empty body`() {
        // Как реальный JwtService на битой подписи: parseToken бросает, контроллер гасит это в 401.
        whenever(jwtService.parseToken("bad")).thenThrow(JwtException("bad"))

        mockMvc.get("/api/jobs/$jobId/events") {
            accept = MediaType.TEXT_EVENT_STREAM
            param("token", "bad")
        }.andExpect {
            status { isUnauthorized() }
            content { string("") }
        }

        verify(jobService, never()).get(any(), any(), any())
    }

    @Test
    fun `events with query token of unknown user are 401`() {
        whenever(jwtService.parseToken("t")).thenReturn(
            ParsedJwt(username = "ghost", scope = null, expiresAt = Instant.now().plusSeconds(60))
        )
        whenever(userRepository.findByUsername("ghost")).thenReturn(null)

        mockMvc.get("/api/jobs/$jobId/events") {
            accept = MediaType.TEXT_EVENT_STREAM
            param("token", "t")
        }.andExpect {
            status { isUnauthorized() }
            content { string("") }
        }

        verify(jobService, never()).get(any(), any(), any())
    }

    @Test
    fun `events with scoped query token are 403 like the bearer path`() {
        // По заголовку такой токен отсекает ScopedJwtAuthorizationFilter; query-путь обязан быть не шире.
        stubQueryUser("scoped", "alice", UserRole.ADMIN, scope = JwtScopes.JOBS_CANCEL)

        mockMvc.get("/api/jobs/$jobId/events") {
            accept = MediaType.TEXT_EVENT_STREAM
            param("token", "scoped")
        }.andExpect {
            status { isForbidden() }
            content { string("") }
        }

        verify(jobService, never()).get(any(), any(), any())
    }

    @Test
    fun `events with valid query token stream own job as the token user`() {
        stubQueryUser("ok", "alice", UserRole.READER)
        whenever(jobService.get(eq(jobId), eq("alice"), eq(false)))
            .thenReturn(jobResponse(jobId, JobStatus.SUCCEEDED, progress = JobProgress(5, 5, 0)))

        val mvcResult = startStream(token = "ok")
        awaitStreamEnd(mvcResult)

        mockMvc.perform(MockMvcRequestBuilders.asyncDispatch(mvcResult))
            .andExpect(status().isOk())
            .andExpect(content().contentTypeCompatibleWith(MediaType.TEXT_EVENT_STREAM))
        val body = mvcResult.response.contentAsString
        assertThat(body.countOf("event:snapshot")).isEqualTo(1)
        assertThat(body.countOf("event:end")).isEqualTo(1)
        assertThat(body).contains("\"status\":\"SUCCEEDED\"")

        // identity — из токена, не из SecurityContext (он пуст): READER, не ADMIN
        verify(jobService).get(eq(jobId), eq("alice"), eq(false))
    }

    @Test
    fun `events with valid query token for foreign job are 404`() {
        stubQueryUser("ok", "alice", UserRole.READER)
        whenever(jobService.get(eq(jobId), eq("alice"), eq(false)))
            .thenThrow(NotFoundException("Job not found"))

        mockMvc.get("/api/jobs/$jobId/events") {
            accept = MediaType.TEXT_EVENT_STREAM
            param("token", "ok")
        }.andExpect {
            status { isNotFound() }
            content { string("") }
        }

        verify(jobService).get(eq(jobId), eq("alice"), eq(false))
    }

    @Test
    fun `events with admin query token read as admin`() {
        stubQueryUser("root-token", "root", UserRole.ADMIN)
        whenever(jobService.get(eq(jobId), eq("root"), eq(true)))
            .thenReturn(jobResponse(jobId, JobStatus.CANCELLED))

        val mvcResult = startStream(token = "root-token")
        awaitStreamEnd(mvcResult)
        mockMvc.perform(MockMvcRequestBuilders.asyncDispatch(mvcResult)).andExpect(status().isOk())
        assertThat(mvcResult.response.contentAsString).contains("\"status\":\"CANCELLED\"")

        verify(jobService).get(eq(jobId), eq("root"), eq(true))
    }

    @Test
    @WithMockUser(username = "user", roles = ["READER"])
    fun `bearer authentication wins over a query token`() {
        // Токен другого (ADMIN) пользователя при валидном Bearer игнорируется — как у tree-SSE.
        stubQueryUser("mallory-token", "mallory", UserRole.ADMIN)
        whenever(jobService.get(eq(jobId), eq("user"), eq(false)))
            .thenReturn(jobResponse(jobId, JobStatus.CANCELLED))

        val mvcResult = startStream(token = "mallory-token")
        awaitStreamEnd(mvcResult)
        mockMvc.perform(MockMvcRequestBuilders.asyncDispatch(mvcResult)).andExpect(status().isOk())

        verify(jobService).get(eq(jobId), eq("user"), eq(false))
        verify(jobService, never()).get(any(), eq("mallory"), any())
    }

    @Test
    fun `invalid bearer header is 401 even with a valid query token`() {
        // Реальный заголовок (не @WithMockUser): JwtAuthenticationFilter не аутентифицировал
        // «Bearer bad» и молча пропустил запрос дальше по permitAll с пустым SecurityContext.
        // Валидный ?token= (ADMIN другого пользователя) обязан НЕ подхватиться — иначе невалидный
        // Bearer маскировался бы любым чужим query-токеном. Валидность явная по любой мере
        // (validate и parse): тест не должен зависеть от того, какой из них вызывает контроллер.
        whenever(jwtService.validateToken("bad")).thenReturn(false)
        whenever(jwtService.validateToken("mallory-token")).thenReturn(true)
        stubQueryUser("mallory-token", "mallory", UserRole.ADMIN)

        mockMvc.get("/api/jobs/$jobId/events") {
            accept = MediaType.TEXT_EVENT_STREAM
            header(HttpHeaders.AUTHORIZATION, "Bearer bad")
            param("token", "mallory-token")
        }.andExpect {
            status { isUnauthorized() }
            content { string("") }
            request { asyncNotStarted() }
        }

        verify(jobService, never()).get(any(), any(), any())
        verify(jwtService, never()).parseToken("mallory-token")
    }

    @Test
    fun `valid bearer header wins over a valid query token`() {
        // Оба токена валидны, личности разные: Bearer = bob (READER), ?token= = mallory (ADMIN).
        // Стрим идёт от имени Bearer-пользователя: identity из SecurityContext, query игнорируется.
        whenever(jwtService.validateToken("bob-token")).thenReturn(true)
        whenever(jwtService.parseToken("bob-token")).thenReturn(
            ParsedJwt(username = "bob", scope = null, expiresAt = Instant.now().plusSeconds(60))
        )
        whenever(userRepository.findByUsername("bob")).thenReturn(
            User(username = "bob", email = "bob@b", passwordHash = "x", role = UserRole.READER)
        )
        stubQueryUser("mallory-token", "mallory", UserRole.ADMIN)
        whenever(jobService.get(eq(jobId), eq("bob"), eq(false)))
            .thenReturn(jobResponse(jobId, JobStatus.CANCELLED))

        val mvcResult = startStream(bearer = "bob-token", token = "mallory-token")
        awaitStreamEnd(mvcResult)
        mockMvc.perform(MockMvcRequestBuilders.asyncDispatch(mvcResult)).andExpect(status().isOk())

        verify(jobService).get(eq(jobId), eq("bob"), eq(false))
        verify(jobService, never()).get(any(), eq("mallory"), any())
        verify(jwtService, never()).parseToken("mallory-token")
    }

    @Test
    fun `query token that expires between validate and parse is 401 not 500`() {
        // Раньше: validateToken → true, затем parseToken бросал ExpiredJwtException (токен истёк между
        // вызовами) — необработанным, 500/406 вместо 401. Теперь единственный guard вокруг parse.
        whenever(jwtService.validateToken("expiring")).thenReturn(true)
        whenever(jwtService.parseToken("expiring")).thenThrow(ExpiredJwtException(null, null, "expired"))

        mockMvc.get("/api/jobs/$jobId/events") {
            accept = MediaType.TEXT_EVENT_STREAM
            param("token", "expiring")
        }.andExpect {
            status { isUnauthorized() }
            content { string("") }
            request { asyncNotStarted() }
        }

        verify(jobService, never()).get(any(), any(), any())
    }

    @Test
    @WithMockUser(username = "user", roles = ["READER"])
    fun `foreign job events are 404 with empty body`() {
        whenever(jobService.get(eq(jobId), eq("user"), eq(false)))
            .thenThrow(NotFoundException("Job not found"))

        mockMvc.get("/api/jobs/$jobId/events") {
            accept = MediaType.TEXT_EVENT_STREAM
        }.andExpect {
            status { isNotFound() }
            content { string("") }
        }

        // чтение идёт через тот же JobService.get, что и GET /api/jobs/{id}
        verify(jobService).get(eq(jobId), eq("user"), eq(false))
    }

    @Test
    @WithMockUser(username = "admin", roles = ["ADMIN"])
    fun `terminal job at subscribe sends one snapshot plus end and completes the stream`() {
        whenever(jobService.get(eq(jobId), eq("admin"), eq(true)))
            .thenReturn(jobResponse(jobId, JobStatus.SUCCEEDED, progress = JobProgress(5, 5, 0)))

        val mvcResult = startStream()
        awaitStreamEnd(mvcResult)

        mockMvc.perform(MockMvcRequestBuilders.asyncDispatch(mvcResult))
            .andExpect(status().isOk())
            .andExpect(content().contentTypeCompatibleWith(MediaType.TEXT_EVENT_STREAM))
        val body = mvcResult.response.contentAsString
        assertThat(body.countOf("event:snapshot")).isEqualTo(1)
        assertThat(body.countOf("event:end")).isEqualTo(1)
        assertThat(body).contains("\"status\":\"SUCCEEDED\"")

        // завершённая задача не поллится: единственный get — на подписке, стрим не висит
        verify(jobService, times(1)).get(eq(jobId), eq("admin"), eq(true))
    }

    @Test
    @WithMockUser(username = "user", roles = ["READER"])
    fun `subscriber sees RUNNING to CANCELLED transition and the stream ends`() {
        whenever(jobService.get(eq(jobId), eq("user"), eq(false)))
            .thenReturn(
                jobResponse(jobId, JobStatus.RUNNING, progress = JobProgress(10, 3, 0)),
                jobResponse(jobId, JobStatus.CANCELLED, progress = JobProgress(10, 3, 0))
            )

        val mvcResult = startStream()
        awaitStreamEnd(mvcResult)

        mockMvc.perform(MockMvcRequestBuilders.asyncDispatch(mvcResult))
            .andExpect(status().isOk())
            .andExpect(content().contentTypeCompatibleWith(MediaType.TEXT_EVENT_STREAM))
        val body = mvcResult.response.contentAsString
        // два снапшота (RUNNING → CANCELLED) + end; переход виден подписчику
        assertThat(body.countOf("event:snapshot")).isEqualTo(2)
        assertThat(body.countOf("event:end")).isEqualTo(1)
        assertThat(body).contains("\"status\":\"RUNNING\"")
        assertThat(body).contains("\"status\":\"CANCELLED\"")
    }

    @Test
    @WithMockUser(username = "user", roles = ["READER"])
    fun `quiet job sends keepalive comments between ticks before the terminal transition`() {
        whenever(jobService.get(eq(jobId), eq("user"), eq(false)))
            .thenReturn(
                jobResponse(jobId, JobStatus.RUNNING),
                jobResponse(jobId, JobStatus.RUNNING),
                jobResponse(jobId, JobStatus.SUCCEEDED, progress = JobProgress(1, 1, 0))
            )

        val mvcResult = startStream()
        awaitStreamEnd(mvcResult)

        val body = mvcResult.response.contentAsString
        // тик без изменений → комментарий-keepalive против прокси-таймаутов; стрим закрывается end'ом
        assertThat(body).contains(":keepalive")
        assertThat(body.countOf("event:end")).isEqualTo(1)
        mockMvc.perform(MockMvcRequestBuilders.asyncDispatch(mvcResult))
            .andExpect(status().isOk())
    }

    @Test
    @WithMockUser(username = "crowd", roles = ["READER"])
    fun `ninth parallel stream for one user is 503 with Retry-After and slots free up when streams end`() {
        // 8 стримов держатся открытыми (RUNNING), пока замкнём latch; после — CANCELLED, каждый закрывается
        val finish = CountDownLatch(1)
        whenever(jobService.get(any(), eq("crowd"), eq(false))).thenAnswer { invocation ->
            jobResponse(invocation.getArgument(0), if (finish.count == 0L) JobStatus.CANCELLED else JobStatus.RUNNING)
        }
        val open = (1..8).map { startStream(UUID.randomUUID()) }
        var bystander: MvcResult? = null

        try {
            // лимит по умолчанию 8: девятый для того же пользователя — 503 + Retry-After, без тела, без async
            mockMvc.get("/api/jobs/${UUID.randomUUID()}/events") {
                accept = MediaType.TEXT_EVENT_STREAM
            }.andExpect {
                status { isServiceUnavailable() }
                header { string("Retry-After", "5") }
                content { string("") }
                request { asyncNotStarted() }
            }

            // лимит персональный: другой пользователь в это же время стрим открывает
            whenever(jobService.get(any(), eq("bystander"), eq(false)))
                .thenReturn(jobResponse(UUID.randomUUID(), JobStatus.CANCELLED))
            bystander = startStream(UUID.randomUUID(), username = "bystander")
        } finally {
            finish.countDown()
            open.forEach {
                awaitStreamEnd(it)
                mockMvc.perform(MockMvcRequestBuilders.asyncDispatch(it)).andExpect(status().isOk())
            }
            bystander?.let {
                awaitStreamEnd(it)
                mockMvc.perform(MockMvcRequestBuilders.asyncDispatch(it)).andExpect(status().isOk())
            }
        }

        // все 8 закрылись — onCompletion/выход поллера сняли слоты, следующий стрим снова допускается
        val again = startStream(UUID.randomUUID())
        awaitStreamEnd(again)
        mockMvc.perform(MockMvcRequestBuilders.asyncDispatch(again)).andExpect(status().isOk())
        assertThat(again.response.contentAsString).contains("\"status\":\"CANCELLED\"")
    }

    @Test
    @WithMockUser(username = "expired", roles = ["READER"])
    fun `container timeout closes the streams and frees the per-user slots`() {
        val open = openHeldStreams("expired")

        // Контейнерный таймаут (sseTimeoutSeconds в проде): StandardServletAsyncWebRequest слушает
        // AsyncContext — стреляем его onTimeout по каждому стриму, как это сделал бы Tomcat.
        open.forEach { result ->
            val asyncContext = result.request.asyncContext as MockAsyncContext
            asyncContext.listeners.forEach { it.onTimeout(AsyncEvent(asyncContext)) }
        }

        // Все 8 слотов сняты синхронно (onTimeout → release): девятый тому же пользователю допускается
        assertFreshStreamAdmitted("expired")
    }

    @Test
    @WithMockUser(username = "flaky", roles = ["READER"])
    fun `client disconnect closes the streams and frees the per-user slots`() {
        val open = openHeldStreams("flaky")

        // Дисконнект клиента: контейнер сообщит onError с IOException по каждому стриму
        open.forEach { result ->
            val asyncContext = result.request.asyncContext as MockAsyncContext
            asyncContext.listeners.forEach {
                it.onError(AsyncEvent(asyncContext, result.request, result.response, IOException("client gone")))
            }
        }

        // Все 8 слотов сняты (onError → release): девятый тому же пользователю допускается
        assertFreshStreamAdmitted("flaky")
    }

    @Test
    @WithMockUser(username = "twice", roles = ["READER"])
    fun `slot is released exactly once so the per-user counter is zero again after streams end`() {
        // Дискриминирует двойной декремент: слот снимают и выход поллера (finally), и onCompletion
        // контейнера (после asyncDispatch). Безусловный decrement вместо compareAndSet уводил бы счётчик
        // в минус (8 закрытых → −8), и вторая восьмёрка лишь вернула бы его в 0 — девятый был бы допущен.
        val held = AtomicBoolean(true)
        whenever(jobService.get(any(), eq("twice"), eq(false))).thenAnswer { invocation ->
            jobResponse(invocation.getArgument(0), if (held.get()) JobStatus.RUNNING else JobStatus.CANCELLED)
        }
        val firstIds = (1..8).map { UUID.randomUUID() }
        val first = firstIds.map { startStream(it) }

        held.set(false)
        first.forEach { endStream(it) }
        awaitPollersExit(firstIds)

        // Счётчик обязан быть ровно 0: вторая восьмёрка допускается целиком, девятый — 503
        held.set(true)
        val second = (1..8).map { startStream(UUID.randomUUID()) }
        try {
            expectTooManyStreams("twice")
        } finally {
            held.set(false)
            second.forEach { endStream(it) }
        }
    }

    @Test
    @WithMockUser(username = "crowd-5", roles = ["READER"])
    fun `thirty third stream across users is 503 while every user is within the per-user limit`() {
        // 4 пользователя × 8 (персональный лимит) = 32 = sseMaxStreamsTotal по умолчанию: 33-й стрим,
        // пятому пользователю — 503 + Retry-After. Персональный лимит действует и до глобального.
        val held = AtomicBoolean(true)
        val users = (1..4).map { "crowd-$it" }
        whenever(jobService.get(any(), any(), eq(false))).thenAnswer { invocation ->
            jobResponse(invocation.getArgument(0), if (held.get()) JobStatus.RUNNING else JobStatus.CANCELLED)
        }
        val open = users.flatMap { user -> (1..8).map { startStream(UUID.randomUUID(), username = user) } }
        try {
            assertThat(open).hasSize(32)
            expectTooManyStreams(users[0]) // 9-й первому пользователю — персональный лимит
            expectTooManyStreams("crowd-5") // 33-й суммарно — глобальный лимит
        } finally {
            held.set(false)
            open.forEach { endStream(it) }
        }

        // все 32 закрылись — глобальный счётчик свободен: пятому пользователю снова можно
        assertFreshStreamAdmitted("crowd-5")
    }

    /** 8 открытых RUNNING-стримов пользователя (лимит по умолчанию): каждый занял слот, поллеры тикают. */
    private fun openHeldStreams(username: String, count: Int = 8): List<MvcResult> {
        whenever(jobService.get(any(), eq(username), eq(false))).thenAnswer { invocation ->
            jobResponse(invocation.getArgument(0), JobStatus.RUNNING)
        }
        return (1..count).map { startStream(UUID.randomUUID()) }
    }

    private fun startStream(
        id: UUID = jobId,
        username: String? = null,
        token: String? = null,
        bearer: String? = null
    ): MvcResult {
        val builder = MockMvcRequestBuilders.get("/api/jobs/$id/events").accept(MediaType.TEXT_EVENT_STREAM)
        if (username != null) builder.with(SecurityMockMvcRequestPostProcessors.user(username).roles("READER"))
        if (token != null) builder.param("token", token) // query-token fallback
        // Реальный Authorization-заголовок: аутентифицирует JwtAuthenticationFilter (Bearer-путь).
        if (bearer != null) builder.header(HttpHeaders.AUTHORIZATION, "Bearer $bearer")
        return mockMvc.perform(builder)
            .andExpect(MockMvcResultMatchers.request().asyncStarted())
            .andReturn()
    }

    /**
     * Валидный `?token=` для [username] с ролью [role] (шаги контроллера — как JwtAuthenticationFilter:
     * parse → пользователь из БД); [scope] — для scoped-токенов. Отдельного validateToken нет:
     * контроллер парсит один раз под runCatching.
     */
    private fun stubQueryUser(token: String, username: String, role: UserRole, scope: String? = null) {
        whenever(jwtService.parseToken(token)).thenReturn(
            ParsedJwt(username = username, scope = scope, expiresAt = Instant.now().plusSeconds(60))
        )
        whenever(userRepository.findByUsername(username)).thenReturn(
            User(username = username, email = "$username@b", passwordHash = "x", role = role)
        )
    }

    /** Стрим закрылся: `end` в теле, асинхронная фаза MVC доведена до конца (dispatch → onCompletion). */
    private fun endStream(mvcResult: MvcResult) {
        awaitStreamEnd(mvcResult)
        mockMvc.perform(MockMvcRequestBuilders.asyncDispatch(mvcResult)).andExpect(status().isOk())
    }

    /** Лимит (персональный или глобальный): 503 + Retry-After, без тела, без async. */
    private fun expectTooManyStreams(username: String) {
        mockMvc.perform(
            MockMvcRequestBuilders.get("/api/jobs/${UUID.randomUUID()}/events")
                .accept(MediaType.TEXT_EVENT_STREAM)
                .with(SecurityMockMvcRequestPostProcessors.user(username).roles("READER"))
        )
            .andExpect(status().isServiceUnavailable)
            .andExpect(header().string(HttpHeaders.RETRY_AFTER, "5"))
            .andExpect(content().string(""))
            .andExpect(MockMvcResultMatchers.request().asyncNotStarted())
    }

    /**
     * Поллеры стримов (daemon-потоки `job-events-{id}`) вышли: их finally с release() выполнен, а не
     * «выполнится когда-нибудь» — иначе второй декремент мог бы проскочить уже после проверки ниже.
     */
    private fun awaitPollersExit(ids: List<UUID>, timeoutMs: Long = 10_000) {
        val names = ids.map { "job-events-$it" }.toSet()
        val deadline = System.currentTimeMillis() + timeoutMs
        while (Thread.getAllStackTraces().keys.any { it.name in names }) {
            assertThat(System.currentTimeMillis()).isLessThan(deadline)
            Thread.sleep(10)
        }
    }

    /**
     * Терминальная задача → снапшот + end сразу: доказывает, что стрим допущен (не 503) и закрылся.
     * Более поздний точный stub перекрывает общий any()-stub открытых стримов.
     */
    private fun assertFreshStreamAdmitted(username: String) {
        val freshId = UUID.randomUUID()
        whenever(jobService.get(eq(freshId), eq(username), eq(false))).thenReturn(jobResponse(freshId, JobStatus.CANCELLED))
        val again = startStream(freshId)
        awaitStreamEnd(again)
        mockMvc.perform(MockMvcRequestBuilders.asyncDispatch(again)).andExpect(status().isOk())
        assertThat(again.response.contentAsString).contains("\"status\":\"CANCELLED\"")
    }

    /**
     * Latch-семантика: ждём появления `event:end` в теле стрима, затем фактического завершения
     * асинхронной фазы MVC. complete() прилетает через мкс после send(end), поэтому одного
     * «end в теле» мало: asyncDispatch до завершения фазы падает по таймауту dispatch-latch
     * ('async not complete', периодический флейк). [MvcResult.getAsyncResult] блокируется на
     * latch'е завершения MVC — том же, на котором стоит asyncDispatch, — так что после нас он
     * не ждёт и не падает. Никаких тайминговых допущений: статусы отдаёт детерминированный мок,
     * а сигналы — реальный байт стрима и dispatch-latch MVC.
     */
    private fun awaitStreamEnd(mvcResult: MvcResult, timeoutMs: Long = 10_000) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!mvcResult.response.contentAsString.contains("event:end")) {
            assertThat(System.currentTimeMillis()).isLessThan(deadline)
            Thread.sleep(10)
        }
        mvcResult.getAsyncResult(maxOf(1, deadline - System.currentTimeMillis()))
    }

    private fun String.countOf(fragment: String): Int = split(fragment).size - 1

    private fun jobResponse(
        id: UUID,
        status: JobStatus,
        progress: JobProgress = JobProgress(0, 0, 0)
    ) = JobResponse(
        id = id,
        type = JobType.REINDEX_ALL,
        status = status,
        cancelRequested = false,
        ownerUsername = "user",
        progress = progress,
        currentItem = null,
        createdAt = Instant.parse("2026-12-20T00:00:00Z"),
        startedAt = null,
        finishedAt = null,
        error = null,
        result = null,
        perItemErrors = null
    )
}
