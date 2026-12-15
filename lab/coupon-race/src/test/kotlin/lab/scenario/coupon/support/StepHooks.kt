package lab.scenario.coupon.support

/** [StepHooks]가 끼어드는 지점. */
enum class Step {
    /** `coupon`을 읽는 SELECT가 끝난 직후 (JDBC 계층, [LockTestConfiguration]이 건다) */
    AFTER_COUPON_READ,

    /** [InMemoryDistributedLock.unlock]으로 잠금을 푼 직후 */
    AFTER_LOCK_RELEASE,
}

/**
 * 테스트 전용 순서 훅. 스레드마다 따로 건다.
 *
 * 두 요청의 순서를 시간(sleep)이 아니라 신호(CountDownLatch 등)로 강제하려고 쓴다.
 * 훅을 건 스레드에서만, 지점마다 한 번만 실행된다. 걸지 않은 스레드에서는 아무 일도 하지 않는다.
 */
object StepHooks {
    private val current = ThreadLocal<MutableMap<Step, () -> Unit>>()

    fun <T> with(
        hooks: Map<Step, () -> Unit>,
        block: () -> T,
    ): T {
        current.set(hooks.toMutableMap())
        try {
            return block()
        } finally {
            current.remove()
        }
    }

    fun fire(step: Step) {
        current.get()?.remove(step)?.invoke()
    }
}
