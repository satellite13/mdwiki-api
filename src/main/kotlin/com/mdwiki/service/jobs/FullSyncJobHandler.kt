package com.mdwiki.service.jobs

import com.fasterxml.jackson.databind.ObjectMapper
import com.mdwiki.model.JobType
import com.mdwiki.repository.PageRepository
import com.mdwiki.service.SyncService
import com.mdwiki.service.usecase.WikiSyncEngine
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component

/**
 * Обработчик [JobType.FULL_SYNC] (Этап 6a): disk↔DB sync как durable-задача — та же семантика,
 * что у монолитного [SyncService.fullSync] (скан `.md` → upsert каждого файла → hard-delete
 * страниц без файла → вложения с диска → `tree-updated`), но по элементам, а не одной транзакцией.
 *
 * Элементы итерации — файлы контента (slug → файл, порядок по slug) и орфаны (активные страницы без
 * файла, порядок по slug); финализация (теги + вложения) — один завершающий шаг.
 * `total = files + orphans + 1` фиксируется до цикла.
 *
 * Контракт (по образцу [ReindexAllJobHandler]):
 * - `run` исполняется ВНЕ транзакции; каждый элемент — шаг [SyncService] со своим `wikiSyncLock`,
 *   advisory-локом и короткой tx. Шаги — единственная точка, где job берёт `wikiSyncLock`, и только
 *   на время одного элемента: watcher и `POST /api/sync` не замирают на весь sync, а значит между
 *   элементами могут применить свои изменения — поэтому шаги читают страницу свежей из БД и перед
 *   удалением перепроверяют файл на диске;
 * - кооперативная отмена между элементами: применённые элементы остаются (sync идемпотентен и
 *   resumable), при отмене `tree-updated` публикуется, если в этой попытке что-то изменилось;
 * - resumable: курсор `<phase>:<slug>` (`files:<slug>` | `removals:<slug>`) — последний обработанный
 *   slug фазы. После recovery попытка продолжает с него: скан диска и орфаны пересчитываются, slug до
 *   курсора не обрабатываются (файл, появившийся там после прошлой попытки, подхватит watcher или
 *   следующий sync);
 * - per-item errors: упавший файл/удаление не прерывает sync — `appendError(slug, message)`, failed++,
 *   continue (в монолитном fullSync такой файл откатывал бы весь sync); падение финализации — FAILED;
 * - прогресс и result attempt-скоупеды (как у REINDEX_ALL): описывают текущую попытку; result —
 *   надмножество `SyncService.SyncResult`: `{total, added, updated, removed, attachmentsAdded, failed}`;
 * - params: любой JSON-объект (неизвестные поля игнорируются, forward compatibility), не объект → FAILED.
 */
@Component
class FullSyncJobHandler(
    private val syncService: SyncService,
    private val wikiSyncEngine: WikiSyncEngine,
    private val pageRepository: PageRepository,
    private val mapper: ObjectMapper
) : JobHandler {

    override val type: JobType = JobType.FULL_SYNC

    private data class Cursor(val phase: Phase, val afterSlug: String?)

    private class Counters {
        var added = 0
        var updated = 0
        var removed = 0
        var failed = 0
        var done = 0

        val pagesChanged: Boolean get() = added > 0 || updated > 0 || removed > 0
    }

    override fun run(handle: JobHandle) {
        if (!handle.params.isObject) {
            throw IllegalArgumentException("Job params must be a JSON object")
        }

        // Скан диска и БД — только чтение, вне блокировок; total фиксируется до цикла
        val files = wikiSyncEngine.collectSyncFiles() ?: run {
            // Корень контента отсутствовал (только что создан): как монолитный fullSync — ничего
            // не делать и, в частности, не считать все страницы орфанами.
            handle.result = result(total = 0, Counters(), attachmentsAdded = 0)
            return
        }
        val orphans = pageRepository.findAllActiveSlugs().filter { it !in files }.sorted()
        val total = files.size + orphans.size + 1
        // Начальный heartbeat; false — воркер уже superseded: тихо выйти, finish сделает раннер
        if (!handle.progress(done = 0, total, currentItem = null)) return

        val counters = Counters()
        val cursor = parseCursor(handle.cursor)

        // Фаза 1: upsert файлов
        for ((slug, file) in phaseItems(Phase.FILES, files.toList(), cursor)) {
            if (handle.checkCancelled()) return cancelled(counters)
            if (file.isFile) {
                try {
                    when (syncService.syncFileStep(file)) {
                        WikiSyncEngine.UpsertOutcome.ADDED -> counters.added++
                        WikiSyncEngine.UpsertOutcome.UPDATED -> counters.updated++
                        WikiSyncEngine.UpsertOutcome.UNCHANGED -> {}
                    }
                } catch (e: Exception) {
                    counters.failed++
                    // message — из движка (файл/БД), пользовательского ввода в интерполяции нет
                    if (!handle.appendError(slug, e.message ?: e.javaClass.simpleName)) return
                }
            } else {
                log.info("Full sync job {}: file '{}' vanished after the scan; skipped", handle.jobId, slug)
            }
            if (!stepDone(handle, counters, total, slug, Phase.FILES)) return
        }

        // Фаза 2: hard-delete орфанов (страницы без файла)
        for ((slug, _) in phaseItems(Phase.REMOVALS, orphans.map { it to it }, cursor)) {
            if (handle.checkCancelled()) return cancelled(counters)
            try {
                if (syncService.removeMissingPageStep(slug)) counters.removed++
            } catch (e: Exception) {
                counters.failed++
                if (!handle.appendError(slug, e.message ?: e.javaClass.simpleName)) return
            }
            if (!stepDone(handle, counters, total, slug, Phase.REMOVALS)) return
        }

        // Фаза 3: финализация — осиротевшие теги, вложения с диска, tree-updated
        if (handle.checkCancelled()) return cancelled(counters)
        val attachmentsAdded = syncService.finalizeFullSyncStep(cleanupOrphanedTags = counters.removed > 0)
        counters.done++
        if (!handle.progress(counters.done, total, currentItem = FINALIZE_ITEM, failed = counters.failed)) return
        if (counters.pagesChanged || attachmentsAdded > 0) syncService.notifyFullSyncApplied()
        handle.result = result(total, counters, attachmentsAdded)
    }

    /** Элементы фазы с учётом курсора: пройденная фаза — пусто, не начатая — всё, текущая — после курсора. */
    private fun <T> phaseItems(phase: Phase, items: List<Pair<String, T>>, cursor: Cursor): List<Pair<String, T>> {
        if (cursor.phase > phase) return emptyList()
        if (cursor.phase < phase) return items
        val afterSlug = cursor.afterSlug ?: return items
        return items.dropWhile { it.first <= afterSlug }
    }

    private fun stepDone(handle: JobHandle, counters: Counters, total: Int, slug: String, phase: Phase): Boolean {
        counters.done++
        if (!handle.progress(counters.done, total, slug, failed = counters.failed)) return false
        return handle.updateCursor("${phase.name.lowercase()}$CURSOR_SEPARATOR$slug")
    }

    /** Отмена: применённые в попытке элементы остаются; tree-updated публикуем, если что-то изменилось. */
    private fun cancelled(counters: Counters) {
        if (counters.pagesChanged) syncService.notifyFullSyncApplied()
    }

    /** Курсор `<phase>:<slug>`; повреждённое значение падает FAILED без интерполяции значения. */
    private fun parseCursor(cursor: String?): Cursor {
        if (cursor.isNullOrBlank()) return Cursor(Phase.FILES, null)
        val separator = cursor.indexOf(CURSOR_SEPARATOR)
        val phase = if (separator > 0) Phase.entries.firstOrNull { it.name.lowercase() == cursor.substring(0, separator) } else null
        val slug = if (separator > 0) cursor.substring(separator + 1) else ""
        if (phase == null || slug.isEmpty()) {
            throw IllegalArgumentException("Stored job cursor is not '<phase>:<slug>'")
        }
        return Cursor(phase, slug)
    }

    /** Совместим с SyncService.SyncResult(added, updated, removed, attachmentsAdded) + total/failed. */
    private fun result(total: Int, counters: Counters, attachmentsAdded: Int) = mapper.createObjectNode()
        .put("total", total)
        .put("added", counters.added)
        .put("updated", counters.updated)
        .put("removed", counters.removed)
        .put("attachmentsAdded", attachmentsAdded)
        .put("failed", counters.failed)

    private companion object {
        const val CURSOR_SEPARATOR = ':'
        /** `currentItem` завершающего шага (вложения/теги) — как slug для файлов и орфанов. */
        const val FINALIZE_ITEM = "attachments"
        private val log = LoggerFactory.getLogger(FullSyncJobHandler::class.java)
    }

    private enum class Phase { FILES, REMOVALS }
}
