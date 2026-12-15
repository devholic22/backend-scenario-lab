package lab.scenario.coupon.support

import java.lang.reflect.InvocationHandler
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.sql.Connection
import java.sql.Statement
import javax.sql.DataSource

/**
 * 테스트 전용 지연 훅. 핵심 로직(발급 메서드)은 건드리지 않고 JDBC 계층에서만 동작한다.
 *
 * `coupon` 테이블을 읽는 SELECT가 끝난 직후, 결과를 돌려주기 전에 [windowMillis]만큼 잠깐 멈춘다.
 * "읽은 시점"과 "쓰는 시점" 사이의 틈을 일부러 벌려, 타이밍 운에 기대지 않고도
 * 여러 요청이 같은 남은 수량을 읽게 만든다.
 *
 * - `coupon_issue`를 읽는 SELECT, INSERT, UPDATE에는 영향이 없다.
 * - 조건부 UPDATE 버전처럼 `coupon`을 SELECT하지 않는 구현에는 아무 일도 하지 않는다.
 * - 시스템 프로퍼티 `race.window.ms`로 조절한다. 0이면 끈다. 기본값은 [DEFAULT_WINDOW_MILLIS].
 * - 멈추는 대신 다른 일을 끼워 넣으려면 콜백을 받는 [wrap]을 쓴다. (예: [StepHooks]로 순서를 강제하는 테스트)
 */
object RaceWindowDataSource {
    const val DEFAULT_WINDOW_MILLIS = 50L

    private val READS_COUPON = Regex("""^\s*select\b.*\bfrom\s+coupon\b""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))

    fun windowMillis(): Long = System.getProperty("race.window.ms")?.toLongOrNull() ?: DEFAULT_WINDOW_MILLIS

    fun wrap(
        target: DataSource,
        windowMillis: Long,
    ): DataSource {
        if (windowMillis <= 0) return target
        return wrap(target) { Thread.sleep(windowMillis) }
    }

    /** `coupon`을 읽는 SELECT가 끝난 직후, 결과를 돌려주기 전에 [afterCouponRead]를 부른다. */
    fun wrap(
        target: DataSource,
        afterCouponRead: () -> Unit,
    ): DataSource =
        proxy(target, DataSource::class.java) { method, result, _ ->
            if (method.name == "getConnection") wrapConnection(result as Connection, afterCouponRead) else result
        }

    private fun wrapConnection(
        connection: Connection,
        afterCouponRead: () -> Unit,
    ): Connection =
        proxy(connection, Connection::class.java) { method, result, args ->
            if (method.name == "prepareStatement" && result is Statement) {
                wrapStatement(result, afterCouponRead, sql = args?.firstOrNull() as? String)
            } else if (method.name == "createStatement" && result is Statement) {
                wrapStatement(result, afterCouponRead, sql = null)
            } else {
                result
            }
        }

    private fun wrapStatement(
        statement: Statement,
        afterCouponRead: () -> Unit,
        sql: String?,
    ): Statement {
        val interfaces = statement.javaClass.allInterfaces().filter { Statement::class.java.isAssignableFrom(it) }
        val handler =
            InvocationHandler { _, method, args ->
                val result = invoke(statement, method, args)
                if (method.name == "executeQuery" || method.name == "execute") {
                    val executedSql = sql ?: args?.firstOrNull() as? String
                    if (executedSql != null && READS_COUPON.containsMatchIn(executedSql)) {
                        afterCouponRead()
                    }
                }
                result
            }
        return Proxy.newProxyInstance(javaClass.classLoader, interfaces.toTypedArray(), handler) as Statement
    }

    private fun <T : Any> proxy(
        target: T,
        type: Class<T>,
        after: (java.lang.reflect.Method, Any?, Array<Any?>?) -> Any?,
    ): T {
        val interfaces = (target.javaClass.allInterfaces() + type).distinct()
        val handler =
            InvocationHandler { _, method, args ->
                val result = invoke(target, method, args)
                after(method, result, args)
            }
        @Suppress("UNCHECKED_CAST")
        return Proxy.newProxyInstance(javaClass.classLoader, interfaces.toTypedArray(), handler) as T
    }

    private fun invoke(
        target: Any,
        method: java.lang.reflect.Method,
        args: Array<Any?>?,
    ): Any? =
        try {
            method.invoke(target, *(args ?: emptyArray()))
        } catch (e: InvocationTargetException) {
            throw e.targetException
        }

    private fun Class<*>.allInterfaces(): List<Class<*>> =
        generateSequence(this) { it.superclass }
            .flatMap { it.interfaces.asSequence() }
            .flatMap { sequenceOf(it) + it.allInterfaces() }
            .distinct()
            .toList()
}
