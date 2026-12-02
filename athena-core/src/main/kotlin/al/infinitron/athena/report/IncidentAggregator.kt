package al.infinitron.athena.report

import al.infinitron.athena.KeyType
import al.infinitron.athena.Mode
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * When blocks become an incident. A [threshold] of events from one key within [window] opens it (kinds in
 * [immediateKinds] open at once); it closes after [closeAfter] without events, unless it is still blocking.
 */
data class AggregationPolicy(
    val threshold: Int = 5,
    val window: Duration = Duration.ofMinutes(5),
    val closeAfter: Duration = Duration.ofMinutes(15),
    val immediateKinds: Set<String> = setOf(EventKinds.LOGIN_LOCKOUT),
    val maxTrackedKeys: Int = 50_000,
)

/**
 * What changed about one incident since the last flush. [isNew]: the incident is not stored yet. [addedCount] and
 * [addedObserved] are increments; the other fields describe the latest event.
 */
data class IncidentDelta(
    val id: UUID,
    val isNew: Boolean,
    val kind: String,
    val rule: String,
    val keyType: KeyType,
    val key: String,
    val ip: String?,
    val userId: String?,
    val method: String?,
    val path: String?,
    val reason: String,
    val firstSeen: Instant,
    val lastSeen: Instant,
    val addedCount: Long,
    val addedObserved: Long,
    val blockedUntil: Instant?,
    val details: Map<String, String>,
)

/**
 * Groups events into incidents in memory, so an attack of 50,000 requests is one row with a count, not 50,000 rows.
 * Used by one background thread; not meant for request threads.
 */
class IncidentAggregator(private val policy: AggregationPolicy, private val clock: Clock) {

    private class Candidate(val at: Instant, val observed: Boolean)

    private class State {
        val candidates = ArrayDeque<Candidate>()
        var id: UUID? = null
        var stored = false
        var dirty = false
        var firstSeen: Instant = Instant.EPOCH
        var lastSeen: Instant = Instant.EPOCH
        var blockedUntil: Instant? = null
        var addedCount = 0L
        var addedObserved = 0L
        var details: Map<String, String> = emptyMap()
        lateinit var latest: SecurityEvent

        val open get() = id != null
    }

    private val states = object : LinkedHashMap<String, State>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, State>) = size > policy.maxTrackedKeys
    }

    /** Deltas that came back from a failed flush after their incident was forgotten or replaced. */
    private val orphans = mutableListOf<IncidentDelta>()

    @Synchronized
    fun accept(events: List<SecurityEvent>) {
        for (event in events) accept(event)
    }

    private fun accept(event: SecurityEvent) {
        val key = keyOf(event.kind, event.rule, event.key)
        var state = states.getOrPut(key) { State() }
        if (state.open && closed(state, event.at)) {
            if (state.dirty) orphans += deltaOf(state)
            state = State().also { states[key] = it }
        }
        state.latest = event
        if (state.open) {
            add(state, event)
            return
        }
        state.candidates.addLast(Candidate(event.at, event.mode == Mode.OBSERVE))
        while (state.candidates.first().at < event.at.minus(policy.window)) state.candidates.removeFirst()
        if (event.kind in policy.immediateKinds || state.candidates.size >= policy.threshold) open(state, event)
    }

    private fun open(state: State, event: SecurityEvent) {
        state.id = UUID.randomUUID()
        state.firstSeen = state.candidates.first().at
        state.lastSeen = event.at
        state.addedCount = state.candidates.size.toLong()
        state.addedObserved = state.candidates.count { it.observed }.toLong()
        state.blockedUntil = event.blockedUntil
        state.details = event.details
        state.candidates.clear()
        state.dirty = true
    }

    private fun add(state: State, event: SecurityEvent) {
        state.addedCount++
        if (event.mode == Mode.OBSERVE) state.addedObserved++
        if (event.at > state.lastSeen) state.lastSeen = event.at
        state.blockedUntil = later(state.blockedUntil, event.blockedUntil)
        state.details = state.details + event.details
        state.dirty = true
    }

    /** Everything that changed since the last call. Incidents quiet for longer than the policy allows are forgotten. */
    @Synchronized
    fun drainDeltas(): List<IncidentDelta> {
        val out = ArrayList<IncidentDelta>(orphans)
        orphans.clear()
        val now = clock.instant()
        val iterator = states.values.iterator()
        while (iterator.hasNext()) {
            val state = iterator.next()
            if (state.dirty) {
                out += deltaOf(state)
                state.stored = true
                state.dirty = false
                state.addedCount = 0
                state.addedObserved = 0
            }
            val stale = if (state.open) closed(state, now) else state.candidates.lastOrNull()?.at?.let { it < now.minus(policy.window) } ?: true
            if (stale) iterator.remove()
        }
        return out
    }

    /** Puts back the deltas of a flush that failed, so the next flush writes them. */
    @Synchronized
    fun restore(deltas: List<IncidentDelta>) {
        for (delta in deltas) {
            val key = keyOf(delta.kind, delta.rule, delta.key)
            val state = states[key]
            if (state == null || !state.open) {
                states[key] = State().apply {
                    id = delta.id
                    stored = !delta.isNew
                    firstSeen = delta.firstSeen
                    lastSeen = delta.lastSeen
                    blockedUntil = delta.blockedUntil
                    addedCount = delta.addedCount
                    addedObserved = delta.addedObserved
                    details = delta.details
                    latest = eventOf(delta)
                    dirty = true
                }
            } else if (state.id == delta.id) {
                state.addedCount += delta.addedCount
                state.addedObserved += delta.addedObserved
                if (delta.isNew) state.stored = false
                if (delta.firstSeen < state.firstSeen) state.firstSeen = delta.firstSeen
                state.blockedUntil = later(state.blockedUntil, delta.blockedUntil)
                state.details = delta.details + state.details
                state.dirty = true
            } else {
                orphans += delta
            }
        }
    }

    @Synchronized
    internal fun trackedKeys(): Int = states.size

    private fun closed(state: State, at: Instant): Boolean =
        state.lastSeen.plus(policy.closeAfter) < at && (state.blockedUntil == null || state.blockedUntil!! < at)

    private fun deltaOf(state: State): IncidentDelta {
        val e = state.latest
        return IncidentDelta(
            id = state.id!!, isNew = !state.stored, kind = e.kind, rule = e.rule, keyType = e.keyType, key = e.key,
            ip = e.ip, userId = e.userId, method = e.method, path = e.path, reason = e.reason,
            firstSeen = state.firstSeen, lastSeen = state.lastSeen, addedCount = state.addedCount,
            addedObserved = state.addedObserved, blockedUntil = state.blockedUntil, details = state.details,
        )
    }

    private fun eventOf(d: IncidentDelta) = SecurityEvent(
        kind = d.kind, rule = d.rule, keyType = d.keyType, key = d.key, ip = d.ip, userId = d.userId, method = d.method,
        path = d.path, reason = d.reason, mode = Mode.ENFORCE, at = d.lastSeen, blockedUntil = d.blockedUntil,
        details = d.details,
    )

    private fun keyOf(kind: String, rule: String, key: String) = "$kind|$rule|$key"

    private fun later(a: Instant?, b: Instant?): Instant? = if (a == null) b else if (b == null) a else maxOf(a, b)
}
