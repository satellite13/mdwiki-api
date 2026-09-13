package com.mdwiki.dto

import java.time.Instant

data class ApiErrorResponse(
    val error: String,
    val message: String,
    val path: String,
    val timestamp: Instant = Instant.now(),
    /** Present on optimistic-lock conflicts so clients can retry without a re-read. */
    val currentUpdatedAt: Instant? = null,
    val sectionKey: String? = null,
    val currentHash: String? = null,
    val slug: String? = null
)
