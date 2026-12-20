package com.mdwiki.mcp

import com.mdwiki.mcp.McpSupport.awaitTerminalJob
import com.mdwiki.mcp.McpSupport.currentIsAdmin
import com.mdwiki.mcp.McpSupport.currentUsername
import com.mdwiki.mcp.McpSupport.jobResponseToMap
import com.mdwiki.mcp.McpSupport.parseUuid
import com.mdwiki.mcp.McpSupport.requireJobWaitSeconds
import com.mdwiki.model.JobType
import com.mdwiki.service.BundleService
import com.mdwiki.service.JobService
import org.springframework.ai.mcp.annotation.McpTool
import org.springframework.ai.mcp.annotation.McpToolParam
import org.springframework.stereotype.Component
import java.nio.file.Path

/**
 * `wiki_bundle_import_async` — импорт bundle как durable-задача (BUNDLE_IMPORT job; по образцу [WikiSyncFullTool]):
 * для больших бандлов — прогресс по страницам, отмена, resume после рестарта, per-item errors.
 * Синхронный [WikiBundleImport] остаётся для малых (EDITOR+, атомарный all-or-nothing).
 *
 * ADMIN-гейт как у всех job-создающих тулов и `POST /api/jobs` (SecurityConfig), а не EDITOR как у
 * синхронного `wiki_bundle_import`: поверхность создания задач единая — ADMIN. Путь к zip валидируется
 * сразу ([BundleService.resolveHostBundlePath]: файл есть и внутри allowed-import-dirs) — агент получает
 * ошибку в момент вызова, а не FAILED-задачу; handler повторяет проверку при исполнении.
 */
@Component
class WikiBundleImportAsyncTool(
    private val jobService: JobService,
    private val bundleService: BundleService
) {

    @McpTool(
        name = "wiki_bundle_import_async",
        description = "Import an mdwiki bundle zip from a file path on the mdwiki-api host as a durable background job " +
            "(async, resumable, per-page progress and errors) — for large bundles. " +
            "Creates a new subtree under targetFolderId (or wiki root) exactly like wiki_bundle_import: colliding slugs get a -2 suffix, " +
            "wikilinks and attachment URLs inside the bundle are rewritten. " +
            "zipPath must be inside mdwiki.attachments.allowed-import-dirs. Returns jobId immediately; " +
            "check wiki_job_status or block with wiki_job_wait. Requires ADMIN role (mirrors POST /api/jobs). " +
            "For small bundles use wiki_bundle_import (synchronous, EDITOR or ADMIN)."
    )
    fun importBundleAsync(
        @McpToolParam(description = "Absolute or relative zip path on the server host (inside allowed import dirs)")
        zipPath: String,
        @McpToolParam(description = "Optional parent folder UUID for the imported subtree", required = false)
        targetFolderId: String? = null,
        @McpToolParam(
            description = "Seconds to block waiting for the final job status, 0-120 (0 = return immediately; SYNC tool blocks the thread)",
            required = false
        )
        waitTimeoutSec: Long? = null
    ): Map<String, Any?> {
        val username = currentUsername()
        // ADMIN-гейт как у REST (POST /api/jobs закрыт hasRole ADMIN в SecurityConfig);
        // у MCP вход — тул, поэтому роль берём у текущей аутентификации.
        if (!currentIsAdmin()) {
            throw IllegalArgumentException("Starting a BUNDLE_IMPORT job requires the ADMIN role")
        }
        val waitTimeoutSec = requireJobWaitSeconds(waitTimeoutSec ?: 0)
        // fail fast как у синхронного тула: файл существует и внутри allowed-import-dirs (handler проверит снова)
        val realPath = bundleService.resolveHostBundlePath(Path.of(zipPath))
        val parsedFolderId = targetFolderId?.takeIf { it.isNotBlank() }?.let(::parseUuid)

        val params = mapOf<String, Any?>(
            "zipPath" to realPath.toString(),
            "targetFolderId" to parsedFolderId?.toString()
        )
        val job = jobService.create(JobType.BUNDLE_IMPORT, params, username)
        val jobId = requireNotNull(job.id) { "Job is not persisted" }

        if (waitTimeoutSec == 0L) {
            return mapOf("jobId" to jobId.toString(), "status" to job.status.name)
        }
        val (final, timedOut) = awaitTerminalJob(jobService, jobId, username, isAdmin = true, timeoutSec = waitTimeoutSec)
        return jobResponseToMap(final) + ("waited" to timedOut)
    }
}
