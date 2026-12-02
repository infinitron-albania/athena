package al.infinitron.athena.report

import al.infinitron.athena.Mode
import java.time.Duration
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class IncidentAggregatorTest {

    private val clock = ManualClock()
    private val aggregator = IncidentAggregator(AggregationPolicy(), clock)

    private fun blocks(n: Int, key: String = "203.0.113.7/32", mode: Mode = Mode.ENFORCE) =
        aggregator.accept(List(n) { event(clock, key = key, mode = mode) })

    @Test
    fun `four blocks are not an incident`() {
        blocks(4)
        assertTrue(aggregator.drainDeltas().isEmpty())
    }

    @Test
    fun `the fifth block within five minutes opens one incident counting all five`() {
        blocks(4)
        clock.advance(Duration.ofMinutes(4))
        blocks(1)
        val delta = aggregator.drainDeltas().single()
        assertTrue(delta.isNew)
        assertEquals(5, delta.addedCount)
        assertEquals("auth-login", delta.rule)
        assertEquals("203.0.113.7/32", delta.key)
    }

    @Test
    fun `blocks spread over more than the window never open one`() {
        repeat(5) {
            blocks(1)
            clock.advance(Duration.ofMinutes(2))
        }
        assertTrue(aggregator.drainDeltas().isEmpty())
    }

    @Test
    fun `later blocks update the same incident`() {
        blocks(5)
        val opened = aggregator.drainDeltas().single()
        blocks(3)
        val update = aggregator.drainDeltas().single()
        assertEquals(opened.id, update.id)
        assertFalse(update.isNew)
        assertEquals(3, update.addedCount)
        assertEquals(opened.firstSeen, update.firstSeen)
    }

    @Test
    fun `different keys are different incidents`() {
        blocks(5, key = "a")
        blocks(5, key = "b")
        assertEquals(2, aggregator.drainDeltas().map { it.id }.toSet().size)
    }

    @Test
    fun `observe events count separately`() {
        blocks(3, mode = Mode.OBSERVE)
        blocks(2)
        val delta = aggregator.drainDeltas().single()
        assertEquals(5, delta.addedCount)
        assertEquals(3, delta.addedObserved)
    }

    @Test
    fun `fifteen quiet minutes close it and a new burst opens a new id`() {
        blocks(5)
        val first = aggregator.drainDeltas().single()
        clock.advance(Duration.ofMinutes(16))
        blocks(5)
        val second = aggregator.drainDeltas().single()
        assertNotEquals(first.id, second.id)
        assertTrue(second.isNew)
    }

    @Test
    fun `an incident still blocking stays open past fifteen minutes`() {
        aggregator.accept(List(5) { event(clock, blockedUntil = clock.instant().plus(Duration.ofMinutes(60))) })
        val first = aggregator.drainDeltas().single()
        clock.advance(Duration.ofMinutes(20))
        blocks(1)
        val update = aggregator.drainDeltas().single()
        assertEquals(first.id, update.id)
        assertFalse(update.isNew)
    }

    @Test
    fun `a login lockout opens an incident at once`() {
        aggregator.accept(listOf(event(clock, kind = EventKinds.LOGIN_LOCKOUT, rule = "login-email")))
        val delta = aggregator.drainDeltas().single()
        assertTrue(delta.isNew)
        assertEquals(1, delta.addedCount)
    }

    @Test
    fun `restore puts a failed flush back`() {
        blocks(5)
        val failed = aggregator.drainDeltas()
        blocks(2)
        aggregator.restore(failed)
        val merged = aggregator.drainDeltas().single()
        assertTrue(merged.isNew)
        assertEquals(7, merged.addedCount)
        assertEquals(failed.single().id, merged.id)
    }

    @Test
    fun `blockedUntil keeps the latest and details keep the latest values`() {
        val later = clock.instant().plus(Duration.ofMinutes(30))
        aggregator.accept(listOf(event(clock, kind = EventKinds.LOGIN_LOCKOUT, blockedUntil = later, details = mapOf("a" to "1"))))
        aggregator.accept(listOf(event(clock, kind = EventKinds.LOGIN_LOCKOUT, blockedUntil = clock.instant(), details = mapOf("a" to "2"))))
        val delta = aggregator.drainDeltas().single()
        assertEquals(later, delta.blockedUntil)
        assertEquals("2", delta.details["a"])
    }

    @Test
    fun `tracked keys are bounded`() {
        val small = IncidentAggregator(AggregationPolicy(maxTrackedKeys = 10), clock)
        repeat(1_000) { small.accept(listOf(event(clock, key = "k$it"))) }
        assertTrue(small.trackedKeys() <= 10)
    }
}
