package com.mdwiki.service.jobs

import com.mdwiki.config.JobsRunnerConfig
import com.mdwiki.service.JobService
import jakarta.annotation.PreDestroy
import org.slf4j.LoggerFactory
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import java.time.Duration
import java.time.Instant
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Ежедневная retention-очистка истории задач (Этап 5): terminal-задачи, завершившиеся раньше
 * `mdwiki.jobs.retention-days` назад, удаляются ([JobService.purgeTerminalJobsOlderThan]).
 * Планировщик — общий `@EnableScheduling` приложения (однопоточный), как heartbeat
 * [com.mdwiki.service.TreeEventsService]; от runner'а не зависит (`startup-enabled` его не
 * выключает — таблица `jobs` чистится и без воркеров). Сама чистка идёт не в потоке планировщика,
 * а в выделенном однопоточном executor'е: батчи DELETE на большой истории заняли бы общий поток
 * на минуты и оставили бы tree-SSE-стримы без heartbeat. Cron — в UTC: иначе время чистки
 * ехало бы вместе с TZ хоста контейнера.
 */
@Component
class JobRetentionTask(
    private val jobService: JobService,
    private val config: JobsRunnerConfig
) {

    private val log = LoggerFactory.getLogger(JobRetentionTask::class.java)

    /** Dedicated single-thread executor: чистка не в потоке общего планировщика. */
    private val executor = Executors.newSingleThreadExecutor { task ->
        Thread(task, RETENTION_THREAD).apply { isDaemon = true }
    }

    /** Пока чистка идёт, повторные срабатывания cron не копятся в очереди executor'а. */
    private val running = AtomicBoolean(false)

    /** Раз в сутки ночью (03:30 UTC): планирует [purgeExpiredJobs] на своём executor'е и возвращается. */
    @Scheduled(cron = CRON, zone = ZONE)
    fun schedulePurge() {
        if (!running.compareAndSet(false, true)) return
        try {
            executor.execute {
                try {
                    purgeExpiredJobs()
                } catch (e: Exception) {
                    // Без catch исключение ушло бы в uncaught-обработчик потока; здесь — обычный error-лог.
                    log.error("Jobs retention failed", e)
                } finally {
                    running.set(false)
                }
            }
        } catch (_: RejectedExecutionException) {
            running.set(false) // контекст закрывается, executor уже shutdown — до следующего старта
        }
    }

    /** Синхронная чистка на потоке вызывшего ([schedulePurge] вызывает её на своём executor'е); лог — одной строкой. */
    fun purgeExpiredJobs() {
        val cutoff = Instant.now().minus(Duration.ofDays(config.retentionDays.toLong()))
        val purged = jobService.purgeTerminalJobsOlderThan(cutoff)
        log.info("Jobs retention: purged {} terminal jobs finished before {}", purged, cutoff)
    }

    @PreDestroy
    fun shutdown() {
        executor.shutdown()
    }

    companion object {
        const val CRON = "0 30 3 * * *"
        const val ZONE = "UTC"
        const val RETENTION_THREAD = "jobs-retention"
    }
}
