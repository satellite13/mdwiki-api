package com.mdwiki.mcp

import com.mdwiki.service.ExtractiveAnswerService
import org.springframework.ai.mcp.annotation.McpTool
import org.springframework.ai.mcp.annotation.McpToolParam
import org.springframework.stereotype.Component

@Component
class WikiAnswerTool(private val answerService: ExtractiveAnswerService) {

    @McpTool(
        name = "wiki_answer",
        description = "Extractive grounded answer with citations (quotes + pageSlug/sectionKey). Prefer this over manually stitching wiki_search chunks when you need a direct answer. For editing a page, still use wiki_map / wiki_read / wiki_patch_section."
    )
    fun answer(
        @McpToolParam(description = "Question to answer from the wiki") question: String,
        @McpToolParam(description = "Maximum citations to return (1..20). Default 5.", required = false) topK: Int?
    ): Map<String, Any?> {
        val result = answerService.answer(question, topK ?: 5)
        return mapOf(
            "answerMd" to result.answerMd,
            "grounded" to result.grounded,
            "model" to result.model,
            "citations" to result.citations.map { citation ->
                mapOf(
                    "id" to citation.id,
                    "pageSlug" to citation.pageSlug,
                    "pageTitle" to citation.pageTitle,
                    "sectionKey" to citation.sectionKey,
                    "sectionHeading" to citation.sectionHeading,
                    "quote" to citation.quote,
                    "score" to citation.score
                )
            }
        )
    }
}
