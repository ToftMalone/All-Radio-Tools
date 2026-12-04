package com.allnetworktools.data.net

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import com.allnetworktools.R
import com.allnetworktools.data.CheckLevel
import com.allnetworktools.data.SecCheck
import com.allnetworktools.util.S
import com.allnetworktools.util.readAtMost
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.URL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext

/** Where traffic goes out with a VPN on: the address the Internet sees, who answers DNS, IPv6, and the way around it. */
data class VpnLeakResult(
    val vpnActive: Boolean,
    val vpnInterface: String?,
    /** As Cloudflare sees this connection: address and country. */
    val exitIp: String?,
    val exitCountry: String?,
    val exitOrg: String?,
    /** The DNS resolver's own address on the Internet (Akamai's whoami), and who runs it. */
    val resolverIp: String?,
    val resolverOrg: String?,
    /** The address an IPv6-only request leaves with, and the phone's own global IPv6 addresses outside the VPN. */
    val ipv6Exit: String?,
    val realIpv6: List<String>,
    /** The address seen when a request is sent straight on the Wi-Fi or mobile network: only when the VPN allows it. */
    val bypassIp: String?,
    val bypassOrg: String?,
)

/** Looks for traffic leaving outside the VPN, then says what it found and what to do. */
object VpnLeak {
    private const val TRACE = "https://www.cloudflare.com/cdn-cgi/trace"
    private const val TRACE6 = "https://[2606:4700:4700::1111]/cdn-cgi/trace"

    /** Resolvers that many VPNs use on purpose: answering DNS through one of them is not a leak. */
    private val publicResolvers = listOf("google", "cloudflare", "quad9", "opendns", "cisco", "nextdns", "adguard", "mullvad", "proton")

    private fun trace(url: String, network: Network? = null): Map<String, String>? = runCatching {
        val u = URL(url)
        val c = (network?.openConnection(u) ?: u.openConnection()) as HttpURLConnection
        c.connectTimeout = 5000; c.readTimeout = 5000
        try {
            c.inputStream.use { it.readAtMost(4096) }.toString(Charsets.UTF_8).lines()
                .mapNotNull { l -> l.split('=', limit = 2).takeIf { it.size == 2 }?.let { it[0] to it[1] } }.toMap()
        } finally {
            c.disconnect()
        }
    }.getOrNull()

    private suspend fun org(ip: String?): String? = ip?.let {
        runCatching { Whois.lookup(it).let { w -> w.description ?: w.netName ?: w.registrant } }.getOrNull()
    }

    @Suppress("DEPRECATION")
    suspend fun run(context: Context): VpnLeakResult = coroutineScope {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val active = cm?.activeNetwork
        val caps = active?.let { cm.getNetworkCapabilities(it) }
        val vpn = caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
        val vpnIface = if (vpn) active?.let { cm.getLinkProperties(it)?.interfaceName } else null
        val underlying = cm?.allNetworks.orEmpty().filter { n ->
            val nc = cm?.getNetworkCapabilities(n)
            nc != null && !nc.hasTransport(NetworkCapabilities.TRANSPORT_VPN) && nc.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        }
        val realV6 = underlying.flatMap { n ->
            cm?.getLinkProperties(n)?.linkAddresses.orEmpty().mapNotNull { la ->
                (la.address as? Inet6Address)?.takeIf { !it.isLinkLocalAddress && !it.isSiteLocalAddress && (it.address[0].toInt() and 0xFE) != 0xFC }?.hostAddress?.substringBefore('%')
            }
        }.distinct()
        val exit = async(Dispatchers.IO) { trace(TRACE) }
        val v6 = async(Dispatchers.IO) { trace(TRACE6)?.get("ip") }
        val resolver = async(Dispatchers.IO) {
            runCatching { InetAddress.getAllByName("whoami.akamai.net").filterIsInstance<Inet4Address>().firstOrNull()?.hostAddress }.getOrNull()
        }
        // A request bound to the Wi-Fi or mobile network: a VPN that blocks bypassing makes it fail.
        val bypass = async(Dispatchers.IO) { if (vpn) underlying.firstNotNullOfOrNull { trace(TRACE, it)?.get("ip") } else null }
        val e = exit.await()
        val exitIp = e?.get("ip")
        val r = resolver.await()
        val b = bypass.await()
        val orgs = withContext(Dispatchers.IO) {
            val a = async { org(exitIp) }
            val c = async { org(r) }
            val d = async { org(b) }
            Triple(a.await(), c.await(), d.await())
        }
        VpnLeakResult(vpn, vpnIface, exitIp, e?.get("loc"), orgs.first, r, orgs.second, v6.await(), realV6, b, orgs.third)
    }

    private fun prefix64(ip: String): String? = runCatching {
        val a = InetAddress.getByName(ip) as? Inet6Address ?: return null
        a.address.copyOf(8).joinToString(":") { "%02x".format(it) }
    }.getOrNull()

    fun checks(r: VpnLeakResult): List<SecCheck> = buildList {
        if (!r.vpnActive) {
            add(SecCheck(CheckLevel.Info, S(R.string.vpn_off_title), S(R.string.vpn_off_detail), S(R.string.vpn_off_fix)))
        } else {
            add(SecCheck(CheckLevel.Good, S(R.string.vpn_on_title, r.vpnInterface ?: "VPN"), S(R.string.vpn_on_detail)))
        }
        r.exitIp?.let { ip ->
            add(SecCheck(CheckLevel.Info, S(R.string.vpn_exit_title), listOfNotNull(ip, r.exitOrg, r.exitCountry?.takeIf { it.isNotBlank() }).joinToString(" · ")))
        }
        if (!r.vpnActive) return@buildList
        // Nothing reached Cloudflare: no leak can be ruled out, so none is claimed either.
        if (r.exitIp == null) {
            add(SecCheck(CheckLevel.Info, S(R.string.wa_noinet_title), S(R.string.wa_noinet_detail)))
            return@buildList
        }
        // The VPN does not carry this traffic: the Internet sees the provider's address. A local VPN app (ad blocker,
        // firewall) does this on purpose, so it is something to know rather than a leak.
        if (r.bypassIp != null && r.bypassIp == r.exitIp) {
            add(SecCheck(CheckLevel.Warn, S(R.string.vpn_notunnel_title), S(R.string.vpn_notunnel_detail, r.exitIp), S(R.string.vpn_bypass_fix)))
        } else if (r.bypassIp != null) {
            add(SecCheck(CheckLevel.Warn, S(R.string.vpn_bypass_title), S(R.string.vpn_bypass_detail, listOfNotNull(r.bypassIp, r.bypassOrg).joinToString(" · ")), S(R.string.vpn_bypass_fix)))
        }
        val v6 = r.ipv6Exit
        val leak6 = v6 != null && (v6 in r.realIpv6 || r.realIpv6.any { prefix64(it) != null && prefix64(it) == prefix64(v6) })
        when {
            leak6 -> add(SecCheck(CheckLevel.Bad, S(R.string.vpn_v6_leak_title), S(R.string.vpn_v6_leak_detail, v6!!), S(R.string.vpn_v6_leak_fix)))
            v6 == null -> add(SecCheck(CheckLevel.Good, S(R.string.vpn_v6_ok_title), S(R.string.vpn_v6_none_detail)))
            else -> add(SecCheck(CheckLevel.Good, S(R.string.vpn_v6_ok_title), S(R.string.vpn_v6_ok_detail, v6)))
        }
        val res = r.resolverIp
        if (res != null) {
            val who = listOfNotNull(res, r.resolverOrg).joinToString(" · ")
            val ro = r.resolverOrg?.lowercase()
            when {
                ro != null && r.bypassOrg != null && ro == r.bypassOrg.lowercase() && !r.bypassOrg.equals(r.exitOrg, ignoreCase = true) ->
                    add(SecCheck(CheckLevel.Bad, S(R.string.vpn_dns_leak_title), S(R.string.vpn_dns_leak_detail, who), S(R.string.vpn_dns_fix)))
                ro != null && r.exitOrg != null && ro != r.exitOrg.lowercase() && publicResolvers.none { it in ro } ->
                    add(SecCheck(CheckLevel.Warn, S(R.string.vpn_dns_maybe_title), S(R.string.vpn_dns_maybe_detail, who, r.exitOrg), S(R.string.vpn_dns_fix)))
                else -> add(SecCheck(CheckLevel.Good, S(R.string.vpn_dns_ok_title), S(R.string.vpn_dns_ok_detail, who)))
            }
        }
    }
}
