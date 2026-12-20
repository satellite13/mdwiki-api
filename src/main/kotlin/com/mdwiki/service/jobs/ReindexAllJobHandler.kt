package com.mdwiki.service.jobs

import com.fasterxml.jackson.databind.ObjectMapper
import com.mdwiki.model.JobType
import com.mdwiki.model.Page
import com.mdwiki.rag.RagService
import com.mdwiki.repository.PageRepository
import org.springframework.data.domain.PageRequest
import org.springframework.stereotype.Component
import java.util.UUID

/**
 * Обработчик [JobType.REINDEX_ALL] (Этап 3): перегоняет все не-удалённые страницы через
 * [RagService.indexPage] заново — курсорная итерация порциями вместо разовой загрузки списка
 * (по образцу [com.mdwiki.service.SyncService.reindexAll] по семантике результата).
 *
 * Контракт (ревью Этапа 3):
 * - `run` исполняется ВНЕ транзакции (guard раннера): каждая страница индексируется в своей
 *   короткой tx [RagService.indexPage], падение одной не откатывает остальные;
 * - все записи — через [JobHandle] с fencing-токеном attempt; отказ записи (`false`) означает,
 *   что воркер стал zombie: цикл завершается тихо (WARN-once в handle), finish делает раннер;
 * - кооперативная отмена: [JobHandle.checkCancelled] между страницами — CANCELLED с
 *   `{cancelledAt: {done, total}}` запишет раннер;
 * - resumable: курсор — UUID последней обработанной страницы (`jobs.last_cursor`, компактный
 *   формат ≤512 симв.); после recovery попытка продолжает с `id > cursor`, страницы до курсора
 *   не переиндексируются (updateCursor — после каждой атомарной порции = одной страницы);
 *   прогресс и result attempt-скоупеды: они описывают только текущую попытку (см. комментарий
 *   к result ниже);
 * - взаимоисключение «один RUNNING на type» даёт claimNext (advisory-лок): handler НЕ берёт
 *   `SyncService.wikiSyncLock` и не держит долгих advisory-локов — watcher диска не замирает
 *   на минуты reindex;
 * - params: валидный JSON известных полей; у REINDEX_ALL известных полей нет, принимается любой
 *   JSON-объект (битый JSON падает раньше — в [JobRunner] на readTree). Содержимое params,
 *   секреты и стектреки в исключения/ошибки не интерполируются: jobs.error и per_item_errors
 *   видны owner'у и попадают в логи.
 */
@Component
class ReindexAllJobHandler(
    private val ragService: RagService,
    private val pageRepository: PageRepository,
    private val mapper: ObjectMapper
) : JobHandler {

    override val type: JobType = JobType.REINDEX_ALL

    override fun run(handle: JobHandle) {
        if (!handle.params.isObject) {
            throw IllegalArgumentException("Job params must be a JSON object")
        }

        // total фиксируется до цикла count-запросом: прогресс «done/total» стабилен,
        // даже если страницы создаются/удаляются во время работы задачи
        val total = pageRepository.countByDeletedAtIsNull().toInt()
        // Начальный heartbeat; false — воркер уже superseded: тихо выйти, finish сделает раннер
        if (!handle.progress(done = 0, total, currentItem = null)) return

        var done = 0
        var failed = 0
        while (true) {
            val batch = fetchBatch(handle.cursor)
            if (batch.isEmpty()) break
            for (page in batch) {
                if (handle.checkCancelled()) return
                try {
                    ragService.indexPage(page)
                } catch (e: Exception) {
                    failed++
                    // message indexPage содержит только slug; fallback — имя класса без ввода
                    if (!handle.appendError(page.slug, e.message ?: e.javaClass.simpleName)) return
                }
                done++
                if (!handle.progress(done, total, page.slug, failed = failed)) return
                if (!handle.updateCursor(requireNotNull(page.id).toString())) return
            }
        }

        // Прогресс (done/failed выше) и этот result — attempt-скоупед: reindexed = проиндексировано
        // в ТЕКУЩЕЙ попытке, а не SyncService.ReindexResult за один прогон. После recovery попытка
        // стартует с курсора: страницы до него уже проиндексированы в прошлой попытке (их чанки
        // остались), поэтому полный итог за все попытки здесь не агрегируется — он виден только
        // сложением результатов попыток.
        // Формат совместим с SyncService.ReindexResult(total, reindexed, failed)
        handle.result = mapper.createObjectNode()
            .put("total", total)
            .put("reindexed", done - failed)
            .put("failed", failed)
    }

    /** Курсорный батч активных страниц: порядок id — порядок PostgreSQL, совпадает с сравнением `id > cursor`. */
    private fun fetchBatch(cursor: String?): List<Page> {
        val pageable = PageRequest.of(0, BATCH_SIZE)
        return if (cursor == null) {
            pageRepository.findAllByDeletedAtIsNullOrderById(pageable)
        } else {
            pageRepository.findAllByDeletedAtIsNullAndIdGreaterThanOrderById(parseCursor(cursor), pageable)
        }
    }

    /** Курсор — UUID последней обработанной страницы; повреждённое значение падает FAILED без интерполяции значения. */
    private fun parseCursor(cursor: String): UUID =
        try {
            UUID.fromString(cursor)
        } catch (_: IllegalArgumentException) {
            throw IllegalArgumentException("Stored job cursor is not a UUID")
        }

    private companion object {
        /** Порция курсорной итерации (LIMIT 500 в SQL через Pageable). */
        const val BATCH_SIZE = 500
    }
}
