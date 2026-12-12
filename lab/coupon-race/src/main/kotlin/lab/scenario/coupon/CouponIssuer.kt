package lab.scenario.coupon

/**
 * 선착순 쿠폰 발급.
 *
 * 실험에서 바꾸는 변수는 이 인터페이스의 구현 하나뿐이다.
 * 스키마, 동시 요청 실행기, 측정 방법은 두 구현이 똑같이 쓴다.
 */
interface CouponIssuer {
    /**
     * [eventId] 이벤트의 쿠폰을 [userId] 사용자에게 한 장 발급한다.
     *
     * @return 발급했으면 [IssueResult.ISSUED], 남은 수량이 없어 발급하지 않았으면 [IssueResult.SOLD_OUT]
     */
    fun issue(
        eventId: Long,
        userId: Long,
    ): IssueResult
}

enum class IssueResult {
    ISSUED,
    SOLD_OUT,
}
