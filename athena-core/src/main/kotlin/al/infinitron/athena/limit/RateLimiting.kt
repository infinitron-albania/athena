package al.infinitron.athena.limit

import com.github.benmanes.caffeine.cache.Cache
import com.github.benmanes.caffeine.cache.Caffeine
import com.github.benmanes.caffeine.cache.Expiry
import io.github.bucket4j.Bandwidth
import io.github.bucket4j.Bucket
import io.github.bucket4j.TimeMeter
import java.time.Duration
import kotlin.math.ceil

/** One limit: at most [limit] requests per [period], under the name [rule]. */
data class LimitSpec(val rule: String, val limit: Long, val period: Duration) {
    init {
        require(limit > 0) { "Rule $rule: the limit must be positive" }
        require(!period.isNegative && !period.isZero) { "Rule $rule: the period must be positive" }
    }
}

/**
 * The answer for one request. [retryAfterSeconds] is 0 when allowed. [usedRatio] is the share of the limit used after
 * this request (1.0 when refused): how close the client came to being blocked.
 */
data class Decision(val allowed: Boolean, val retryAfterSeconds: Long, val usedRatio: Double)

/** Where the buckets live. In memory for one instance; a shared store replaces it when there are several. */
interface BucketStore {
    fun tryConsume(spec: LimitSpec, key: String): Decision

    /** Lifts the block of [key] under [rule], or under every rule when [rule] is null. */
    fun reset(rule: String?, key: String)
}

/**
 * Token buckets in a size-bounded Caffeine cache. A bucket refills greedily (a 20/min limit gains a token every 3 s), so
 * a short burst up to the limit is fine. An idle bucket is forgotten after twice its period (at least 10 minutes); a
 * flood of new keys evicts the least used ones instead of exhausting memory.
 */
class CaffeineBucketStore(
    maxKeys: Long = 100_000,
    private val timeMeter: TimeMeter = TimeMeter.SYSTEM_MILLISECONDS,
) : BucketStore {

    private class Entry(val bucket: Bucket, val idleNanos: Long)

    private val cache: Cache<String, Entry> = Caffeine.newBuilder()
        .maximumSize(maxKeys)
        .expireAfter(object : Expiry<String, Entry> {
            override fun expireAfterCreate(key: String, value: Entry, currentTime: Long) = value.idleNanos
            override fun expireAfterUpdate(key: String, value: Entry, currentTime: Long, currentDuration: Long) = value.idleNanos
            override fun expireAfterRead(key: String, value: Entry, currentTime: Long, currentDuration: Long) = value.idleNanos
        })
        .build()

    override fun tryConsume(spec: LimitSpec, key: String): Decision {
        val entry = cache.get("${spec.rule}|$key") { Entry(newBucket(spec), idleNanos(spec.period)) }
        val probe = entry.bucket.tryConsumeAndReturnRemaining(1)
        if (!probe.isConsumed) {
            val seconds = ceil(probe.nanosToWaitForRefill / 1e9).toLong().coerceAtLeast(1)
            return Decision(allowed = false, retryAfterSeconds = seconds, usedRatio = 1.0)
        }
        val used = (spec.limit - probe.remainingTokens).toDouble() / spec.limit
        return Decision(allowed = true, retryAfterSeconds = 0, usedRatio = used)
    }

    override fun reset(rule: String?, key: String) {
        cache.asMap().keys.removeIf { if (rule != null) it == "$rule|$key" else it.endsWith("|$key") }
    }

    internal fun size(): Long {
        cache.cleanUp()
        return cache.estimatedSize()
    }

    private fun newBucket(spec: LimitSpec): Bucket = Bucket.builder()
        .addLimit(Bandwidth.builder().capacity(spec.limit).refillGreedy(spec.limit, spec.period).build())
        .withCustomTimePrecision(timeMeter)
        .build()

    private fun idleNanos(period: Duration): Long = maxOf(period.multipliedBy(2), Duration.ofMinutes(10)).toNanos()
}
