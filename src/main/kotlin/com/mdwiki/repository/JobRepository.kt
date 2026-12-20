package com.mdwiki.repository

import com.mdwiki.model.Job
import com.mdwiki.model.JobStatus
import jakarta.persistence.LockModeType
import org.springframework.data.domain.Pageable
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Lock
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.query.Param
import java.util.UUID

/**
 * JPA-доступ к `jobs` для пользовательских операций (create/get/list/cancel).
 * Runner-переходы (claim, lease, progress) живут в [JobClaimRepository] через JdbcTemplate.
 *
 * Списки сортируются `created_at DESC, id DESC`: `id` — детерминированный tiebreaker для задач,
 * созданных в одну микросекунду (обрезка по `PersistentInstant`), чтобы порядок не плавал между страницами.
 */
interface JobRepository : JpaRepository<Job, UUID> {

    fun findAllByOrderByCreatedAtDescIdDesc(pageable: Pageable): List<Job>

    fun findAllByStatusOrderByCreatedAtDescIdDesc(status: JobStatus, pageable: Pageable): List<Job>

    fun findAllByOwnerUsernameOrderByCreatedAtDescIdDesc(ownerUsername: String, pageable: Pageable): List<Job>

    fun findAllByOwnerUsernameAndStatusOrderByCreatedAtDescIdDesc(
        ownerUsername: String,
        status: JobStatus,
        pageable: Pageable
    ): List<Job>

    /** Блокирует строку до конца транзакции: claim раннера (SKIP LOCKED) не перехватит задачу посреди отмены. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select j from Job j where j.id = :id")
    fun findByIdForUpdate(@Param("id") id: UUID): Job?
}
