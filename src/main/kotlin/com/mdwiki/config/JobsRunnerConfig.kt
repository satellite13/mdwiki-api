package com.mdwiki.config

import org.springframework.boot.context.properties.ConfigurationProperties

/**
 * Конфиг раннера jobs (`mdwiki.jobs.*`) — один источник правды для [com.mdwiki.service.JobService]
 * и [com.mdwiki.service.jobs.JobRunner] (вместо разрозненных @Value).
 */
@ConfigurationProperties(prefix = "mdwiki.jobs")
data class JobsRunnerConfig(
    /** Число воркеров-поллеров, одновременно исполняющих handler'ы. */
    val runnerThreads: Int = 2,
    /** Пауза воркера между опросами очереди, мс. */
    val pollIntervalMs: Long = 500,
    /** Lease воркера в секундах; продлевается heartbeat'ами от часов БД. */
    val leaseSeconds: Long = 120,
    /** Максимум попыток (claim'ов) задачи; при recovery attempt > maxAttempts → FAILED. */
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
