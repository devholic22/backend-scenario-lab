package lab.scenario.coupon

import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Transactional

/**
 * 갱신 손실(Lost Update) 버전: 읽어 둔 남은 수량에서 1을 뺀 값을 그대로 덮어쓴다.
 * Naive와 같은 지점(coupon SELECT 직후)에 틈이 있지만, 차감을 DB의 최신 값이 아니라
 * 애플리케이션이 읽어 둔 값 기준으로 하므로 동시에 쓴 차감이 서로를 지운다.
 */
@Component
class ReadThenOverwriteCouponIssuer(
    private val jdbc: JdbcClient,
) : CouponIssuer {
    @Transactional
    override fun issue(
        eventId: Long,
        userId: Long,
    ): IssueResult {
        // TODO: 구현 - 남은 수량을 읽고, 남아 있으면 발급 기록을 남긴 뒤, 읽어 둔 값에서 1을 뺀 값으로 남은 수량을 덮어쓴다.
        val remainingCount = jdbc.sql("SELECT remaining FROM coupon WHERE event_id = :eventId")
            .param("eventId", eventId)
            .query(Int::class.java)
            .single()

        if (remainingCount > 0) {
            jdbc.sql("INSERT INTO coupon_issue (event_id, user_id) VALUES (:eventId, :userId)")
                .param("eventId", eventId)
                .param("userId", userId)
                .update()
            jdbc.sql("UPDATE coupon SET remaining = :remainingCount - 1 WHERE event_id = :eventId")
                .param("remainingCount", remainingCount)
                .param("eventId", eventId)
                .update()
            return IssueResult.ISSUED
        }
        return IssueResult.SOLD_OUT
    }
}
