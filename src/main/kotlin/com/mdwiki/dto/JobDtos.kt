package com.mdwiki.dto

import com.fasterxml.jackson.databind.JsonNode
import com.mdwiki.model.JobStatus
import com.mdwiki.model.JobType
import java.time.Instant
import java.util.UUID

data class JobProgress(
    val total: Int,
    val done: Int,
    val failed: Int
)

/** Одна запись из `jobs.per_item_errors` (массив ограничен `mdwiki.jobs.per-item-errors-cap`). */
data class JobPerItemError(
    val item: String,
    val message: String
)

data class JobResponse(
    val id: UUID,
    val type: JobType,
    val status: JobStatus,
    val ownerUsername: String,
    val progress: JobProgress,
    val currentItem: String?,
    val createdAt: Instant,
    val startedAt: Instant?,
    val finishedAt: Instant?,
    val error: String?,
    val result: JsonNode?,
    /** Заполняется только в GET по id; в списках null, чтобы не тянуть до cap записей на каждую задачу. */
    val perItemErrors: List<JobPerItemError>? = null
)
