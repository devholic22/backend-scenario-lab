package lab.scenario.coupon

import lab.scenario.coupon.support.ConcurrentIssueRunner
import lab.scenario.coupon.support.CouponFixture
import lab.scenario.coupon.support.RaceTestConfiguration
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.testcontainers.junit.jupiter.Testcontainers

/**
 * 고친 버전: 판단과 차감을 조건부 UPDATE 한 문장으로 묶으면 정확히 시작 수량만큼만 나간다.
 * 동시 요청 실행기와 지연 훅은 Naive 테스트와 똑같다. 바뀐 변수는 발급 구현 하나뿐이다.
 */
@SpringBootTest
@Import(RaceTestConfiguration::class)
@Testcontainers(disabledWithoutDocker = true)
class ConditionalUpdateCouponIssuerRaceTest
    @Autowired
    constructor(
        private val issuer: ConditionalUpdateCouponIssuer,
        fixture: CouponFixture,
    ) {
        private val runner = ConcurrentIssueRunner(fixture)

        @ParameterizedTest(name = "시작 수량 {0}, 동시 요청 100명")
        @ValueSource(ints = [1, 10])
        fun `시작 수량만큼만 발급된다`(initialQuantity: Int) {
            val result = runner.run(issuer, eventId = 1L, initialQuantity = initialQuantity, users = 100)

            assertTrue(result.errors.isEmpty(), "예외가 난 요청이 있다: ${result.errors.firstOrNull()}")
            assertEquals(initialQuantity, result.issuedResponses, "성공 응답 수")
            assertEquals(initialQuantity.toLong(), result.issuedRows, "coupon_issue 건수")
            assertEquals(0, result.remaining, "최종 remaining")
            assertEquals(100 - initialQuantity, result.soldOutResponses, "매진 응답 수")
        }
    }
