package com.mdwiki.controller

import com.mdwiki.config.JobsRunnerConfig
import com.mdwiki.dto.JobProgress
import com.mdwiki.dto.JobResponse
import com.mdwiki.model.JobStatus
import com.mdwiki.model.JobType
import com.mdwiki.repository.UserRepository
import com.mdwiki.service.JobService
import com.mdwiki.service.JwtService
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.springframework.http.HttpStatus
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.security.authentication.TestingAuthenticationToken
import org.springframework.security.core.Authentication
import org.springframework.security.core.context.SecurityContextHolder
import tools.jackson.databind.json.JsonMapper
import java.time.Instant
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Конфигурация SSE-стрима без MVC: таймаут emitter'а — из [JobsRunnerConfig.sseTimeoutSeconds]
 * (конечный таймаут вместо «вечного» 0), в мс. Терминальная задача на подписке — без поллера.
 * Лимиты — на маленьком конфиге, где персональный и глобальный счётчики расходятся.
 * Query-token fallback (`?token=`, Этап 7) здесь не тестируется — все вызовы с готовым Authentication.
 */
class JobEventsControllerConfigTest {

    private val jobService: JobService = mock()
    private val wire: JsonMapper = JsonMapper.builder().build()
    /** Только `?token=`-путь, которого в этих тестах нет (Authentication передан явно). */
    private val jwtService: JwtService = mock()
    private val userRepository: UserRepository = mock()
    private val jobId = UUID.randomUUID()
    private val auth = TestingAuthenticationToken("user", "n/a", "ROLE_READER")

    @BeforeEach
    fun setUp() {
        SecurityContextHolder.getContext().authentication = auth
    }

    @AfterEach
    fun cleanUp() {
        SecurityContextHolder.clearContext()
    }

    /** Bearer-путь без query-токена: `events(id, token = null, auth, request)`; Authorization-заголовка нет. */
    private fun JobEventsController.events(id: UUID, auth: Authentication) =
        events(id, null, auth, MockHttpServletRequest())

    @Test
    fun `emitter timeout defaults to 1800 seconds`() {
        whenever(jobService.get(jobId, "user", false)).thenReturn(jobResponse(JobStatus.SUCCEEDED))
        val controller = JobEventsController(jobService, wire, JobsRunnerConfig(), jwtService, userRepository)

        val emitter = controller.events(jobId, auth).body!!

        assertThat(emitter.timeout).isEqualTo(1800_000L)
    }

    @Test
    fun `emitter timeout follows sseTimeoutSeconds`() {
        whenever(jobService.get(jobId, "user", false)).thenReturn(jobResponse(JobStatus.CANCELLED))
        val controller = JobEventsController(
            jobService, wire, JobsRunnerConfig(sseTimeoutSeconds = 42), jwtService, userRepository
        )

        val emitter = controller.events(jobId, auth).body!!

        assertThat(emitter.timeout).isEqualTo(42_000L)
    }

    @Test
    fun `exception before the poller starts releases both the personal and the total slot`() {
        // JacksonException в Jackson 3 — RuntimeException: не ловится как IOException и выходит из events()
        // уже после acquireStream. Слот, не снятый при таком исключении, занимался навсегда: лимиты 1/1.
        val controller = JobEventsController(
            jobService, FlakyWire(failures = 1), JobsRunnerConfig(sseMaxStreamsPerUser = 1, sseMaxStreamsTotal = 1),
            jwtService, userRepository
        )
        whenever(jobService.get(jobId, "user", false)).thenReturn(jobResponse(JobStatus.CANCELLED))

        val failed = runCatching { controller.events(jobId, auth) }.exceptionOrNull()
        assertThat(failed).isInstanceOf(IllegalArgumentException::class.java)

        // оба слота свободны: тот же пользователь снова допускается (занятый слот дал бы 503)
        assertThat(controller.events(jobId, auth).statusCode).isEqualTo(HttpStatus.OK)
    }

    @Test
    fun `global limit rejects another user once the total is reached without charging his personal counter`() {
        // Персональный 2, глобальный 3: A занимает 2, B — 1 → 3; C отклоняется по глобальному. Отказ обязан
        // вернуть и персональный инкремент C — иначе после пары отказов C упирался бы в персональный лимит
        // раньше, чем глобальный освободится.
        val controller = JobEventsController(
            jobService, wire, JobsRunnerConfig(sseMaxStreamsPerUser = 2, sseMaxStreamsTotal = 3),
            jwtService, userRepository
        )
        val held = AtomicBoolean(true)
        whenever(jobService.get(any(), any(), any())).thenAnswer { invocation ->
            val id: UUID = invocation.getArgument(0)
            jobResponse(if (held.get()) JobStatus.RUNNING else JobStatus.CANCELLED, id)
        }
        val alice = TestingAuthenticationToken("alice", "n/a", "ROLE_READER")
        val bob = TestingAuthenticationToken("bob", "n/a", "ROLE_READER")
        val carol = TestingAuthenticationToken("carol", "n/a", "ROLE_READER")

        val openIds = listOf(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID())
        val openers = listOf(alice, alice, bob)
        assertThat(openIds.zip(openers) { id, who -> controller.events(id, who).statusCode })
            .containsOnly(HttpStatus.OK)
        repeat(3) { assertThat(controller.events(UUID.randomUUID(), carol).statusCode).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE) }
        // персональный лимит при этом действует сам по себе: третий стрим A — 503
        assertThat(controller.events(UUID.randomUUID(), alice).statusCode).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE)

        held.set(false) // поллеры видят CANCELLED на следующем тике и снимают слоты
        awaitPollersExit(openIds)

        // глобальный свободен, а персональный счётчик C не накручен отказами: два допускаются, третий — 503
        held.set(true)
        val carolIds = listOf(UUID.randomUUID(), UUID.randomUUID())
        assertThat(carolIds.map { controller.events(it, carol).statusCode }).containsOnly(HttpStatus.OK)
        assertThat(controller.events(UUID.randomUUID(), carol).statusCode).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE)
        held.set(false)
        awaitPollersExit(carolIds)
    }

    /** Поллеры стримов (daemon-потоки `job-events-{id}`) вышли — их finally с release() выполнен. */
    private fun awaitPollersExit(ids: List<UUID>, timeoutMs: Long = 10_000) {
        val names = ids.map { "job-events-$it" }.toSet()
        val deadline = System.currentTimeMillis() + timeoutMs
        while (Thread.getAllStackTraces().keys.any { it.name in names }) {
            assertThat(System.currentTimeMillis()).isLessThan(deadline)
            Thread.sleep(10)
        }
    }

    /** JsonMapper, у которого первые [failures] сериализаций падают RuntimeException'ом — как JacksonException в Jackson 3. */
    private class FlakyWire(private var failures: Int) : JsonMapper() {
        override fun writeValueAsString(value: Any?): String {
            if (failures-- > 0) throw IllegalArgumentException("wire exploded")
            return super.writeValueAsString(value)
        }
    }

    private fun jobResponse(status: JobStatus, id: UUID = jobId) = JobResponse(
        id = id,
        type = JobType.REINDEX_ALL,
        status = status,
        cancelRequested = false,
        ownerUsername = "user",
        progress = JobProgress(0, 0, 0),
        currentItem = null,
        createdAt = Instant.parse("2026-12-20T00:00:00Z"),
        startedAt = null,
        finishedAt = null,
        error = null,
        result = null,
        perItemErrors = null
    )
}
