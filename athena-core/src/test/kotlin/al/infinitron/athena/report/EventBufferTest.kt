package al.infinitron.athena.report

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class EventBufferTest {

    private val clock = ManualClock()

    @Test
    fun `offer never blocks and drops when full`() {
        val buffer = EventBuffer(capacity = 3)
        val accepted = (1..5).map { buffer.offer(event(clock, key = "k$it")) }
        assertEquals(listOf(true, true, true, false, false), accepted)
        assertEquals(2, buffer.takeDropped())
        assertEquals(0, buffer.takeDropped())
        assertEquals(2, buffer.droppedTotal)
    }

    @Test
    fun `drain returns in order and empties`() {
        val buffer = EventBuffer(capacity = 10)
        (1..4).forEach { buffer.offer(event(clock, key = "k$it")) }
        assertEquals(listOf("k1", "k2", "k3", "k4"), buffer.drain().map { it.key })
        assertEquals(0, buffer.size())
        assertTrue(buffer.drain().isEmpty())
    }

    @Test
    fun `drain takes at most max`() {
        val buffer = EventBuffer(capacity = 10)
        (1..4).forEach { buffer.offer(event(clock, key = "k$it")) }
        assertEquals(2, buffer.drain(max = 2).size)
        assertEquals(2, buffer.size())
        assertFalse(buffer.drain().isEmpty())
    }
}
