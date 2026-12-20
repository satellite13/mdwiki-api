package com.mdwiki.controller

import com.mdwiki.service.SyncService
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

/**
 * Синхронные операции disk↔DB (ADMIN — правило `hasRole("ADMIN")` для `/api/sync` в SecurityConfig).
 *
 * [POST /api/sync] остаётся как есть (решение Этапа 6a): его вызывает фронтенд (AdminDiskSync) и он
 * даёт атомарный all-or-nothing sync в одной транзакции — для мелких вики это удобнее, а убирать его
 * не планируется, поэтому без @Deprecated. Для больших вики — durable-задача
 * `POST /api/jobs {"type": "FULL_SYNC"}` (или MCP `wiki_sync_full`): прогресс, отмена, resume;
 * она применяет изменения по элементам (не атомарно), см. [com.mdwiki.service.jobs.FullSyncJobHandler].
 */
@RestController
@RequestMapping("/api/sync")
class SyncController(private val syncService: SyncService) {

    @PostMapping
    fun sync(): SyncService.SyncResult = syncService.fullSync()

    @PostMapping("/reindex")
    fun reindex(): SyncService.ReindexResult = syncService.reindexAll()
}
