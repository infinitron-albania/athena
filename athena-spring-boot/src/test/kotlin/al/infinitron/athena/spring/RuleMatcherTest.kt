package al.infinitron.athena.spring

import al.infinitron.athena.KeyType
import java.time.Duration
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class RuleMatcherTest {

    private fun rule(name: String, key: KeyType, paths: List<String>, methods: Set<String> = emptySet()) =
        AthenaProperties.Rule(name = name, key = key, methods = methods, paths = paths, limit = 10, per = Duration.ofMinutes(1))

    private val matcher = RuleMatcher(
        rules = listOf(
            rule("login", KeyType.IP, listOf("/auth/login", "/auth/mfa/verify"), setOf("POST")),
            rule("reference", KeyType.IP, listOf("/reference/**"), setOf("GET")),
            rule("search", KeyType.USER, listOf("/search/**", "/catalog/products/*/offers"), setOf("GET")),
            rule("authenticated", KeyType.USER, listOf("/**")),
        ),
        exclude = listOf("/actuator/**", "/health"),
    )

    @Test
    fun `first match of the key type wins`() {
        assertEquals("search", matcher.match(KeyType.USER, "GET", "/search/products")?.name)
        assertEquals("search", matcher.match(KeyType.USER, "GET", "/catalog/products/42/offers")?.name)
        assertEquals("authenticated", matcher.match(KeyType.USER, "GET", "/orders")?.name)
    }

    @Test
    fun `the method filters`() {
        assertEquals("login", matcher.match(KeyType.IP, "POST", "/auth/login")?.name)
        assertNull(matcher.match(KeyType.IP, "GET", "/auth/login"))
        assertEquals("authenticated", matcher.match(KeyType.USER, "POST", "/search/products")?.name)
    }

    @Test
    fun `methods are compared without case`() {
        val lower = RuleMatcher(listOf(rule("x", KeyType.IP, listOf("/a"), setOf("post"))), emptyList())
        assertEquals("x", lower.match(KeyType.IP, "POST", "/a")?.name)
    }

    @Test
    fun `excluded paths are never matched`() {
        assertNull(matcher.match(KeyType.USER, "GET", "/health"))
        assertNull(matcher.match(KeyType.USER, "GET", "/actuator/health/readiness"))
    }

    @Test
    fun `an ip rule is not returned for users`() {
        assertNull(matcher.match(KeyType.USER, "GET", "/reference/municipalities").takeIf { it?.key == KeyType.IP })
        assertEquals("reference", matcher.match(KeyType.IP, "GET", "/reference/municipalities")?.name)
    }
}
