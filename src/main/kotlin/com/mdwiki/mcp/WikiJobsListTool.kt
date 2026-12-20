package com.mdwiki.mcp

import com.mdwiki.mcp.McpSupport.currentIsAdmin
import com.mdwiki.mcp.McpSupport.currentUsername
import com.mdwiki.mcp.McpSupport.jobResponseToMap
import com.mdwiki.model.JobStatus
import com.mdwiki.service.JobService
import org.springframework.ai.mcp.annotation.McpTool
import org.springframework.ai.mcp.annotation.McpToolParam
import org.springframework.stereotype.Component

@Component
class WikiJobsListTool(private val jobService: JobService) {

    @McpTool(
        name = "wiki_jobs_list",
        description = "List durable background jobs, newest first, with status/progress (no per-item errors; " +
            "use wiki_job_status for those). A non-admin sees only their own jobs."
    )
    fun list(
        @McpToolParam(
            description = "Optional status filter: QUEUED, RUNNING, SUCCEEDED, FAILED, CANCELLED",
            required = false
        )
        status: String? = null,
        @McpToolParam(description = "Maximum number of jobs, 1-200 (default 50; the window is enforced by JobService)", required = false)
        limit: Int? = null
    ): Map<String, Any?> {
        val parsedStatus = status?.takeIf { it.isNotBlank() }?.let { raw ->
            JobStatus.entries.firstOrNull { it.name.equals(raw.trim(), ignoreCase = true) }
                ?: throw IllegalArgumentException(
                    "Unknown job status: $raw (expected QUEUED, RUNNING, SUCCEEDED, FAILED or CANCELLED)"
                )
        }
        val jobs = jobService.list(currentUsername(), currentIsAdmin(), parsedStatus, limit ?: 50)
        return mapOf("jobs" to jobs.map(McpSupport::jobResponseToMap))
    }
}
