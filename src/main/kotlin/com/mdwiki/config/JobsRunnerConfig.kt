package com.mdwiki.config

import jakarta.validation.constraints.Positive
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.validation.annotation.Validated

/**
 * Конфиг jobs (`mdwiki.jobs.*`) — один источник правды для [com.mdwiki.service.JobService],
 * [com.mdwiki.service.jobs.JobRunner] (вместо разрозненных @Value), SSE-стримов прогресса
 * ([com.mdwiki.controller.JobEventsController]) и retention ([com.mdwiki.service.jobs.JobRetentionTask]).
 *
 * Числовые поля валидируются при биндинге ([Positive]): без проверки отрицательный runnerThreads
 * ронял бы старт приложения непонятным IllegalArgumentException из newFixedThreadPool, а
 * отрицательный pollIntervalMs — потоки воркеров из catch-цикла pollLoop'а.
 */
@ConfigurationProperties(prefix = "mdwiki.jobs")
@Validated
data class JobsRunnerConfig(
    /** Число воркеров-поллеров, одновременно исполняющих handler'ы. */
    @field:Positive val runnerThreads: Int = 2,
    /** Пауза воркера между опросами очереди, мс. */
    @field:Positive val pollIntervalMs: Long = 500,
    /** Lease воркера в секундах; продлевается heartbeat'ами от часов БД. */
    val leaseSeconds: Long = 120,
    /**
     * Максимум попыток (claim'ов) задачи; при recovery attempt > maxAttempts → FAILED.
     * Фактически допускается до maxAttempts+1 исполнений: claim берёт строки с attempt <= maxAttempts
     * (до инкремента), поэтому последняя попытка имеет attempt = maxAttempts + 1; повторно claim'ить
     * её уже нельзя, и если её воркер погиб, завершает её FAILED'ом (`exceeded max attempts`)
     * recovery на следующем старте.
     */
    val maxAttempts: Int = 3,
    /** Cap массива `per_item_errors` (см. [com.mdwiki.model.Job]). */
    val perItemErrorsCap: Int = 50,
    /**
     * Автостарт раннера на ApplicationReadyEvent (recovery + пул поллеров).
     * В интеграционных тестах выключается глобально (MDWikiJobsStartupEnabled=false),
     * чтобы общий контекст не разбирал очереди чужих тестов.
     */
    val startupEnabled: Boolean = true,
    /**
     * Таймаут SSE-стрима `GET /api/jobs/{id}/events` в секундах: контейнер закрывает соединение
     * по истечении, клиент переподписывается. Конечный таймаут вместо «вечного» (0) — стрим
     * нельзя держать бесконечно, даже если клиент ушёл без дисконнекта.
     */
    @field:Positive val sseTimeoutSeconds: Long = 1800,
    /** Лимит одновременно открытых SSE-стримов на пользователя; превышение → 503 + Retry-After. */
    @field:Positive val sseMaxStreamsPerUser: Int = 8,
    /**
     * Лимит одновременно открытых SSE-стримов суммарно (все пользователи): каждый стрим —
     * daemon-поток поллера и соединение, персонального лимита мало (4 пользователя × 8 = 32
     * потока без верхней границы по числу пользователей). Превышение → 503 + Retry-After.
     */
    @field:Positive val sseMaxStreamsTotal: Int = 32,
    /** Retention: завершённые задачи, завершившиеся раньше чем N дней назад, удаляются раз в день. */
    @field:Positive val retentionDays: Int = 30
)
