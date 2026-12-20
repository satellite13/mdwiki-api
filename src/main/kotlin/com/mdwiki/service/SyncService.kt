package com.mdwiki.service

import com.mdwiki.config.WikiProperties
import com.mdwiki.model.Folder
import com.mdwiki.rag.RagService
import com.mdwiki.repository.FolderRepository
import com.mdwiki.repository.PageRepository
import com.mdwiki.service.usecase.WikiSyncEngine
import org.slf4j.LoggerFactory
import jakarta.annotation.PreDestroy
import org.springframework.context.annotation.Lazy
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionTemplate
import java.io.File
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

@Service
class SyncService(
    private val pageRepository: PageRepository,
    private val folderRepository: FolderRepository,
    private val wikiProperties: WikiProperties,
    private val treeEventsService: TreeEventsService,
    @param:Lazy private val folderService: FolderService,
    private val wikiFileService: WikiFileService,
    private val wikiSyncEngine: WikiSyncEngine,
    private val ragService: RagService,
    private val attachmentService: AttachmentService,
    transactionManager: PlatformTransactionManager
) {
    private val log = LoggerFactory.getLogger(SyncService::class.java)
    private val transactionTemplate = TransactionTemplate(transactionManager)

    /** Serializes disk↔DB sync so the watcher and fullSync (or concurrent API calls) cannot interleave inserts. */
    private val wikiSyncLock = Any()

    /** Coalesces bursts of filesystem deletes (e.g. rm -rf) into one reconcile pass. */
    private val reconcileScheduler: ScheduledExecutorService =
        Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "wiki-disk-reconcile").apply { isDaemon = true }
        }
    private val reconcileScheduleLock = Any()
    private var reconcileFuture: ScheduledFuture<*>? = null

    data class SyncResult(val added: Int, val updated: Int, val removed: Int, val attachmentsAdded: Int = 0)

    data class ReindexResult(val total: Int, val reindexed: Int, val failed: Int)

    /**
     * Перегоняет все не-удалённые страницы через RAG-индексацию заново: удаляет старые чанки,
     * пересоздаёт их и эмбеддинги. Полезно после смены модели/размерности эмбеддингов или
     * после миграции, которая очистила `page_chunks`.
     *
     * Каждая страница индексируется в своей транзакции (через RagService.indexPage @Transactional),
     * поэтому падение на одной странице не откатит остальные.
     */
    fun reindexAll(): ReindexResult = synchronized(wikiSyncLock) {
        val pages = pageRepository.findAllByDeletedAtIsNull()
        var reindexed = 0
        var failed = 0
        log.info("Reindex: starting for {} pages", pages.size)
        for (page in pages) {
            try {
                ragService.indexPage(page)
                reindexed++
            } catch (e: Exception) {
                failed++
                log.error("Reindex: failed for page '{}': {}", page.slug, e.message)
            }
        }
        log.info("Reindex: done. total={}, reindexed={}, failed={}", pages.size, reindexed, failed)
        ReindexResult(total = pages.size, reindexed = reindexed, failed = failed)
    }

    @Transactional
    fun fullSync(): SyncResult = synchronized(wikiSyncLock) {
        MultiPageMutationLock.acquire(pageRepository)
        val result = wikiSyncEngine.fullSync()
        val attachmentsAdded = attachmentService.syncFromDisk().added
        val merged = SyncResult(result.added, result.updated, result.removed, attachmentsAdded)
        if (merged.added > 0 || merged.updated > 0 || merged.removed > 0 || merged.attachmentsAdded > 0) {
            folderService.invalidateCache()
            treeEventsService.publishTreeUpdated()
        }
        merged
    }

    // ---- Шаги full sync как durable job (FullSyncJobHandler): те же wikiSyncLock и advisory-лок,
    // но на один элемент, а не на весь sync — watcher не замирает на минуты, прогресс/отмена/resume
    // идут между элементами. Каждый шаг — своя короткая транзакция; вызывать вне внешней транзакции. ----

    /** Upsert одного `.md`-файла (фаза файлов full-sync job). */
    @Transactional
    fun syncFileStep(file: File): WikiSyncEngine.UpsertOutcome = synchronized(wikiSyncLock) {
        MultiPageMutationLock.acquire(pageRepository)
        wikiSyncEngine.syncSingleFile(file, logPrefix = "Sync job")
    }

    /**
     * Hard-delete страницы, чей файл исчез с диска (фаза удалений full-sync job).
     * Страница перечитывается по slug внутри транзакции шага. Дополнительно к guard'ам
     * [WikiSyncEngine.removeMissingPage] — guard watcher-пути ([removePage]): между сканом диска
     * и этим шагом файл мог вернуться на диск (watcher уже успел его применить) — тогда не удаляем.
     *
     * Проверки — от дешёвых к дорогой: шаг выполняется под `wikiSyncLock` + advisory-локом в tx на
     * КАЖДОГО орфана, а [WikiFileService.findMarkdownFileForSlug] — полный `Files.walk` корня контента,
     * т.е. O(K×N) на K орфанов. Поэтому walk — последним: сначала (1) отложенный after-commit markdown
     * write по slug/пути (строка в БД есть, файла ещё нет — [WikiSyncEngine.removeMissingPage] пропустил
     * бы удаление и после walk) и (2) `stat` собственного [com.mdwiki.model.Page.filePath] — файл вернулся на тот же путь;
     * walk — только если обе не сработали (файл мог вернуться по другому пути). Остаточное окно TOCTOU
     * (файл появился по другому пути после walk, но до delete) закрывает watcher: ENTRY_CREATE →
     * [syncSingleFile] upsert'нет страницу заново.
     */
    @Transactional
    fun removeMissingPageStep(slug: String): Boolean = synchronized(wikiSyncLock) {
        MultiPageMutationLock.acquire(pageRepository)
        val page = pageRepository.findBySlug(slug) ?: return false
        if (wikiFileService.hasPendingDiskWrite(slug) || wikiFileService.hasPendingDiskWritePath(page.filePath)) {
            log.info("Sync job: skip remove for '{}'; markdown write still pending", slug)
            return false
        }
        if (page.filePath?.let { File(it).isFile } == true) {
            log.info("Sync job: skip remove for '{}'; markdown file is back on its own path", slug)
            return false
        }
        if (wikiFileService.findMarkdownFileForSlug(slug) != null) {
            log.info("Sync job: skip remove for '{}'; markdown file is back on disk", slug)
            return false
        }
        wikiSyncEngine.removeMissingPage(page)
    }

    /** Финализация full-sync job: чистка осиротевших тегов + регистрация вложений с диска; возвращает их число. */
    @Transactional
    fun finalizeFullSyncStep(cleanupOrphanedTags: Boolean): Int = synchronized(wikiSyncLock) {
        MultiPageMutationLock.acquire(pageRepository)
        wikiSyncEngine.finalizeFullSync(cleanupOrphanedTags)
    }

    /** После full-sync job (успех или отмена): сброс кэша папок + SSE `tree-updated`, как у монолитного [fullSync]. */
    fun notifyFullSyncApplied() {
        folderService.invalidateCache()
        treeEventsService.publishTreeUpdated()
    }

    @Transactional
    fun syncSingleFile(file: File) = synchronized(wikiSyncLock) {
        wikiSyncEngine.syncSingleFile(file)
        folderService.invalidateCache()
        treeEventsService.publishTreeUpdated()
    }

    @Transactional
    fun removePage(slug: String) = synchronized(wikiSyncLock) {
        wikiSyncEngine.removePage(slug)
        folderService.invalidateCache()
        treeEventsService.publishTreeUpdated()
    }

    /**
     * Full disk↔DB reconcile: removes pages whose files disappeared, then removes folder rows
     * whose directories no longer exist under [WikiProperties.contentDir].
     * Used when the watcher sees non-.md deletes (typically removed directories).
     */
    @Transactional
    fun reconcileFromDisk(): SyncResult = synchronized(wikiSyncLock) {
        reconcileFromDiskBody()
    }

    fun scheduleReconcileFromDisk() {
        synchronized(reconcileScheduleLock) {
            reconcileFuture?.cancel(false)
            reconcileFuture = reconcileScheduler.schedule(
                {
                    transactionTemplate.execute {
                        synchronized(wikiSyncLock) {
                            reconcileFromDiskBody()
                        }
                        null
                    }
                },
                400,
                TimeUnit.MILLISECONDS
            )
        }
    }

    private fun reconcileFromDiskBody(): SyncResult {
        MultiPageMutationLock.acquire(pageRepository)
        val result = wikiSyncEngine.fullSync()
        val attachmentsAdded = attachmentService.syncFromDisk().added
        val merged = SyncResult(result.added, result.updated, result.removed, attachmentsAdded)
        val prunedFolders = pruneMissingFolders()
        if (merged.added > 0 || merged.updated > 0 || merged.removed > 0 || merged.attachmentsAdded > 0 || prunedFolders > 0) {
            folderService.invalidateCache()
            treeEventsService.publishTreeUpdated()
        }
        return merged
    }

    @PreDestroy
    fun shutdownReconcileScheduler() {
        reconcileScheduler.shutdown()
    }

    /**
     * Подрезает папки, чьих каталогов нет под ТЕКУЩИМ content dir (страницы отвязываются, строки
     * удаляются; сначала глубокие — FK `folders.parent_id` без cascade). Не наши — не трогаем:
     * owner-scoped папки (PKM: каталог `.pkm/<owner>/…`) и папки, в которых лежат страницы с файлом
     * вне текущего корня ([WikiFileService.isUnderContentRoot]) — это дерево другого контекста того же
     * Postgres'а, и «каталога нет под нашим корнем» о нём ничего не говорит (до скоупинга reconcile
     * подрезал его — вторая половина флейка PkmUserDeletionIntegrationTest). Skip распространяется на
     * всю цепочку предков: у родителя чужого subtree прямых страниц может не быть (P→C, страницы только
     * в C), и без пометки P удалился бы — при persistent C, ссылающемся на P, это
     * TransientPropertyValueException на flush и откат всего reconcile.
     */
    private fun pruneMissingFolders(): Int {
        val root = File(wikiProperties.contentDir).canonicalFile
        if (!root.exists()) return 0

        val allFolders = folderRepository.findAll()
        fun depth(f: Folder): Int {
            var d = 0
            var p: Folder? = f.parent
            while (p != null) {
                d++
                p = p.parent
            }
            return d
        }

        val missing = allFolders
            .filter { it.id != null && it.owner == null && !resolveFolderDirectoryOnDisk(it, root).exists() }
            .sortedByDescending { depth(it) }

        var pruned = 0
        val skipped = HashSet<UUID>()
        for (folder in missing) {
            if (folder.id in skipped) continue
            if (!resolveFolderDirectoryOnDisk(folder, root).exists()) {
                val pages = pageRepository.findByFolderId(folder.id!!)
                if (pages.any { !wikiFileService.isUnderContentRoot(it.filePath) }) {
                    log.info("Sync: skip prune folder '{}'; its pages live under another content dir", folder.name)
                    // Помечаем всю цепочку предков: parent без прямых страниц иначе удалился бы, пока
                    // persistent потомок ссылается на него (TransientPropertyValueException на flush).
                    var ancestor: Folder? = folder
                    while (ancestor != null) {
                        ancestor.id?.let(skipped::add)
                        ancestor = ancestor.parent
                    }
                    continue
                }
                for (p in pages) {
                    p.folder = null
                }
                if (pages.isNotEmpty()) {
                    pageRepository.saveAll(pages)
                }
                folderRepository.delete(folder)
                pruned++
            }
        }
        return pruned
    }

    private fun resolveFolderDirectoryOnDisk(folder: Folder, contentRoot: File): File {
        // Единая точка построения пути папки — WikiFileService (параметр contentRoot
        // оставлен в сигнатуре: корень контента всегда один и тот же).
        return wikiFileService.resolveFolderDirectory(folder)
    }
}
