package com.mdwiki.service.jobs

import com.mdwiki.model.JobType

/**
 * SPI обработчика job-типа. Реализации — Spring-бины; [JobRunner] собирает их из контекста
 * в реестр по [type] (взаимоисключение «один RUNNING на type» гарантирует claimNext).
 *
 * Контракт исполнения (см. [JobRunner]):
 * - `run` вызывается ВНЕ внешней транзакции: каждый шаг через [JobHandle] — отдельная короткая tx
 *   (guard раннера падает [IllegalStateException], если на входе активна транзакция);
 * - кооперативная отмена: периодически вызывать [JobHandle.checkCancelled] и завершать цикл при `true`
 *   — runner запишет CANCELLED с `{cancelledAt: {done, total}}`;
 * - [JobHandle.attempt] — fencing-токен: его инкрементирует и возвращает только claimNext,
 *   поэтому записи устаревшего (zombie-)воркера отклоняются (`false`, не ошибка);
 * - долгие транзакции внутри `run` запрещены контрактом lease — держите шаги короткими.
 */
interface JobHandler {
    /** Тип задач, которые обрабатывает этот handler; дубликаты типа между бинами — ошибка конфигурации. */
    val type: JobType

    /**
     * Ключи `jobs.params`, которые handler чекпоинтит через [JobHandle.updateParams] и которые runner
     * снимает из params в terminal-переходе ([JobService.finish]): после завершения resume невозможен,
     * чекпоинт больше не нужен, а `Job` грузит params eagerly в list/get — план импорта на большом бандле
     * ~MB на задачу. Пусто по умолчанию: параметры пользователя (`zipPath` и т.п.) не трогаются.
     */
    val checkpointParamKeys: Set<String> get() = emptySet()

    /** Выполняет задачу до завершения/кооперативной отмены; исключение = FAILED (retry не автоматический). */
    fun run(handle: JobHandle)
}
