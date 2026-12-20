package com.mdwiki.service.usecase

import com.mdwiki.config.WikiProperties
import com.mdwiki.model.Folder
import com.mdwiki.model.Page
import com.mdwiki.repository.ActivePageRef
import com.mdwiki.repository.FolderRepository
import com.mdwiki.repository.PageRepository
import com.mdwiki.rag.RagService
import com.mdwiki.service.AttachmentService
import com.mdwiki.service.DeferredPageIndexer
import com.mdwiki.service.FrontmatterMetaService
import com.mdwiki.service.PageMetadataService
import com.mdwiki.service.SyncService
import com.mdwiki.service.SectionIndexService
import com.mdwiki.service.WikiFileService
import com.mdwiki.service.PageRevisionService
import com.mdwiki.service.PropertyService
import com.mdwiki.model.RevisionOperation
import com.mdwiki.util.PathSanitizer
import com.mdwiki.util.PersistentInstant
import org.slf4j.LoggerFactory
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.SortedMap
import java.util.TreeMap
import org.springframework.data.domain.PageRequest
import org.springframework.stereotype.Component

@Component
class WikiSyncEngine(
    private val pageRepository: PageRepository,
    private val pageMetadataService: PageMetadataService,
    private val wikiProperties: WikiProperties,
    private val ragService: RagService,
    private val frontmatterMetaService: FrontmatterMetaService,
    private val folderRepository: FolderRepository,
    private val wikiFileService: WikiFileService,
    private val pageIndexer: DeferredPageIndexer,
    private val sectionIndexService: SectionIndexService,
    private val attachmentService: AttachmentService,
    private val pageRevisionService: PageRevisionService? = null,
    private val propertyService: PropertyService? = null
) {
    private val log = LoggerFactory.getLogger(WikiSyncEngine::class.java)
    private companion object {
        private const val FULL_SYNC_PAGE_BATCH_SIZE = 500
        private const val REPLACEMENT_CHAR = '�'
    }

    /** Исход upsert страницы из `.md`-файла: счётчики full sync (монолитного и durable-job). */
    enum class UpsertOutcome { ADDED, UPDATED, UNCHANGED }

    fun fullSync(): SyncService.SyncResult {
        val startedAt = System.nanoTime()
        val filesBySlug = collectSyncFiles() ?: return SyncService.SyncResult(0, 0, 0)
        val contentDir = File(wikiProperties.contentDir)
        val existingBySlug = loadExistingBySlugForFullSync()

        var added = 0
        var updated = 0
        var removed = 0

        for ((slug, file) in filesBySlug) {
            val content = file.readText()
            val folder = resolveOrCreateFolderChain(contentDir, file)
            when (upsertPageFromFile(slug, file, content, folder, existingBySlug[slug], "Sync")) {
                UpsertOutcome.ADDED -> added++
                UpsertOutcome.UPDATED -> updated++
                UpsertOutcome.UNCHANGED -> {}
            }
        }

        for ((slug, page) in existingBySlug) {
            if (slug !in filesBySlug && isOrphanCandidate(page.filePath) && removeMissingPage(page)) removed++
        }

        if (removed > 0) {
            pageMetadataService.cleanupOrphanedTags()
        }

        val result = SyncService.SyncResult(added, updated, removed)
        log.info(
            "Sync completed in {} ms: added={}, updated={}, removed={}",
            elapsedMs(startedAt),
            result.added,
            result.updated,
            result.removed
        )
        return result
    }

    /**
     * Upsert одного `.md`-файла (watcher и full-sync job). В отличие от монолитного [fullSync]
     * берёт страницу свежим `findBySlug` в транзакции вызывающего, а не из заранее загруженного снимка.
     */
    fun syncSingleFile(file: File, logPrefix: String = "Watcher"): UpsertOutcome {
        val slug = file.nameWithoutExtension
        if (isSuspiciousFilesystemSlug(slug)) {
            log.warn("{}: skipping suspicious slug '{}' from file '{}'", logPrefix, slug, file.absolutePath)
            return UpsertOutcome.UNCHANGED
        }
        val content = file.readText()
        val contentDir = File(wikiProperties.contentDir)
        val folder = resolveOrCreateFolderChain(contentDir, file)
        val existing = pageRepository.findBySlug(slug)
        return upsertPageFromFile(slug, file, content, folder, existing, logPrefix)
    }

    /**
     * Снимок `.md`-файлов контента для full sync: slug → файл. Исключения те же, что у обхода
     * (корзина `.trash`, `.pkm`), подозрительные slug пропускаются, при дубле slug остаётся
     * первый встреченный файл. Порядок — по slug: стабильный и воспроизводимый, курсор
     * full-sync job сравнивает slug.
     *
     * Орфаны относительно этого снимка считаются через [findOrphanSlugs] (монолитный [fullSync] —
     * тем же правилом [isOrphanCandidate]): страницы из `.pkm`-поддерева и из другого content dir
     * скан не видит by design, поэтому «нет в снимке» для них — не орфанальность.
     *
     * `null` — корень контента отсутствовал (только что создан): sync ничего не делает — в частности,
     * не считает все страницы «орфанами» (как монолитный [fullSync]).
     */
    fun collectSyncFiles(): SortedMap<String, File>? {
        val contentDir = File(wikiProperties.contentDir)
        if (!contentDir.exists()) {
            contentDir.mkdirs()
            return null
        }
        val mdFiles = collectMarkdownFiles(contentDir)
        if (log.isDebugEnabled) {
            log.debug("Sync: walked {} .md files under {}", mdFiles.size, contentDir.absolutePath)
        }
        val filesBySlug = TreeMap<String, File>()
        for (file in mdFiles) {
            val slug = file.nameWithoutExtension
            if (isSuspiciousFilesystemSlug(slug)) {
                log.warn("Sync: skipping suspicious slug '{}' from file '{}'", slug, file.absolutePath)
                continue
            }
            val existing = filesBySlug.putIfAbsent(slug, file)
            if (existing != null && existing.absolutePath != file.absolutePath) {
                log.warn(
                    "Sync: duplicate slug '{}' detected; keeping '{}' and ignoring '{}'",
                    slug,
                    existing.absolutePath,
                    file.absolutePath
                )
            }
        }
        return filesBySlug
    }

    /**
     * Орфаны full sync для снимка [collectSyncFiles]: активные страницы без файла в снимке, по slug
     * (курсор удалений full-sync job сравнивает slug). Только чтение (проекция [ActivePageRef], без тел
     * страниц), вне блокировок. PKM-страницы ([isPkmPage]) не входят: их файлы скан исключает by design.
     */
    fun findOrphanSlugs(files: Map<String, File>): List<String> =
        pageRepository.findAllActiveRefs()
            .filter { it.getSlug() !in files && isOrphanCandidate(it.getFilePath()) }
            .map { it.getSlug() }
            .sorted()

    /**
     * Кандидат в орфаны для скана ЭТОГО content dir: не PKM-страница ([isPkmPage]) и файл страницы
     * скан мог увидеть ([WikiFileService.isUnderContentRoot]). Оба предиката считаются от ТЕКУЩЕГО
     * корня: путь чужого content dir (другой контекст того же Postgres'а — общая тестовая БД) не
     * признаётся ни PKM, ни своим, и до гварда «нет в скане» hard-делило такие страницы — в том числе
     * чужие `.pkm/…` (флейк PkmUserDeletionIntegrationTest). Путь вне корня скан не увидит by
     * construction. Те же два guard'а — в [removeMissingPage]; менять вместе.
     */
    fun isOrphanCandidate(filePath: String?): Boolean =
        !isPkmPage(filePath) && wikiFileService.isUnderContentRoot(filePath)

    /**
     * PKM-страница: файл лежит под `<contentDir>/.pkm/<ownerId>/…` ([WikiFileService.isPkmPath]).
     * Скан sync'а ([collectSyncFiles]) и watcher исключают `.pkm`, поэтому «страницы нет в скане»
     * для PKM-страницы — не признак орфанальности: удаление по этому признаку hard-делило бы все
     * owner-scoped страницы любого fullSync с другим content dir (общий Postgres в тестах — корень
     * флейка PkmUserDeletionIntegrationTest). Пустой/относительный путь не считается PKM-путём.
     */
    fun isPkmPage(filePath: String?): Boolean =
        !filePath.isNullOrBlank() && wikiFileService.isPkmPath(File(filePath))

    fun isPkmPage(page: Page): Boolean = isPkmPage(page.filePath)

    /**
     * Hard-delete активной страницы, чей `.md` исчез с диска (шаг удаления full sync).
     * `false` — пропуск: soft-deleted страницы sync не трогает (их файлы в корзине `.trash`,
     * очистка корзины — ручное действие, hard delete через API); PKM-страницы ([isPkmPage]) скан
     * не видит by design — удалению по отсутствию в скане они не подлежат никогда; страница, чей файл
     * лежит под другим content dir ([WikiFileService.isUnderContentRoot]), — тоже: этот скан его не
     * видит, и «нет в скане» ничего не говорит о файле (см. [isOrphanCandidate]); либо по slug/пути
     * ещё висит отложенный after-commit markdown write (create/update пишут файл после commit; concurrent
     * reconcile не должен удалить строку в этом окне: строка в БД есть, файла ещё нет).
     */
    fun removeMissingPage(page: Page): Boolean {
        val slug = page.slug
        if (page.deletedAt != null) return false
        if (isPkmPage(page)) {
            log.info("Sync: skip remove for '{}'; PKM page lives under .pkm outside the scan", slug)
            return false
        }
        if (!wikiFileService.isUnderContentRoot(page.filePath)) {
            log.info("Sync: skip remove for '{}'; page file lives under another content dir, outside this scan", slug)
            return false
        }
        if (wikiFileService.hasPendingDiskWrite(slug) || wikiFileService.hasPendingDiskWritePath(page.filePath)) {
            log.info("Sync: skip remove for '{}'; markdown write still pending", slug)
            return false
        }
        pageMetadataService.deleteSourceLinks(page)
        // Без detach входящих ссылок FK fk_links_target блокирует удаление.
        pageMetadataService.detachIncomingLinks(page)
        attachmentService.deleteAllForPage(page.id!!)
        ragService.deletePageChunks(page.id!!)
        pageRepository.delete(page)
        log.info("Sync: removed page '$slug'")
        return true
    }

    /**
     * Финализация full sync: чистка осиротевших тегов (после удалений) и регистрация вложений,
     * лежащих в `uploads/` без строки в БД. Возвращает число зарегистрированных вложений.
     * Выполняется в транзакции вызывающего.
     */
    fun finalizeFullSync(cleanupOrphanedTags: Boolean): Int {
        if (cleanupOrphanedTags) {
            pageMetadataService.cleanupOrphanedTags()
        }
        return attachmentService.syncFromDisk().added
    }

    /**
     * Общий upsert страницы из .md файла (используется и fullSync, и watcher'ом).
     * RAG-индексация откладывается на afterCommit, чтобы не держать транзакцию на HTTP-вызовах.
     */
    private fun upsertPageFromFile(
        slug: String,
        file: File,
        content: String,
        folder: Folder?,
        existing: Page?,
        logPrefix: String
    ): UpsertOutcome {
        if (existing == null) {
            val title = extractTitle(content, slug)
            val page = Page(slug = slug, title = title, contentMd = content, filePath = file.absolutePath, folder = folder)
            frontmatterMetaService.refreshFromContent(page, content)
            val saved = pageRepository.save(page)
            pageMetadataService.syncLinksAndTags(saved, content)
            pageMetadataService.resolveIncomingLinks(saved)
            propertyService?.project(saved)
            pageIndexer.indexAfterCommit(saved)
            sectionIndexService.rebuild(saved, content)
            pageRevisionService?.record(saved, null, RevisionOperation.FILESYSTEM)
            log.info("{}: added page '{}'", logPrefix, slug)
            return UpsertOutcome.ADDED
        }

        val wasDeleted = existing.deletedAt != null
        if (wasDeleted) {
            existing.deletedAt = null
        }
        if (wasDeleted || existing.contentMd != content) {
            existing.contentMd = content
            existing.title = extractTitle(content, slug)
            existing.filePath = file.absolutePath
            existing.folder = folder
            existing.updatedAt = PersistentInstant.now()
            frontmatterMetaService.refreshFromContent(existing, content)
            val saved = pageRepository.save(existing)
            pageMetadataService.syncLinksAndTags(saved, content)
            if (wasDeleted) {
                pageMetadataService.resolveIncomingLinks(saved)
            }
            propertyService?.project(saved)
            pageIndexer.indexAfterCommit(saved)
            sectionIndexService.rebuild(saved, content)
            pageRevisionService?.record(saved, null, RevisionOperation.FILESYSTEM)
            log.info(
                if (wasDeleted) "{}: restored soft-deleted page '{}' from disk" else "{}: updated page '{}'",
                logPrefix, slug
            )
            return UpsertOutcome.UPDATED
        }

        if (existing.filePath != file.absolutePath || existing.folder?.id != folder?.id) {
            existing.filePath = file.absolutePath
            existing.folder = folder
            pageRepository.save(existing)
        }
        return UpsertOutcome.UNCHANGED
    }

    fun removePage(slug: String) {
        if (isSuspiciousFilesystemSlug(slug)) {
            log.warn("Watcher: ignore delete for suspicious slug '{}'", slug)
            return
        }
        val page = pageRepository.findBySlug(slug) ?: return
        // Soft-delete moves the file to .trash and emits ENTRY_DELETE on the old path.
        // That event must not hard-delete the row — restore from trash owns the lifecycle.
        if (page.deletedAt != null) {
            log.info("Watcher: skip remove for soft-deleted page '{}'", slug)
            return
        }
        // Delayed DELETE after soft-delete→restore (or recreate): file is already back.
        if (wikiFileService.findMarkdownFileForSlug(slug) != null) {
            log.info("Watcher: skip remove for '{}'; markdown file still present on disk", slug)
            return
        }
        pageMetadataService.deleteSourceLinks(page)
        // Без detach входящих ссылок FK fk_links_target блокирует удаление.
        pageMetadataService.detachIncomingLinks(page)
        attachmentService.deleteAllForPage(page.id!!)
        ragService.deletePageChunks(page.id!!)
        pageRepository.delete(page)
        runCatching { pageMetadataService.cleanupOrphanedTags() }
            .onFailure { e ->
                log.warn("Watcher: cleanupOrphanedTags failed for slug '{}': {}", slug, e.message)
            }
        log.info("Watcher: removed page '$slug'")
    }

    private fun extractTitle(content: String, fallbackSlug: String): String {
        val firstLine = content.lineSequence().firstOrNull { it.isNotBlank() } ?: return fallbackSlug
        return if (firstLine.startsWith("# ")) firstLine.removePrefix("# ").trim() else fallbackSlug
    }

    /** Как при создании папок в UI: безопасное имя сегмента пути. */
    private fun sanitizeFolderSegment(segment: String): String =
        PathSanitizer.sanitizePathSegment(segment)

    /**
     * По пути `wiki-content/.../page.md` создаёт в БД цепочку папок и возвращает родителя страницы (лист цепочки).
     * Корень контента → null.
     */
    private fun resolveOrCreateFolderChain(contentRoot: File, mdFile: File): Folder? {
        val root = contentRoot.canonicalFile
        val parent = mdFile.parentFile?.canonicalFile ?: return null
        if (parent == root) return null
        if (!parent.toPath().startsWith(root.toPath())) return null
        val rel = root.toPath().relativize(parent.toPath())
        if (rel.nameCount == 0) return null

        var parentFolder: Folder? = null
        for (i in 0 until rel.nameCount) {
            val name = sanitizeFolderSegment(rel.getName(i).toString())
            val siblings = folderRepository.findByParentId(parentFolder?.id)
            val found = siblings.firstOrNull { it.name == name }
            val folder = found ?: run {
                val created = Folder(name = name, parent = parentFolder, createdBy = null)
                val saved = folderRepository.save(created)
                wikiFileService.ensureFolderDirectory(saved)
                saved
            }
            parentFolder = folder
        }
        return parentFolder
    }

    /**
     * Avoid one giant `findAll()` query: read pages in batches for large wikis.
     */
    private fun loadExistingBySlugForFullSync(): MutableMap<String, Page> {
        val bySlug = linkedMapOf<String, Page>()
        var pageIndex = 0
        while (true) {
            val batch = pageRepository.findAll(PageRequest.of(pageIndex, FULL_SYNC_PAGE_BATCH_SIZE))
            batch.content.forEach { page -> bySlug.putIfAbsent(page.slug, page) }
            if (!batch.hasNext()) break
            pageIndex++
        }
        return bySlug
    }

    private fun elapsedMs(startedAtNanos: Long): Long {
        return (System.nanoTime() - startedAtNanos) / 1_000_000
    }

    /**
     * Slug с диска, который sync не берёт в работу: содержит `?` или U+FFFD (битая кодировка имени) либо
     * пустой — файл ровно «.md» (`nameWithoutExtension` = ""), для которого курсор job «files:» не парсится.
     */
    private fun isSuspiciousFilesystemSlug(slug: String): Boolean {
        return slug.isEmpty() || slug.contains('?') || slug.contains(REPLACEMENT_CHAR)
    }

    /**
     * Обход `.md` файлов через NIO `Files.walk`. В отличие от `File.walkTopDown()`, который
     * на некоторых JVM/образах давал пустой результат для директорий с не-ASCII именами
     * (например, кириллическими), NIO корректно использует `sun.jnu.encoding=UTF-8`
     * и видит такие папки. Падение на какой-либо подпапке не останавливает обход.
     */
    private fun collectMarkdownFiles(contentDir: File): List<File> {
        val root: Path = contentDir.toPath()
        val trashRoot = wikiFileService.trashDir().toPath().toAbsolutePath().normalize()
        val result = mutableListOf<File>()
        try {
            Files.walk(root).use { stream ->
                stream.forEach { path ->
                    try {
                        // Корзина (.trash) — не контент: soft-deleted страницы не воскрешаем.
                        if (path.toAbsolutePath().normalize().startsWith(trashRoot)) return@forEach
                        if (wikiFileService.isPkmPath(path.toFile())) return@forEach
                        if (Files.isRegularFile(path) && path.fileName?.toString()?.endsWith(".md") == true) {
                            result.add(path.toFile())
                        }
                    } catch (e: Exception) {
                        log.warn("Sync: skip path '{}' due to error: {}", path, e.message)
                    }
                }
            }
        } catch (e: Exception) {
            log.error("Sync: Files.walk failed on {}: {}", contentDir.absolutePath, e.message, e)
        }
        return result
    }
}
