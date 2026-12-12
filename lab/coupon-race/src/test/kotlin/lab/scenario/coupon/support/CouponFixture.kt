package lab.scenario.coupon.support

import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Component

/**
 * 테스트 픽스처: 이벤트 쿠폰을 준비하고, 끝난 뒤 DB 상태를 측정한다.
 */
@Component
class CouponFixture(
    private val jdbc: JdbcClient,
) {
    fun reset() {
        jdbc.sql("TRUNCATE coupon_issue, coupon RESTART IDENTITY").update()
    }

    fun createEvent(
        eventId: Long,
        quantity: Int,
    ) {
        jdbc
            .sql("INSERT INTO coupon (event_id, total_quantity, remaining) VALUES (:eventId, :quantity, :quantity)")
            .param("eventId", eventId)
            .param("quantity", quantity)
            .update()
    }

    fun issuedCount(eventId: Long): Long =
        jdbc
            .sql("SELECT count(*) FROM coupon_issue WHERE event_id = :eventId")
            .param("eventId", eventId)
            .query(Long::class.java)
            .single()

    fun remaining(eventId: Long): Int =
        jdbc
            .sql("SELECT remaining FROM coupon WHERE event_id = :eventId")
            .param("eventId", eventId)
            .query(Int::class.java)
            .single()
}
