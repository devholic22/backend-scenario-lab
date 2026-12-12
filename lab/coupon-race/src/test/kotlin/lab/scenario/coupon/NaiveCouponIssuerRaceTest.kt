package lab.scenario.coupon

import lab.scenario.coupon.support.ConcurrentIssueRunner
import lab.scenario.coupon.support.CouponFixture
import lab.scenario.coupon.support.RaceTestConfiguration
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.testcontainers.junit.jupiter.Testcontainers

/**
 * 재현 실험: 한 트랜잭션 안에서 "조회하고 → 판단하고 → 차감하면" 초과 발급이 난다.
 * 이 테스트가 통과한다 = 버그가 재현됐다.
 */
@SpringBootTest
@Import(RaceTestConfiguration::class)
@Testcontainers(disabledWithoutDocker = true)
class NaiveCouponIssuerRaceTest
    @Autowired
    constructor(
        private val issuer: NaiveCouponIssuer,
        fixture: CouponFixture,
    ) {
        private val runner = ConcurrentIssueRunner(fixture)

        @ParameterizedTest(name = "시작 수량 {0}, 동시 요청 100명")
        @ValueSource(ints = [1, 10])
        fun `초과 발급이 재현된다`(initialQuantity: Int) {
            val result = runner.run(issuer, eventId = 1L, initialQuantity = initialQuantity, users = 100)

            assertTrue(
                result.issuedRows > initialQuantity || result.remaining < 0,
                "초과 발급이 재현되지 않았다: $result",
            )
        }
    }
