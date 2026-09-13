package com.mdwiki.mcp

import com.mdwiki.dto.AnswerCitation
import com.mdwiki.dto.AnswerResponse
import com.mdwiki.service.ExtractiveAnswerService
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.mockito.Mock
import org.mockito.junit.jupiter.MockitoExtension
import org.mockito.kotlin.whenever

@ExtendWith(MockitoExtension::class)
class WikiAnswerToolTest {
    @Mock private lateinit var answerService: ExtractiveAnswerService

    @Test
    fun `returns grounded answer with citations`() {
        whenever(answerService.answer("what is mcp?", 3)).thenReturn(
            AnswerResponse(
                answerMd = "MCP is a protocol [1]",
                citations = listOf(
                    AnswerCitation(
                        id = 1,
                        pageSlug = "cursor-mcp",
                        pageTitle = "MCP",
                        sectionKey = "overview",
                        sectionHeading = "Overview",
                        quote = "MCP is a protocol",
                        score = 0.9
                    )
                ),
                grounded = true
            )
        )

        val result = WikiAnswerTool(answerService).answer("what is mcp?", topK = 3)

        assertEquals("MCP is a protocol [1]", result["answerMd"])
        assertEquals(true, result["grounded"])
        assertEquals("extractive-rag", result["model"])
        @Suppress("UNCHECKED_CAST")
        val citations = result["citations"] as List<Map<String, Any?>>
        assertEquals(1, citations.size)
        assertEquals("cursor-mcp", citations[0]["pageSlug"])
        assertEquals("overview", citations[0]["sectionKey"])
    }
}
