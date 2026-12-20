package com.mdwiki.integration

import com.mdwiki.model.JobType
import com.mdwiki.service.JobService
import com.zaxxer.hikari.HikariDataSource
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.fail
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Гонка «пользователь отменяет QUEUED-задачу» против «runner её подхватывает».
 *
 * Отмена идёт через JPA (`select … for update` в `JobService.requestCancel`), шаг claim'а
 * (контракт Этапа 2) — `for update skip locked` → `attempt++` (единственное место, где растёт
 * счётчик) → `markRunning`, всё в одной короткой tx. Оба пути сериализуются на строке, поэтому
 * после гонки допустимы ровно два исхода:
 *  - cancel выиграл: CANCELLED, attempt = 0 — claim не нашёл QUEUED-строку и ничего не инкрементировал;
 *  - claim выиграл: RUNNING + cancel_requested = true, attempt = 1 — отмена увидела RUNNING и лишь поставила флаг.
 *
 * Потерянная отмена (RUNNING без флага) и CANCELLED с attempt > 0 запрещены.
 *
 * Пул явно расширен до 4: build.gradle.kts ставит env pool-size=1, и оба потока сериализовались бы
 * на connection'е вместо строки — гонки бы не было. Inline-свойства @SpringBootTest приоритетнее env.
 */
@SpringBootTest(properties = ["spring.datasource.hikari.maximum-pool-size=4"])
class JobCancelVsClaimRaceIntegrationTest {
    @Autowired lateinit var service: JobService
    @Autowired lateinit var jdbc: JdbcTemplate
    @Autowired lateinit var transactionManager: PlatformTransactionManager

    @BeforeEach
    fun cleanJobs() {
        jdbc.update("delete from jobs")
    }

    @Test
    fun `cancel racing the claim step ends in CANCELLED or in RUNNING with cancel_requested`() {
        // Предпосылка гонки: у каждого потока свой connection; при pool-size=1 (env из build.gradle.kts)
        // потоки сериализовались бы на пуле, и гонки не было бы.
        assertThat(jdbc.dataSource).isInstanceOf(HikariDataSource::class.java)
        assertThat((jdbc.dataSource as HikariDataSource).maximumPoolSize).isGreaterThanOrEqualTo(2)

        val transactions = TransactionTemplate(transactionManager)
        val executor = Executors.newFixedThreadPool(2)
        try {
            repeat(ITERATIONS) { iteration ->
                val id = service.create(JobType.REINDEX_ALL, emptyMap(), "alice").id!!
                val start = CountDownLatch(1)

                val cancel = executor.submit<Boolean> {
                    start.await()
                    Thread.sleep((iteration % 3).toLong())
                    service.requestCancel(id, "alice", isAdmin = false)
                    true
                }
                val claim = executor.submit<Boolean> {
                    start.await()
                    Thread.sleep(((iteration + 1) % 3).toLong())
                    transactions.execute {
                        val locked = jdbc.queryForList(
                            """
                            select id from jobs
                            where id = ? and (status = 'QUEUED' or (status = 'RUNNING' and lease_until < now()))
                            for update skip locked
                            """.trimIndent(),
                            UUID::class.java,
                            id
                        )
                        if (locked.isEmpty()) {
                            false
                        } else {
                            jdbc.update("update jobs set attempt = attempt + 1 where id = ?", id)
                            service.markRunning(id, leaseSeconds = 60)
                        }
                    } ?: false
                }

                start.countDown()
                cancel.get(30, TimeUnit.SECONDS)
                claim.get(30, TimeUnit.SECONDS)

                val row = jdbc.queryForMap("select status, cancel_requested, attempt from jobs where id = ?", id)
                when (row["status"]) {
                    "CANCELLED" -> {
                        assertThat(row["attempt"]).`as`("attempt after cancel won, job %s", id).isEqualTo(0)
                        assertThat(row["cancel_requested"]).`as`("cancel_requested on CANCELLED, job %s", id).isEqualTo(false)
                    }
                    "RUNNING" -> {
                        assertThat(row["attempt"]).`as`("attempt after claim won, job %s", id).isEqualTo(1)
                        assertThat(row["cancel_requested"]).`as`("cancel_requested on RUNNING, job %s", id).isEqualTo(true)
                    }
                    else -> fail("job $id ended in unexpected state $row")
                }
            }
        } finally {
            executor.shutdownNow()
        }
    }

    private companion object {
        const val ITERATIONS = 25
    }
}
