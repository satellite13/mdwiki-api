package com.mdwiki.mcp

import com.mdwiki.mcp.McpSupport.awaitTerminalJob
import com.mdwiki.mcp.McpSupport.currentIsAdmin
import com.mdwiki.mcp.McpSupport.currentUsername
import com.mdwiki.mcp.McpSupport.jobResponseToMap
import com.mdwiki.mcp.McpSupport.parseUuid
import com.mdwiki.mcp.McpSupport.requireJobWaitSeconds
import com.mdwiki.service.JobService
import org.springframework.ai.mcp.annotation.McpTool
import org.springframework.ai.mcp.annotation.McpToolParam
import org.springframework.stereotype.Component

@Component
class WikiJobWaitTool(private val jobService: JobService) {

    @McpTool(
        name = "wiki_job_wait",
        description = "Block until a durable background job reaches a terminal status (SUCCEEDED/FAILED/CANCELLED) " +
            "or the timeout expires; returns the latest job snapshot plus waited " +
            "(true = timeout hit before a terminal status). SYNC tool: blocks the thread up to timeoutSec. " +
            "Owner or ADMIN; a foreign or missing jobId is an error (404 semantics)."
    )
    fun wait(
        @McpToolParam(description = "Job UUID returned by wiki_reindex_all")
        jobId: String,
        @McpToolParam(description = "Max seconds to block, 0-120 (default 120)", required = false)
        timeoutSec: Long? = null
    ): Map<String, Any?> {
        val username = currentUsername()
        val isAdmin = currentIsAdmin()
        val id = parseUuid(jobId)
        val timeoutSec = requireJobWaitSeconds(timeoutSec ?: 120)

        val (snapshot, timedOut) = awaitTerminalJob(jobService, id, username, isAdmin, timeoutSec)
        return jobResponseToMap(snapshot) + ("waited" to timedOut)
    }
}
