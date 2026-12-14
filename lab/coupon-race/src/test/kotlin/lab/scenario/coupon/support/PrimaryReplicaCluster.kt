package lab.scenario.coupon.support

import org.springframework.core.io.ClassPathResource
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.Network
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.images.builder.Transferable
import org.testcontainers.postgresql.PostgreSQLContainer
import java.time.Duration

/**
 * 쓰기 프라이머리 1대 + 읽기 전용 레플리카 1대(스트리밍 복제, 비동기).
 *
 * - 프라이머리에 `schema.sql`을 그대로 적용한다. 레플리카는 프라이머리를 `pg_basebackup`으로 떠서 시작하고,
 *   이후 WAL을 스트리밍으로 받아 재생한다. 스키마와 데이터는 복제로만 들어온다.
 * - 동기 복제 설정(`synchronous_standby_names`)을 두지 않으므로 프라이머리 커밋은 레플리카를 기다리지 않는다.
 * - [pauseReplay] / [resumeReplay]로 레플리카의 WAL 재생을 잠시 멈춰 "프라이머리에는 커밋됐지만 레플리카에는 아직 안 보이는" 구간을 고정한다.
 * - [awaitReplicaCaughtUp]은 프라이머리의 현재 WAL 위치까지 레플리카가 재생했는지 LSN으로 확인한다.
 */
class PrimaryReplicaCluster private constructor(
    private val network: Network,
    private val primaryContainer: PostgreSQLContainer,
    private val replicaContainer: GenericContainer<*>,
) : AutoCloseable {
    /** 앱 서버가 붙을 프라이머리 접속 정보. */
    val primaryJdbcUrl: String get() = primaryContainer.jdbcUrl
    val username: String get() = primaryContainer.username
    val password: String get() = primaryContainer.password

    /** 측정·관리용. 앱 서버의 커넥션 풀과 지연 훅을 거치지 않는다. */
    val primary: JdbcClient =
        JdbcClient.create(DriverManagerDataSource(primaryContainer.jdbcUrl, username, password))

    val replica: JdbcClient =
        JdbcClient.create(
            DriverManagerDataSource(
                "jdbc:postgresql://${replicaContainer.host}:${replicaContainer.getMappedPort(PORT)}/${primaryContainer.databaseName}",
                username,
                password,
            ),
        )

    fun pauseReplay() {
        replica.sql("SELECT pg_wal_replay_pause()").query().singleValue()
    }

    fun resumeReplay() {
        replica.sql("SELECT pg_wal_replay_resume()").query().singleValue()
    }

    fun replayPauseState(): String = replica.sql("SELECT pg_get_wal_replay_pause_state()").query(String::class.java).single()

    /** 프라이머리의 지금 WAL 위치를 레플리카가 재생할 때까지 기다리고, 그 LSN을 돌려준다. */
    fun awaitReplicaCaughtUp(timeout: Duration = Duration.ofSeconds(30)): String {
        val target = primary.sql("SELECT pg_current_wal_lsn()::text").query(String::class.java).single()
        val deadline = System.nanoTime() + timeout.toNanos()
        while (true) {
            val caughtUp =
                replica
                    .sql("SELECT pg_wal_lsn_diff(pg_last_wal_replay_lsn(), CAST(:target AS pg_lsn)) >= 0")
                    .param("target", target)
                    .query(Boolean::class.java)
                    .single()
            if (caughtUp) return target
            check(System.nanoTime() < deadline) { "레플리카가 $target 까지 재생하지 못했다 (재생 위치: ${replayLsn()})" }
            Thread.sleep(20)
        }
    }

    fun replayLsn(): String = replica.sql("SELECT pg_last_wal_replay_lsn()::text").query(String::class.java).single()

    /** 프라이머리 `pg_stat_replication`에 보이는 이 레플리카의 복제 상태. */
    fun replicationStatus(): ReplicationStatus =
        primary
            .sql("SELECT application_name, state, sync_state FROM pg_stat_replication WHERE application_name = :name")
            .param("name", REPLICA_NAME)
            .query { rs, _ -> ReplicationStatus(rs.getString("application_name"), rs.getString("state"), rs.getString("sync_state")) }
            .single()

    /**
     * 프라이머리에서 `UPDATE coupon`이 행 잠금을 기다리는 세션이 [expected]개 이상 보일 때까지 기다린다.
     * 시간 안에 보이면 true.
     */
    fun awaitCouponUpdateLockWaiters(
        expected: Int,
        timeout: Duration = Duration.ofSeconds(10),
    ): Boolean {
        val deadline = System.nanoTime() + timeout.toNanos()
        while (System.nanoTime() < deadline) {
            val waiters =
                primary
                    .sql("SELECT count(*) FROM pg_stat_activity WHERE wait_event_type = 'Lock' AND query ILIKE 'UPDATE coupon%'")
                    .query(Long::class.java)
                    .single()
            if (waiters >= expected) return true
            Thread.sleep(5)
        }
        return false
    }

    fun snapshot(eventId: Long): ClusterSnapshot = ClusterSnapshot(primary.counts(eventId), replica.counts(eventId))

    private fun JdbcClient.counts(eventId: Long): NodeCounts =
        NodeCounts(
            remaining =
                sql("SELECT remaining FROM coupon WHERE event_id = :eventId")
                    .param("eventId", eventId)
                    .query(Int::class.java)
                    .single(),
            issuedRows =
                sql("SELECT count(*) FROM coupon_issue WHERE event_id = :eventId")
                    .param("eventId", eventId)
                    .query(Long::class.java)
                    .single(),
        )

    override fun close() {
        replicaContainer.stop()
        primaryContainer.stop()
        network.close()
    }

    companion object {
        /** 공식 postgres 이미지. 마이너 버전까지 고정한다. */
        const val IMAGE = "postgres:18.7-alpine"
        const val REPLICA_NAME = "replica_1"
        private const val PRIMARY_ALIAS = "primary"
        private const val PORT = 5432

        /** 프라이머리 pg_hba에 복제 접속을 허용한다. 공식 이미지는 일반 접속(`all`)만 열어 둔다. */
        private val ALLOW_REPLICATION =
            """
            #!/bin/sh
            echo "host replication all all scram-sha-256" >> "${'$'}PGDATA/pg_hba.conf"
            """.trimIndent()

        /** 레플리카: 프라이머리를 통째로 떠 와서(standby.signal + primary_conninfo 포함) 읽기 전용으로 시작한다. */
        private val START_REPLICA =
            """
            set -e
            until pg_isready -h $PRIMARY_ALIAS -p $PORT -U "${'$'}PGUSER"; do sleep 0.2; done
            pg_basebackup -h $PRIMARY_ALIAS -p $PORT -U "${'$'}PGUSER" -D "${'$'}PGDATA" -R -X stream -C -S $REPLICA_NAME --checkpoint=fast
            exec postgres -c cluster_name=$REPLICA_NAME -c max_connections=200
            """.trimIndent()

        fun start(): PrimaryReplicaCluster {
            val network = Network.newNetwork()
            val primary =
                PostgreSQLContainer(IMAGE)
                    .withNetwork(network)
                    .withNetworkAliases(PRIMARY_ALIAS)
                    .withCommand("postgres", "-c", "max_connections=200")
                    .withCopyToContainer(Transferable.of(ALLOW_REPLICATION, 0b111_101_101), "/docker-entrypoint-initdb.d/10-allow-replication.sh")
            primary.start()

            // 스키마는 프라이머리에만 적용한다. 레플리카는 이 상태를 떠 가서 시작한다.
            ResourceDatabasePopulator(ClassPathResource("schema.sql"))
                .execute(DriverManagerDataSource(primary.jdbcUrl, primary.username, primary.password))

            val replica =
                GenericContainer(IMAGE)
                    .withNetwork(network)
                    .withExposedPorts(PORT)
                    .withEnv("PGUSER", primary.username)
                    .withEnv("PGPASSWORD", primary.password)
                    .withCreateContainerCmdModifier { it.withUser("postgres").withEntrypoint("sh", "-c", START_REPLICA) }
                    .waitingFor(
                        Wait
                            .forLogMessage(".*database system is ready to accept read-only connections.*\\s", 1)
                            .withStartupTimeout(Duration.ofMinutes(2)),
                    )
            replica.start()

            return PrimaryReplicaCluster(network, primary, replica)
        }
    }
}

data class ReplicationStatus(
    val applicationName: String,
    val state: String,
    val syncState: String,
)

data class NodeCounts(
    val remaining: Int,
    val issuedRows: Long,
)

data class ClusterSnapshot(
    val primary: NodeCounts,
    val replica: NodeCounts,
)
