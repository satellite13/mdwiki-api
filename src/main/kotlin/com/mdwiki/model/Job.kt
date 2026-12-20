package com.mdwiki.model

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.JsonNodeFactory
import com.mdwiki.util.PersistentInstant
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.EnumType
import jakarta.persistence.Enumerated
import jakarta.persistence.GeneratedValue
import jakarta.persistence.GenerationType
import jakarta.persistence.Id
import jakarta.persistence.Table
import org.hibernate.annotations.JdbcTypeCode
import org.hibernate.type.SqlTypes
import java.time.Instant
import java.util.UUID

/**
 * Durable-запись фоновой операции (таблица `jobs`, changelog 015).
 *
 * Пользовательские чтения/отмена идут через JPA ([com.mdwiki.repository.JobRepository]);
 * переходы runner'а (claim/lease/progress) — однотабличные UPDATE через JdbcTemplate
 * ([com.mdwiki.repository.JobClaimRepository]), без разделяемой JPA-сессии между потоками воркера.
 */
@Entity
@Table(name = "jobs")
class Job(
    @Id @GeneratedValue(strategy = GenerationType.UUID)
    val id: UUID? = null,

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 64)
    val type: JobType,

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 32)
    var status: JobStatus = JobStatus.QUEUED,

    @Column(name = "owner_username", nullable = false)
    val ownerUsername: String,

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(nullable = false, columnDefinition = "jsonb")
    var params: JsonNode = JsonNodeFactory.instance.objectNode(),

    @Column(name = "progress_total", nullable = false) var progressTotal: Int = 0,
    @Column(name = "progress_done", nullable = false) var progressDone: Int = 0,
    @Column(name = "progress_failed", nullable = false) var progressFailed: Int = 0,
    @Column(name = "current_item", length = 512) var currentItem: String? = null,

    /** Курсор resumable-обработчика: после recovery попытка продолжит с него, а не с нуля. */
    @Column(name = "last_cursor", columnDefinition = "text") var lastCursor: String? = null,

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(columnDefinition = "jsonb")
    var result: JsonNode? = null,

    /** JSON-массив `[{item, message}]`, растёт до cap (см. `mdwiki.jobs.per-item-errors-cap`). */
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "per_item_errors", nullable = false, columnDefinition = "jsonb")
    var perItemErrors: JsonNode = JsonNodeFactory.instance.arrayNode(),

    @Column(columnDefinition = "text") var error: String? = null,
    @Column(nullable = false) var attempt: Int = 0,
    @Column(name = "cancel_requested", nullable = false) var cancelRequested: Boolean = false,
    @Column(name = "lease_until") var leaseUntil: Instant? = null,
    @Column(name = "created_at", nullable = false, updatable = false) val createdAt: Instant = PersistentInstant.now(),
    @Column(name = "started_at") var startedAt: Instant? = null,
    @Column(name = "finished_at") var finishedAt: Instant? = null
)
