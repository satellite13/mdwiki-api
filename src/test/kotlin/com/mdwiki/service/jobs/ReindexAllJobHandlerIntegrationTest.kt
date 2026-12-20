package com.mdwiki.service.jobs

import tools.jackson.databind.json.JsonMapper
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * [ReindexAllJobHandler] против реальной БД: happy path, отмена между страницами, resume по
 * курсору после «падения» воркера, per-item errors (включая cap) и контракт params.
 *
 * [EmbeddingProvider] мокается ([MockitoBean]), RagService и реальный ChunkingService остаются
 * настоящими — page_chunks действительно заполняются. Счётчик вызовов индексации ведётся по
 * первой строке текста эмбеддинга (RagDocumentText ставит title страницы первым — это ключ
 * [embedCallsByTitle]). Отмена синхронизируется latch'ем на N-м вызове эмбеддинга: воркер
 * замирает внутри индексации, пока cancel_requested не закоммичен, — окно гарантировано,
 * а не таймингом задержек.
 *
 * Пул явно расширен до 4 (как в JobClaimOverlapIntegrationTest): build.gradle.kts ставит
 * env pool-size=1, а cancel-тест держит worker'а внутри indexPage-транзакции (соединение занято),
 * пока тестовый поток коммитит отмену — при одном connection'е это дедлок на пуле.
 * Inline-свойства @SpringBootTest приоритетнее env. Контекстный runner не стартует
 * (глобально `MDWIKI_JOBS_STARTUP_ENABLED=false`); каждый тест водит выделенный [JobRunner]
 * с реальным handler-бином через processDueNow()/recovery().
 */
@SpringBootTest(properties = ["spring.datasource.hikari.maximum-pool-size=4"])
class ReindexAllJobHandlerIntegrationTest {
    @Autowired lateinit var handler: ReindexAllJobHandler
    @Autowired lateinit var claims: JobClaimRepository
    @Autowired lateinit var service: JobService
    @Autowired lateinit var jobs: JobRepository
    @Autowired lateinit var pages: PageRepository
    @Autowired lateinit var ragService: com.mdwiki.rag.RagService
    @Autowired lateinit var jdbc: JdbcTemplate
    @Autowired lateinit var mapper: JsonMapper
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
        // Отмена детерминирована latch'ем, а не таймингом: воркер замирает на эмбеддинге страницы
        // CANCEL_AT_PAGE, пока cancel_requested не закоммичен, — следующий checkCancelled обязан
        // его увидеть, окно «после последнего checkCancelled» исключено.
        val cancelAtPage = 2
        val indexingPageN = CountDownLatch(1)
        val cancelCommitted = CountDownLatch(1)
        var embedCalls = 0
        whenever(embeddingProvider.embed(any<List<String>>())).thenAnswer { invocation ->
            @Suppress("UNCHECKED_CAST")
            val texts = invocation.getArgument(0) as List<String>
            texts.forEach { text -> embedCallsByTitle.merge(text.substringBefore('\n'), 1, Int::plus) }
            embedCalls++
            if (embedCalls == cancelAtPage) {
                indexingPageN.countDown()
                cancelCommitted.await(10, TimeUnit.SECONDS)
            }
            texts.map { FloatArray(embeddingDimension) { 0.01f } }
        }
        repeat(4) { index -> newPage("Cancel Page $index") }
        val job = service.create(JobType.REINDEX_ALL, emptyMap(), "alice")

        val worker = thread(start = true) { runner.processDueNow() }
        try {
            await { statusOf(job.id!!) == JobStatus.RUNNING }
            assertThat(indexingPageN.await(10, TimeUnit.SECONDS)).isTrue()
            service.requestCancel(job.id!!, "alice", isAdmin = false)
            // requestCancel транзакционен: флаг закоммичен до возврата — можно отпускать воркера
            cancelCommitted.countDown()
            await { statusOf(job.id!!) == JobStatus.CANCELLED }
        } finally {
            // страховка: не оставить worker'а ждать latch'а при падении assert'а до countDown
            cancelCommitted.countDown()
            worker.join(TimeUnit.SECONDS.toMillis(10))
        }

        val cancelled = jobs.findById(job.id!!).orElseThrow()
        assertThat(cancelled.status).isEqualTo(JobStatus.CANCELLED)
        // cancel приземлился ровно на границе CANCEL_AT_PAGE|+1: обе страницы обработаны, дальше — ни одна
        assertThat(cancelled.progressDone).isEqualTo(cancelAtPage)
        assertThat(cancelled.progressTotal).isEqualTo(4)
        assertThat(cancelled.progressFailed).isEqualTo(0)
        assertThat(cancelled.cancelRequested).isTrue()
        assertThat(cancelled.leaseUntil).isNull()
        // курсор = последняя проиндексированная страница: resume не переиндексирует уже готовые
        val orderedIds = activeIdsInDbOrder()
        assertThat(cancelled.lastCursor).isEqualTo(orderedIds[cancelAtPage - 1].toString())
        // CANCELLED-результат раннера: {cancelledAt: {done, total}}
        assertThat(cancelled.result?.path("cancelledAt")?.path("done")?.asInt()).isEqualTo(cancelAtPage)
        assertThat(cancelled.result?.path("cancelledAt")?.path("total")?.asInt()).isEqualTo(4)
        // обработанные страницы имеют чанки, необработанные — нет
        orderedIds.take(cancelAtPage).forEach { assertThat(chunkCount(it)).isEqualTo(1) }
        orderedIds.drop(cancelAtPage).forEach { assertThat(chunkCount(it)).isEqualTo(0) }
        assertThat(embedCallsByTitle).hasSize(cancelAtPage)
        assertThat(embedCallsByTitle.values).containsOnly(1)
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
    fun `per-item errors cap at 50 while every failure stays in progress and result`() {
        // каждая страница падает на эмбеддинге: indexPage ретраит без задержек и бросает,
        // handler ловит, продолжает и держит cap массива per_item_errors (контракт 5 этапа 3)
        whenever(embeddingProvider.embed(any<List<String>>()))
            .thenThrow(IllegalStateException("embedding provider down"))
        repeat(60) { index -> newPage("Cap Page $index") }
        val job = service.create(JobType.REINDEX_ALL, emptyMap(), "alice")

        runner.processDueNow()

        val done = jobs.findById(job.id!!).orElseThrow()
        assertThat(done.status).isEqualTo(JobStatus.SUCCEEDED)
        // счётчики учитывают ВСЕ 60 провалов, хотя массив ошибок остановлен на cap'е
        assertThat(done.progressDone).isEqualTo(60)
        assertThat(done.progressFailed).isEqualTo(60)
        assertThat(done.result?.path("total")?.asInt()).isEqualTo(60)
        assertThat(done.result?.path("reindexed")?.asInt()).isEqualTo(0)
        assertThat(done.result?.path("failed")?.asInt()).isEqualTo(60)
        assertThat(done.error).isNull()
        assertThat(done.perItemErrors).hasSize(50)
        // записаны первые 50 страниц в порядке обработки (id), остальные — за cap'ом
        val processedSlugs =
            jdbc.queryForList("select slug from pages where deleted_at is null order by id", String::class.java)
        assertThat(done.perItemErrors.values().map { it.path("item").asText() }).isEqualTo(processedSlugs.take(50))
        // ни одна страница не проиндексирована
        assertThat(jdbc.queryForObject("select count(*) from page_chunks", Long::class.java)).isEqualTo(0)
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

    private fun mockEmbedding() {
        whenever(embeddingProvider.embed(any<List<String>>())).thenAnswer { invocation ->
            @Suppress("UNCHECKED_CAST")
            val texts = invocation.getArgument(0) as List<String>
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
}
