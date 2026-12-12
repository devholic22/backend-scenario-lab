package lab.scenario.coupon.support

import org.springframework.beans.factory.config.BeanPostProcessor
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.testcontainers.service.connection.ServiceConnection
import org.springframework.context.annotation.Bean
import org.testcontainers.postgresql.PostgreSQLContainer
import javax.sql.DataSource

/**
 * 실험용 PostgreSQL과 지연 훅을 붙이는 테스트 설정.
 *
 * - PostgreSQL 격리 수준은 기본값(Read Committed) 그대로 둔다.
 * - 동시 요청 100개 + 커넥션 풀 110개를 받을 수 있게 max_connections만 늘린다.
 */
@TestConfiguration(proxyBeanMethods = false)
class RaceTestConfiguration {
    @Bean
    @ServiceConnection
    fun postgres(): PostgreSQLContainer =
        PostgreSQLContainer("postgres:18-alpine")
            .withCommand("postgres", "-c", "max_connections=200")

    @Bean
    fun raceWindowDataSourcePostProcessor(): BeanPostProcessor =
        object : BeanPostProcessor {
            override fun postProcessAfterInitialization(
                bean: Any,
                beanName: String,
            ): Any = if (bean is DataSource) RaceWindowDataSource.wrap(bean, RaceWindowDataSource.windowMillis()) else bean
        }
}
