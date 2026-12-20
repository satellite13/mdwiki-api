package com.mdwiki.integration

import com.fasterxml.jackson.databind.ObjectMapper
import com.mdwiki.model.Job
import com.mdwiki.model.JobStatus
import com.mdwiki.model.JobType
import com.mdwiki.repository.JobRepository
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/**
 * Этап 1 jobs: Liquibase применяет `015-jobs`, таблица и индексы на месте, строка
 * проходит через JPA-сущность (jsonb-поля, defaults). Контекст поднимается с
 * `ddl-auto: validate`, поэтому несовпадение сущности и DDL роняет весь класс.
 * `016-jobs-idx` (Этап 5) — partial index под retention-батчи.
 */
@SpringBootTest
class JobsSchemaIntegrationTest {
    @Autowired lateinit var jdbc: JdbcTemplate
    @Autowired lateinit var jobs: JobRepository
    @Autowired lateinit var mapper: ObjectMapper

    @Test
    fun `015-jobs and 016-jobs-idx changeSets are applied with table and indexes`() {
        assertThat(jdbc.queryForObject("select to_regclass('public.jobs') is not null", Boolean::class.java)).isTrue()
        assertThat(jdbc.queryForList(
            "select id from databasechangelog where id = '015-jobs' and author = 'mdwiki'", String::class.java
        )).containsExactly("015-jobs")
        assertThat(jdbc.queryForList(
            "select id from databasechangelog where id = '016-jobs-idx' and author = 'mdwiki'", String::class.java
        )).containsExactly("016-jobs-idx")

        val indexes = jdbc.queryForList(
            "select indexname from pg_indexes where schemaname = current_schema() and tablename = 'jobs'",
            String::class.java
        )
        assertThat(indexes).contains("idx_jobs_claim", "idx_jobs_type_status", "idx_jobs_owner_created", "idx_jobs_terminal_finished")

        // retention идёт по partial index: только terminal-строки с finished_at
        assertThat(jdbc.queryForObject(
            "select indexdef from pg_indexes where schemaname = current_schema() and indexname = 'idx_jobs_terminal_finished'",
            String::class.java
        )).contains("(finished_at)").contains("WHERE")

        val columns = jdbc.queryForList(
            """
            select column_name from information_schema.columns
            where table_schema = current_schema() and table_name = 'jobs' order by ordinal_position
            """.trimIndent(),
            String::class.java
        )
        assertThat(columns).containsExactly(
            "id", "type", "status", "owner_username", "params", "progress_total", "progress_done",
            "progress_failed", "current_item", "last_cursor", "result", "per_item_errors", "error",
            "attempt", "cancel_requested", "lease_until", "created_at", "started_at", "finished_at"
        )
    }

    @Test
    @Transactional
    fun `entity insert round-trips jsonb fields and defaults`() {
        val params = mapper.createObjectNode().put("dryRun", false)
        val job = jobs.saveAndFlush(Job(
            type = JobType.REINDEX_ALL,
            ownerUsername = "schema-${UUID.randomUUID()}",
            params = params
        ))

        assertThat(job.id).isNotNull()
        val row = jdbc.queryForMap(
            "select type, status, owner_username, params::text as params, per_item_errors::text as per_item_errors, " +
                "progress_total, progress_done, progress_failed, attempt, cancel_requested, lease_until, result " +
                "from jobs where id = ?",
            job.id
        )
        assertThat(row["type"]).isEqualTo("REINDEX_ALL")
        assertThat(row["status"]).isEqualTo("QUEUED")
        assertThat(mapper.readTree(row["params"].toString())).isEqualTo(params)
        assertThat(mapper.readTree(row["per_item_errors"].toString()).isArray).isTrue()
        assertThat(mapper.readTree(row["per_item_errors"].toString())).isEmpty()
        assertThat(row["progress_total"]).isEqualTo(0)
        assertThat(row["progress_done"]).isEqualTo(0)
        assertThat(row["progress_failed"]).isEqualTo(0)
        assertThat(row["attempt"]).isEqualTo(0)
        assertThat(row["cancel_requested"]).isEqualTo(false)
        assertThat(row["lease_until"]).isNull()
        assertThat(row["result"]).isNull()

        val errors = mapper.createArrayNode().add(mapper.createObjectNode().put("item", "a.md").put("message", "boom"))
        val loaded = jobs.findById(job.id!!).orElseThrow()
        assertThat(loaded.params).isEqualTo(params)
        assertThat(loaded.perItemErrors.isArray).isTrue()
        assertThat(loaded.perItemErrors).isEmpty()
        loaded.status = JobStatus.RUNNING
        loaded.perItemErrors = errors
        loaded.result = mapper.createObjectNode().put("total", 3)
        loaded.lastCursor = "cursor-1"
        loaded.currentItem = "a.md"
        loaded.error = "err"
        jobs.saveAndFlush(loaded)

        val reread = jdbc.queryForMap("select status, per_item_errors::text as per_item_errors, result::text as result, last_cursor from jobs where id = ?", job.id)
        assertThat(reread["status"]).isEqualTo("RUNNING")
        assertThat(mapper.readTree(reread["per_item_errors"].toString())).isEqualTo(errors)
        assertThat(mapper.readTree(reread["result"].toString())).isEqualTo(loaded.result)
        assertThat(reread["last_cursor"]).isEqualTo("cursor-1")
        assertThat(jobs.findById(job.id!!).orElseThrow().perItemErrors).isEqualTo(errors)
    }

    @Test
    @Transactional
    fun `raw SQL insert relying on column defaults is readable through the entity`() {
        val id = UUID.randomUUID()
        jdbc.update(
            "insert into jobs(id, type, owner_username) values (?, ?, ?)",
            id, "REINDEX_ALL", "schema-raw-${UUID.randomUUID()}"
        )

        val loaded = jobs.findById(id).orElseThrow()
        assertThat(loaded.type).isEqualTo(JobType.REINDEX_ALL)
        assertThat(loaded.status).isEqualTo(JobStatus.QUEUED)
        assertThat(loaded.params).isEqualTo(mapper.createObjectNode())
        assertThat(loaded.perItemErrors).isEqualTo(mapper.createArrayNode())
        assertThat(loaded.progressTotal).isZero()
        assertThat(loaded.attempt).isZero()
        assertThat(loaded.cancelRequested).isFalse()
        assertThat(loaded.createdAt).isNotNull()
    }
}
