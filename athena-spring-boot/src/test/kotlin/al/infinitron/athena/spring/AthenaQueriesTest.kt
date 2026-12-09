package al.infinitron.athena.spring

import al.infinitron.athena.KeyType
import al.infinitron.athena.geo.GeoInfo
import al.infinitron.athena.report.FlushBatch
import al.infinitron.athena.report.IncidentDelta
import al.infinitron.athena.report.LocatedDelta
import al.infinitron.athena.report.ReportingWorker
import al.infinitron.athena.report.UsageDelta
import al.infinitron.athena.spring.store.AthenaStorage
import al.infinitron.athena.spring.store.JdbcAthenaStore
import al.infinitron.athena.spring.testapp.Postgres
import al.infinitron.athena.spring.testapp.TestApp
import org.junit.jupiter.api.BeforeEach
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.jdbc.core.simple.JdbcClient
import java.time.Duration
import java.time.Instant
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@SpringBootTest(classes = [TestApp::class, Postgres::class], properties = ["spring.autoconfigure.exclude="])
class AthenaQueriesTest {

    @Autowired lateinit var store: JdbcAthenaStore
    @Autowired lateinit var storage: AthenaStorage
    @Autowired lateinit var queries: AthenaQueries
    @Autowired lateinit var worker: ReportingWorker

    private val now = Instant.now()
    private val jdbc get() = JdbcClient.create(storage.dataSource)

    @BeforeEach
    fun clean() {
        worker.flushNow()
        jdbc.sql("TRUNCATE athena.incident, athena.limit_usage, athena.health").update()
    }

    private val london = GeoInfo("GB", "United Kingdom", "England", "London", 51.51, -0.13, 50, null, null, null)
    private val londonNearby = london.copy(latitude = 51.52, longitude = -0.12)
    private val tirana = GeoInfo("AL", "Albania", null, "Tirana", 41.33, 19.82, 20, null, null, null)

    private fun write(
        kind: String = "RATE_LIMIT", rule: String = "auth-login", lastSeen: Instant = now, geo: GeoInfo? = null,
        blockedUntil: Instant? = null, count: Long = 5, observed: Long = 0, ip: String? = "203.0.113.9", userId: String? = null,
    ): UUID {
        val id = UUID.randomUUID()
        val delta = IncidentDelta(
            id = id, isNew = true, kind = kind, rule = rule, keyType = KeyType.IP, key = "k-$id", ip = ip,
            userId = userId, method = "POST", path = "/auth/login", reason = "over the limit", firstSeen = lastSeen,
            lastSeen = lastSeen, addedCount = count, addedObserved = observed, blockedUntil = blockedUntil, details = emptyMap(),
        )
        store.write(FlushBatch(listOf(LocatedDelta(delta, geo)), emptyList(), 0, now, Duration.ofMinutes(15)))
        return id
    }

    @Test
    fun `incidents filter by time, kind, rule and country, newest first, paged`() {
        val old = write(lastSeen = now.minus(Duration.ofDays(3)))
        val a = write(lastSeen = now.minusSeconds(30), geo = london)
        val b = write(lastSeen = now.minusSeconds(10), geo = tirana, rule = "search")
        val c = write(lastSeen = now.minusSeconds(20), kind = "LOGIN_LOCKOUT", rule = "login-email")

        val day = IncidentFilter(from = now.minus(Duration.ofDays(1)), to = now.plusSeconds(1))
        val all = queries.incidents(day, page = 0, size = 10)
        assertEquals(listOf(b, c, a), all.items.map { it.id })
        assertEquals(3, all.total)
        assertTrue(old !in all.items.map { it.id })

        assertEquals(listOf(c), queries.incidents(day.copy(kind = "LOGIN_LOCKOUT"), 0, 10).items.map { it.id })
        assertEquals(listOf(b), queries.incidents(day.copy(rule = "search"), 0, 10).items.map { it.id })
        assertEquals(listOf(a), queries.incidents(day.copy(countryCode = "GB"), 0, 10).items.map { it.id })

        val second = queries.incidents(day, page = 1, size = 2)
        assertEquals(listOf(a), second.items.map { it.id })
        assertEquals(3, second.total)
    }

    @Test
    fun `the summary counts incidents, requests and distinct addresses and users with the incident filter`() {
        write(ip = "203.0.113.9", count = 10, observed = 2, geo = london)
        write(ip = "203.0.113.9", count = 4, userId = "u-1", geo = london)
        write(ip = "198.51.100.7", count = 1, observed = 3, userId = "u-1", geo = tirana)
        write(ip = null, count = 2, userId = "u-2", kind = "LOGIN_LOCKOUT", geo = london)
        write(ip = "192.0.2.1", count = 100, lastSeen = now.minus(Duration.ofDays(3)))

        val day = IncidentFilter(from = now.minus(Duration.ofDays(1)), to = now.plusSeconds(1))
        assertEquals(AthenaSummary(incidents = 4, requests = 17, observedRequests = 5, distinctIps = 2, distinctUsers = 2), queries.summary(day))
        assertEquals(AthenaSummary(incidents = 3, requests = 16, observedRequests = 2, distinctIps = 1, distinctUsers = 2), queries.summary(day.copy(countryCode = "GB")))
        assertEquals(AthenaSummary(incidents = 1, requests = 2, observedRequests = 0, distinctIps = 0, distinctUsers = 1), queries.summary(day.copy(kind = "LOGIN_LOCKOUT")))
        assertEquals(AthenaSummary(0, 0, 0, 0, 0), queries.summary(day.copy(rule = "nothing")))
    }

    @Test
    fun `one incident has every detail and the attribution when located`() {
        val id = write(geo = london)
        val detail = assertNotNull(queries.incident(id))
        assertEquals("London", detail.city)
        assertEquals(50, detail.accuracyRadiusKm)
        assertEquals("203.0.113.9", detail.ip)
        assertNotNull(detail.attribution)
        assertNull(queries.incident(UUID.randomUUID()))
        assertNull(queries.incident(write()).let { it?.attribution })
    }

    @Test
    fun `the map groups nearby incidents and skips ones without a location`() {
        write(geo = london, count = 10)
        write(geo = londonNearby, count = 5)
        write(geo = tirana, count = 2)
        write(geo = null)

        val points = queries.map(now.minus(Duration.ofHours(1)), now.plusSeconds(1))
        assertEquals(2, points.size)
        val london = points.single { it.latitude == 51.5 }
        assertEquals(2, london.incidents)
        assertEquals(15, london.requests)
        assertEquals(2, london.incidentIds.size)
    }

    @Test
    fun `usage rows answer per rule and hour`() {
        val hour = now.truncatedTo(java.time.temporal.ChronoUnit.HOURS)
        store.write(FlushBatch(emptyList(), listOf(UsageDelta("search", hour, 0.4, 1, 0, 0)), 0, now, Duration.ofMinutes(15)))
        val rows = queries.usage(now.minus(Duration.ofDays(1)), now.plusSeconds(1))
        assertEquals("search", rows.single().rule)
        assertEquals(0.4, rows.single().peakRatio)
    }

    @Test
    fun `active blocks are open incidents still blocking and not unblocked`() {
        val blocking = write(blockedUntil = now.plus(Duration.ofMinutes(10)))
        write(blockedUntil = now.minusSeconds(5))
        write(blockedUntil = null)
        val blocks = queries.activeBlocks()
        assertEquals(listOf(blocking), blocks.map { it.incident.id })
        assertTrue(blocks.single().incident.blocking)
    }

    @Test
    fun `retention deletes rows older than the window only`() {
        val old = write(lastSeen = now.minus(Duration.ofDays(91)))
        val recent = write(lastSeen = now.minus(Duration.ofDays(89)))
        store.deleteOlderThan(now.minus(Duration.ofDays(90)))
        assertNull(queries.incident(old))
        assertNotNull(queries.incident(recent))
    }

    @Test
    fun `health reports queue, drops and last flush`() {
        worker.flushNow()
        val health = queries.health()
        assertNotNull(health.worker.lastFlushAt)
        assertNull(health.worker.lastError)
        assertEquals(0, health.droppedLast24h)
    }
}
