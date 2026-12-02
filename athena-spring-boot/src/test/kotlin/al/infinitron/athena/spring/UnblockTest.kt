package al.infinitron.athena.spring

import al.infinitron.athena.Athena
import al.infinitron.athena.KeyType
import al.infinitron.athena.Mode
import al.infinitron.athena.UnblockResult
import al.infinitron.athena.report.ReportingWorker
import al.infinitron.athena.report.SecurityEvent
import al.infinitron.athena.spring.store.AthenaStorage
import al.infinitron.athena.spring.testapp.Postgres
import al.infinitron.athena.spring.testapp.TestApp
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.jdbc.core.simple.JdbcClient
import java.time.Instant
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@SpringBootTest(classes = [TestApp::class, Postgres::class], properties = ["spring.autoconfigure.exclude=", "athena.mode=enforce"])
class UnblockTest : FilterTestSupport() {

    @Autowired lateinit var athena: Athena
    @Autowired lateinit var worker: ReportingWorker
    @Autowired lateinit var queries: AthenaQueries
    @Autowired lateinit var storage: AthenaStorage

    private fun incidentOf(key: String): UUID =
        JdbcClient.create(storage.dataSource).sql("SELECT id FROM athena.incident WHERE key = :key").param("key", key)
            .query(UUID::class.java).single()

    @Test
    fun `unblocking a rate-limited ip lets its next request through at once`() {
        repeat(3) { login("203.0.113.70") }
        repeat(5) { login("203.0.113.70").andExpect { status { isTooManyRequests() } } }
        worker.flushNow()
        val id = incidentOf("203.0.113.70/32")
        assertTrue(queries.activeBlocks().any { it.incident.id == id })

        assertEquals(UnblockResult.UNBLOCKED, athena.unblock(id, "admin-1"))

        login("203.0.113.70").andExpect { status { isOk() } }
        val detail = queries.incident(id)!!
        assertEquals("admin-1", detail.unblockedBy)
        assertTrue(queries.activeBlocks().none { it.incident.id == id })
    }

    @Test
    fun `unblocking an unknown id is NOT_FOUND`() {
        assertEquals(UnblockResult.NOT_FOUND, athena.unblock(UUID.randomUUID(), "admin-1"))
    }

    @Test
    fun `a kind without a handler is NOT_SUPPORTED`() {
        athena.report(
            SecurityEvent(
                kind = "APP_LIMIT", rule = "app:x", keyType = KeyType.IP, key = "unblock-test", ip = null, userId = null,
                method = null, path = null, reason = "r", mode = Mode.ENFORCE, at = Instant.now(),
            ),
        )
        repeat(4) {
            athena.report(
                SecurityEvent("APP_LIMIT", "app:x", KeyType.IP, "unblock-test", null, null, null, null, "r", Mode.ENFORCE, Instant.now()),
            )
        }
        worker.flushNow()
        assertEquals(UnblockResult.NOT_SUPPORTED, athena.unblock(incidentOf("unblock-test"), "admin-1"))
    }

    @Test
    fun `unblocking twice is harmless`() {
        repeat(3) { login("203.0.113.71") }
        repeat(5) { login("203.0.113.71") }
        worker.flushNow()
        val id = incidentOf("203.0.113.71/32")
        assertEquals(UnblockResult.UNBLOCKED, athena.unblock(id, "admin-1"))
        assertEquals(UnblockResult.UNBLOCKED, athena.unblock(id, "admin-2"))
        assertEquals("admin-2", queries.incident(id)!!.unblockedBy)
    }
}
