package com.mdwiki.mcp

import com.mdwiki.dto.AttachmentResponse
import com.mdwiki.dto.JobResponse
import com.mdwiki.error.ConflictException
import com.mdwiki.service.JobService
import org.springframework.security.core.context.SecurityContextHolder
import java.time.Instant
import java.time.format.DateTimeParseException
import java.util.UUID

/** Общие хелперы MCP-инструментов (ранее дублировались в каждом tool-классе). */
object McpSupport {

    /** Максимум окна ожидания MCP-тулов: SYNC-вызов блокирует поток — 120 секунд (контракт этапа 4). */
    const val JOB_WAIT_MAX_SECONDS = 120L

    /** Интервал тик-поллинга между короткими read-only вызовами JobService.get. */
    private const val JOB_POLL_INTERVAL_MS = 500L

    fun parseInstant(raw: String): Instant {
        return try {
            Instant.parse(raw)
        } catch (_: DateTimeParseException) {
            throw IllegalArgumentException("Invalid ISO-8601 instant: $raw")
        }
    }

    fun parseUuid(raw: String): UUID {
        return try {
            UUID.fromString(raw)
        } catch (_: IllegalArgumentException) {
            throw IllegalArgumentException("Invalid UUID: $raw")
        }
    }

    fun currentUsername(): String {
        return SecurityContextHolder.getContext().authentication?.name
            ?: throw IllegalStateException("Not authenticated")
    }

    /** Роль ADMIN текущей аутентификации — гейт wiki_reindex_all, зеркало POST /api/jobs из SecurityConfig. */
    fun currentIsAdmin(): Boolean =
        SecurityContextHolder.getContext().authentication?.authorities
            ?.any { it.authority == "ROLE_ADMIN" } ?: false

    /**
     * Валидирует окно ожидания job-тулов (0..[JOB_WAIT_MAX_SECONDS]); нарушение — MCP-ошибка.
     */
    fun requireJobWaitSeconds(seconds: Long): Long {
        require(seconds in 0..JOB_WAIT_MAX_SECONDS) {
            "Job wait window must be between 0 and $JOB_WAIT_MAX_SECONDS seconds, got $seconds"
        }
        return seconds
    }

    /**
     * Поллит [JobService.get] (короткие read-only вызовы, [JOB_POLL_INTERVAL_MS] между тиками)
     * до терминального статуса или дедлайна; возвращает (снапшот, timedOut).
     * Семантика `waited` MCP-тулов: терминальный статус до таймаута → timedOut=false + финальный
     * DTO; таймаут → timedOut=true + последний снапшот. Окно 0 истекает сразу, без сна.
     */
    fun awaitTerminalJob(
        jobService: JobService,
        jobId: UUID,
        username: String,
        isAdmin: Boolean,
        timeoutSec: Long
    ): Pair<JobResponse, Boolean> {
        val deadlineNanos = System.nanoTime() + timeoutSec * 1_000_000_000
        var snapshot = jobService.get(jobId, username, isAdmin)
        while (!snapshot.status.isTerminal) {
            val remainingMs = (deadlineNanos - System.nanoTime()) / 1_000_000
            if (remainingMs <= 0) return snapshot to true
            Thread.sleep(minOf(JOB_POLL_INTERVAL_MS, remainingMs))
            snapshot = jobService.get(jobId, username, isAdmin)
        }
        return snapshot to false
    }

    /** DTO задачи → плоская карта для MCP-ответов; `perItemErrors` заполняется только в detailed get. */
    fun jobResponseToMap(response: JobResponse): Map<String, Any?> = mapOf(
        "id" to response.id.toString(),
        "type" to response.type.name,
        "status" to response.status.name,
        "cancelRequested" to response.cancelRequested,
        "ownerUsername" to response.ownerUsername,
        "progress" to mapOf(
            "total" to response.progress.total,
            "done" to response.progress.done,
            "failed" to response.progress.failed
        ),
        "currentItem" to response.currentItem,
        "createdAt" to response.createdAt.toString(),
        "startedAt" to response.startedAt?.toString(),
        "finishedAt" to response.finishedAt?.toString(),
        "error" to response.error,
        "result" to response.result,
        "perItemErrors" to response.perItemErrors?.map { mapOf("item" to it.item, "message" to it.message) }
    )

    fun attachmentToMap(attachment: AttachmentResponse): Map<String, Any?> = mapOf(
        "id" to attachment.id.toString(),
        "originalName" to attachment.originalName,
        "storedName" to attachment.storedName,
        "contentType" to attachment.contentType,
        "sizeBytes" to attachment.sizeBytes,
        "uploadedBy" to attachment.uploadedBy,
        "pageId" to attachment.pageId?.toString(),
        "url" to attachment.url,
        "createdAt" to attachment.createdAt.toString()
    )

    /** Structured conflict for agents: retry with currentUpdatedAt, no re-read. */
    fun conflictResult(e: ConflictException): Map<String, Any?> = buildMap {
        put("isError", true)
        put("error", "CONFLICT")
        put("message", e.message)
        e.slug?.let { put("slug", it) }
        e.currentUpdatedAt?.let { put("currentUpdatedAt", it.toString()) }
        e.sectionKey?.let { put("sectionKey", it) }
        e.currentHash?.let { put("currentHash", it) }
    }

    inline fun catchingConflict(block: () -> Map<String, Any?>): Map<String, Any?> {
        return try {
            block()
        } catch (e: ConflictException) {
            conflictResult(e)
        }
    }
}
