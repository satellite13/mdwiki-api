package com.mdwiki.mcp

import com.mdwiki.dto.JobPerItemError
import com.mdwiki.dto.JobProgress
import com.mdwiki.dto.JobResponse
import com.mdwiki.error.ConflictException
import com.mdwiki.error.NotFoundException
import com.mdwiki.model.Job
import com.mdwiki.model.JobStatus
import com.mdwiki.model.JobType
import com.mdwiki.service.BundleService
import com.mdwiki.service.JobService
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.atLeast
import org.mockito.kotlin.eq
import org.mockito.kotlin.isNull
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever
import org.springframework.security.authentication.TestingAuthenticationToken
import org.springframework.security.core.context.SecurityContextHolder
import java.nio.file.Path
import java.time.Instant
import java.util.UUID

/**
 * MCP job-тулы поверх JobService (мок сервиса; тула вызываются напрямую):
 * - RBAC через McpSupport (username + ADMIN из SecurityContextHolder);
 * - cancel: делегирование в requestCancel (isAdmin из контекста), 409 завершённой и 404 чужой —
 *   MCP-ошибки теми же исключениями, что и REST;
 * - wait-семантика: терминальный статус до таймаута → waited=false + финальный DTO,
 *   таймаут → waited=true + последний снапшот;
 * - границы параметров: wait-окно 0..120, limit passthrough (окно 1..200 держит JobService),
 *   неизвестный статус/чужой jobId → MCP-ошибка; params тулов передаётся в JobService как есть.
 *
 * Все wait-сценарии детерминированы: мок отдаёт статусы по порядку вызовов, а таймаут-тесты —
 * окно 0 (дедлайн истекает сразу, без сна) и окно 1 с always-RUNNING моком (ветка «дедлайн
 * истёк во время частичного сна») — никаких тайминговых предположений об исходе.
 */
class WikiJobToolsTest {

    private val jobService: JobService = mock()
    private val bundleService: BundleService = mock()
    private val reindex = WikiReindexAllTool(jobService)
    private val syncFull = WikiSyncFullTool(jobService)
    private val bundleImportAsync = WikiBundleImportAsyncTool(jobService, bundleService)
    private val statusTool = WikiJobStatusTool(jobService)
    private val waitTool = WikiJobWaitTool(jobService)
    private val cancelTool = WikiJobCancelTool(jobService)
    private val listTool = WikiJobsListTool(jobService)

    private val jobId = UUID.randomUUID()

    @BeforeEach
    fun setUp() {
        SecurityContextHolder.getContext().authentication =
            TestingAuthenticationToken("alice", "n/a", "ROLE_ADMIN")
    }

    @AfterEach
    fun cleanUp() {
        SecurityContextHolder.clearContext()
    }

    @Test
    fun `wiki_reindex_all creates REINDEX_ALL job and returns jobId with QUEUED status`() {
        whenever(jobService.create(eq(JobType.REINDEX_ALL), any(), eq("alice")))
            .thenReturn(Job(id = jobId, type = JobType.REINDEX_ALL, ownerUsername = "alice"))

        val result = reindex.reindexAll(waitTimeoutSec = null)

        assertThat(result).containsEntry("jobId", jobId.toString()).containsEntry("status", "QUEUED")
        verify(jobService).create(JobType.REINDEX_ALL, emptyMap(), "alice")
        // default waitTimeoutSec=0 — ожидания нет, get не вызывается
        verify(jobService, never()).get(any(), any(), any())
    }

    @Test
    fun `wiki_reindex_all passes params through to JobService verbatim`() {
        whenever(jobService.create(eq(JobType.REINDEX_ALL), any(), eq("alice")))
            .thenReturn(Job(id = jobId, type = JobType.REINDEX_ALL, ownerUsername = "alice"))

        val params = mapOf<String, Any?>("iterations" to 3, "future-key" to "value")
        val result = reindex.reindexAll(waitTimeoutSec = null, params = params)

        assertThat(result).containsEntry("jobId", jobId.toString()).containsEntry("status", "QUEUED")
        // passthrough: карта идёт в сервис ровно как пришла в тул; хендлер игнорирует
        // неизвестные ключи (forward-compat), валидность держит JobService/хендлер
        verify(jobService).create(JobType.REINDEX_ALL, params, "alice")
        verify(jobService, never()).get(any(), any(), any())
    }

    @Test
    fun `wiki_reindex_all for non-admin is an MCP error and never creates a job`() {
        SecurityContextHolder.getContext().authentication =
            TestingAuthenticationToken("bob", "n/a", "ROLE_READER")

        assertThatThrownBy { reindex.reindexAll(null) }
            .isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("ADMIN")
        verifyNoInteractions(jobService)
    }

    @Test
    fun `wiki_reindex_all rejects waitTimeoutSec outside 0-120`() {
        assertThatThrownBy { reindex.reindexAll(waitTimeoutSec = -1) }
            .isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { reindex.reindexAll(waitTimeoutSec = 121) }
            .isInstanceOf(IllegalArgumentException::class.java)
        verifyNoInteractions(jobService)
    }

    @Test
    fun `wiki_reindex_all with waitTimeoutSec polls to terminal status and reports waited=false`() {
        whenever(jobService.create(eq(JobType.REINDEX_ALL), any(), eq("alice")))
            .thenReturn(Job(id = jobId, type = JobType.REINDEX_ALL, ownerUsername = "alice"))
        whenever(jobService.get(eq(jobId), eq("alice"), eq(true)))
            .thenReturn(
                jobResponse(jobId, JobStatus.QUEUED),
                jobResponse(jobId, JobStatus.SUCCEEDED, progress = JobProgress(2, 2, 0))
            )

        val result = reindex.reindexAll(waitTimeoutSec = 5)

        assertThat(result).containsEntry("waited", false).containsEntry("status", "SUCCEEDED")
        assertThat(result["progress"]).isEqualTo(mapOf("total" to 2, "done" to 2, "failed" to 0))
        verify(jobService, times(2)).get(eq(jobId), eq("alice"), eq(true))
    }

    // ---- wiki_sync_full: тот же контракт, тип FULL_SYNC ----

    @Test
    fun `wiki_sync_full creates FULL_SYNC job and returns jobId with QUEUED status`() {
        whenever(jobService.create(eq(JobType.FULL_SYNC), any(), eq("alice")))
            .thenReturn(Job(id = jobId, type = JobType.FULL_SYNC, ownerUsername = "alice"))

        val result = syncFull.syncFull(waitTimeoutSec = null)

        assertThat(result).containsEntry("jobId", jobId.toString()).containsEntry("status", "QUEUED")
        verify(jobService).create(JobType.FULL_SYNC, emptyMap(), "alice")
        // default waitTimeoutSec=0 — ожидания нет, get не вызывается
        verify(jobService, never()).get(any(), any(), any())
    }

    @Test
    fun `wiki_sync_full passes params through to JobService verbatim`() {
        whenever(jobService.create(eq(JobType.FULL_SYNC), any(), eq("alice")))
            .thenReturn(Job(id = jobId, type = JobType.FULL_SYNC, ownerUsername = "alice"))

        val params = mapOf<String, Any?>("future-key" to "value")
        val result = syncFull.syncFull(waitTimeoutSec = null, params = params)

        assertThat(result).containsEntry("jobId", jobId.toString()).containsEntry("status", "QUEUED")
        verify(jobService).create(JobType.FULL_SYNC, params, "alice")
        verify(jobService, never()).get(any(), any(), any())
    }

    @Test
    fun `wiki_sync_full for non-admin is an MCP error and never creates a job`() {
        SecurityContextHolder.getContext().authentication =
            TestingAuthenticationToken("bob", "n/a", "ROLE_EDITOR")

        assertThatThrownBy { syncFull.syncFull(null) }
            .isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("ADMIN")
        verifyNoInteractions(jobService)
    }

    @Test
    fun `wiki_sync_full rejects waitTimeoutSec outside 0-120`() {
        assertThatThrownBy { syncFull.syncFull(waitTimeoutSec = -1) }
            .isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { syncFull.syncFull(waitTimeoutSec = 121) }
            .isInstanceOf(IllegalArgumentException::class.java)
        verifyNoInteractions(jobService)
    }

    @Test
    fun `wiki_sync_full with waitTimeoutSec polls to terminal status and reports waited=false`() {
        whenever(jobService.create(eq(JobType.FULL_SYNC), any(), eq("alice")))
            .thenReturn(Job(id = jobId, type = JobType.FULL_SYNC, ownerUsername = "alice"))
        whenever(jobService.get(eq(jobId), eq("alice"), eq(true)))
            .thenReturn(
                jobResponse(jobId, JobStatus.RUNNING, progress = JobProgress(5, 2, 0), currentItem = "b.md", type = JobType.FULL_SYNC),
                jobResponse(jobId, JobStatus.SUCCEEDED, progress = JobProgress(5, 5, 0), type = JobType.FULL_SYNC)
            )

        val result = syncFull.syncFull(waitTimeoutSec = 5)

        assertThat(result).containsEntry("waited", false).containsEntry("status", "SUCCEEDED").containsEntry("type", "FULL_SYNC")
        assertThat(result["progress"]).isEqualTo(mapOf("total" to 5, "done" to 5, "failed" to 0))
        verify(jobService, times(2)).get(eq(jobId), eq("alice"), eq(true))
    }

    // ---- wiki_bundle_import_async: ADMIN-гейт и wait-семантика как у wiki_sync_full, тип BUNDLE_IMPORT ----

    @Test
    fun `wiki_bundle_import_async validates the host path, creates BUNDLE_IMPORT job with resolved params and returns jobId`() {
        val folderId = UUID.randomUUID()
        val realPath = Path.of("/data/imports/book.zip")
        // fail fast как у синхронного wiki_bundle_import: путь разрешается и проверяется (allowed-import-dirs) ДО создания задачи
        whenever(bundleService.resolveHostBundlePath(Path.of("/imports/book.zip"))).thenReturn(realPath)
        whenever(jobService.create(eq(JobType.BUNDLE_IMPORT), any(), eq("alice")))
            .thenReturn(Job(id = jobId, type = JobType.BUNDLE_IMPORT, ownerUsername = "alice"))

        val result = bundleImportAsync.importBundleAsync(zipPath = "/imports/book.zip", targetFolderId = folderId.toString())

        assertThat(result).containsEntry("jobId", jobId.toString()).containsEntry("status", "QUEUED")
        // params: реальный путь (handler перепроверит его по allowed-import-dirs) + опц. targetFolderId
        verify(jobService).create(
            JobType.BUNDLE_IMPORT,
            mapOf("zipPath" to realPath.toString(), "targetFolderId" to folderId.toString()),
            "alice"
        )
        verify(jobService, never()).get(any(), any(), any())
    }

    @Test
    fun `wiki_bundle_import_async without targetFolderId passes null folder through`() {
        val realPath = Path.of("/data/imports/book.zip")
        whenever(bundleService.resolveHostBundlePath(any())).thenReturn(realPath)
        whenever(jobService.create(eq(JobType.BUNDLE_IMPORT), any(), eq("alice")))
            .thenReturn(Job(id = jobId, type = JobType.BUNDLE_IMPORT, ownerUsername = "alice"))

        bundleImportAsync.importBundleAsync(zipPath = "/imports/book.zip", targetFolderId = null)

        verify(jobService).create(JobType.BUNDLE_IMPORT, mapOf("zipPath" to realPath.toString(), "targetFolderId" to null), "alice")
    }

    @Test
    fun `wiki_bundle_import_async for non-admin is an MCP error and never touches the path or creates a job`() {
        SecurityContextHolder.getContext().authentication =
            TestingAuthenticationToken("bob", "n/a", "ROLE_EDITOR")

        // EDITOR (как у синхронного wiki_bundle_import) недостаточно: поверхность создания задач — ADMIN
        assertThatThrownBy { bundleImportAsync.importBundleAsync("/imports/book.zip") }
            .isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("ADMIN")
        verifyNoInteractions(jobService, bundleService)
    }

    @Test
    fun `wiki_bundle_import_async rejects a path outside allowed import dirs before creating a job`() {
        whenever(bundleService.resolveHostBundlePath(Path.of("/etc/passwd")))
            .thenThrow(IllegalArgumentException("File path is outside allowed import directories: /etc/passwd"))

        assertThatThrownBy { bundleImportAsync.importBundleAsync("/etc/passwd") }
            .isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("outside allowed import directories")
        verifyNoInteractions(jobService)
    }

    @Test
    fun `wiki_bundle_import_async rejects invalid targetFolderId and waitTimeoutSec outside 0-120`() {
        val realPath = Path.of("/data/imports/book.zip")
        whenever(bundleService.resolveHostBundlePath(any())).thenReturn(realPath)

        assertThatThrownBy { bundleImportAsync.importBundleAsync("/imports/book.zip", targetFolderId = "not-a-uuid") }
            .isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("Invalid UUID")
        assertThatThrownBy { bundleImportAsync.importBundleAsync("/imports/book.zip", waitTimeoutSec = -1) }
            .isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { bundleImportAsync.importBundleAsync("/imports/book.zip", waitTimeoutSec = 121) }
            .isInstanceOf(IllegalArgumentException::class.java)
        verifyNoInteractions(jobService)
    }

    @Test
    fun `wiki_bundle_import_async with waitTimeoutSec polls to terminal status and reports waited=false`() {
        val realPath = Path.of("/data/imports/book.zip")
        whenever(bundleService.resolveHostBundlePath(any())).thenReturn(realPath)
        whenever(jobService.create(eq(JobType.BUNDLE_IMPORT), any(), eq("alice")))
            .thenReturn(Job(id = jobId, type = JobType.BUNDLE_IMPORT, ownerUsername = "alice"))
        whenever(jobService.get(eq(jobId), eq("alice"), eq(true)))
            .thenReturn(
                jobResponse(jobId, JobStatus.RUNNING, progress = JobProgress(4, 2, 0), currentItem = "chapter-1", type = JobType.BUNDLE_IMPORT),
                jobResponse(jobId, JobStatus.SUCCEEDED, progress = JobProgress(4, 4, 0), type = JobType.BUNDLE_IMPORT)
            )

        val result = bundleImportAsync.importBundleAsync("/imports/book.zip", waitTimeoutSec = 5)

        assertThat(result).containsEntry("waited", false).containsEntry("status", "SUCCEEDED").containsEntry("type", "BUNDLE_IMPORT")
        assertThat(result["progress"]).isEqualTo(mapOf("total" to 4, "done" to 4, "failed" to 0))
        verify(jobService, times(2)).get(eq(jobId), eq("alice"), eq(true))
    }

    @Test
    fun `wiki_job_status returns detailed snapshot with per-item errors`() {
        whenever(jobService.get(eq(jobId), eq("alice"), eq(true))).thenReturn(
            jobResponse(
                jobId, JobStatus.FAILED,
                progress = JobProgress(3, 1, 2),
                currentItem = "broken.md",
                error = "handler exploded",
                perItemErrors = listOf(JobPerItemError("broken.md", "Embedding failed for page 'broken.md'"))
            )
        )

        val result = statusTool.status(jobId.toString())

        assertThat(result)
            .containsEntry("id", jobId.toString())
            .containsEntry("type", "REINDEX_ALL")
            .containsEntry("status", "FAILED")
            .containsEntry("currentItem", "broken.md")
            .containsEntry("error", "handler exploded")
        assertThat(result["progress"]).isEqualTo(mapOf("total" to 3, "done" to 1, "failed" to 2))
        assertThat(result["perItemErrors"])
            .isEqualTo(listOf(mapOf("item" to "broken.md", "message" to "Embedding failed for page 'broken.md'")))
    }

    @Test
    fun `wiki_job_status for foreign or missing job errors like REST 404 and invalid uuid errors early`() {
        whenever(jobService.get(eq(jobId), eq("alice"), eq(true)))
            .thenThrow(NotFoundException("Job not found"))

        assertThatThrownBy { statusTool.status(jobId.toString()) }
            .isInstanceOf(NotFoundException::class.java)
        assertThatThrownBy { statusTool.status("not-a-uuid") }
            .isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("Invalid UUID")
    }

    @Test
    fun `wiki_job_cancel of a QUEUED job returns the CANCELLED snapshot`() {
        whenever(jobService.requestCancel(eq(jobId), eq("alice"), eq(true)))
            .thenReturn(jobResponse(jobId, JobStatus.CANCELLED, finishedAt = Instant.parse("2026-12-20T00:00:01Z")))

        val result = cancelTool.cancel(jobId.toString())

        assertThat(result).containsEntry("id", jobId.toString()).containsEntry("status", "CANCELLED")
        assertThat(result["finishedAt"]).isEqualTo("2026-12-20T00:00:01Z")
        verify(jobService).requestCancel(jobId, "alice", true)
        verify(jobService, never()).get(any(), any(), any())
    }

    @Test
    fun `wiki_job_cancel of a RUNNING job reports cancelRequested while the status stays RUNNING`() {
        whenever(jobService.requestCancel(eq(jobId), eq("alice"), eq(true)))
            .thenReturn(jobResponse(jobId, JobStatus.RUNNING, cancelRequested = true, progress = JobProgress(10, 4, 0)))

        val result = cancelTool.cancel(jobId.toString())

        assertThat(result).containsEntry("status", "RUNNING").containsEntry("cancelRequested", true)
        assertThat(result["progress"]).isEqualTo(mapOf("total" to 10, "done" to 4, "failed" to 0))
    }

    @Test
    fun `wiki_job_cancel of a finished job is an MCP error with the 409 message`() {
        whenever(jobService.requestCancel(eq(jobId), eq("alice"), eq(true)))
            .thenThrow(ConflictException("Job already finished with status SUCCEEDED"))

        assertThatThrownBy { cancelTool.cancel(jobId.toString()) }
            .isInstanceOf(ConflictException::class.java)
            .hasMessageContaining("already finished")
    }

    @Test
    fun `wiki_job_cancel of a foreign job is a 404 error for a non-admin and goes through for ADMIN`() {
        SecurityContextHolder.getContext().authentication =
            TestingAuthenticationToken("bob", "n/a", "ROLE_READER")
        whenever(jobService.requestCancel(eq(jobId), eq("bob"), eq(false)))
            .thenThrow(NotFoundException("Job not found"))

        assertThatThrownBy { cancelTool.cancel(jobId.toString()) }
            .isInstanceOf(NotFoundException::class.java)
        verify(jobService).requestCancel(jobId, "bob", false)

        // ADMIN отменяет чужую задачу тем же тулом: isAdmin=true уходит в сервис ровно как в REST
        SecurityContextHolder.getContext().authentication =
            TestingAuthenticationToken("alice", "n/a", "ROLE_ADMIN")
        whenever(jobService.requestCancel(eq(jobId), eq("alice"), eq(true)))
            .thenReturn(jobResponse(jobId, JobStatus.RUNNING, cancelRequested = true))

        assertThat(cancelTool.cancel(jobId.toString())).containsEntry("cancelRequested", true)
        verify(jobService).requestCancel(jobId, "alice", true)
    }

    @Test
    fun `wiki_job_cancel rejects an invalid uuid before touching the service`() {
        assertThatThrownBy { cancelTool.cancel("not-a-uuid") }
            .isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("Invalid UUID")
        verifyNoInteractions(jobService)
    }

    @Test
    fun `wiki_job_wait returns final snapshot with waited=false when job is already terminal`() {
        whenever(jobService.get(eq(jobId), eq("alice"), eq(true)))
            .thenReturn(jobResponse(jobId, JobStatus.SUCCEEDED, progress = JobProgress(7, 7, 0)))

        val result = waitTool.wait(jobId.toString(), timeoutSec = 120)

        assertThat(result).containsEntry("waited", false).containsEntry("status", "SUCCEEDED")
        verify(jobService, times(1)).get(eq(jobId), eq("alice"), eq(true))
    }

    @Test
    fun `wiki_job_wait with expired window returns last snapshot and waited=true without waiting`() {
        whenever(jobService.get(eq(jobId), eq("alice"), eq(true)))
            .thenReturn(jobResponse(jobId, JobStatus.RUNNING, progress = JobProgress(9, 4, 0)))

        val result = waitTool.wait(jobId.toString(), timeoutSec = 0)

        assertThat(result).containsEntry("waited", true).containsEntry("status", "RUNNING")
        assertThat(result["progress"]).isEqualTo(mapOf("total" to 9, "done" to 4, "failed" to 0))
        verify(jobService, times(1)).get(eq(jobId), eq("alice"), eq(true))
    }

    @Test
    fun `wiki_job_wait with a 1s window on an always-RUNNING job returns waited=true after partial sleeps`() {
        whenever(jobService.get(eq(jobId), eq("alice"), eq(true)))
            .thenReturn(jobResponse(jobId, JobStatus.RUNNING, progress = JobProgress(9, 4, 0)))

        val result = waitTool.wait(jobId.toString(), timeoutSec = 1)

        // не «окно 0»: дедлайн истекает во время частичного сна цикла — доказательство,
        // что между двумя get прошёл реальный Thread.sleep(min(500, remaining))
        verify(jobService, atLeast(2)).get(eq(jobId), eq("alice"), eq(true))
        assertThat(result).containsEntry("waited", true).containsEntry("status", "RUNNING")
        assertThat(result["progress"]).isEqualTo(mapOf("total" to 9, "done" to 4, "failed" to 0))
    }

    @Test
    fun `wiki_job_wait polls a running job until terminal status`() {
        whenever(jobService.get(eq(jobId), eq("alice"), eq(true)))
            .thenReturn(jobResponse(jobId, JobStatus.RUNNING), jobResponse(jobId, JobStatus.CANCELLED))

        val result = waitTool.wait(jobId.toString(), timeoutSec = 120)

        assertThat(result).containsEntry("waited", false).containsEntry("status", "CANCELLED")
        verify(jobService, times(2)).get(eq(jobId), eq("alice"), eq(true))
    }

    @Test
    fun `wiki_job_wait rejects timeoutSec outside 0-120 and defaults to 120`() {
        assertThatThrownBy { waitTool.wait(jobId.toString(), timeoutSec = -1) }
            .isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { waitTool.wait(jobId.toString(), timeoutSec = 121) }
            .isInstanceOf(IllegalArgumentException::class.java)

        // default (null) валиден и попадает в сервис как 120
        whenever(jobService.get(eq(jobId), eq("alice"), eq(true))).thenReturn(jobResponse(jobId, JobStatus.SUCCEEDED))
        assertThat(waitTool.wait(jobId.toString(), timeoutSec = null)).containsEntry("waited", false)
    }

    @Test
    fun `wiki_jobs_list passes status and limit through to JobService verbatim`() {
        val queued = jobResponse(UUID.randomUUID(), JobStatus.QUEUED)
        val running = jobResponse(UUID.randomUUID(), JobStatus.RUNNING, cancelRequested = true)
        whenever(jobService.list(eq("alice"), eq(true), isNull(), eq(1))).thenReturn(listOf(queued))
        whenever(jobService.list(eq("alice"), eq(true), eq(JobStatus.RUNNING), eq(201))).thenReturn(listOf(running))

        val all = listTool.list(status = null, limit = 1)
        assertThat(all["jobs"]).isEqualTo(listOf(McpSupport.jobResponseToMap(queued)))

        // статус нечувствителен к регистру; limit передаётся как есть — окно 1..200 держит JobService
        val onlyRunning = listTool.list(status = "running", limit = 201)
        assertThat(onlyRunning["jobs"]).isEqualTo(listOf(McpSupport.jobResponseToMap(running)))

        verify(jobService).list("alice", true, null, 1)
        verify(jobService).list("alice", true, JobStatus.RUNNING, 201)
    }

    @Test
    fun `wiki_jobs_list defaults limit to 50 and rejects unknown status`() {
        whenever(jobService.list(eq("alice"), eq(true), isNull(), eq(50))).thenReturn(emptyList())

        assertThat(listTool.list(status = null, limit = null)["jobs"]).isEqualTo(emptyList<Map<String, Any?>>())
        assertThatThrownBy { listTool.list(status = "MYSTERY") }
            .isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("MYSTERY")
        verify(jobService).list("alice", true, null, 50)
    }

    @Test
    fun `wiki_jobs_list for non-admin sees only own jobs`() {
        SecurityContextHolder.getContext().authentication =
            TestingAuthenticationToken("bob", "n/a", "ROLE_READER")
        whenever(jobService.list(eq("bob"), eq(false), isNull(), eq(50))).thenReturn(emptyList())

        assertThat(listTool.list(null, null)["jobs"]).isEqualTo(emptyList<Map<String, Any?>>())
        verify(jobService).list("bob", false, null, 50)
    }

    private fun jobResponse(
        id: UUID,
        status: JobStatus,
        cancelRequested: Boolean = false,
        progress: JobProgress = JobProgress(0, 0, 0),
        currentItem: String? = null,
        error: String? = null,
        perItemErrors: List<JobPerItemError>? = null,
        finishedAt: Instant? = null,
        type: JobType = JobType.REINDEX_ALL
    ) = JobResponse(
        id = id,
        type = type,
        status = status,
        cancelRequested = cancelRequested,
        ownerUsername = "alice",
        progress = progress,
        currentItem = currentItem,
        createdAt = Instant.parse("2026-12-20T00:00:00Z"),
        startedAt = null,
        finishedAt = finishedAt,
        error = error,
        result = null,
        perItemErrors = perItemErrors
    )
}
