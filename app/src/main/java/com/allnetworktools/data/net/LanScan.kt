package com.allnetworktools.data.net

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import com.allnetworktools.ui.theme.Sym
import java.net.Inet4Address
import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import com.allnetworktools.R
import com.allnetworktools.util.S

enum class LanCategory(val label: String) { Network(S(R.string.network)), Computers(S(R.string.computers)), Media(S(R.string.multimedia)), Home(S(R.string.smart_home)), Other(S(R.string.others)) }

data class LanDevice(
    val ip: String,
    val hostname: String? = null,
    val mdnsName: String? = null,
    val services: Set<String> = emptySet(),
    val openPorts: Set<Int> = emptySet(),
    val ms: Float? = null,
    val isSelf: Boolean = false,
    val isGateway: Boolean = false,
    /** Only its ARP answer says it is there: it answered nothing else, and a router answering ARP for others looks the same. */
    val silent: Boolean = false,
) {
    val lastOctet: Int get() = ip.substringAfterLast('.').toIntOrNull() ?: 0
    /** Numeric order of the whole address, so a /20 lists 10.0.1.5 after 10.0.0.200. */
    val order: Long get() = ip.split('.').fold(0L) { a, p -> a * 256 + (p.toLongOrNull() ?: 0) }

    val name: String get() = when {
        isSelf -> android.os.Build.MODEL
        mdnsName != null -> mdnsName
        hostname != null -> hostname.substringBefore('.')
        isGateway -> S(R.string.gateway)
        else -> S(R.string.unknown_device)
    }

    private fun has(vararg types: String) = types.any { t -> services.any { it.startsWith(t) } }
    private val host get() = (hostname.orEmpty() + " " + mdnsName.orEmpty()).lowercase()

    /** icon, type label, category */
    val kind: Triple<String, String, LanCategory> get() = when {
        isGateway -> Triple(Sym.Router, S(R.string.gateway), LanCategory.Network)
        isSelf -> Triple(Sym.Smartphone, S(R.string.this_device), LanCategory.Computers)
        has("_googlecast", "_upnp-media", "_amzn-wplay", "_androidtvremote") -> Triple(Sym.Cast, S(R.string.media_player), LanCategory.Media)
        // A Mac is an AirPlay receiver too: its name tells it apart.
        listOf("macbook", "imac", "mac mini", "mac-mini", "mac studio", "mac-studio", "mac pro", "mac-pro").any { it in host } -> Triple(Sym.Laptop, S(R.string.computer), LanCategory.Computers)
        has("_airplay", "_raop") || "tv" in host -> Triple(Sym.Tv, S(R.string.tv_airplay), LanCategory.Media)
        has("_spotify-connect", "_sonos") -> Triple(Sym.Speaker, S(R.string.speaker), LanCategory.Media)
        has("_ipp", "_printer", "_pdl-datastream", "_scanner", "_uscan", "_privet") || 9100 in openPorts || 631 in openPorts -> Triple(Sym.Print, S(R.string.printer), LanCategory.Computers)
        has("_hap", "_hue", "_matter", "_home-assistant", "_esphomelib") || 8123 in openPorts || 1883 in openPorts -> Triple(Sym.Lightbulb, S(R.string.home_automation), LanCategory.Home)
        listOf("ps4", "ps5", "xbox", "switch", "playstation").any { it in host } -> Triple(Sym.Gamepad, "Console", LanCategory.Media)
        has("_smb", "_afpovertcp", "_nfs") && (5000 in openPorts || 5001 in openPorts || "nas" in host || "synology" in host) -> Triple(Sym.Storage, S(R.string.network_storage), LanCategory.Computers)
        62078 in openPorts || has("_apple-mobdev2") || listOf("iphone", "ipad", "android", "galaxy", "pixel", "redmi", "oneplus").any { it in host } -> Triple(Sym.Smartphone, S(R.string.phone_tablet), LanCategory.Computers)
        has("_companion-link", "_workstation", "_ssh", "_sftp") || 3389 in openPorts || 22 in openPorts ||
            listOf("macbook", "imac", "laptop", "desktop", "pc-").any { it in host } -> Triple(Sym.Laptop, S(R.string.computer), LanCategory.Computers)
        445 in openPorts || 139 in openPorts -> Triple(Sym.Laptop, S(R.string.computer_smb), LanCategory.Computers)
        listOf("esp", "tasmota", "shelly", "tuya", "sonoff").any { it in host } -> Triple(Sym.Memory, S(R.string.iot_module), LanCategory.Home)
        else -> Triple(Sym.DevicesOther, S(R.string.device_2), LanCategory.Other)
    }
}

/** [done]: the sweep is over and the names are in; [watching]: the network is still watched for devices waking up. */
data class LanProgress(val scanned: Int, val total: Int, val devices: List<LanDevice>, val done: Boolean, val watching: Boolean = false)

/** The prefix actually swept on the Wi-Fi's own network: a bigger one is cut to the /20 around this device (4,094 addresses). */
fun sweptPrefix(prefix: Int?): Int = (prefix ?: 24).coerceIn(LanTarget.MIN_PREFIX, 30)

/** "192.168.0.0/22": the network swept around [ip]. */
fun subnetLabel(ip: String, prefix: Int?): String {
    val p = sweptPrefix(prefix)
    val parts = ip.split('.').map { it.toInt() }
    val net = ((parts[0] shl 24) or (parts[1] shl 16) or (parts[2] shl 8) or parts[3]) and (-1 shl (32 - p))
    return "${(net ushr 24) and 255}.${(net ushr 16) and 255}.${(net ushr 8) and 255}.${net and 255}/$p"
}

/** Hosts of the subnet around [ip], at most the /20 around it. */
fun subnetHosts(ip: String, prefix: Int): List<String> {
    val parts = ip.split('.').map { it.toInt() }
    val p = sweptPrefix(prefix)
    val self = (parts[0] shl 24) or (parts[1] shl 16) or (parts[2] shl 8) or parts[3]
    val mask = (-1 shl (32 - p))
    val net = self and mask
    val count = (1 shl (32 - p)) - 2
    return (1..count).map { i ->
        val v = net + i
        "${(v ushr 24) and 255}.${(v ushr 16) and 255}.${(v ushr 8) and 255}.${v and 255}"
    }
}

/**
 * A network typed by the user to scan instead of the Wi-Fi's own: behind a second router (double NAT), the devices of
 * the other network are still reachable from here. "192.168.0.0/24", "10.0.0.0/22", or one address (its /24).
 */
data class LanTarget(val network: Int, val prefix: Int) {
    val label: String get() = "${ipOf(network)}/$prefix"
    val hosts: List<String> get() = (1..(1 shl (32 - prefix)) - 2).map { ipOf(network + it) }
    fun contains(ip: String?): Boolean = ip != null && intOf(ip)?.let { it and maskOf(prefix) == network } == true

    enum class Error { Invalid, TooLarge, NotPrivate }

    companion object {
        /** At most a /20: 4,094 addresses, about a minute and a half. */
        const val MIN_PREFIX = 20

        fun parse(text: String): Pair<LanTarget?, Error?> {
            val t = text.trim()
            val m = Regex("""^(\d{1,3}(?:\.\d{1,3}){3})(?:\s*/\s*(\d{1,2}))?$""").matchEntire(t) ?: return null to Error.Invalid
            val ip = intOf(m.groupValues[1]) ?: return null to Error.Invalid
            val prefix = m.groupValues[2].ifEmpty { "24" }.toInt()
            if (prefix > 30) return null to Error.Invalid
            if (prefix < MIN_PREFIX) return null to Error.TooLarge
            if (!isPrivate(ip)) return null to Error.NotPrivate
            return LanTarget(ip and maskOf(prefix), prefix) to null
        }

        /** 10/8, 172.16/12, 192.168/16, 100.64/10 (an operator's NAT), 169.254/16 (link-local). */
        fun isPrivate(ip: Int): Boolean {
            fun inNet(net: String, p: Int) = ip and maskOf(p) == intOf(net)!!
            return inNet("10.0.0.0", 8) || inNet("172.16.0.0", 12) || inNet("192.168.0.0", 16) || inNet("100.64.0.0", 10) || inNet("169.254.0.0", 16)
        }

        /** A private address other than a link-local one: a device of a local network. */
        fun isLan(ip: String): Boolean = intOf(ip)?.let { isPrivate(it) && it ushr 16 != 0xA9FE } == true

        private fun maskOf(p: Int) = if (p == 0) 0 else -1 shl (32 - p)
        private fun ipOf(v: Int) = "${(v ushr 24) and 255}.${(v ushr 16) and 255}.${(v ushr 8) and 255}.${v and 255}"
        private fun intOf(ip: String): Int? {
            val p = ip.split('.').map { it.toIntOrNull() ?: return null }
            if (p.size != 4 || p.any { it !in 0..255 }) return null
            return (p[0] shl 24) or (p[1] shl 16) or (p[2] shl 8) or p[3]
        }
    }
}

class LanScanner(private val context: Context) {
    private val nsd = context.getSystemService(NsdManager::class.java)

    private val serviceTypes = listOf(
        "_googlecast._tcp", "_airplay._tcp", "_raop._tcp", "_spotify-connect._tcp", "_ipp._tcp", "_printer._tcp",
        "_pdl-datastream._tcp", "_hap._tcp", "_hue._tcp", "_matter._tcp", "_home-assistant._tcp", "_smb._tcp",
        "_afpovertcp._tcp", "_companion-link._tcp", "_workstation._tcp", "_ssh._tcp", "_http._tcp", "_sonos._tcp", "_esphomelib._tcp",
    )

    /** mDNS announcements seen during the scan: ip → (service name, types). */
    private fun mdns(): Flow<Pair<String, Pair<String, String>>> = callbackFlow {
        val mgr = nsd ?: run { awaitClose { }; return@callbackFlow }
        val resolveLock = Mutex()
        val scope = this
        val listeners = serviceTypes.map { type ->
            object : NsdManager.DiscoveryListener {
                override fun onDiscoveryStarted(serviceType: String) = Unit
                override fun onDiscoveryStopped(serviceType: String) = Unit
                override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
                override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
                override fun onServiceLost(info: NsdServiceInfo) = Unit
                override fun onServiceFound(info: NsdServiceInfo) {
                    scope.launch {
                        resolveLock.withLock { resolve(mgr, info) }?.let { (ip, name) -> trySend(ip to (name to type)) }
                    }
                }
            }
        }
        listeners.forEachIndexed { i, l -> runCatching { mgr.discoverServices(serviceTypes[i], NsdManager.PROTOCOL_DNS_SD, l) } }
        awaitClose { listeners.forEach { runCatching { mgr.stopServiceDiscovery(it) } } }
    }

    /** NsdManager resolves one service at a time, hence the caller's lock. */
    @Suppress("DEPRECATION")
    private suspend fun resolve(mgr: NsdManager, info: NsdServiceInfo): Pair<String, String>? = withTimeoutOrNull(3000) {
        suspendCancellableCoroutine { cont ->
            mgr.resolveService(info, object : NsdManager.ResolveListener {
                override fun onResolveFailed(s: NsdServiceInfo, errorCode: Int) {
                    if (cont.isActive) cont.resume(null)
                }

                override fun onServiceResolved(s: NsdServiceInfo) {
                    val host = s.host
                    if (cont.isActive) cont.resume(if (host is Inet4Address) host.hostAddress!! to s.serviceName else null)
                }
            })
        }
    }

    /** The resolvers on the local network to ask for device names: the gateway, then the private DNS servers of the link. */
    private fun lanResolvers(gateway: String?): List<String> {
        val dns = runCatching {
            val cm = context.getSystemService(android.net.ConnectivityManager::class.java)
            cm?.getLinkProperties(cm.activeNetwork)?.dnsServers.orEmpty().filterIsInstance<Inet4Address>().mapNotNull { it.hostAddress }
        }.getOrDefault(emptyList())
        return lanResolverOrder(gateway, dns)
    }

    /** Lets the Wi-Fi hand multicast packets (mDNS, SSDP, WS-Discovery) to the app while the sweep listens. */
    private fun multicastLock(): WifiManager.MulticastLock? = runCatching {
        context.applicationContext.getSystemService(WifiManager::class.java)?.createMulticastLock("AllRadioTools:lan")?.apply {
            setReferenceCounted(false)
            acquire()
        }
    }.getOrNull()

    /**
     * Finds the devices of [hosts] ([LanSweep]: only what answers counts), then their names: reverse DNS, else what
     * mDNS or NetBIOS gave. [typed]: a network typed by the user rather than the Wi-Fi's own. [arp]: also report the
     * addresses that only answered ARP ([LanDevice.silent]), when empty addresses do fail here. [watchMs]: once done,
     * keep sweeping the addresses that did not answer and listening to the network for that long, for the devices
     * that wake up (a phone asleep answers again at its next wake-up); each one is sent as it comes.
     */
    fun scan(hosts: List<String>, selfIp: String, gateway: String?, typed: Boolean = false, arp: Boolean = true, watchMs: Long = 0): Flow<LanProgress> = channelFlow {
        val found = ConcurrentHashMap<String, LanDevice>()
        val lock = Any()
        val ranks = HashMap<String, Int>()
        val vias = HashMap<String, MutableSet<LanVia>>()
        val netbios = HashMap<String, String>()
        val progress = AtomicInteger(0)
        val dirty = AtomicBoolean(true)
        val finished = AtomicBoolean(false)
        val watching = AtomicBoolean(false)
        // An address a device gives (an mDNS record) counts inside the swept range only; one something came from also
        // beyond it on the Wi-Fi's own network (bigger than the /20 swept). A typed network (double NAT…) keeps to itself.
        val inScope = hosts.toHashSet()
        fun claimed(ip: String) = ip in inScope
        fun heard(ip: String) = ip in inScope || (!typed && LanTarget.isLan(ip))
        fun snapshot(): LanProgress {
            val done = finished.get()
            return LanProgress(if (done) hosts.size else progress.get().coerceAtMost(hosts.size), hosts.size, found.values.sortedBy { it.order }, done, watching.get())
        }
        fun add(s: LanSighting) = synchronized(lock) {
            vias.getOrPut(s.ip) { HashSet() } += s.via
            if (s.via == LanVia.NetBios && s.name != null) netbios.putIfAbsent(s.ip, s.name)
            val prev = found[s.ip]
            // An answer at last from one only seen through ARP: it is there for sure.
            var d = prev?.copy(silent = false) ?: LanDevice(s.ip, isGateway = s.ip == gateway)
            if (s.ms != null) d = d.copy(ms = d.ms?.let { minOf(it, s.ms) } ?: s.ms)
            if (s.port != null && s.port !in d.openPorts) d = d.copy(openPorts = d.openPorts + s.port)
            if (s.service != null && s.service !in d.services) d = d.copy(services = d.services + s.service)
            if (s.via != LanVia.NetBios && s.name != null && s.rank > (ranks[s.ip] ?: 0)) {
                ranks[s.ip] = s.rank
                d = d.copy(mdnsName = s.name)
            }
            if (d != prev) {
                found[s.ip] = d
                dirty.set(true)
            }
        }
        // The network's own resolvers: the router, and the DNS servers it hands out that are on the local network
        val resolvers = lanResolvers(gateway)
        /** Reverse DNS for [ips] (the router's resolvers first, then the phone's), else the name a Windows computer gave over NetBIOS. */
        suspend fun name(ips: Collection<String>) = coroutineScope {
            ips.filter { it != selfIp }.map { ip ->
                async(Dispatchers.IO) {
                    val name = resolvers.firstNotNullOfOrNull { DnsClient.ptr(ip, it) }
                        ?: Net.reverse(InetAddress.getByName(ip), 1500)?.takeIf { it != ip } ?: synchronized(lock) { netbios[ip] }
                    if (name != null) synchronized(lock) { found[ip]?.let { found[ip] = it.copy(hostname = name) } }
                }
            }.awaitAll()
            dirty.set(true)
        }

        if (!typed || selfIp in inScope) found[selfIp] = LanDevice(selfIp, isSelf = true)
        // The system's own mDNS browsing, besides the sweep's questions.
        val nsdJob = launch {
            mdns().collect { (ip, info) ->
                if (ip != selfIp && claimed(ip)) add(LanSighting(ip, LanVia.Mdns, name = info.first, rank = NameRank.Instance, service = info.second))
            }
        }
        val ticker = launch {
            while (true) {
                if (dirty.getAndSet(false)) send(snapshot())
                delay(250)
            }
        }
        val multicast = if (typed) null else multicastLock()
        try {
            val iface = if (typed) null else withContext(Dispatchers.IO) { LanSweep.interfaceOf(selfIp) }
            val result = runInterruptible(Dispatchers.IO) {
                LanSweep(
                    hosts, selfIp, ::claimed, ::heard, listen = !typed, reverse = !typed, iface = iface,
                    onSighting = ::add, onProgress = { progress.set(it.toInt()) },
                ).run()
            }
            synchronized(lock) {
                // Something answering for every address (a router standing in for an isolated Wi-Fi's devices): no devices.
                val tcpOnly = found.keys.filter { ip -> vias[ip] == setOf(LanVia.Tcp) && ip != gateway }
                if (tcpOnly.size > maxOf(16, hosts.size * 6 / 10)) tcpOnly.forEach { found.remove(it) }
                // Addresses that only answered ARP: a device keeping quiet, or nobody (a router answering ARP for
                // others). Only on the Wi-Fi's own network (a typed one lies behind a router), and only when empty
                // addresses do fail here (not behind a VPN, for instance).
                if (!typed && arp && result.silent.isNotEmpty() && arpTrusted(result.tried, result.unreachable, result.silent.size)) {
                    result.silent.forEach { ip -> found.putIfAbsent(ip, LanDevice(ip, isGateway = ip == gateway, silent = true)) }
                }
                dirty.set(true)
            }
            name(found.keys.toList())
            finished.set(true)
            watching.set(watchMs > 0)
            send(snapshot())
            // A phone asleep may not have answered even ARP: it does again at its next wake-up (a notification, a sync).
            val until = System.nanoTime() + watchMs * 1_000_000
            while (watchMs > 0 && System.nanoTime() < until) {
                val missing = hosts.filter { ip -> ip != selfIp && found[ip].let { it == null || it.silent } }
                if (missing.isEmpty() && typed) break
                val before = found.keys.toSet()
                // Cut at the end of the watch, even in the middle of a sweep.
                withTimeoutOrNull(((until - System.nanoTime()) / 1_000_000).coerceAtLeast(1)) {
                    runInterruptible(Dispatchers.IO) {
                        LanSweep(missing, selfIp, ::claimed, ::heard, listen = !typed, reverse = !typed, iface = iface, onSighting = ::add).run()
                    }
                }
                name(found.keys - before)
            }
        } finally {
            runCatching { multicast?.release() }
        }
        nsdJob.cancel()
        ticker.cancel()
        watching.set(false)
        send(snapshot())
    }

    /**
     * Whether [ip] answers, and the time its first answer took: pings, connections and its mDNS name, waiting long
     * enough for a device asleep on Wi-Fi. Null when nothing answered.
     */
    suspend fun isAlive(ip: String): Float? = runInterruptible(Dispatchers.IO) {
        val t0 = System.nanoTime()
        var first: Float? = null
        LanSweep(
            listOf(ip), null, { it == ip }, { it == ip }, listen = false, reverse = true, iface = null, untilFound = true, patient = false,
            onSighting = { s -> if (first == null) first = s.ms ?: ((System.nanoTime() - t0) / 1e6f) },
        ).run()
        first
    }

    companion object {
        /**
         * Whether the ARP pass can be believed: empty addresses must have failed as such. On a network where nothing
         * reports "no route to host" (a VPN, a stack that only times out), every address would look taken.
         */
        fun arpTrusted(tried: Int, unreachable: Int, present: Int): Boolean =
            present == 0 || (unreachable >= 3 && present <= maxOf(2, tried / 4))

        /** NetBIOS node status request for "*". */
        val NbStat: ByteArray = byteArrayOf(0x41, 0x52, 0x00, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x20) +
            ("CK" + "A".repeat(30)).toByteArray(Charsets.US_ASCII) + byteArrayOf(0x00, 0x00, 0x21, 0x00, 0x01)

        /** The computer's own name (a unique name of type 0x00) in a node status answer. */
        fun nbName(r: ByteArray): String? {
            if (r.size < 57) return null
            val count = r[56].toInt() and 0xFF
            for (i in 0 until count) {
                val at = 57 + i * 18
                if (at + 18 > r.size) break
                val suffix = r[at + 15].toInt() and 0xFF
                val group = (r[at + 16].toInt() and 0x80) != 0
                if (suffix == 0 && !group) {
                    return String(r, at, 15, Charsets.US_ASCII).trim().filter { it.code in 33..126 }.ifEmpty { null }
                }
            }
            return null
        }
    }

    /** Probes [ports] on one device, reading banners of the open ones. */
    suspend fun services(ip: String, ports: List<Int>): List<Pair<Int, String?>> = coroutineScope {
        val addr = withContext(Dispatchers.IO) { InetAddress.getByName(ip) }
        ports.map { p ->
            async {
                var banner: String? = null
                val r = Net.tcp(addr, p, 800) { s -> banner = Net.grabBanner(s, p, ip) }
                if (r.state == Net.Tcp.Open) p to banner else null
            }
        }.awaitAll().filterNotNull().sortedBy { it.first }
    }
}

/** The gateway first, then the link's DNS servers that are on a private network (a public one knows no LAN name). */
internal fun lanResolverOrder(gateway: String?, dns: List<String>): List<String> =
    (listOfNotNull(gateway?.takeIf { it != "0.0.0.0" }) + dns.filter { com.allnetworktools.data.MitmWatch.isPrivate(it) && !it.startsWith("127.") }).distinct()
