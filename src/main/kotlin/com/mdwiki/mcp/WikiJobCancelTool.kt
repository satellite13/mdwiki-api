package com.mdwiki.mcp

import com.mdwiki.mcp.McpSupport.currentIsAdmin
import com.mdwiki.mcp.McpSupport.currentUsername
import com.mdwiki.mcp.McpSupport.jobResponseToMap
import com.mdwiki.mcp.McpSupport.parseUuid
import com.mdwiki.service.JobService
import org.springframework.ai.mcp.annotation.McpTool
import org.springframework.ai.mcp.annotation.McpToolParam
import org.springframework.stereotype.Component

/**
 * `wiki_job_cancel(jobId)`: кооперативная отмена своей задачи (или чужой для ADMIN) — REST-семантика
 * [JobService.requestCancel] без REST-токена: QUEUED сразу → CANCELLED, RUNNING получает
 * `cancelRequested=true` (обработчик останавливается в цикле), завершённая задача → 409 → MCP-ошибка.
 * Чужая/несуществующая задача — тоже MCP-ошибка (404-семантика, как у [WikiJobStatusTool]).
 */
@Component
class WikiJobCancelTool(private val jobService: JobService) {

    @McpTool(
        name = "wiki_job_cancel",
        description = "Request cancellation of a durable background job (owner or ADMIN). " +
            "QUEUED jobs become CANCELLED immediately; RUNNING jobs get cancelRequested=true and finish as " +
            "CANCELLED once the handler stops at its next check; a job that already finished is an error " +
            "(409 semantics), a foreign or missing jobId is an error (404 semantics). " +
            "Returns the job snapshot after the request."
    )
    fun cancel(
        @McpToolParam(description = "Job UUID returned by wiki_reindex_all / wiki_jobs_list")
        jobId: String
    ): Map<String, Any?> {
        val username = currentUsername()
        val id = parseUuid(jobId)
        val response = jobService.requestCancel(id, username, currentIsAdmin())
        return jobResponseToMap(response)
    }
}
