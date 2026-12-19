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
 */
interface JobRepository : JpaRepository<Job, UUID> {

    fun findAllByOrderByCreatedAtDesc(pageable: Pageable): List<Job>

    fun findAllByStatusOrderByCreatedAtDesc(status: JobStatus, pageable: Pageable): List<Job>

    fun findAllByOwnerUsernameOrderByCreatedAtDesc(ownerUsername: String, pageable: Pageable): List<Job>

    fun findAllByOwnerUsernameAndStatusOrderByCreatedAtDesc(
        ownerUsername: String,
        status: JobStatus,
        pageable: Pageable
    ): List<Job>

    /** Блокирует строку до конца транзакции: claim раннера (SKIP LOCKED) не перехватит задачу посреди отмены. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select j from Job j where j.id = :id")
    fun findByIdForUpdate(@Param("id") id: UUID): Job?
}
