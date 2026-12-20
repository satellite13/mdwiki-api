package com.mdwiki.service

import com.fasterxml.jackson.databind.ObjectMapper
import com.mdwiki.error.ConflictException
import com.mdwiki.error.NotFoundException
import com.mdwiki.dto.JobPerItemError
import com.mdwiki.dto.JobProgress
import com.mdwiki.model.JobStatus
import com.mdwiki.model.JobType
import com.mdwiki.repository.JobRepository
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.jdbc.core.JdbcTemplate

/**
 * JobService поверх реальной БД: каждая команда сервиса коммитится отдельно,
 * поэтому runner-хелперы (JdbcTemplate) и JPA-чтения проверяются честно, без
 * устаревшего persistence context.
 */
@SpringBootTest
class JobServiceTest {
    @Autowired lateinit var service: JobService
    @Autowired lateinit var jobs: JobRepository
    @Autowired lateinit var jdbc: JdbcTemplate
    @Autowired lateinit var mapper: ObjectMapper

    @BeforeEach
    fun cleanJobs() {
        jdbc.update("delete from jobs")
    }

    @Test
    fun `create stores owner, params and QUEUED defaults`() {
        val job = service.create(JobType.REINDEX_ALL, mapOf("dryRun" to true, "note" to null), "alice")

        val loaded = jobs.findById(job.id!!).orElseThrow()
        assertThat(loaded.status).isEqualTo(JobStatus.QUEUED)
        assertThat(loaded.ownerUsername).isEqualTo("alice")
        assertThat(loaded.type).isEqualTo(JobType.REINDEX_ALL)
        assertThat(loaded.params.path("dryRun").asBoolean()).isTrue()
        assertThat(loaded.params.has("note")).isTrue()
        assertThat(loaded.params.path("note").isNull).isTrue()
        assertThat(loaded.attempt).isZero()
        assertThat(loaded.cancelRequested).isFalse()
        assertThat(loaded.createdAt).isNotNull()
    }

    @Test
    fun `get hides foreign jobs behind 404 and exposes per-item errors to the owner`() {
        val own = service.create(JobType.REINDEX_ALL, emptyMap(), "alice")
        val foreign = service.create(JobType.REINDEX_ALL, emptyMap(), "bob")

        val response = service.get(own.id!!, "alice", isAdmin = false)
        assertThat(response.id).isEqualTo(own.id)
        assertThat(response.ownerUsername).isEqualTo("alice")
        assertThat(response.status).isEqualTo(JobStatus.QUEUED)
        assertThat(response.progress).isEqualTo(JobProgress(0, 0, 0))
        assertThat(response.perItemErrors).isEmpty()

        assertThatThrownBy { service.get(foreign.id!!, "alice", isAdmin = false) }
            .isInstanceOf(NotFoundException::class.java)
        assertThatThrownBy { service.get(foreign.id!!, "nobody", isAdmin = false) }
            .isInstanceOf(NotFoundException::class.java)
        assertThatThrownBy { service.get(missingId(), "alice", isAdmin = false) }
            .isInstanceOf(NotFoundException::class.java)
        assertThat(service.get(foreign.id!!, "admin", isAdmin = true).id).isEqualTo(foreign.id)
    }

    @Test
    fun `list returns only own jobs unless admin, honours status filter and newest-first order`() {
        val aliceOld = service.create(JobType.REINDEX_ALL, emptyMap(), "alice")
        val bob = service.create(JobType.REINDEX_ALL, emptyMap(), "bob")
        val aliceNew = service.create(JobType.REINDEX_ALL, emptyMap(), "alice")
        service.markRunning(aliceNew.id!!, leaseSeconds = 60)

        val asAlice = service.list("alice", isAdmin = false)
        assertThat(asAlice.map { it.id }).containsExactly(aliceNew.id, aliceOld.id)
        assertThat(asAlice.all { it.perItemErrors == null }).isTrue()

        val queuedOnly = service.list("alice", isAdmin = false, status = JobStatus.QUEUED)
        assertThat(queuedOnly.map { it.id }).containsExactly(aliceOld.id)

        val asAdmin = service.list("admin", isAdmin = true)
        assertThat(asAdmin.map { it.id }).containsExactly(aliceNew.id, bob.id, aliceOld.id)
        assertThat(service.list("admin", isAdmin = true, status = JobStatus.RUNNING).map { it.id })
            .containsExactly(aliceNew.id)
        assertThat(service.list("carol", isAdmin = false)).isEmpty()

        assertThat(service.list("admin", isAdmin = true, limit = 2).map { it.id })
            .containsExactly(aliceNew.id, bob.id)
        assertThat(service.list("admin", isAdmin = true, limit = 0)).hasSize(1)
    }

    @Test
    fun `cancel of a foreign or missing job is 404 for non-admin but allowed for admin`() {
        val bobs = service.create(JobType.REINDEX_ALL, emptyMap(), "bob")

        assertThatThrownBy { service.requestCancel(bobs.id!!, "alice", isAdmin = false) }
            .isInstanceOf(NotFoundException::class.java)
        assertThatThrownBy { service.requestCancel(missingId(), "alice", isAdmin = false) }
            .isInstanceOf(NotFoundException::class.java)
        assertThat(jobs.findById(bobs.id!!).orElseThrow().cancelRequested).isFalse()

        val cancelled = service.requestCancel(bobs.id!!, "admin", isAdmin = true)
        assertThat(cancelled.status).isEqualTo(JobStatus.CANCELLED)
    }

    @Test
    fun `cancel of a finished job conflicts`() {
        for (terminal in listOf(JobStatus.SUCCEEDED, JobStatus.FAILED, JobStatus.CANCELLED)) {
            val job = service.create(JobType.REINDEX_ALL, emptyMap(), "alice")
            service.finish(job.id!!, terminal, error = if (terminal == JobStatus.FAILED) "boom" else null)

            assertThatThrownBy { service.requestCancel(job.id!!, "alice", isAdmin = false) }
                .isInstanceOf(ConflictException::class.java)
            val stored = jobs.findById(job.id!!).orElseThrow()
            assertThat(stored.status).isEqualTo(terminal)
            assertThat(stored.cancelRequested).isFalse()
        }
    }

    @Test
    fun `cancel of a queued job finishes it immediately`() {
        val job = service.create(JobType.REINDEX_ALL, emptyMap(), "alice")

        val response = service.requestCancel(job.id!!, "alice", isAdmin = false)

        assertThat(response.status).isEqualTo(JobStatus.CANCELLED)
        assertThat(response.finishedAt).isNotNull()
        val stored = jobs.findById(job.id!!).orElseThrow()
        assertThat(stored.status).isEqualTo(JobStatus.CANCELLED)
        assertThat(stored.finishedAt).isNotNull()
        assertThat(stored.cancelRequested).isFalse()
    }

    @Test
    fun `cancel of a running job only flags cancel_requested`() {
        val job = service.create(JobType.REINDEX_ALL, emptyMap(), "alice")
        service.markRunning(job.id!!, leaseSeconds = 60)

        val response = service.requestCancel(job.id!!, "alice", isAdmin = false)

        assertThat(response.status).isEqualTo(JobStatus.RUNNING)
        assertThat(response.cancelRequested).isTrue()
        assertThat(response.finishedAt).isNull()
        val stored = jobs.findById(job.id!!).orElseThrow()
        assertThat(stored.status).isEqualTo(JobStatus.RUNNING)
        assertThat(stored.cancelRequested).isTrue()
        assertThat(stored.finishedAt).isNull()
    }

    @Test
    fun `runner helpers move the job through running, progress, cursor and capped per-item errors`() {
        val job = service.create(JobType.REINDEX_ALL, emptyMap(), "alice")

        assertThat(service.markRunning(job.id!!, leaseSeconds = 1)).isTrue()
        val running = jobs.findById(job.id!!).orElseThrow()
        assertThat(running.status).isEqualTo(JobStatus.RUNNING)
        assertThat(running.attempt).isEqualTo(1)
        assertThat(running.startedAt).isNotNull()
        assertThat(running.leaseUntil).isNotNull()
        val shortLease = running.leaseUntil!!

        assertThat(service.reportProgress(job.id!!, done = 1, total = 3, currentItem = "a.md")).isTrue()
        assertThat(service.reportProgress(job.id!!, done = 2, total = 3, failed = 1)).isTrue()
        assertThat(service.updateCursor(job.id!!, "cursor-2")).isTrue()
        assertThat(service.appendPerItemError(job.id!!, "a.md", "boom")).isTrue()

        val progressed = jobs.findById(job.id!!).orElseThrow()
        assertThat(progressed.progressDone).isEqualTo(2)
        assertThat(progressed.progressTotal).isEqualTo(3)
        assertThat(progressed.progressFailed).isEqualTo(1)
        assertThat(progressed.currentItem).isEqualTo("a.md")
        assertThat(progressed.lastCursor).isEqualTo("cursor-2")
        assertThat(progressed.leaseUntil).isAfter(shortLease)
        assertThat(progressed.attempt).isEqualTo(1)
        assertThat(progressed.startedAt).isEqualTo(running.startedAt)

        val detailed = service.get(job.id!!, "alice", isAdmin = false)
        assertThat(detailed.progress).isEqualTo(JobProgress(3, 2, 1))
        assertThat(detailed.currentItem).isEqualTo("a.md")
        assertThat(detailed.perItemErrors).containsExactly(JobPerItemError("a.md", "boom"))
    }

    @Test
    fun `per-item errors stop growing at the cap of 50`() {
        val job = service.create(JobType.REINDEX_ALL, emptyMap(), "alice")
        service.markRunning(job.id!!, leaseSeconds = 60)

        repeat(60) { index -> service.appendPerItemError(job.id!!, "page-$index.md", "failure $index") }

        val stored = jobs.findById(job.id!!).orElseThrow()
        assertThat(stored.perItemErrors.size()).isEqualTo(50)
        assertThat(stored.perItemErrors.first().path("item").asText()).isEqualTo("page-0.md")
        assertThat(stored.perItemErrors.last().path("item").asText()).isEqualTo("page-49.md")
    }

    @Test
    fun `finish writes terminal status, result, error and clears the lease`() {
        val succeeded = service.create(JobType.REINDEX_ALL, emptyMap(), "alice")
        service.markRunning(succeeded.id!!, leaseSeconds = 60)
        service.reportProgress(succeeded.id!!, done = 2, total = 2)

        assertThat(service.finish(succeeded.id!!, JobStatus.SUCCEEDED, result = mapper.createObjectNode()
            .put("total", 2).put("reindexed", 2).put("failed", 0))).isTrue()
        val done = jobs.findById(succeeded.id!!).orElseThrow()
        assertThat(done.status).isEqualTo(JobStatus.SUCCEEDED)
        assertThat(done.finishedAt).isNotNull()
        assertThat(done.leaseUntil).isNull()
        assertThat(done.result?.path("total")?.asInt()).isEqualTo(2)
        assertThat(done.error).isNull()

        val failed = service.create(JobType.REINDEX_ALL, emptyMap(), "alice")
        service.markRunning(failed.id!!, leaseSeconds = 60)
        assertThat(service.finish(failed.id!!, JobStatus.FAILED, error = "handler exploded")).isTrue()
        val errored = jobs.findById(failed.id!!).orElseThrow()
        assertThat(errored.status).isEqualTo(JobStatus.FAILED)
        assertThat(errored.error).isEqualTo("handler exploded")
        assertThat(errored.result).isNull()

        assertThat(service.finish(succeeded.id!!, JobStatus.FAILED, error = "late zombie write")).isFalse()
        assertThat(jobs.findById(succeeded.id!!).orElseThrow().status).isEqualTo(JobStatus.SUCCEEDED)
        assertThat(service.markRunning(missingId(), leaseSeconds = 60)).isFalse()
        assertThat(service.reportProgress(missingId(), 1, 1)).isFalse()
        assertThat(service.updateCursor(missingId(), "c")).isFalse()
        assertThat(service.appendPerItemError(missingId(), "x", "y")).isFalse()
        assertThat(service.finish(missingId(), JobStatus.CANCELLED)).isFalse()
    }

    @Test
    fun `finish rejects non-terminal status and progress on a non-running job is ignored`() {
        val job = service.create(JobType.REINDEX_ALL, emptyMap(), "alice")
        assertThatThrownBy { service.finish(job.id!!, JobStatus.RUNNING) }
            .isInstanceOf(IllegalArgumentException::class.java)

        assertThat(service.reportProgress(job.id!!, done = 1, total = 1)).isFalse()
        assertThat(service.appendPerItemError(job.id!!, "a.md", "boom")).isFalse()
        assertThat(service.updateCursor(job.id!!, "cursor")).isFalse()
        assertThat(jobs.findById(job.id!!).orElseThrow().progressDone).isZero()

        assertThat(service.finish(job.id!!, JobStatus.CANCELLED)).isTrue()
    }

    private fun missingId(): java.util.UUID = java.util.UUID.randomUUID()
}
