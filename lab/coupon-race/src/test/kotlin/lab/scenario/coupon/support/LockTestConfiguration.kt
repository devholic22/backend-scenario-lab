package lab.scenario.coupon.support

import org.springframework.beans.factory.config.BeanPostProcessor
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.jdbc.core.simple.JdbcClient
import javax.sql.DataSource

/**
 * 잠금 실험용 테스트 설정. [RaceTestConfiguration]과 함께 import한다.
 *
 * - `coupon`을 읽는 SELECT 직후에 [Step.AFTER_COUPON_READ] 훅을 부르도록 DataSource를 감싼다.
 *   훅은 [StepHooks]로 건 스레드에서만 실행되므로, 걸지 않은 요청과 픽스처 조회에는 영향이 없다.
 * - 서버 2대가 함께 보는 잠금([InMemoryDistributedLock])과, 트랜잭션 프록시가 필요한
 *   [LockInsideTransactionCouponIssuer]를 빈으로 둔다.
 */
@TestConfiguration(proxyBeanMethods = false)
class LockTestConfiguration {
    @Bean
    fun stepHookDataSourcePostProcessor(): BeanPostProcessor =
        object : BeanPostProcessor {
            override fun postProcessAfterInitialization(
                bean: Any,
                beanName: String,
            ): Any = if (bean is DataSource) RaceWindowDataSource.wrap(bean) { StepHooks.fire(Step.AFTER_COUPON_READ) } else bean
        }

    @Bean
    fun inMemoryDistributedLock(): InMemoryDistributedLock = InMemoryDistributedLock()

    @Bean
    fun lockInsideTransactionCouponIssuer(
        jdbc: JdbcClient,
        lock: InMemoryDistributedLock,
    ): LockInsideTransactionCouponIssuer = LockInsideTransactionCouponIssuer(jdbc, lock)
}
