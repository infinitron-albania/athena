package al.infinitron.athena.report

import al.infinitron.athena.geo.GeoInfo
import al.infinitron.athena.geo.GeoLocator
import org.slf4j.LoggerFactory
import java.net.InetAddress
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/** An incident change with its location (looked up only when the incident is new). */
data class LocatedDelta(val delta: IncidentDelta, val geo: GeoInfo?)

/** Everything one flush writes, in one transaction. Incidents quiet for [closeAfter] at [now] get closed. */
data class FlushBatch(
    val incidents: List<LocatedDelta>,
    val usage: List<UsageDelta>,
    val dropped: Long,
    val now: Instant,
    val closeAfter: Duration,
)

/** Where flushed batches go: a database today; a log or a central server later. */
fun interface IncidentSink {
    fun write(batch: FlushBatch)
}

data class WorkerHealth(
    val queueSize: Int,
    val droppedTotal: Long,
    val lastFlushAt: Instant?,
    val lastError: String?,
    val geoDbDate: LocalDate?,
)

/**
 * The one background thread: drains the buffer into the aggregator, and every [flushInterval] writes what changed in
 * one batch. A failed write keeps everything for the next flush (bounded), so a slow or unreachable database costs
 * detail, never requests.
 */
class ReportingWorker(
    private val buffer: EventBuffer,
    private val aggregator: IncidentAggregator,
    private val usage: UsageTracker,
    private val geo: GeoLocator,
    private val sink: IncidentSink,
    private val flushInterval: Duration,
    private val closeAfter: Duration,
    private val clock: Clock,
    private val geoDbDate: () -> LocalDate? = { null },
    /** Runs on the worker thread once at start and then every [dailyEvery] (retention). */
    private val daily: (Instant) -> Unit = {},
    private val dailyEvery: Duration = Duration.ofDays(1),
    private val maxPendingUsage: Int = 10_000,
) : AutoCloseable {

    private val log = LoggerFactory.getLogger(ReportingWorker::class.java)
    private val lock = Any()
    private val located = HashMap<UUID, GeoInfo?>()
    private val pendingUsage = ArrayDeque<UsageDelta>()
    private var pendingDropped = 0L

    @Volatile private var lastFlushAt: Instant? = null
    @Volatile private var lastError: String? = null
    @Volatile private var running = false
    private var thread: Thread? = null

    fun start() {
        if (running) return
        running = true
        thread = Thread(::loop, "athena-worker").apply {
            isDaemon = true
            start()
        }
    }

    private fun loop() {
        var nextFlush = System.nanoTime() + flushInterval.toNanos()
        var nextDaily = System.nanoTime()
        while (running) {
            try {
                synchronized(lock) { aggregator.accept(buffer.drain()) }
                val now = System.nanoTime()
                if (now >= nextDaily) {
                    runDaily()
                    nextDaily = now + dailyEvery.toNanos()
                }
                if (now >= nextFlush) {
                    flushNow()
                    nextFlush = System.nanoTime() + flushInterval.toNanos()
                }
                Thread.sleep(minOf(200L, flushInterval.toMillis().coerceAtLeast(10)))
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return
            } catch (e: Throwable) {
                log.warn("ATHENA worker loop failed", e)
            }
        }
    }

    private fun runDaily() = try {
        daily(clock.instant())
    } catch (e: Exception) {
        log.warn("ATHENA daily job failed: {}", e.toString())
    }

    /** Drains, aggregates and writes now. Never throws. */
    fun flushNow() = synchronized(lock) {
        aggregator.accept(buffer.drain())
        val deltas = aggregator.drainDeltas()
        usage.drain().forEach { pendingUsage.addLast(it) }
        while (pendingUsage.size > maxPendingUsage) pendingUsage.removeFirst()
        pendingDropped += buffer.takeDropped()

        val incidents = deltas.map { d -> LocatedDelta(d, if (d.isNew) located.getOrPut(d.id) { locate(d.ip) } else null) }
        val batch = FlushBatch(incidents, pendingUsage.toList(), pendingDropped, clock.instant(), closeAfter)
        try {
            sink.write(batch)
            deltas.forEach { located.remove(it.id) }
            pendingUsage.clear()
            pendingDropped = 0
            lastFlushAt = batch.now
            lastError = null
        } catch (e: Exception) {
            aggregator.restore(deltas)
            if (located.size > 10_000) located.clear()
            lastError = e.toString()
            log.warn("ATHENA flush failed, kept for the next one: {}", e.toString())
        }
    }

    private fun locate(ip: String?): GeoInfo? =
        ip?.let { runCatching { geo.locate(InetAddress.ofLiteral(it)) }.getOrNull() }

    fun health() = WorkerHealth(buffer.size(), buffer.droppedTotal, lastFlushAt, lastError, runCatching { geoDbDate() }.getOrNull())

    override fun close() {
        running = false
        thread?.let {
            it.interrupt()
            it.join(5_000)
        }
        flushNow()
    }
}
