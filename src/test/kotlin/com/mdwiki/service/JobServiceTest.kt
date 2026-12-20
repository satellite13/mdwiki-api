package com.mdwiki.service

import com.fasterxml.jackson.databind.ObjectMapper
import com.mdwiki.error.ConflictException
import com.mdwiki.error.NotFoundException
import com.mdwiki.dto.JobPerItemError
import com.mdwiki.dto.JobProgress
import com.mdwiki.model.JobStatus
import com.mdwiki.model.JobType
import com.mdwiki.repository.JobClaimRepository
import com.mdwiki.repository.JobRepository
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.jdbc.core.JdbcTemplate
import tools.jackson.databind.json.JsonMapper
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * JobService поверх реальной БД: каждая команда сервиса коммитится отдельно,
 * поэтому runner-хелперы (JdbcTemplate) и JPA-чтения проверяются честно, без
 * устаревшего persistence context.
 *
 * `attempt`-токен воркер получает от claim'а (Этап 2); здесь claim эмулируется
 * через [claim] — единственное место в тестах, где растёт `attempt`.
 */
@SpringBootTest
class JobServiceTest {
    @Autowired lateinit var service: JobService
    @Autowired lateinit var jobs: JobRepository
    @Autowired lateinit var claims: JobClaimRepository
    @Autowired lateinit var jdbc: JdbcTemplate
    @Autowired lateinit var mapper: ObjectMapper
    /** Jackson 3 mapper — тот, что Spring MVC использует для HTTP-тел. */
    @Autowired lateinit var wire: JsonMapper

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
        assertThat(response.result).isNull()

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
    fun `list caps limit above 200 at 200`() {
        // окно 1..200 держит coerceIn в JobService.list; нижняя граница (limit=0 → 1) пиннута
        // в `list returns only own jobs…`, здесь — верхняя: 300 не доходит до PageRequest как есть
        repeat(201) {
            jdbc.update("insert into jobs(id, type, owner_username) values (?, 'REINDEX_ALL', 'alice')", UUID.randomUUID())
        }

        assertThat(service.list("alice", isAdmin = false, limit = 300)).hasSize(200)
    }

    @Test
    fun `list breaks created_at ties by id descending`() {
        // fixed ids: PostgreSQL compares uuid as unsigned bytes, whereas UUID.compareTo is signed on the
        // most significant half — a Java-side sort of random ids would disagree with the database.
        val older = UUID.fromString("00000000-0000-0000-0000-000000000001")
        val newer = UUID.fromString("00000000-0000-0000-0000-000000000002")
        // inserted newest-id first: without the id tiebreaker a backward index scan would return the
        // physical (insertion) order, which here differs from id DESC — so the test discriminates.
        for (id in listOf(newer, older)) {
            jdbc.update(
                "insert into jobs(id, type, owner_username, created_at) values (?, ?, ?, '2026-01-01T00:00:00Z')",
                id, "REINDEX_ALL", "alice"
            )
        }
        val latest = service.create(JobType.REINDEX_ALL, emptyMap(), "alice")
        val tied = listOf(newer, older)

        assertThat(service.list("alice", isAdmin = false).map { it.id }).containsExactly(latest.id, *tied.toTypedArray())
        assertThat(service.list("admin", isAdmin = true).map { it.id }).containsExactly(latest.id, *tied.toTypedArray())
        assertThat(service.list("admin", isAdmin = true, status = JobStatus.QUEUED).map { it.id })
            .containsExactly(latest.id, *tied.toTypedArray())
        assertThat(service.list("alice", isAdmin = false, status = JobStatus.QUEUED).map { it.id })
            .containsExactly(latest.id, *tied.toTypedArray())
        assertThat(service.list("admin", isAdmin = true, status = JobStatus.RUNNING)).isEmpty()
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
            val attempt = claim(job.id!!)!!
            assertThat(service.markRunning(job.id!!, leaseSeconds = 60)).isTrue()
            assertThat(service.finish(job.id!!, attempt, terminal, error = if (terminal == JobStatus.FAILED) "boom" else null))
                .isTrue()

            assertThatThrownBy { service.requestCancel(job.id!!, "alice", isAdmin = false) }
                .isInstanceOf(ConflictException::class.java)
            val stored = jobs.findById(job.id!!).orElseThrow()
            assertThat(stored.status).isEqualTo(terminal)
            // CANCELLED через runner = кооперативная отмена: флаг фиксируется; SUCCEEDED/FAILED его снимают.
            assertThat(stored.cancelRequested).isEqualTo(terminal == JobStatus.CANCELLED)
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
        val attempt = claim(job.id!!)!!
        assertThat(attempt).isEqualTo(1)

        assertThat(service.markRunning(job.id!!, leaseSeconds = 1)).isTrue()
        val running = jobs.findById(job.id!!).orElseThrow()
        assertThat(running.status).isEqualTo(JobStatus.RUNNING)
        // markRunning счётчик не трогает — attempt ведёт только claimNext
        assertThat(running.attempt).isEqualTo(1)
        assertThat(running.startedAt).isNotNull()
        assertThat(running.leaseUntil).isNotNull()
        val shortLease = running.leaseUntil!!

        assertThat(service.reportProgress(job.id!!, attempt, done = 1, total = 3, currentItem = "a.md")).isTrue()
        assertThat(service.reportProgress(job.id!!, attempt, done = 2, total = 3, failed = 1)).isTrue()
        assertThat(service.updateCursor(job.id!!, attempt, "cursor-2")).isTrue()
        assertThat(service.appendPerItemError(job.id!!, attempt, "a.md", "boom")).isTrue()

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
        val attempt = claim(job.id!!)!!
        service.markRunning(job.id!!, leaseSeconds = 60)

        repeat(60) { index -> service.appendPerItemError(job.id!!, attempt, "page-$index.md", "failure $index") }

        val stored = jobs.findById(job.id!!).orElseThrow()
        assertThat(stored.perItemErrors.size()).isEqualTo(50)
        assertThat(stored.perItemErrors.first().path("item").asText()).isEqualTo("page-0.md")
        assertThat(stored.perItemErrors.last().path("item").asText()).isEqualTo("page-49.md")
    }

    @Test
    fun `finish writes terminal status, result, error and clears the lease`() {
        val succeeded = service.create(JobType.REINDEX_ALL, emptyMap(), "alice")
        val succeededAttempt = claim(succeeded.id!!)!!
        service.markRunning(succeeded.id!!, leaseSeconds = 60)
        service.reportProgress(succeeded.id!!, succeededAttempt, done = 2, total = 2)

        assertThat(service.finish(succeeded.id!!, succeededAttempt, JobStatus.SUCCEEDED, result = mapper.createObjectNode()
            .put("total", 2).put("reindexed", 2).put("failed", 0))).isTrue()
        val done = jobs.findById(succeeded.id!!).orElseThrow()
        assertThat(done.status).isEqualTo(JobStatus.SUCCEEDED)
        assertThat(done.finishedAt).isNotNull()
        assertThat(done.leaseUntil).isNull()
        assertThat(done.result?.path("total")?.asInt()).isEqualTo(2)
        assertThat(done.error).isNull()

        val failed = service.create(JobType.REINDEX_ALL, emptyMap(), "alice")
        val failedAttempt = claim(failed.id!!)!!
        service.markRunning(failed.id!!, leaseSeconds = 60)
        assertThat(service.finish(failed.id!!, failedAttempt, JobStatus.FAILED, error = "handler exploded")).isTrue()
        val errored = jobs.findById(failed.id!!).orElseThrow()
        assertThat(errored.status).isEqualTo(JobStatus.FAILED)
        assertThat(errored.error).isEqualTo("handler exploded")
        assertThat(errored.result).isNull()

        // повторный finish (поздний zombie-handler) строку не переписывает
        assertThat(service.finish(succeeded.id!!, succeededAttempt, JobStatus.FAILED, error = "late zombie write")).isFalse()
        assertThat(jobs.findById(succeeded.id!!).orElseThrow().status).isEqualTo(JobStatus.SUCCEEDED)

        val missing = missingId()
        assertThat(service.markRunning(missing, leaseSeconds = 60)).isFalse()
        assertThat(service.reportProgress(missing, 0, 1, 1)).isFalse()
        assertThat(service.updateCursor(missing, 0, "c")).isFalse()
        assertThat(service.appendPerItemError(missing, 0, "x", "y")).isFalse()
        assertThat(service.finish(missing, 0, JobStatus.FAILED)).isFalse()
    }

    @Test
    fun `finish rejects non-terminal status and progress on a non-running job is ignored`() {
        val job = service.create(JobType.REINDEX_ALL, emptyMap(), "alice")
        assertThatThrownBy { service.finish(job.id!!, 0, JobStatus.RUNNING) }
            .isInstanceOf(IllegalArgumentException::class.java)

        assertThat(service.reportProgress(job.id!!, 0, done = 1, total = 1)).isFalse()
        assertThat(service.appendPerItemError(job.id!!, 0, "a.md", "boom")).isFalse()
        assertThat(service.updateCursor(job.id!!, 0, "cursor")).isFalse()
        assertThat(jobs.findById(job.id!!).orElseThrow().progressDone).isZero()

        // из QUEUED runner может завершить только FAILED (pre-flight отказ до markRunning):
        // незапускавшаяся задача не бывает SUCCEEDED, а её отмена идёт через requestCancel
        assertThat(service.finish(job.id!!, 0, JobStatus.SUCCEEDED)).isFalse()
        assertThat(service.finish(job.id!!, 0, JobStatus.CANCELLED)).isFalse()
        assertThat(jobs.findById(job.id!!).orElseThrow().status).isEqualTo(JobStatus.QUEUED)

        assertThat(service.finish(job.id!!, 0, JobStatus.FAILED, error = "handler unavailable")).isTrue()
        val stored = jobs.findById(job.id!!).orElseThrow()
        assertThat(stored.status).isEqualTo(JobStatus.FAILED)
        assertThat(stored.error).isEqualTo("handler unavailable")
        assertThat(stored.cancelRequested).isFalse()
    }

    @Test
    fun `stale attempt is fenced - a zombie worker cannot overwrite progress, cursor, errors or finish`() {
        val job = service.create(JobType.REINDEX_ALL, emptyMap(), "alice")
        val zombie = claim(job.id!!)!!
        assertThat(service.markRunning(job.id!!, leaseSeconds = 60)).isTrue()
        assertThat(service.reportProgress(job.id!!, zombie, done = 1, total = 10, currentItem = "a.md")).isTrue()

        // recovery: lease истёк, задачу перехватил новый воркер → attempt = 2
        jdbc.update("update jobs set lease_until = now() - interval '1 hour' where id = ?", job.id)
        val live = claim(job.id!!)!!
        assertThat(live).isEqualTo(zombie + 1)
        assertThat(service.markRunning(job.id!!, leaseSeconds = 60)).isTrue()

        // zombie (attempt 1) пишет — всё отклоняется
        assertThat(service.reportProgress(job.id!!, zombie, done = 9, total = 10, currentItem = "zombie.md")).isFalse()
        assertThat(service.updateCursor(job.id!!, zombie, "zombie-cursor")).isFalse()
        assertThat(service.updateParams(job.id!!, zombie, mapper.createObjectNode().put("plan", "zombie"))).isFalse()
        assertThat(service.appendPerItemError(job.id!!, zombie, "z.md", "boom")).isFalse()
        assertThat(service.finish(job.id!!, zombie, JobStatus.SUCCEEDED, result = mapper.createObjectNode().put("done", 9)))
            .isFalse()

        val untouched = jobs.findById(job.id!!).orElseThrow()
        assertThat(untouched.status).isEqualTo(JobStatus.RUNNING)
        assertThat(untouched.attempt).isEqualTo(live)
        assertThat(untouched.progressDone).isEqualTo(1)
        assertThat(untouched.progressTotal).isEqualTo(10)
        assertThat(untouched.currentItem).isEqualTo("a.md")
        assertThat(untouched.lastCursor).isNull()
        assertThat(untouched.params.has("plan")).isFalse()
        assertThat(untouched.perItemErrors).isEmpty()
        assertThat(untouched.result).isNull()
        assertThat(untouched.finishedAt).isNull()

        // живой воркер продолжает и завершает; чекпоинт params (план импорта) пишет только живой attempt
        assertThat(service.reportProgress(job.id!!, live, done = 2, total = 10)).isTrue()
        assertThat(service.updateParams(job.id!!, live, mapper.createObjectNode().put("plan", "live"))).isTrue()
        assertThat(jobs.findById(job.id!!).orElseThrow().params.path("plan").asText()).isEqualTo("live")
        assertThat(service.finish(job.id!!, live, JobStatus.SUCCEEDED)).isTrue()
        assertThat(jobs.findById(job.id!!).orElseThrow().status).isEqualTo(JobStatus.SUCCEEDED)
    }

    @Test
    fun `markRunning is a one-shot first step - live lease is not re-run, terminal is refused, expired lease recovers`() {
        val job = service.create(JobType.REINDEX_ALL, emptyMap(), "alice")
        val id = job.id!!
        val attempt = claim(id)!!

        assertThat(service.markRunning(id, leaseSeconds = 120)).isTrue()
        val running = jobs.findById(id).orElseThrow()
        assertThat(running.status).isEqualTo(JobStatus.RUNNING)
        assertThat(running.attempt).isEqualTo(attempt)
        val startedAt = running.startedAt
        assertThat(startedAt).isNotNull()
        // lease считается от часов БД: остаток в БД ≈ leaseSeconds независимо от часов JVM
        assertThat(secondsOfLeaseLeft(id)).isBetween(115.0, 120.5)

        // повторный вызов на живой lease → false; started_at и lease не тронуты
        assertThat(service.markRunning(id, leaseSeconds = 1)).isFalse()
        val again = jobs.findById(id).orElseThrow()
        assertThat(again.startedAt).isEqualTo(startedAt)
        assertThat(secondsOfLeaseLeft(id)).isBetween(115.0, 120.5)

        // recovery: lease истёк → RUNNING перезапускается, started_at переживает попытку
        jdbc.update("update jobs set lease_until = now() - interval '1 hour' where id = ?", id)
        assertThat(service.markRunning(id, leaseSeconds = 120)).isTrue()
        val recovered = jobs.findById(id).orElseThrow()
        assertThat(recovered.status).isEqualTo(JobStatus.RUNNING)
        assertThat(recovered.attempt).isEqualTo(attempt)
        assertThat(recovered.startedAt).isEqualTo(startedAt)
        assertThat(secondsOfLeaseLeft(id)).isBetween(115.0, 120.5)

        // терминальная задача → false
        assertThat(service.finish(id, attempt, JobStatus.SUCCEEDED)).isTrue()
        assertThat(service.markRunning(id, leaseSeconds = 60)).isFalse()
        assertThat(jobs.findById(id).orElseThrow().status).isEqualTo(JobStatus.SUCCEEDED)

        // отменённая из QUEUED → false: воркер её больше не поднимет
        val cancelled = service.create(JobType.REINDEX_ALL, emptyMap(), "alice")
        service.requestCancel(cancelled.id!!, "alice", isAdmin = false)
        assertThat(service.markRunning(cancelled.id!!, leaseSeconds = 60)).isFalse()
        assertThat(jobs.findById(cancelled.id!!).orElseThrow().status).isEqualTo(JobStatus.CANCELLED)

        assertThat(service.markRunning(missingId(), leaseSeconds = 60)).isFalse()
    }

    @Test
    fun `oversized per-item fields, cursor, current item and finish error are truncated`() {
        val job = service.create(JobType.REINDEX_ALL, emptyMap(), "alice")
        val attempt = claim(job.id!!)!!
        service.markRunning(job.id!!, leaseSeconds = 60)

        assertThat(service.reportProgress(job.id!!, attempt, done = 1, total = 2, currentItem = "c".repeat(600))).isTrue()
        assertThat(service.updateCursor(job.id!!, attempt, "c".repeat(600))).isTrue()
        assertThat(service.appendPerItemError(job.id!!, attempt, "x".repeat(600), "m".repeat(5000))).isTrue()
        assertThat(service.appendPerItemError(job.id!!, attempt, "short.md", "short")).isTrue()
        val stored = jobs.findById(job.id!!).orElseThrow()
        assertThat(stored.currentItem).hasSize(512)
        assertThat(stored.lastCursor).hasSize(512)
        val entry = stored.perItemErrors.first()
        assertThat(entry.path("item").asText()).hasSize(512)
        assertThat(entry.path("message").asText()).hasSize(4000)
        assertThat(stored.perItemErrors[1].path("item").asText()).isEqualTo("short.md")
        assertThat(stored.perItemErrors[1].path("message").asText()).isEqualTo("short")

        assertThat(service.finish(job.id!!, attempt, JobStatus.FAILED, error = "e".repeat(5000))).isTrue()
        assertThat(jobs.findById(job.id!!).orElseThrow().error).hasSize(4000)
    }

    @Test
    fun `result renders as plain JSON through the Jackson 3 mapper used for HTTP bodies`() {
        val job = service.create(JobType.REINDEX_ALL, emptyMap(), "alice")
        val attempt = claim(job.id!!)!!
        service.markRunning(job.id!!, leaseSeconds = 60)
        val result = mapper.createObjectNode()
            .put("total", 2)
            .put("ratio", 0.5)
            .put("dryRun", false)
            .put("note", "ok")
        result.putNull("missing")
        result.putArray("pages").add("a.md").add("b.md")
        result.putObject("nested").put("ok", true)
        assertThat(service.finish(job.id!!, attempt, JobStatus.SUCCEEDED, result = result)).isTrue()

        // Jackson 3 сериализовал бы jackson-2 JsonNode как bean ({"array":false,…,"nodeType":"OBJECT"})
        val tree = wire.readTree(wire.writeValueAsString(service.get(job.id!!, "alice", isAdmin = false)))
        val rendered = tree.get("result")
        assertThat(rendered.isObject()).isTrue()
        assertThat(rendered.has("nodeType")).isFalse()
        assertThat(rendered.get("total").isNumber()).isTrue()
        assertThat(rendered.get("total").asInt()).isEqualTo(2)
        assertThat(rendered.get("ratio").asDouble()).isEqualTo(0.5)
        assertThat(rendered.get("dryRun").asBoolean()).isFalse()
        assertThat(rendered.get("note").asText()).isEqualTo("ok")
        assertThat(rendered.get("missing").isNull()).isTrue()
        assertThat(rendered.get("pages").isArray()).isTrue()
        assertThat(rendered.get("pages").size()).isEqualTo(2)
        assertThat(rendered.get("pages").get(1).asText()).isEqualTo("b.md")
        assertThat(rendered.get("nested").get("ok").asBoolean()).isTrue()
        // список отдаёт тот же result
        val listed = wire.readTree(wire.writeValueAsString(service.list("alice", isAdmin = false)))
        assertThat(listed.get(0).get("result").get("total").asInt()).isEqualTo(2)

        // null-результат остаётся JSON null
        val queued = service.create(JobType.REINDEX_ALL, emptyMap(), "alice")
        val queuedJson = wire.readTree(wire.writeValueAsString(service.get(queued.id!!, "alice", isAdmin = false)))
        assertThat(queuedJson.get("result").isNull()).isTrue()
    }

    @Test
    fun `purge deletes only terminal jobs finished before cutoff and keeps queued, running and fresh terminal`() {
        val cutoff = Instant.parse("2026-11-01T00:00:00Z")
        // terminal и старые (по finished_at) — удаляются, все три terminal-статуса
        val oldSucceeded = insertJob("alice", JobStatus.SUCCEEDED, createdAt = "2026-10-30T00:00:00Z", finishedAt = "2026-10-31T23:59:59Z")
        val oldFailed = insertJob("bob", JobStatus.FAILED, createdAt = "2026-05-01T00:00:00Z", finishedAt = "2026-05-01T00:00:00Z")
        val oldCancelled = insertJob("carol", JobStatus.CANCELLED, createdAt = "2026-01-01T00:00:00Z", finishedAt = "2026-01-01T00:00:00Z")
        // terminal, но ровно на cutoff и после — остаются: «старше cutoff» строго
        val atCutoff = insertJob("alice", JobStatus.SUCCEEDED, finishedAt = "2026-11-01T00:00:00Z")
        val fresh = insertJob("alice", JobStatus.FAILED, finishedAt = "2026-12-19T00:00:00Z")
        // не-terminal — остаются, даже созданные давно (finished_at у них NULL)
        val queued = insertJob("alice", JobStatus.QUEUED, createdAt = "2026-01-01T00:00:00Z")
        val running = insertJob("alice", JobStatus.RUNNING, createdAt = "2026-01-01T00:00:00Z")

        assertThat(service.purgeTerminalJobsOlderThan(cutoff)).isEqualTo(3)

        assertThat(remainingIds()).containsExactlyInAnyOrder(atCutoff, fresh, queued, running)
    }

    @Test
    fun `purge counts real terminal transitions and is a no-op when nothing is old enough`() {
        val cancelled = service.create(JobType.REINDEX_ALL, emptyMap(), "alice")
        service.requestCancel(cancelled.id!!, "alice", isAdmin = false) // QUEUED → CANCELLED: finished_at = now
        val succeeded = service.create(JobType.REINDEX_ALL, emptyMap(), "bob")
        val attempt = claim(succeeded.id!!)!!
        service.markRunning(succeeded.id!!, leaseSeconds = 60)
        assertThat(service.finish(succeeded.id!!, attempt, JobStatus.SUCCEEDED)).isTrue()

        // месяц назад ничего не завершалось — retention ничего не трогает
        assertThat(service.purgeTerminalJobsOlderThan(Instant.now().minus(Duration.ofDays(30)))).isZero()
        assertThat(remainingIds()).containsExactlyInAnyOrder(cancelled.id, succeeded.id)

        // cutoff в будущем забирает обе завершённые (finished_at < cutoff) и возвращает счётчик
        assertThat(service.purgeTerminalJobsOlderThan(Instant.now().plusSeconds(60))).isEqualTo(2)
        assertThat(remainingIds()).isEmpty()
        assertThat(service.purgeTerminalJobsOlderThan(Instant.now().plusSeconds(60))).isZero()
    }

    @Test
    fun `purge deletes in batches of RETENTION_BATCH_SIZE until the batch comes back empty`() {
        val cutoff = Instant.parse("2026-11-01T00:00:00Z")
        val batchSize = JobService.RETENTION_BATCH_SIZE
        val oldCount = batchSize * 2 + 500 // два полных батча и неполный, затем пустой
        jdbc.update(
            """
            insert into jobs (type, owner_username, status, finished_at)
            select 'REINDEX_ALL', 'alice', 'SUCCEEDED', '2026-10-01T00:00:00Z'::timestamptz from generate_series(1, ?)
            """.trimIndent(),
            oldCount
        )
        val fresh = insertJob("alice", JobStatus.FAILED, finishedAt = "2026-12-19T00:00:00Z")
        val queued = insertJob("alice", JobStatus.QUEUED)

        // Один батч — ровно batchSize строк; его tx закоммичена к возврату: счётчик читается снаружи без ожидания
        assertThat(claims.deleteTerminalFinishedBeforeBatch(cutoff, batchSize)).isEqualTo(batchSize)
        assertThat(countJobs()).isEqualTo(oldCount - batchSize + 2)

        // Сервис докручивает батчи до пустого и суммирует: осталось oldCount − batchSize старых строк
        assertThat(service.purgeTerminalJobsOlderThan(cutoff)).isEqualTo(oldCount - batchSize)
        assertThat(remainingIds()).containsExactlyInAnyOrder(fresh, queued)
        assertThat(service.purgeTerminalJobsOlderThan(cutoff)).isZero()
    }

    /**
     * Эмуляция claimNext (Этап 2): единственное место, где растёт `attempt`; возвращает новый токен.
     * Как настоящий claimNext, ставит `started_at = now()` от часов БД (markRunning его не трогает).
     */
    private fun claim(id: UUID): Int? {
        val claimed = jdbc.update(
            """
            update jobs set attempt = attempt + 1, started_at = now()
            where id = ? and (status = 'QUEUED' or (status = 'RUNNING' and lease_until < now()))
            """.trimIndent(),
            id
        ) == 1
        return if (claimed) jdbc.queryForObject("select attempt from jobs where id = ?", Int::class.java, id) else null
    }

    private fun secondsOfLeaseLeft(id: UUID): Double = requireNotNull(
        jdbc.queryForObject(
            "select extract(epoch from (lease_until - now()))::double precision from jobs where id = ?",
            Double::class.java,
            id
        )
    ) { "job $id not found" }

    private fun missingId(): UUID = UUID.randomUUID()

    /** Сырой insert для retention-сценариев: finished_at в прошлом сервис дать не может (он ставит now()). */
    private fun insertJob(
        owner: String,
        status: JobStatus,
        createdAt: String = "2026-12-20T00:00:00Z",
        finishedAt: String? = null
    ): UUID {
        val id = UUID.randomUUID()
        jdbc.update(
            """
            insert into jobs (id, type, owner_username, status, created_at, finished_at)
            values (?, 'REINDEX_ALL', ?, ?, ?::timestamptz, ?::timestamptz)
            """.trimIndent(),
            id, owner, status.name, createdAt, finishedAt
        )
        return id
    }

    private fun remainingIds(): List<UUID> = jdbc.queryForList("select id from jobs", UUID::class.java).filterNotNull()

    private fun countJobs(): Int = jdbc.queryForObject("select count(*) from jobs", Int::class.java)!!
}
