package com.mdwiki.controller

import com.mdwiki.config.JobsRunnerConfig
import com.mdwiki.dto.JobProgress
import com.mdwiki.dto.JobResponse
import com.mdwiki.model.JobStatus
import com.mdwiki.model.JobType
import com.mdwiki.service.JobService
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.springframework.security.authentication.TestingAuthenticationToken
import org.springframework.security.core.context.SecurityContextHolder
import tools.jackson.databind.json.JsonMapper
import java.time.Instant
import java.util.UUID

/**
 * Конфигурация SSE-стрима без MVC: таймаут emitter'а — из [JobsRunnerConfig.sseTimeoutSeconds]
 * (конечный таймаут вместо «вечного» 0), в мс. Терминальная задача на подписке — без поллера.
 */
class JobEventsControllerConfigTest {

    private val jobService: JobService = mock()
    private val wire: JsonMapper = JsonMapper.builder().build()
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

    @Test
    fun `emitter timeout defaults to 1800 seconds`() {
        whenever(jobService.get(jobId, "user", false)).thenReturn(jobResponse(JobStatus.SUCCEEDED))
        val controller = JobEventsController(jobService, wire, JobsRunnerConfig())

        val emitter = controller.events(jobId, auth).body!!

        assertThat(emitter.timeout).isEqualTo(1800_000L)
    }

    @Test
    fun `emitter timeout follows sseTimeoutSeconds`() {
        whenever(jobService.get(jobId, "user", false)).thenReturn(jobResponse(JobStatus.CANCELLED))
        val controller = JobEventsController(jobService, wire, JobsRunnerConfig(sseTimeoutSeconds = 42))

        val emitter = controller.events(jobId, auth).body!!

        assertThat(emitter.timeout).isEqualTo(42_000L)
    }

    private fun jobResponse(status: JobStatus) = JobResponse(
        id = jobId,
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
