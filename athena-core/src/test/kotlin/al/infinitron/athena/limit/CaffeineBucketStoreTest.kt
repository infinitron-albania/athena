package al.infinitron.athena.limit

import io.github.bucket4j.TimeMeter
import java.time.Duration
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CaffeineBucketStoreTest {

    /** A clock the test moves by hand. */
    private class ManualTime : TimeMeter {
        var nanos = 0L
        override fun currentTimeNanos() = nanos
        override fun isWallClockBased() = false
        fun advance(d: Duration) { nanos += d.toNanos() }
    }

    private val time = ManualTime()
    private val store = CaffeineBucketStore(timeMeter = time)
    private fun spec(limit: Long, rule: String = "r1") = LimitSpec(rule, limit, Duration.ofMinutes(1))

    @Test
    fun `allows up to the limit then refuses`() {
        val login = spec(20)
        repeat(20) { assertTrue(store.tryConsume(login, "a").allowed, "request ${it + 1}") }
        val refused = store.tryConsume(login, "a")
        assertFalse(refused.allowed)
        assertEquals(1.0, refused.usedRatio)
    }

    @Test
    fun `retry after is whole seconds, rounded up, at least 1`() {
        val two = spec(2)
        store.tryConsume(two, "a")
        store.tryConsume(two, "a")
        assertEquals(30, store.tryConsume(two, "a").retryAfterSeconds)

        time.advance(Duration.ofMillis(29_500))
        val refused = store.tryConsume(two, "a")
        assertFalse(refused.allowed)
        assertEquals(1, refused.retryAfterSeconds)
    }

    @Test
    fun `allowed requests have no retry after`() {
        assertEquals(0, store.tryConsume(spec(2), "a").retryAfterSeconds)
    }

    @Test
    fun `used ratio grows with use`() {
        val ten = spec(10)
        var last = store.tryConsume(ten, "a")
        repeat(7) { last = store.tryConsume(ten, "a") }
        assertEquals(0.8, last.usedRatio, 1e-9)
    }

    @Test
    fun `keys and rules are independent`() {
        repeat(2) { store.tryConsume(spec(2), "a") }
        assertFalse(store.tryConsume(spec(2), "a").allowed)
        assertTrue(store.tryConsume(spec(2), "b").allowed)
        assertTrue(store.tryConsume(spec(2, rule = "r2"), "a").allowed)
    }

    @Test
    fun `reset of one rule lifts that block only`() {
        repeat(3) { store.tryConsume(spec(2), "a"); store.tryConsume(spec(2, "r2"), "a") }
        store.reset("r1", "a")
        assertTrue(store.tryConsume(spec(2), "a").allowed)
        assertFalse(store.tryConsume(spec(2, "r2"), "a").allowed)
    }

    @Test
    fun `reset with null rule lifts every rule of the key`() {
        repeat(3) { store.tryConsume(spec(2), "a"); store.tryConsume(spec(2, "r2"), "a"); store.tryConsume(spec(2), "b") }
        store.reset(null, "a")
        assertTrue(store.tryConsume(spec(2), "a").allowed)
        assertTrue(store.tryConsume(spec(2, "r2"), "a").allowed)
        assertFalse(store.tryConsume(spec(2), "b").allowed)
    }

    @Test
    fun `the cache is bounded`() {
        val small = CaffeineBucketStore(maxKeys = 10, timeMeter = time)
        repeat(1_000) { small.tryConsume(spec(5), "key-$it") }
        assertTrue(small.size() <= 10, "size was ${small.size()}")
    }
}
