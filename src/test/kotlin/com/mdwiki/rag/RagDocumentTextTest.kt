package com.mdwiki.rag

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class RagDocumentTextTest {

    @Test
    fun `joins title heading and body`() {
        assertEquals(
            "Тележка Афины\nКрепёж\nВинт M6",
            RagDocumentText.forIndexOrRerank("Тележка Афины", "Крепёж", "Винт M6")
        )
    }

    @Test
    fun `skips duplicate heading equal to title`() {
        assertEquals(
            "Hi3D\nbody",
            RagDocumentText.forIndexOrRerank("Hi3D", "Hi3D", "body")
        )
    }

    @Test
    fun `omits blank parts`() {
        assertEquals("Only title", RagDocumentText.forIndexOrRerank("Only title", "  ", ""))
    }
}
