package com.mdwiki.util

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class LikePatternTest {

    @Test
    fun `escapes like metacharacters`() {
        assertEquals("%100\\%\\_done%", LikePattern.contains("100%_done"))
        assertEquals("foo\\%bar%", LikePattern.prefix("foo%bar"))
    }
}
