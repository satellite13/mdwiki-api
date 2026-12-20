package com.mdwiki.service.jobs

import com.mdwiki.config.JobsRunnerConfig
import com.mdwiki.service.JobService
import org.slf4j.LoggerFactory
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import java.time.Duration
import java.time.Instant

/**
 * Ежедневная retention-очистка истории задач (Этап 5): terminal-задачи, завершившиеся раньше
 * `mdwiki.jobs.retention-days` назад, удаляются ([JobService.purgeTerminalJobsOlderThan]).
 * Планировщик — общий `@EnableScheduling` приложения, как heartbeat [com.mdwiki.service.TreeEventsService];
 * от runner'а не зависит (`startup-enabled` его не выключает — таблица `jobs` чистится и без воркеров).
 */
@Component
class JobRetentionTask(
    private val jobService: JobService,
    private val config: JobsRunnerConfig
) {

    private val log = LoggerFactory.getLogger(JobRetentionTask::class.java)

    /** Раз в сутки ночью (локальное время сервера); лог — одной строкой с счётчиком удалённых. */
    @Scheduled(cron = CRON)
    fun purgeExpiredJobs() {
        val cutoff = Instant.now().minus(Duration.ofDays(config.retentionDays.toLong()))
        val purged = jobService.purgeTerminalJobsOlderThan(cutoff)
        log.info("Jobs retention: purged {} terminal jobs finished before {}", purged, cutoff)
    }

    companion object {
        const val CRON = "0 30 3 * * *"
    }
}
