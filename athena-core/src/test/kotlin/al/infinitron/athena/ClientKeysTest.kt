package al.infinitron.athena

import java.net.InetAddress
import kotlin.test.Test
import kotlin.test.assertEquals

class ClientKeysTest {

    private fun ip(text: String) = InetAddress.ofLiteral(text)

    @Test
    fun `ipv4 keeps the full address`() {
        assertEquals("203.0.113.7/32", ClientKeys.ip(ip("203.0.113.7")))
    }

    @Test
    fun `ipv6 keys on the 64 prefix`() {
        assertEquals("2001:db8:1:2::/64", ClientKeys.ip(ip("2001:db8:1:2:aaaa::1")))
        assertEquals("2001:db8:1:2::/64", ClientKeys.ip(ip("2001:db8:1:2:bbbb::9")))
    }

    @Test
    fun `prefixes are configurable`() {
        assertEquals("203.0.113.0/24", ClientKeys.ip(ip("203.0.113.7"), v4Prefix = 24))
        assertEquals("2001:db8:1:2:aaaa::1/128", ClientKeys.ip(ip("2001:db8:1:2:aaaa::1"), v6Prefix = 128))
    }

    @Test
    fun `null is unknown`() {
        assertEquals(ClientKeys.UNKNOWN, ClientKeys.ip(null))
    }

    @Test
    fun `the longest run of zero groups is compressed`() {
        assertEquals("2001:0:0:1::/64", ClientKeys.ip(ip("2001:0:0:1:0:0:0:1")))
        assertEquals("::1/128", ClientKeys.ip(ip("::1"), v6Prefix = 128))
    }
}
