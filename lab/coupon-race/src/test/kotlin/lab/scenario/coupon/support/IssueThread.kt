package lab.scenario.coupon.support

import lab.scenario.coupon.IssueResult
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit

/** 순서를 강제하는 테스트에서 기다리는 상한. 넘으면 멈춘 채 두지 않고 실패시킨다. */
const val ORDER_TIMEOUT_SECONDS = 10L

/**
 * 요청 하나를 자기 스레드에서 실행한다. [hooks]는 그 스레드에만 걸린다.
 */
class IssueThread(
    name: String,
    hooks: Map<Step, () -> Unit> = emptyMap(),
    call: () -> IssueResult,
) {
    private val result = CompletableFuture<IssueResult>()
    val thread =
        Thread({
            runCatching { StepHooks.with(hooks, call) }
                .onSuccess { result.complete(it) }
                .onFailure { result.completeExceptionally(it) }
        }, name)

    fun start(): IssueThread = apply { thread.start() }

    fun await(): IssueResult = result.get(ORDER_TIMEOUT_SECONDS, TimeUnit.SECONDS)
}

fun CountDownLatch.awaitOrFail(what: String) {
    check(await(ORDER_TIMEOUT_SECONDS, TimeUnit.SECONDS)) { "${ORDER_TIMEOUT_SECONDS}초 안에 오지 않았다: $what" }
}

fun CyclicBarrier.awaitOrFail() {
    await(ORDER_TIMEOUT_SECONDS, TimeUnit.SECONDS)
}

/** [condition]이 참이 될 때까지 짧게 확인을 반복한다. 스레드 상태처럼 신호를 보낼 수 없는 것을 기다릴 때만 쓴다. */
fun awaitUntil(
    what: String,
    condition: () -> Boolean,
) {
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(ORDER_TIMEOUT_SECONDS)
    while (!condition()) {
        check(System.nanoTime() < deadline) { "${ORDER_TIMEOUT_SECONDS}초 안에 되지 않았다: $what" }
        Thread.sleep(1)
    }
}
