package lab.scenario.coupon

import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Transactional

/**
 * 고친 버전: 판단과 차감을 한 문장(조건부 UPDATE)으로 묶는다.
 */
@Component
class ConditionalUpdateCouponIssuer(
    private val jdbc: JdbcClient,
) : CouponIssuer {
    @Transactional
    override fun issue(
        eventId: Long,
        userId: Long,
    ): IssueResult {
        // TODO: 구현 - 남은 수량 확인과 차감을 한 문장으로 처리하고, 차감에 성공했을 때만 같은 트랜잭션에서 발급 기록을 남긴다.
        val issued = jdbc.sql("UPDATE coupon SET remaining = remaining - 1 WHERE event_id = :eventId AND remaining > 0")
            .param("eventId", eventId)
            .update()

        if (issued > 0) {
            jdbc.sql("INSERT INTO coupon_issue (event_id, user_id) VALUES (:eventId, :userId)")
                .param("eventId", eventId)
                .param("userId", userId)
                .update()
            return IssueResult.ISSUED
        }
        return IssueResult.SOLD_OUT
    }
}
