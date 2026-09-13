package com.mdwiki.mcp

import com.mdwiki.service.PageService
import org.springframework.ai.mcp.annotation.McpTool
import org.springframework.ai.mcp.annotation.McpToolParam
import org.springframework.stereotype.Component

@Component
class WikiListTool(private val pageService: PageService) {

    @McpTool(name = "wiki_list", description = "List all wiki pages. Optionally filter by tag. Each item includes pageId (UUID) for attachment binding.")
    fun list(@McpToolParam(description = "Filter by tag name", required = false) tag: String?): List<Map<String, Any?>> {
        val pages = pageService.findAll(0, 10000).content
        val filtered = if (tag != null) pages.filter { tag in it.tags } else pages
        return filtered.map {
            mapOf(
                "pageId" to it.id.toString(),
                "slug" to it.slug,
                "title" to it.title,
                "tags" to it.tags,
                "folderId" to it.folderId?.toString(),
                "updatedAt" to it.updatedAt.toString()
            )
        }
    }
}
