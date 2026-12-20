package com.mdwiki.controller

import com.mdwiki.dto.JobPerItemError
import com.mdwiki.dto.JobProgress
import com.mdwiki.dto.JobResponse
import com.mdwiki.error.ConflictException
import com.mdwiki.error.NotFoundException
import com.mdwiki.model.Job
import com.mdwiki.model.JobStatus
import com.mdwiki.model.JobType
import com.mdwiki.service.JobService
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.eq
import org.mockito.kotlin.isNull
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.http.MediaType
import org.springframework.security.test.context.support.WithMockUser
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import java.time.Instant
import java.util.UUID

/**
 * REST `/api/jobs` (стиль TaskControllerTest): RBAC зеркально существующим эндпоинтам —
 * создание ADMIN (как все /api/sync), список/чтение/отмена READER+ (как /api/tasks/open);
 * семантика сервиса (404 чужая задача, 409 завершённая) проверена в JobServiceTest.
 */
@SpringBootTest
@AutoConfigureMockMvc
class JobControllerTest {

    @Autowired private lateinit var mockMvc: MockMvc
    @MockitoBean private lateinit var jobService: JobService

    private val jobId = UUID.randomUUID()

    @Test
    @WithMockUser(username = "admin", roles = ["ADMIN"])
    fun `POST jobs returns 202 with Location and JobResponse for ADMIN`() {
        val response = jobResponse(jobId, JobStatus.QUEUED)
        whenever(jobService.create(eq(JobType.REINDEX_ALL), any(), eq("admin"))).thenReturn(
            Job(id = jobId, type = JobType.REINDEX_ALL, ownerUsername = "admin")
        )
        whenever(jobService.get(eq(jobId), eq("admin"), eq(true))).thenReturn(response)

        mockMvc.post("/api/jobs") {
            contentType = MediaType.APPLICATION_JSON
            content = """{"type": "REINDEX_ALL"}"""
        }.andExpect {
            status { isAccepted() }
            header { string("Location", "/api/jobs/$jobId") }
            jsonPath("$.id") { value(jobId.toString()) }
            jsonPath("$.type") { value("REINDEX_ALL") }
            jsonPath("$.status") { value("QUEUED") }
        }
    }

    @Test
    @WithMockUser(username = "admin", roles = ["ADMIN"])
    fun `POST jobs passes request params through to jobService create`() {
        whenever(jobService.create(eq(JobType.REINDEX_ALL), eq(mapOf("source" to "wiki", "dryRun" to true)), eq("admin")))
            .thenReturn(Job(id = jobId, type = JobType.REINDEX_ALL, ownerUsername = "admin"))
        whenever(jobService.get(eq(jobId), eq("admin"), eq(true))).thenReturn(jobResponse(jobId, JobStatus.QUEUED))

        mockMvc.post("/api/jobs") {
            contentType = MediaType.APPLICATION_JSON
            content = """{"type": "REINDEX_ALL", "params": {"source": "wiki", "dryRun": true}}"""
        }.andExpect {
            status { isAccepted() }
        }

        // passthrough: контроллер передаёт ровно ту карту params, что пришла в POST
        verify(jobService).create(eq(JobType.REINDEX_ALL), eq(mapOf("source" to "wiki", "dryRun" to true)), eq("admin"))
    }

    @Test
    @WithMockUser(username = "user", roles = ["READER"])
    fun `GET jobs list passes limit through to the service verbatim`() {
        whenever(jobService.list(eq("user"), eq(false), isNull(), eq(1))).thenReturn(emptyList())
        whenever(jobService.list(eq("user"), eq(false), isNull(), eq(201))).thenReturn(emptyList())

        mockMvc.get("/api/jobs?limit=1").andExpect { status { isOk() } }
        mockMvc.get("/api/jobs?limit=201").andExpect { status { isOk() } }

        // граница limit=1 и за верхней границей (201): контроллер не режет limit сам —
        // окно 1..200 держит JobService.list через coerceIn (пиннуто в JobServiceTest)
        verify(jobService).list(eq("user"), eq(false), isNull(), eq(1))
        verify(jobService).list(eq("user"), eq(false), isNull(), eq(201))
    }

    @Test
    @WithMockUser(username = "editor", roles = ["EDITOR"])
    fun `POST jobs is forbidden for non-ADMIN - mirrors POST api sync reindex`() {
        mockMvc.post("/api/jobs") {
            contentType = MediaType.APPLICATION_JSON
            content = """{"type": "REINDEX_ALL"}"""
        }.andExpect {
            status { isForbidden() }
        }
        verifyNoInteractions(jobService)
    }

    @Test
    @WithMockUser(username = "admin", roles = ["ADMIN"])
    fun `POST jobs accepts FULL_SYNC type for ADMIN with 202 and Location`() {
        // REST-путь full sync как durable job: отдельный семантический эндпоинт не нужен — generic
        // POST /api/jobs валидирует type по enum'у, RBAC POST-ADMIN распространяется из SecurityConfig
        whenever(jobService.create(eq(JobType.FULL_SYNC), any(), eq("admin"))).thenReturn(
            Job(id = jobId, type = JobType.FULL_SYNC, ownerUsername = "admin")
        )
        whenever(jobService.get(eq(jobId), eq("admin"), eq(true)))
            .thenReturn(jobResponse(jobId, JobStatus.QUEUED, type = JobType.FULL_SYNC))

        mockMvc.post("/api/jobs") {
            contentType = MediaType.APPLICATION_JSON
            content = """{"type": "FULL_SYNC"}"""
        }.andExpect {
            status { isAccepted() }
            header { string("Location", "/api/jobs/$jobId") }
            jsonPath("$.id") { value(jobId.toString()) }
            jsonPath("$.type") { value("FULL_SYNC") }
            jsonPath("$.status") { value("QUEUED") }
        }
    }

    @Test
    @WithMockUser(username = "editor", roles = ["EDITOR"])
    fun `POST jobs with FULL_SYNC is forbidden for non-ADMIN`() {
        mockMvc.post("/api/jobs") {
            contentType = MediaType.APPLICATION_JSON
            content = """{"type": "FULL_SYNC"}"""
        }.andExpect {
            status { isForbidden() }
        }
        verifyNoInteractions(jobService)
    }

    @Test
    @WithMockUser(username = "admin", roles = ["ADMIN"])
    fun `POST jobs accepts BUNDLE_IMPORT with zipPath and targetFolderId params for ADMIN with 202`() {
        // REST-путь bundle import как durable job: отдельный эндпоинт не нужен — generic POST /api/jobs
        // (ADMIN в SecurityConfig) валидирует type по enum'у, params (zipPath на хосте api, опц. targetFolderId)
        // уходят в handler как есть. Синхронный POST /api/bundles/import остаётся для малых бандлов (multipart).
        val folderId = UUID.randomUUID().toString()
        val params = mapOf<String, Any?>("zipPath" to "/imports/book.zip", "targetFolderId" to folderId)
        whenever(jobService.create(eq(JobType.BUNDLE_IMPORT), eq(params), eq("admin"))).thenReturn(
            Job(id = jobId, type = JobType.BUNDLE_IMPORT, ownerUsername = "admin")
        )
        whenever(jobService.get(eq(jobId), eq("admin"), eq(true)))
            .thenReturn(jobResponse(jobId, JobStatus.QUEUED, type = JobType.BUNDLE_IMPORT))

        mockMvc.post("/api/jobs") {
            contentType = MediaType.APPLICATION_JSON
            content = """{"type": "BUNDLE_IMPORT", "params": {"zipPath": "/imports/book.zip", "targetFolderId": "$folderId"}}"""
        }.andExpect {
            status { isAccepted() }
            header { string("Location", "/api/jobs/$jobId") }
            jsonPath("$.id") { value(jobId.toString()) }
            jsonPath("$.type") { value("BUNDLE_IMPORT") }
            jsonPath("$.status") { value("QUEUED") }
        }
    }

    @Test
    @WithMockUser(username = "editor", roles = ["EDITOR"])
    fun `POST jobs with BUNDLE_IMPORT is forbidden for non-ADMIN - sync POST bundles import stays the EDITOR path`() {
        mockMvc.post("/api/jobs") {
            contentType = MediaType.APPLICATION_JSON
            content = """{"type": "BUNDLE_IMPORT", "params": {"zipPath": "/imports/book.zip"}}"""
        }.andExpect {
            status { isForbidden() }
        }
        verifyNoInteractions(jobService)
    }

    @Test
    @WithMockUser(username = "admin", roles = ["ADMIN"])
    fun `POST jobs rejects unknown and missing type with 400`() {
        mockMvc.post("/api/jobs") {
            contentType = MediaType.APPLICATION_JSON
            content = """{"type": "MYSTERY_TYPE"}"""
        }.andExpect {
            status { isBadRequest() }
        }

        mockMvc.post("/api/jobs") {
            contentType = MediaType.APPLICATION_JSON
            content = "{}"
        }.andExpect {
            status { isBadRequest() }
        }

        verifyNoInteractions(jobService)
    }

    @Test
    @WithMockUser(username = "user", roles = ["READER"])
    fun `GET jobs list honours status filter for READER`() {
        whenever(jobService.list(eq("user"), eq(false), eq(JobStatus.RUNNING), eq(50)))
            .thenReturn(listOf(jobResponse(jobId, JobStatus.RUNNING, cancelRequested = true)))

        mockMvc.get("/api/jobs?status=RUNNING").andExpect {
            status { isOk() }
            jsonPath("$[0].id") { value(jobId.toString()) }
            jsonPath("$[0].status") { value("RUNNING") }
            jsonPath("$[0].cancelRequested") { value(true) }
        }
    }

    @Test
    @WithMockUser(username = "user", roles = ["READER"])
    fun `GET job by id returns per-item errors to the owner`() {
        whenever(jobService.get(eq(jobId), eq("user"), eq(false))).thenReturn(
            jobResponse(
                jobId, JobStatus.SUCCEEDED,
                progress = JobProgress(3, 2, 1),
                perItemErrors = listOf(JobPerItemError("broken.md", "Embedding failed for page 'broken.md'"))
            )
        )

        mockMvc.get("/api/jobs/$jobId").andExpect {
            status { isOk() }
            jsonPath("$.progress.total") { value(3) }
            jsonPath("$.progress.done") { value(2) }
            jsonPath("$.progress.failed") { value(1) }
            jsonPath("$.perItemErrors[0].item") { value("broken.md") }
            jsonPath("$.perItemErrors[0].message") { value("Embedding failed for page 'broken.md'") }
        }
    }

    @Test
    @WithMockUser(username = "user", roles = ["READER"])
    fun `GET foreign job is 404`() {
        whenever(jobService.get(eq(jobId), eq("user"), eq(false)))
            .thenThrow(NotFoundException("Job not found"))

        mockMvc.get("/api/jobs/$jobId").andExpect {
            status { isNotFound() }
            jsonPath("$.error") { value("NOT_FOUND") }
        }
    }

    @Test
    @WithMockUser(username = "user", roles = ["READER"])
    fun `cancel flow returns 202 with cancelRequested for a running job`() {
        whenever(jobService.requestCancel(eq(jobId), eq("user"), eq(false)))
            .thenReturn(jobResponse(jobId, JobStatus.RUNNING, cancelRequested = true))

        mockMvc.post("/api/jobs/$jobId/cancel").andExpect {
            status { isAccepted() }
            jsonPath("$.status") { value("RUNNING") }
            jsonPath("$.cancelRequested") { value(true) }
        }
    }

    @Test
    @WithMockUser(username = "user", roles = ["READER"])
    fun `cancel of a finished job conflicts with 409`() {
        whenever(jobService.requestCancel(eq(jobId), eq("user"), eq(false)))
            .thenThrow(ConflictException("Job already finished with status SUCCEEDED"))

        mockMvc.post("/api/jobs/$jobId/cancel").andExpect {
            status { isConflict() }
            jsonPath("$.error") { value("CONFLICT") }
        }
    }

    private fun jobResponse(
        id: UUID,
        status: JobStatus,
        cancelRequested: Boolean = false,
        progress: JobProgress = JobProgress(0, 0, 0),
        perItemErrors: List<JobPerItemError>? = null,
        type: JobType = JobType.REINDEX_ALL
    ) = JobResponse(
        id = id,
        type = type,
        status = status,
        cancelRequested = cancelRequested,
        ownerUsername = "user",
        progress = progress,
        currentItem = null,
        createdAt = Instant.parse("2026-12-20T00:00:00Z"),
        startedAt = null,
        finishedAt = null,
        error = null,
        result = null,
        perItemErrors = perItemErrors
    )
}
