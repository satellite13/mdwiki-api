package com.mdwiki.config

import jakarta.validation.constraints.Positive
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.validation.annotation.Validated

/**
 * Конфиг раннера jobs (`mdwiki.jobs.*`) — один источник правды для [com.mdwiki.service.JobService]
 * и [com.mdwiki.service.jobs.JobRunner] (вместо разрозненных @Value).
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
    val startupEnabled: Boolean = true
)
