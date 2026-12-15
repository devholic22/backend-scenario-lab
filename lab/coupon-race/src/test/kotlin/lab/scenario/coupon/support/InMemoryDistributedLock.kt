package lab.scenario.coupon.support

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock

/**
 * 두 서버가 함께 보는 분산 락을 대신한다.
 *
 * 실험에서는 "서버" 두 대를 한 JVM 안의 객체 두 개로 흉내 내므로, 두 서버가 이 객체 하나를 같이 쓰게 하면
 * 서버 간 공유 잠금과 같은 효과가 난다. Redis 같은 외부 저장소 없이 키별 [ReentrantLock]으로 만든다.
 * 같은 스레드에서 잡고 풀어야 한다.
 */
class InMemoryDistributedLock {
    private val locks = ConcurrentHashMap<String, ReentrantLock>()

    fun lock(key: String) {
        locks.computeIfAbsent(key) { ReentrantLock() }.lock()
    }

    fun unlock(key: String) {
        locks.getValue(key).unlock()
        StepHooks.fire(Step.AFTER_LOCK_RELEASE)
    }

    /** [thread]가 [key] 잠금을 기다리는 중인지. 테스트에서 "잠금 대기" 상태를 확인하는 데 쓴다. */
    fun hasWaiter(
        key: String,
        thread: Thread,
    ): Boolean = locks[key]?.hasQueuedThread(thread) ?: false

    companion object {
        fun couponKey(eventId: Long): String = "coupon:$eventId"
    }
}
