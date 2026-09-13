package com.mdwiki.mcp

import com.mdwiki.dto.PatchSectionRequest
import com.mdwiki.error.ConflictException
import com.mdwiki.service.PageService
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.mockito.Mock
import org.mockito.junit.jupiter.MockitoExtension
import org.mockito.kotlin.any
import org.mockito.kotlin.eq
import org.mockito.kotlin.whenever
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.core.context.SecurityContextHolder
import java.time.Instant

@ExtendWith(MockitoExtension::class)
class WikiPatchSectionConflictToolTest {
    @Mock private lateinit var pageService: PageService

    @Test
    fun `conflict returns currentUpdatedAt without requiring re-read`() {
        SecurityContextHolder.getContext().authentication =
            UsernamePasswordAuthenticationToken("editor", "n/a", emptyList())
        val current = Instant.parse("2026-08-15T12:00:00Z")
        whenever(pageService.patchSection(eq("note"), any<PatchSectionRequest>(), eq("editor")))
            .thenThrow(
                ConflictException(
                    "Page 'note' has changed; refresh and retry with current updatedAt",
                    currentUpdatedAt = current,
                    slug = "note",
                    sectionKey = "intro/api",
                    currentHash = "abc123"
                )
            )

        val result = WikiPatchSectionTool(pageService).patch(
            slug = "note",
            sectionKey = "intro/api",
            content = "new",
            expectedUpdatedAt = "2026-08-15T10:00:00Z",
            mode = null,
            expectedHash = null
        )

        assertEquals(true, result["isError"])
        assertEquals("CONFLICT", result["error"])
        assertEquals(current.toString(), result["currentUpdatedAt"])
        assertEquals("intro/api", result["sectionKey"])
        assertEquals("abc123", result["currentHash"])
        assertEquals("note", result["slug"])
        assertTrue((result["message"] as String).contains("changed"))
    }
}
