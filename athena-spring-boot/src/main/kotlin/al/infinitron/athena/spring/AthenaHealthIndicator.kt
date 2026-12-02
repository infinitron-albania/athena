package al.infinitron.athena.spring

import al.infinitron.athena.report.ReportingWorker
import org.springframework.boot.health.contributor.Health
import org.springframework.boot.health.contributor.HealthIndicator

/**
 * Always UP: ATHENA being unable to write must never take the host out of its load balancer. The details say what is
 * wrong (queue size, dropped events, last flush, last error, GeoIP database date).
 */
class AthenaHealthIndicator(private val worker: ReportingWorker) : HealthIndicator {
    override fun health(): Health {
        val h = worker.health()
        return Health.up()
            .withDetail("queueSize", h.queueSize)
            .withDetail("droppedTotal", h.droppedTotal)
            .withDetail("lastFlushAt", h.lastFlushAt?.toString() ?: "never")
            .withDetail("lastError", h.lastError ?: "none")
            .withDetail("geoDbDate", h.geoDbDate?.toString() ?: "none")
            .build()
    }
}
