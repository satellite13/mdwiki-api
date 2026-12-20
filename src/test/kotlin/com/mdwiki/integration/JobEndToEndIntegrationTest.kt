package com.mdwiki.integration

import com.fasterxml.jackson.databind.ObjectMapper
import com.mdwiki.config.JobsRunnerConfig
import com.mdwiki.model.JobType
import com.mdwiki.repository.JobClaimRepository
import com.mdwiki.service.JobService
import com.mdwiki.service.jobs.JobHandle
import com.mdwiki.service.jobs.JobHandler
import com.mdwiki.service.jobs.JobRunner
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.http.MediaType
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.security.test.context.support.WithMockUser
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.transaction.PlatformTransactionManager
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Сквозной шов этапа 4 на РЕАЛЬНОМ [JobService] (без мока сервиса): REST POST /api/jobs →
 * реальный runner-диспетч (паттерн [com.mdwiki.service.jobs.JobRunnerIntegrationTest]: ручной
 * экземпляр раннера, startupEnabled=false, claim только по явному processDueNow) → SSE-подписка
 * GET /api/jobs/{id}/events видит прогресс → кооперативная отмена POST /api/jobs/{id}/cancel →
 * подписчик получает терминальный снапшот CANCELLED + end.
 *
 * Синхронизация — latch'и и факты стрима, не тайминг: handler коммитит первый прогресс и
 * блокируется, пока тест не увидит этот прогресс в теле стрима и не отправит cancel
 * (cancel_requested), поэтому RUNNING-состояние живёт ровно столько, сколько нужно подписке.
 *
 * Пул расширен до 4 (env из build.gradle.kts ставит 1): connection одновременно держат три
 * потока — тест (MockMvc), SSE-поллер контроллера, handler раннера. Inline-свойства
 * @SpringBootTest приоритетнее env (см. JobCancelVsClaimRaceIntegrationTest).
 */
@SpringBootTest(properties = ["spring.datasource.hikari.maximum-pool-size=4"])
@AutoConfigureMockMvc
class JobEndToEndIntegrationTest {
    @Autowired lateinit var mockMvc: MockMvc
    @Autowired lateinit var service: JobService
    @Autowired lateinit var claims: JobClaimRepository
    @Autowired lateinit var jdbc: JdbcTemplate
    @Autowired lateinit var mapper: ObjectMapper
    @Autowired lateinit var transactionManager: PlatformTransactionManager

    /**
     * Тестовый handler (НЕ бин: контекстный [JobRunner] уже собрал ReindexAllJobHandler — второй
     * handler типа REINDEX_ALL уронил бы старт контекста, см. JobRunnerIntegrationTest).
     */
    class TestJobHandler : JobHandler {
        override val type: JobType = JobType.REINDEX_ALL
        private val behaviors = ConcurrentHashMap<UUID, (JobHandle) -> Unit>()

        fun register(jobId: UUID, behavior: (JobHandle) -> Unit) {
            behaviors[jobId] = behavior
        }

        override fun run(handle: JobHandle) {
            // claim'ы только по явному processDueNow на тестовом потоке после register —
            // гонки «handler раньше register» здесь нет, в отличие от стартующего раннера
            val behavior = behaviors.remove(handle.jobId)
                ?: throw IllegalStateException("no test behavior registered for job ${handle.jobId}")
            behavior(handle)
        }
    }

    private lateinit var handler: TestJobHandler
    private lateinit var runner: JobRunner

    @BeforeEach
    fun cleanJobs() {
        jdbc.update("delete from jobs")
        handler = TestJobHandler()
        runner = JobRunner(
            claims, service, listOf(handler),
            JobsRunnerConfig(pollIntervalMs = 3_600_000), mapper, transactionManager
        )
    }

    @Test
    @WithMockUser(username = "alice", roles = ["ADMIN"])
    fun `end to end - REST create, runner progress via SSE, REST cancel, terminal snapshot and end`() {
        val progressCommitted = CountDownLatch(1)
        val cancelSent = CountDownLatch(1)

        // 1. POST /api/jobs — реальный JobService: 202 + Location
        val created = mockMvc.post("/api/jobs") {
            contentType = MediaType.APPLICATION_JSON
            content = """{"type": "REINDEX_ALL"}"""
        }.andExpect {
            status { isAccepted() }
        }.andReturn()
        val jobId = UUID.fromString(mapper.readTree(created.response.contentAsString).path("id").asText())
        assertThat(created.response.getHeader("Location")).isEqualTo("/api/jobs/$jobId")

        // handler: первый прогресс коммитится сразу, дальше блок до cancel из теста —
        // без таймингов: RUNNING (total=4, done=1) держится ровно до cancelSent
        handler.register(jobId) { handle ->
            handle.progress(1, 4, "page-1.md")
            progressCommitted.countDown()
            val cancelRequested = cancelSent.await(15, TimeUnit.SECONDS)
            if (cancelRequested && handle.checkCancelled()) return@register
            handle.progress(2, 4, "page-2.md") // отмены не увидели — тест зафейлится на статусе
        }

        // 2. SSE-подписка ДО запуска раннера: первый снапшот QUEUED детерминирован
        val stream = mockMvc.get("/api/jobs/$jobId/events") {
            accept = MediaType.TEXT_EVENT_STREAM
        }.andExpect {
            request { asyncStarted() }
        }.andReturn()

        // 3. реальный runner: claim/dispatch на выделенном потоке
        val worker = thread(isDaemon = true, name = "e2e-jobs-worker") { runner.processDueNow() }

        // 4. подписчик видит прогресс через тик-поллинг контроллера (500мс-тики, bounded)
        assertThat(progressCommitted.await(15, TimeUnit.SECONDS)).isTrue()
        awaitBody("RUNNING progress visible to the SSE subscriber") {
            val body = stream.response.contentAsString
            body.contains("\"status\":\"RUNNING\"") && body.contains("\"total\":4,\"done\":1")
        }

        // 5. кооперативная отмена через REST: 202 + cancel_requested на RUNNING-задаче
        mockMvc.post("/api/jobs/$jobId/cancel").andExpect {
            status { isAccepted() }
            jsonPath("$.status") { value("RUNNING") }
            jsonPath("$.cancelRequested") { value(true) }
        }
        cancelSent.countDown()

        // 6. терминальный снапшот CANCELLED + end; стрим закрывается
        awaitBody("terminal CANCELLED snapshot with end event") {
            stream.response.contentAsString.contains("event:end")
        }
        // complete() прилетает через мкс после send(end) — ждём dispatch-latch MVC до asyncDispatch
        // (см. awaitStreamEnd в JobEventsControllerTest)
        stream.getAsyncResult(maxOf(1, TimeUnit.SECONDS.toMillis(10)))
        mockMvc.perform(MockMvcRequestBuilders.asyncDispatch(stream))
            .andExpect(status().isOk())

        val body = stream.response.contentAsString
        // QUEUED (подписка) → RUNNING+прогресс → CANCELLED; end — ровно один, с финальным payload'ом
        assertThat(body.countOf("event:snapshot")).isGreaterThanOrEqualTo(3)
        assertThat(body.countOf("event:end")).isEqualTo(1)
        assertThat(body).contains("\"status\":\"QUEUED\"")
        assertThat(body).contains("\"status\":\"RUNNING\"")
        assertThat(body).contains("\"currentItem\":\"page-1.md\"")
        val tail = body.substringAfter("event:end")
        assertThat(tail).contains("\"status\":\"CANCELLED\"")
        assertThat(body).contains("\"cancelledAt\":{\"done\":1,\"total\":4}")

        // 7. REST-чтение после стрима согласовано с тем, что видел подписчик
        mockMvc.get("/api/jobs/$jobId").andExpect {
            status { isOk() }
            jsonPath("$.status") { value("CANCELLED") }
            jsonPath("$.result.cancelledAt.done") { value(1) }
            jsonPath("$.result.cancelledAt.total") { value(4) }
        }
        worker.join(TimeUnit.SECONDS.toMillis(5))
    }

    /** Bounded-ожидание факта в теле стрима (latch-семантика JobEventsControllerTest, не тайминг). */
    private fun awaitBody(message: String, timeoutMs: Long = 15_000, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition()) {
            assertThat(System.currentTimeMillis()).`as`(message).isLessThan(deadline)
            Thread.sleep(10)
        }
    }

    private fun String.countOf(fragment: String): Int = split(fragment).size - 1
}
