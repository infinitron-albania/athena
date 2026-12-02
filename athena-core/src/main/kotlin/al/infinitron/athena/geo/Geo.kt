package al.infinitron.athena.geo

import com.maxmind.db.CHMCache
import com.maxmind.geoip2.DatabaseReader
import org.slf4j.LoggerFactory
import java.io.Closeable
import java.net.InetAddress
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

/** Where an address is, approximately. Any field can be missing. [dbDate]: when the database that answered was built. */
data class GeoInfo(
    val countryCode: String?,
    val country: String?,
    val region: String?,
    val city: String?,
    val latitude: Double?,
    val longitude: Double?,
    val accuracyRadiusKm: Int?,
    val asn: Long?,
    val asOrg: String?,
    val dbDate: LocalDate?,
)

fun interface GeoLocator {
    /** Null when nothing is known about [ip] (private ranges, no database). Never throws. */
    fun locate(ip: InetAddress): GeoInfo?

    companion object {
        val NONE = GeoLocator { null }

        /** The sentence MaxMind's GeoLite2 licence asks to show wherever its data is shown. */
        const val MAXMIND_ATTRIBUTION =
            "This product includes GeoLite2 data created by MaxMind, available from https://www.maxmind.com."
    }
}

/**
 * Reads MaxMind GeoLite2 City and ASN databases from local files: no network call per lookup. The files are replaced by
 * `geoipupdate` once a week; a changed file is reopened (checked at most every [recheckEvery]).
 */
class MaxMindGeoLocator(
    cityDb: Path?,
    asnDb: Path?,
    private val recheckEvery: Duration = Duration.ofMinutes(1),
) : GeoLocator, Closeable {

    private val log = LoggerFactory.getLogger(MaxMindGeoLocator::class.java)
    private val city = cityDb?.let(::Db)
    private val asn = asnDb?.let(::Db)

    private inner class Db(val path: Path) {
        private var reader: DatabaseReader? = null
        private var modified: FileTime? = null
        private var checkedAt: Instant = Instant.EPOCH

        @Synchronized
        fun reader(): DatabaseReader? {
            val now = Instant.now()
            if (reader != null && now < checkedAt.plus(recheckEvery)) return reader
            checkedAt = now
            val current = runCatching { Files.getLastModifiedTime(path) }.getOrNull()
            if (current == null) {
                close()
                return null
            }
            if (current != modified || reader == null) {
                close()
                reader = runCatching { DatabaseReader.Builder(path.toFile()).withCache(CHMCache()).build() }
                    .onFailure { log.warn("Cannot open GeoIP database {}: {}", path, it.message) }
                    .getOrNull()
                modified = current
            }
            return reader
        }

        @Synchronized
        fun close() {
            runCatching { reader?.close() }
            reader = null
        }
    }

    override fun locate(ip: InetAddress): GeoInfo? = try {
        val cityResponse = city?.reader()?.let { r -> runCatching { r.tryCity(ip).orElse(null) }.getOrNull() }
        val asnResponse = asn?.reader()?.let { r -> runCatching { r.tryAsn(ip).orElse(null) }.getOrNull() }
        if (cityResponse == null && asnResponse == null) {
            null
        } else {
            GeoInfo(
                countryCode = cityResponse?.country()?.isoCode(),
                country = cityResponse?.country()?.names()?.get("en"),
                region = cityResponse?.mostSpecificSubdivision()?.names()?.get("en"),
                city = cityResponse?.city()?.names()?.get("en"),
                latitude = cityResponse?.location()?.latitude(),
                longitude = cityResponse?.location()?.longitude(),
                accuracyRadiusKm = cityResponse?.location()?.accuracyRadius(),
                asn = asnResponse?.autonomousSystemNumber(),
                asOrg = asnResponse?.autonomousSystemOrganization(),
                dbDate = dbDate(),
            )
        }
    } catch (e: Exception) {
        log.debug("GeoIP lookup failed for {}", ip, e)
        null
    }

    /** Build date of the city database (or the ASN one when there is no city database). */
    fun dbDate(): LocalDate? = (city?.reader() ?: asn?.reader())
        ?.metadata()?.buildTime()?.atZone(ZoneOffset.UTC)?.toLocalDate()

    override fun close() {
        city?.close()
        asn?.close()
    }
}
