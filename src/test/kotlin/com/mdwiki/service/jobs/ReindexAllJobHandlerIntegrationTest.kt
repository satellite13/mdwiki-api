package com.mdwiki.service.jobs

import com.fasterxml.jackson.databind.ObjectMapper
import com.mdwiki.config.JobsRunnerConfig
import com.mdwiki.model.JobStatus
import com.mdwiki.model.JobType
import com.mdwiki.model.Page
import com.mdwiki.rag.EmbeddingProvider
import com.mdwiki.repository.JobClaimRepository
import com.mdwiki.repository.JobRepository
import com.mdwiki.repository.PageRepository
import com.mdwiki.service.JobService
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.whenever
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.transaction.PlatformTransactionManager
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * [ReindexAllJobHandler] против реальной БД: happy path, отмена между страницами, resume по
 * курсору после «падения» воркера, per-item errors и контракт params.
 *
 * [EmbeddingProvider] мокается ([MockitoBean]), RagService и реальный ChunkingService остаются
 * настоящими — page_chunks действительно заполняются. Счётчик вызовов индексации ведётся по
 * первой строке текста эмбеддинга (RagDocumentText ставит title страницы первым — это ключ
 * [embedCallsByTitle]). Задержкой эмбеддинга эмулируется медленная индексация для cancel-теста.
 *
 * Контекстный runner не стартует (глобально `MDWIKI_JOBS_STARTUP_ENABLED=false`); каждый тест
 * водит выделенный [JobRunner] с реальным handler-бином через processDueNow()/recovery().
 */
@SpringBootTest
class ReindexAllJobHandlerIntegrationTest {
    @Autowired lateinit var handler: ReindexAllJobHandler
    @Autowired lateinit var claims: JobClaimRepository
    @Autowired lateinit var service: JobService
    @Autowired lateinit var jobs: JobRepository
    @Autowired lateinit var pages: PageRepository
    @Autowired lateinit var ragService: com.mdwiki.rag.RagService
    @Autowired lateinit var jdbc: JdbcTemplate
    @Autowired lateinit var mapper: ObjectMapper
    @Autowired lateinit var transactionManager: PlatformTransactionManager
    @MockitoBean lateinit var embeddingProvider: EmbeddingProvider

    /** Выделенный раннер теста: claim'ы только по явному вызову, фоновые поллеры не просыпаются. */
    private lateinit var runner: JobRunner

    /** Сколько раз страница с таким title уходила в эмбеддер. */
    private val embedCallsByTitle = ConcurrentHashMap<String, Int>()
    private var embeddingDimension = 0

    @BeforeEach
    fun setUp() {
        // handler перебирает ВСЕ активные страницы: чистим мусор прошлых тестов, чтобы total/result
        // были точными. links чистится первым — единственная FK на pages без ON DELETE CASCADE.
        jdbc.update("delete from links")
        jdbc.update("delete from pages")
        jdbc.update("delete from jobs")
        embedCallsByTitle.clear()
        embeddingDimension = embeddingDimension()
        runner = JobRunner(claims, service, listOf(handler), JobsRunnerConfig(pollIntervalMs = 3_600_000), mapper, transactionManager)
    }

    @Test
    fun `reindex job indexes every active page and records result, progress and cursor`() {
        mockEmbedding()
        repeat(3) { index -> newPage("Reindex Page $index") }
        val job = service.create(JobType.REINDEX_ALL, emptyMap(), "alice")

        runner.processDueNow()

        val done = jobs.findById(job.id!!).orElseThrow()
        assertThat(done.status).isEqualTo(JobStatus.SUCCEEDED)
        assertThat(done.attempt).isEqualTo(1)
        assertThat(done.startedAt).isNotNull()
        assertThat(done.finishedAt).isNotNull()
        assertThat(done.leaseUntil).isNull()
        // прогресс-цепочка: 0/3 → 3/3 без провалов, currentItem — последняя в id-порядке страница
        assertThat(done.progressTotal).isEqualTo(3)
        assertThat(done.progressDone).isEqualTo(3)
        assertThat(done.progressFailed).isEqualTo(0)
        assertThat(done.currentItem).isEqualTo(jdbc.queryForObject("select slug from pages where deleted_at is null order by id desc limit 1", String::class.java))
        assertThat(done.lastCursor).isEqualTo(activeIdsInDbOrder().last().toString())
        assertThat(done.error).isNull()
        // result совместим с SyncService.ReindexResult
        assertThat(done.result?.path("total")?.asInt()).isEqualTo(3)
        assertThat(done.result?.path("reindexed")?.asInt()).isEqualTo(3)
        assertThat(done.result?.path("failed")?.asInt()).isEqualTo(0)
        // page_chunks заполнены, каждая страница проиндексирована ровно один раз
        for (pageId in activeIdsInDbOrder()) {
            assertThat(chunkCount(pageId)).isEqualTo(1)
        }
        assertThat(embedCallsByTitle.values).containsOnly(1)
        assertThat(embedCallsByTitle).hasSize(3)
    }

    @Test
    fun `cancel between pages stops the run - processed pages are recorded in cursor and chunks`() {
        mockEmbedding { Thread.sleep(EMBED_DELAY_MS) }
        repeat(4) { index -> newPage("Cancel Page $index") }
        val job = service.create(JobType.REINDEX_ALL, emptyMap(), "alice")

        val worker = thread(start = true) { runner.processDueNow() }
        try {
            await { statusOf(job.id!!) == JobStatus.RUNNING }
            await { progressDoneOf(job.id!!) >= 1 }
            service.requestCancel(job.id!!, "alice", isAdmin = false)
            await { statusOf(job.id!!) == JobStatus.CANCELLED }
        } finally {
            worker.join(TimeUnit.SECONDS.toMillis(10))
        }

        val cancelled = jobs.findById(job.id!!).orElseThrow()
        val done = cancelled.progressDone
        // cancel приземлился посреди прогона: часть страниц обработана, но не все
        assertThat(done).isBetween(1, 3)
        assertThat(cancelled.progressTotal).isEqualTo(4)
        assertThat(cancelled.cancelRequested).isTrue()
        assertThat(cancelled.leaseUntil).isNull()
        // курсор = последняя проиндексированная страница: resume не переиндексирует уже готовые
        val orderedIds = activeIdsInDbOrder()
        assertThat(cancelled.lastCursor).isEqualTo(orderedIds[done - 1].toString())
        // CANCELLED-результат раннера: {cancelledAt: {done, total}}
        assertThat(cancelled.result?.path("cancelledAt")?.path("done")?.asInt()).isEqualTo(done)
        assertThat(cancelled.result?.path("cancelledAt")?.path("total")?.asInt()).isEqualTo(4)
        // обработанные страницы имеют чанки, необработанные — нет
        orderedIds.take(done).forEach { assertThat(chunkCount(it)).isEqualTo(1) }
        orderedIds.drop(done).forEach { assertThat(chunkCount(it)).isEqualTo(0) }
    }

    @Test
    fun `crash after cursor update resumes from cursor - pages before cursor are not reindexed`() {
        mockEmbedding()
        repeat(3) { index -> newPage("Resume Page $index") }
        val orderedIds = activeIdsInDbOrder()
        val firstId = orderedIds.first()
        // страница до курсора действительно проиндексирована в погибшей попытке (чанки останутся,
        // счётчик эмбеддингов сбрасываем — попытка 2 её индексировать не должна)
        ragService.indexPage(pages.findById(firstId).orElseThrow())
        embedCallsByTitle.clear()

        // «падение» воркера сразу после updateCursor первой страницы: строка RUNNING с истёкшим lease
        val job = service.create(JobType.REINDEX_ALL, emptyMap(), "alice")
        jdbc.update(
            "update jobs set status = 'RUNNING', attempt = 1, started_at = now(), progress_total = 3, " +
                "progress_done = 1, last_cursor = ?, lease_until = now() - interval '1 hour' where id = ?",
            firstId.toString(), job.id
        )

        // recovery возвращает задачу в очередь без инкремента attempt; claim следующей попытки = attempt 2
        assertThat(runner.recovery()).isEqualTo(1)
        assertThat(statusOf(job.id!!)).isEqualTo(JobStatus.QUEUED)

        runner.processDueNow()

        val resumed = jobs.findById(job.id!!).orElseThrow()
        assertThat(resumed.status).isEqualTo(JobStatus.SUCCEEDED)
        assertThat(resumed.attempt).isEqualTo(2)
        // страница до курсора не индексируется заново, остальные две — ровно по разу
        val firstTitle = titleOf(firstId)
        assertThat(embedCallsByTitle.keys).doesNotContain(firstTitle)
        assertThat(embedCallsByTitle).hasSize(2)
        assertThat(embedCallsByTitle.values).containsOnly(1)
        // продолжение с курсора: done растёт только по страницам после курсора
        assertThat(resumed.progressDone).isEqualTo(2)
        assertThat(resumed.progressTotal).isEqualTo(3)
        assertThat(resumed.lastCursor).isEqualTo(orderedIds.last().toString())
        assertThat(resumed.result?.path("total")?.asInt()).isEqualTo(3)
        assertThat(resumed.result?.path("reindexed")?.asInt()).isEqualTo(2)
        assertThat(resumed.result?.path("failed")?.asInt()).isEqualTo(0)
        // все три страницы в итоге имеют чанки (страница до курсора была готова до «падения»)
        orderedIds.forEach { assertThat(chunkCount(it)).isEqualTo(1) }
    }

    @Test
    fun `page failure is recorded per item and does not abort the run`() {
        val brokenSlug = "broken-page-${UUID.randomUUID()}"
        pages.saveAndFlush(Page(slug = "good-page-1-${UUID.randomUUID()}", title = "Good Page 1", contentMd = "good body 1"))
        pages.saveAndFlush(Page(slug = brokenSlug, title = "Broken Page", contentMd = "broken body"))
        val goodPage2 = pages.saveAndFlush(Page(slug = "good-page-2-${UUID.randomUUID()}", title = "Good Page 2", contentMd = "good body 2"))
        // провал эмбеддинга для одной страницы: indexPage ретраит без задержек и бросает
        // IllegalStateException("Embedding failed for page '<slug>'") — handler ловит и продолжает.
        // Счётчик инкрементируется ДО ветки провала — иначе ретраи не увидеть.
        whenever(embeddingProvider.embed(any<List<String>>())).thenAnswer { invocation ->
            @Suppress("UNCHECKED_CAST")
            val texts = invocation.getArgument(0) as List<String>
            texts.forEach { text -> embedCallsByTitle.merge(text.substringBefore('\n'), 1, Int::plus) }
            if (texts.any { it.startsWith("Broken Page") }) throw IllegalStateException("embedding provider down")
            texts.map { FloatArray(embeddingDimension) { 0.01f } }
        }
        val job = service.create(JobType.REINDEX_ALL, emptyMap(), "alice")

        runner.processDueNow()

        val done = jobs.findById(job.id!!).orElseThrow()
        assertThat(done.status).isEqualTo(JobStatus.SUCCEEDED)
        assertThat(done.progressDone).isEqualTo(3)
        assertThat(done.progressFailed).isEqualTo(1)
        assertThat(done.result?.path("total")?.asInt()).isEqualTo(3)
        assertThat(done.result?.path("reindexed")?.asInt()).isEqualTo(2)
        assertThat(done.result?.path("failed")?.asInt()).isEqualTo(1)
        // per-item errors: slug упавшей страницы и сообщение без ввода пользователя
        val errors = done.perItemErrors
        assertThat(errors).hasSize(1)
        assertThat(errors.first().path("item").asText()).isEqualTo(brokenSlug)
        assertThat(errors.first().path("message").asText()).isEqualTo("Embedding failed for page '$brokenSlug'")
        // остальные страницы проиндексированы, упавшая — без чанков
        assertThat(chunkCount(goodPage2.id!!)).isEqualTo(1)
        // хорошие — по одному вызову, упавшая ретраится embeddingIndexAttempts (3) раз
        assertThat(embedCallsByTitle).containsEntry("Good Page 1", 1).containsEntry("Good Page 2", 1).containsEntry("Broken Page", 3)
        assertThat(jdbc.queryForObject("select count(*) from page_chunks", Long::class.java)).isEqualTo(2)
    }

    @Test
    fun `non-object params fail the job before any write`() {
        // params пишутся в БД напрямую: JSON-массив вместо объекта (битый JSON уже ловит readTree раннера)
        val id = UUID.randomUUID()
        jdbc.update(
            "insert into jobs(id, type, owner_username, params) values (?, ?, ?, ?::jsonb)",
            id, "REINDEX_ALL", "alice", "[1,2,3]"
        )

        runner.processDueNow()

        val failed = jdbc.queryForMap("select status, error, progress_done, last_cursor from jobs where id = ?", id)
        assertThat(failed["status"]).isEqualTo("FAILED")
        assertThat(failed["error"]).isEqualTo("Job params must be a JSON object")
        assertThat(failed["progress_done"]).isEqualTo(0)
        assertThat(failed["last_cursor"]).isNull()
    }

    // ---- helpers ----

    private fun mockEmbedding(extra: (List<String>) -> Unit = {}) {
        whenever(embeddingProvider.embed(any<List<String>>())).thenAnswer { invocation ->
            @Suppress("UNCHECKED_CAST")
            val texts = invocation.getArgument(0) as List<String>
            extra(texts)
            texts.forEach { text -> embedCallsByTitle.merge(text.substringBefore('\n'), 1, Int::plus) }
            texts.map { FloatArray(embeddingDimension) { 0.01f } }
        }
    }

    private fun newPage(title: String): Page = pages.saveAndFlush(
        Page(
            slug = title.lowercase().replace(' ', '-') + "-" + UUID.randomUUID(),
            title = title,
            contentMd = title.lowercase().replace(' ', '-') + " body"
        )
    )

    /** Порядок id — порядок PostgreSQL: курсор и итерация сравнивают uuid в БД, не в JVM. */
    private fun activeIdsInDbOrder(): List<UUID> =
        jdbc.queryForList("select id from pages where deleted_at is null order by id", UUID::class.java).filterNotNull()

    private fun titleOf(id: UUID): String =
        jdbc.queryForObject("select title from pages where id = ?", String::class.java, id)!!

    private fun chunkCount(pageId: UUID): Long =
        jdbc.queryForObject("select count(*) from page_chunks where page_id = ?", Long::class.java, pageId)!!

    private fun statusOf(id: UUID): JobStatus =
        JobStatus.valueOf(requireNotNull(jdbc.queryForObject("select status from jobs where id = ?", String::class.java, id)))

    private fun progressDoneOf(id: UUID): Int =
        jdbc.queryForObject("select progress_done from jobs where id = ?", Int::class.java, id)!!

    private fun embeddingDimension(): Int = jdbc.queryForObject(
        """
        SELECT a.atttypmod
        FROM pg_attribute a
        JOIN pg_class c ON c.oid = a.attrelid
        JOIN pg_namespace n ON n.oid = c.relnamespace
        WHERE n.nspname = current_schema()
          AND c.relname = 'page_chunks'
          AND a.attname = 'embedding'
        """.trimIndent(),
        Int::class.java
    )!!

    private fun await(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(12)
        while (System.nanoTime() < deadline) {
            if (condition()) return
            Thread.sleep(20)
        }
        assertThat(condition()).isTrue()
    }

    private companion object {
        /** Задержка эмбеддинга в cancel-тесте: делает окно между страницами стабильным. */
        const val EMBED_DELAY_MS = 150L
    }
}
