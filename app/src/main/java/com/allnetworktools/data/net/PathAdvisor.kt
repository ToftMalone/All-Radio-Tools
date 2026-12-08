package com.allnetworktools.data.net

import java.net.Inet6Address
import java.net.NetworkInterface

/** What a traceroute tells about the way out to the internet. */
sealed interface PathTip {
    /** Two home routers in a row, each translating addresses: [first] then [second]. */
    data class DoubleNat(val first: String, val second: String) : PathTip

    /** The operator shares one public address between several customers ([hop] is in 100.64.0.0/10). */
    data class CarrierNat(val hop: String) : PathTip

    /** No public IPv6 address on this phone: everything goes through IPv4 and its address translation. */
    data object NoIpv6 : PathTip

    /** The largest packet that crosses the path whole is [mtu] bytes, under the usual 1500. */
    data class SmallMtu(val mtu: Int) : PathTip
}

object PathAdvisor {
    /** Ethernet's packet size: anything smaller on the way means a tunnel (PPPoE, VPN, 4G) or a misconfiguration. */
    const val ETHERNET_MTU = 1500
    /** PPPoE's 1492 is the norm on many lines: only below this is it worth a word. */
    const val MTU_WORTH_SAYING = 1492
    /** IPv4 header (20) and ICMP header (8) on top of a ping's payload. */
    const val ICMP_OVERHEAD = 28

    /**
     * The advice from the hops' addresses (in order, null for a silent hop), whether the phone has a public IPv6 address,
     * and the path MTU if it was measured.
     */
    fun advise(hops: List<String?>, hasIpv6: Boolean, mtu: Int?): List<PathTip> {
        val tips = mutableListOf<PathTip>()
        val first = hops.getOrNull(0)
        val second = hops.getOrNull(1)
        // A home router hands out 192.168.x.x or 172.16-31.x.x; operators number their own routers in 10.x.x.x as often
        // as not, so a 10.x second hop proves nothing.
        if (first != null && second != null && homeRange(first) && homeRange(second)) tips += PathTip.DoubleNat(first, second)
        hops.firstOrNull { it != null && carrierNat(it) }?.let { tips += PathTip.CarrierNat(it) }
        if (!hasIpv6) tips += PathTip.NoIpv6
        if (mtu != null && mtu < MTU_WORTH_SAYING) tips += PathTip.SmallMtu(mtu)
        return tips
    }

    private fun octets(ip: String): List<Int>? = ip.split('.').takeIf { it.size == 4 }?.map { it.toIntOrNull() ?: return null }

    fun homeRange(ip: String): Boolean {
        val o = octets(ip) ?: return false
        return o[0] == 192 && o[1] == 168 || o[0] == 172 && o[1] in 16..31
    }

    fun carrierNat(ip: String): Boolean {
        val o = octets(ip) ?: return false
        return o[0] == 100 && o[1] in 64..127
    }

    /** True when an interface of the phone that is up has a public (global) IPv6 address. */
    fun hasPublicIpv6(): Boolean = runCatching {
        NetworkInterface.getNetworkInterfaces().toList().any { ni ->
            ni.isUp && !ni.isLoopback && ni.inetAddresses.toList().any { a ->
                a is Inet6Address && !a.isLinkLocalAddress && !a.isLoopbackAddress && !a.isSiteLocalAddress &&
                    (a.address[0].toInt() and 0xFE) != 0xFC
            }
        }
    }.getOrDefault(true)

    /**
     * The path MTU to an IPv4 [ping] target, by pings that may not be fragmented: [probe] sends one with a payload of
     * the given size and says whether it came back, or the MTU a router or the phone itself reported. Null when not
     * even a small one comes back (the target ignores pings, or the system's ping cannot forbid fragmentation).
     */
    suspend fun pathMtu(probe: suspend (payload: Int) -> MtuProbe): Int? {
        val full = ETHERNET_MTU - ICMP_OVERHEAD
        val top = probe(full)
        if (top.ok) return ETHERNET_MTU
        top.reportedMtu?.takeIf { it in 576 until ETHERNET_MTU }?.let { m -> if (probe(m - ICMP_OVERHEAD).ok) return m }
        if (!probe(MIN_PAYLOAD).ok) return null
        var lo = MIN_PAYLOAD
        var hi = full
        // Payload sizes that come back and that do not, narrowed to within 4 bytes.
        while (hi - lo > 4) {
            val mid = (lo + hi) / 2
            if (probe(mid).ok) lo = mid else hi = mid
        }
        return lo + ICMP_OVERHEAD
    }

    private const val MIN_PAYLOAD = 548
}

/** One ping that may not be fragmented: whether it came back, and the MTU reported if it was refused as too big. */
data class MtuProbe(val ok: Boolean, val reportedMtu: Int? = null)
