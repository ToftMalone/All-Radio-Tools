package com.allnetworktools.data.net

import android.annotation.SuppressLint
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import com.allnetworktools.data.DnsVerdict
import com.allnetworktools.data.RealProbes
import com.allnetworktools.data.TlsVerdict
import com.allnetworktools.util.readAtMost
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.URL
import java.security.MessageDigest
import kotlin.coroutines.resume
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

/** What the mobile network does to traffic, measured over mobile data only; null for what could not be measured. */
data class CarrierResult(
    /** A mobile data connection answered at all. */
    val reached: Boolean,
    /** Request headers the server received that the phone did not send, or received changed (name to value). */
    val added: List<Pair<String, String>>?,
    /** Headers of the answer that show a proxy on the way (Via, X-Cache…). */
    val proxy: List<String> = emptyList(),
    /** The same picture fetched over HTTP and HTTPS: true when they differ, null when either failed. */
    val contentChanged: Boolean? = null,
    val dns: DnsVerdict? = null,
    val tls: TlsVerdict? = null,
    /** Android's private DNS (DNS over TLS) on the mobile link. */
    val privateDns: Boolean? = null,
    val privateDnsServer: String? = null,
    /** The phone's own IPv4 address on the mobile network, and the one the Internet sees. */
    val localIp: String? = null,
    val exitIp: String? = null,
) {
    /** Added headers that carry the phone number or a subscriber identifier. */
    val identity: List<Pair<String, String>> get() = added.orEmpty().filter { (k, v) -> CarrierCheck.isIdentity(k, v) }
}

/**
 * Looks at what the carrier does to traffic, the way a site at the other end sees it: headers added to plain HTTP
 * requests (some carriers add the phone number), proxies, pictures recompressed, DNS answers rewritten, HTTPS
 * intercepted. Everything goes over the mobile network, even while Wi-Fi is on; nothing is changed anywhere.
 */
object CarrierCheck {
    /** Echoes the request headers it received, over plain HTTP so that the carrier's proxies can touch them. */
    const val ECHO = "http://httpbin.org/headers"
    /** A fixed picture, fetched over HTTP and HTTPS to compare what arrives. */
    private const val PICTURE = "httpbin.org/image/jpeg"

    /** What a mobile browser sends: carriers add their headers to browsing traffic. */
    val Sent = mapOf(
        "Host" to "httpbin.org",
        "User-Agent" to "Mozilla/5.0 (Linux; Android 15) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36",
        "Accept" to "application/json,text/html;q=0.9,*/*;q=0.8",
        "Accept-Encoding" to "identity",
        "Accept-Language" to "en",
    )

    /** Added by the echo service itself or by the HTTP client, never by the carrier. */
    private val NotCarrier = setOf("x-amzn-trace-id", "connection", "content-length")
    private val IdentityName = Regex(
        "msisdn|imsi|imei|uidh|(^|-)acr($|-)|subno|calling-?line|subscriber|phone-?number|x-up-|x-wap-|x-nokia|x-orange|x-sfr|x-bouygues|x-free|x-vf-|x-h3g|x-hutch",
        RegexOption.IGNORE_CASE,
    )
    private val PhoneLike = Regex("^\\+?\\d{9,15}$")
    private val ProxyName = Regex("^(via|x-cache.*|proxy-.*|x-squid.*|x-bluecoat.*|x-proxy.*|x-iinfo|x-varnish)$", RegexOption.IGNORE_CASE)

    /** The headers [received] by the server that the phone did not send as [sent]: what the path added or rewrote. */
    fun added(sent: Map<String, String>, received: Map<String, String>): List<Pair<String, String>> {
        val s = sent.mapKeys { it.key.lowercase() }
        return received.filter { (k, v) -> k.lowercase().let { it !in NotCarrier && s[it] != v } }.map { it.key to it.value }
    }

    /** A header carrying the phone number or a subscriber identifier ("X-MSISDN", Verizon's "X-UIDH"…). */
    fun isIdentity(name: String, value: String): Boolean = IdentityName.containsMatchIn(name) || PhoneLike.matches(value.trim())

    /** The answer's headers that show a proxy on the way. */
    fun proxy(headers: Map<String?, List<String>>): List<String> = headers.mapNotNull { (k, v) -> k?.takeIf { ProxyName.matches(it) }?.let { "$it: ${v.joinToString(", ")}" } }

    /**
     * A 100.64/10 (carrier NAT), private or 192.0.0.0/29 (IPv4 over an IPv6-only network) address: shared with other
     * subscribers, not reachable from the Internet.
     */
    fun shared(ip: String): Boolean = com.allnetworktools.data.MitmWatch.isPrivate(ip) || ip.startsWith("192.0.0.")

    // ---- Running it over mobile data ----------------------------------------------------------------

    /** Brings mobile data up (Wi-Fi may stay the default) and runs [block] on it; null when no mobile network answered. */
    @SuppressLint("MissingPermission")
    suspend fun <T> onMobileData(context: Context, timeoutMs: Long = 12_000, block: suspend (Network) -> T): T? {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return null
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        var callback: ConnectivityManager.NetworkCallback? = null
        try {
            val network = withTimeoutOrNull(timeoutMs) {
                suspendCancellableCoroutine<Network?> { cont ->
                    val cb = object : ConnectivityManager.NetworkCallback() {
                        override fun onAvailable(network: Network) {
                            if (cont.isActive) cont.resume(network)
                        }
                    }
                    callback = cb
                    runCatching { cm.requestNetwork(request, cb) }.onFailure { if (cont.isActive) cont.resume(null) }
                }
            } ?: return null
            return block(network)
        } finally {
            callback?.let { runCatching { cm.unregisterNetworkCallback(it) } }
        }
    }

    suspend fun run(context: Context): CarrierResult = onMobileData(context) { network -> run(context, network) } ?: CarrierResult(false, null)

    private suspend fun run(context: Context, network: Network): CarrierResult = coroutineScope {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val link = cm?.getLinkProperties(network)
        val echo = async(Dispatchers.IO) { echo(network) }
        val http = async(Dispatchers.IO) { picture(network, "http://$PICTURE") }
        val https = async(Dispatchers.IO) { picture(network, "https://$PICTURE") }
        val dns = async(Dispatchers.IO) { dnsVerdict(network) }
        val tls = async(Dispatchers.IO) { tlsVerdict(network) }
        val exit = async(Dispatchers.IO) { exitIp(network) }
        val e = echo.await()
        val a = http.await()
        val b = https.await()
        val ip = exit.await()
        CarrierResult(
            reached = e != null || a != null || b != null || ip != null,
            added = e?.first?.let { added(Sent, it) },
            proxy = e?.second.orEmpty(),
            contentChanged = if (a != null && b != null) !a.contentEquals(b) else null,
            dns = dns.await(),
            tls = tls.await(),
            privateDns = link?.isPrivateDnsActive,
            privateDnsServer = link?.privateDnsServerName,
            localIp = link?.linkAddresses?.firstOrNull { it.address is Inet4Address }?.address?.hostAddress,
            exitIp = ip,
        )
    }

    private fun open(network: Network, url: String): HttpURLConnection =
        (network.openConnection(URL(url)) as HttpURLConnection).apply {
            connectTimeout = 6000; readTimeout = 6000; instanceFollowRedirects = false; useCaches = false
        }

    /** The headers httpbin received, and the proxy headers of its answer. */
    private fun echo(network: Network): Pair<Map<String, String>, List<String>>? = runCatching {
        val c = open(network, ECHO)
        Sent.forEach { (k, v) -> if (k != "Host") c.setRequestProperty(k, v) }
        try {
            if (c.responseCode != 200) return null
            val body = c.inputStream.use { it.readAtMost(16_384) }.toString(Charsets.UTF_8)
            val h = JSONObject(body).getJSONObject("headers")
            h.keys().asSequence().associateWith { h.optString(it) } to proxy(c.headerFields)
        } finally {
            c.disconnect()
        }
    }.getOrNull()

    /** The picture's SHA-256. */
    private fun picture(network: Network, url: String): ByteArray? = runCatching {
        val c = open(network, url)
        c.setRequestProperty("User-Agent", Sent.getValue("User-Agent"))
        c.setRequestProperty("Accept", "image/avif,image/webp,image/*,*/*;q=0.8")
        c.setRequestProperty("Accept-Encoding", "identity")
        try {
            if (c.responseCode != 200) return null
            MessageDigest.getInstance("SHA-256").digest(c.inputStream.use { it.readAtMost(1_000_000) })
        } finally {
            c.disconnect()
        }
    }.getOrNull()

    private fun resolve(network: Network, host: String): List<String>? = try {
        network.getAllByName(host).filterIsInstance<Inet4Address>().mapNotNull { it.hostAddress }
    } catch (_: java.net.UnknownHostException) {
        emptyList()
    } catch (_: Exception) {
        null
    }

    /** As the Wi-Fi audit's: a name that cannot exist must stay unknown, known names must give their real addresses. */
    private fun dnsVerdict(network: Network): DnsVerdict? {
        val nx = resolve(network, "art-${java.util.UUID.randomUUID().toString().take(12)}.example.com") ?: return null
        val wrong = RealProbes.KnownAddresses.mapNotNull { (name, real) ->
            val got = resolve(network, name).orEmpty()
            if (got.isNotEmpty() && got.any { it !in real }) Triple(name, real.joinToString(", "), got.joinToString(", ")) else null
        }
        return DnsVerdict(nx.firstOrNull(), wrong)
    }

    private fun tlsVerdict(network: Network): TlsVerdict? {
        var reached = false
        for (host in listOf("www.google.com", "one.one.one.one", "www.wikipedia.org")) {
            val e = runCatching {
                val c = open(network, "https://$host/")
                c.requestMethod = "HEAD"
                try { c.responseCode } finally { c.disconnect() }
            }.exceptionOrNull()
            when {
                e == null -> reached = true
                e is javax.net.ssl.SSLHandshakeException || e is javax.net.ssl.SSLPeerUnverifiedException -> return TlsVerdict(host)
            }
        }
        return if (reached) TlsVerdict(null) else null
    }

    private fun exitIp(network: Network): String? = runCatching {
        val c = open(network, "https://www.cloudflare.com/cdn-cgi/trace")
        try {
            c.inputStream.use { it.readAtMost(4096) }.toString(Charsets.UTF_8).lines().firstOrNull { it.startsWith("ip=") }?.substringAfter('=')
        } finally {
            c.disconnect()
        }
    }.getOrNull()

}
