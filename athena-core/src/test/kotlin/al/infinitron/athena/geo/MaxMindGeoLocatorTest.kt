package al.infinitron.athena.geo

import java.net.InetAddress
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.FileTime
import java.time.Instant
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** Uses MaxMind's published test databases (fixed sample addresses with known locations). */
class MaxMindGeoLocatorTest {

    private fun resource(name: String): Path = Path.of(javaClass.getResource("/geo/$name")!!.toURI())
    private val city = resource("GeoIP2-City-Test.mmdb")
    private val asn = resource("GeoLite2-ASN-Test.mmdb")
    private fun ip(text: String) = InetAddress.ofLiteral(text)

    @Test
    fun `a known test address is located`() {
        MaxMindGeoLocator(city, asn).use { geo ->
            val info = assertNotNull(geo.locate(ip("81.2.69.142")))
            assertEquals("GB", info.countryCode)
            assertEquals("London", info.city)
            assertNotNull(info.latitude)
            assertNotNull(info.longitude)
            assertNotNull(info.accuracyRadiusKm)
            assertNotNull(info.dbDate)
            assertNotNull(geo.dbDate())
        }
    }

    @Test
    fun `asn comes from the asn file`() {
        MaxMindGeoLocator(city, asn).use { geo ->
            val info = assertNotNull(geo.locate(ip("1.0.0.1")))
            assertEquals(15169, info.asn)
            assertEquals("Google Inc.", info.asOrg)
        }
    }

    @Test
    fun `private and unknown addresses give null`() {
        MaxMindGeoLocator(city, asn).use { geo -> assertNull(geo.locate(ip("10.0.0.1"))) }
    }

    @Test
    fun `a missing file means no location, no exception`() {
        MaxMindGeoLocator(Path.of("nope.mmdb"), null).use { geo ->
            assertNull(geo.locate(ip("81.2.69.142")))
            assertNull(geo.dbDate())
        }
    }

    @Test
    fun `the reader is reopened when the file changes`() {
        val dir = createTempDirectory("athena-geo")
        val live = dir.resolve("city.mmdb")
        Files.copy(city, live)
        Files.setLastModifiedTime(live, FileTime.from(Instant.parse("2026-01-01T00:00:00Z")))
        val geo = MaxMindGeoLocator(live, null, recheckEvery = java.time.Duration.ZERO)
        assertEquals("GB", geo.locate(ip("81.2.69.142"))?.countryCode)

        Files.copy(asn, live, StandardCopyOption.REPLACE_EXISTING) // a file without city data
        Files.setLastModifiedTime(live, FileTime.from(Instant.parse("2026-02-01T00:00:00Z")))
        assertNull(geo.locate(ip("81.2.69.142")))
        geo.close()
    }
}
