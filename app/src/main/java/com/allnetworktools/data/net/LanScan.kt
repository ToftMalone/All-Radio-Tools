package com.allnetworktools.data.net

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import com.allnetworktools.ui.theme.Sym
import java.net.Inet4Address
import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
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
        has("_googlecast") -> Triple(Sym.Cast, S(R.string.media_player), LanCategory.Media)
        has("_airplay", "_raop") || "tv" in host -> Triple(Sym.Tv, S(R.string.tv_airplay), LanCategory.Media)
        has("_spotify-connect", "_sonos") -> Triple(Sym.Speaker, S(R.string.speaker), LanCategory.Media)
        has("_ipp", "_printer", "_pdl-datastream") || 9100 in openPorts || 631 in openPorts -> Triple(Sym.Print, S(R.string.printer), LanCategory.Computers)
        has("_hap", "_hue", "_matter", "_home-assistant", "_esphomelib") || 8123 in openPorts || 1883 in openPorts -> Triple(Sym.Lightbulb, S(R.string.home_automation), LanCategory.Home)
        listOf("ps4", "ps5", "xbox", "switch", "playstation").any { it in host } -> Triple(Sym.Gamepad, "Console", LanCategory.Media)
        has("_smb", "_afpovertcp", "_nfs") && (5000 in openPorts || 5001 in openPorts || "nas" in host || "synology" in host) -> Triple(Sym.Storage, S(R.string.network_storage), LanCategory.Computers)
        62078 in openPorts || listOf("iphone", "ipad", "android", "galaxy", "pixel", "redmi", "oneplus").any { it in host } -> Triple(Sym.Smartphone, S(R.string.phone_tablet), LanCategory.Computers)
        has("_companion-link", "_workstation", "_ssh", "_sftp") || 3389 in openPorts || 22 in openPorts ||
            listOf("macbook", "imac", "laptop", "desktop", "pc-").any { it in host } -> Triple(Sym.Laptop, S(R.string.computer), LanCategory.Computers)
        445 in openPorts || 139 in openPorts -> Triple(Sym.Laptop, S(R.string.computer_smb), LanCategory.Computers)
        listOf("esp", "tasmota", "shelly", "tuya", "sonoff").any { it in host } -> Triple(Sym.Memory, S(R.string.iot_module), LanCategory.Home)
        else -> Triple(Sym.DevicesOther, S(R.string.device_2), LanCategory.Other)
    }
}

data class LanProgress(val scanned: Int, val total: Int, val devices: List<LanDevice>, val done: Boolean)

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

    /**
     * Sweeps [hosts] with ICMP/TCP probes while listening to mDNS, then resolves hostnames. [typed]: a network typed by
     * the user rather than the Wi-Fi's own.
     */
    fun scan(hosts: List<String>, selfIp: String, gateway: String?, typed: Boolean = false, arp: Boolean = true): Flow<LanProgress> = callbackFlow {
        val found = ConcurrentHashMap<String, LanDevice>()
        val mdnsInfo = ConcurrentHashMap<String, Pair<String, MutableSet<String>>>()
        var scanned = 0
        // mDNS answers come from the Wi-Fi's own network: on a typed network (double NAT…) only those inside it are
        // kept, so it does not fill up with the Wi-Fi's devices. On the Wi-Fi's own they all are, even outside the
        // /24 swept on a bigger network, as before.
        val inScope = hosts.toHashSet()
        fun keep(ip: String) = !typed || ip in inScope
        fun snapshot(done: Boolean) = LanProgress(scanned, hosts.size, found.values.sortedBy { it.order }, done)

        val mdnsJob = launch {
            mdns().collect { (ip, info) ->
                if (!keep(ip)) return@collect
                val (name, type) = info
                val entry = mdnsInfo.getOrPut(ip) { name to mutableSetOf() }
                entry.second += type
                val prev = found[ip] ?: LanDevice(ip, isSelf = ip == selfIp, isGateway = ip == gateway)
                found[ip] = prev.copy(mdnsName = prev.mdnsName ?: name, services = entry.second.toSet())
                trySend(snapshot(false))
            }
        }
        if (keep(selfIp)) found[selfIp] = LanDevice(selfIp, isSelf = true)
        // UPnP devices (TVs, boxes, consoles, cameras) answer a multicast search even when every port is closed to us.
        val ssdpJob = launch {
            runCatching { Ssdp.search(listOf(Ssdp.ALL), 4000) }.getOrNull().orEmpty().map { it.ip }.distinct().forEach { ip ->
                if (ip in inScope && ip != selfIp && found[ip] == null) {
                    found[ip] = LanDevice(ip, isGateway = ip == gateway)
                    trySend(snapshot(false))
                }
            }
        }
        val netbios = ConcurrentHashMap<String, String>()
        val sem = Semaphore(48)
        coroutineScope {
            hosts.filter { it != selfIp }.map { ip ->
                async {
                    sem.withPermit {
                        val probe = probeHost(ip)
                        if (probe != null) {
                            probe.name?.let { netbios[ip] = it }
                            val prev = found[ip] ?: LanDevice(ip, isGateway = ip == gateway)
                            found[ip] = prev.copy(ms = probe.ms, openPorts = prev.openPorts + probe.ports)
                        }
                        synchronized(this@callbackFlow) { scanned++ }
                        trySend(snapshot(false))
                    }
                }
            }.awaitAll()
        }
        // Devices that answer nothing at all (a phone asleep, a computer behind its firewall) still answer the Wi-Fi's
        // ARP: a connection to an empty address fails with "no route to host" once ARP gives up, one to a silent
        // device just waits. Only trusted when empty addresses do fail that way here (not behind a VPN, for instance).
        // Only on the Wi-Fi's own network: a typed one lies behind a router, out of reach of our ARP.
        val silent = if (typed || !arp) emptyList() else hosts.filter { it != selfIp && found[it] == null }
        if (silent.isNotEmpty()) {
            // Each wait blocks a thread for up to 5 s: its own pool, so the 64 shared I/O threads do not hold it back.
            val verdicts = coroutineScope {
                silent.map { ip -> async(arpIo) { ip to arpPresent(ip) } }.awaitAll()
            }
            val unreachable = verdicts.count { !it.second }
            val present = verdicts.filter { it.second }.map { it.first }
            if (arpTrusted(verdicts.size, unreachable, present.size)) {
                present.forEach { ip -> if (found[ip] == null) found[ip] = LanDevice(ip, isGateway = ip == gateway, silent = true) }
                trySend(snapshot(false))
            }
        }
        ssdpJob.join()
        // Reverse DNS for everything that answered, else the name a Windows computer gave over NetBIOS.
        coroutineScope {
            found.values.map { d ->
                async {
                    val name = Net.reverse(InetAddress.getByName(d.ip), 1500)?.takeIf { it != d.ip } ?: netbios[d.ip]
                    if (name != null) found[d.ip] = found.getValue(d.ip).copy(hostname = name)
                }
            }.awaitAll()
        }
        delay(1500)
        mdnsJob.cancel()
        trySend(snapshot(true))
        close()
        awaitClose { mdnsJob.cancel() }
    }

    /** A quick look: the ports most devices open or refuse at once. The ARP pass then finds those that answer none. */
    private val aliveProbePorts = listOf(80, 443, 22, 445, 139, 62078, 8080, 8008, 7000, 9100)

    @OptIn(ExperimentalCoroutinesApi::class)
    private val arpIo = Dispatchers.IO.limitedParallelism(128)

    /** False when the address is empty ("no route to host" once ARP gave up), true when something holds it. */
    private fun arpPresent(ip: String): Boolean = runCatching {
        java.net.Socket().use { it.connect(java.net.InetSocketAddress(InetAddress.getByName(ip), 80), ARP_WAIT_MS) }
        true
    }.getOrElse { e ->
        when (e) {
            is java.net.SocketTimeoutException -> true
            is java.net.NoRouteToHostException -> false
            is java.net.ConnectException -> e.message?.contains("ECONNREFUSED") == true
            else -> false
        }
    }

    /** What answered: the latency, the open ports, and its NetBIOS name. */
    data class HostProbe(val ms: Float, val ports: Set<Int>, val name: String?)

    /** Whatever answers: a ping, a TCP port open or refused, or NetBIOS (which also gives a Windows computer's name). */
    private suspend fun probeHost(ip: String): HostProbe? = withContext(Dispatchers.IO) {
        val addr = InetAddress.getByName(ip)
        coroutineScope {
            val nb = async { runInterruptible { netbios(addr) } }
            val t0 = System.nanoTime()
            val reachable = withTimeoutOrNull(900) { runInterruptible { addr.isReachable(700) } } == true
            val icmpMs = (System.nanoTime() - t0) / 1e6f
            val results = aliveProbePorts.map { p -> async { p to Net.tcp(addr, p, 450) } }.awaitAll()
            val open = results.filter { it.second.state == Net.Tcp.Open }.map { it.first }.toSet()
            val answered = results.filter { it.second.state == Net.Tcp.Open || it.second.state == Net.Tcp.Closed }
            val (nbMs, nbName) = nb.await()
            when {
                reachable -> HostProbe(icmpMs, open, nbName)
                answered.isNotEmpty() -> HostProbe(answered.minOf { it.second.ms }, open, nbName)
                nbMs != null -> HostProbe(nbMs, open, nbName)
                else -> null
            }
        }
    }

    suspend fun isAlive(ip: String): Float? = probeHost(ip)?.ms

    /**
     * A NetBIOS node status query: a name back, or a refusal of the port, both mean someone is there. Returns the time
     * it took (null when nothing answered) and the name.
     */
    private fun netbios(addr: InetAddress): Pair<Float?, String?> {
        val t0 = System.nanoTime()
        fun ms() = (System.nanoTime() - t0) / 1e6f
        return runCatching { netbiosQuery(addr, ::ms) }.getOrElse { e -> (if (e is java.net.PortUnreachableException) ms() else null) to null }
    }

    private fun netbiosQuery(addr: InetAddress, ms: () -> Float): Pair<Float?, String?> =
        java.net.DatagramSocket().use { s ->
            s.soTimeout = 700
            s.connect(addr, 137)
            s.send(java.net.DatagramPacket(NbStat, NbStat.size))
            val buf = ByteArray(1024)
            val p = java.net.DatagramPacket(buf, buf.size)
            try {
                s.receive(p)
                ms() to nbName(buf.copyOf(p.length))
            } catch (_: java.net.PortUnreachableException) {
                ms() to null
            } catch (_: java.net.SocketTimeoutException) {
                null to null
            }
        }

    companion object {
        /** Long enough for ARP to give up on an empty address (3 tries a second apart), short of a TCP retry's end. */
        const val ARP_WAIT_MS = 5000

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
