package al.infinitron.athena.report

import al.infinitron.athena.KeyType
import al.infinitron.athena.Mode
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset

/** A clock the test moves by hand. */
class ManualClock(var now: Instant = Instant.parse("2026-12-02T10:00:00Z")) : Clock() {
    override fun getZone(): ZoneId = ZoneOffset.UTC
    override fun withZone(zone: ZoneId?): Clock = this
    override fun instant(): Instant = now
    fun advance(d: Duration) { now = now.plus(d) }
}

fun event(
    clock: Clock,
    key: String = "203.0.113.7/32",
    kind: String = EventKinds.RATE_LIMIT,
    rule: String = "auth-login",
    mode: Mode = Mode.ENFORCE,
    blockedUntil: Instant? = null,
    details: Map<String, String> = emptyMap(),
) = SecurityEvent(
    kind = kind, rule = rule, keyType = KeyType.IP, key = key, ip = "203.0.113.7", userId = null,
    method = "POST", path = "/auth/login", reason = "over 20/PT1M on $rule", mode = mode, at = clock.instant(),
    blockedUntil = blockedUntil, details = details,
)
