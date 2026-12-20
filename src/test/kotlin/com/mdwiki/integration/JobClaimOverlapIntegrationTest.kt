package com.mdwiki.integration

import com.mdwiki.model.JobType
import com.mdwiki.service.JobService
import com.mdwiki.repository.JobClaimRepository
import com.zaxxer.hikari.HikariDataSource
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

/**
 * Окно между claim-статусом и коммитом claim-транзакции: конкурент того же type обязан получить
 * пустой результат, даже когда RUNNING ещё не закоммичен.
 *
 * `NOT EXISTS (running same type)` видит только закоммиченные данные: два перекрывающихся
 * claim-контекста считали бы друг друга ещё незакоммиченным RUNNING как QUEUED (коммит-окно
 * гонки → два RUNNING одного type). Окно закрывают два слоя:
 * - `pg_try_advisory_xact_lock(hashtext(type))`, который держится до конца короткой claim-тx —
 *   конкурент внутри окна получает null;
 * - post-claim re-check в [JobClaimRepository.claimNext]: claim-стейтмент конкурента, зашедший
 *   до коммита победителя и растянувшийся через него, проходит NOT EXISTS по устаревшему
 *   снапшоту (READ COMMITTED) и уносит второй claim — re-check свежим стейтментом той же tx
 *   видит закоммиченный RUNNING конкурента и откатывает claim ([IllegalStateException] из
 *   claim-тx). Для инварианта «ровно один RUNNING» это эквивалентно null: у теста допустимы
 *   оба исхода конкурента — честный null или откат re-check'ом (см. [claimOf]).
 *
 * Данный тест пинит именно окно, а не только инвариант (в отличие от сценария «первый RUNNING,
 * потом второй claim» из JobRunnerIntegrationTest): воркер A после claim'а сознательно держит
 * транзакцию открытой 15 мс (advisory-лок + незакоммиченный RUNNING), конкурент B заходит в
 * claim внутри этого окна — без этих слоёв он увидел бы job2 QUEUED и унёс бы второй claim.
 *
 * Пул явно расширен до 4 (как в JobCancelVsClaimRaceIntegrationTest): build.gradle.kts ставит
 * env pool-size=1, и при одном connection'е потоки сериализовались бы на пуле — A успевал бы
 * закоммититься до того, как B получит connection, и окно никогда не проверялось бы.
 * Inline-свойства @SpringBootTest приоритетнее env.
 */
@SpringBootTest(properties = ["spring.datasource.hikari.maximum-pool-size=4"])
class JobClaimOverlapIntegrationTest {
    @Autowired lateinit var claims: JobClaimRepository
    @Autowired lateinit var service: JobService
    @Autowired lateinit var jdbc: JdbcTemplate
    @Autowired lateinit var transactionManager: PlatformTransactionManager

    @BeforeEach
    fun cleanJobs() {
        jdbc.update("delete from jobs")
    }

    @Test
    fun `claim overlapping the commit window of another claim still leaves exactly one RUNNING`() {
        // Предпосылка окна: у каждого потока свой connection; при pool-size=1 (env из build.gradle.kts)
        // конкурент ждал бы connection, пока первый воркер коммитится, и окна бы не было.
        assertThat(jdbc.dataSource).isInstanceOf(HikariDataSource::class.java)
        assertThat((jdbc.dataSource as HikariDataSource).maximumPoolSize).isGreaterThanOrEqualTo(2)

        val transactions = TransactionTemplate(transactionManager)
        val executor = Executors.newFixedThreadPool(2)
        try {
            repeat(ITERATIONS) { iteration ->
                val first = service.create(JobType.REINDEX_ALL, emptyMap(), "alice").id!!
                val second = service.create(JobType.REINDEX_ALL, emptyMap(), "bob").id!!
                val start = CountDownLatch(1)

                val claimA = executor.submit<JobClaimRepository.ClaimedJob?> {
                    start.await()
                    Thread.sleep((iteration % 3).toLong())
                    transactions.execute {
                        val claimed = claims.claimNext(leaseSeconds = 60, maxAttempts = 3)
                        // окно: claim уже поставил RUNNING, транзакция ещё не закоммичена;
                        // advisory-лок по type держится до конца этой короткой claim-тx
                        Thread.sleep(WINDOW_MS)
                        claimed
                    }
                }
                val claimB = executor.submit<JobClaimRepository.ClaimedJob?> {
                    start.await()
                    Thread.sleep(((iteration + 1) % 3).toLong())
                    transactions.execute {
                        claims.claimNext(leaseSeconds = 60, maxAttempts = 3)
                    }
                }

                start.countDown()
                val a = claimOf(claimA, iteration)
                val b = claimOf(claimB, iteration)

                // ровно один claim: конкурент внутри окна получает null (advisory-лок),
                // после коммита — тоже null (NOT EXISTS видит закоммиченный RUNNING), а
                // стейтмент, растянувшийся через окно, откатывается re-check'ом (см. claimOf)
                val claimed = listOfNotNull(a, b)
                assertThat(claimed).`as`("iteration %s: jobs %s/%s", iteration, first, second).hasSize(1)
                val winner = claimed.single()
                assertThat(winner.attempt).isEqualTo(1)
                assertThat(winner.id).isIn(first, second)
                // победившая строка действительно RUNNING — второй RUNNING того же type не появился
                val winnerRow = jdbc.queryForMap("select status, attempt from jobs where id = ?", winner.id)
                assertThat(winnerRow["status"]).`as`("iteration %s: winner row", iteration).isEqualTo("RUNNING")
                assertThat(winnerRow["attempt"]).isEqualTo(1)

                val loserId = if (winner.id == first) second else first
                val row = jdbc.queryForMap("select status, attempt from jobs where id = ?", loserId)
                assertThat(row["status"]).isEqualTo("QUEUED")
                assertThat(row["attempt"]).isEqualTo(0)

                // победившая задача осталась RUNNING с живым lease: не убрав её, NOT EXISTS
                // заблокировал бы claim'ы всех следующих итераций (один RUNNING на type)
                jdbc.update("delete from jobs")
            }
        } finally {
            executor.shutdownNow()
        }
    }

    /** Результат claim'а конкурента: null — честный пустой результат либо откат re-check'ом (окно). */
    private fun claimOf(future: Future<JobClaimRepository.ClaimedJob?>, iteration: Int): JobClaimRepository.ClaimedJob? =
        try {
            future.get(30, TimeUnit.SECONDS)
        } catch (error: ExecutionException) {
            // re-check поймал коммит-окно и откатил claim ([IllegalStateException] из claimNext):
            // задача осталась QUEUED — для инварианта это эквивалентно пустому результату.
            // ISE ищем по всей cause-цепочке: @Repository-прокси JobClaimRepository
            // (PersistenceExceptionTranslationInterceptor + JPA-диалект) транслирует сырой ISE из claim-tx
            // в InvalidDataAccessApiUsageException, сохраняя сообщение и кладя ISE в cause
            // (EntityManagerFactoryUtils.convertJpaAccessExceptionIfPossible) — поэтому isInstanceOf
            // на error.cause падал на обёртке.
            assertThat(generateSequence(error.cause) { it.cause }.any { it is IllegalStateException })
                .`as`("iteration %s: claim failed for an unexpected reason: %s", iteration, error.cause)
                .isTrue
            null
        }

    private companion object {
        const val ITERATIONS = 50
        /** Длительность коммит-окна первого воркера, мс: конкурент успевает зайти в claim внутри окна. */
        const val WINDOW_MS = 15L
    }
}
