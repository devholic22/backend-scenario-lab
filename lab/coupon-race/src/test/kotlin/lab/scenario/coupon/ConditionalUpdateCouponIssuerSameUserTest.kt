package lab.scenario.coupon

import lab.scenario.coupon.support.ConcurrentIssueRunner
import lab.scenario.coupon.support.CouponFixture
import lab.scenario.coupon.support.RaceTestConfiguration
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.dao.DuplicateKeyException
import org.testcontainers.junit.jupiter.Testcontainers

@SpringBootTest
@Import(RaceTestConfiguration::class)
@Testcontainers(disabledWithoutDocker = true)
class ConditionalUpdateCouponIssuerSameUserTest
    @Autowired
    constructor(
        private val issuer: ConditionalUpdateCouponIssuer,
        fixture: CouponFixture,
    ) {
        private val runner = ConcurrentIssueRunner(fixture)

        @Test
        fun `같은 사용자가 동시에 20번 요청하면 1장만 발급되고 나머지 차감은 롤백된다`() {
            val result =
                runner.run(issuer, eventId = 1L, initialQuantity = 10, users = 20, userIdOf = { 1L })

            assertEquals(1, result.issuedResponses, "성공 응답 수")
            assertEquals(0, result.soldOutResponses, "매진 응답 수")
            assertEquals(19, result.errors.size, "예외 수")
            assertTrue(result.errors.all { it is DuplicateKeyException }, "예외 종류: ${result.errors.map { it.javaClass.simpleName }.distinct()}")
            assertEquals(1L, result.issuedRows, "coupon_issue 건수")
            assertEquals(9, result.remaining, "최종 remaining")
        }
    }
