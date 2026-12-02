package al.infinitron.athena.spring.store

import al.infinitron.athena.KeyType
import al.infinitron.athena.geo.GeoInfo
import al.infinitron.athena.report.FlushBatch
import al.infinitron.athena.report.IncidentDelta
import al.infinitron.athena.report.LocatedDelta
import al.infinitron.athena.report.UsageDelta
import al.infinitron.athena.spring.AthenaProperties
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.TestInstance
import org.springframework.jdbc.core.simple.JdbcClient
import org.testcontainers.postgresql.PostgreSQLContainer
import org.testcontainers.utility.DockerImageName
import java.time.Duration
import java.time.Instant
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class JdbcAthenaStoreTest {

    private val postgres = PostgreSQLContainer(DockerImageName.parse("postgres:16")).apply { start() }
    private val storage = AthenaStorage(
        AthenaDataSource.create(AthenaProperties.DataSource(url = postgres.jdbcUrl, username = postgres.username, password = postgres.password), null),
        migrate = true,
    )
    private val store = JdbcAthenaStore(storage)
    private val jdbc = JdbcClient.create(storage.dataSource)
    private val t0 = Instant.parse("2026-12-02T10:00:00Z")

    @AfterAll
    fun stop() {
        storage.close()
        postgres.stop()
    }

    @BeforeEach
    fun clean() {
        store.write(batch()) // makes sure the schema exists
        jdbc.sql("TRUNCATE athena.incident, athena.limit_usage, athena.health").update()
    }

    private fun delta(id: UUID, isNew: Boolean, added: Long, lastSeen: Instant = t0, blockedUntil: Instant? = null) = IncidentDelta(
        id = id, isNew = isNew, kind = "RATE_LIMIT", rule = "auth-login", keyType = KeyType.IP, key = "203.0.113.7/32",
        ip = "203.0.113.7", userId = null, method = "POST", path = "/auth/login", reason = "over 20 per PT1M on auth-login",
        firstSeen = t0, lastSeen = lastSeen, addedCount = added, addedObserved = 0, blockedUntil = blockedUntil,
        details = mapOf("a" to "b"),
    )

    private val london = GeoInfo("GB", "United Kingdom", "England", "London", 51.5, -0.12, 50, 15169, "Google Inc.", null)

    private fun batch(
        incidents: List<LocatedDelta> = emptyList(),
        usage: List<UsageDelta> = emptyList(),
        dropped: Long = 0,
        now: Instant = t0,
    ) = FlushBatch(incidents, usage, dropped, now, Duration.ofMinutes(15))

    @Test
    fun `migrations create the athena schema with its own history`() {
        val tables = jdbc.sql("SELECT table_schema || '.' || table_name FROM information_schema.tables WHERE table_schema IN ('athena', 'public')")
            .query(String::class.java).list()
        assertTrue("athena.flyway_schema_history" in tables)
        assertTrue("athena.incident" in tables)
        assertTrue("public.flyway_schema_history" !in tables)
    }

    @Test
    fun `a new delta inserts, later deltas add to count`() {
        val id = UUID.randomUUID()
        store.write(batch(listOf(LocatedDelta(delta(id, isNew = true, added = 5), london))))
        store.write(batch(listOf(LocatedDelta(delta(id, isNew = false, added = 3, lastSeen = t0.plusSeconds(10)), null))))
        store.write(batch(listOf(LocatedDelta(delta(id, isNew = false, added = 2, lastSeen = t0.plusSeconds(20)), null))))

        val row = jdbc.sql("SELECT count, last_seen, city, host(ip) AS ip, details->>'a' AS a FROM athena.incident").query().singleRow()
        assertEquals(1, jdbc.sql("SELECT count(*) FROM athena.incident").query(Long::class.java).single())
        assertEquals(10L, row["count"])
        assertEquals("London", row["city"])
        assertEquals("203.0.113.7", row["ip"])
        assertEquals("b", row["a"])
        assertEquals(t0.plusSeconds(20), (row["last_seen"] as java.sql.Timestamp).toInstant())
    }

    @Test
    fun `usage merges - greatest peak and keys, summed counters`() {
        val hour = t0
        store.write(batch(usage = listOf(UsageDelta("search", hour, 0.4, 2, 1, 0))))
        store.write(batch(usage = listOf(UsageDelta("search", hour, 0.3, 3, 2, 5))))
        val row = jdbc.sql("SELECT peak_ratio, keys_over_80, would_block, blocked FROM athena.limit_usage").query().singleRow()
        assertEquals(0.4, row["peak_ratio"])
        assertEquals(3L, row["keys_over_80"])
        assertEquals(3L, row["would_block"])
        assertEquals(5L, row["blocked"])
    }

    @Test
    fun `dropped events are counted per hour`() {
        store.write(batch(dropped = 4))
        store.write(batch(dropped = 3, now = t0.plusSeconds(60)))
        assertEquals(7L, jdbc.sql("SELECT dropped FROM athena.health").query(Long::class.java).single())
    }

    @Test
    fun `quiet incidents are closed, ones still blocking stay open`() {
        val quiet = UUID.randomUUID()
        val blocking = UUID.randomUUID()
        store.write(
            batch(
                listOf(
                    LocatedDelta(delta(quiet, true, 5), null),
                    LocatedDelta(delta(blocking, true, 1, blockedUntil = t0.plus(Duration.ofHours(1))), null),
                ),
            ),
        )
        store.write(batch(now = t0.plus(Duration.ofMinutes(20))))

        fun closedAt(id: UUID) = jdbc.sql("SELECT closed_at FROM athena.incident WHERE id = :id").param("id", id).query().singleRow()["closed_at"]
        assertNotNull(closedAt(quiet))
        assertNull(closedAt(blocking))
    }

    @Test
    fun `the pool has two connections`() {
        assertEquals(2, storage.dataSource.maximumPoolSize)
        assertEquals("athena", storage.dataSource.poolName)
    }
}
