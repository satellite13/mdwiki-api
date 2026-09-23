package com.mdwiki.mcp

import com.mdwiki.service.SearchService
import org.springframework.ai.mcp.annotation.McpTool
import org.springframework.ai.mcp.annotation.McpToolParam
import org.springframework.stereotype.Component

@Component
class WikiSearchTool(private val searchService: SearchService) {

    @McpTool(
        name = "wiki_search",
        description = "Search wiki pages (hybrid: full-text by title/body + semantic RAG). Returns chunks with pageSlug, sectionKey (use with wiki_read / wiki_patch_section), and sectionHeading. Prefer sectionKey over heading when both are present. Title/name queries rank text matches first."
    )
    fun search(
        @McpToolParam(description = "Search query text") query: String,
        @McpToolParam(description = "Maximum number of results to return", required = false) topK: Int?
    ): List<Map<String, Any?>> {
        val limit = (topK ?: 10).coerceIn(1, 50)
        val textHits = searchService.search(query, limit)
        val ragHits = searchService.ragSearch(query, limit)
        val seen = mutableSetOf<String>()
        val merged = mutableListOf<Map<String, Any?>>()

        // Text first — имена страниц и точные фразы.
        for (hit in textHits) {
            if (!seen.add(hit.slug)) continue
            val rag = ragHits.firstOrNull { it.pageSlug == hit.slug }
            merged.add(
                mapOf(
                    "pageSlug" to hit.slug,
                    "pageTitle" to hit.title,
                    "sectionHeading" to rag?.sectionHeading,
                    "sectionKey" to rag?.sectionKey,
                    "chunkText" to (rag?.chunkText ?: hit.snippet),
                    "score" to (rag?.score ?: 1.0),
                    "source" to if (rag != null) "hybrid" else "text"
                )
            )
        }
        for (hit in ragHits) {
            if (!seen.add(hit.pageSlug)) continue
            merged.add(
                mapOf(
                    "pageSlug" to hit.pageSlug,
                    "pageTitle" to hit.pageTitle,
                    "sectionHeading" to hit.sectionHeading,
                    "sectionKey" to hit.sectionKey,
                    "chunkText" to hit.chunkText,
                    "score" to hit.score,
                    "source" to "semantic"
                )
            )
        }
        return merged.take(limit)
    }
}
