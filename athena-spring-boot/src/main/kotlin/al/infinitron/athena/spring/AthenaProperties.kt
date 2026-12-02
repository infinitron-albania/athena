package al.infinitron.athena.spring

import al.infinitron.athena.KeyType
import al.infinitron.athena.Mode
import org.springframework.boot.context.properties.ConfigurationProperties
import java.nio.file.Path
import java.time.Duration

/** `athena.*` in the host's application.yaml. */
@ConfigurationProperties("athena")
data class AthenaProperties(
    /** False switches ATHENA off entirely: no filters, no worker, no store. */
    val enabled: Boolean = true,
    /** The default for every rule without its own mode. */
    val mode: Mode = Mode.OBSERVE,
    val rateLimit: RateLimit = RateLimit(),
    val reporting: Reporting = Reporting(),
    val geo: Geo = Geo(),
    val datasource: DataSource = DataSource(),
    val retention: Retention = Retention(),
) {
    data class RateLimit(
        /** Paths never limited (Spring path patterns), e.g. health checks. */
        val exclude: List<String> = emptyList(),
        /** Matched in order: the first rule of each key type that matches a request applies. */
        val rules: List<Rule> = emptyList(),
        /** Upper bound of buckets kept in memory across all rules. */
        val maxKeys: Long = 100_000,
        val ipv4Prefix: Int = 32,
        val ipv6Prefix: Int = 64,
    )

    /** At most [limit] requests per [per], counted per [key]. [methods] empty = any method. */
    data class Rule(
        val name: String,
        val key: KeyType,
        val methods: Set<String> = emptySet(),
        val paths: List<String>,
        val limit: Long,
        val per: Duration,
        val mode: Mode? = null,
    )

    data class Reporting(
        val queueCapacity: Int = 10_000,
        val flushInterval: Duration = Duration.ofSeconds(5),
        /** This many blocks from one key within [window] open an incident. */
        val threshold: Int = 5,
        val window: Duration = Duration.ofMinutes(5),
        /** An incident without events for this long is closed (unless it is still blocking). */
        val closeAfter: Duration = Duration.ofMinutes(15),
    )

    /** MaxMind GeoLite2 files; without them incidents are stored without a location. */
    data class Geo(val cityDb: Path? = null, val asnDb: Path? = null)

    /**
     * ATHENA's own connection pool. Without [url] it uses the host's `spring.datasource.*`. [poolSize] stays small so
     * ATHENA can never take connections from the API.
     */
    data class DataSource(
        val url: String? = null,
        val username: String? = null,
        val password: String? = null,
        val poolSize: Int = 2,
        val migrate: Boolean = true,
    )

    data class Retention(val days: Long = 90)
}
