package com.mdwiki.service

import com.mdwiki.config.WikiProperties
import com.mdwiki.model.Folder
import com.mdwiki.model.Page
import com.mdwiki.rag.RagService
import com.mdwiki.repository.FolderRepository
import com.mdwiki.repository.PageRepository
import com.mdwiki.service.WikiFileService
import com.mdwiki.service.usecase.WikiSyncEngine
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.api.io.TempDir
import org.mockito.Mock
import org.mockito.junit.jupiter.MockitoExtension
import org.mockito.junit.jupiter.MockitoSettings
import org.mockito.quality.Strictness
import org.mockito.Mockito.atLeast
import org.mockito.kotlin.doNothing
import org.mockito.ArgumentMatchers.isNull
import org.mockito.kotlin.*
import org.springframework.data.domain.PageImpl
import org.springframework.data.domain.PageRequest
import org.springframework.data.domain.Pageable
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionStatus
import java.io.File
import java.nio.file.Path
import java.time.Instant
import java.util.UUID

@ExtendWith(MockitoExtension::class)
@MockitoSettings(strictness = Strictness.LENIENT)
class SyncServiceTest {

    @Mock private lateinit var pageRepository: PageRepository
    @Mock private lateinit var folderRepository: FolderRepository
    @Mock private lateinit var pageMetadataService: PageMetadataService
    @Mock private lateinit var ragService: RagService
    private val frontmatterMetaService = FrontmatterMetaService()
    @Mock private lateinit var fileWatcherService: FileWatcherService
    @Mock private lateinit var treeEventsService: TreeEventsService
    @Mock private lateinit var folderService: FolderService
    @Mock private lateinit var attachmentService: AttachmentService
    @Mock private lateinit var platformTransactionManager: PlatformTransactionManager
    @Mock private lateinit var sectionIndexService: SectionIndexService

    private lateinit var syncService: SyncService
    private lateinit var wikiFileService: WikiFileService

    @TempDir
    lateinit var tempDir: Path

    @BeforeEach
    fun setUp() {
        val props = WikiProperties(contentDir = tempDir.toString())
        mockPagedFindAll(emptyList())
        whenever(folderRepository.findAll()).thenReturn(emptyList())
        whenever(folderRepository.findByParentId(isNull())).thenReturn(emptyList())
        whenever(folderRepository.save(any<Folder>())).thenAnswer { it.getArgument(0) }
        whenever(platformTransactionManager.getTransaction(any())).thenReturn(mock<TransactionStatus>())
        doNothing().whenever(platformTransactionManager).commit(any())
        doNothing().whenever(platformTransactionManager).rollback(any())
        // spy без заглушек = настоящий сервис: тесты шага удаления проверяют, что дешёвые guard'ы
        // отменяют полный Files.walk (findMarkdownFileForSlug) корня контента
        wikiFileService = spy(WikiFileService(props, fileWatcherService, folderRepository))
        val wikiSyncEngine = WikiSyncEngine(
            pageRepository,
            pageMetadataService,
            props,
            ragService,
            frontmatterMetaService,
            folderRepository,
            wikiFileService,
            mock<DeferredPageIndexer>(),
            sectionIndexService,
            attachmentService
        )
        whenever(attachmentService.syncFromDisk()).thenReturn(AttachmentService.AttachmentSyncResult(0))
        syncService = SyncService(
            pageRepository,
            folderRepository,
            props,
            treeEventsService,
            folderService,
            wikiFileService,
            wikiSyncEngine,
            ragService,
            attachmentService,
            platformTransactionManager
        )
    }

    @Test
    fun `fullSync adds new files`() {
        File(tempDir.toFile(), "new-page.md").writeText("# New Page\nContent here")
        mockPagedFindAll(emptyList())
        whenever(pageRepository.save(any<Page>())).thenAnswer { it.arguments[0] }
        val result = syncService.fullSync()

        assertEquals(1, result.added)
        inOrder(pageRepository) {
            verify(pageRepository).acquireTransactionAdvisoryLock(MultiPageMutationLock.KEY)
            verify(pageRepository).findAll(any<Pageable>())
        }
        verify(pageRepository, atLeast(1)).save(argThat<Page> { slug == "new-page" && folder == null })
    }

    @Test
    fun `fullSync creates folder chain for nested markdown`() {
        val docs = File(tempDir.toFile(), "Docs").also { assertTrue(it.mkdirs()) }
        File(docs, "nested.md").writeText("# Nested\nx")
        mockPagedFindAll(emptyList())
        whenever(pageRepository.save(any<Page>())).thenAnswer { it.arguments[0] }
        val docId = UUID.randomUUID()
        val docFolder = Folder(id = docId, name = "Docs", parent = null)
        whenever(folderRepository.findByParentId(isNull())).thenReturn(emptyList())
        whenever(folderRepository.save(argThat<Folder> { name == "Docs" && parent == null })).thenReturn(docFolder)

        val result = syncService.fullSync()

        assertEquals(1, result.added)
        verify(pageRepository).save(argThat<Page> { slug == "nested" && folder?.id == docId })
    }

    @Test
    fun `fullSync removes deleted files`() {
        val page = Page(id = UUID.randomUUID(), slug = "deleted-page", title = "Deleted")
        page.filePath = tempDir.resolve("deleted-page.md").toString()
        mockPagedFindAll(listOf(page))

        val result = syncService.fullSync()

        assertEquals(1, result.removed)
        // Перед hard-delete должны быть зачищены и исходящие, и входящие ссылки,
        // иначе FK fk_links_target ломает удаление.
        verify(pageMetadataService).deleteSourceLinks(page)
        verify(pageMetadataService).detachIncomingLinks(page)
        verify(attachmentService).deleteAllForPage(page.id!!)
        verify(pageRepository).delete(page)
    }

    @Test
    fun `fullSync restores soft-deleted page when file still exists on disk`() {
        val file = File(tempDir.toFile(), "ghost.md")
        val body = "# Ghost\nbody"
        file.writeText(body)
        val page = Page(id = UUID.randomUUID(), slug = "ghost", title = "Ghost", contentMd = body)
        page.filePath = file.absolutePath
        page.deletedAt = Instant.now()
        mockPagedFindAll(listOf(page))
        whenever(pageRepository.save(any<Page>())).thenAnswer { it.arguments[0] }

        val result = syncService.fullSync()

        assertEquals(1, result.updated)
        verify(pageRepository).save(argThat<Page> { slug == "ghost" && deletedAt == null })
    }

    @Test
    fun `fullSync keeps soft-deleted page when its file is missing (trash)`() {
        val page = Page(id = UUID.randomUUID(), slug = "trashed", title = "Trashed")
        page.filePath = tempDir.resolve(".trash/trashed.md").toString()
        page.deletedAt = Instant.now()
        mockPagedFindAll(listOf(page))

        val result = syncService.fullSync()

        assertEquals(0, result.removed)
        verify(pageRepository, never()).delete(any<Page>())
    }

    @Test
    fun `fullSync ignores markdown files inside trash dir`() {
        val trash = File(tempDir.toFile(), ".trash").also { assertTrue(it.mkdirs()) }
        File(trash, "hidden.md").writeText("# Hidden\nx")
        mockPagedFindAll(emptyList())

        val result = syncService.fullSync()

        assertEquals(0, result.added)
    }

    @Test
    fun `fullSync ignores a bare dot-md file - empty slug is a suspicious filesystem slug`() {
        // Файл ровно «.md» → nameWithoutExtension = "": пустой slug не берётся в работу (иначе курсор
        // full-sync job «files:» с ним не парсится на resume)
        File(tempDir.toFile(), ".md").writeText("# No slug\nx")
        mockPagedFindAll(emptyList())
        whenever(pageRepository.save(any<Page>())).thenAnswer { it.arguments[0] }

        val result = syncService.fullSync()

        assertEquals(0, result.added)
        verify(pageRepository, never()).save(argThat<Page> { slug == "" })
    }

    @Test
    fun `fullSync updates modified files`() {
        val file = File(tempDir.toFile(), "modified.md")
        file.writeText("Updated content")

        val page = Page(id = UUID.randomUUID(), slug = "modified", title = "Modified", contentMd = "Old content")
        page.filePath = file.absolutePath
        mockPagedFindAll(listOf(page))
        whenever(pageRepository.save(any<Page>())).thenAnswer { it.arguments[0] }
        val result = syncService.fullSync()

        assertEquals(1, result.updated)
        verify(pageRepository, atLeast(1)).save(argThat<Page> { contentMd == "Updated content" })
    }

    @Test
    fun `fullSync iterates through paged existing pages`() {
        val firstPageEntity = Page(id = UUID.randomUUID(), slug = "stale-1", title = "Stale 1")
        val secondPageEntity = Page(id = UUID.randomUUID(), slug = "stale-2", title = "Stale 2")
        val page0 = PageImpl(listOf(firstPageEntity), PageRequest.of(0, 1), 2)
        val page1 = PageImpl(listOf(secondPageEntity), PageRequest.of(1, 1), 2)
        whenever(pageRepository.findAll(any<Pageable>())).thenReturn(page0, page1)

        val result = syncService.fullSync()

        assertEquals(2, result.removed)
        verify(pageRepository).delete(firstPageEntity)
        verify(pageRepository).delete(secondPageEntity)
        verify(pageRepository, atLeast(2)).findAll(any<Pageable>())
    }

    @Test
    fun `removePage skips soft-deleted pages so stale watcher DELETE cannot hard-delete trash`() {
        val page = Page(id = UUID.randomUUID(), slug = "trashed", title = "Trashed")
        page.deletedAt = Instant.now()
        page.filePath = tempDir.resolve(".trash/trashed.md").toString()
        whenever(pageRepository.findBySlug("trashed")).thenReturn(page)

        syncService.removePage("trashed")

        verify(pageRepository, never()).delete(any<Page>())
        verify(attachmentService, never()).deleteAllForPage(any())
    }

    @Test
    fun `removePage skips when markdown file still exists after delayed DELETE`() {
        val file = File(tempDir.toFile(), "restored.md").apply { writeText("# Restored\nbody") }
        val page = Page(id = UUID.randomUUID(), slug = "restored", title = "Restored", contentMd = "body")
        page.filePath = file.absolutePath
        whenever(pageRepository.findBySlug("restored")).thenReturn(page)

        syncService.removePage("restored")

        verify(pageRepository, never()).delete(any<Page>())
    }

    @Test
    fun `removePage hard-deletes active page when file is gone from disk`() {
        val page = Page(id = UUID.randomUUID(), slug = "gone", title = "Gone")
        page.filePath = tempDir.resolve("gone.md").toString()
        whenever(pageRepository.findBySlug("gone")).thenReturn(page)

        syncService.removePage("gone")

        verify(pageMetadataService).deleteSourceLinks(page)
        verify(pageMetadataService).detachIncomingLinks(page)
        verify(attachmentService).deleteAllForPage(page.id!!)
        verify(pageRepository).delete(page)
    }

    @Test
    fun `fullSync never removes PKM pages - their files live under the pkm dir outside the scan`() {
        // PKM-страницы owner-scoped: файл лежит под content/.pkm/<ownerId>/…, и скан исключает .pkm
        // by design. «Нет в скане» для них — не орфанальность: иначе любой fullSync с другим content dir
        // (общий Postgres в тестах — корень флейка PkmUserDeletionIntegrationTest) hard-делил бы их.
        // Оба варианта: файл на диске есть (вне скана) и файла нет вовсе (DB-only).
        val ownerId = UUID.randomUUID().toString()
        val pkmDir = tempDir.resolve(".pkm").resolve(ownerId).resolve("inbox").toFile().apply { mkdirs() }
        val pkmFile = File(pkmDir, "capture.md").apply { writeText("# Capture\nbody") }
        val withFile = Page(id = UUID.randomUUID(), slug = "capture-1", title = "Capture", contentMd = "body")
        withFile.filePath = pkmFile.absolutePath
        val withoutFile = Page(id = UUID.randomUUID(), slug = "capture-2", title = "Capture 2")
        withoutFile.filePath = tempDir.resolve(".pkm").resolve(ownerId).resolve("daily.md").toString()
        val orphan = Page(id = UUID.randomUUID(), slug = "gone", title = "Gone")
        orphan.filePath = tempDir.resolve("gone.md").toString()
        mockPagedFindAll(listOf(withFile, withoutFile, orphan))

        val result = syncService.fullSync()

        // .pkm не сканируется → добавлений нет; удалён только настоящий орфан
        assertEquals(0, result.added)
        assertEquals(1, result.removed)
        verify(pageRepository).delete(orphan)
        verify(pageRepository, never()).delete(argThat<Page> { slug.startsWith("capture-") })
    }

    @Test
    fun `reconcileFromDisk never removes PKM pages either`() {
        val pkmPage = Page(id = UUID.randomUUID(), slug = "capture", title = "Capture")
        pkmPage.filePath = tempDir.resolve(".pkm").resolve(UUID.randomUUID().toString()).resolve("capture.md").toString()
        mockPagedFindAll(listOf(pkmPage))

        val result = syncService.reconcileFromDisk()

        assertEquals(0, result.removed)
        verify(pageRepository, never()).delete(any<Page>())
    }

    @Test
    fun `fullSync skips removal while after-commit markdown write is pending`() {
        val page = Page(id = UUID.randomUUID(), slug = "pending-write", title = "Pending")
        page.filePath = tempDir.resolve("pending-write.md").toString()
        mockPagedFindAll(listOf(page))

        val result = wikiFileService.withPendingDiskWrite(page.filePath!!) {
            syncService.fullSync()
        }

        assertEquals(0, result.removed)
        verify(pageRepository, never()).delete(any<Page>())
    }

    // ---- Шаги full-sync job: тот же wikiSyncLock/advisory-лок, но на один элемент ----

    @Test
    fun `syncFileStep takes the advisory lock before the upsert and returns the outcome`() {
        File(tempDir.toFile(), "step-page.md").writeText("# Step\nbody")
        whenever(pageRepository.save(any<Page>())).thenAnswer { it.arguments[0] }

        val outcome = syncService.syncFileStep(File(tempDir.toFile(), "step-page.md"))

        assertEquals(WikiSyncEngine.UpsertOutcome.ADDED, outcome)
        inOrder(pageRepository) {
            verify(pageRepository).acquireTransactionAdvisoryLock(MultiPageMutationLock.KEY)
            verify(pageRepository).findBySlug("step-page")
        }
        verify(pageRepository).save(argThat<Page> { slug == "step-page" && folder == null })
    }

    @Test
    fun `removeMissingPageStep hard-deletes an orphan after the advisory lock`() {
        val page = Page(id = UUID.randomUUID(), slug = "gone", title = "Gone")
        page.filePath = tempDir.resolve("gone.md").toString()
        whenever(pageRepository.findBySlug("gone")).thenReturn(page)

        assertTrue(syncService.removeMissingPageStep("gone"))

        inOrder(pageRepository) {
            verify(pageRepository).acquireTransactionAdvisoryLock(MultiPageMutationLock.KEY)
            verify(pageRepository).delete(page)
        }
        verify(pageMetadataService).deleteSourceLinks(page)
        verify(pageMetadataService).detachIncomingLinks(page)
    }

    @Test
    fun `removeMissingPageStep skips when the markdown file is back on disk`() {
        // Между сканом job'а и шагом файл вернулся (watcher его уже применил): guard watcher-пути.
        // filePath страницы — другой путь, отложенной записи нет → дешёвые guard'ы не сработали,
        // файл находит только полный walk корня
        File(tempDir.toFile(), "returned.md").writeText("# Returned\nbody")
        val page = Page(id = UUID.randomUUID(), slug = "returned", title = "Returned")
        whenever(pageRepository.findBySlug("returned")).thenReturn(page)

        assertFalse(syncService.removeMissingPageStep("returned"))

        verify(wikiFileService).findMarkdownFileForSlug("returned")
        verify(pageRepository, never()).delete(any<Page>())
        verify(pageMetadataService, never()).deleteSourceLinks(any())
    }

    @Test
    fun `removeMissingPageStep skips before walking when the file is back on the page's own path`() {
        // Дешёвый guard вместо полного Files.walk корня (O(K×N) на K орфанов под wikiSyncLock):
        // файл вернулся на тот же Page.filePath — stat одного пути
        val file = File(tempDir.toFile(), "returned.md").apply { writeText("# Returned\nbody") }
        val page = Page(id = UUID.randomUUID(), slug = "returned", title = "Returned")
        page.filePath = file.absolutePath
        whenever(pageRepository.findBySlug("returned")).thenReturn(page)

        assertFalse(syncService.removeMissingPageStep("returned"))

        verify(wikiFileService, never()).findMarkdownFileForSlug(any<String>())
        verify(pageRepository, never()).delete(any<Page>())
        verify(pageMetadataService, never()).deleteSourceLinks(any())
    }

    @Test
    fun `removeMissingPageStep skips before walking while an after-commit markdown write is pending`() {
        // Строка в БД есть, файла ещё нет (create/update пишут markdown после commit): guard без walk
        val page = Page(id = UUID.randomUUID(), slug = "pending-write", title = "Pending")
        page.filePath = tempDir.resolve("pending-write.md").toString()
        whenever(pageRepository.findBySlug("pending-write")).thenReturn(page)

        val removed = wikiFileService.withPendingDiskWrite(page.filePath!!) {
            syncService.removeMissingPageStep("pending-write")
        }

        assertFalse(removed)
        verify(wikiFileService, never()).findMarkdownFileForSlug(any<String>())
        verify(pageRepository, never()).delete(any<Page>())
    }

    @Test
    fun `removeMissingPageStep returns false when the page is already gone`() {
        whenever(pageRepository.findBySlug("vanished")).thenReturn(null)

        assertFalse(syncService.removeMissingPageStep("vanished"))

        verify(pageRepository, never()).delete(any<Page>())
    }

    @Test
    fun `finalizeFullSyncStep registers attachments and cleans tags only after removals`() {
        whenever(attachmentService.syncFromDisk()).thenReturn(AttachmentService.AttachmentSyncResult(2))

        assertEquals(2, syncService.finalizeFullSyncStep(cleanupOrphanedTags = false))
        verify(pageMetadataService, never()).cleanupOrphanedTags()

        assertEquals(2, syncService.finalizeFullSyncStep(cleanupOrphanedTags = true))
        verify(pageRepository, times(2)).acquireTransactionAdvisoryLock(MultiPageMutationLock.KEY)
        verify(pageMetadataService).cleanupOrphanedTags()
    }

    private fun mockPagedFindAll(pages: List<Page>) {
        whenever(pageRepository.findAll(any<Pageable>())).thenReturn(PageImpl(pages))
    }
}
