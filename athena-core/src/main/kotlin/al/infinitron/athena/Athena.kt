package al.infinitron.athena

import al.infinitron.athena.report.EventBuffer
import al.infinitron.athena.report.SecurityEvent
import org.slf4j.LoggerFactory
import java.time.Clock

/**
 * What the host application talks to. [report] is safe on a request thread: it only drops the event into a bounded
 * buffer, never blocks and never throws.
 */
class Athena(private val buffer: EventBuffer, val clock: Clock = Clock.systemUTC()) {

    private val log = LoggerFactory.getLogger(Athena::class.java)

    /** False when the event was dropped (buffer full). */
    fun report(event: SecurityEvent): Boolean = try {
        buffer.offer(event)
    } catch (e: Exception) {
        log.warn("ATHENA could not take an event: {}", e.toString())
        false
    }
}
