package lab.scenario.coupon.support

import lab.scenario.coupon.CouponIssuer
import lab.scenario.coupon.IssueResult
import lab.scenario.coupon.NaiveCouponIssuer
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.transaction.annotation.Transactional

/**
 * 비교용 가정 구현. [NaiveCouponIssuer]와 SQL은 같고, 서버 간 공유 잠금을 `@Transactional` 메서드 **안에서** 잡고 푼다.
 *
 * 잠금은 판단에 쓰는 SELECT부터 UPDATE까지 감싼다. 문제는 해제 시점이다.
 * 트랜잭션 프록시는 메서드가 돌아온 뒤에 커밋하므로, 순서가 "finally에서 해제 → 메서드 반환 → 커밋"이 된다.
 * 잠금이 커밋보다 먼저 풀리고, 그 틈에 다음 요청이 잠금을 잡아 아직 커밋되지 않은 차감 이전 값을 읽을 수 있다.
 *
 * `@Transactional`이 프록시로 걸려야 하므로 [LockTestConfiguration]에서 빈으로 등록한다.
 */
open class LockInsideTransactionCouponIssuer(
    private val jdbc: JdbcClient,
    private val lock: InMemoryDistributedLock,
) : CouponIssuer {
    @Transactional
    override fun issue(
        eventId: Long,
        userId: Long,
    ): IssueResult {
        val key = InMemoryDistributedLock.couponKey(eventId)
        lock.lock(key)
        try {
            val remainingCount =
                jdbc
                    .sql("SELECT remaining FROM coupon WHERE event_id = :eventId")
                    .param("eventId", eventId)
                    .query(Int::class.java)
                    .single()
            if (remainingCount > 0) {
                jdbc
                    .sql("INSERT INTO coupon_issue (event_id, user_id) VALUES (:eventId, :userId)")
                    .param("eventId", eventId)
                    .param("userId", userId)
                    .update()
                jdbc
                    .sql("UPDATE coupon SET remaining = remaining - 1 WHERE event_id = :eventId")
                    .param("eventId", eventId)
                    .update()
                return IssueResult.ISSUED
            }
            return IssueResult.SOLD_OUT
        } finally {
            // 아직 커밋 전이다. 커밋은 이 메서드가 돌아온 뒤 트랜잭션 프록시가 한다.
            lock.unlock(key)
        }
    }
}
