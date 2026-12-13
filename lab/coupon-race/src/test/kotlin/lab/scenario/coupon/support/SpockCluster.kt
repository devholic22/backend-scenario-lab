package lab.scenario.coupon.support

import lab.scenario.coupon.ConditionalUpdateCouponIssuer
import org.springframework.context.annotation.AnnotationConfigApplicationContext
import org.springframework.context.annotation.Bean
import org.springframework.core.io.ClassPathResource
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.annotation.EnableTransactionManagement
import org.testcontainers.containers.Network
import org.testcontainers.postgresql.PostgreSQLContainer
import org.testcontainers.utility.DockerImageName
import java.time.Duration
import java.time.OffsetDateTime
import java.util.function.Supplier
import javax.sql.DataSource

/**
 * pgEdge Spock으로 묶은 쓰기 노드 두 대(멀티 프라이머리).
 *
 * - 두 노드 모두 `schema.sql`을 그대로 적용하고, 서로를 구독해 양방향으로 복제한다.
 * - 충돌 해결은 Spock의 `last_update_wins`(커밋 시각이 늦은 쪽 행이 남는다)다. 테스트 코드가 흉내 내지 않는다.
 * - `coupon_issue.id`는 노드별 시퀀스 범위를 나눠 PK가 겹치지 않게 한다. A는 1부터, B는 [NODE_B_ISSUE_ID_START]부터.
 * - [pauseReplication] / [resumeReplication]으로 구독을 잠시 멈춰 "상대 변경이 복제되기 전" 구간을 만든다.
 */
class SpockCluster private constructor(
    private val network: Network,
    val nodeA: SpockNode,
    val nodeB: SpockNode,
) : AutoCloseable {
    val nodes: List<SpockNode> get() = listOf(nodeA, nodeB)

    fun pauseReplication() {
        nodes.forEach { it.jdbc.sql("SELECT spock.sub_disable(:sub, true)").param("sub", it.subscription).query().singleValue() }
    }

    fun resumeReplication() {
        nodes.forEach { it.jdbc.sql("SELECT spock.sub_enable(:sub, true)").param("sub", it.subscription).query().singleValue() }
        awaitReplicating()
    }

    /** 각 노드의 현재 WAL 위치까지 상대 노드가 받아 적용했다고 확인할 때까지 기다린다. */
    fun awaitReplicated() {
        nodes.forEach { it.jdbc.sql("SELECT spock.wait_slot_confirm_lsn(NULL, NULL)").query().singleValue() }
    }

    private fun awaitReplicating() {
        val deadline = System.nanoTime() + Duration.ofSeconds(60).toNanos()
        while (true) {
            val statuses = nodes.map { it.subscriptionStatus() }
            if (statuses.all { it == "replicating" }) return
            check(System.nanoTime() < deadline) { "구독이 replicating 상태가 되지 않았다: $statuses" }
            Thread.sleep(100)
        }
    }

    override fun close() {
        nodes.forEach { it.close() }
        network.close()
    }

    companion object {
        /** 공식 pgEdge 이미지. PostgreSQL 18.7 + Spock 5.0.15, 빌드 번호까지 고정한다. */
        const val IMAGE = "ghcr.io/pgedge/pgedge-postgres:18.7-spock5.0.15-minimal-1"
        const val NODE_B_ISSUE_ID_START = 1_000_001L

        fun start(): SpockCluster {
            val network = Network.newNetwork()
            val a = SpockNode.start(network, name = "node_a", alias = "node-a", peerSubscription = "sub_a_from_b")
            val b = SpockNode.start(network, name = "node_b", alias = "node-b", peerSubscription = "sub_b_from_a")
            b.jdbc.sql("ALTER SEQUENCE coupon_issue_id_seq RESTART WITH $NODE_B_ISSUE_ID_START").update()

            a.subscribeTo(b)
            b.subscribeTo(a)
            return SpockCluster(network, a, b).also { it.awaitReplicating() }
        }
    }
}

class SpockNode private constructor(
    val name: String,
    private val alias: String,
    val subscription: String,
    private val container: PostgreSQLContainer,
) : AutoCloseable {
    val dataSource: DataSource =
        DriverManagerDataSource(container.jdbcUrl, container.username, container.password)
    val jdbc: JdbcClient = JdbcClient.create(dataSource)

    private val issuerContext =
        AnnotationConfigApplicationContext().apply {
            registerBean("dataSource", DataSource::class.java, Supplier { dataSource })
            register(NodeIssuerConfiguration::class.java, ConditionalUpdateCouponIssuer::class.java)
            refresh()
        }

    /** 이 노드에 붙은 발급 구현. `src/main`의 클래스를 그대로 쓰고, `@Transactional`도 스프링 프록시로 그대로 걸린다. */
    val issuer: ConditionalUpdateCouponIssuer = issuerContext.getBean(ConditionalUpdateCouponIssuer::class.java)

    /** 컨테이너 네트워크 안에서 다른 노드가 이 노드에 붙을 때 쓰는 주소. */
    private val internalDsn: String
        get() = "host=$alias port=5432 dbname=${container.databaseName} user=${container.username} password=${container.password}"

    fun subscribeTo(provider: SpockNode) {
        jdbc
            .sql("SELECT spock.sub_create(:sub, :dsn, ARRAY['default'], false, false)")
            .param("sub", subscription)
            .param("dsn", provider.internalDsn)
            .query()
            .singleValue()
    }

    fun subscriptionStatus(): String =
        jdbc
            .sql("SELECT status FROM spock.sub_show_status(:sub)")
            .param("sub", subscription)
            .query(String::class.java)
            .single()

    fun state(eventId: Long): NodeState =
        jdbc
            .sql(
                """
                SELECT c.remaining,
                       (SELECT count(*) FROM coupon_issue i WHERE i.event_id = c.event_id) AS issued_rows,
                       pg_xact_commit_timestamp(c.xmin) AS coupon_committed_at
                FROM coupon c WHERE c.event_id = :eventId
                """.trimIndent(),
            ).param("eventId", eventId)
            .query { rs, _ ->
                NodeState(
                    remaining = rs.getInt("remaining"),
                    issuedRows = rs.getLong("issued_rows"),
                    couponCommittedAt = rs.getObject("coupon_committed_at", OffsetDateTime::class.java),
                )
            }.single()

    /** 이 노드에서 커밋된 발급 기록의 (id, 커밋 시각). 다른 노드에서 복제돼 온 행이면 커밋 시각은 원래 노드의 것이다. */
    fun issueRow(
        eventId: Long,
        userId: Long,
    ): IssueRow =
        jdbc
            .sql("SELECT id, pg_xact_commit_timestamp(xmin) AS committed_at FROM coupon_issue WHERE event_id = :eventId AND user_id = :userId")
            .param("eventId", eventId)
            .param("userId", userId)
            .query { rs, _ -> IssueRow(rs.getLong("id"), rs.getObject("committed_at", OffsetDateTime::class.java)) }
            .single()

    fun issuedIds(eventId: Long): List<Long> =
        jdbc
            .sql("SELECT id FROM coupon_issue WHERE event_id = :eventId ORDER BY id")
            .param("eventId", eventId)
            .query { rs, _ -> rs.getLong("id") }
            .list()

    /** `spock.save_resolutions = on`으로 남긴 충돌 해결 기록. */
    fun resolutions(): List<String> =
        jdbc
            .sql("SELECT relname, conflict_type, conflict_resolution FROM spock.resolutions ORDER BY id")
            .query { rs, _ -> "${rs.getString(1)}: ${rs.getString(2)} → ${rs.getString(3)}" }
            .list()

    override fun close() {
        issuerContext.close()
        container.stop()
    }

    companion object {
        fun start(
            network: Network,
            name: String,
            alias: String,
            peerSubscription: String,
        ): SpockNode {
            val container =
                PostgreSQLContainer(DockerImageName.parse(SpockCluster.IMAGE).asCompatibleSubstituteFor("postgres"))
                    .withNetwork(network)
                    .withNetworkAliases(alias)
                    .withCommand(
                        "postgres",
                        // 이 이미지는 기본값이 localhost라서, 상대 노드가 붙을 수 있게 연다.
                        "-c", "listen_addresses=*",
                        // 기본값은 로그를 파일로 보낸다. Testcontainers가 준비 완료 로그를 볼 수 있게 표준 출력으로 돌린다.
                        "-c", "logging_collector=off",
                        "-c", "wal_level=logical",
                        "-c", "shared_preload_libraries=spock",
                        // PostgreSQL 18.7부터 신뢰하는 출력 플러그인만 복제 슬롯에 쓸 수 있다.
                        "-c", "output_plugin_libraries=pgoutput,test_decoding,spock_output",
                        // last_update_wins는 커밋 시각으로 판단하므로 커밋 시각 기록이 켜져 있어야 한다.
                        "-c", "track_commit_timestamp=on",
                        "-c", "spock.conflict_resolution=last_update_wins",
                        "-c", "spock.save_resolutions=on",
                        "-c", "max_worker_processes=20",
                        "-c", "max_replication_slots=10",
                        "-c", "max_wal_senders=10",
                    )
            container.start()

            val dataSource = DriverManagerDataSource(container.jdbcUrl, container.username, container.password)
            val jdbc = JdbcClient.create(dataSource)
            jdbc.sql("CREATE EXTENSION spock").update()
            ResourceDatabasePopulator(ClassPathResource("schema.sql")).execute(dataSource)
            jdbc
                .sql("SELECT spock.node_create(:name, :dsn)")
                .param("name", name)
                .param("dsn", "host=$alias port=5432 dbname=${container.databaseName} user=${container.username} password=${container.password}")
                .query()
                .singleValue()
            jdbc.sql("SELECT spock.repset_add_all_tables('default', ARRAY['public'])").query().singleValue()
            return SpockNode(name, alias, peerSubscription, container)
        }
    }
}

/**
 * 노드마다 따로 띄우는 작은 스프링 컨텍스트의 설정. `@Transactional`이 실제 운영 코드와 같은 방식으로 걸리게 한다.
 *
 * `@Configuration`을 붙이지 않는다. 붙이면 다른 테스트의 `@SpringBootTest`가 컴포넌트 스캔으로 이 설정까지 읽어
 * 트랜잭션 매니저가 두 개가 된다. [AnnotationConfigApplicationContext.register]로 직접 넣을 때만 쓰인다.
 * 프록시 방식은 스프링 부트 기본값과 같은 클래스 기반(CGLIB)으로 맞춘다.
 */
@EnableTransactionManagement(proxyTargetClass = true)
class NodeIssuerConfiguration {
    @Bean
    fun jdbcClient(dataSource: DataSource): JdbcClient = JdbcClient.create(dataSource)

    @Bean
    fun transactionManager(dataSource: DataSource): PlatformTransactionManager = DataSourceTransactionManager(dataSource)
}

data class NodeState(
    val remaining: Int,
    val issuedRows: Long,
    /** coupon 행을 마지막으로 바꾼 트랜잭션의 커밋 시각. 복제로 덮어쓴 행이면 원래 노드의 커밋 시각이다. */
    val couponCommittedAt: OffsetDateTime?,
)

data class IssueRow(
    val id: Long,
    val committedAt: OffsetDateTime,
)
