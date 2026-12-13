package lab.scenario.coupon

import lab.scenario.coupon.support.NodeState
import lab.scenario.coupon.support.SpockCluster
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.testcontainers.junit.jupiter.Testcontainers

/**
 * 같은 coupon 행을 쓰기 노드 두 대가 각자 쓰고, 충돌을 last update wins로 푸는 구조에서
 * [ConditionalUpdateCouponIssuer]가 초과 발급하는지 확인한다.
 *
 * - 노드 두 대는 pgEdge Spock으로 실제 양방향 복제한다. LWW 규칙은 Spock이 적용한다. 테스트 코드가 흉내 내지 않는다.
 * - 두 노드 모두 시작 remaining 1, coupon_issue 0건.
 * - 구독을 잠시 멈춘 상태에서 사용자 X가 노드 A에서, 조금 뒤 사용자 Y가 노드 B에서 발급하고 둘 다 커밋한다.
 * - 구독을 다시 켜고 복제·충돌 해결이 끝난 뒤 두 노드를 비교한다.
 */
@Testcontainers(disabledWithoutDocker = true)
class ConditionalUpdateCouponIssuerMultiPrimaryLwwTest {
    private val eventId = 1L
    private val userX = 1L
    private val userY = 2L

    @Test
    fun `각 노드의 조건부 UPDATE가 둘 다 통과해 2장이 발급되고 LWW 복제 후 remaining은 0으로 맞춰진다`() {
        SpockCluster.start().use { cluster ->
            val a = cluster.nodeA
            val b = cluster.nodeB

            // 시작: A에서 쿠폰을 만들고 B까지 복제되기를 기다린다.
            a.jdbc
                .sql("INSERT INTO coupon (event_id, total_quantity, remaining) VALUES (:eventId, 1, 1)")
                .param("eventId", eventId)
                .update()
            cluster.awaitReplicated()
            val start = a.state(eventId) to b.state(eventId)
            assertEquals(NodeCounts(1, 0), start.first.counts(), "시작: 노드 A")
            assertEquals(NodeCounts(1, 0), start.second.counts(), "시작: 노드 B")

            // 상대 변경이 복제되기 전 구간을 만든다.
            cluster.pauseReplication()

            val responseX = a.issuer.issue(eventId, userX)
            val afterX = a.state(eventId) to b.state(eventId)

            // B가 조금 늦게 커밋하도록 간격을 둔다.
            Thread.sleep(100)
            val responseY = b.issuer.issue(eventId, userY)
            val afterY = a.state(eventId) to b.state(eventId)

            val xRow = a.issueRow(eventId, userX)
            val yRow = b.issueRow(eventId, userY)

            cluster.resumeReplication()
            cluster.awaitReplicated()
            val replicated = a.state(eventId) to b.state(eventId)

            println(
                buildString {
                    appendLine()
                    appendLine("── 멀티 프라이머리(Spock, last_update_wins) | 시작 수량 1 ──")
                    appendLine("  X(노드 A) 응답: $responseX, coupon_issue.id=${xRow.id}, 커밋 ${xRow.committedAt}")
                    appendLine("  Y(노드 B) 응답: $responseY, coupon_issue.id=${yRow.id}, 커밋 ${yRow.committedAt}")
                    appendLine("  시점        | A remaining | A 발급 | B remaining | B 발급")
                    listOf("시작" to start, "X 커밋 후" to afterX, "Y 커밋 후" to afterY, "복제 후" to replicated).forEach { (label, s) ->
                        appendLine(
                            "  ${label.padEnd(10)} | ${s.first.remaining.toString().padStart(11)} | ${s.first.issuedRows.toString().padStart(6)}" +
                                " | ${s.second.remaining.toString().padStart(11)} | ${s.second.issuedRows.toString().padStart(6)}",
                        )
                    }
                    appendLine("  복제 후 coupon 행 커밋 시각: A=${replicated.first.couponCommittedAt}, B=${replicated.second.couponCommittedAt}")
                    appendLine("  충돌 해결 기록: A=${a.resolutions()}, B=${b.resolutions()}")
                },
            )

            // 전제 확인: Y가 X보다 늦게 커밋했고, 두 노드의 발급 기록 PK가 겹치지 않는다.
            assertTrue(yRow.committedAt.isAfter(xRow.committedAt), "Y가 X보다 늦게 커밋해야 한다")
            assertTrue(yRow.id >= SpockCluster.NODE_B_ISSUE_ID_START && xRow.id < SpockCluster.NODE_B_ISSUE_ID_START, "노드별 PK 범위")

            // 복제 전: 각 노드는 자기 쓰기만 본다. 두 노드 모두 remaining 1을 보고 조건부 UPDATE를 통과했다.
            assertEquals(IssueResult.ISSUED, responseX, "X 응답")
            assertEquals(IssueResult.ISSUED, responseY, "Y 응답")
            assertEquals(NodeCounts(0, 1), afterX.first.counts(), "X 커밋 후: 노드 A")
            assertEquals(NodeCounts(1, 0), afterX.second.counts(), "X 커밋 후: 노드 B")
            assertEquals(NodeCounts(0, 1), afterY.first.counts(), "Y 커밋 후: 노드 A")
            assertEquals(NodeCounts(0, 1), afterY.second.counts(), "Y 커밋 후: 노드 B")

            // 복제 후: coupon 행은 늦게 커밋한 Y의 값(0)으로 두 노드가 맞춰지고, 발급 기록은 양쪽에 모두 들어간다.
            assertEquals(NodeCounts(0, 2), replicated.first.counts(), "복제 후: 노드 A")
            assertEquals(NodeCounts(0, 2), replicated.second.counts(), "복제 후: 노드 B")
            assertEquals(listOf(xRow.id, yRow.id), a.issuedIds(eventId), "복제 후: 노드 A의 발급 기록")
            assertEquals(listOf(xRow.id, yRow.id), b.issuedIds(eventId), "복제 후: 노드 B의 발급 기록")
            // 두 노드의 coupon 행이 모두 Y 트랜잭션의 커밋 시각을 가진다 = 늦게 커밋한 쪽 행이 남았다.
            assertEquals(yRow.committedAt, replicated.first.couponCommittedAt, "복제 후: 노드 A의 coupon 행은 Y의 것")
            assertEquals(yRow.committedAt, replicated.second.couponCommittedAt, "복제 후: 노드 B의 coupon 행은 Y의 것")
            // B는 늦게 도착한 A의 차감(더 이른 커밋)을 충돌로 보고 자기 행을 남겼다.
            // A 쪽(더 늦은 B의 행을 받아 덮어씀)은 실행해 보니 기록이 남지 않아 출력만 한다.
            assertEquals(listOf("public.coupon: update_update → keep_local"), b.resolutions(), "노드 B의 충돌 해결 기록")
        }
    }

    private data class NodeCounts(
        val remaining: Int,
        val issuedRows: Long,
    )

    private fun NodeState.counts() = NodeCounts(remaining, issuedRows)
}
