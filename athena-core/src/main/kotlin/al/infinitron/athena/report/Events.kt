package al.infinitron.athena.report

import al.infinitron.athena.KeyType
import al.infinitron.athena.Mode
import java.time.Instant
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.atomic.AtomicLong

/** The kinds ATHENA knows. A host may report its own kinds too. */
object EventKinds {
    /** A route limit (ATHENA's filters). */
    const val RATE_LIMIT = "RATE_LIMIT"

    /** A login refused after too many wrong passwords (reported by the host). */
    const val LOGIN_LOCKOUT = "LOGIN_LOCKOUT"

    /** Any other limit the host enforces itself. */
    const val APP_LIMIT = "APP_LIMIT"
}

/**
 * One refusal, or would-be refusal in [Mode.OBSERVE]. Never holds tokens, passwords or request bodies.
 * [key] is what the limit counts (an IP network, a user id, an email). [blockedUntil] is when the block lifts on its own,
 * when the reporter knows it.
 */
data class SecurityEvent(
    val kind: String,
    val rule: String,
    val keyType: KeyType,
    val key: String,
    val ip: String?,
    val userId: String?,
    val method: String?,
    val path: String?,
    val reason: String,
    val mode: Mode,
    val at: Instant,
    val blockedUntil: Instant? = null,
    val details: Map<String, String> = emptyMap(),
)

/**
 * Where request threads drop events. Fixed size and never blocks: when it is full the event is dropped and counted, so
 * under attack ATHENA loses detail instead of slowing the API down.
 */
class EventBuffer(val capacity: Int) {
    private val queue = ArrayBlockingQueue<SecurityEvent>(capacity)
    private val dropped = AtomicLong()
    private val total = AtomicLong()

    fun offer(event: SecurityEvent): Boolean {
        if (queue.offer(event)) return true
        dropped.incrementAndGet()
        total.incrementAndGet()
        return false
    }

    fun drain(max: Int = capacity): List<SecurityEvent> {
        val out = ArrayList<SecurityEvent>(minOf(max, queue.size))
        queue.drainTo(out, max)
        return out
    }

    fun size(): Int = queue.size

    /** Events dropped since the last call. */
    fun takeDropped(): Long = dropped.getAndSet(0)

    val droppedTotal: Long get() = total.get()
}
