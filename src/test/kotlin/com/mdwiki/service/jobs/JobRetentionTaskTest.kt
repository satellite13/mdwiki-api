package com.mdwiki.service.jobs

import com.mdwiki.config.JobsRunnerConfig
import com.mdwiki.service.JobService
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.mockito.Mock
import org.mockito.Mockito
import org.mockito.junit.jupiter.MockitoExtension
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Retention-задача: cutoff = now − retention-days, передаётся в [JobService.purgeTerminalJobsOlderThan].
 * Cron-запуск уходит с потока планировщика на выделенный executor (`jobs-retention`): общим
 * однопоточным планировщиком пользуются и tree-SSE heartbeat'ы.
 */
@ExtendWith(MockitoExtension::class)
class JobRetentionTaskTest {

    @Mock private lateinit var jobService: JobService

    private lateinit var task: JobRetentionTask

    @AfterEach
    fun shutdown() {
        if (::task.isInitialized) task.shutdown()
    }

    @Test
    fun `purge passes cutoff of retention days before now to the service`() {
        task = JobRetentionTask(jobService, JobsRunnerConfig(retentionDays = 45))
        val before = Instant.now()

        task.purgeExpiredJobs()

        val after = Instant.now()
        val cutoff = argumentCaptor<Instant>().also { verify(jobService).purgeTerminalJobsOlderThan(it.capture()) }.firstValue
        assertThat(cutoff).isBetween(before.minus(Duration.ofDays(45)), after.minus(Duration.ofDays(45)))
    }

    @Test
    fun `default retention is 30 days`() {
        task = JobRetentionTask(jobService, JobsRunnerConfig())
        val before = Instant.now()

        task.purgeExpiredJobs()

        val after = Instant.now()
        val cutoff = argumentCaptor<Instant>().also { verify(jobService).purgeTerminalJobsOlderThan(it.capture()) }.firstValue
        assertThat(cutoff).isBetween(before.minus(Duration.ofDays(30)), after.minus(Duration.ofDays(30)))
    }

    @Test
    fun `scheduled purge runs on the dedicated retention thread, not on the scheduler thread`() {
        task = JobRetentionTask(jobService, JobsRunnerConfig())
        val ranOn = CompletableFuture<String>()
        whenever(jobService.purgeTerminalJobsOlderThan(any())).thenAnswer {
            ranOn.complete(Thread.currentThread().name)
            0
        }

        task.schedulePurge() // поток планировщика возвращается сразу, чистка — на executor'е

        assertThat(ranOn.get(5, TimeUnit.SECONDS)).isEqualTo(JobRetentionTask.RETENTION_THREAD)
        assertThat(JobRetentionTask.RETENTION_THREAD).isNotEqualTo(Thread.currentThread().name)
    }

    @Test
    fun `scheduled purge while one is still running is not queued again`() {
        task = JobRetentionTask(jobService, JobsRunnerConfig())
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        whenever(jobService.purgeTerminalJobsOlderThan(any())).thenAnswer {
            started.countDown()
            release.await()
            0
        }
        task.schedulePurge()
        assertThat(started.await(5, TimeUnit.SECONDS)).isTrue()

        task.schedulePurge() // первая чистка ещё идёт: повторная не копится в очередь
        release.countDown()

        // отрицательное утверждение: после завершения первой вторая так и не пришла (after — ждёт и проверяет)
        verify(jobService, org.mockito.Mockito.after(500).times(1)).purgeTerminalJobsOlderThan(any())
    }

    @Test
    fun `failed purge does not disable the schedule`() {
        task = JobRetentionTask(jobService, JobsRunnerConfig())
        whenever(jobService.purgeTerminalJobsOlderThan(any()))
            .thenThrow(IllegalStateException("db gone"))
            .thenReturn(0)

        task.schedulePurge()
        // Ошибка логируется, а running снимается в finally первой чистки: повторяем запуск, пока вторая не
        // пройдёт — залипший после ошибки guard не пропустил бы её никогда.
        val deadline = System.currentTimeMillis() + 5_000
        while (Mockito.mockingDetails(jobService).invocations.size < 2 && System.currentTimeMillis() < deadline) {
            task.schedulePurge()
            Thread.sleep(10)
        }

        verify(jobService, org.mockito.kotlin.atLeast(2)).purgeTerminalJobsOlderThan(any())
    }
}
