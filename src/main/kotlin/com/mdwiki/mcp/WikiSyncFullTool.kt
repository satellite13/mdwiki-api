package com.mdwiki.mcp

import com.mdwiki.mcp.McpSupport.awaitTerminalJob
import com.mdwiki.mcp.McpSupport.currentIsAdmin
import com.mdwiki.mcp.McpSupport.currentUsername
import com.mdwiki.mcp.McpSupport.jobResponseToMap
import com.mdwiki.mcp.McpSupport.requireJobWaitSeconds
import com.mdwiki.model.JobType
import com.mdwiki.service.JobService
import org.springframework.ai.mcp.annotation.McpTool
import org.springframework.ai.mcp.annotation.McpToolParam
import org.springframework.stereotype.Component

/**
 * `wiki_sync_full` — disk↔DB sync как durable-задача (FULL_SYNC job; по образцу [WikiReindexAllTool]).
 * Синхронный `POST /api/sync` остаётся для обратной совместимости (атомарный sync мелких вики);
 * для больших вики — этот тул: прогресс, отмена, resume после рестарта, per-item errors.
 */
@Component
class WikiSyncFullTool(private val jobService: JobService) {

    @McpTool(
        name = "wiki_sync_full",
        description = "Start a full disk-to-database wiki sync as a durable background job (async, resumable, with per-file progress and errors). " +
            "Returns jobId immediately; check wiki_job_status or block with wiki_job_wait. " +
            "Requires ADMIN role (mirrors POST /api/jobs). " +
            "params is optional and passed through to the job handler; unknown keys are ignored (forward compatibility)."
    )
    fun syncFull(
        @McpToolParam(
            description = "Seconds to block waiting for the final job status, 0-120 (0 = return immediately; SYNC tool blocks the thread)",
            required = false
        ) waitTimeoutSec: Long? = null,
        @McpToolParam(
            description = "Optional job params (JSON object) passed through to the handler; unknown keys are ignored",
            required = false
        ) params: Map<String, Any?>? = null
    ): Map<String, Any?> {
        val username = currentUsername()
        // ADMIN-гейт как у REST (POST /api/jobs закрыт hasRole ADMIN в SecurityConfig);
        // у MCP вход — тул, поэтому роль берём у текущей аутентификации.
        if (!currentIsAdmin()) {
            throw IllegalArgumentException("Starting a FULL_SYNC job requires the ADMIN role")
        }
        val waitTimeoutSec = requireJobWaitSeconds(waitTimeoutSec ?: 0)

        val job = jobService.create(JobType.FULL_SYNC, params ?: emptyMap(), username)
        val jobId = requireNotNull(job.id) { "Job is not persisted" }

        if (waitTimeoutSec == 0L) {
            return mapOf("jobId" to jobId.toString(), "status" to job.status.name)
        }
        val (final, timedOut) = awaitTerminalJob(jobService, jobId, username, isAdmin = true, timeoutSec = waitTimeoutSec)
        return jobResponseToMap(final) + ("waited" to timedOut)
    }
}
