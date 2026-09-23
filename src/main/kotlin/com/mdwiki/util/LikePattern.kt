package com.mdwiki.util

/** Экранирование `%`, `_` и `\` для SQL LIKE … ESCAPE '\'. */
object LikePattern {
    fun contains(raw: String): String = "%${escape(raw)}%"

    fun prefix(raw: String): String = "${escape(raw)}%"

    fun escape(raw: String): String =
        raw.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")
}
