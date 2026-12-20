package com.mdwiki.controller

import com.mdwiki.dto.JobProgress
import com.mdwiki.dto.JobResponse
import com.mdwiki.error.NotFoundException
import com.mdwiki.model.JobStatus
import com.mdwiki.model.JobType
import com.mdwiki.service.JobService
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.mockito.kotlin.eq
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.http.MediaType
import org.springframework.security.test.context.support.WithMockUser
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.MvcResult
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.content
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import java.time.Instant
import java.util.UUID

/**
 * SSE `/api/jobs/{id}/events`: RBAC идентичен GET /api/jobs/{id} (чужая/несуществующая → 404),
 * первый снапшот — сразу, переход RUNNING→CANCELLED виден подписчику, терминальная задача
 * закрывает стрим одним снапшотом + end. Ожидание — по факту завершения асинхронного запроса
 * (emitter.complete() снимает asyncStarted, ждём его бounded-поллингом — latch-семантика,
 * не тайминг): мок [JobService] отдаёт статусы детерминированно, по порядку вызовов.
 */
@SpringBootTest
@AutoConfigureMockMvc
class JobEventsControllerTest {

    @Autowired
    private lateinit var mockMvc: MockMvc

    @MockitoBean
    private lateinit var jobService: JobService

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

    private fun startStream(): MvcResult =
        mockMvc.get("/api/jobs/$jobId/events") {
            accept = MediaType.TEXT_EVENT_STREAM
        }.andExpect {
            request { asyncStarted() }
        }.andReturn()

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
