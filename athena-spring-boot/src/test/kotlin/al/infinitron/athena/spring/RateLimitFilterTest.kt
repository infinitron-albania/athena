package al.infinitron.athena.spring

import al.infinitron.athena.Mode
import al.infinitron.athena.limit.BucketStore
import al.infinitron.athena.limit.Decision
import al.infinitron.athena.limit.LimitSpec
import al.infinitron.athena.report.EventBuffer
import al.infinitron.athena.report.EventKinds
import al.infinitron.athena.report.UsageTracker
import al.infinitron.athena.spring.testapp.TestApp
import org.junit.jupiter.api.BeforeEach
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Primary
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActionsDsl
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** The rules live in src/test/resources/application.properties. */
@AutoConfigureMockMvc
abstract class FilterTestSupport {
    @Autowired lateinit var mvc: MockMvc
    @Autowired lateinit var buffer: EventBuffer

    @BeforeEach
    fun emptyBuffer() {
        buffer.drain()
    }

    fun login(ip: String): ResultActionsDsl = mvc.post("/auth/login") { with { it.remoteAddr = ip; it } }
    fun things(user: String?, token: String? = user?.let(TestApp::token)): ResultActionsDsl =
        mvc.get("/api/things") { token?.let { header("Authorization", "Bearer $it") } }
}

@SpringBootTest(classes = [TestApp::class], properties = ["athena.mode=enforce"])
class RateLimitFilterTest : FilterTestSupport() {

    @Autowired lateinit var usage: UsageTracker

    @Test
    fun `enforce - the fourth login from one ip is 429 with Retry-After and a problem body`() {
        repeat(3) { login("203.0.113.1").andExpect { status { isOk() } } }
        login("203.0.113.1").andExpect {
            status { isTooManyRequests() }
            header { exists("Retry-After") }
            content { contentTypeCompatibleWith("application/problem+json") }
            jsonPath("$.status") { value(429) }
        }
    }

    @Test
    fun `another ip has its own bucket`() {
        repeat(4) { login("203.0.113.2") }
        login("203.0.113.3").andExpect { status { isOk() } }
    }

    @Test
    fun `user limits key on the verified user`() {
        repeat(2) { things("alice").andExpect { status { isOk() } } }
        things("alice").andExpect { status { isTooManyRequests() } }
        things("bob").andExpect { status { isOk() } }
    }

    @Test
    fun `a garbage token never reaches the user checkpoint`() {
        repeat(10) { things(user = null, token = "junk").andExpect { status { isUnauthorized() } } }
        repeat(2) { things("carol").andExpect { status { isOk() } } }
        assertTrue(buffer.drain().none { it.keyType == al.infinitron.athena.KeyType.USER })
    }

    @Test
    fun `excluded paths are never limited`() {
        repeat(50) { mvc.get("/health") { with { it.remoteAddr = "203.0.113.4"; it } }.andExpect { status { isOk() } } }
    }

    @Test
    fun `a refused request reports a RATE_LIMIT event with blockedUntil`() {
        repeat(4) { login("203.0.113.5") }
        val event = buffer.drain().single()
        assertEquals(EventKinds.RATE_LIMIT, event.kind)
        assertEquals("login", event.rule)
        assertEquals("203.0.113.5/32", event.key)
        assertEquals("203.0.113.5", event.ip)
        assertEquals(Mode.ENFORCE, event.mode)
        assertNotNull(event.blockedUntil)
    }

    @Test
    fun `usage is recorded for allowed requests`() {
        usage.drain()
        repeat(3) { login("203.0.113.6") }
        val row = usage.drain().single { it.rule == "login" }
        assertEquals(1.0, row.peakRatio)
        assertTrue(row.keysOver80 >= 1) // absolute for the hour: earlier tests in this context count too
    }
}

@SpringBootTest(classes = [TestApp::class], properties = ["athena.mode=observe"])
class RateLimitObserveTest : FilterTestSupport() {

    @Test
    fun `observe lets everything through and reports`() {
        repeat(5) { login("203.0.113.10").andExpect { status { isOk() } } }
        val events = buffer.drain()
        assertEquals(2, events.size)
        assertTrue(events.all { it.mode == Mode.OBSERVE && it.blockedUntil == null })
    }

    @Test
    fun `user rules observe too`() {
        repeat(3) { things("dave").andExpect { status { isOk() } } }
    }
}

/** A list property comes from one source only, so the whole rule list is repeated here. */
@SpringBootTest(
    classes = [TestApp::class],
    properties = [
        "athena.mode=observe",
        "athena.rate-limit.rules[0].name=login", "athena.rate-limit.rules[0].key=ip", "athena.rate-limit.rules[0].methods=POST",
        "athena.rate-limit.rules[0].paths=/auth/login", "athena.rate-limit.rules[0].limit=3", "athena.rate-limit.rules[0].per=1m",
        "athena.rate-limit.rules[0].mode=enforce",
        "athena.rate-limit.rules[1].name=all", "athena.rate-limit.rules[1].key=user", "athena.rate-limit.rules[1].paths=/**",
        "athena.rate-limit.rules[1].limit=2", "athena.rate-limit.rules[1].per=1m",
    ],
)
class RuleModeOverrideTest : FilterTestSupport() {

    @Test
    fun `a rule's own mode wins over the default`() {
        repeat(3) { login("203.0.113.20") }
        login("203.0.113.20").andExpect { status { isTooManyRequests() } }
        repeat(3) { things("erin").andExpect { status { isOk() } } }
    }
}

@SpringBootTest(classes = [TestApp::class], properties = ["athena.mode=off"])
class RateLimitOffTest : FilterTestSupport() {

    @Test
    fun `off mode does nothing`() {
        repeat(10) { login("203.0.113.30").andExpect { status { isOk() } } }
        assertTrue(buffer.drain().isEmpty())
    }
}

@SpringBootTest(classes = [TestApp::class, FailingStoreTest.Broken::class], properties = ["athena.mode=enforce"])
class FailingStoreTest : FilterTestSupport() {

    @TestConfiguration
    class Broken {
        @Bean
        @Primary
        fun brokenStore(): BucketStore = object : BucketStore {
            override fun tryConsume(spec: LimitSpec, key: String): Decision = error("bucket store is down")
            override fun reset(rule: String?, key: String) = Unit
        }
    }

    @Test
    fun `a failing bucket store lets the request through`() {
        repeat(10) { login("203.0.113.40").andExpect { status { isOk() } } }
        things("frank").andExpect { status { isOk() } }
    }
}
