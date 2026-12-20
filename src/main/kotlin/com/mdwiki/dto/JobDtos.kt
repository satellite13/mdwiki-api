package com.mdwiki.dto

import com.fasterxml.jackson.annotation.JsonInclude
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
    /** Кооперативная отмена RUNNING-задачи запрошена; обработчик проверяет флаг в цикле. */
    val cancelRequested: Boolean,
    val ownerUsername: String,
    val progress: JobProgress,
    val currentItem: String?,
    val createdAt: Instant,
    val startedAt: Instant?,
    val finishedAt: Instant?,
    val error: String?,
    val result: JsonNode?,
    /** Заполняется только в GET по id; в списках null (ключ опускается), чтобы не тянуть до cap записей на каждую задачу. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    val perItemErrors: List<JobPerItemError>? = null
)
