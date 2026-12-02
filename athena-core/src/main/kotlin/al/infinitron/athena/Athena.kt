package al.infinitron.athena

import al.infinitron.athena.report.EventBuffer
import al.infinitron.athena.report.SecurityEvent
import org.slf4j.LoggerFactory
import java.time.Clock
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** What an unblock handler needs to know about the incident it lifts. */
data class IncidentRef(
    val id: UUID,
    val kind: String,
    val rule: String,
    val keyType: KeyType,
    val key: String,
    val ip: String?,
    val userId: String?,
    val details: Map<String, String>,
)

/** Lifts the block behind one kind of incident. [by] is who asked (an admin's id). */
fun interface UnblockHandler {
    fun unblock(incident: IncidentRef, by: String)
}

/** Stored incidents, as unblocking needs them. */
interface IncidentLookup {
    fun find(id: UUID): IncidentRef?

    /** Records who lifted the block and when; the block counts as over from [at]. */
    fun markUnblocked(id: UUID, by: String, at: Instant)
}

enum class UnblockResult { UNBLOCKED, NOT_FOUND, NOT_SUPPORTED }

/**
 * What the host application talks to. [report] is safe on a request thread: it only drops the event into a bounded
 * buffer, never blocks and never throws. ATHENA only watches; the one action it offers is [unblock], which can lift a
 * block but never add one.
 */
class Athena(
    private val buffer: EventBuffer,
    val clock: Clock = Clock.systemUTC(),
    private val lookup: () -> IncidentLookup? = { null },
) {

    private val log = LoggerFactory.getLogger(Athena::class.java)
    private val handlers = ConcurrentHashMap<String, UnblockHandler>()

    /** False when the event was dropped (buffer full). */
    fun report(event: SecurityEvent): Boolean = try {
        buffer.offer(event)
    } catch (e: Exception) {
        log.warn("ATHENA could not take an event: {}", e.toString())
        false
    }

    fun registerUnblockHandler(kind: String, handler: UnblockHandler) {
        handlers[kind] = handler
    }

    /** Lifts the block behind incident [id]. Harmless on an incident whose block already ended. */
    fun unblock(id: UUID, by: String): UnblockResult {
        val store = lookup() ?: return UnblockResult.NOT_FOUND
        val incident = store.find(id) ?: return UnblockResult.NOT_FOUND
        val handler = handlers[incident.kind] ?: return UnblockResult.NOT_SUPPORTED
        handler.unblock(incident, by)
        store.markUnblocked(id, by, clock.instant())
        log.info("ATHENA incident {} ({} {}) unblocked by {}", id, incident.kind, incident.rule, by)
        return UnblockResult.UNBLOCKED
    }
}
