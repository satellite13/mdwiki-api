package com.mdwiki.rag

/**
 * Текст для эмбеддинга и cross-encoder rerank: title (+ опционально heading) перед телом чанка,
 * чтобы поиск по имени страницы не терялся, когда слова заголовка не повторяются в body.
 */
object RagDocumentText {
    fun forIndexOrRerank(pageTitle: String, sectionHeading: String?, chunkText: String): String {
        val parts = buildList {
            val title = pageTitle.trim()
            if (title.isNotEmpty()) add(title)
            val heading = sectionHeading?.trim().orEmpty()
            if (heading.isNotEmpty() && !heading.equals(title, ignoreCase = true)) add(heading)
            val body = chunkText.trim()
            if (body.isNotEmpty()) add(body)
        }
        return parts.joinToString("\n")
    }
}
