package com.mdwiki.service.jobs

import com.mdwiki.config.JobsRunnerConfig
import com.mdwiki.service.JobService
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.mockito.Mock
import org.mockito.junit.jupiter.MockitoExtension
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.verify
import java.time.Duration
import java.time.Instant

/** Retention-задача: cutoff = now − retention-days, передаётся в [JobService.purgeTerminalJobsOlderThan]. */
@ExtendWith(MockitoExtension::class)
class JobRetentionTaskTest {

    @Mock private lateinit var jobService: JobService

    @Test
    fun `purge passes cutoff of retention days before now to the service`() {
        val task = JobRetentionTask(jobService, JobsRunnerConfig(retentionDays = 45))
        val before = Instant.now()

        task.purgeExpiredJobs()

        val after = Instant.now()
        val cutoff = argumentCaptor<Instant>().also { verify(jobService).purgeTerminalJobsOlderThan(it.capture()) }.firstValue
        assertThat(cutoff).isBetween(before.minus(Duration.ofDays(45)), after.minus(Duration.ofDays(45)))
    }

    @Test
    fun `default retention is 30 days`() {
        val task = JobRetentionTask(jobService, JobsRunnerConfig())
        val before = Instant.now()

        task.purgeExpiredJobs()

        val after = Instant.now()
        val cutoff = argumentCaptor<Instant>().also { verify(jobService).purgeTerminalJobsOlderThan(it.capture()) }.firstValue
        assertThat(cutoff).isBetween(before.minus(Duration.ofDays(30)), after.minus(Duration.ofDays(30)))
    }
}
