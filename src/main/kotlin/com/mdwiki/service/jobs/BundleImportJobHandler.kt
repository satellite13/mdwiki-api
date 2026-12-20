package com.mdwiki.service.jobs

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode
import com.mdwiki.config.JobsRunnerConfig
import com.mdwiki.dto.BundleManifest
import com.mdwiki.model.JobType
import com.mdwiki.service.BundleService
import com.mdwiki.service.usecase.BundleImportPlan
import com.mdwiki.service.usecase.ImportBundleUseCase
import com.mdwiki.service.usecase.ImportBundleUseCase.PageImportOutcome
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID

/**
 * Обработчик [JobType.BUNDLE_IMPORT] (Этап 6b): импорт bundle (zip на хосте api) как durable-задача —
 * та же семантика, что у монолитного [ImportBundleUseCase.execute] (новое subtree, `-2` при коллизиях
 * slug'ов, переписанные wikilink'и и URL вложений), но по страницам, а не одной транзакцией.
 *
 * params: `{"zipPath": "<путь на хосте api>", "targetFolderId": "<uuid>"?}`. Путь обязателен; файл —
 * обычный и внутри `mdwiki.attachments.allowed-import-dirs` (та же проверка, что у MCP
 * `wiki_bundle_import`, повторяется в каждой попытке). Неизвестные поля игнорируются (forward
 * compatibility). Страницы, папки и вложения создаются от имени владельца задачи (`jobs.owner_username`).
 *
 * Элементы итерации — шаг prepare (папки subtree + распределение slug'ов + вложения: одна короткая tx
 * с advisory-локом [com.mdwiki.service.MultiPageMutationLock], как у монолита) и страницы manifest'а
 * (порядок manifest'а, каждая — своя tx через CreatePageUseCase); `total = 1 + pages` фиксируется до
 * цикла. Курсор: `prepare` → `pages:<index>` (index — последняя обработанная страница).
 *
 * Resumable по плану ([BundleImportPlan]): распределение slug'ов и имена папок зависят от состояния БД
 * на момент prepare, поэтому план чекпоинтится в `jobs.params` ТЕМ ЖЕ коммитом, что и данные prepare
 * ([JobHandle.updateParams] внутри tx шага), и попытка после recovery продолжает по нему — страницы до
 * курсора не переобрабатываются, остальные получают те же slug'и и папки. План в params — и есть
 * признак «prepare закоммичен»: пустой курсор при наличии плана — окно между prepare-tx и
 * `updateCursor("prepare")` — продолжаем по плану, а не с нуля. Шаг страницы идемпотентен: страница с
 * целевым slug и тем же содержимым (создана прошлой попыткой, курсор не успел записаться) → `skipped`,
 * без дубля. Zip, не совпадающий с планом (sha-256 и/или набор slug'ов — файл подменили между попытками)
 * → FAILED. После terminal-перехода план снимается из params ([checkpointParamKeys]).
 *
 * Контракт (по образцу [FullSyncJobHandler]):
 * - кооперативная отмена между страницами: созданное остаётся (страницы, папки subtree, вложения);
 *   во время prepare отмены нет — шаг атомарный и короткий (объём ≤ `mdwiki.bundle.max-size`), а
 *   `requestCancel` на его время ждёт строку `jobs` (SELECT … FOR UPDATE против UPDATE чекпоинта);
 * - per-item errors: упавшая страница (нет файла в zip, конфликт slug'а, ошибка CreatePageUseCase) не
 *   прерывает импорт — `appendError(slug, message)`, failed++, continue; message — класс исключения +
 *   slug: message файловых исключений — абсолютный путь, а `per_item_errors` виден owner'у; полная
 *   причина — в WARN-логе. Падение unpack/prepare — FAILED без частичных данных (обе вне БД / атомарны);
 * - прогресс и result attempt-скоупеды (как у REINDEX_ALL/FULL_SYNC): counters описывают текущую попытку
 *   (prepare считается сделанным, если продолжаем по плану); result — надмножество
 *   `BundleImportResponse`: `{total, createdPages, createdFolders, remappedSlugs, attachments, skipped,
 *   failed, errors, errorsOmitted}`; `createdFolders`/`remappedSlugs`/`attachments` — факты импорта из
 *   плана (стабильны между попытками, а не счётчики), `errors` — строки этой попытки в формате монолита,
 *   не длиннее `per-item-errors-cap` (result каждой задачи отдаёт JobService.list()), скрытые — в
 *   `errorsOmitted`.
 */
@Component
class BundleImportJobHandler(
    private val useCase: ImportBundleUseCase,
    private val bundleService: BundleService,
    private val mapper: ObjectMapper,
    private val config: JobsRunnerConfig
) : JobHandler {

    override val type: JobType = JobType.BUNDLE_IMPORT

    /** План — чекпоинт попытки: после terminal-перехода resume невозможен, runner снимает его из params. */
    override val checkpointParamKeys: Set<String> = setOf(BundleImportPlan.PLAN_KEY)

    /** Отказ чекпоинта плана внутри tx prepare: воркер superseded — шаг откатывается целиком. */
    private class CheckpointRefused : RuntimeException()

    private class Counters {
        var created = 0
        var skipped = 0
        var failed = 0
        var done = 0
        val errors = mutableListOf<String>()
    }

    private sealed interface Cursor {
        data object Fresh : Cursor
        data object Prepared : Cursor
        data class Pages(val lastIndex: Int) : Cursor
    }

    override fun run(handle: JobHandle) {
        val params = handle.params
        if (!params.isObject) {
            throw IllegalArgumentException("Job params must be a JSON object")
        }
        val zipPath = bundleService.resolveHostBundlePath(Path.of(requiredParam(params, PARAM_ZIP_PATH)))
        val targetFolderId = optionalUuidParam(params, PARAM_TARGET_FOLDER_ID)

        val workDir = Files.createTempDirectory("mdwiki-bundle-job-")
        try {
            // Только IO и парсинг, вне tx: распаковка + manifest; размер проверяется до и в процессе
            val manifest = useCase.unpack(Files.newInputStream(zipPath), workDir, Files.size(zipPath))
            // Отпечаток zip'а: в план на prepare, сверка на resume (после unpack — размер уже проверен)
            val zipSha256 = BundleImportPlan.sha256Of(zipPath)
            val total = 1 + manifest.pages.size
            // Начальный heartbeat; false — воркер уже superseded: тихо выйти, finish сделает раннер
            if (!handle.progress(done = 0, total, currentItem = null)) return

            val counters = Counters()
            val cursor = parseCursor(handle.cursor, params)
            val plan = if (cursor == Cursor.Fresh) {
                prepare(handle, workDir, manifest, targetFolderId, total, counters, zipSha256) ?: return
            } else {
                // resume: prepare выполнен прошлой попыткой, план — в params; повторный prepare дал бы
                // другие папки/slug'и (коллизии с уже созданным) — поэтому никогда не пересчитываем
                if (cursor == Cursor.Prepared) counters.done = 1 // prepare закоммичен вместе с планом
                BundleImportPlan.fromParams(mapper, params)
                    ?: throw IllegalArgumentException("Stored job params have no import plan for a resumed attempt")
            }
            requirePlanMatches(plan, manifest, zipSha256)

            val from = (cursor as? Cursor.Pages)?.let { it.lastIndex + 1 } ?: 0
            for (index in from until manifest.pages.size) {
                if (handle.checkCancelled()) return
                val page = manifest.pages[index]
                try {
                    when (useCase.importPageStep(plan, index, manifest, workDir, targetFolderId, handle.ownerUsername)) {
                        PageImportOutcome.CREATED -> counters.created++
                        PageImportOutcome.ALREADY_IMPORTED -> counters.skipped++
                        PageImportOutcome.MISSING_FILE -> {
                            counters.failed++
                            if (!recordError(handle, counters, page.slug, "Missing page file for slug '${page.slug}'")) return
                        }
                    }
                } catch (e: Exception) {
                    counters.failed++
                    if (!recordError(handle, counters, page.slug, itemError(handle, page.slug, e))) return
                }
                counters.done++
                if (!handle.progress(counters.done, total, page.slug, failed = counters.failed)) return
                if (!handle.updateCursor("$PAGES_CURSOR_PREFIX$index")) return
            }
            handle.result = result(total, plan, counters)
        } finally {
            workDir.toFile().deleteRecursively()
        }
    }

    /**
     * Prepare + чекпоинт плана одним коммитом (папки/вложения и `jobs.params.plan` либо есть оба, либо
     * ничего), затем прогресс и курсор `prepare`. `null` — воркер superseded: продолжать нельзя.
     * [zipSha256] — в план: на resume сверяется с текущим файлом.
     */
    private fun prepare(
        handle: JobHandle,
        workDir: Path,
        manifest: BundleManifest,
        targetFolderId: UUID?,
        total: Int,
        counters: Counters,
        zipSha256: String
    ): BundleImportPlan? {
        // prepareStep возвращает план без отпечатка (тот же инстанс, что пришёл в onPlan): план с
        // zipSha256 собирается один раз в колбэке и переиспользуется как результат шага.
        lateinit var fingerprinted: BundleImportPlan
        val plan = try {
            useCase.prepareStep(workDir, manifest, targetFolderId, handle.ownerUsername) { prepared ->
                fingerprinted = prepared.copy(zipSha256 = zipSha256)
                if (!handle.updateParams(withPlan(handle.params, fingerprinted))) throw CheckpointRefused()
            }
            fingerprinted
        } catch (_: CheckpointRefused) {
            log.info("Bundle import job {}: plan checkpoint refused — worker is stale, prepare rolled back", handle.jobId)
            return null
        }
        counters.done = 1
        log.info(
            "Bundle import job {}: prepared {} folders, {} attachments for {} pages",
            handle.jobId, plan.folders.size, plan.attachments.size, manifest.pages.size
        )
        if (!handle.progress(counters.done, total, PREPARE_ITEM, failed = 0)) return null
        if (!handle.updateCursor(PREPARE_CURSOR)) return null
        return plan
    }

    private fun withPlan(params: JsonNode, plan: BundleImportPlan): ObjectNode =
        params.deepCopy<ObjectNode>().set(BundleImportPlan.PLAN_KEY, plan.toJson(mapper))

    /**
     * Zip должен соответствовать плану: тот же sha-256 (тот же набор slug'ов, но другое содержимое — файл
     * подменили между попытками; план без отпечатка — сверить нельзя) и тот же набор slug'ов страниц.
     */
    private fun requirePlanMatches(plan: BundleImportPlan, manifest: BundleManifest, zipSha256: String) {
        if (plan.zipSha256 != zipSha256 || plan.slugMap.keys != manifest.pages.map { it.slug }.toSet()) {
            throw IllegalArgumentException("Bundle does not match the stored import plan (zip changed since the import started)")
        }
    }

    /** Per-item сообщение без путей и ввода — только класс исключения + slug (контракт REINDEX_ALL/FULL_SYNC). */
    private fun itemError(handle: JobHandle, slug: String, e: Exception): String {
        log.warn("Bundle import job {}: page '{}' failed: {}", handle.jobId, slug, e.toString(), e)
        return "Failed to import page '$slug': ${e.javaClass.simpleName}"
    }

    /** Строка ошибки как у монолита — в result этой попытки; `false` = per-item запись отклонена. */
    private fun recordError(handle: JobHandle, counters: Counters, slug: String, message: String): Boolean {
        counters.errors += message
        return handle.appendError(slug, message)
    }

    /**
     * Надмножество BundleImportResponse(createdPages, createdFolders, remappedSlugs, attachments, errors):
     * `createdFolders`/`attachments`/`remappedSlugs` — факты импорта из плана (стабильны между попытками);
     * `errors` — как `per_item_errors`, не длиннее [JobsRunnerConfig.perItemErrorsCap] (result каждой
     * задачи отдаёт JobService.list()), скрытые — в `errorsOmitted`.
     */
    private fun result(total: Int, plan: BundleImportPlan, counters: Counters): ObjectNode =
        mapper.createObjectNode()
            .put("total", total)
            .put("createdPages", counters.created)
            .put("createdFolders", plan.folders.size)
            .put("attachments", plan.attachments.size)
            .put("skipped", counters.skipped)
            .put("failed", counters.failed)
            .put("errorsOmitted", (counters.errors.size - config.perItemErrorsCap).coerceAtLeast(0))
            .apply {
                putArray("remappedSlugs").apply {
                    plan.remappedSlugs().forEach { add(mapper.createObjectNode().put("from", it.from).put("to", it.to)) }
                }
                putArray("errors").apply { counters.errors.take(config.perItemErrorsCap).forEach { add(it) } }
            }

    private fun requiredParam(params: JsonNode, name: String): String {
        val node = params.get(name)
        if (node == null || !node.isTextual || node.asText().isBlank()) {
            throw IllegalArgumentException("Job param '$name' must be a non-blank string")
        }
        return node.asText()
    }

    private fun optionalUuidParam(params: JsonNode, name: String): UUID? {
        val node = params.get(name) ?: return null
        if (node.isNull) return null
        if (!node.isTextual) throw IllegalArgumentException("Job param '$name' must be a UUID string")
        return try {
            UUID.fromString(node.asText())
        } catch (_: IllegalArgumentException) {
            throw IllegalArgumentException("Job param '$name' is not a UUID")
        }
    }

    /**
     * Курсор `prepare` | `pages:<index>`. Пустой курсор — `Fresh` только если плана в params нет: план
     * чекпоинтится ТЕМ ЖЕ коммитом, что данные prepare, поэтому «план есть, курсор пуст» — окно между
     * prepare-tx и `updateCursor("prepare")` (kill/краш) → `Prepared`; повторный prepare в этом окне дал бы
     * «Book (2)» и вторые копии вложений. Повреждённое значение падает FAILED без интерполяции значения.
     */
    private fun parseCursor(cursor: String?, params: JsonNode): Cursor {
        if (cursor.isNullOrBlank()) {
            return if (params.has(BundleImportPlan.PLAN_KEY)) Cursor.Prepared else Cursor.Fresh
        }
        if (cursor == PREPARE_CURSOR) return Cursor.Prepared
        val index = cursor.takeIf { it.startsWith(PAGES_CURSOR_PREFIX) }?.removePrefix(PAGES_CURSOR_PREFIX)?.toIntOrNull()
        if (index == null || index < 0) {
            throw IllegalArgumentException("Stored job cursor is not 'prepare' or 'pages:<index>'")
        }
        return Cursor.Pages(index)
    }

    private companion object {
        const val PARAM_ZIP_PATH = "zipPath"
        const val PARAM_TARGET_FOLDER_ID = "targetFolderId"
        const val PREPARE_CURSOR = "prepare"
        const val PAGES_CURSOR_PREFIX = "pages:"
        /** `currentItem` шага prepare — как slug для страниц. */
        const val PREPARE_ITEM = "prepare"
        private val log = LoggerFactory.getLogger(BundleImportJobHandler::class.java)
    }
}
