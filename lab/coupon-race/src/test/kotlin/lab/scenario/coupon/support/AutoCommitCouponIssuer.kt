package lab.scenario.coupon.support

import lab.scenario.coupon.CouponIssuer
import lab.scenario.coupon.IssueResult
import org.springframework.jdbc.core.simple.JdbcClient

/**
 * 비교용 가정 구현. 레포 구현이 아니다.
 *
 * [lab.scenario.coupon.ConditionalUpdateCouponIssuer]와 SQL은 같지만 `@Transactional`이 없다.
 * 그래서 ① 차감 UPDATE와 ② 발급 기록 INSERT가 문장마다 자동 커밋된다.
 * ②가 실패해도 이미 커밋된 ①은 되돌아가지 않는다.
 *
 * 다른 테스트의 컨텍스트에 끼어들지 않도록 빈으로 등록하지 않고, 테스트에서 직접 만든다.
 */
class AutoCommitCouponIssuer(
    private val jdbc: JdbcClient,
) : CouponIssuer {
    override fun issue(
        eventId: Long,
        userId: Long,
    ): IssueResult {
        // ① 차감: 이 문장만으로 자동 커밋된다.
        val issued =
            jdbc
                .sql("UPDATE coupon SET remaining = remaining - 1 WHERE event_id = :eventId AND remaining > 0")
                .param("eventId", eventId)
                .update()

        if (issued > 0) {
            // ② 발급 기록: ①과 별개로 자동 커밋된다. 실패해도 ①은 그대로 남는다.
            jdbc
                .sql("INSERT INTO coupon_issue (event_id, user_id) VALUES (:eventId, :userId)")
                .param("eventId", eventId)
                .param("userId", userId)
                .update()
            return IssueResult.ISSUED
        }
        return IssueResult.SOLD_OUT
    }
}
