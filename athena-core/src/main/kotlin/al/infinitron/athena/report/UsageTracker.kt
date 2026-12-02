package al.infinitron.athena.report

import java.time.Clock
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.LongAdder

/**
 * How close one rule came to its limit during one hour. [peakRatio] and [keysOver80] are absolute so far that hour;
 * [addedWouldBlock] and [addedBlocked] are increments since the last drain.
 */
data class UsageDelta(
    val rule: String,
    val hour: Instant,
    val peakRatio: Double,
    val keysOver80: Long,
    val addedWouldBlock: Long,
    val addedBlocked: Long,
)

/**
 * Answers "are the limits safe for real users?": the busiest key's share of each limit, how many keys went above 80 %,
 * and what was (or would have been) blocked. Called on every checked request, so it only touches atomics.
 */
class UsageTracker(private val clock: Clock, private val maxKeysPerHour: Int = 10_000) {

    private class Hour(val rule: String, val hour: Instant) {
        val peakBits = AtomicLong(0.0.toRawBits())
        val over80: MutableSet<String> = ConcurrentHashMap.newKeySet()
        val wouldBlock = LongAdder()
        val blocked = LongAdder()
        val dirty = AtomicBoolean()
    }

    private val hours = ConcurrentHashMap<Pair<String, Instant>, Hour>()

    fun record(rule: String, key: String, usedRatio: Double, blocked: Boolean, wouldBlock: Boolean) {
        val hour = clock.instant().truncatedTo(ChronoUnit.HOURS)
        val state = hours.computeIfAbsent(rule to hour) { Hour(rule, hour) }
        while (true) {
            val bits = state.peakBits.get()
            if (Double.fromBits(bits) >= usedRatio || state.peakBits.compareAndSet(bits, usedRatio.toRawBits())) break
        }
        if (usedRatio >= 0.8 && state.over80.size < maxKeysPerHour) state.over80 += key
        if (blocked) state.blocked.increment()
        if (wouldBlock) state.wouldBlock.increment()
        state.dirty.set(true)
    }

    /** What changed since the last call. Rows of past hours are dropped once drained. */
    fun drain(): List<UsageDelta> {
        val current = clock.instant().truncatedTo(ChronoUnit.HOURS)
        val out = mutableListOf<UsageDelta>()
        for ((id, state) in hours) {
            if (state.dirty.getAndSet(false)) {
                out += UsageDelta(
                    rule = state.rule, hour = state.hour, peakRatio = Double.fromBits(state.peakBits.get()),
                    keysOver80 = state.over80.size.toLong(), addedWouldBlock = state.wouldBlock.sumThenReset(),
                    addedBlocked = state.blocked.sumThenReset(),
                )
            }
            if (state.hour < current && !state.dirty.get()) hours.remove(id)
        }
        return out
    }
}
