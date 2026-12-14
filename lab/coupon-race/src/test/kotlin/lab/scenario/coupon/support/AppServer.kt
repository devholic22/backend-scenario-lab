package lab.scenario.coupon.support

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import lab.scenario.coupon.ConditionalUpdateCouponIssuer
import lab.scenario.coupon.CouponIssuer
import lab.scenario.coupon.IssueResult
import org.springframework.context.annotation.AnnotationConfigApplicationContext
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.annotation.EnableTransactionManagement
import java.lang.reflect.InvocationHandler
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.sql.Connection
import java.sql.PreparedStatement
import java.util.function.Supplier
import javax.sql.DataSource

/**
 * 프라이머리에 붙는 "앱 서버" 한 대를 흉내 낸다.
 *
 * - 서버마다 자기 커넥션 풀(HikariCP), 자기 스프링 컨텍스트, 자기 트랜잭션 매니저를 가진다.
 * - 발급 구현은 `src/main`의 [ConditionalUpdateCouponIssuer]를 그대로 쓰고, `@Transactional`도 스프링 프록시로 그대로 걸린다.
 * - [afterCouponUpdate]: `UPDATE coupon ...`이 실행된 직후, 커밋 전에 바뀐 행 수를 받아 호출된다.
 *   JDBC 계층에서만 동작하는 테스트 전용 훅이다. 기본은 아무것도 하지 않는다.
 */
class AppServer(
    val name: String,
    jdbcUrl: String,
    username: String,
    password: String,
    poolSize: Int,
) : AutoCloseable {
    @Volatile
    var afterCouponUpdate: (updatedRows: Int) -> Unit = {}

    private val pool =
        HikariDataSource(
            HikariConfig().apply {
                this.jdbcUrl = jdbcUrl
                this.username = username
                this.password = password
                maximumPoolSize = poolSize
                poolName = "app-server-$name"
            },
        )

    private val dataSource: DataSource = CouponUpdateHook.wrap(pool) { afterCouponUpdate(it) }

    private val context =
        AnnotationConfigApplicationContext().apply {
            registerBean("dataSource", DataSource::class.java, Supplier { dataSource })
            register(AppServerConfiguration::class.java, ConditionalUpdateCouponIssuer::class.java)
            refresh()
        }

    val issuer: ConditionalUpdateCouponIssuer = context.getBean(ConditionalUpdateCouponIssuer::class.java)

    override fun close() {
        context.close()
        pool.close()
    }
}

@Configuration(proxyBeanMethods = false)
@EnableTransactionManagement(proxyTargetClass = true)
class AppServerConfiguration {
    @Bean
    fun jdbcClient(dataSource: DataSource): JdbcClient = JdbcClient.create(dataSource)

    @Bean
    fun transactionManager(dataSource: DataSource): PlatformTransactionManager = DataSourceTransactionManager(dataSource)
}

/**
 * 사용자 번호로 앱 서버를 고른다. 사용자 i는 `servers[i % servers.size]`로 간다.
 * 로드 밸런서가 요청을 여러 앱 서버로 나누는 상황을 흉내 낸다.
 */
class AppServerRouter(
    private val servers: List<AppServer>,
) : CouponIssuer {
    override fun issue(
        eventId: Long,
        userId: Long,
    ): IssueResult = servers[(userId % servers.size).toInt()].issuer.issue(eventId, userId)
}

/**
 * `UPDATE coupon` 문이 실행된 직후에 콜백을 부르는 DataSource 래퍼.
 * [RaceWindowDataSource]와 같은 방식으로 SQL 문자열만 보고 동작한다. `coupon_issue` INSERT에는 걸리지 않는다.
 */
private object CouponUpdateHook {
    private val UPDATES_COUPON = Regex("""^\s*update\s+coupon\b""", RegexOption.IGNORE_CASE)
    private val EXECUTE_METHODS = setOf("executeUpdate", "executeLargeUpdate", "execute")

    fun wrap(
        target: DataSource,
        callback: (Int) -> Unit,
    ): DataSource =
        proxy(target, DataSource::class.java) { method, result, _ ->
            if (method.name == "getConnection") wrapConnection(result as Connection, callback) else result
        }

    private fun wrapConnection(
        connection: Connection,
        callback: (Int) -> Unit,
    ): Connection =
        proxy(connection, Connection::class.java) { method, result, args ->
            val sql = args?.firstOrNull() as? String
            if (method.name == "prepareStatement" && result is PreparedStatement && sql != null && UPDATES_COUPON.containsMatchIn(sql)) {
                wrapStatement(result, callback)
            } else {
                result
            }
        }

    private fun wrapStatement(
        statement: PreparedStatement,
        callback: (Int) -> Unit,
    ): PreparedStatement =
        proxy(statement, PreparedStatement::class.java) { method, result, _ ->
            if (method.name in EXECUTE_METHODS) callback((result as? Number)?.toInt() ?: statement.updateCount)
            result
        }

    private fun <T : Any> proxy(
        target: T,
        type: Class<T>,
        after: (Method, Any?, Array<Any?>?) -> Any?,
    ): T {
        val interfaces = (target.javaClass.allInterfaces() + type).distinct()
        val handler =
            InvocationHandler { _, method, args ->
                val result =
                    try {
                        method.invoke(target, *(args ?: emptyArray()))
                    } catch (e: InvocationTargetException) {
                        throw e.targetException
                    }
                after(method, result, args)
            }
        @Suppress("UNCHECKED_CAST")
        return Proxy.newProxyInstance(javaClass.classLoader, interfaces.toTypedArray(), handler) as T
    }

    private fun Class<*>.allInterfaces(): List<Class<*>> =
        generateSequence(this) { it.superclass }
            .flatMap { it.interfaces.asSequence() }
            .flatMap { sequenceOf(it) + it.allInterfaces() }
            .distinct()
            .toList()
}
