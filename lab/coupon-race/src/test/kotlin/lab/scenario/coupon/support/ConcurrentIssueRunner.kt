package lab.scenario.coupon.support

import lab.scenario.coupon.CouponIssuer
import lab.scenario.coupon.IssueResult
import org.junit.jupiter.api.Assumptions
import org.springframework.util.ClassUtils
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 서로 다른 사용자 [users]명이 한꺼번에 출발해 같은 이벤트 쿠폰을 요청하게 하는 동시 요청 실행기.
 *
 * 1. 스레드를 모두 띄우고 각자 준비 완료 신호를 보낼 때까지 기다린다.
 * 2. 출발 신호(CountDownLatch) 하나로 동시에 [CouponIssuer.issue]를 호출한다.
 * 3. 응답과 DB 상태를 모아 [RaceResult]로 돌려준다.
 *
 * 발급 메서드가 아직 비어 있으면(TODO) 테스트를 실패가 아닌 skip으로 처리한다.
 */
class ConcurrentIssueRunner(
    private val fixture: CouponFixture,
) {
    fun run(
        issuer: CouponIssuer,
        eventId: Long,
        initialQuantity: Int,
        users: Int,
        userIdOf: (Int) -> Long = { it.toLong() },
    ): RaceResult {
        fixture.reset()
        fixture.createEvent(eventId, initialQuantity)

        val ready = CountDownLatch(users)
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(users)
        try {
            val futures =
                (1..users).map { i ->
                    val userId = userIdOf(i)
                    pool.submit<Result<IssueResult>> {
                        ready.countDown()
                        start.await()
                        runCatching { issuer.issue(eventId, userId) }
                    }
                }
            check(ready.await(30, TimeUnit.SECONDS)) { "스레드가 제시간에 준비되지 않았다" }
            start.countDown()

            val outcomes = futures.map { it.get(60, TimeUnit.SECONDS) }
            val errors = outcomes.mapNotNull { it.exceptionOrNull() }
            Assumptions.assumeFalse(
                errors.any { it.isNotImplemented() },
                "${ClassUtils.getUserClass(issuer).simpleName}.issue is not implemented yet",
            )

            return RaceResult(
                issuer = ClassUtils.getUserClass(issuer).simpleName,
                initialQuantity = initialQuantity,
                requests = users,
                issuedResponses = outcomes.count { it.getOrNull() == IssueResult.ISSUED },
                soldOutResponses = outcomes.count { it.getOrNull() == IssueResult.SOLD_OUT },
                errors = errors,
                issuedRows = fixture.issuedCount(eventId),
                remaining = fixture.remaining(eventId),
            ).also { println(it.toTable()) }
        } finally {
            pool.shutdownNow()
        }
    }

    private fun Throwable.isNotImplemented(): Boolean = generateSequence(this) { it.cause }.any { it is NotImplementedError }
}

data class RaceResult(
    val issuer: String,
    val initialQuantity: Int,
    val requests: Int,
    /** 발급 성공(ISSUED) 응답 수 */
    val issuedResponses: Int,
    /** 매진(SOLD_OUT) 응답 수 */
    val soldOutResponses: Int,
    /** 예외로 끝난 요청 */
    val errors: List<Throwable>,
    /** coupon_issue 건수 */
    val issuedRows: Long,
    /** 최종 coupon.remaining */
    val remaining: Int,
) {
    fun toTable(): String =
        buildString {
            appendLine()
            appendLine("── $issuer | 시작 수량 $initialQuantity, 동시 요청 $requests ──")
            appendLine("  성공 응답       : $issuedResponses")
            appendLine("  매진 응답       : $soldOutResponses")
            appendLine(
                "  예외            : ${errors.size}${errors.firstOrNull()?.let { " (예: ${it.javaClass.simpleName}: ${it.message})" } ?: ""}",
            )
            appendLine("  coupon_issue 건수: $issuedRows")
            appendLine("  최종 remaining  : $remaining")
        }
}
