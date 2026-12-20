# Асинхронные resumable-операции (jobs) — Implementation Plan

> **For Hermes:** Использовать subagent-driven-development: реализация по этапам субагентом, двухступенчатый ревью (spec → quality) после каждого этапа.

**Goal:** Долгие операции (reindex, fullSync, bundle import, …) выполняются как фоновые jobs с API статуса/прогресса/отмены, resumable после рестарта pod'а, с SSE-прогрессом и MCP-тулами статуса.

**Architecture:** Новая durable-таблица `jobs` + generic `JobRunner` (worker pool, claim `FOR UPDATE SKIP LOCKED`, lease/heartbeat, кооперативная отмена, startup-recovery) по образцу проверенного `page_index_queue`/`DeferredPageIndexer`. Обработчики — Spring-бины `JobHandler` по типу job. Первый тип — `REINDEX_ALL` (главная боль: минуты работы, держит JVM-монитор `wikiSyncLock`, нет прогресса/отмены/resume). Остальные операции (fullSync, bundle import, …) — следующие итерации после обкатки механизма.

**Tech Stack:** Kotlin 2.3, Spring Boot 4.0.5, Java 25, JPA + JdbcTemplate (по образцу `PageIndexQueueRepository`), Liquibase (следующий номер — `015`), Postgres+pgvector, SSE через `TreeEventsService`, MCP (spring-ai, type=SYNC).

**Scope v1 (этот план):** инфраструктура jobs + `REINDEX_ALL` как первый job-тип + REST `/api/jobs` + SSE `job-progress` + MCP `wiki_job_status`/`wiki_job_wait`/`wiki_reindex_all`. Старые синхронные эндпоинты НЕ ломаем (обратная совместимость; их перевод на jobs — итерация 2 вместе с фронтендом).

**Вне scope v1:** перевод fullSync/bundle import/md import/folder ops на jobs; retention-очистка истории; фронтенд; release/deploy.

---

## Ключевые решения (зафиксированы)

1. **Именование:** `/api/jobs`, классы `Job*`. `/api/tasks` и `Task*` ЗАНЯТЫ PKM-чекбоксами (TaskController = OpenTaskService) — не пересекаться.
2. **Хранение:** таблица `jobs` (не переиспользуем `page_index_queue` — там ключ page_id и строка удаляется при успехе, нет owner/прогресса).
3. **Статусы:** `QUEUED → RUNNING → SUCCEEDED | FAILED | CANCELLED`; cancel кооперативный через `cancel_requested` (проверка в цикле обработчика).
4. **Resumable:** у job есть `last_cursor` (text) — обработчик продолжает с курсора; recovery при старте: `RUNNING` с истёкшим `lease_until` → возврат в `QUEUED` БЕЗ инкремента attempt (его растит только claimNext); если attempt уже > maxAttempts при recovery — сразу FAILED (`exceeded max attempts`).
5. **Конкурентность:** взаимоисключение по типу job (в claim: не брать job, если такой же type в RUNNING); НЕ держать `SyncService.wikiSyncLock` на весь reindex (это и есть улучшение: watcher/fullSync больше не замирают на минуты). RAG-индексация страницы — в собственной транзакции `RagService.indexPage` (как сейчас).
6. **RBAC:** зеркалим существующие роли `SyncController` (проверить `@PreAuthorize` у `POST /api/sync/reindex`; ожидаемо ADMIN). Чтение jobs: owner или ADMIN.
7. **Лимиты:** конфиг `mdwiki.jobs.*`: runner-threads=2, poll-interval-ms=500, lease-seconds=120, max-attempts=3, per-item-errors-cap=50.

## Существующие референсы (читать перед правками)

- `src/main/kotlin/com/mdwiki/service/DeferredPageIndexer.kt` — lifecycle воркера, claim/lease/backoff, `processDueNow()/awaitIdle()` для тестов.
- `src/main/kotlin/com/mdwiki/repository/PageIndexQueueRepository.kt` — JdbcTemplate, `claimDue FOR UPDATE SKIP LOCKED`.
- `src/main/resources/db/changelog/010-page-index-queue.yaml` — формат changelog (сырой sql + rollback, changeSet id = имя файла, author `mdwiki`).
- `src/main/kotlin/com/mdwiki/service/TreeEventsService.kt` — SSE broadcast.
- `src/main/kotlin/com/mdwiki/mcp/WikiBundleImportTool.kt` — образец MCP-тула; `McpSupport.currentUsername()`.
- `src/main/kotlin/com/mdwiki/rag/RagService.kt:53` — `indexPage(page)` @Transactional per page.
- `src/main/kotlin/com/mdwiki/service/SyncService.kt:61` — текущий синхронный `reindexAll()` (референс семантики результата `ReindexResult(total, reindexed, failed)`).
- Тесты: `src/test/kotlin/com/mdwiki/integration/PageIndexQueueIntegrationTest.kt`, `controller/TaskControllerTest.kt` (MockMvc-стиль), `controller/EventsControllerTest.kt`.
- Тестовая БД: `docker compose up -d` (Postgres :54328), затем `./gradlew test`; одноразовая БД: `DB_URL=jdbc:postgresql://localhost:54328/mdwiki_test_pkm ./gradlew test`.

---

### Этап 1 — Схема, сущность, сервис задач

**Files:**
- Create: `src/main/resources/db/changelog/015-jobs.yaml` (+ include в `db.changelog-master.yaml` после 014)
- Create: `src/main/kotlin/com/mdwiki/model/Job.kt`, `src/main/kotlin/com/mdwiki/model/JobType.kt`, `src/main/kotlin/com/mdwiki/model/JobStatus.kt`
- Create: `src/main/kotlin/com/mdwiki/repository/JobRepository.kt` (Spring Data JPA: findById, findAllByOwnerUsernameOrRoleAdmin-логика в сервисе, findByStatusIn, …)
- Create: `src/main/kotlin/com/mdwiki/repository/JobClaimRepository.kt` (JdbcTemplate: claimNext SKIP LOCKED, renewLease, requeueExpired, markCancelRequested, …)
- Create: `src/main/kotlin/com/mdwiki/service/JobService.kt`
- Create: `src/main/kotlin/com/mdwiki/dto/JobDtos.kt` (JobResponse, JobProgress)
- Create: `src/test/kotlin/com/mdwiki/integration/JobsSchemaIntegrationTest.kt`, `src/test/kotlin/com/mdwiki/service/JobServiceTest.kt`

**DDL (015-jobs.yaml):**

```sql
CREATE TABLE jobs (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  type varchar(64) NOT NULL,
  status varchar(32) NOT NULL DEFAULT 'QUEUED',
  owner_username varchar(255) NOT NULL,
  params jsonb NOT NULL DEFAULT '{}'::jsonb,
  progress_total integer NOT NULL DEFAULT 0,
  progress_done integer NOT NULL DEFAULT 0,
  progress_failed integer NOT NULL DEFAULT 0,
  current_item varchar(512),
  last_cursor text,
  result jsonb,
  per_item_errors jsonb NOT NULL DEFAULT '[]'::jsonb,
  error text,
  attempt integer NOT NULL DEFAULT 0,
  cancel_requested boolean NOT NULL DEFAULT false,
  lease_until timestamptz,
  created_at timestamptz NOT NULL DEFAULT now(),
  started_at timestamptz,
  finished_at timestamptz
);
CREATE INDEX idx_jobs_claim ON jobs (status, lease_until);
CREATE INDEX idx_jobs_type_status ON jobs (type, status);
CREATE INDEX idx_jobs_owner_created ON jobs (owner_username, created_at DESC);
```

Rollback: `DROP TABLE jobs;`. `JobType` v1 = `REINDEX_ALL` (enum расширяемый). `JobStatus`: QUEUED, RUNNING, SUCCEEDED, FAILED, CANCELLED.

**JobService API (сигнатуры):**
- `create(type: JobType, params: JsonNode/Map<String,Any?>, username: String): Job`
- `get(id: UUID, requester: String, isAdmin: Boolean): JobResponse` (owner или ADMIN, иначе 404-семантика)
- `list(requester: String, isAdmin: Boolean, status: JobStatus?, limit: Int = 50): List<JobResponse>`
- `requestCancel(id: UUID, requester: String, isAdmin: Boolean)` — только owner/ADMIN; только QUEUED/RUNNING; ставит `cancel_requested=true` (для QUEUED можно сразу CANCELLED).
- Внутреннее (для раннера/хендлеров): `markRunning`, `reportProgress(jobId, done, total, currentItem)`, `appendPerItemError(jobId, item, message)` (cap 50), `finish(id, status, result?, error?)`, `updateCursor(id, cursor)`.

**Проверки этапа 1:**
1. `./gradlew test --tests "*JobsSchemaIntegrationTest*"` — таблица создана, liquibase применён (@TestConfiguration/глобальный контекст как в других @SpringBootTest).
2. `./gradlew test --tests "*JobServiceTest*"` — create/get/list/cancel: owner-фильтр, ADMIN видит всё, cancel для чужого → исключение, cancel для finished → исключение.
3. `./gradlew test` — вся сюита зелёная (36 @SpringBootTest против :54328).
4. Commit: `feat(jobs): job schema, entity and service (015)`.

### Этап 2 — JobRunner: пул, claim, lease, cancel, recovery

**Files:**
- Create: `src/main/kotlin/com/mdwiki/service/jobs/JobRunner.kt`
- Create: `src/main/kotlin/com/mdwiki/service/jobs/JobHandler.kt` (SPI: `val type: JobType`, `fun run(handle: JobHandle)`)
- Create: `src/main/kotlin/com/mdwiki/service/jobs/JobHandle.kt` (обёртка над job: `progress(done,total,current)`, `checkCancelled(): Boolean`, `cursor: String?`, `updateCursor(...)`, `appendError(item, message)`)
- Create: `src/main/kotlin/com/mdwiki/config/JobsRunnerConfig.kt` (@ConfigurationProperties `mdwiki.jobs.*`: runner-threads, poll-interval-ms, lease-seconds, max-attempts, per-item-errors-cap)
- Modify: `src/main/kotlin/com/mdwiki/MdwikiApplication.kt` — БЕЗ @EnableAsync; runner стартует на ApplicationReadyEvent (по образцу DeferredPageIndexer.start()), @PreDestroy shutdown с checkpoint'ом (RUNNING → lease не продлевается, статус возвращается в QUEUED корректным recovery'ем).
- Create: `src/test/kotlin/com/mdwiki/service/jobs/JobRunnerIntegrationTest.kt`

**Семантика claim (JobClaimRepository.claimNext):**
```sql
UPDATE jobs SET status='RUNNING', started_at=now(), attempt=attempt+1,
       lease_until=now() + make_interval(secs => :leaseSeconds)
WHERE id = (
  SELECT id FROM jobs j
  WHERE (j.status='QUEUED' OR (j.status='RUNNING' AND j.lease_until < now()))
    AND j.attempt <= :maxAttempts
    AND NOT EXISTS (SELECT 1 FROM jobs r WHERE r.type=j.type AND r.status='RUNNING' AND r.id <> j.id)
  ORDER BY created_at
  FOR UPDATE SKIP LOCKED LIMIT 1)
RETURNING *;
```
(Взаимоисключение по type через NOT EXISTS.)

**Поведение раннера:**
- Поток(и) `jobs-runner` пулят `claimNext` каждые `poll-interval-ms`; на каждый claimed job — handler из контекста по type (нет handler'а → job FAILED с ошибкой «no handler»).
- `JobHandle.checkCancelled()` читает `cancel_requested` из БД (каждый вызов — SELECT, дёшево на фоне минутных операций); при true handler завершает цикл → статус `CANCELLED` (result: `{cancelledAt: done/total}`).
- Lease продлевается при каждом `reportProgress`/`updateCursor` (heartbeat).
- Recovery на старте приложения (ApplicationReadyEvent): `requeueExpired()` — RUNNING с lease_until < now → `cancel_requested=true` → сразу CANCELLED (не заново в работу); attempt > maxAttempts → сразу FAILED (`error='exceeded max attempts'`); остальные → QUEUED БЕЗ инкремента attempt (его растит только claimNext).
- Ошибка handler'а: FAILED, error=stacktrace-message, per_item_errors сохранены; retry НЕ автоматический (в отличие от page_index_queue — массовые операции требуют ручного перезапуска; auto-retry=YAGNI).

**Проверки этапа 2 (integration, по образцу PageIndexQueueIntegrationTest):**
1. Lifecycle: создать job с test-handler'ом (счётчик шагов, прогресс) → runner подхватил → SUCCEEDED, progress записан.
2. Cancel: handler в цикле проверяет checkCancelled → статус CANCELLED, progress частичный.
3. Crash-resume: вручную поставить RUNNING с lease_until в прошлом → recovery вернул в QUEUED → повторный прогон завершил.
4. Взаимоисключение: два job одного type — второй не стартует, пока первый RUNNING.
5. `./gradlew test` целиком зелёная. Commit: `feat(jobs): runner with claim, lease, cancel and recovery`.

### Этап 3 — REINDEX_ALL handler + REST /api/jobs

**Files:**
- Create: `src/main/kotlin/com/mdwiki/service/jobs/ReindexAllJobHandler.kt`
- Create: `src/main/kotlin/com/mdwiki/controller/JobController.kt`
- Modify: `src/main/kotlin/com/mdwiki/rag/RagService.kt` — ТОЛЬКО если нужен публичный счётчик постраничного результата; иначе не трогать (indexPage возвращает то, что возвращает — использовать как есть).
- Create: `src/test/kotlin/com/mdwiki/service/jobs/ReindexAllJobHandlerIntegrationTest.kt`, `src/test/kotlin/com/mdwiki/controller/JobControllerTest.kt`

**ReindexAllJobHandler:**
- Курсорная итерация: `SELECT id, slug FROM pages WHERE deleted_at IS NULL AND id > :cursor ORDER BY id LIMIT 500` (новый метод в PageRepository или JdbcTemplate в handler'е — по конвенциям репо).
- На каждую страницу: `ragService.indexPage(page)` (своя транзакция), `progress(done, total, slug)`, `updateCursor(id)`, `checkCancelled()` на каждой итерации.
- `total` фиксируется на первом батче (или точным count-запросом до цикла).
- Ошибки страницы: `appendError(slug, message)`, progress_failed++, continue (как в текущем reindexAll).
- НЕ брать `SyncService.wikiSyncLock` и НЕ держать долгих advisory-локов (взаимоисключение по type даёт claim).
- Результат в `result`: `{"total": N, "reindexed": N-failed, "failed": M}` — совместим с `ReindexResult`.

**JobController (`@RequestMapping("/api/jobs")`):**
- `POST /api/jobs` body `{type: "REINDEX_ALL", params: {...}}` → `202 Accepted`, body `JobResponse`, header `Location: /api/jobs/{id}`. RBAC: зеркалить `SyncController` (проверить `@PreAuthorize` у `POST /api/sync/reindex`, ожидаемо ADMIN; если там иначе — как там).
- `GET /api/jobs?status=&limit=` → список (owner или ADMIN все).
- `GET /api/jobs/{id}` → JobResponse с progress.
- `POST /api/jobs/{id}/cancel` → 202; для QUEUED — немедленный CANCELLED.
- Ошибки: 404 (чужой/несуществующий), 409 (cancel для finished), 400 (unknown type) — стиль ошибок как в существующих контроллерах (ErrorDtos).

**Проверки этапа 3:**
1. Integration: 2-3 тестовые страницы → job REINDEX_ALL → SUCCEEDED, page_chunks заполнены, result корректен; cancel на середине → CANCELLED; resume после «падения» продолжает с курсора (строки до курсора не переиндексируются — проверить счётчиком вызовов indexPage).
2. Controller: MockMvc — 202+Location для ADMIN, 403 для READER (как в TaskControllerTest), 404 чужой job, cancel-flow.
3. `./gradlew test` зелёная. Commit: `feat(jobs): reindex job handler and /api/jobs endpoints`.

### Этап 4 — SSE-прогресс + MCP-тулы

**Files:**
- Modify: `src/main/kotlin/com/mdwiki/service/TreeEventsService.kt` — добавить `broadcastEvent(name: String, data: String)` (обобщить существующий broadcast `tree-updated`).
- Modify: `src/main/kotlin/com/mdwiki/service/jobs/JobRunner.kt` (+ JobService.reportProgress) — публиковать `job-progress` с JSON payload `{jobId, type, status, done, total, failed, currentItem}` при каждом изменении статуса/прогресса (throttle: не чаще 1 события/500мс на job).
- Create: `src/main/kotlin/com/mdwiki/mcp/WikiJobStatusTool.kt`, `WikiJobWaitTool.kt`, `WikiReindexAllTool.kt`
- Modify: `src/test/kotlin/com/mdwiki/controller/EventsControllerTest.kt`-стиль тест + `src/test/kotlin/com/mdwiki/mcp/*Test.kt`

**MCP-тулы (SYNC, по образцу WikiBundleImportTool):**
- `wiki_job_status(jobId)` → DTO job (статус, прогресс, ошибки) — моментальный снимок.
- `wiki_job_wait(jobId, timeoutSec ≤ 120, default 120)` → блокирует до SUCCEEDED/FAILED/CANCELLED или timeout; ответ = финальный DTO + `{waited: bool}`. (SYNC MCP не умеет стримить — wait решает агентский UX.)
- `wiki_reindex_all()` → создаёт REINDEX_ALL job, возвращает jobId + стартовый статус (RBAC в сервисе как у REST).
- Названия/описания тулов — по конвенциям существующих wiki_* тулов.

**Проверки этапа 4:**
1. Integration: прогресс репортится → SSE событие `job-progress` с корректным payload получено подписчиком (шаблон EventsControllerTest); throttle не теряет финальное событие.
2. MCP-тулы: unit/mock тесты делегирования в JobService; `wiki_job_wait` возвращает финальный статус в пределах timeout.
3. `./gradlew test` — вся сюита зелёная. Commit: `feat(jobs): sse progress events and mcp job tools`.

### Финал

- `git log --oneline` — история коммитов по этапам; `git diff master --stat` — обзор.
- Отчёт Николаю: скоуп, файлы, как проверить вручную (`POST /api/jobs`, GET статуса, SSE), что осталось на итерацию 2 (перевод fullSync/import на jobs, фронтенд, retention).
- Слияние в master и release — ТОЛЬКО после явного одобрения Николаем.

## Definition of Done

- [ ] `./gradlew test` зелёная на :54328 (вся сюита, включая 36 @SpringBootTest)
- [ ] job переживает рестарт приложения (recovery-тест)
- [ ] reindex: прогресс, отмена, resume, per-item errors — интеграционными тестами
- [ ] старые эндпоинты не изменены (обратная совместимость)
- [ ] двухступенчатый ревью пройден на каждом этапе

---

## Итерация 2 (добавлена 2026-12-20 вечером)

### Этап 5: API-мелкий пакет — cancel, mint-scope, SSE-лимиты, retention

**Гол:** закрыть эксплуатационные пробелы, найденные при живой эксплуатации v0.1.21 (отменить job из чата было невозможно).

- **Create** `src/main/kotlin/com/mdwiki/mcp/WikiJobCancelTool.kt` — `wiki_job_cancel(jobId)`: делегирует в JobService.requestCancel (владелец задачи — любой, ADMIN — чужая; QUEUED→CANCELLED, RUNNING→cancel_requested, terminal→409 → MCP-ошибка). По образцу WikiJobStatusTool.
- **Modify** `MintScopedRestTokenUseCase` + `JwtScopes`: новый скоуп `jobs:cancel` → `POST /api/jobs/{id}/cancel`; `wiki_auth_token` — опциональный параметр scope (default `pages:import`).
- **Modify** `JobEventsController`: конечный таймаут emitter (конфиг `mdwiki.jobs.sse-timeout-seconds`, default 1800) + лимит параллельных стримов на пользователя (конфиг `mdwiki.jobs.sse-max-streams-per-user`, default 8; превышение → 503 с Retry-After).
- **Create** retention: scheduled-задача (раз в день) удаляет terminal jobs старше `mdwiki.jobs.retention-days` (default 30) — JobService-метод + тест.
- Тесты на каждый пункт; полный `./gradlew test` зелёный. Commit: `feat(jobs): cancel mcp tool, scoped rest cancel, sse limits and retention`.

### Этап 6: fullSync + bundle import → jobs (+ PKM-флейк)

**Гол:** все долгие операции — durable-задачами с прогрессом/отменой/resume.

- JobType `FULL_SYNC`: handler по паттерну ReindexAllJobHandler (курсорная итерация, прогресс, cancel, resume). Судьба синхронного `POST /api/sync` — решить на этапе (обратная совместимость против дублирования, обосновать отклонение).
- `wiki_sync_full()` MCP-тул по образцу wiki_reindex_all.
- Bundle import → job (долгие bundle'ы).
- PKM-флейк: скоупинг reconcileFromDisk/pruneMissingFolders по contentDir (корень флейка PkmUserDeletionIntegrationTest — общий тестовый Postgres + чужой контекст hard-делит DB-only страницы).

### Этап 7: SSE-прогресс в UI (репо mdwiki-frontend + backend-пункт)

**Гол:** живой прогресс операций виден пользователю в интерфейсе, а не только через API/MCP.

- Backend (mdwiki-api, этап 7): опциональный `?token=` query-param в `GET /api/jobs/{id}/events` для native EventSource (он не умеет `Authorization`-заголовок).
- SSE-клиент `GET /api/jobs/{id}/events`.
- UI-панель: активная job (тип, прогресс-бар done/total, failed, currentItem, per-item errors по раскрытию), живое обновление, терминальные статусы.
- Витесты + vue-tsc; релиз v0.1.32.

Слияние и релиз всей итерации — сводным диффом только после явного одобрения Николая.
