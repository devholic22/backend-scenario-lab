package lab.scenario.coupon

import lab.scenario.coupon.support.CouponFixture
import lab.scenario.coupon.support.IssueThread
import lab.scenario.coupon.support.LockTestConfiguration
import lab.scenario.coupon.support.RaceTestConfiguration
import lab.scenario.coupon.support.Step
import lab.scenario.coupon.support.SynchronizedCouponFacade
import lab.scenario.coupon.support.awaitOrFail
import lab.scenario.coupon.support.awaitUntil
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.testcontainers.junit.jupiter.Testcontainers
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier

/**
 * 비교용 가정: [NaiveCouponIssuer]를 `@Synchronized` 퍼사드로 감싸면 서버 한 대에서는 막히지만,
 * 서버 2대(퍼사드 인스턴스 2개, 같은 DB)에서는 잠금이 공유되지 않아 초과 발급이 난다.
 *
 * 순서는 sleep이 아니라 신호로 강제한다. 시작 수량 1, user 1(A)과 user 2(B).
 */
@SpringBootTest
@Import(RaceTestConfiguration::class, LockTestConfiguration::class)
@Testcontainers(disabledWithoutDocker = true)
class SynchronizedFacadeMultiServerTest
    @Autowired
    constructor(
        private val issuer: NaiveCouponIssuer,
        private val fixture: CouponFixture,
    ) {
        private val eventId = 1L

        @BeforeEach
        fun setUp() {
            fixture.reset()
            fixture.createEvent(eventId, quantity = 1)
        }

        @Test
        fun `퍼사드가 서버마다 따로 있으면 둘 다 1을 읽고 둘 다 발급한다`() {
            val serverA = SynchronizedCouponFacade(issuer)
            val serverB = SynchronizedCouponFacade(issuer)
            // 두 요청이 각자의 퍼사드 안에서 SELECT를 마칠 때까지 서로 기다린 뒤 INSERT·UPDATE로 넘어간다.
            val bothRead = CyclicBarrier(2)
            val readHook = mapOf(Step.AFTER_COUPON_READ to { bothRead.awaitOrFail() })

            val a = IssueThread("server-A", readHook) { serverA.issue(eventId, userId = 1L) }.start()
            val b = IssueThread("server-B", readHook) { serverB.issue(eventId, userId = 2L) }.start()
            val resultA = a.await()
            val resultB = b.await()

            printResult("퍼사드 2개 (서버 2대)", resultA, resultB)
            assertEquals(IssueResult.ISSUED, resultA, "A 응답")
            assertEquals(IssueResult.ISSUED, resultB, "B 응답")
            assertEquals(-1, fixture.remaining(eventId), "커밋된 remaining")
            assertEquals(2L, fixture.issuedCount(eventId), "coupon_issue 건수")
        }

        @Test
        fun `퍼사드가 하나면 뒤 요청은 앞 요청이 커밋한 뒤에 읽고 매진으로 끝난다`() {
            val server = SynchronizedCouponFacade(issuer)
            val aRead = CountDownLatch(1)
            val bArrived = CountDownLatch(1)
            // A는 SELECT를 마친 뒤, B가 같은 퍼사드의 모니터 앞에서 막힐 때까지 기다렸다가 진행한다.
            val a =
                IssueThread(
                    "server-A",
                    mapOf(
                        Step.AFTER_COUPON_READ to {
                            aRead.countDown()
                            bArrived.awaitOrFail("B가 퍼사드 모니터에서 대기")
                        },
                    ),
                ) { server.issue(eventId, userId = 1L) }.start()
            aRead.awaitOrFail("A의 SELECT")

            val b = IssueThread("server-A-2nd") { server.issue(eventId, userId = 2L) }.start()
            awaitUntil("B가 퍼사드 모니터에서 대기") { b.thread.state == Thread.State.BLOCKED }
            bArrived.countDown()

            val resultA = a.await()
            val resultB = b.await()

            printResult("퍼사드 1개 (서버 1대)", resultA, resultB)
            assertEquals(IssueResult.ISSUED, resultA, "A 응답")
            assertEquals(IssueResult.SOLD_OUT, resultB, "B 응답")
            assertEquals(0, fixture.remaining(eventId), "커밋된 remaining")
            assertEquals(1L, fixture.issuedCount(eventId), "coupon_issue 건수")
        }

        private fun printResult(
            title: String,
            a: IssueResult,
            b: IssueResult,
        ) {
            println()
            println("[@Synchronized 퍼사드] $title, 시작 1")
            println("| A (user 1) | B (user 2) | remaining | coupon_issue 건수 |")
            println("| --- | --- | --- | --- |")
            println("| $a | $b | ${fixture.remaining(eventId)} | ${fixture.issuedCount(eventId)} |")
        }
    }
