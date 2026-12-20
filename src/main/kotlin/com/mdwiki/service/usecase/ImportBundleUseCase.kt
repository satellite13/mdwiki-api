package com.mdwiki.service.usecase

import com.fasterxml.jackson.databind.ObjectMapper
import com.mdwiki.config.WikiProperties
import com.mdwiki.dto.BundleImportResponse
import com.mdwiki.dto.BundleManifest
import com.mdwiki.dto.CreateFolderRequest
import com.mdwiki.dto.CreatePageRequest
import com.mdwiki.error.ConflictException
import com.mdwiki.repository.FolderRepository
import com.mdwiki.repository.PageRepository
import com.mdwiki.service.AttachmentService
import com.mdwiki.service.FolderService
import com.mdwiki.service.MultiPageMutationLock
import com.mdwiki.service.WikilinkService
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Transactional
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.zip.ZipInputStream

/**
 * Импорт bundle (zip с `manifest.json`) как новое subtree под `targetFolderId` (или в корень вики):
 * папки, распределение slug'ов при коллизиях (`-2`), вложения, страницы с переписанными wikilink'ами
 * и URL вложений.
 *
 * Два способа исполнения на одних и тех же шагах:
 * - монолитный [execute] — одна транзакция с advisory-локом [MultiPageMutationLock] на весь импорт
 *   (REST `POST /api/bundles/import` для client-uploaded zip, MCP `wiki_bundle_import`): атомарный
 *   all-or-nothing, без прогресса/отмены. Остаётся для малых бандлов как есть — multipart нельзя сделать
 *   параметром durable-задачи (поток запроса исчезает), а атомарность для малого импорта — то, что нужно;
 * - durable-job [BundleImportJobHandler] — [unpack] → [prepareStep] (одна короткая tx: папки, slug'и,
 *   вложения; [BundleImportPlan] чекпоинтится) → [importPageStep] на каждую страницу (своя tx):
 *   прогресс, отмена, resume по плану, per-item errors — для больших бандлов и zip'ов на хосте api.
 */
@Component
class ImportBundleUseCase(
    private val objectMapper: ObjectMapper,
    private val folderService: FolderService,
    private val folderRepository: FolderRepository,
    private val pageRepository: PageRepository,
    private val createPageUseCase: CreatePageUseCase,
    private val attachmentService: AttachmentService,
    private val wikilinkService: WikilinkService,
    private val wikiProperties: WikiProperties
) {
    /** Исход шага одной страницы ([importPageStep]). */
    enum class PageImportOutcome { CREATED, ALREADY_IMPORTED, MISSING_FILE }

    @Transactional
    fun execute(
        zipStream: InputStream,
        targetFolderId: UUID?,
        username: String,
        declaredSizeBytes: Long? = null
    ): BundleImportResponse {
        val maxBytes = wikiProperties.bundle.maxSize.toBytes()
        requireDeclaredSize(declaredSizeBytes, maxBytes)
        MultiPageMutationLock.acquire(pageRepository)
        requireTargetFolder(targetFolderId)

        val workDir = Files.createTempDirectory("mdwiki-bundle-")
        try {
            val manifest = unpack(zipStream, workDir, declaredSizeBytes)
            val plan = prepare(workDir, manifest, targetFolderId, username)
            val errors = mutableListOf<String>()
            var createdPages = 0

            for (index in manifest.pages.indices) {
                try {
                    when (importPage(plan, index, manifest, workDir, targetFolderId, username)) {
                        PageImportOutcome.CREATED -> createdPages++
                        PageImportOutcome.ALREADY_IMPORTED -> {}
                        PageImportOutcome.MISSING_FILE -> errors += "Missing page file for slug '${manifest.pages[index].slug}'"
                    }
                } catch (e: Exception) {
                    errors += "Failed to import page '${manifest.pages[index].slug}': ${e.message}"
                }
            }

            return BundleImportResponse(
                createdPages = createdPages,
                createdFolders = plan.folders.size,
                remappedSlugs = plan.remappedSlugs(),
                attachments = plan.attachments.size,
                errors = errors
            )
        } finally {
            workDir.toFile().deleteRecursively()
        }
    }

    // ---- Шаги durable-job (BundleImportJobHandler): те же действия, что в монолите, но короткими tx ----

    /**
     * Распаковывает zip в [workDir] (папку создаёт и удаляет вызывающий) и читает/валидирует manifest.
     * Без транзакции и блокировок — только IO и парсинг; [declaredSizeBytes] свыше лимита падает до распаковки.
     */
    fun unpack(zipStream: InputStream, workDir: Path, declaredSizeBytes: Long? = null): BundleManifest {
        val maxBytes = wikiProperties.bundle.maxSize.toBytes()
        requireDeclaredSize(declaredSizeBytes, maxBytes)
        unpackZip(zipStream, workDir, maxBytes)
        val manifestFile = workDir.resolve("manifest.json")
        if (!Files.isRegularFile(manifestFile)) {
            throw IllegalArgumentException("Bundle is missing manifest.json")
        }
        val manifest = objectMapper.readValue(manifestFile.toFile(), BundleManifest::class.java)
        if (manifest.format != BundleManifest.FORMAT) {
            throw IllegalArgumentException("Unsupported bundle format: ${manifest.format}")
        }
        if (manifest.version != BundleManifest.VERSION) {
            throw IllegalArgumentException("Unsupported bundle version: ${manifest.version}")
        }
        return manifest
    }

    /**
     * Prepare для durable-job: папки subtree, распределение slug'ов, вложения — всё, кроме страниц.
     * Та же короткая tx с advisory-локом [MultiPageMutationLock], что у монолита (объём ограничен
     * `mdwiki.bundle.max-size`), атомарна: упала — в БД ничего не осталось, попытка начнёт с нуля.
     * [onPlan] вызывается внутри транзакции с готовым планом — handler чекпоинтит его в `jobs.params`
     * тем же коммитом, поэтому краш между данными prepare и чекпоинтом невозможен.
     */
    @Transactional
    fun prepareStep(
        workDir: Path,
        manifest: BundleManifest,
        targetFolderId: UUID?,
        username: String,
        onPlan: (BundleImportPlan) -> Unit
    ): BundleImportPlan {
        MultiPageMutationLock.acquire(pageRepository)
        requireTargetFolder(targetFolderId)
        val plan = prepare(workDir, manifest, targetFolderId, username)
        onPlan(plan)
        return plan
    }

    /**
     * Шаг одной страницы для durable-job: своя короткая tx (CreatePageUseCase пишет файл и индексирует
     * after-commit). Без advisory-лока: это одиночное создание страницы, как REST `POST /api/pages` —
     * watcher и sync не замирают. Идемпотентен на resume ([importPage]).
     */
    @Transactional
    fun importPageStep(
        plan: BundleImportPlan,
        index: Int,
        manifest: BundleManifest,
        workDir: Path,
        targetFolderId: UUID?,
        username: String
    ): PageImportOutcome = importPage(plan, index, manifest, workDir, targetFolderId, username)

    // ---- общие шаги (транзакция вызывающего) ----

    private fun requireDeclaredSize(declaredSizeBytes: Long?, maxBytes: Long) {
        if (declaredSizeBytes != null && declaredSizeBytes > maxBytes) {
            throw IllegalArgumentException("Bundle exceeds max size of ${wikiProperties.bundle.maxSize}")
        }
    }

    private fun requireTargetFolder(targetFolderId: UUID?) {
        if (targetFolderId != null && folderRepository.findById(targetFolderId).isEmpty) {
            throw IllegalArgumentException("Target folder not found: $targetFolderId")
        }
    }

    /** Prepare: папки subtree, распределение slug'ов, вложения — всё, что не зависит от страниц. */
    private fun prepare(workDir: Path, manifest: BundleManifest, targetFolderId: UUID?, username: String): BundleImportPlan {
        val folderIds = createFolders(manifest, targetFolderId, username)
        val slugMap = allocateSlugs(manifest.pages.map { it.slug })
        val storedNameMap = importAttachments(manifest, workDir, username)
        return BundleImportPlan(
            slugMap = slugMap,
            folders = folderIds.map { (path, id) -> BundleImportPlan.PlannedFolder(path, id) },
            attachments = storedNameMap
        )
    }

    /**
     * Импорт одной страницы manifest'а: читает файл, переписывает wikilink'и и URL вложений по плану,
     * создаёт страницу через [CreatePageUseCase]. Идемпотентен на resume: страница с целевым slug уже
     * существует с тем же содержимым (создана прошлой попыткой, курсор не успел записаться) →
     * [PageImportOutcome.ALREADY_IMPORTED] без ошибки и без дубля; с другим содержимым —
     * [ConflictException] как у обычного создания. Файла в zip нет → [PageImportOutcome.MISSING_FILE].
     */
    private fun importPage(
        plan: BundleImportPlan,
        index: Int,
        manifest: BundleManifest,
        workDir: Path,
        targetFolderId: UUID?,
        username: String
    ): PageImportOutcome {
        val page = manifest.pages[index]
        val sourceFile = safeResolve(workDir, page.file)
        if (!Files.isRegularFile(sourceFile)) {
            return PageImportOutcome.MISSING_FILE
        }
        var content = Files.readString(sourceFile)
        content = BundleContentRewriter.rewriteSlugs(content, plan.slugMap, wikilinkService)
        content = BundleContentRewriter.rewriteUploads(content, plan.attachments)
        val newSlug = plan.slugMap[page.slug] ?: page.slug
        val request = CreatePageRequest(
            slug = newSlug,
            title = page.title,
            contentMd = content,
            // страница без folderPath в bundle — прямо в targetFolderId (как у монолита)
            folderId = if (page.folderPath.isEmpty()) targetFolderId else plan.folderIdForPath(page.folderPath)
        )
        // Целевой slug после нормализации — как его вычислит CreatePageUseCase (пустой → slug из title)
        val actualSlug = wikilinkService.normalizePageSlug(request.slug)
            .ifBlank { wikilinkService.normalizePageSlug(request.title) }
        val existing = pageRepository.findBySlug(actualSlug)
        if (existing != null) {
            if (existing.contentMd == content) return PageImportOutcome.ALREADY_IMPORTED
            throw ConflictException("Page with slug '$actualSlug' already exists")
        }
        createPageUseCase.execute(request, username)
        return PageImportOutcome.CREATED
    }

    private fun createFolders(
        manifest: BundleManifest,
        targetFolderId: UUID?,
        username: String
    ): Map<List<String>, UUID> {
        val paths = linkedSetOf<List<String>>()
        for (folder in manifest.folders) {
            if (folder.path.isNotEmpty()) paths += folder.path
        }
        for (page in manifest.pages) {
            if (page.folderPath.isNotEmpty()) {
                for (i in 1..page.folderPath.size) {
                    paths += page.folderPath.take(i)
                }
            }
        }
        val ordered = paths.sortedWith(compareBy({ it.size }, { it.joinToString("/") }))
        val ids = mutableMapOf<List<String>, UUID>()
        for (path in ordered) {
            val parentId = if (path.size == 1) targetFolderId else ids[path.dropLast(1)]
            val desiredName = path.last()
            val name = uniqueFolderName(parentId, desiredName)
            val created = folderService.create(CreateFolderRequest(name = name, parentId = parentId), username)
            ids[path] = created.id
        }
        return ids
    }

    private fun uniqueFolderName(parentId: UUID?, desired: String): String {
        if (!folderRepository.existsByParentIdAndName(parentId, desired)) return desired
        var n = 2
        while (folderRepository.existsByParentIdAndName(parentId, "$desired ($n)")) {
            n++
        }
        return "$desired ($n)"
    }

    private fun allocateSlugs(bundleSlugs: List<String>): Map<String, String> {
        val taken = mutableSetOf<String>()
        val map = linkedMapOf<String, String>()
        for (slug in bundleSlugs) {
            var candidate = slug
            var n = 2
            while (candidate in taken || pageRepository.existsBySlug(candidate)) {
                candidate = "$slug-$n"
                n++
            }
            taken += candidate
            map[slug] = candidate
        }
        return map
    }

    private fun importAttachments(
        manifest: BundleManifest,
        workDir: Path,
        username: String
    ): Map<String, String> {
        val map = linkedMapOf<String, String>()
        for (attachment in manifest.attachments) {
            val source = safeResolve(workDir, attachment.file)
            if (!Files.isRegularFile(source)) {
                continue
            }
            val uploaded = attachmentService.uploadFromTrustedPath(
                filePath = source,
                username = username,
                pageId = null,
                originalName = attachment.originalName,
                contentType = attachment.contentType
            )
            map[attachment.storedName] = uploaded.storedName
        }
        return map
    }

    private fun unpackZip(zipStream: InputStream, destDir: Path, maxBytes: Long) {
        var written = 0L
        ZipInputStream(zipStream).use { zip ->
            var entry = zip.nextEntry
            while (entry != null) {
                if (!entry.isDirectory) {
                    val target = safeResolve(destDir, entry.name)
                    Files.createDirectories(target.parent)
                    Files.newOutputStream(target).use { out ->
                        val buffer = ByteArray(8192)
                        while (true) {
                            val n = zip.read(buffer)
                            if (n < 0) break
                            written += n
                            if (written > maxBytes) {
                                throw IllegalArgumentException("Bundle exceeds max size of ${wikiProperties.bundle.maxSize}")
                            }
                            out.write(buffer, 0, n)
                        }
                    }
                }
                zip.closeEntry()
                entry = zip.nextEntry
            }
        }
    }

    companion object {
        fun safeResolve(destDir: Path, entryName: String): Path {
            val normalizedName = entryName.replace('\\', '/').trimStart('/')
            if (normalizedName.isEmpty() || normalizedName.startsWith("/") || normalizedName.contains("..")) {
                throw IllegalArgumentException("Illegal zip entry path: $entryName")
            }
            val target = destDir.resolve(normalizedName).normalize()
            if (!target.startsWith(destDir)) {
                throw IllegalArgumentException("Illegal zip entry path: $entryName")
            }
            return target
        }
    }
}
