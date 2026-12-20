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

    private fun failureMessages(failure: Throwable?): List<String> =
        generateSequence(failure) { it.cause }.map { "${it.javaClass.simpleName}: ${it.message}" }.toList()

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(JobsRunnerConfig::class)
    class BindConfiguration
}
