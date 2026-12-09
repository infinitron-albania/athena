package al.infinitron.athena.spring

import al.infinitron.athena.geo.GeoLocator
import al.infinitron.athena.report.ReportingWorker
import al.infinitron.athena.report.WorkerHealth
import al.infinitron.athena.spring.store.AthenaStorage
import org.springframework.jdbc.core.simple.JdbcClient
import java.sql.ResultSet
import java.sql.Timestamp
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import tools.jackson.databind.json.JsonMapper

data class IncidentFilter(
    val from: Instant,
    val to: Instant,
    val kind: String? = null,
    val rule: String? = null,
    val countryCode: String? = null,
)

data class Page<T>(val items: List<T>, val page: Int, val size: Int, val total: Long)

/** A row of the incident list. [blocking]: the block is still in force right now. */
data class IncidentSummary(
    val id: UUID,
    val kind: String,
    val rule: String,
    val ip: String?,
    val userId: String?,
    val countryCode: String?,
    val city: String?,
    val reason: String,
    val firstSeen: Instant,
    val lastSeen: Instant,
    val count: Long,
    val observedCount: Long,
    val blocking: Boolean,
)

data class IncidentDetail(
    val id: UUID,
    val kind: String,
    val rule: String,
    val keyType: String,
    val key: String,
    val ip: String?,
    val userId: String?,
    val method: String?,
    val path: String?,
    val reason: String,
    val firstSeen: Instant,
    val lastSeen: Instant,
    val closedAt: Instant?,
    val count: Long,
    val observedCount: Long,
    val blockedUntil: Instant?,
    val unblockedAt: Instant?,
    val unblockedBy: String?,
    val details: Map<String, String>,
    val countryCode: String?,
    val country: String?,
    val region: String?,
    val city: String?,
    val latitude: Double?,
    val longitude: Double?,
    val accuracyRadiusKm: Int?,
    val asn: Long?,
    val asOrg: String?,
    val geoDbDate: LocalDate?,
    val blocking: Boolean,
    /** MaxMind's attribution, present when the incident has a location. */
    val attribution: String?,
)

/** Incidents near each other (coordinates rounded to 0.1°): how many, how many requests, and up to 50 of their ids. */
data class MapPoint(val latitude: Double, val longitude: Double, val incidents: Long, val requests: Long, val incidentIds: List<UUID>)

data class UsageRow(val rule: String, val hour: Instant, val peakRatio: Double, val keysOver80: Long, val wouldBlock: Long, val blocked: Long)

data class ActiveBlock(val incident: IncidentSummary, val blockedUntil: Instant)

/** Totals over every incident the filter matches: requests are the incidents' counts summed; an incident without an IP or a user counts in neither distinct total. */
data class AthenaSummary(val incidents: Long, val requests: Long, val observedRequests: Long, val distinctIps: Long, val distinctUsers: Long)

data class AthenaHealth(val worker: WorkerHealth, val droppedLast24h: Long)

/** Read-only answers for an admin page. Newest first everywhere. */
class AthenaQueries(private val storage: AthenaStorage, private val worker: ReportingWorker, private val clock: Clock) {

    private val jdbc = JdbcClient.create(storage.dataSource)
    private val json = JsonMapper.builder().build()

    private val summaryColumns = """
        id, kind, rule, host(ip) AS ip, user_id, country_code, city, reason, first_seen, last_seen, count, observed_count,
        (closed_at IS NULL AND blocked_until > :now) AS blocking
    """.trimIndent()

    fun incidents(filter: IncidentFilter, page: Int, size: Int): Page<IncidentSummary> {
        storage.ensureReady()
        val where = where(filter)
        val total = jdbc.sql("SELECT count(*) FROM athena.incident WHERE $where").bind(filter).query(Long::class.java).single()
        val items = jdbc.sql("SELECT $summaryColumns FROM athena.incident WHERE $where ORDER BY last_seen DESC LIMIT :limit OFFSET :offset")
            .bind(filter).param("now", ts(clock.instant())).param("limit", size).param("offset", page.toLong() * size)
            .query { rs, _ -> summary(rs) }.list()
        return Page(items, page, size, total)
    }

    fun summary(filter: IncidentFilter): AthenaSummary {
        storage.ensureReady()
        return jdbc.sql(
            """
            SELECT count(*) AS incidents, coalesce(sum(count), 0) AS requests, coalesce(sum(observed_count), 0) AS observed,
                   count(DISTINCT ip) AS ips, count(DISTINCT user_id) AS users
            FROM athena.incident WHERE ${where(filter)}
            """.trimIndent(),
        ).bind(filter).query { rs, _ ->
            AthenaSummary(rs.getLong("incidents"), rs.getLong("requests"), rs.getLong("observed"), rs.getLong("ips"), rs.getLong("users"))
        }.single()
    }

    fun incident(id: UUID): IncidentDetail? {
        storage.ensureReady()
        return jdbc.sql(
            """
            SELECT *, host(ip) AS ip_text, details::text AS details_text,
                   (closed_at IS NULL AND blocked_until > :now) AS blocking
            FROM athena.incident WHERE id = :id
            """.trimIndent(),
        ).param("id", id).param("now", ts(clock.instant())).query { rs, _ -> detail(rs) }.optional().orElse(null)
    }

    fun map(from: Instant, to: Instant): List<MapPoint> {
        storage.ensureReady()
        return jdbc.sql(
            """
            SELECT round(latitude::numeric, 1)::float8 AS lat, round(longitude::numeric, 1)::float8 AS lon,
                   count(*) AS incidents, sum(count) AS requests,
                   (array_agg(id ORDER BY last_seen DESC))[1 : 50] AS ids
            FROM athena.incident
            WHERE latitude IS NOT NULL AND longitude IS NOT NULL AND last_seen >= :from AND last_seen < :to
            GROUP BY 1, 2
            ORDER BY requests DESC
            """.trimIndent(),
        ).param("from", ts(from)).param("to", ts(to)).query { rs, _ ->
            @Suppress("UNCHECKED_CAST")
            val ids = (rs.getArray("ids").array as Array<Any>).map { it as UUID }
            MapPoint(rs.getDouble("lat"), rs.getDouble("lon"), rs.getLong("incidents"), rs.getLong("requests"), ids)
        }.list()
    }

    fun usage(from: Instant, to: Instant): List<UsageRow> {
        storage.ensureReady()
        return jdbc.sql(
            """
            SELECT rule, hour, peak_ratio, keys_over_80, would_block, blocked FROM athena.limit_usage
            WHERE hour >= :from AND hour < :to ORDER BY hour DESC, rule
            """.trimIndent(),
        ).param("from", ts(from)).param("to", ts(to)).query { rs, _ ->
            UsageRow(
                rs.getString("rule"), rs.getTimestamp("hour").toInstant(), rs.getDouble("peak_ratio"), rs.getLong("keys_over_80"),
                rs.getLong("would_block"), rs.getLong("blocked"),
            )
        }.list()
    }

    /** What is blocking someone right now, soonest to lift first. */
    fun activeBlocks(): List<ActiveBlock> {
        storage.ensureReady()
        return jdbc.sql(
            """
            SELECT $summaryColumns, blocked_until FROM athena.incident
            WHERE closed_at IS NULL AND blocked_until > :now ORDER BY blocked_until
            """.trimIndent(),
        ).param("now", ts(clock.instant())).query { rs, _ -> ActiveBlock(summary(rs), rs.getTimestamp("blocked_until").toInstant()) }.list()
    }

    fun health(): AthenaHealth {
        val dropped = runCatching {
            storage.ensureReady()
            jdbc.sql("SELECT coalesce(sum(dropped), 0) FROM athena.health WHERE hour >= :since")
                .param("since", ts(clock.instant().minus(Duration.ofHours(24)))).query(Long::class.java).single()
        }.getOrDefault(0L)
        return AthenaHealth(worker.health(), dropped)
    }

    private fun summary(rs: ResultSet) = IncidentSummary(
        id = rs.getObject("id", UUID::class.java), kind = rs.getString("kind"), rule = rs.getString("rule"),
        ip = rs.getString("ip"), userId = rs.getString("user_id"), countryCode = rs.getString("country_code"),
        city = rs.getString("city"), reason = rs.getString("reason"), firstSeen = rs.getTimestamp("first_seen").toInstant(),
        lastSeen = rs.getTimestamp("last_seen").toInstant(), count = rs.getLong("count"),
        observedCount = rs.getLong("observed_count"), blocking = rs.getBoolean("blocking"),
    )

    @Suppress("UNCHECKED_CAST")
    private fun detail(rs: ResultSet): IncidentDetail {
        val latitude = rs.getObject("latitude") as Double?
        return IncidentDetail(
            id = rs.getObject("id", UUID::class.java), kind = rs.getString("kind"), rule = rs.getString("rule"),
            keyType = rs.getString("key_type"), key = rs.getString("key"), ip = rs.getString("ip_text"),
            userId = rs.getString("user_id"), method = rs.getString("method"), path = rs.getString("path"),
            reason = rs.getString("reason"), firstSeen = rs.getTimestamp("first_seen").toInstant(),
            lastSeen = rs.getTimestamp("last_seen").toInstant(), closedAt = rs.getTimestamp("closed_at")?.toInstant(),
            count = rs.getLong("count"), observedCount = rs.getLong("observed_count"),
            blockedUntil = rs.getTimestamp("blocked_until")?.toInstant(), unblockedAt = rs.getTimestamp("unblocked_at")?.toInstant(),
            unblockedBy = rs.getString("unblocked_by"),
            details = (json.readValue(rs.getString("details_text"), Map::class.java) as Map<String, Any?>).mapValues { it.value.toString() },
            countryCode = rs.getString("country_code"), country = rs.getString("country"), region = rs.getString("region"),
            city = rs.getString("city"), latitude = latitude, longitude = rs.getObject("longitude") as Double?,
            accuracyRadiusKm = rs.getObject("accuracy_radius_km") as Int?, asn = rs.getObject("asn") as Long?,
            asOrg = rs.getString("as_org"), geoDbDate = rs.getDate("geo_db_date")?.toLocalDate(),
            blocking = rs.getBoolean("blocking"),
            attribution = if (latitude != null || rs.getString("country_code") != null) GeoLocator.MAXMIND_ATTRIBUTION else null,
        )
    }

    private fun where(filter: IncidentFilter) = buildString {
        append("last_seen >= :from AND last_seen < :to")
        if (filter.kind != null) append(" AND kind = :kind")
        if (filter.rule != null) append(" AND rule = :rule")
        if (filter.countryCode != null) append(" AND country_code = :country")
    }

    private fun JdbcClient.StatementSpec.bind(filter: IncidentFilter) = param("from", ts(filter.from)).param("to", ts(filter.to))
        .let { if (filter.kind != null) it.param("kind", filter.kind) else it }
        .let { if (filter.rule != null) it.param("rule", filter.rule) else it }
        .let { if (filter.countryCode != null) it.param("country", filter.countryCode) else it }

    private fun ts(i: Instant) = Timestamp.from(i)
}
