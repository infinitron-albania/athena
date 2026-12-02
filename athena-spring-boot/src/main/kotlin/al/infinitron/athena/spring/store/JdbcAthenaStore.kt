package al.infinitron.athena.spring.store

import al.infinitron.athena.report.FlushBatch
import al.infinitron.athena.report.IncidentSink
import al.infinitron.athena.report.LocatedDelta
import al.infinitron.athena.report.UsageDelta
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.json.JsonMapper
import java.sql.Timestamp
import java.time.Instant
import java.time.temporal.ChronoUnit

/** Writes flushed batches into the `athena` schema, one transaction per batch. */
open class JdbcAthenaStore(protected val storage: AthenaStorage) : IncidentSink {

    protected val jdbc: JdbcClient = JdbcClient.create(storage.dataSource)
    protected val tx = TransactionTemplate(DataSourceTransactionManager(storage.dataSource))
    protected val json: JsonMapper = JsonMapper.builder().build()

    override fun write(batch: FlushBatch) {
        storage.ensureReady()
        tx.executeWithoutResult {
            batch.incidents.forEach(::upsert)
            batch.usage.forEach(::upsertUsage)
            if (batch.dropped > 0) addDropped(batch.now, batch.dropped)
            closeQuiet(batch)
        }
    }

    private fun upsert(located: LocatedDelta) {
        val d = located.delta
        val g = located.geo
        jdbc.sql(
            """
            INSERT INTO athena.incident (id, kind, rule, key_type, key, ip, user_id, method, path, reason, first_seen,
                last_seen, count, observed_count, blocked_until, details, country_code, country, region, city, latitude,
                longitude, accuracy_radius_km, asn, as_org, geo_db_date)
            VALUES (:id, :kind, :rule, :keyType, :key, CAST(:ip AS inet), :userId, :method, :path, :reason, :firstSeen,
                :lastSeen, :count, :observed, :blockedUntil, CAST(:details AS jsonb), :countryCode, :country, :region,
                :city, :latitude, :longitude, :radius, :asn, :asOrg, :geoDate)
            ON CONFLICT (id) DO UPDATE SET
                last_seen = greatest(incident.last_seen, EXCLUDED.last_seen),
                count = incident.count + EXCLUDED.count,
                observed_count = incident.observed_count + EXCLUDED.observed_count,
                blocked_until = CASE
                    WHEN incident.unblocked_at IS NOT NULL AND EXCLUDED.blocked_until <= incident.unblocked_at THEN incident.blocked_until
                    ELSE greatest(incident.blocked_until, EXCLUDED.blocked_until) END,
                reason = EXCLUDED.reason,
                path = EXCLUDED.path,
                details = incident.details || EXCLUDED.details
            """.trimIndent(),
        )
            .param("id", d.id).param("kind", d.kind).param("rule", d.rule).param("keyType", d.keyType.name)
            .param("key", d.key).param("ip", d.ip).param("userId", d.userId).param("method", d.method)
            .param("path", d.path).param("reason", d.reason).param("firstSeen", ts(d.firstSeen))
            .param("lastSeen", ts(d.lastSeen)).param("count", d.addedCount).param("observed", d.addedObserved)
            .param("blockedUntil", d.blockedUntil?.let(::ts)).param("details", json.writeValueAsString(d.details))
            .param("countryCode", g?.countryCode).param("country", g?.country).param("region", g?.region)
            .param("city", g?.city).param("latitude", g?.latitude).param("longitude", g?.longitude)
            .param("radius", g?.accuracyRadiusKm).param("asn", g?.asn).param("asOrg", g?.asOrg)
            .param("geoDate", g?.dbDate)
            .update()
    }

    private fun upsertUsage(u: UsageDelta) {
        jdbc.sql(
            """
            INSERT INTO athena.limit_usage (rule, hour, peak_ratio, keys_over_80, would_block, blocked)
            VALUES (:rule, :hour, :peak, :keys, :wouldBlock, :blocked)
            ON CONFLICT (rule, hour) DO UPDATE SET
                peak_ratio = greatest(limit_usage.peak_ratio, EXCLUDED.peak_ratio),
                keys_over_80 = greatest(limit_usage.keys_over_80, EXCLUDED.keys_over_80),
                would_block = limit_usage.would_block + EXCLUDED.would_block,
                blocked = limit_usage.blocked + EXCLUDED.blocked
            """.trimIndent(),
        )
            .param("rule", u.rule).param("hour", ts(u.hour)).param("peak", u.peakRatio).param("keys", u.keysOver80)
            .param("wouldBlock", u.addedWouldBlock).param("blocked", u.addedBlocked)
            .update()
    }

    private fun addDropped(now: Instant, dropped: Long) {
        jdbc.sql(
            """
            INSERT INTO athena.health (hour, dropped) VALUES (:hour, :dropped)
            ON CONFLICT (hour) DO UPDATE SET dropped = health.dropped + EXCLUDED.dropped
            """.trimIndent(),
        ).param("hour", ts(now.truncatedTo(ChronoUnit.HOURS))).param("dropped", dropped).update()
    }

    private fun closeQuiet(batch: FlushBatch) {
        jdbc.sql(
            """
            UPDATE athena.incident SET closed_at = last_seen + CAST(:closeAfter AS interval)
            WHERE closed_at IS NULL
              AND last_seen < CAST(:now AS timestamptz) - CAST(:closeAfter AS interval)
              AND (blocked_until IS NULL OR blocked_until < :now)
            """.trimIndent(),
        ).param("closeAfter", "${batch.closeAfter.seconds} seconds").param("now", ts(batch.now)).update()
    }

    protected fun ts(i: Instant): Timestamp = Timestamp.from(i)
}
