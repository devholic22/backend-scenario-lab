package lab.scenario.coupon.support

import lab.scenario.coupon.CouponIssuer
import lab.scenario.coupon.IssueResult
import lab.scenario.coupon.NaiveCouponIssuer

/**
 * 비교용 가정 구현. 서버 간 공유 잠금을 트랜잭션 **밖에서** 잡고 푸는 퍼사드다.
 *
 * 잠금 획득 → [issuer] 호출(트랜잭션 프록시라 돌아올 때 커밋까지 끝남) → 잠금 해제.
 * 잠금이 커밋 뒤에 풀리므로, 다음 요청은 잠금을 잡은 뒤 앞 요청의 차감이 반영된 값을 읽는다.
 * 공유 잠금이 서버 사이를 줄 세우므로 `@Synchronized`는 필요 없다.
 */
class LockOutsideTransactionCouponIssuer(
    private val issuer: NaiveCouponIssuer,
    private val lock: InMemoryDistributedLock,
) : CouponIssuer {
    override fun issue(
        eventId: Long,
        userId: Long,
    ): IssueResult {
        val key = InMemoryDistributedLock.couponKey(eventId)
        lock.lock(key)
        try {
            return issuer.issue(eventId, userId)
        } finally {
            lock.unlock(key)
        }
    }
}
