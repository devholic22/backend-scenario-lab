package lab.scenario.coupon

import lab.scenario.coupon.support.CouponFixture
import lab.scenario.coupon.support.InMemoryDistributedLock
import lab.scenario.coupon.support.IssueThread
import lab.scenario.coupon.support.LockInsideTransactionCouponIssuer
import lab.scenario.coupon.support.LockOutsideTransactionCouponIssuer
import lab.scenario.coupon.support.LockTestConfiguration
import lab.scenario.coupon.support.RaceTestConfiguration
import lab.scenario.coupon.support.Step
import lab.scenario.coupon.support.awaitOrFail
import lab.scenario.coupon.support.awaitUntil
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.transaction.support.TransactionSynchronizationManager
import org.testcontainers.junit.jupiter.Testcontainers
import java.util.concurrent.CountDownLatch

/**
 * 비교용 가정: 서버 간 공유 잠금(분산 락)을 SELECT부터 UPDATE까지 감싸도, 커밋보다 먼저 풀면 초과 발급이 난다.
 *
 * 두 경우 모두 같은 순서를 강제한다. 시작 수량 1, user 1(A)과 user 2(B).
 * 1. A가 잠금을 잡고 SELECT를 마친다. B는 같은 잠금을 기다린다.
 * 2. A가 잠금을 푼 직후 멈춘다. B가 잠금을 잡고 SELECT를 마칠 때까지 A는 진행하지 않는다.
 * 3. A와 B가 나머지를 마친다.
 *
 * 차이는 2의 "잠금을 푼 직후"가 A의 커밋 전이냐 뒤냐 하나다.
 */
@SpringBootTest
@Import(RaceTestConfiguration::class, LockTestConfiguration::class)
@Testcontainers(disabledWithoutDocker = true)
class LockReleaseTimingTest
    @Autowired
    constructor(
        private val lockInside: LockInsideTransactionCouponIssuer,
        naive: NaiveCouponIssuer,
        private val lock: InMemoryDistributedLock,
        private val fixture: CouponFixture,
    ) {
        private val lockOutside = LockOutsideTransactionCouponIssuer(naive, lock)
        private val eventId = 1L

        @BeforeEach
        fun setUp() {
            fixture.reset()
            fixture.createEvent(eventId, quantity = 1)
        }

        @Test
        fun `트랜잭션 안에서 잠금을 풀면 다음 요청이 이전 커밋 값 1을 읽고 둘 다 발급한다`() {
            val run = runInOrder(lockInside)

            run.print("트랜잭션 안에서 해제 (커밋 전)")
            assertEquals(true, run.transactionActiveAtRelease, "A가 잠금을 풀 때 트랜잭션이 아직 열려 있어야 한다")
            assertEquals(IssueResult.ISSUED, run.a, "A 응답")
            assertEquals(IssueResult.ISSUED, run.b, "B 응답")
            assertEquals(-1, fixture.remaining(eventId), "커밋된 remaining")
            assertEquals(2L, fixture.issuedCount(eventId), "coupon_issue 건수")
        }

        @Test
        fun `트랜잭션 밖에서 커밋한 뒤 잠금을 풀면 다음 요청은 0을 읽고 매진으로 끝난다`() {
            val run = runInOrder(lockOutside)

            run.print("트랜잭션 밖에서 해제 (커밋 후)")
            assertEquals(false, run.transactionActiveAtRelease, "A가 잠금을 풀 때 트랜잭션은 이미 끝나 있어야 한다")
            assertEquals(IssueResult.ISSUED, run.a, "A 응답")
            assertEquals(IssueResult.SOLD_OUT, run.b, "B 응답")
            assertEquals(0, fixture.remaining(eventId), "커밋된 remaining")
            assertEquals(1L, fixture.issuedCount(eventId), "coupon_issue 건수")
        }

        private fun runInOrder(issuer: CouponIssuer): OrderedRun {
            val key = InMemoryDistributedLock.couponKey(eventId)
            val aRead = CountDownLatch(1)
            val bWaiting = CountDownLatch(1)
            val bRead = CountDownLatch(1)
            var transactionActiveAtRelease: Boolean? = null

            val a =
                IssueThread(
                    "server-A",
                    mapOf(
                        // t0–t1: A는 잠금을 쥔 채 SELECT를 마치고, B가 잠금 대기에 들어갈 때까지 기다린다.
                        Step.AFTER_COUPON_READ to {
                            aRead.countDown()
                            bWaiting.awaitOrFail("B의 잠금 대기")
                        },
                        // t2–t3: A는 잠금을 푼 직후 멈추고, B가 잠금을 잡아 SELECT를 마칠 때까지 기다린다.
                        Step.AFTER_LOCK_RELEASE to {
                            transactionActiveAtRelease = TransactionSynchronizationManager.isActualTransactionActive()
                            bRead.awaitOrFail("B의 SELECT")
                        },
                    ),
                ) { issuer.issue(eventId, userId = 1L) }.start()
            aRead.awaitOrFail("A의 SELECT")

            val b =
                IssueThread(
                    "server-B",
                    mapOf(Step.AFTER_COUPON_READ to { bRead.countDown() }),
                ) { issuer.issue(eventId, userId = 2L) }.start()
            awaitUntil("B의 잠금 대기") { lock.hasWaiter(key, b.thread) }
            bWaiting.countDown()

            val resultA = a.await()
            val resultB = b.await()
            return OrderedRun(resultA, resultB, transactionActiveAtRelease)
        }

        private data class OrderedRun(
            val a: IssueResult,
            val b: IssueResult,
            val transactionActiveAtRelease: Boolean?,
        )

        private fun OrderedRun.print(title: String) {
            println()
            println("[공유 잠금] $title, 시작 1")
            println("| A (user 1) | B (user 2) | A 해제 때 트랜잭션 | remaining | coupon_issue 건수 |")
            println("| --- | --- | --- | --- | --- |")
            val txState = if (transactionActiveAtRelease == true) "열림" else "끝남"
            println("| $a | $b | $txState | ${fixture.remaining(eventId)} | ${fixture.issuedCount(eventId)} |")
        }
    }
