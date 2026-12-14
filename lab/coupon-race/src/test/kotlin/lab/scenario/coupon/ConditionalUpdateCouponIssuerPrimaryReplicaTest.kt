package lab.scenario.coupon

import lab.scenario.coupon.support.AppServer
import lab.scenario.coupon.support.AppServerRouter
import lab.scenario.coupon.support.ClusterSnapshot
import lab.scenario.coupon.support.ConcurrentIssueRunner
import lab.scenario.coupon.support.CouponFixture
import lab.scenario.coupon.support.NodeCounts
import lab.scenario.coupon.support.PrimaryReplicaCluster
import lab.scenario.coupon.support.ReplicationStatus
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.RepeatedTest
import org.junit.jupiter.api.RepetitionInfo
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.dao.DataAccessException
import org.testcontainers.junit.jupiter.Testcontainers
import java.sql.SQLException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 쓰기는 프라이머리 한 대, 읽기 전용 레플리카(스트리밍 복제, 비동기)가 붙은 구조에서
 * [ConditionalUpdateCouponIssuer]가 초과 발급을 막는지 확인한다.
 *
 * - 앱 서버 두 대([AppServer])가 각자 커넥션 풀·스프링 컨텍스트·트랜잭션으로 같은 프라이머리에 발급한다.
 * - 레플리카는 쓰기를 받지 않는다. 복제가 따라잡은 뒤 레플리카에서 읽어도 같은 결과인지 본다.
 */
@Testcontainers(disabledWithoutDocker = true)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ConditionalUpdateCouponIssuerPrimaryReplicaTest {
    private val eventId = 1L
    private val userX = 1L // 1 % 2 = 1 → 앱 서버 B
    private val userY = 2L // 2 % 2 = 0 → 앱 서버 A

    private lateinit var cluster: PrimaryReplicaCluster
    private lateinit var serverA: AppServer
    private lateinit var serverB: AppServer
    private lateinit var fixture: CouponFixture

    @BeforeAll
    fun startCluster() {
        cluster = PrimaryReplicaCluster.start()
        serverA = AppServer("a", cluster.primaryJdbcUrl, cluster.username, cluster.password, poolSize = 60)
        serverB = AppServer("b", cluster.primaryJdbcUrl, cluster.username, cluster.password, poolSize = 60)
        fixture = CouponFixture(cluster.primary)
    }

    @AfterAll
    fun stopCluster() {
        if (::serverA.isInitialized) serverA.close()
        if (::serverB.isInitialized) serverB.close()
        if (::cluster.isInitialized) cluster.close()
    }

    @Test
    fun `레플리카는 프라이머리의 쓰기를 스트리밍 복제로 받고 직접 쓰기는 거부한다`() {
        assertEquals(
            ReplicationStatus(PrimaryReplicaCluster.REPLICA_NAME, "streaming", "async"),
            cluster.replicationStatus(),
            "프라이머리 pg_stat_replication",
        )
        assertEquals(false, cluster.primary.sql("SELECT pg_is_in_recovery()").query(Boolean::class.java).single(), "프라이머리 복구 모드")
        assertEquals(true, cluster.replica.sql("SELECT pg_is_in_recovery()").query(Boolean::class.java).single(), "레플리카 복구 모드")

        // 프라이머리에만 쓴 행이 레플리카에 나타난다.
        resetOnPrimary(quantity = 7)
        cluster.awaitReplicaCaughtUp()
        assertEquals(ClusterSnapshot(NodeCounts(7, 0), NodeCounts(7, 0)), cluster.snapshot(eventId), "복제 확인")

        // 레플리카에 직접 쓰면 읽기 전용 트랜잭션 오류(SQLSTATE 25006)로 거부된다.
        val error =
            assertThrows<DataAccessException> {
                cluster.replica.sql("UPDATE coupon SET remaining = 0 WHERE event_id = :eventId").param("eventId", eventId).update()
            }
        val sqlState = generateSequence<Throwable>(error) { it.cause }.filterIsInstance<SQLException>().first().sqlState
        assertEquals("25006", sqlState, "레플리카 쓰기 거부: ${error.mostSpecificCause.message}")
    }

    /**
     * 시작 remaining 1에서 X(앱 서버 B)와 Y(앱 서버 A)가 동시에 발급한다.
     *
     * 지연 훅으로 순서를 고정하지 않고, 겹친 것만 확인한다.
     * - 먼저 `UPDATE coupon`에 성공한 쪽(승자)은 커밋 전에 멈춰, 다른 쪽의 `UPDATE coupon`이
     *   프라이머리에서 행 잠금을 기다리는 것이 `pg_stat_activity`에 보일 때까지 기다린다.
     * - 늦은 쪽(패자)은 승자가 커밋해 잠금이 풀린 뒤 UPDATE가 끝나는데, 그 직후 커밋 전에 멈춰 "첫 커밋" 시점을 잰다.
     * - 레플리카는 WAL 재생을 멈춰 두어 복제 전 상태를 고정하고, 마지막에 재생을 풀고 LSN이 따라잡을 때까지 기다린다.
     */
    @RepeatedTest(20, name = "{currentRepetition}/{totalRepetitions}")
    fun `앱 서버 두 대가 프라이머리에 동시에 발급하면 1장만 나가고 레플리카도 복제 후 같은 값이 된다`(repetition: RepetitionInfo) {
        resetOnPrimary(quantity = 1)
        cluster.awaitReplicaCaughtUp()
        val start = cluster.snapshot(eventId)

        cluster.pauseReplay()

        val lockWaitObserved = AtomicBoolean(false)
        val loserUpdated = CountDownLatch(1)
        val releaseLoser = CountDownLatch(1)
        val hook: (Int) -> Unit = { updatedRows ->
            if (updatedRows > 0) {
                lockWaitObserved.set(cluster.awaitCouponUpdateLockWaiters(expected = 1))
            } else {
                loserUpdated.countDown()
                releaseLoser.await(30, TimeUnit.SECONDS)
            }
        }
        serverA.afterCouponUpdate = hook
        serverB.afterCouponUpdate = hook

        val requests = listOf(userX to serverB, userY to serverA)
        val ready = CountDownLatch(requests.size)
        val go = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(requests.size)
        try {
            val futures =
                requests.map { (userId, server) ->
                    pool.submit<IssueResult> {
                        ready.countDown()
                        go.await()
                        server.issuer.issue(eventId, userId)
                    }
                }
            check(ready.await(10, TimeUnit.SECONDS)) { "스레드가 제시간에 준비되지 않았다" }
            go.countDown()

            check(loserUpdated.await(30, TimeUnit.SECONDS)) { "늦은 요청의 UPDATE가 끝나지 않았다" }
            val firstCommit = cluster.snapshot(eventId)
            releaseLoser.countDown()

            val responseX = futures[0].get(30, TimeUnit.SECONDS)
            val responseY = futures[1].get(30, TimeUnit.SECONDS)
            val secondResult = cluster.snapshot(eventId)
            val pauseState = cluster.replayPauseState()

            cluster.resumeReplay()
            val caughtUpLsn = cluster.awaitReplicaCaughtUp()
            val replicated = cluster.snapshot(eventId)

            println(
                buildString {
                    appendLine()
                    appendLine("── 프라이머리 1 + 레플리카 1 (${repetition.currentRepetition}/${repetition.totalRepetitions}) | 시작 수량 1 ──")
                    appendLine("  X(앱 서버 B): $responseX, Y(앱 서버 A): $responseY, 행 잠금 대기 관측: ${lockWaitObserved.get()}")
                    appendLine("  레플리카 재생 상태(둘째 요청 결과 시점): $pauseState, 복제 대기 LSN: $caughtUpLsn")
                    appendLine("  시점              | P remaining | P 발급 | R remaining | R 발급")
                    listOf("시작" to start, "첫 커밋" to firstCommit, "둘째 요청 결과" to secondResult, "복제 후" to replicated)
                        .forEach { (label, s) -> appendLine("  ${label.padEnd(16)} | ${s.row()}") }
                },
            )

            assertTrue(lockWaitObserved.get(), "늦은 요청이 프라이머리에서 행 잠금을 기다리는 것이 보여야 한다")
            assertEquals(listOf(IssueResult.ISSUED, IssueResult.SOLD_OUT), listOf(responseX, responseY).sorted(), "응답: X=$responseX, Y=$responseY")
            assertEquals(ClusterSnapshot(NodeCounts(1, 0), NodeCounts(1, 0)), start, "시작")
            assertEquals(ClusterSnapshot(NodeCounts(0, 1), NodeCounts(1, 0)), firstCommit, "첫 커밋")
            assertEquals(ClusterSnapshot(NodeCounts(0, 1), NodeCounts(1, 0)), secondResult, "둘째 요청 결과")
            assertEquals(ClusterSnapshot(NodeCounts(0, 1), NodeCounts(0, 1)), replicated, "복제 후")
        } finally {
            releaseLoser.countDown()
            serverA.afterCouponUpdate = {}
            serverB.afterCouponUpdate = {}
            pool.shutdownNow()
            cluster.resumeReplay()
        }
    }

    /**
     * 사용자 100명을 앱 서버 두 대에 반씩 나눠 동시에 발급한다. 기존 동시 요청 실행기를 그대로 쓴다.
     * 레플리카 재생은 멈추지 않는다(평소처럼 비동기로 따라온다). 시작 수량마다 5번 돈다.
     */
    @ParameterizedTest(name = "시작 수량 {0}, 동시 요청 100명, 앱 서버 2대")
    @ValueSource(ints = [1, 10])
    fun `사용자가 많아도 발급 건수는 시작 수량이고 레플리카도 복제 후 같은 값이 된다`(initialQuantity: Int) {
        val runner = ConcurrentIssueRunner(fixture)
        repeat(5) { round ->
            val result = runner.run(AppServerRouter(listOf(serverA, serverB)), eventId, initialQuantity, users = 100)
            cluster.awaitReplicaCaughtUp()
            val replicated = cluster.snapshot(eventId)
            println("  (${round + 1}/5) 복제 후 | ${replicated.row()}")

            assertTrue(result.errors.isEmpty(), "예외가 난 요청이 있다: ${result.errors.firstOrNull()}")
            assertEquals(initialQuantity, result.issuedResponses, "성공 응답 수")
            assertEquals(100 - initialQuantity, result.soldOutResponses, "매진 응답 수")
            val expected = NodeCounts(0, initialQuantity.toLong())
            assertEquals(ClusterSnapshot(expected, expected), replicated, "복제 후")
        }
    }

    private fun resetOnPrimary(quantity: Int) {
        fixture.reset()
        fixture.createEvent(eventId, quantity)
    }

    private fun ClusterSnapshot.row(): String =
        "${primary.remaining.toString().padStart(11)} | ${primary.issuedRows.toString().padStart(6)}" +
            " | ${replica.remaining.toString().padStart(11)} | ${replica.issuedRows.toString().padStart(6)}"
}
