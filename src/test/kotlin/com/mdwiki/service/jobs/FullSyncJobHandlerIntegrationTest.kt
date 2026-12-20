package com.mdwiki.service.jobs

import com.fasterxml.jackson.databind.ObjectMapper
import com.mdwiki.config.JobsRunnerConfig
import com.mdwiki.model.JobStatus
import com.mdwiki.model.JobType
import com.mdwiki.model.Folder
import com.mdwiki.model.Page
import com.mdwiki.rag.EmbeddingProvider
import com.mdwiki.repository.FolderRepository
import com.mdwiki.repository.JobClaimRepository
import com.mdwiki.repository.JobRepository
import com.mdwiki.repository.PageRepository
import com.mdwiki.service.FileWatcherService
import com.mdwiki.service.JobService
import com.mdwiki.service.PageMetadataService
import com.mdwiki.service.SyncService
import com.mdwiki.service.TreeEventsService
import com.mdwiki.service.usecase.WikiSyncEngine
import com.mdwiki.util.PersistentInstant
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.argThat
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean
import org.springframework.transaction.PlatformTransactionManager
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.Comparator
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * [FullSyncJobHandler] против реальной БД и реального content dir (по образцу [ReindexAllJobHandlerIntegrationTest]):
 * happy path (файлы + орфан + вложение), отмена между файлами, resume по курсору после «падения»
 * воркера (фаза файлов, фаза удалений, после последнего удаления), per-item error, отсутствующий
 * корень контента и контракт params.
 *
 * Контекст — со своим content dir ([DynamicPropertySource]); реальный watcher отключён
 * ([MockitoBean] FileWatcherService, как в Wave2PipelineIntegrationTest), иначе он реагирует на
 * файлы теста и гоняется с job'ом. [EmbeddingProvider] мокается: afterCommit-индексация upsert'нутых
 * страниц идёт через DeferredPageIndexer и иначе ходила бы в настоящий провайдер.
 *
 * [WikiSyncEngine] — spy без заглушек по умолчанию (ведёт себя как настоящий движок); заглушки на
 * `syncSingleFile` — детерминированные точки входа: latch на N-м файле для отмены (воркер замирает
 * внутри шага, пока cancel_requested не закоммичен — окно гарантировано, а не таймингом) и бросок
 * для per-item error. [PageMetadataService] и [TreeEventsService] — тоже spy без заглушек: verify
 * безусловной финализации (cleanupOrphanedTags) и `tree-updated`. Пул расширен до 4: cancel-тест держит
 * соединение воркера внутри шага, пока тестовый поток коммитит отмену. Контекстный runner не стартует
 * (глобально `MDWIKI_JOBS_STARTUP_ENABLED=false`); каждый тест водит выделенный [JobRunner] через
 * processDueNow()/recovery().
 */
@SpringBootTest(properties = ["spring.datasource.hikari.maximum-pool-size=4"])
class FullSyncJobHandlerIntegrationTest {
    companion object {
        private val contentDir: Path = Files.createTempDirectory("mdwiki-full-sync-job-")

        @JvmStatic
        @DynamicPropertySource
        fun properties(registry: DynamicPropertyRegistry) {
            registry.add("mdwiki.content-dir") { contentDir.toString() }
        }
    }

    @Autowired lateinit var handler: FullSyncJobHandler
    @Autowired lateinit var claims: JobClaimRepository
    @Autowired lateinit var service: JobService
    @Autowired lateinit var jobs: JobRepository
    @Autowired lateinit var pages: PageRepository
    @Autowired lateinit var folders: FolderRepository
    @Autowired lateinit var syncService: SyncService
    @Autowired lateinit var jdbc: JdbcTemplate
    @Autowired lateinit var mapper: ObjectMapper
    @Autowired lateinit var transactionManager: PlatformTransactionManager
    @MockitoBean lateinit var embeddingProvider: EmbeddingProvider
    @MockitoBean lateinit var fileWatcherService: FileWatcherService
    @MockitoSpyBean lateinit var engine: WikiSyncEngine
    @MockitoSpyBean lateinit var pageMetadataService: PageMetadataService
    @MockitoSpyBean lateinit var treeEventsService: TreeEventsService

    /** Выделенный раннер теста: claim'ы только по явному вызову, фоновые поллеры не просыпаются. */
    private lateinit var runner: JobRunner

    /** Уникальный на тест префикс slug'ов: файлы и строки БД чистятся по нему. */
    private var prefix: String = ""

    private var embeddingDimension = 0

    @BeforeEach
    fun setUp() {
        // Job считает орфанами ЛЮБЫЕ активные страницы без файла в content dir теста: чистим мусор
        // прошлых тестов, чтобы total/result были точными. links — первым (FK на pages без cascade).
        jdbc.update("delete from links")
        jdbc.update("delete from pages")
        jdbc.update("delete from jobs")
        embeddingDimension = embeddingDimension()
        mockEmbedding()
        runner = JobRunner(claims, service, listOf(handler), JobsRunnerConfig(pollIntervalMs = 3_600_000), mapper, transactionManager)
    }

    @AfterEach
    fun tearDown() {
        // Файлы/папки теста — всё под content dir (сам корень остаётся; тест отсутствующего корня
        // пересоздаёт его job'ом, но не полагается на это); строки БД — как в setUp и по префиксу
        // (FK pages.folder_id → folders без cascade: страницы — первыми)
        jdbc.update("delete from links")
        jdbc.update("delete from pages")
        jdbc.update("delete from folders where name like 'fs-%'")
        jdbc.update("delete from attachments where stored_name like 'fs-%'")
        jdbc.update("delete from tags where name like 'fs-%'")
        jdbc.update("delete from jobs")
        cleanContentDir()
    }

    @Test
    fun `full sync job upserts files, removes orphans, registers attachments and records result`() {
        prefix = "fs-${UUID.randomUUID()}"
        val a = write("a", "# A\nbody a")
        val b = write("b", "# B\nbody b new")
        val c = write("c", "# C\nbody c", folder = "fs-docs-${UUID.randomUUID()}")
        // b существует со старым содержимым → UPDATED; orphan без файла → REMOVED; soft-deleted не трогаем
        pages.saveAndFlush(Page(slug = "$prefix-b", title = "B old", contentMd = "old body", filePath = b.toString()))
        pages.saveAndFlush(Page(slug = "$prefix-orphan", title = "Orphan", contentMd = "no file", filePath = "$prefix-orphan.md"))
        pages.saveAndFlush(
            Page(slug = "$prefix-trashed", title = "Trashed", contentMd = "in trash", filePath = "$prefix-trashed.md")
                .apply { deletedAt = PersistentInstant.now() }
        )
        // вложение без строки в БД → attachmentsAdded
        Files.createDirectories(contentDir.resolve("uploads"))
        Files.write(contentDir.resolve("uploads").resolve("$prefix-upload.bin"), byteArrayOf(1, 2, 3))
        val job = service.create(JobType.FULL_SYNC, emptyMap(), "alice")

        runner.processDueNow()

        val done = jobs.findById(job.id!!).orElseThrow()
        assertThat(done.status).isEqualTo(JobStatus.SUCCEEDED)
        assertThat(done.attempt).isEqualTo(1)
        assertThat(done.startedAt).isNotNull()
        assertThat(done.finishedAt).isNotNull()
        assertThat(done.leaseUntil).isNull()
        assertThat(done.error).isNull()
        // total = 3 файла + 1 орфан + 1 финализация; прогресс дошёл до конца
        assertThat(done.progressTotal).isEqualTo(5)
        assertThat(done.progressDone).isEqualTo(5)
        assertThat(done.progressFailed).isEqualTo(0)
        assertThat(done.currentItem).isEqualTo("attachments")
        assertThat(done.lastCursor).isEqualTo("removals:$prefix-orphan")
        // result — надмножество SyncService.SyncResult(added, updated, removed, attachmentsAdded)
        val result = done.result!!
        assertThat(result.path("total").asInt()).isEqualTo(5)
        assertThat(result.path("added").asInt()).isEqualTo(2)
        assertThat(result.path("updated").asInt()).isEqualTo(1)
        assertThat(result.path("removed").asInt()).isEqualTo(1)
        assertThat(result.path("attachmentsAdded").asInt()).isEqualTo(1)
        assertThat(result.path("failed").asInt()).isEqualTo(0)
        // страницы: добавленные, обновлённая (с новым содержимым), в папке; орфан удалён; корзина не тронута
        assertThat(pages.findBySlug("$prefix-a")?.title).isEqualTo("A")
        assertThat(pages.findBySlug("$prefix-b")?.contentMd).isEqualTo("# B\nbody b new")
        assertThat(folderNameOf("$prefix-c")).isEqualTo(c.parent.fileName.toString())
        assertThat(pages.findBySlug("$prefix-orphan")).isNull()
        assertThat(pages.findBySlug("$prefix-trashed")?.deletedAt).isNotNull()
        assertThat(jdbc.queryForObject("select count(*) from attachments where stored_name = ?", Long::class.java, "$prefix-upload.bin"))
            .isEqualTo(1)
        assertThat(Files.readString(a)).isEqualTo("# A\nbody a")
    }

    @Test
    fun `cancel between files stops the run - processed files are recorded in cursor and pages`() {
        // Отмена детерминирована latch'ем: воркер замирает внутри шага 2-го файла, пока cancel_requested
        // не закоммичен, — следующий checkCancelled обязан его увидеть.
        prefix = "fs-${UUID.randomUUID()}"
        val reachedSecondFile = CountDownLatch(1)
        val releaseSecondFile = CountDownLatch(1)
        val steps = AtomicInteger()
        doAnswer { invocation ->
            val outcome = invocation.callRealMethod() as WikiSyncEngine.UpsertOutcome
            if (steps.incrementAndGet() == 2) {
                reachedSecondFile.countDown()
                releaseSecondFile.await(10, TimeUnit.SECONDS)
            }
            outcome
        }.whenever(engine).syncSingleFile(any(), any())
        repeat(4) { index -> write("cancel-$index", "# Cancel $index\nbody") }
        val job = service.create(JobType.FULL_SYNC, emptyMap(), "alice")

        val worker = thread(start = true) { runner.processDueNow() }
        try {
            await { statusOf(job.id!!) == JobStatus.RUNNING }
            assertThat(reachedSecondFile.await(10, TimeUnit.SECONDS)).isTrue()
            service.requestCancel(job.id!!, "alice", isAdmin = false)
            // requestCancel транзакционен: флаг закоммичен до возврата — можно отпускать воркера
            releaseSecondFile.countDown()
            await { statusOf(job.id!!) == JobStatus.CANCELLED }
        } finally {
            // страховка: не оставить worker'а ждать latch'а при падении assert'а до countDown
            releaseSecondFile.countDown()
            worker.join(TimeUnit.SECONDS.toMillis(10))
        }

        val cancelled = jobs.findById(job.id!!).orElseThrow()
        assertThat(cancelled.status).isEqualTo(JobStatus.CANCELLED)
        // cancel приземлился ровно на границе 2|3: оба файла обработаны, дальше — ни один
        assertThat(cancelled.progressDone).isEqualTo(2)
        assertThat(cancelled.progressTotal).isEqualTo(5)
        assertThat(cancelled.progressFailed).isEqualTo(0)
        assertThat(cancelled.cancelRequested).isTrue()
        assertThat(cancelled.leaseUntil).isNull()
        assertThat(cancelled.lastCursor).isEqualTo("files:$prefix-cancel-1")
        // CANCELLED-результат раннера: {cancelledAt: {done, total}}
        assertThat(cancelled.result?.path("cancelledAt")?.path("done")?.asInt()).isEqualTo(2)
        assertThat(cancelled.result?.path("cancelledAt")?.path("total")?.asInt()).isEqualTo(5)
        // обработанные файлы — страницы в БД, необработанные — нет; финализация не выполнялась
        assertThat(pages.findBySlug("$prefix-cancel-0")).isNotNull()
        assertThat(pages.findBySlug("$prefix-cancel-1")).isNotNull()
        assertThat(pages.findBySlug("$prefix-cancel-2")).isNull()
        assertThat(pages.findBySlug("$prefix-cancel-3")).isNull()
        verify(engine, never()).finalizeFullSync(any())
    }

    @Test
    fun `crash after cursor update resumes from cursor - files before cursor are not processed`() {
        prefix = "fs-${UUID.randomUUID()}"
        write("resume-a", "# Resume A\nbody")
        write("resume-b", "# Resume B\nbody")
        write("resume-c", "# Resume C\nbody")
        // «падение» воркера сразу после updateCursor первого файла: строка RUNNING с истёкшим lease
        val job = service.create(JobType.FULL_SYNC, emptyMap(), "alice")
        jdbc.update(
            "update jobs set status = 'RUNNING', attempt = 1, started_at = now(), progress_total = 4, " +
                "progress_done = 1, last_cursor = ?, lease_until = now() - interval '1 hour' where id = ?",
            "files:$prefix-resume-a", job.id
        )

        // recovery возвращает задачу в очередь без инкремента attempt; claim следующей попытки = attempt 2
        assertThat(runner.recovery()).isEqualTo(1)
        assertThat(statusOf(job.id!!)).isEqualTo(JobStatus.QUEUED)

        runner.processDueNow()

        val resumed = jobs.findById(job.id!!).orElseThrow()
        assertThat(resumed.status).isEqualTo(JobStatus.SUCCEEDED)
        assertThat(resumed.attempt).isEqualTo(2)
        // файл до курсора не обрабатывается (страницы нет), остальные два — добавлены
        verify(engine, never()).syncSingleFile(argThat<File> { name == "$prefix-resume-a.md" }, any())
        assertThat(pages.findBySlug("$prefix-resume-a")).isNull()
        assertThat(pages.findBySlug("$prefix-resume-b")).isNotNull()
        assertThat(pages.findBySlug("$prefix-resume-c")).isNotNull()
        // продолжение с курсора: done растёт только по файлам после курсора (+ финализация)
        assertThat(resumed.progressDone).isEqualTo(3)
        assertThat(resumed.progressTotal).isEqualTo(4)
        assertThat(resumed.lastCursor).isEqualTo("files:$prefix-resume-c")
        assertThat(resumed.result?.path("total")?.asInt()).isEqualTo(4)
        assertThat(resumed.result?.path("added")?.asInt()).isEqualTo(2)
        assertThat(resumed.result?.path("failed")?.asInt()).isEqualTo(0)
    }

    @Test
    fun `file failure is recorded per item and does not abort the run`() {
        prefix = "fs-${UUID.randomUUID()}"
        val good = write("good", "# Good\nbody")
        val bad = write("bad", "# Bad\nbody")
        // шаг upsert падает для одного файла (как FileNotFoundException/ошибка БД в реальном прогоне):
        // handler ловит, пишет per-item error и продолжает — в монолитном fullSync такой файл откатил бы весь sync
        doThrow(IllegalStateException("boom")).whenever(engine).syncSingleFile(argThat<File> { name == bad.fileName.toString() }, any())
        val job = service.create(JobType.FULL_SYNC, emptyMap(), "alice")

        runner.processDueNow()

        val done = jobs.findById(job.id!!).orElseThrow()
        assertThat(done.status).isEqualTo(JobStatus.SUCCEEDED)
        assertThat(done.error).isNull()
        assertThat(done.progressDone).isEqualTo(3)
        assertThat(done.progressTotal).isEqualTo(3)
        assertThat(done.progressFailed).isEqualTo(1)
        assertThat(done.result?.path("added")?.asInt()).isEqualTo(1)
        assertThat(done.result?.path("failed")?.asInt()).isEqualTo(1)
        // per-item errors: slug упавшего файла и сообщение без путей/ввода — только класс исключения
        // (message файловых исключений шага — абсолютный путь, как у NoSuchFileException)
        val errors = done.perItemErrors
        assertThat(errors).hasSize(1)
        assertThat(errors.first().path("item").asText()).isEqualTo("$prefix-bad")
        assertThat(errors.first().path("message").asText()).isEqualTo("IllegalStateException for '$prefix-bad'")
        // хороший файл — страница, упавший — нет; финализация прошла (чистка тегов — безусловно)
        assertThat(pages.findBySlug("$prefix-good")).isNotNull()
        assertThat(pages.findBySlug("$prefix-bad")).isNull()
        assertThat(Files.readString(good)).isEqualTo("# Good\nbody")
        verify(engine).finalizeFullSync(true)
    }

    @Test
    fun `resume in removals phase removes only orphans after the cursor and does not re-run the files phase`() {
        // attempt 1: орфаны a, b обработаны — b удалён (курсор записан после его шага), «падение» воркера.
        // В попытке 2 орфаны пересчитываются: a (до курсора) не переобрабатывается, удаляется только c
        prefix = "fs-${UUID.randomUUID()}"
        newOrphan("a")
        newOrphan("c")
        // файл, появившийся после краша: фаза files уже пройдена (курсор в removals) — эта попытка его
        // не upsert'ит (задокументированное поведение: подхватит watcher или следующий sync)
        write("late", "# Late\nbody")
        val job = service.create(JobType.FULL_SYNC, emptyMap(), "alice")
        jdbc.update(
            "update jobs set status = 'RUNNING', attempt = 1, started_at = now(), progress_total = 4, " +
                "progress_done = 2, last_cursor = ?, lease_until = now() - interval '1 hour' where id = ?",
            "removals:$prefix-b", job.id
        )
        assertThat(runner.recovery()).isEqualTo(1)

        runner.processDueNow()

        val resumed = jobs.findById(job.id!!).orElseThrow()
        assertThat(resumed.status).isEqualTo(JobStatus.SUCCEEDED)
        assertThat(resumed.attempt).isEqualTo(2)
        assertThat(resumed.error).isNull()
        // total = 1 файл (late) + 2 орфана (a, c) + 1 финализация; done = 1 удаление + 1 финализация
        assertThat(resumed.progressTotal).isEqualTo(4)
        assertThat(resumed.progressDone).isEqualTo(2)
        assertThat(resumed.progressFailed).isEqualTo(0)
        assertThat(resumed.lastCursor).isEqualTo("removals:$prefix-c")
        assertThat(resumed.result?.path("total")?.asInt()).isEqualTo(4)
        assertThat(resumed.result?.path("removed")?.asInt()).isEqualTo(1)
        assertThat(resumed.result?.path("added")?.asInt()).isEqualTo(0)
        assertThat(resumed.result?.path("failed")?.asInt()).isEqualTo(0)
        // a — до курсора: остался; c — после курсора: удалён; b — удалён ещё в attempt 1
        assertThat(pages.findBySlug("$prefix-a")).isNotNull()
        assertThat(pages.findBySlug("$prefix-b")).isNull()
        assertThat(pages.findBySlug("$prefix-c")).isNull()
        // фаза files пройдена: late-файл не upsert'ится
        verify(engine, never()).syncSingleFile(any(), any())
        assertThat(pages.findBySlug("$prefix-late")).isNull()
    }

    @Test
    fun `resume after the last removal still cleans orphaned tags and publishes tree-updated`() {
        // attempt 1 удалил последний орфан и упал перед финализацией: в попытке 2 removed = 0, но тег,
        // осиротевший удалением attempt 1, ещё в БД — финализация не должна зависеть от счётчиков попытки
        prefix = "fs-${UUID.randomUUID()}"
        jdbc.update("insert into tags(id, name) values (?, ?)", UUID.randomUUID(), "$prefix-orphan-tag")
        val job = service.create(JobType.FULL_SYNC, emptyMap(), "alice")
        jdbc.update(
            "update jobs set status = 'RUNNING', attempt = 1, started_at = now(), progress_total = 2, " +
                "progress_done = 1, last_cursor = ?, lease_until = now() - interval '1 hour' where id = ?",
            "removals:$prefix-gone", job.id
        )
        assertThat(runner.recovery()).isEqualTo(1)

        runner.processDueNow()

        val resumed = jobs.findById(job.id!!).orElseThrow()
        assertThat(resumed.status).isEqualTo(JobStatus.SUCCEEDED)
        assertThat(resumed.attempt).isEqualTo(2)
        assertThat(resumed.error).isNull()
        // обе фазы пройдены курсором: done = 1 финализация
        assertThat(resumed.progressTotal).isEqualTo(1)
        assertThat(resumed.progressDone).isEqualTo(1)
        assertThat(resumed.result?.path("removed")?.asInt()).isEqualTo(0)
        assertThat(resumed.result?.path("failed")?.asInt()).isEqualTo(0)
        // чистка тегов — безусловно (не по removed этой попытки): осиротевший тег удалён
        verify(engine).finalizeFullSync(true)
        verify(pageMetadataService).cleanupOrphanedTags()
        assertThat(jdbc.queryForObject("select count(*) from tags where name = ?", Long::class.java, "$prefix-orphan-tag"))
            .isEqualTo(0)
        // tree-updated публикуется на успехе всегда: folder cache мог остаться устаревшим с attempt 1
        verify(treeEventsService).publishTreeUpdated()
    }

    @Test
    fun `missing content root is recreated and the job does nothing - active pages are not treated as orphans`() {
        // Корень контента отсутствует (только что создан / снесён): как монолитный fullSync — job без
        // действий, в частности активные страницы не становятся орфанами; папка пересоздана сканом
        prefix = "fs-${UUID.randomUUID()}"
        newOrphan("live")
        cleanContentDir()
        Files.delete(contentDir)
        assertThat(contentDir).doesNotExist()
        val job = service.create(JobType.FULL_SYNC, emptyMap(), "alice")

        runner.processDueNow()

        val done = jobs.findById(job.id!!).orElseThrow()
        assertThat(done.status).isEqualTo(JobStatus.SUCCEEDED)
        assertThat(done.attempt).isEqualTo(1)
        assertThat(done.error).isNull()
        assertThat(done.finishedAt).isNotNull()
        assertThat(done.progressTotal).isEqualTo(0)
        assertThat(done.progressDone).isEqualTo(0)
        assertThat(done.lastCursor).isNull()
        assertThat(done.result?.path("total")?.asInt()).isEqualTo(0)
        assertThat(done.result?.path("removed")?.asInt()).isEqualTo(0)
        assertThat(done.result?.path("failed")?.asInt()).isEqualTo(0)
        // страница жива, корень пересоздан, ни одного шага sync не было
        assertThat(pages.findBySlug("$prefix-live")).isNotNull()
        assertThat(contentDir).isDirectory()
        verify(engine, never()).syncSingleFile(any(), any())
        verify(engine, never()).removeMissingPage(any())
        verify(engine, never()).finalizeFullSync(any())
    }

    @Test
    fun `PKM pages are never orphans - the job, the monolithic fullSync and reconcile all leave them alone`() {
        // PKM-страницы owner-scoped: файл под content/.pkm/<ownerId>/… скан исключает by design, поэтому
        // «нет в скане» для них — не орфанальность. До guards'а чужой контекст с другим content dir
        // (общий Postgres в тестах) hard-делил их — корень флейка PkmUserDeletionIntegrationTest.
        prefix = "fs-${UUID.randomUUID()}"
        val ownerDir = Files.createDirectories(contentDir.resolve(".pkm").resolve(UUID.randomUUID().toString()).resolve("inbox"))
        Files.writeString(ownerDir.resolve("$prefix-capture.md"), "# Capture\nbody")
        // PKM-страница с файлом на диске (вне скана) и DB-only (файла нет вовсе)
        pages.saveAndFlush(newOrphan("capture").apply { filePath = ownerDir.resolve("$prefix-capture.md").toString() })
        pages.saveAndFlush(newOrphan("daily").apply { filePath = ownerDir.resolve("$prefix-daily.md").toString() })
        newOrphan("gone")
        write("a", "# A\nbody")
        val job = service.create(JobType.FULL_SYNC, emptyMap(), "alice")

        runner.processDueNow()

        val done = jobs.findById(job.id!!).orElseThrow()
        assertThat(done.status).isEqualTo(JobStatus.SUCCEEDED)
        // total = 1 файл + 1 настоящий орфан + 1 финализация: PKM-страницы в множество орфанов не входят
        assertThat(done.progressTotal).isEqualTo(3)
        assertThat(done.progressDone).isEqualTo(3)
        assertThat(done.lastCursor).isEqualTo("removals:$prefix-gone")
        assertThat(done.result?.path("removed")?.asInt()).isEqualTo(1)
        assertThat(pages.findBySlug("$prefix-gone")).isNull()
        assertThat(pages.findBySlug("$prefix-capture")).isNotNull()
        assertThat(pages.findBySlug("$prefix-daily")).isNotNull()
        verify(engine, never()).removeMissingPage(argThat<Page> { slug == "$prefix-capture" || slug == "$prefix-daily" })

        // монолитный fullSync (POST /api/sync) и reconcile (watcher) — то же правило
        assertThat(syncService.fullSync().removed).isZero()
        assertThat(syncService.reconcileFromDisk().removed).isZero()
        assertThat(pages.findBySlug("$prefix-capture")).isNotNull()
        assertThat(pages.findBySlug("$prefix-daily")).isNotNull()
    }

    @Test
    fun `pages whose files live under ANOTHER content dir are never orphans - job, fullSync and reconcile leave pages and folders alone`() {
        // Другой контекст того же Postgres'а (общая тестовая БД): абсолютные filePath под ЧУЖИМ корнем —
        // обычная страница в чужой папке, PKM-путь `.pkm/…` чужого корня (isPkmPath считает от своего
        // корня → не PKM) и строка с ещё не записанным файлом (окно между commit и after-commit write:
        // путь под чужим корнем, самого файла на диске пока нет). Скан видит только свой корень,
        // поэтому «нет в скане» для них — не орфанальность: до гварда по content dir fullSync/reconcile
        // hard-делили их, а reconcile подрезал чужую папку (флейк PkmUserDeletionIntegrationTest).
        prefix = "fs-${UUID.randomUUID()}"
        val foreignRoot = Files.createTempDirectory("mdwiki-foreign-content-")
        try {
            val foreignShared = foreignRoot.resolve("$prefix-shared.md").toFile().apply { writeText("# Shared\nbody") }
            val foreignPkm = foreignRoot.resolve(".pkm").resolve(UUID.randomUUID().toString()).resolve("inbox").resolve("$prefix-capture.md")
            Files.createDirectories(foreignPkm.parent)
            Files.writeString(foreignPkm, "# Capture\nbody")
            val foreignFolder = folders.saveAndFlush(Folder(name = "fs-foreign-${UUID.randomUUID()}"))
            pages.saveAndFlush(newOrphan("shared").apply { filePath = foreignShared.absolutePath; folder = foreignFolder })
            pages.saveAndFlush(newOrphan("capture").apply { filePath = foreignPkm.toString() })
            pages.saveAndFlush(newOrphan("pending").apply { filePath = foreignRoot.resolve("$prefix-pending.md").toString() })
            // Вложенное чужое дерево P→C: у P прямых страниц нет, страница только в C. Skip в
            // pruneMissingFolders обязан распространяться на предков: иначе C пропускается (чужая страница),
            // а P — нет (прямых страниц нет) → delete(P) при persistent C, ссылающемся на P →
            // TransientPropertyValueException на flush и откат всего reconcile (в
            // scheduleReconcileFromDisk он идёт внутри transactionTemplate).
            val foreignParent = folders.saveAndFlush(Folder(name = "fs-foreign-parent-${UUID.randomUUID()}"))
            val foreignChild = folders.saveAndFlush(Folder(name = "fs-foreign-child-${UUID.randomUUID()}", parent = foreignParent))
            pages.saveAndFlush(newOrphan("nested").apply { filePath = foreignRoot.resolve("$prefix-nested.md").toString(); folder = foreignChild })
            newOrphan("gone")
            write("a", "# A\nbody")
            val job = service.create(JobType.FULL_SYNC, emptyMap(), "alice")

            runner.processDueNow()

            val done = jobs.findById(job.id!!).orElseThrow()
            assertThat(done.status).isEqualTo(JobStatus.SUCCEEDED)
            // total = 1 файл + 1 настоящий орфан + 1 финализация: чужие страницы в множество орфанов не входят
            assertThat(done.progressTotal).isEqualTo(3)
            assertThat(done.progressDone).isEqualTo(3)
            assertThat(done.lastCursor).isEqualTo("removals:$prefix-gone")
            assertThat(done.result?.path("removed")?.asInt()).isEqualTo(1)
            assertThat(pages.findBySlug("$prefix-gone")).isNull()
            assertThat(pages.findBySlug("$prefix-shared")).isNotNull()
            assertThat(pages.findBySlug("$prefix-capture")).isNotNull()
            assertThat(pages.findBySlug("$prefix-pending")).isNotNull()
            assertThat(pages.findBySlug("$prefix-nested")).isNotNull()
            verify(engine, never()).removeMissingPage(
                argThat<Page> {
                    slug == "$prefix-shared" || slug == "$prefix-capture" || slug == "$prefix-pending" || slug == "$prefix-nested"
                }
            )

            // монолитный fullSync (POST /api/sync) и reconcile (watcher) — то же правило; папку чужого
            // контекста reconcile не подрезает (её каталога под нашим корнем нет по определению)
            assertThat(syncService.fullSync().removed).isZero()
            assertThat(syncService.reconcileFromDisk().removed).isZero()
            assertThat(pages.findBySlug("$prefix-shared")).isNotNull()
            assertThat(pages.findBySlug("$prefix-capture")).isNotNull()
            assertThat(pages.findBySlug("$prefix-pending")).isNotNull()
            assertThat(pages.findBySlug("$prefix-nested")).isNotNull()
            assertThat(folderNameOf("$prefix-shared")).isEqualTo(foreignFolder.name)
            assertThat(folders.findById(foreignFolder.id!!)).isPresent
            // вложенное чужое дерево P→C: reconcile не падает (skip C помечает и P) и оставляет обе папки
            assertThat(folders.findById(foreignParent.id!!)).isPresent
            assertThat(folders.findById(foreignChild.id!!)).isPresent
            assertThat(folderNameOf("$prefix-nested")).isEqualTo(foreignChild.name)
        } finally {
            foreignRoot.toFile().deleteRecursively()
        }
    }

    @Test
    fun `non-object params fail the job before any write`() {
        // params пишутся в БД напрямую: JSON-массив вместо объекта (битый JSON уже ловит readTree раннера)
        val id = UUID.randomUUID()
        jdbc.update(
            "insert into jobs(id, type, owner_username, params) values (?, ?, ?, ?::jsonb)",
            id, "FULL_SYNC", "alice", "[1,2,3]"
        )

        runner.processDueNow()

        val failed = jdbc.queryForMap("select status, error, progress_done, last_cursor from jobs where id = ?", id)
        assertThat(failed["status"]).isEqualTo("FAILED")
        assertThat(failed["error"]).isEqualTo("Job params must be a JSON object")
        assertThat(failed["progress_done"]).isEqualTo(0)
        assertThat(failed["last_cursor"]).isNull()
        verify(engine, never()).collectSyncFiles()
    }

    // ---- helpers ----

    private fun mockEmbedding() {
        whenever(embeddingProvider.embed(any<List<String>>())).thenAnswer { invocation ->
            @Suppress("UNCHECKED_CAST")
            val texts = invocation.getArgument(0) as List<String>
            texts.map { FloatArray(embeddingDimension) { 0.01f } }
        }
    }

    /** `.md`-файл `<prefix>-<name>.md` в content dir (или во вложенной папке). */
    private fun write(name: String, body: String, folder: String? = null): Path {
        val dir = if (folder == null) contentDir else Files.createDirectories(contentDir.resolve(folder))
        return Files.writeString(dir.resolve("$prefix-$name.md"), body)
    }

    /** Активная страница без файла в content dir — орфан для full-sync job. */
    private fun newOrphan(name: String): Page = pages.saveAndFlush(
        Page(slug = "$prefix-$name", title = name, contentMd = "no file", filePath = "$prefix-$name.md")
    )

    /** Всё содержимое content dir (кроме самого корня, если он есть) — в порядке удаления. */
    private fun cleanContentDir() {
        if (!Files.exists(contentDir)) return
        Files.walk(contentDir).filter { it != contentDir }.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
    }

    private fun folderNameOf(slug: String): String? =
        jdbc.queryForObject(
            "select f.name from pages p join folders f on f.id = p.folder_id where p.slug = ?",
            String::class.java, slug
        )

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
