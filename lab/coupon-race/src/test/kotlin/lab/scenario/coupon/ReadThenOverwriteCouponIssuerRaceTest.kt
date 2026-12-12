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
 * 재현 실험: 읽어 둔 값으로 남은 수량을 덮어쓰면 갱신 손실(Lost Update)이 난다.
 * 발급 건수만큼 차감됐어야 할 remaining에서 차감 일부가 사라진다.
 *
 * - 발급 건수는 시작 수량을 넘는데(초과 발급) remaining은 음수가 되지 않는다.
 * - remaining은 어떤 요청이 읽은 값(1 이상, 시작 수량 이하)에서 1을 뺀 값이므로 0 이상, 시작 수량 - 1 이하에 머문다.
 *
 * 왜 그 값이 남는지(어느 요청의 쓰기가 남는지)는 README에 정리했다.
 * 동시 요청 실행기와 지연 훅은 다른 두 테스트와 똑같다. 바뀐 변수는 발급 구현 하나뿐이다.
 * 이 테스트가 통과한다 = 갱신 손실이 재현됐다.
 */
@SpringBootTest
@Import(RaceTestConfiguration::class)
@Testcontainers(disabledWithoutDocker = true)
class ReadThenOverwriteCouponIssuerRaceTest
    @Autowired
    constructor(
        private val issuer: ReadThenOverwriteCouponIssuer,
        fixture: CouponFixture,
    ) {
        private val runner = ConcurrentIssueRunner(fixture)

        @ParameterizedTest(name = "시작 수량 {0}, 동시 요청 100명")
        @ValueSource(ints = [1, 10])
        fun `차감 일부가 사라지는 갱신 손실이 재현된다`(initialQuantity: Int) {
            val result = runner.run(issuer, eventId = 1L, initialQuantity = initialQuantity, users = 100)

            assertTrue(result.issuedRows > initialQuantity, "초과 발급이 재현되지 않았다: $result")
            assertTrue(result.remaining >= 0, "remaining이 음수로 드러났다(갱신 손실이 아니라 Naive와 같은 현상): $result")
            assertTrue(
                result.remaining <= initialQuantity - 1,
                "remaining이 어떤 요청이 읽은 값 - 1의 범위를 벗어났다: $result",
            )
        }
    }
