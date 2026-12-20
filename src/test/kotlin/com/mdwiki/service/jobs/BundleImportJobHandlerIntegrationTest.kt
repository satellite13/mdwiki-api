package com.mdwiki.service.jobs

import com.fasterxml.jackson.databind.ObjectMapper
import com.mdwiki.config.JobsRunnerConfig
import com.mdwiki.dto.BundleManifest
import com.mdwiki.dto.BundleManifestAttachment
import com.mdwiki.dto.BundleManifestFolder
import com.mdwiki.dto.BundleManifestPage
import com.mdwiki.dto.CreatePageRequest
import com.mdwiki.model.JobStatus
import com.mdwiki.model.JobType
import com.mdwiki.model.Page
import com.mdwiki.model.User
import com.mdwiki.model.UserRole
import com.mdwiki.rag.EmbeddingProvider
import com.mdwiki.repository.AttachmentRepository
import com.mdwiki.repository.FolderRepository
import com.mdwiki.repository.JobClaimRepository
import com.mdwiki.repository.JobRepository
import com.mdwiki.repository.PageRepository
import com.mdwiki.repository.UserRepository
import com.mdwiki.service.FileWatcherService
import com.mdwiki.service.JobService
import com.mdwiki.service.usecase.BundleImportPlan
import com.mdwiki.service.usecase.CreatePageUseCase
import com.mdwiki.service.usecase.ImportBundleUseCase
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.argThat
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.eq
import org.mockito.kotlin.isNull
import org.mockito.kotlin.whenever
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionTemplate
import java.nio.file.Files
import java.nio.file.Path
import java.util.Comparator
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.concurrent.thread

/**
 * [BundleImportJobHandler] против реальной БД и реального content dir (по образцу [FullSyncJobHandlerIntegrationTest]):
 * happy path (папки, remap slug'а, переписанные ссылки, вложение, план в params), отмена между страницами,
 * resume по плану после «падения» воркера (prepare не повторяется, дублей нет; в т.ч. окно «план есть,
 * курсор пуст» между prepare-tx и updateCursor("prepare")), идемпотентность шага страницы (краш между
 * create и курсором), per-item errors (падение CreatePageUseCase, файла нет в zip) и cap `result.errors`,
 * контракт params, подменённый zip (другой набор страниц; тот же набор, другое содержимое — по sha-256
 * плана) и rollback prepare при отказе чекпоинта (воркер superseded).
 *
 * Контекст — со своим content dir и своим allowed-import-dir ([DynamicPropertySource]); реальный watcher
 * отключён ([MockitoBean] FileWatcherService), [EmbeddingProvider] мокается. [CreatePageUseCase] и
 * [ImportBundleUseCase] — spy без заглушек по умолчанию: заглушки — детерминированные точки входа (latch
 * на N-й странице для отмены, бросок для per-item error, подмена attempt перед onPlan для отказа чекпоинта).
 * Владелец задачи — реальный ADMIN-пользователь: страницы/папки/вложения создаются от его имени
 * (CreatePageUseCase и FolderAccessPolicy ищут пользователя в БД).
 * Контекстный runner не стартует (глобально `MDWIKI_JOBS_STARTUP_ENABLED=false`); каждый тест водит
 * выделенный [JobRunner] через processDueNow()/recovery().
 */
@SpringBootTest(properties = ["spring.datasource.hikari.maximum-pool-size=4"])
class BundleImportJobHandlerIntegrationTest {
    companion object {
        private val contentDir: Path = Files.createTempDirectory("mdwiki-bundle-job-content-")
        private val importDir: Path = Files.createTempDirectory("mdwiki-bundle-job-imports-")
        /** Уникален на запуск прогона: строки users чистятся в tearDown по нему. */
        private val OWNER = "bi-${UUID.randomUUID().toString().take(8)}"

        @JvmStatic
        @DynamicPropertySource
        fun properties(registry: DynamicPropertyRegistry) {
            registry.add("mdwiki.content-dir") { contentDir.toString() }
            registry.add("mdwiki.attachments.allowed-import-dirs") { importDir.toString() }
        }
    }

    @Autowired lateinit var handler: BundleImportJobHandler
    @Autowired lateinit var claims: JobClaimRepository
    @Autowired lateinit var service: JobService
    @Autowired lateinit var config: JobsRunnerConfig
    @Autowired lateinit var jobs: JobRepository
    @Autowired lateinit var pages: PageRepository
    @Autowired lateinit var folders: FolderRepository
    @Autowired lateinit var attachments: AttachmentRepository
    @Autowired lateinit var users: UserRepository
    @Autowired lateinit var jdbc: JdbcTemplate
    @Autowired lateinit var mapper: ObjectMapper
    @Autowired lateinit var transactionManager: PlatformTransactionManager
    @MockitoBean lateinit var embeddingProvider: EmbeddingProvider
    @MockitoBean lateinit var fileWatcherService: FileWatcherService
    @MockitoSpyBean lateinit var createPageUseCase: CreatePageUseCase
    @MockitoSpyBean lateinit var useCase: ImportBundleUseCase

    /** Выделенный раннер теста: claim'ы только по явному вызову, фоновые поллеры не просыпаются. */
    private lateinit var runner: JobRunner

    private val zips = mutableListOf<Path>()

    @BeforeEach
    fun setUp() {
        if (users.findByUsername(OWNER) == null) {
            users.saveAndFlush(User(username = OWNER, email = "$OWNER@test", passwordHash = "x", role = UserRole.ADMIN))
        }
        mockEmbedding()
        runner = JobRunner(claims, service, listOf(handler), JobsRunnerConfig(pollIntervalMs = 3_600_000), mapper, transactionManager)
    }

    @AfterEach
    fun tearDown() {
        // FK без cascade: ссылки → вложения → страницы → папки (страницы раньше папок); затем задачи и
        // пользователь владельца; файлы — всё под content dir и import dir (сами корни остаются)
        jdbc.update("delete from links")
        jdbc.update("delete from attachments where original_name like 'bi-%'")
        jdbc.update("delete from pages where slug like 'bi-%'")
        jdbc.update("delete from folders where name like 'bi-%'")
        jdbc.update("delete from jobs where owner_username = ?", OWNER)
        users.findByUsername(OWNER)?.let { users.delete(it) }
        users.flush()
        cleanDir(contentDir)
        zips.forEach { Files.deleteIfExists(it) }
        zips.clear()
    }

    @Test
    fun `imports pages one by one with folders, remapped slug, rewritten links and uploaded attachment`() {
        // коллизия slug'а в вики → bundle-страница intro получит intro-2 (как монолит)
        pages.saveAndFlush(Page(slug = "bi-intro", title = "Existing", contentMd = "taken"))
        val zip = bundle(
            "ok",
            pages = listOf(
                PageSpec("intro", "Intro", "see [[chapter-1]] and ![](/api/uploads/pic.png)", folderPath = listOf("bi-Book")),
                PageSpec("chapter-1", "Chapter 1", "body", folderPath = listOf("bi-Book")),
                PageSpec("root-page", "Root", "root body")
            ),
            attachments = listOf(AttachmentSpec("pic.png", "diagram.png", byteArrayOf(1, 2, 3)))
        )
        val job = service.create(JobType.BUNDLE_IMPORT, mapOf("zipPath" to zip.toString()), OWNER)

        runner.processDueNow()

        val done = jobs.findById(job.id!!).orElseThrow()
        assertThat(done.status).isEqualTo(JobStatus.SUCCEEDED)
        assertThat(done.attempt).isEqualTo(1)
        assertThat(done.error).isNull()
        assertThat(done.finishedAt).isNotNull()
        // total = prepare + 3 страницы; прогресс дошёл до конца, курсор — последняя страница
        assertThat(done.progressTotal).isEqualTo(4)
        assertThat(done.progressDone).isEqualTo(4)
        assertThat(done.progressFailed).isEqualTo(0)
        assertThat(done.currentItem).isEqualTo("bi-root-page")
        assertThat(done.lastCursor).isEqualTo("pages:2")
        // result — надмножество BundleImportResponse(createdPages, createdFolders, remappedSlugs, attachments, errors)
        val result = done.result!!
        assertThat(result.path("total").asInt()).isEqualTo(4)
        assertThat(result.path("createdPages").asInt()).isEqualTo(3)
        assertThat(result.path("createdFolders").asInt()).isEqualTo(1)
        assertThat(result.path("attachments").asInt()).isEqualTo(1)
        assertThat(result.path("skipped").asInt()).isEqualTo(0)
        assertThat(result.path("failed").asInt()).isEqualTo(0)
        assertThat(result.path("remappedSlugs")).hasSize(1)
        assertThat(result.path("remappedSlugs")[0].path("from").asText()).isEqualTo("bi-intro")
        assertThat(result.path("remappedSlugs")[0].path("to").asText()).isEqualTo("bi-intro-2")
        assertThat(result.path("errors")).isEmpty()
        assertThat(result.path("errorsOmitted").asInt()).isZero()
        // terminal-переход снимает чекпоинт из params (Job грузит params eagerly в list/get), zipPath остаётся;
        // сам план (slugMap, папки, вложения, sha-256 zip'а) проверяет cancel-тест по params живой задачи
        assertThat(BundleImportPlan.fromParams(mapper, done.params)).isNull()
        assertThat(done.params.path("zipPath").asText()).isEqualTo(zip.toString())
        // вложение: строка в БД с новым storedName и файл в uploads/
        val attachment = attachments.findAll().single { it.originalName == "bi-diagram.png" }
        assertThat(contentDir.resolve("uploads").resolve(attachment.storedName)).exists()
        // страницы: remap + переписанные wikilink/URL вложений (на storedName загруженного файла), в папке Book;
        // корневая — без папки; владелец — owner задачи
        val intro = pages.findBySlug("bi-intro-2")
        assertThat(intro).isNotNull()
        assertThat(intro!!.contentMd).contains("[[chapter-1]]")
        assertThat(intro.contentMd).contains("/api/uploads/${attachment.storedName})")
        assertThat(intro.contentMd).doesNotContain("/api/uploads/pic.png)")
        assertThat(folderNameOf("bi-intro-2")).isEqualTo("bi-Book")
        assertThat(folderNameOf("bi-chapter-1")).isEqualTo("bi-Book")
        assertThat(folderNameOf("bi-root-page")).isNull()
        assertThat(createdByOf("bi-intro-2")).isEqualTo(OWNER)
        assertThat(jdbc.queryForObject("select count(*) from folders where name like 'bi-%'", Int::class.java)).isEqualTo(1)
    }

    @Test
    fun `cancel between pages stops the run - processed pages stay and the cursor records the last one`() {
        // Отмена детерминирована latch'ем: воркер замирает внутри шага 2-й страницы, пока cancel_requested
        // не закоммичен, — следующий checkCancelled (перед 3-й страницей) обязан его увидеть.
        val reachedSecondPage = CountDownLatch(1)
        val releaseSecondPage = CountDownLatch(1)
        val steps = AtomicInteger()
        doAnswer { invocation ->
            val response = invocation.callRealMethod()
            if (steps.incrementAndGet() == 2) {
                reachedSecondPage.countDown()
                releaseSecondPage.await(10, TimeUnit.SECONDS)
            }
            response
        }.whenever(createPageUseCase).execute(any(), any())
        val zip = bundle("cancel", pages = (0 until 4).map { PageSpec("p$it", "P$it", "body $it") })
        val job = service.create(JobType.BUNDLE_IMPORT, mapOf("zipPath" to zip.toString()), OWNER)

        val worker = thread(start = true) { runner.processDueNow() }
        try {
            await { statusOf(job.id!!) == JobStatus.RUNNING }
            assertThat(reachedSecondPage.await(10, TimeUnit.SECONDS)).isTrue()
            // пока задача жива, план — в params (чекпоинт тем же коммитом, что prepare), с sha-256 zip'а
            val live = jobs.findById(job.id!!).orElseThrow()
            val plan = requireNotNull(BundleImportPlan.fromParams(mapper, live.params))
            assertThat(plan.zipSha256).isEqualTo(BundleImportPlan.sha256Of(zip))
            assertThat(plan.slugMap.keys).containsExactly("bi-p0", "bi-p1", "bi-p2", "bi-p3")
            service.requestCancel(job.id!!, OWNER, isAdmin = false)
            // requestCancel транзакционен: флаг закоммичен до возврата — можно отпускать воркера
            releaseSecondPage.countDown()
            await { statusOf(job.id!!) == JobStatus.CANCELLED }
        } finally {
            // страховка: не оставить worker'а ждать latch'а при падении assert'а до countDown
            releaseSecondPage.countDown()
            worker.join(TimeUnit.SECONDS.toMillis(10))
        }

        val cancelled = jobs.findById(job.id!!).orElseThrow()
        assertThat(cancelled.status).isEqualTo(JobStatus.CANCELLED)
        assertThat(cancelled.cancelRequested).isTrue()
        assertThat(cancelled.leaseUntil).isNull()
        // cancel приземлился на границе 2|3: prepare + 2 страницы обработаны, дальше — ни одной
        assertThat(cancelled.progressTotal).isEqualTo(5)
        assertThat(cancelled.progressDone).isEqualTo(3)
        assertThat(cancelled.progressFailed).isEqualTo(0)
        assertThat(cancelled.lastCursor).isEqualTo("pages:1")
        // CANCELLED-результат раннера: {cancelledAt: {done, total}}
        assertThat(cancelled.result?.path("cancelledAt")?.path("done")?.asInt()).isEqualTo(3)
        assertThat(cancelled.result?.path("cancelledAt")?.path("total")?.asInt()).isEqualTo(5)
        // созданное остаётся: страницы 0-1 есть, 2-3 нет; terminal-переход снял план из params (resume
        // после CANCELLED невозможен), пользовательский zipPath — на месте
        assertThat(pages.findBySlug("bi-p0")).isNotNull()
        assertThat(pages.findBySlug("bi-p1")).isNotNull()
        assertThat(pages.findBySlug("bi-p2")).isNull()
        assertThat(pages.findBySlug("bi-p3")).isNull()
        assertThat(BundleImportPlan.fromParams(mapper, cancelled.params)).isNull()
        assertThat(cancelled.params.path("zipPath").asText()).isEqualTo(zip.toString())
    }

    @Test
    fun `crash after the first page resumes from the plan - prepare is not re-run and nothing is duplicated`() {
        // attempt 1: prepare + страница 0 выполнены, курсор записан, «падение» воркера (lease истёк).
        // В попытке 2 prepare НЕ повторяется (иначе папки получили бы (2), вложения загрузились бы twice,
        // а slug'и — другие значения): план читается из params, импортируются только страницы после курсора.
        val zip = bundle("resume", pages = (0 until 3).map { PageSpec("p$it", "P$it", "body $it", folderPath = listOf("bi-Book")) })
        val job = service.create(JobType.BUNDLE_IMPORT, mapOf("zipPath" to zip.toString()), OWNER)
        simulateAttemptAfterPrepareAndPages(zip, job.id!!, pagesDone = 1)

        assertThat(runner.recovery()).isEqualTo(1)
        assertThat(statusOf(job.id!!)).isEqualTo(JobStatus.QUEUED)

        runner.processDueNow()

        val resumed = jobs.findById(job.id!!).orElseThrow()
        assertThat(resumed.status).isEqualTo(JobStatus.SUCCEEDED)
        assertThat(resumed.attempt).isEqualTo(2)
        assertThat(resumed.error).isNull()
        // продолжение с курсора: done = 2 страницы после курсора; prepare в этой попытке не было
        assertThat(resumed.progressTotal).isEqualTo(4)
        assertThat(resumed.progressDone).isEqualTo(2)
        assertThat(resumed.lastCursor).isEqualTo("pages:2")
        val result = resumed.result!!
        assertThat(result.path("createdPages").asInt()).isEqualTo(2)
        assertThat(result.path("skipped").asInt()).isEqualTo(0)
        assertThat(result.path("failed").asInt()).isEqualTo(0)
        // createdFolders/attachments/remappedSlugs — факты импорта из плана (стабильны между попытками),
        // в отличие от attempt-скоупедых счётчиков: папка Book создана в attempt 1 и в результате есть
        assertThat(result.path("createdFolders").asInt()).isEqualTo(1)
        assertThat(result.path("attachments").asInt()).isEqualTo(0)
        assertThat(result.path("remappedSlugs")).isEmpty()
        // terminal-переход снял план из params
        assertThat(BundleImportPlan.fromParams(mapper, resumed.params)).isNull()
        // ни дублей страниц, ни второй папки Book (2)
        (0 until 3).forEach { assertThat(pages.findBySlug("bi-p$it")).isNotNull() }
        assertThat(pages.findBySlug("bi-p0-2")).isNull()
        assertThat(jdbc.queryForObject("select count(*) from folders where name like 'bi-%'", Int::class.java)).isEqualTo(1)
        assertThat(folders.findAll().filter { it.name == "bi-Book" }.single().parent).isNull()
        (0 until 3).forEach { assertThat(folderNameOf("bi-p$it")).isEqualTo("bi-Book") }
    }

    @Test
    fun `resume after a crash between page create and cursor update skips the already imported page instead of duplicating`() {
        // Краш между коммитом create страницы 0 и записью курсора: курсор ещё `prepare`, страница 0 уже есть.
        // Шаг идемпотентен: тот же целевой slug + то же содержимое → ALREADY_IMPORTED (skipped), без Dubl.
        val zip = bundle("idempotent", pages = (0 until 3).map { PageSpec("p$it", "P$it", "body $it") })
        val job = service.create(JobType.BUNDLE_IMPORT, mapOf("zipPath" to zip.toString()), OWNER)
        simulateAttemptAfterPrepareAndPages(zip, job.id!!, pagesDone = 1, cursor = "prepare")
        assertThat(pages.findBySlug("bi-p0")).isNotNull()

        assertThat(runner.recovery()).isEqualTo(1)
        runner.processDueNow()

        val resumed = jobs.findById(job.id!!).orElseThrow()
        assertThat(resumed.status).isEqualTo(JobStatus.SUCCEEDED)
        assertThat(resumed.attempt).isEqualTo(2)
        assertThat(resumed.progressFailed).isEqualTo(0)
        assertThat(resumed.perItemErrors).isEmpty()
        // prepare считается сделанным (закоммичен вместе с планом): done = 1 + 3 страницы = total
        assertThat(resumed.progressDone).isEqualTo(4)
        assertThat(resumed.progressTotal).isEqualTo(4)
        val result = resumed.result!!
        assertThat(result.path("createdPages").asInt()).isEqualTo(2)
        assertThat(result.path("skipped").asInt()).isEqualTo(1)
        assertThat(result.path("failed").asInt()).isEqualTo(0)
        assertThat(pages.findBySlug("bi-p0-2")).isNull()
        assertThat(jdbc.queryForObject("select count(*) from pages where slug like 'bi-p%'", Int::class.java)).isEqualTo(3)
    }

    @Test
    fun `page failure is recorded per item and does not abort the run`() {
        // шаг страницы падает (как ConflictException/ошибка БД в реальном прогоне): handler ловит, пишет
        // per-item error и продолжает — в монолитном импорте такая страница попала бы в errors, но в одной tx
        val zip = bundle("failure", pages = (0 until 3).map { PageSpec("p$it", "P$it", "body $it") })
        doThrow(IllegalStateException("boom")).whenever(createPageUseCase).execute(argThat<CreatePageRequest> { slug == "bi-p1" }, eq(OWNER))
        val job = service.create(JobType.BUNDLE_IMPORT, mapOf("zipPath" to zip.toString()), OWNER)

        runner.processDueNow()

        val done = jobs.findById(job.id!!).orElseThrow()
        assertThat(done.status).isEqualTo(JobStatus.SUCCEEDED)
        assertThat(done.error).isNull()
        assertThat(done.progressDone).isEqualTo(4)
        assertThat(done.progressTotal).isEqualTo(4)
        assertThat(done.progressFailed).isEqualTo(1)
        // per-item errors: bundle-slug страницы и сообщение без путей/ввода — только класс исключения
        val errors = done.perItemErrors
        assertThat(errors).hasSize(1)
        assertThat(errors[0].path("item").asText()).isEqualTo("bi-p1")
        assertThat(errors[0].path("message").asText()).isEqualTo("Failed to import page 'bi-p1': IllegalStateException")
        val result = done.result!!
        assertThat(result.path("createdPages").asInt()).isEqualTo(2)
        assertThat(result.path("failed").asInt()).isEqualTo(1)
        assertThat(result.path("errors")).hasSize(1)
        assertThat(result.path("errors")[0].asText()).isEqualTo("Failed to import page 'bi-p1': IllegalStateException")
        assertThat(pages.findBySlug("bi-p0")).isNotNull()
        assertThat(pages.findBySlug("bi-p1")).isNull()
        assertThat(pages.findBySlug("bi-p2")).isNotNull()
    }

    @Test
    fun `missing page file in the zip is a per-item error and the rest is imported`() {
        val zip = bundle(
            "missing",
            pages = listOf(PageSpec("p0", "P0", "body"), PageSpec("ghost", "Ghost", "body"), PageSpec("p2", "P2", "body")),
            omitPageFiles = setOf("ghost")
        )
        val job = service.create(JobType.BUNDLE_IMPORT, mapOf("zipPath" to zip.toString()), OWNER)

        runner.processDueNow()

        val done = jobs.findById(job.id!!).orElseThrow()
        assertThat(done.status).isEqualTo(JobStatus.SUCCEEDED)
        assertThat(done.progressFailed).isEqualTo(1)
        assertThat(done.perItemErrors[0].path("item").asText()).isEqualTo("bi-ghost")
        assertThat(done.perItemErrors[0].path("message").asText()).isEqualTo("Missing page file for slug 'bi-ghost'")
        assertThat(done.result!!.path("createdPages").asInt()).isEqualTo(2)
        assertThat(pages.findBySlug("bi-p0")).isNotNull()
        assertThat(pages.findBySlug("bi-ghost")).isNull()
        assertThat(pages.findBySlug("bi-p2")).isNotNull()
    }

    @Test
    fun `zip replaced between attempts fails the resumed job instead of importing against a stale plan`() {
        // attempt 1 остановилась после prepare; файл по тому же пути подменили (другой набор страниц)
        val original = bundle("replaced", pages = listOf(PageSpec("p0", "P0", "body"), PageSpec("p1", "P1", "body")))
        val job = service.create(JobType.BUNDLE_IMPORT, mapOf("zipPath" to original.toString()), OWNER)
        simulateAttemptAfterPrepareAndPages(original, job.id!!, pagesDone = 0)
        Files.delete(original)
        val replacement = original.parent.resolve(original.fileName.toString())
        writeZip(replacement, listOf(PageSpec("other", "Other", "body")))
        zips.add(replacement)

        assertThat(runner.recovery()).isEqualTo(1)
        runner.processDueNow()

        val failed = jobs.findById(job.id!!).orElseThrow()
        assertThat(failed.status).isEqualTo(JobStatus.FAILED)
        assertThat(failed.error).isEqualTo("Bundle does not match the stored import plan (zip changed since the import started)")
        assertThat(BundleImportPlan.fromParams(mapper, failed.params)).isNull()
        assertThat(pages.findBySlug("bi-other")).isNull()
        assertThat(pages.findBySlug("bi-p0")).isNull()
    }

    @Test
    fun `zip replaced between attempts with the same pages but other content fails by the sha-256 stored in the plan`() {
        // Набор slug'ов тот же — сверка только ключей slugMap пропускала подмену; план хранит sha-256 zip'а
        // на prepare, и resume сверяет с текущим файлом (файл по тому же пути перезаписали).
        val original = bundle("same-slugs", pages = listOf(PageSpec("p0", "P0", "body v1")))
        val job = service.create(JobType.BUNDLE_IMPORT, mapOf("zipPath" to original.toString()), OWNER)
        simulateAttemptAfterPrepareAndPages(original, job.id!!, pagesDone = 0)
        Files.delete(original)
        val replacement = original.parent.resolve(original.fileName.toString())
        writeZip(replacement, listOf(PageSpec("p0", "P0", "body v2")))
        zips.add(replacement)

        assertThat(runner.recovery()).isEqualTo(1)
        runner.processDueNow()

        val failed = jobs.findById(job.id!!).orElseThrow()
        assertThat(failed.status).isEqualTo(JobStatus.FAILED)
        assertThat(failed.error).isEqualTo("Bundle does not match the stored import plan (zip changed since the import started)")
        assertThat(failed.progressDone).isZero()
        assertThat(pages.findBySlug("bi-p0")).isNull()
    }

    @Test
    fun `resume with the plan in params but no cursor continues from the plan - prepare is not re-run`() {
        // Окно между prepare-tx (папки/вложения + план закоммичены) и updateCursor("prepare"): курсор ещё
        // пустой, а план уже в params. Пустой курсор ⇔ fresh — только если плана нет; иначе повторный prepare
        // дал бы «Book (2)» и вторую копию вложения, а slug'и — другие значения (probe на HEAD: папки 1→2,
        // вложения 1→2, SUCCEEDED).
        val zip = bundle(
            "no-cursor",
            pages = (0 until 2).map { PageSpec("p$it", "P$it", "body $it", folderPath = listOf("bi-Book")) },
            attachments = listOf(AttachmentSpec("pic.png", "diagram.png", byteArrayOf(1, 2, 3)))
        )
        val job = service.create(JobType.BUNDLE_IMPORT, mapOf("zipPath" to zip.toString()), OWNER)
        simulateCrashedAttempt(zip, job.id!!, pagesDone = 0, cursor = null)

        assertThat(runner.recovery()).isEqualTo(1)
        assertThat(statusOf(job.id!!)).isEqualTo(JobStatus.QUEUED)
        runner.processDueNow()

        val resumed = jobs.findById(job.id!!).orElseThrow()
        assertThat(resumed.status).isEqualTo(JobStatus.SUCCEEDED)
        assertThat(resumed.attempt).isEqualTo(2)
        assertThat(resumed.error).isNull()
        // prepare считается сделанным (закоммичен вместе с планом): done = 1 + 2 страницы = total
        assertThat(resumed.progressTotal).isEqualTo(3)
        assertThat(resumed.progressDone).isEqualTo(3)
        assertThat(resumed.lastCursor).isEqualTo("pages:1")
        val result = resumed.result!!
        assertThat(result.path("createdPages").asInt()).isEqualTo(2)
        assertThat(result.path("skipped").asInt()).isZero()
        assertThat(result.path("failed").asInt()).isZero()
        assertThat(result.path("errors")).isEmpty()
        assertThat(result.path("createdFolders").asInt()).isEqualTo(1)
        assertThat(result.path("attachments").asInt()).isEqualTo(1)
        // prepare не повторялся: одна папка Book (без «(2)»), одно вложение, страницы — в ней
        assertThat(jdbc.queryForObject("select count(*) from folders where name like 'bi-%'", Int::class.java)).isEqualTo(1)
        assertThat(jdbc.queryForObject("select count(*) from attachments where original_name like 'bi-%'", Int::class.java)).isEqualTo(1)
        (0 until 2).forEach {
            assertThat(pages.findBySlug("bi-p$it")).isNotNull()
            assertThat(folderNameOf("bi-p$it")).isEqualTo("bi-Book")
        }
        assertThat(pages.findBySlug("bi-p0-2")).isNull()
    }

    @Test
    fun `result errors are capped like per-item errors and errorsOmitted counts the hidden ones`() {
        // per_item_errors capped (per-item-errors-cap), а result.errors был без ограничения — при этом
        // JobService.list() отдаёт result каждой задачи: тысячи упавших страниц → мегабайты в списке
        val cap = config.perItemErrorsCap
        val zip = bundle("cap", pages = (0 until cap + 5).map { PageSpec("p$it", "P$it", "body $it") })
        doThrow(IllegalStateException("boom")).whenever(createPageUseCase).execute(any(), eq(OWNER))
        val job = service.create(JobType.BUNDLE_IMPORT, mapOf("zipPath" to zip.toString()), OWNER)

        runner.processDueNow()

        val done = jobs.findById(job.id!!).orElseThrow()
        assertThat(done.status).isEqualTo(JobStatus.SUCCEEDED)
        assertThat(done.progressFailed).isEqualTo(cap + 5)
        assertThat(done.perItemErrors).hasSize(cap)
        val result = done.result!!
        assertThat(result.path("failed").asInt()).isEqualTo(cap + 5)
        assertThat(result.path("createdPages").asInt()).isZero()
        assertThat(result.path("errors")).hasSize(cap)
        assertThat(result.path("errors")[0].asText()).isEqualTo("Failed to import page 'bi-p0': IllegalStateException")
        assertThat(result.path("errorsOmitted").asInt()).isEqualTo(5)
        assertThat(pages.findBySlug("bi-p0")).isNull()
    }

    @Test
    fun `refused plan checkpoint rolls back prepare - no folders, attachments, files or pages and no plan`() {
        // Воркер superseded ДО чекпоинта: attempt в БД подменён (задачу перехватил новый воркер), пока tx
        // prepare ещё идёт. updateParams fenced по attempt → false → CheckpointRefused внутри tx → откат:
        // папки, вложения (строки; файл удалит afterCompletion persistUpload'а) и план не остаются;
        // finish тоже отклонён — задачу завершит живой воркер. Каталог папки на диске (mkdirs в
        // FolderService.create) после отката пустой — уберёт tearDown, как у монолита.
        val zip = bundle(
            "refused",
            pages = listOf(PageSpec("p0", "P0", "body", folderPath = listOf("bi-Book"))),
            attachments = listOf(AttachmentSpec("pic.png", "diagram.png", byteArrayOf(1, 2, 3)))
        )
        val job = service.create(JobType.BUNDLE_IMPORT, mapOf("zipPath" to zip.toString()), OWNER)
        // Отдельная tx: bump должен закоммититься ДО updateParams, а не в tx самой prepare.
        // targetFolderId здесь null → isNull(): any() для UUID? создаёт mock в момент регистрации матчеров
        // и стаб может не сработать на реальном вызове.
        val bumpAttempt = TransactionTemplate(transactionManager).apply { propagationBehavior = TransactionDefinition.PROPAGATION_REQUIRES_NEW }
        doAnswer { invocation ->
            bumpAttempt.execute { jdbc.update("update jobs set attempt = attempt + 1 where id = ?", job.id) }
            invocation.callRealMethod()
        }.whenever(useCase).prepareStep(any(), any(), isNull(), any(), any())

        runner.processDueNow()

        val row = jobs.findById(job.id!!).orElseThrow()
        assertThat(row.attempt).isEqualTo(2)
        assertThat(row.status).isEqualTo(JobStatus.RUNNING)
        assertThat(row.result).isNull()
        assertThat(row.error).isNull()
        assertThat(row.lastCursor).isNull()
        assertThat(row.progressDone).isZero()
        assertThat(BundleImportPlan.fromParams(mapper, row.params)).isNull()
        assertThat(row.params.path("zipPath").asText()).isEqualTo(zip.toString())
        verifyNothingPrepared()
        assertThat(jdbc.queryForObject("select count(*) from pages where slug like 'bi-%'", Int::class.java)).isZero()
        assertThat(uploadedFiles()).isEmpty()
    }

    @Test
    fun `resumed attempt without a plan in params fails instead of re-running prepare`() {
        val zip = bundle("noplan", pages = listOf(PageSpec("p0", "P0", "body")))
        val job = service.create(JobType.BUNDLE_IMPORT, mapOf("zipPath" to zip.toString()), OWNER)
        jdbc.update(
            "update jobs set status = 'RUNNING', attempt = 1, started_at = now(), progress_total = 2, " +
                "progress_done = 1, last_cursor = 'prepare', lease_until = now() - interval '1 hour' where id = ?",
            job.id
        )
        assertThat(runner.recovery()).isEqualTo(1)

        runner.processDueNow()

        val failed = jobs.findById(job.id!!).orElseThrow()
        assertThat(failed.status).isEqualTo(JobStatus.FAILED)
        assertThat(failed.error).isEqualTo("Stored job params have no import plan for a resumed attempt")
        // prepare не выполнен заново: ни папок, ни страниц
        assertThat(jdbc.queryForObject("select count(*) from pages where slug like 'bi-%'", Int::class.java)).isZero()
        verifyNothingPrepared()
    }

    @Test
    fun `invalid params fail the job before any write`() {
        // params пишутся в БД напрямую: JSON-массив вместо объекта (битый JSON уже ловит readTree раннера)
        val id = UUID.randomUUID()
        jdbc.update(
            "insert into jobs(id, type, owner_username, params) values (?, ?, ?, ?::jsonb)",
            id, "BUNDLE_IMPORT", OWNER, """["/imports/book.zip"]"""
        )
        runner.processDueNow()
        assertThat(jdbc.queryForMap("select status, error, progress_done, last_cursor from jobs where id = ?", id)).containsEntry(
            "error", "Job params must be a JSON object"
        )
        assertThat(statusOf(id)).isEqualTo(JobStatus.FAILED)

        // отсутствие zipPath / не-строка / не UUID / файл не существует / вне allowed-import-dirs
        val zip = bundle("params", pages = listOf(PageSpec("p0", "P0", "body")))
        val outside = Files.createTempFile(importDir.parent, "bi-outside-", ".zip").toFile().apply { deleteOnExit() }
        val cases = listOf(
            emptyMap<String, Any?>() to "Job param 'zipPath' must be a non-blank string",
            mapOf("zipPath" to "") to "Job param 'zipPath' must be a non-blank string",
            mapOf("zipPath" to 42) to "Job param 'zipPath' must be a non-blank string",
            mapOf("zipPath" to zip.toString(), "targetFolderId" to "nope") to "Job param 'targetFolderId' is not a UUID",
            mapOf("zipPath" to importDir.resolve("missing.zip").toString()) to "Bundle file does not exist",
            mapOf("zipPath" to outside.absolutePath) to "File path is outside allowed import directories"
        )
        for ((params, expected) in cases) {
            val job = service.create(JobType.BUNDLE_IMPORT, params, OWNER)
            runner.processDueNow()
            val failed = jobs.findById(job.id!!).orElseThrow()
            assertThat(failed.status).`as`("params=$params").isEqualTo(JobStatus.FAILED)
            assertThat(failed.error).`as`("params=$params").startsWith(expected)
            assertThat(failed.progressDone).isZero()
        }
        // сам zip вне import dir — тоже отказ: симлинк внутри import dir на файл снаружи резолвится в реальный путь
        val secret = Files.createTempFile(importDir.parent, "bi-secret-", ".zip").toFile().apply { deleteOnExit() }
        val link = Files.createSymbolicLink(importDir.resolve("bi-link.zip"), secret.toPath())
        try {
            val job = service.create(JobType.BUNDLE_IMPORT, mapOf("zipPath" to link.toString()), OWNER)
            runner.processDueNow()
            val failed = jobs.findById(job.id!!).orElseThrow()
            assertThat(failed.status).isEqualTo(JobStatus.FAILED)
            assertThat(failed.error).startsWith("File path is outside allowed import directories")
        } finally {
            Files.deleteIfExists(link)
            secret.delete()
            outside.delete()
        }
        verifyNothingPrepared()
        assertThat(jdbc.queryForObject("select count(*) from pages where slug like 'bi-%'", Int::class.java)).isZero()
    }

    // ---- helpers ----

    /**
     * Эмуляция попытки 1: prepare (реальный шаг, коммитится сам) + [pagesDone] страниц реальным шагом,
     * затем в БД пишется состояние «упавшего» воркера: RUNNING, attempt 1, план в params (с sha-256 zip'а,
     * как ставит handler), курсор (`pages:<last>` | [cursor]), истёкший lease.
     */
    private fun simulateAttemptAfterPrepareAndPages(zip: Path, jobId: UUID, pagesDone: Int, cursor: String? = null) {
        simulateCrashedAttempt(zip, jobId, pagesDone, cursor ?: if (pagesDone == 0) "prepare" else "pages:${pagesDone - 1}")
    }

    /** То же с явно заданным курсором — в т.ч. `null` (краш до updateCursor("prepare"): план есть, курсор пуст). */
    private fun simulateCrashedAttempt(zip: Path, jobId: UUID, pagesDone: Int, cursor: String?) {
        val workDir = Files.createTempDirectory("mdwiki-bundle-job-")
        try {
            val manifest = useCase.unpack(Files.newInputStream(zip), workDir, Files.size(zip))
            val plan = useCase.prepareStep(workDir, manifest, null, OWNER) {}.copy(zipSha256 = BundleImportPlan.sha256Of(zip))
            repeat(pagesDone) { index ->
                useCase.importPageStep(plan, index, manifest, workDir, null, OWNER)
            }
            jdbc.update(
                "update jobs set status = 'RUNNING', attempt = 1, started_at = now(), progress_total = ?, " +
                    "progress_done = ?, last_cursor = ?, lease_until = now() - interval '1 hour', " +
                    "params = params || ?::jsonb where id = ?",
                1 + manifest.pages.size,
                1 + pagesDone,
                cursor,
                mapper.writeValueAsString(mapOf(BundleImportPlan.PLAN_KEY to plan.toJson(mapper))),
                jobId
            )
        } finally {
            workDir.toFile().deleteRecursively()
        }
    }

    private fun mockEmbedding() {
        val dimension = jdbc.queryForObject(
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
        whenever(embeddingProvider.embed(any<List<String>>())).thenAnswer { invocation ->
            @Suppress("UNCHECKED_CAST")
            val texts = invocation.getArgument(0) as List<String>
            texts.map { FloatArray(dimension) { 0.01f } }
        }
    }

    private data class PageSpec(val slug: String, val title: String, val content: String, val folderPath: List<String> = emptyList())

    private data class AttachmentSpec(val storedName: String, val originalName: String, val bytes: ByteArray)

    /** Bundle-zip в import dir: slug страниц, сегменты folderPath и originalName вложений — с prefix `bi-` (чистка в tearDown). */
    private fun bundle(name: String, pages: List<PageSpec>, attachments: List<AttachmentSpec> = emptyList(), omitPageFiles: Set<String> = emptySet()): Path {
        val zip = importDir.resolve("bi-$name-${UUID.randomUUID()}.zip")
        writeZip(zip, pages, attachments, omitPageFiles)
        zips.add(zip)
        return zip
    }

    private fun writeZip(target: Path, pages: List<PageSpec>, attachments: List<AttachmentSpec> = emptyList(), omitPageFiles: Set<String> = emptySet()) {
        val folderPaths = pages.flatMap { (0 until it.folderPath.size).map { n -> it.folderPath.take(n + 1) } }.distinct()
        val manifest = BundleManifest(
            folders = folderPaths.map { BundleManifestFolder(it, it.last()) },
            pages = pages.map {
                BundleManifestPage(
                    slug = "bi-" + it.slug,
                    title = it.title,
                    folderPath = it.folderPath,
                    file = "pages/${it.slug}.md",
                    attachmentRefs = if (attachments.isEmpty()) emptyList() else listOf(attachments[0].storedName)
                )
            },
            attachments = attachments.map {
                BundleManifestAttachment(
                    storedName = it.storedName,
                    originalName = "bi-" + it.originalName,
                    contentType = "image/png",
                    file = "attachments/${it.storedName}",
                    referencedBy = listOf("bi-" + pages[0].slug)
                )
            }
        )
        ZipOutputStream(Files.newOutputStream(target)).use { zip ->
            zip.putNextEntry(ZipEntry("manifest.json"))
            zip.write(mapper.writeValueAsBytes(manifest))
            zip.closeEntry()
            for (page in pages) {
                if (page.slug in omitPageFiles) continue
                zip.putNextEntry(ZipEntry("pages/${page.slug}.md"))
                zip.write(("# ${page.title}\n${page.content}").toByteArray())
                zip.closeEntry()
            }
            for (attachment in attachments) {
                zip.putNextEntry(ZipEntry("attachments/${attachment.storedName}"))
                zip.write(attachment.bytes)
                zip.closeEntry()
            }
        }
    }

    /** Prepare не выполнялся: ни одной папки/вложения с prefix `bi-` (страницы проверяет вызывающий). */
    private fun verifyNothingPrepared() {
        assertThat(jdbc.queryForObject("select count(*) from folders where name like 'bi-%'", Int::class.java)).isZero()
        assertThat(jdbc.queryForObject("select count(*) from attachments where original_name like 'bi-%'", Int::class.java)).isZero()
    }

    /** Файлы в `uploads/` content dir теста (вложение импорта пишет файл сюда). */
    private fun uploadedFiles(): List<Path> {
        val uploads = contentDir.resolve("uploads")
        if (!Files.isDirectory(uploads)) return emptyList()
        return Files.list(uploads).use { it.toList() }
    }

    /** Всё содержимое каталога (кроме самого корня) — в порядке удаления. */
    private fun cleanDir(root: Path) {
        if (!Files.exists(root)) return
        Files.walk(root).filter { it != root }.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
    }

    private fun folderNameOf(slug: String): String? =
        jdbc.queryForList("select f.name from pages p join folders f on f.id = p.folder_id where p.slug = ?", String::class.java, slug)
            .firstOrNull()

    private fun createdByOf(slug: String): String? =
        jdbc.queryForList("select u.username from pages p join users u on u.id = p.created_by where p.slug = ?", String::class.java, slug)
            .firstOrNull()

    private fun statusOf(id: UUID): JobStatus =
        JobStatus.valueOf(requireNotNull(jdbc.queryForObject("select status from jobs where id = ?", String::class.java, id)))

    private fun await(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(12)
        while (System.nanoTime() < deadline) {
            if (condition()) return
            Thread.sleep(20)
        }
        assertThat(condition()).isTrue()
    }
}
