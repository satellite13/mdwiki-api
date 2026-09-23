package com.mdwiki.mcp

import com.mdwiki.dto.RagSearchResult
import com.mdwiki.dto.SearchResult
import com.mdwiki.service.SearchService
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.mockito.InjectMocks
import org.mockito.Mock
import org.mockito.junit.jupiter.MockitoExtension
import org.mockito.kotlin.eq
import org.mockito.kotlin.whenever
import java.util.UUID

@ExtendWith(MockitoExtension::class)
class WikiSearchToolTest {

    @Mock private lateinit var searchService: SearchService
    @InjectMocks private lateinit var tool: WikiSearchTool

    @Test
    fun `puts text title hits before semantic-only noise`() {
        val pageId = UUID.randomUUID()
        whenever(searchService.search(eq("Тележка Афины"), eq(10), org.mockito.kotlin.any())).thenReturn(
            listOf(
                SearchResult(
                    pageId = pageId,
                    slug = "telezhka-afiny-bom",
                    title = "Тележка Афины — список комплектующих (BOM)",
                    snippet = "Винт M6"
                )
            )
        )
        whenever(searchService.ragSearch(eq("Тележка Афины"), eq(10), org.mockito.kotlin.any())).thenReturn(
            listOf(
                RagSearchResult(
                    chunkText = "верификация",
                    pageSlug = "debate",
                    pageTitle = "Debate",
                    sectionHeading = "Зачем",
                    snippet = "верификация",
                    score = 0.999,
                    tags = emptyList()
                ),
                RagSearchResult(
                    chunkText = "Винт M6",
                    pageSlug = "telezhka-afiny-bom",
                    pageTitle = "Тележка Афины — список комплектующих (BOM)",
                    sectionHeading = "Крепёж",
                    snippet = "Винт M6",
                    score = 0.2,
                    tags = emptyList(),
                    sectionKey = "bom/krepezh"
                )
            )
        )

        val results = tool.search("Тележка Афины", null)

        assertEquals("telezhka-afiny-bom", results[0]["pageSlug"])
        assertEquals("debate", results[1]["pageSlug"])
        assertEquals("hybrid", results[0]["source"])
        assertEquals("bom/krepezh", results[0]["sectionKey"])
    }
}
