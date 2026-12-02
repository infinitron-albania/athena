package al.infinitron.athena.report

import java.time.Duration
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class UsageTrackerTest {

    private val clock = ManualClock()
    private val usage = UsageTracker(clock)

    @Test
    fun `peak is the highest ratio of the hour`() {
        usage.record("search", "u1", 0.2, blocked = false, wouldBlock = false)
        usage.record("search", "u2", 0.7, blocked = false, wouldBlock = false)
        usage.record("search", "u1", 0.4, blocked = false, wouldBlock = false)
        val row = usage.drain().single()
        assertEquals(0.7, row.peakRatio)
        assertEquals(Instant.parse("2026-12-02T10:00:00Z"), row.hour)
    }

    @Test
    fun `keys over 80 are distinct`() {
        usage.record("search", "u1", 0.85, blocked = false, wouldBlock = false)
        usage.record("search", "u1", 0.9, blocked = false, wouldBlock = false)
        usage.record("search", "u2", 0.95, blocked = false, wouldBlock = false)
        usage.record("search", "u3", 0.5, blocked = false, wouldBlock = false)
        assertEquals(2, usage.drain().single().keysOver80)
    }

    @Test
    fun `counters are increments between drains, keys over 80 stay absolute`() {
        usage.record("login", "a", 1.0, blocked = true, wouldBlock = false)
        usage.record("login", "b", 1.0, blocked = false, wouldBlock = true)
        val first = usage.drain().single()
        assertEquals(1, first.addedBlocked)
        assertEquals(1, first.addedWouldBlock)
        assertEquals(2, first.keysOver80)

        usage.record("login", "a", 1.0, blocked = true, wouldBlock = false)
        val second = usage.drain().single()
        assertEquals(1, second.addedBlocked)
        assertEquals(0, second.addedWouldBlock)
        assertEquals(2, second.keysOver80)
    }

    @Test
    fun `nothing recorded means nothing drained`() {
        assertTrue(usage.drain().isEmpty())
        usage.record("login", "a", 0.1, blocked = false, wouldBlock = false)
        usage.drain()
        assertTrue(usage.drain().isEmpty())
    }

    @Test
    fun `a new hour starts a new row`() {
        usage.record("search", "u1", 0.9, blocked = false, wouldBlock = false)
        usage.drain()
        clock.advance(Duration.ofHours(1))
        usage.record("search", "u1", 0.3, blocked = false, wouldBlock = false)
        val row = usage.drain().single()
        assertEquals(Instant.parse("2026-12-02T11:00:00Z"), row.hour)
        assertEquals(0.3, row.peakRatio)
        assertEquals(0, row.keysOver80)
    }
}
