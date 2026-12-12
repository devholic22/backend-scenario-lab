package lab.scenario.coupon

import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Transactional

/**
 * "한 트랜잭션 안에 넣었으니 안전하다"고 믿은 버전.
 * 읽기 → 판단 → 발급 기록 → 차감을 한 트랜잭션에서 순서대로 한다.
 */
@Component
class NaiveCouponIssuer(
    private val jdbc: JdbcClient,
) : CouponIssuer {
    @Transactional
    override fun issue(
        eventId: Long,
        userId: Long,
    ): IssueResult {
        // TODO: 구현 - 남은 수량을 읽고, 남아 있으면 발급 기록을 남긴 뒤 남은 수량을 하나 줄인다.
        val remainingCount = jdbc.sql("SELECT remaining FROM coupon WHERE event_id = :eventId")
            .param("eventId", eventId)
            .query(Int::class.java)
            .single()
        if (remainingCount > 0) {
            jdbc.sql("INSERT INTO coupon_issue (event_id, user_id) VALUES (:eventId, :userId)")
                .param("eventId", eventId)
                .param("userId", userId)
                .update()
            jdbc.sql("UPDATE coupon SET remaining = remaining - 1 WHERE event_id = :eventId")
                .param("eventId", eventId)
                .update()
            return IssueResult.ISSUED
        }
        return IssueResult.SOLD_OUT
    }
}
