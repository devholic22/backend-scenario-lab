package lab.scenario.coupon.support

import lab.scenario.coupon.CouponIssuer
import lab.scenario.coupon.IssueResult
import lab.scenario.coupon.NaiveCouponIssuer

/**
 * 비교용 가정 구현. [NaiveCouponIssuer]를 `@Synchronized` 메서드로 감싼 퍼사드다.
 *
 * - 잠금은 이 퍼사드 **객체 하나**의 모니터다. 같은 객체를 거치는 요청끼리만 줄을 선다.
 * - [issuer]는 트랜잭션 프록시이므로, 호출이 돌아올 때는 커밋까지 끝나 있다. 그래서 모니터는 커밋 뒤에 풀린다.
 * - 서버 2대는 퍼사드 인스턴스 2개(같은 issuer 빈, 같은 DB)로 흉내 낸다. 서버마다 자기 퍼사드를 가지므로 잠금이 공유되지 않는다.
 */
class SynchronizedCouponFacade(
    private val issuer: NaiveCouponIssuer,
) : CouponIssuer {
    @Synchronized
    override fun issue(
        eventId: Long,
        userId: Long,
    ): IssueResult = issuer.issue(eventId, userId)
}
