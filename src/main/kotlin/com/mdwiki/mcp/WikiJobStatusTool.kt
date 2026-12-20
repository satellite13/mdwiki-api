package com.mdwiki.mcp

import com.mdwiki.mcp.McpSupport.currentIsAdmin
import com.mdwiki.mcp.McpSupport.currentUsername
import com.mdwiki.mcp.McpSupport.jobResponseToMap
import com.mdwiki.mcp.McpSupport.parseUuid
import com.mdwiki.service.JobService
import org.springframework.ai.mcp.annotation.McpTool
import org.springframework.ai.mcp.annotation.McpToolParam
import org.springframework.stereotype.Component

@Component
class WikiJobStatusTool(private val jobService: JobService) {

    @McpTool(
        name = "wiki_job_status",
        description = "Momentary snapshot of a durable background job: status, progress, current item, " +
            "per-item errors and result. Owner or ADMIN; a foreign or missing jobId is an error (404 semantics)."
    )
    fun status(
        @McpToolParam(description = "Job UUID returned by wiki_reindex_all")
        jobId: String
    ): Map<String, Any?> {
        val username = currentUsername()
        val id = parseUuid(jobId)
        val response = jobService.get(id, username, currentIsAdmin())
        return jobResponseToMap(response)
    }
}
