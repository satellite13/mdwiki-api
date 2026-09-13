package com.mdwiki.mcp

import com.mdwiki.dto.PageListItem
import com.mdwiki.service.PageService
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.mockito.Mock
import org.mockito.junit.jupiter.MockitoExtension
import org.mockito.kotlin.whenever
import org.springframework.data.domain.PageImpl
import org.springframework.data.domain.PageRequest
import java.time.Instant
import java.util.UUID

@ExtendWith(MockitoExtension::class)
class WikiListToolTest {
    @Mock private lateinit var pageService: PageService

    @Test
    fun `includes pageId for attachment binding`() {
        val id = UUID.fromString("11111111-2222-3333-4444-555555555555")
        whenever(pageService.findAll(0, 10000)).thenReturn(
            PageImpl(
                listOf(
                    PageListItem(
                        id = id,
                        slug = "note",
                        title = "Note",
                        tags = listOf("meta"),
                        folderId = null,
                        updatedAt = Instant.parse("2026-08-15T10:00:00Z")
                    )
                ),
                PageRequest.of(0, 10000),
                1
            )
        )

        val result = WikiListTool(pageService).list(tag = null)

        assertEquals(1, result.size)
        assertEquals(id.toString(), result[0]["pageId"])
        assertEquals("note", result[0]["slug"])
    }
}
