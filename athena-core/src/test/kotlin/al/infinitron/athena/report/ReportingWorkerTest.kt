package al.infinitron.athena.report

import al.infinitron.athena.geo.GeoInfo
import al.infinitron.athena.geo.GeoLocator
import java.time.Duration
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ReportingWorkerTest {

    private val clock = ManualClock()
    private val buffer = EventBuffer(100)
    private val usage = UsageTracker(clock)
    private val batches = mutableListOf<FlushBatch>()
    private var failNext = 0
    private val sink = IncidentSink { batch ->
        if (failNext > 0) {
            failNext--
            error("database is down")
        }
        batches += batch
    }
    private var lookups = 0
    private val geo = GeoLocator {
        lookups++
        GeoInfo("GB", "United Kingdom", null, "London", 51.5, -0.1, 50, null, null, null)
    }

    private fun worker() = ReportingWorker(
        buffer = buffer, aggregator = IncidentAggregator(AggregationPolicy(), clock), usage = usage, geo = geo, sink = sink,
        flushInterval = Duration.ofSeconds(5), closeAfter = Duration.ofMinutes(15), clock = clock,
    )

    @Test
    fun `one flush writes the deltas, usage and dropped count`() {
        val worker = worker()
        repeat(5) { buffer.offer(event(clock)) }
        usage.record("auth-login", "k", 0.9, blocked = true, wouldBlock = false)

        worker.flushNow()

        val batch = batches.single()
        val located = batch.incidents.single()
        assertEquals(5, located.delta.addedCount)
        assertEquals("London", located.geo?.city)
        assertEquals("auth-login", batch.usage.single().rule)
        assertEquals(clock.instant(), batch.now)
        assertNotNull(worker.health().lastFlushAt)
    }

    @Test
    fun `dropped events are counted in the batch`() {
        val small = EventBuffer(1)
        val worker = ReportingWorker(small, IncidentAggregator(AggregationPolicy(), clock), usage, geo, sink, Duration.ofSeconds(5), Duration.ofMinutes(15), clock)
        repeat(3) { small.offer(event(clock)) }
        worker.flushNow()
        assertEquals(2, batches.single().dropped)
        assertEquals(2, worker.health().droppedTotal)
    }

    @Test
    fun `geo is looked up once per new incident only`() {
        val worker = worker()
        repeat(5) { buffer.offer(event(clock)) }
        worker.flushNow()
        repeat(5) { buffer.offer(event(clock)) }
        worker.flushNow()
        assertEquals(1, lookups)
        assertNull(batches[1].incidents.single().geo)
    }

    @Test
    fun `a failing sink keeps the deltas for the next flush`() {
        val worker = worker()
        repeat(5) { buffer.offer(event(clock)) }
        usage.record("auth-login", "k", 1.0, blocked = true, wouldBlock = false)
        failNext = 1
        worker.flushNow()
        assertTrue(batches.isEmpty())
        assertNotNull(worker.health().lastError)

        repeat(2) { buffer.offer(event(clock)) }
        worker.flushNow()
        val batch = batches.single()
        val located = batch.incidents.single()
        assertTrue(located.delta.isNew)
        assertEquals(7, located.delta.addedCount)
        assertEquals("London", located.geo?.city)
        assertEquals(1, lookups)
        assertEquals(1, batch.usage.sumOf { it.addedBlocked })
        assertNull(worker.health().lastError)
    }

    @Test
    fun `the thread flushes on its own and close flushes once more`() {
        val worker = ReportingWorker(
            buffer, IncidentAggregator(AggregationPolicy(), clock), usage, geo, sink, Duration.ofMillis(50), Duration.ofMinutes(15), clock,
        )
        worker.start()
        repeat(5) { buffer.offer(event(clock)) }
        val deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos()
        while (batches.none { it.incidents.isNotEmpty() } && System.nanoTime() < deadline) Thread.sleep(20)
        assertTrue(batches.any { it.incidents.isNotEmpty() })

        repeat(3) { buffer.offer(event(clock)) }
        worker.close()
        assertEquals(8, batches.flatMap { it.incidents }.sumOf { it.delta.addedCount })
    }
}
