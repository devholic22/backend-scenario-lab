package lab.scenario.coupon

import lab.scenario.coupon.support.AutoCommitCouponIssuer
import lab.scenario.coupon.support.CouponFixture
import lab.scenario.coupon.support.RaceTestConfiguration
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.dao.DuplicateKeyException
import org.springframework.jdbc.core.simple.JdbcClient
import org.testcontainers.junit.jupiter.Testcontainers

/**
 * 비교용 가정: 차감(①)과 발급 기록(②)이 각각 자동 커밋되면,
 * 같은 사용자의 재요청만으로 "기록 없는 차감"이 남는다.
 *
 * 요청은 한 스레드에서 차례로 보낸다. 동시성이 아니라 커밋 경계 때문에 생기는 어긋남이다.
 */
@SpringBootTest
@Import(RaceTestConfiguration::class)
@Testcontainers(disabledWithoutDocker = true)
class AutoCommitIssueRecordMismatchTest
    @Autowired
    constructor(
        jdbc: JdbcClient,
        private val fixture: CouponFixture,
    ) {
        private val issuer = AutoCommitCouponIssuer(jdbc)
        private val eventId = 1L

        @BeforeEach
        fun setUp() {
            fixture.reset()
        }

        @Test
        fun `같은 사용자가 재요청하면 차감은 커밋되고 발급 기록만 실패한다`() {
            fixture.createEvent(eventId, quantity = 1000)
            val timeline = Timeline("시작 1000, user 1 발급 후 재요청")
            timeline.record("t0", "", "시작")

            assertEquals(IssueResult.ISSUED, issuer.issue(eventId, userId = 1L))
            timeline.record("t1~t2", "1", "① 차감 + ② 기록 성공")

            val error = runCatching { issuer.issue(eventId, userId = 1L) }.exceptionOrNull()
            timeline.record("t3~t4", "1 (재요청)", "① 차감 성공, ② ${error?.javaClass?.simpleName}")
            timeline.print()

            assertTrue(error is DuplicateKeyException, "예외 종류: ${error?.javaClass?.name}")
            assertTrue(
                error!!.message!!.contains("uk_coupon_issue_user_event"),
                "위반한 제약: ${error.message}",
            )
            assertEquals(998, fixture.remaining(eventId), "커밋된 remaining")
            assertEquals(1L, fixture.issuedCount(eventId), "coupon_issue 건수")
        }

        @Test
        fun `재고가 0이 된 뒤의 재요청은 차감도 기록도 하지 않고 매진으로 끝난다`() {
            fixture.createEvent(eventId, quantity = 1)
            val timeline = Timeline("시작 1, user 1 발급으로 재고 0 → user 1 재요청")
            timeline.record("t0", "", "시작")

            assertEquals(IssueResult.ISSUED, issuer.issue(eventId, userId = 1L))
            timeline.record("t1~t2", "1", "① 차감 + ② 기록 성공")

            val result = issuer.issue(eventId, userId = 1L)
            timeline.record("t3", "1 (재요청)", "① 0행 → ② 호출 안 함, $result")
            timeline.print()

            assertEquals(IssueResult.SOLD_OUT, result)
            assertEquals(0, fixture.remaining(eventId), "remaining")
            assertEquals(1L, fixture.issuedCount(eventId), "coupon_issue 건수")
        }

        @Test
        fun `시작 10에서 서로 다른 7명 발급과 재요청 3번이면 remaining 0, 기록 7건이 남는다`() {
            fixture.createEvent(eventId, quantity = 10)
            val timeline = Timeline("시작 10, user 1~7 발급 후 user 1~3 재요청, 끝에 user 1 한 번 더")
            timeline.record("t0", "", "시작")

            for (userId in 1L..7L) {
                assertEquals(IssueResult.ISSUED, issuer.issue(eventId, userId))
                timeline.record("user $userId", "$userId", "① 차감 + ② 기록 성공")
            }

            for (userId in 1L..3L) {
                val error = runCatching { issuer.issue(eventId, userId) }.exceptionOrNull()
                assertTrue(error is DuplicateKeyException, "예외 종류: ${error?.javaClass?.name}")
                timeline.record("재요청", "$userId (재요청)", "① 차감 성공, ② ${error?.javaClass?.simpleName}")
            }

            val afterSoldOut = issuer.issue(eventId, userId = 1L)
            timeline.record("재요청", "1 (재요청)", "① 0행 → ② 호출 안 함, $afterSoldOut")
            timeline.print()

            assertEquals(IssueResult.SOLD_OUT, afterSoldOut)
            assertEquals(0, fixture.remaining(eventId), "remaining (차감 10번)")
            assertEquals(7L, fixture.issuedCount(eventId), "coupon_issue 건수 (기록 7건)")
        }

        /** 시점마다 커밋된 remaining과 coupon_issue 건수를 읽어 표로 남긴다. */
        private inner class Timeline(
            private val title: String,
        ) {
            private val rows = mutableListOf<List<String>>()

            fun record(
                at: String,
                user: String,
                action: String,
            ) {
                rows += listOf(at, user, action, "${fixture.remaining(eventId)}", "${fixture.issuedCount(eventId)}")
            }

            fun print() {
                println()
                println("[자동 커밋 비교] $title")
                println("| 시점 | 요청 user_id | 하는 일 | remaining | coupon_issue 건수 |")
                println("| --- | --- | --- | --- | --- |")
                rows.forEach { println("| ${it.joinToString(" | ")} |") }
            }
        }
    }
