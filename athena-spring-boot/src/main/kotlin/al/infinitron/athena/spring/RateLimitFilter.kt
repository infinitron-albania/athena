package al.infinitron.athena.spring

import al.infinitron.athena.Athena
import al.infinitron.athena.ClientKeys
import al.infinitron.athena.KeyType
import al.infinitron.athena.Mode
import al.infinitron.athena.limit.BucketStore
import al.infinitron.athena.limit.LimitSpec
import al.infinitron.athena.report.EventKinds
import al.infinitron.athena.report.SecurityEvent
import al.infinitron.athena.report.UsageTracker
import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.slf4j.LoggerFactory
import org.springframework.web.filter.OncePerRequestFilter
import java.time.Instant
import java.util.concurrent.atomic.AtomicReference

/**
 * One checkpoint. Registered twice: [KeyType.IP] before the security filters (cheap, rejects floods before any token is
 * parsed) and [KeyType.USER] after them (keyed on the verified user). Any failure inside it lets the request through:
 * the limiter never fails a request because of its own bug.
 */
class RateLimitFilter(
    private val keyType: KeyType,
    private val props: AthenaProperties,
    private val matcher: RuleMatcher,
    private val store: BucketStore,
    private val ips: ClientIpResolver,
    private val users: UserKeyResolver,
    private val responder: RateLimitResponder,
    private val athena: Athena,
    private val usage: UsageTracker,
) : OncePerRequestFilter() {

    private val lastError = AtomicReference(Instant.EPOCH)

    override fun getAlreadyFilteredAttributeName(): String = "athena.rate-limit.${keyType.name.lowercase()}.filtered"

    override fun doFilterInternal(request: HttpServletRequest, response: HttpServletResponse, chain: FilterChain) {
        val refused = try {
            check(request, response)
        } catch (e: Exception) {
            logRarely(e)
            false
        }
        if (!refused) chain.doFilter(request, response)
    }

    /** True when the request was refused and answered. */
    private fun check(request: HttpServletRequest, response: HttpServletResponse): Boolean {
        val path = request.requestURI.removePrefix(request.contextPath ?: "")
        val rule = matcher.match(keyType, request.method, path) ?: return false
        val mode = rule.mode ?: props.mode
        if (mode == Mode.OFF) return false

        val ip = ips.resolve(request)
        val key = when (keyType) {
            KeyType.IP -> ClientKeys.ip(ip, props.rateLimit.ipv4Prefix, props.rateLimit.ipv6Prefix)
            KeyType.USER -> users.resolve(request) ?: return false
        }
        val decision = store.tryConsume(LimitSpec(rule.name, rule.limit, rule.per), key)
        val enforce = mode == Mode.ENFORCE
        usage.record(rule.name, key, decision.usedRatio, blocked = !decision.allowed && enforce, wouldBlock = !decision.allowed && !enforce)
        if (decision.allowed) return false

        val now = athena.clock.instant()
        athena.report(
            SecurityEvent(
                kind = EventKinds.RATE_LIMIT, rule = rule.name, keyType = keyType, key = key, ip = ip?.hostAddress,
                userId = if (keyType == KeyType.USER) key else null, method = request.method, path = path,
                reason = "over ${rule.limit} per ${rule.per} on ${rule.name}", mode = mode, at = now,
                blockedUntil = if (enforce) now.plusSeconds(decision.retryAfterSeconds) else null,
            ),
        )
        if (!enforce) return false

        response.status = 429
        response.setHeader("Retry-After", decision.retryAfterSeconds.toString())
        responder.reject(request, response, rule, decision.retryAfterSeconds)
        return true
    }

    private fun logRarely(e: Exception) {
        val now = Instant.now()
        val last = lastError.get()
        if (now.isAfter(last.plusSeconds(60)) && lastError.compareAndSet(last, now)) {
            log.warn("ATHENA rate limit check failed, request let through", e)
        }
    }

    companion object {
        private val log = LoggerFactory.getLogger(RateLimitFilter::class.java)

        /** Before Spring Security's filter chain (-100). */
        const val IP_FILTER_ORDER = -200

        /** After Spring Security's filter chain: the security context holds the verified authentication. */
        const val USER_FILTER_ORDER = 0
    }
}
