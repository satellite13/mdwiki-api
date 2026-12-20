package com.mdwiki.config

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.context.annotation.Configuration

/**
 * Валидация [JobsRunnerConfig] при биндинге: отрицательные значения ловятся на старте приложения
 * понятной ошибкой, а не непонятным IllegalArgumentException из newFixedThreadPool/Thread.sleep
 * позже, во время работы раннера.
 */
class JobsRunnerConfigValidationTest {
    private val runner = ApplicationContextRunner()
        .withUserConfiguration(BindConfiguration::class.java)

    @Test
    fun `valid values bind`() {
        runner.withPropertyValues("mdwiki.jobs.runner-threads=2", "mdwiki.jobs.poll-interval-ms=500").run { context ->
            assertThat(context).hasNotFailed()
            val config = context.getBean(JobsRunnerConfig::class.java)
            assertThat(config.runnerThreads).isEqualTo(2)
            assertThat(config.pollIntervalMs).isEqualTo(500)
        }
    }

    @Test
    fun `negative runnerThreads is rejected at binding time`() {
        runner.withPropertyValues("mdwiki.jobs.runner-threads=-1").run { context ->
            assertThat(context).hasFailed()
            assertThat(failureMessages(context.getStartupFailure()))
                .anyMatch { it.contains("runnerThreads") || it.contains("runner-threads") }
        }
    }

    @Test
    fun `negative pollIntervalMs is rejected at binding time`() {
        runner.withPropertyValues("mdwiki.jobs.poll-interval-ms=-500").run { context ->
            assertThat(context).hasFailed()
            assertThat(failureMessages(context.getStartupFailure()))
                .anyMatch { it.contains("pollIntervalMs") || it.contains("poll-interval-ms") }
        }
    }

    @Test
    fun `sse limits and retention bind with defaults`() {
        runner.withPropertyValues("mdwiki.jobs.runner-threads=2").run { context ->
            assertThat(context).hasNotFailed()
            val config = context.getBean(JobsRunnerConfig::class.java)
            assertThat(config.sseTimeoutSeconds).isEqualTo(1800)
            assertThat(config.sseMaxStreamsPerUser).isEqualTo(8)
            assertThat(config.sseMaxStreamsTotal).isEqualTo(32)
            assertThat(config.retentionDays).isEqualTo(30)
        }
    }

    @Test
    fun `sse limits and retention bind from properties`() {
        runner.withPropertyValues(
            "mdwiki.jobs.sse-timeout-seconds=60",
            "mdwiki.jobs.sse-max-streams-per-user=2",
            "mdwiki.jobs.sse-max-streams-total=9",
            "mdwiki.jobs.retention-days=7"
        ).run { context ->
            assertThat(context).hasNotFailed()
            val config = context.getBean(JobsRunnerConfig::class.java)
            assertThat(config.sseTimeoutSeconds).isEqualTo(60)
            assertThat(config.sseMaxStreamsPerUser).isEqualTo(2)
            assertThat(config.sseMaxStreamsTotal).isEqualTo(9)
            assertThat(config.retentionDays).isEqualTo(7)
        }
    }

    @Test
    fun `non-positive sse max streams total is rejected at binding time`() {
        runner.withPropertyValues("mdwiki.jobs.sse-max-streams-total=0").run { context ->
            assertThat(context).hasFailed()
            assertThat(failureMessages(context.getStartupFailure()))
                .anyMatch { it.contains("sseMaxStreamsTotal") || it.contains("sse-max-streams-total") }
        }
        runner.withPropertyValues("mdwiki.jobs.sse-max-streams-total=-32").run { context ->
            assertThat(context).hasFailed()
        }
    }

    @Test
    fun `non-positive sse timeout is rejected at binding time`() {
        runner.withPropertyValues("mdwiki.jobs.sse-timeout-seconds=0").run { context ->
            assertThat(context).hasFailed()
            assertThat(failureMessages(context.getStartupFailure()))
                .anyMatch { it.contains("sseTimeoutSeconds") || it.contains("sse-timeout-seconds") }
        }
        runner.withPropertyValues("mdwiki.jobs.sse-timeout-seconds=-1").run { context ->
            assertThat(context).hasFailed()
        }
    }

    @Test
    fun `non-positive sse max streams per user is rejected at binding time`() {
        runner.withPropertyValues("mdwiki.jobs.sse-max-streams-per-user=0").run { context ->
            assertThat(context).hasFailed()
            assertThat(failureMessages(context.getStartupFailure()))
                .anyMatch { it.contains("sseMaxStreamsPerUser") || it.contains("sse-max-streams-per-user") }
        }
        runner.withPropertyValues("mdwiki.jobs.sse-max-streams-per-user=-3").run { context ->
            assertThat(context).hasFailed()
        }
    }

    @Test
    fun `non-positive retention days is rejected at binding time`() {
        runner.withPropertyValues("mdwiki.jobs.retention-days=0").run { context ->
            assertThat(context).hasFailed()
            assertThat(failureMessages(context.getStartupFailure()))
                .anyMatch { it.contains("retentionDays") || it.contains("retention-days") }
        }
        runner.withPropertyValues("mdwiki.jobs.retention-days=-30").run { context ->
            assertThat(context).hasFailed()
        }
    }

    private fun failureMessages(failure: Throwable?): List<String> =
        generateSequence(failure) { it.cause }.map { "${it.javaClass.simpleName}: ${it.message}" }.toList()

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(JobsRunnerConfig::class)
    class BindConfiguration
}
