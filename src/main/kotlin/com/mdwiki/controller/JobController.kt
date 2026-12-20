package com.mdwiki.controller

import com.mdwiki.dto.CreateJobRequest
import com.mdwiki.dto.JobResponse
import com.mdwiki.model.JobStatus
import com.mdwiki.service.JobService
import jakarta.validation.Valid
import org.springframework.http.ResponseEntity
import org.springframework.security.core.Authentication
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.net.URI
import java.util.UUID

/**
 * REST durable-задач (`/api/jobs`).
 *
 * RBAC зеркально существующим эндпоинтам (SecurityConfig, не @PreAuthorize):
 * - POST /api/jobs — ADMIN, как и все /api/sync (POST /api/sync/reindex тоже ADMIN — у
 *   [SyncController] @PreAuthorize нет, правило hasRole("ADMIN") стоит в SecurityConfig);
 * - список/чтение/отмена — READER/EDITOR/ADMIN, как GET /api/tasks/open.
 * Владелец или ADMIN разрешает [JobService]: чужая задача неотличима от несуществующей (404).
 */
@RestController
@RequestMapping("/api/jobs")
class JobController(private val jobService: JobService) {

    /** Создание задачи: 202 Accepted + `Location: /api/jobs/{id}` — задача выполняется асинхронно. */
    @PostMapping
    fun create(@Valid @RequestBody request: CreateJobRequest, auth: Authentication): ResponseEntity<JobResponse> {
        val job = jobService.create(requireNotNull(request.type), request.params ?: emptyMap(), auth.name)
        val response = jobService.get(requireNotNull(job.id), auth.name, isAdmin(auth))
        return ResponseEntity.accepted().location(URI.create("/api/jobs/${response.id}")).body(response)
    }

    /** Список своих задач (ADMIN видит все) с фильтром по статусу; неизвестный статус → 400. */
    @GetMapping
    fun list(
        @RequestParam(required = false) status: JobStatus?,
        @RequestParam(defaultValue = "50") limit: Int,
        auth: Authentication
    ): List<JobResponse> = jobService.list(auth.name, isAdmin(auth), status, limit)

    /** Чтение одной задачи с per-item errors (detailed=true в [JobService.get]). */
    @GetMapping("/{id}")
    fun get(@PathVariable id: UUID, auth: Authentication): JobResponse =
        jobService.get(id, auth.name, isAdmin(auth))

    /** Кооперативная отмена: 202 + текущее состояние (404 чужая/несуществующая, 409 завершённая — в сервисе). */
    @PostMapping("/{id}/cancel")
    fun cancel(@PathVariable id: UUID, auth: Authentication): ResponseEntity<JobResponse> =
        ResponseEntity.accepted().body(jobService.requestCancel(id, auth.name, isAdmin(auth)))

    private fun isAdmin(auth: Authentication): Boolean =
        auth.authorities.any { it.authority == "ROLE_ADMIN" }
}
