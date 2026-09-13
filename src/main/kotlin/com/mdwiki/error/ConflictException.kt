package com.mdwiki.error

import org.springframework.http.HttpStatus
import java.time.Instant

class ConflictException(
    message: String,
    val currentUpdatedAt: Instant? = null,
    val sectionKey: String? = null,
    val currentHash: String? = null,
    val slug: String? = null
) : AppException(
    errorCode = "CONFLICT",
    status = HttpStatus.CONFLICT,
    message = message
)
