package com.allnetworktools.data

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import com.allnetworktools.R
import com.allnetworktools.ui.theme.Sym
import java.net.NetworkInterface
import kotlin.coroutines.resume
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

enum class ShareSystem(val label: String) { AirDrop("AirDrop"), QuickShare("Quick Share") }

/** What a Quick Share device says it is (`ShareTargetType` in google/nearby). */
enum class ShareKind(val label: Int, val icon: String) {
    Phone(R.string.phone, Sym.Smartphone), Tablet(R.string.tablet, Sym.Tablet), Laptop(R.string.computer, Sym.Laptop),
    Car(R.string.car, Sym.DirectionsCar), Foldable(R.string.phone, Sym.Smartphone), Xr(0, Sym.Eyeglasses);

    companion object {
        fun of(code: Int): ShareKind? = entries.getOrNull(code - 1)
    }
}

/**
 * What a receiver announces about itself: its name only when it is visible to everyone. [twin]: only a header, whose sender
 * says it sends the whole advertisement too, from another address.
 */
data class ShareEndpoint(val name: String?, val kind: ShareKind?, val everyone: Boolean?, val id: String? = null, val twin: Boolean = false)

/** What one Bluetooth advertisement says about sharing. */
data class ShareSign(val system: ShareSystem, val sending: Boolean, val receiving: Boolean, val endpoint: ShareEndpoint? = null)

/**
 * AirDrop and Quick Share read from what devices broadcast, without connecting or sending anything.
 *
 * AirDrop (furiousMAC/continuity): a device whose share sheet is open sends Apple's message 0x05; the Nearby Info message
 * (0x10) every iPhone, iPad and Mac sends all the time has a bit that says AirDrop reception is on.
 *
 * Quick Share (google/nearby, NearDrop): a sender calls the phones around with a beacon under 0xFE2C, model FC128E. A
 * receiver advertises under 0xFEF3 (whole, or a header whose Bloom filter names the services offered) or, on recent
 * versions, under 0xFC73; on Wi-Fi it is the mDNS service _FC9F5ED42C8A._tcp. All come from the service's name,
 * "NearbySharing".
 */
object NearbyShare {
    const val MDNS_TYPE = "_FC9F5ED42C8A._tcp"

    /** SHA-256("NearbySharing"), first three bytes. */
    private val ServiceHash = intArrayOf(0xFC, 0x9F, 0x5E)
    /** The bits "NearbySharing" sets in the 80-bit Bloom filter of a header (five hashes from MurmurHash3 x64 128). */
    private val BloomBits = intArrayOf(5, 28, 33, 56, 57)
    /** HKDF-SHA256("NearbySharing", salt "DCT Protocol", info "Service ID Hash"), two bytes. */
    private const val DCT_HASH = 0x6DFD

    fun signs(ads: List<AdStructure>): List<ShareSign> = buildList {
        Ad.manufacturer(ads)[0x004C]?.let { airDrop(it) }?.let(::add)
        val data = Ad.serviceData(ads)
        val sending = data[0xFE2C]?.let { it.size > 3 && it.u8(0) == 0xFC && it.u8(1) == 0x12 && it.u8(2) == 0x8E } == true
        val receiver = data[0xFEF3]?.let(::bleReceiver) ?: data[0xFC73]?.let(::dctReceiver)
        if (sending || receiver != null) add(ShareSign(ShareSystem.QuickShare, sending, receiver != null, receiver))
    }

    private fun airDrop(d: ByteArray): ShareSign? {
        var sending = false
        var receiving = false
        var i = 0
        while (i + 2 <= d.size) {
            val type = d.u8(i)
            val len = d.u8(i + 1)
            // An iBeacon's or a Find My tag's bytes are read whole, never as further messages.
            if (type == 0 || i + 2 + len > d.size) break
            if (type == 0x05 && len >= 0x12) sending = true
            if (type == 0x10 && len >= 1 && d.u8(i + 2) and 0x40 != 0) receiving = true
            i += 2 + len
        }
        return if (sending || receiving) ShareSign(ShareSystem.AirDrop, sending, receiving) else null
    }

    private fun hashAt(d: ByteArray, at: Int) = at + 3 <= d.size && ServiceHash.indices.all { d.u8(at + it) == ServiceHash[it] }

    /** The service data under 0xFEF3: a receiver of Quick Share, or null for Google's other uses of that service. */
    fun bleReceiver(d: ByteArray): ShareEndpoint? {
        if (d.isEmpty() || d.u8(0) shr 5 != 2) return null
        val socket = (d.u8(0) shr 2) and 7
        if (socket == 1 || socket == 2) {
            // The whole advertisement: [version][hash][size on 4 bytes][data], or the short form [version][size][data], with no hash.
            val fast = d.u8(0) and 2 != 0
            if (fast && d.size >= 2) connections(d, 2, d.u8(1), true)?.let { return it }
            if (!fast && hashAt(d, 1) && d.size >= 8 && d.u16be(4) == 0) connections(d, 8, d.u16be(6), false)?.let { return it }
        }
        // The header of an advertisement kept in the device: [version, slots][Bloom filter, 10 bytes][hash, 4 bytes][PSM, 2 bytes].
        if ((d.size == 15 || d.size == 17) && d.u8(0) and 0x0F != 0 && BloomBits.all { d.u8(1 + it / 8) shr (it % 8) and 1 == 1 }) {
            // A filter with most of its bits set names nothing.
            val set = (1..10).sumOf { Integer.bitCount(d.u8(it)) }
            if (set <= 30) return ShareEndpoint(null, null, null, twin = d.u8(0) and 0x10 != 0)
        }
        return null
    }

    /** Nearby Connections' own frame: [version, topology]([hash])[endpoint id, 4][size][endpoint info]… */
    private fun connections(d: ByteArray, from: Int, size: Int, fast: Boolean): ShareEndpoint? {
        val end = from + size
        if (end > d.size) return null
        var i = from
        // Version 1, point to point: the topology Quick Share uses. It is all that tells the short form from other apps'.
        if (i >= end || d.u8(i++) != 0x23) return null
        if (!fast) { if (!hashAt(d, i)) return null; i += 3 }
        if (i + 5 > end) return null
        val id = String(d, i, 4, Charsets.US_ASCII).takeIf { t -> t.all { it.isLetterOrDigit() } } ?: return null
        val n = d.u8(i + 4)
        i += 5
        if (n == 0 || i + n > end) return null
        return endpointInfo(d.copyOfRange(i, i + n))?.copy(id = id)
    }

    /** [version, hidden, type][salt and key, 16]([length][name])…: the "endpoint info" of Bluetooth and mDNS alike. */
    fun endpointInfo(d: ByteArray): ShareEndpoint? {
        if (d.size < 17 || d.u8(0) shr 5 > 1) return null
        val kind = ShareKind.of((d.u8(0) shr 1) and 7)
        if (d.u8(0) and 0x10 != 0) return ShareEndpoint(null, kind, false)
        val n = if (d.size > 17) d.u8(17) else 0
        if (n == 0 || 18 + n > d.size) return null
        return ShareEndpoint(clean(String(d, 18, n, Charsets.UTF_8)), kind, true)
    }

    /** The newer advertisement: elements of hash (5), PSM (4) and the first seven bytes of the name (7). */
    fun dctReceiver(d: ByteArray): ShareEndpoint? {
        if (d.isEmpty() || d.u8(0) != 0x20) return null
        var i = 1
        var ours = false
        while (i < d.size) {
            val long = d.u8(i) and 0x80 != 0
            val len = if (long) d.u8(i) and 0x7F else d.u8(i) shr 4
            val type = if (long) { if (i + 1 >= d.size) return null else d.u8(i + 1) } else d.u8(i) and 0x0F
            i += if (long) 2 else 1
            if (type == 0 || i + len > d.size) return null
            when (type) {
                5 -> ours = len == 2 && d.u16be(i) == DCT_HASH
                7 -> if (ours && len > 1) {
                    val name = clean(String(d, i + 1, len - 1, Charsets.UTF_8).trimEnd('\uFFFD'))
                    return ShareEndpoint(name?.let { if (d.u8(i) and 0x80 != 0) "$it…" else it }, null, true)
                }
            }
            i += len
        }
        return null
    }

    /** A receiver of the Wi-Fi network: its instance name carries the endpoint id, its TXT record "n" the endpoint info. */
    fun mdnsReceiver(instance: String, txt: ByteArray?): ShareEndpoint? {
        val name = decode(instance) ?: return null
        if (name.size < 8 || name.u8(0) != 0x23 || !hashAt(name, 5)) return null
        val id = String(name, 1, 4, Charsets.US_ASCII)
        val info = txt?.let { decode(String(it, Charsets.US_ASCII)) }?.let(::endpointInfo) ?: ShareEndpoint(null, null, null)
        return info.copy(id = id)
    }

    private fun decode(s: String): ByteArray? = runCatching { java.util.Base64.getUrlDecoder().decode(s.trim().trimEnd('=')) }.getOrNull()

    /** A name is what a stranger typed: one line, without control or direction characters. */
    private fun clean(s: String): String? = s.filter { !it.isISOControl() && it.category != CharCategory.FORMAT }.trim().ifEmpty { null }
}

/** A device sharing, or ready to receive, heard over Bluetooth or found on the Wi-Fi network. */
data class ShareDevice(
    val key: String,
    val system: ShareSystem,
    val sending: Boolean,
    val receiving: Boolean,
    val endpoint: ShareEndpoint?,
    /** Null for a device only known through the Wi-Fi network. */
    val ble: BleDevice?,
    /** Its address on the Wi-Fi network, when found there. */
    val ip: String? = null,
) {
    val title: String get() = endpoint?.name ?: ble?.name ?: when (system) {
        ShareSystem.AirDrop -> ble?.model?.takeIf { ble.confidence >= 50 } ?: com.allnetworktools.util.S(R.string.apple_device)
        ShareSystem.QuickShare -> endpoint?.kind?.takeIf { it.label != 0 }?.let { com.allnetworktools.util.S(it.label) } ?: "Quick Share"
    }
    val icon: String get() = endpoint?.kind?.icon ?: if (system == ShareSystem.AirDrop) ble?.identIcon ?: Sym.Smartphone else Sym.Share
}

/** A Quick Share receiver found by mDNS. */
data class ShareLanDevice(val ip: String, val endpoint: ShareEndpoint)

/**
 * The sharing devices heard, held a little after their last sign: an iPhone alternates its AirDrop message with others,
 * of which the scan keeps the last.
 */
class ShareWatch {
    private class Heard(var device: BleDevice, var endpoint: ShareEndpoint?) {
        var sentAt = Long.MIN_VALUE / 2
        var readyAt = Long.MIN_VALUE / 2
    }

    private val heard = LinkedHashMap<Pair<String, ShareSystem>, Heard>()

    /** [now] on the clock of [BleDevice.lastSeen] (`elapsedRealtime`). Ordered as first heard. */
    fun update(devices: List<BleDevice>, lan: List<ShareLanDevice>, now: Long): List<ShareDevice> {
        val hidden = HashSet<String>()
        for (d in devices) for (s in NearbyShare.signs(d.ads)) {
            val h = heard.getOrPut(d.address to s.system) { Heard(d, s.endpoint) }
            h.device = d
            if (s.endpoint != null && (s.endpoint.name != null || h.endpoint?.name == null)) h.endpoint = s.endpoint
            if (s.sending) h.sentAt = d.lastSeen
            if (s.receiving) h.readyAt = d.lastSeen
        }
        heard.values.removeAll { now - maxOf(it.sentAt, it.readyAt) > HOLD_MS }
        val all = heard.map { (k, h) ->
            ShareDevice("${k.second}:${k.first}", k.second, now - h.sentAt <= HOLD_MS, now - h.readyAt <= HOLD_MS, h.endpoint, h.device)
        }
        // A BLE 5 receiver sends a nameless header beside its whole advertisement: each one heard whole hides the header
        // heard at the nearest level. Those left are receivers this phone could not hear whole.
        val twins = all.filter { it.endpoint?.twin == true && !it.sending }.toMutableList()
        for (whole in all.filter { it.endpoint?.id != null && it.endpoint.everyone == true }) {
            twins.minByOrNull { kotlin.math.abs(it.ble!!.rssi - whole.ble!!.rssi) }?.let { twins -= it; hidden += it.key }
        }
        val ble = all.filter { it.key !in hidden }.distinctBy { it.endpoint?.id ?: it.key }
        // A receiver uses the same endpoint id on Bluetooth and Wi-Fi: one line, with the name either gave.
        val byId = lan.associateBy { it.endpoint.id }
        val joined = ble.map { b ->
            val end = b.endpoint ?: return@map b
            // The newer advertisement gives no id and cuts the name.
            val cut = end.name?.takeIf { end.id == null && it.endsWith('…') }?.dropLast(1)
            val w = end.id?.let { byId[it] } ?: cut?.let { c -> lan.filter { it.endpoint.name?.startsWith(c) == true }.singleOrNull() } ?: return@map b
            b.copy(endpoint = if (end.name != null && cut == null) end else w.endpoint, ip = w.ip)
        }
        val known = joined.mapNotNull { d -> d.ip?.let { ip -> lan.firstOrNull { it.ip == ip }?.endpoint?.id } }.toSet()
        return joined + lan.filter { it.endpoint.id !in known }.distinctBy { it.endpoint.id }.map {
            ShareDevice("lan:${it.endpoint.id}", ShareSystem.QuickShare, sending = false, receiving = true, it.endpoint, null, it.ip)
        }
    }

    private companion object {
        const val HOLD_MS = 12_000L
    }
}

/** Quick Share receivers announced on the Wi-Fi network (mDNS), while collected. */
class ShareLan(private val context: Context) {
    private val nsd = context.getSystemService(NsdManager::class.java)

    fun receivers(): Flow<List<ShareLanDevice>> = callbackFlow {
        val mgr = nsd ?: run { awaitClose { }; return@callbackFlow }
        val found = LinkedHashMap<String, ShareLanDevice>()
        val present = HashSet<String>()
        val lock = Mutex()
        val resolver = Resolver()
        fun emit() { trySend(synchronized(found) { found.values.toList() }) }
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) = Unit
            override fun onDiscoveryStopped(serviceType: String) = Unit
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit

            override fun onServiceLost(info: NsdServiceInfo) {
                synchronized(found) { present -= info.serviceName; found -= info.serviceName }
                emit()
            }

            override fun onServiceFound(info: NsdServiceInfo) {
                val name = info.serviceName
                if (NearbyShare.mdnsReceiver(name, null) == null) return
                synchronized(found) { present += name }
                this@callbackFlow.launch {
                    repeat(10) { n ->
                        val d = lock.withLock { if (synchronized(found) { name in present }) resolver.resolve(info) else null }
                        // Gone while it was being asked, or this phone itself.
                        if (synchronized(found) { name !in present }) return@launch
                        if (d != null) {
                            if (d.ip !in ownAddresses()) { synchronized(found) { found[name] = d }; emit() }
                            return@launch
                        }
                        delay(2_000L + 1_000L * n)
                    }
                }
            }
        }
        trySend(emptyList())
        // Lets the Wi-Fi hand mDNS packets to the phone meanwhile.
        val multicast = runCatching {
            context.applicationContext.getSystemService(android.net.wifi.WifiManager::class.java)?.createMulticastLock("AllRadioTools:share")?.apply { setReferenceCounted(false); acquire() }
        }.getOrNull()
        val started = runCatching { mgr.discoverServices(NearbyShare.MDNS_TYPE, NsdManager.PROTOCOL_DNS_SD, listener) }.isSuccess
        awaitClose {
            if (started) runCatching { mgr.stopServiceDiscovery(listener) }
            runCatching { multicast?.release() }
        }
    }

    private fun ownAddresses(): Set<String> = runCatching {
        NetworkInterface.getNetworkInterfaces().toList().flatMap { it.inetAddresses.toList() }.mapNotNull { address(it) }.toSet()
    }.getOrDefault(emptySet())

    private fun address(a: java.net.InetAddress): String? = a.hostAddress?.substringBefore('%')

    /**
     * Asks for the address and the record of one service at a time, hence the caller's lock. Before Android 14 a question
     * left without an answer (a phone gone since) cannot be withdrawn and blocks the next ones of the same NsdManager: a
     * new one takes over, that a new context gives.
     */
    private inner class Resolver {
        private var mgr = fresh()

        private fun fresh(): NsdManager? = runCatching { context.createAttributionContext(null).getSystemService(NsdManager::class.java) }.getOrNull() ?: nsd

        @Suppress("DEPRECATION")
        suspend fun resolve(info: NsdServiceInfo): ShareLanDevice? {
            val m = mgr ?: return null
            var answered = false
            return withTimeoutOrNull(4000) {
                suspendCancellableCoroutine { cont ->
                    val l = object : NsdManager.ResolveListener {
                        override fun onResolveFailed(s: NsdServiceInfo, errorCode: Int) { if (cont.isActive) { answered = true; cont.resume(null) } }

                        override fun onServiceResolved(s: NsdServiceInfo) {
                            val ip = s.host?.let { address(it) }
                            val end = NearbyShare.mdnsReceiver(info.serviceName, s.attributes["n"])
                            if (cont.isActive) { answered = true; cont.resume(if (ip != null && end != null) ShareLanDevice(ip, end) else null) }
                        }
                    }
                    cont.invokeOnCancellation {
                        if (android.os.Build.VERSION.SDK_INT >= 34) runCatching { m.stopServiceResolution(l) }
                    }
                    runCatching { m.resolveService(info, l) }.onFailure { if (cont.isActive) { answered = true; cont.resume(null) } }
                }
            }.also { if (!answered && android.os.Build.VERSION.SDK_INT < 34) mgr = fresh() }
        }
    }
}
