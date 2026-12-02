package al.infinitron.athena

import java.net.Inet4Address
import java.net.InetAddress

/** What a rule, or ATHENA as a whole, does with a request over its limit. */
enum class Mode {
    /** Nothing is checked. */
    OFF,

    /** Every decision is computed and reported, nobody is refused. */
    OBSERVE,

    /** Requests over the limit are refused. */
    ENFORCE,
}

/** What a limit counts: requests per client network, or per authenticated user. */
enum class KeyType { IP, USER }

/** The key a client is counted under. */
object ClientKeys {
    const val UNKNOWN = "unknown"

    /**
     * The client's network in CIDR text. IPv4 keeps the full address by default; IPv6 keys on the /64, because one IPv6
     * client usually controls a whole /64 and would otherwise get a fresh bucket per address.
     */
    fun ip(address: InetAddress?, v4Prefix: Int = 32, v6Prefix: Int = 64): String {
        if (address == null) return UNKNOWN
        val prefix = if (address is Inet4Address) v4Prefix else v6Prefix
        val bytes = address.address
        require(prefix in 0..bytes.size * 8) { "Prefix $prefix is out of range" }
        for (i in bytes.indices) {
            val keep = (prefix - i * 8).coerceIn(0, 8)
            bytes[i] = (bytes[i].toInt() and (0xFF shl (8 - keep))).toByte()
        }
        val network = InetAddress.getByAddress(bytes)
        val text = if (network is Inet4Address) network.hostAddress else compressIpv6(bytes)
        return "$text/$prefix"
    }

    /** RFC 5952 text: lower-case groups without leading zeros, the longest run (2+) of zero groups as `::`. */
    private fun compressIpv6(bytes: ByteArray): String {
        val groups = IntArray(8) { ((bytes[it * 2].toInt() and 0xFF) shl 8) or (bytes[it * 2 + 1].toInt() and 0xFF) }
        var bestStart = -1
        var bestLength = 0
        var i = 0
        while (i < 8) {
            if (groups[i] == 0) {
                val start = i
                while (i < 8 && groups[i] == 0) i++
                if (i - start > bestLength) {
                    bestStart = start
                    bestLength = i - start
                }
            } else {
                i++
            }
        }
        if (bestLength < 2) return groups.joinToString(":") { it.toString(16) }
        val head = groups.copyOfRange(0, bestStart).joinToString(":") { it.toString(16) }
        val tail = groups.copyOfRange(bestStart + bestLength, 8).joinToString(":") { it.toString(16) }
        return "$head::$tail"
    }
}
