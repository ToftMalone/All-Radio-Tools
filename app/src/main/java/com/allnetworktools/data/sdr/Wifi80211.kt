package com.allnetworktools.data.sdr

/** An 802.11 MAC frame, as far as the detector needs it. */
class WifiFrame(
    /** 0 management, 1 control, 2 data. */
    val type: Int,
    val subtype: Int,
    val protected: Boolean,
    val addr1: Long,
    /** Transmitter (absent from CTS and ACK). */
    val addr2: Long?,
    /** BSSID of most management frames. */
    val addr3: Long?,
    /** Sequence number, 0 to 4095. */
    val seq: Int?,
    /** The frame body (after the header, before the FCS). */
    val body: ByteArray,
) {
    val isBeacon get() = type == 0 && subtype == 8
    val isProbeResponse get() = type == 0 && subtype == 5
    val isDeauth get() = type == 0 && subtype == 12
    val isDisassoc get() = type == 0 && subtype == 10
    val isAuth get() = type == 0 && subtype == 11
}

/** Security a network advertises. */
enum class WifiSec { Open, Wep, Wpa, Wpa2, Wpa3, Owe }

/** What a beacon or probe response says about its network. */
class WifiBss(val ssid: String?, val hidden: Boolean, val channel: Int?, val security: WifiSec, val pmfCapable: Boolean, val pmfRequired: Boolean, val tsf: Long, val intervalTu: Int)

object Wifi80211 {
    const val BROADCAST = 0xFFFFFFFFFFFFL

    private val crcTable = IntArray(256) { n ->
        var c = n
        repeat(8) { c = if (c and 1 != 0) (c ushr 1) xor 0xEDB88320.toInt() else c ushr 1 }
        c
    }

    /** CRC-32 as Ethernet and 802.11 compute it. */
    fun crc32(b: ByteArray, off: Int, len: Int): Int {
        var c = -1
        for (i in off until off + len) c = crcTable[(c xor b[i].toInt()) and 0xFF] xor (c ushr 8)
        return c.inv()
    }

    /** The frame check sequence: CRC-32 of the rest, least significant byte first. */
    fun fcsOk(mpdu: ByteArray): Boolean {
        if (mpdu.size < 14) return false
        val n = mpdu.size - 4
        val fcs = (mpdu[n].toInt() and 0xFF) or ((mpdu[n + 1].toInt() and 0xFF) shl 8) or ((mpdu[n + 2].toInt() and 0xFF) shl 16) or ((mpdu[n + 3].toInt() and 0xFF) shl 24)
        return crc32(mpdu, 0, n) == fcs
    }

    private fun u8(b: ByteArray, i: Int) = b[i].toInt() and 0xFF
    private fun u16(b: ByteArray, i: Int) = u8(b, i) or (u8(b, i + 1) shl 8)

    fun mac(b: ByteArray, i: Int): Long {
        var v = 0L
        for (k in 0 until 6) v = (v shl 8) or u8(b, i + k).toLong()
        return v
    }

    fun macText(v: Long): String = (5 downTo 0).joinToString(":") { "%02x".format(((v ushr (8 * it)) and 0xFF).toInt()) }

    /** The MPDU's header and body (FCS dropped); null when too short for its type. */
    fun parse(mpdu: ByteArray): WifiFrame? {
        if (mpdu.size < 14) return null
        val fc = u16(mpdu, 0)
        val type = (fc ushr 2) and 3
        val subtype = (fc ushr 4) and 0xF
        val toDs = fc and 0x100 != 0
        val fromDs = fc and 0x200 != 0
        val prot = fc and 0x4000 != 0
        val end = mpdu.size - 4
        val a1 = mac(mpdu, 4)
        return when (type) {
            1 -> {
                // Control: RTS, PS-Poll, BlockAck… carry a transmitter address; CTS and ACK do not.
                val hasA2 = subtype !in setOf(12, 13) && end >= 16
                WifiFrame(type, subtype, prot, a1, if (hasA2) mac(mpdu, 10) else null, null, null, ByteArray(0))
            }
            0, 2 -> {
                if (end < 24) return null
                var hdr = 24
                if (type == 2 && toDs && fromDs) hdr += 6
                if (type == 2 && subtype and 0x8 != 0) hdr += 2
                if (end < hdr) return null
                WifiFrame(type, subtype, prot, a1, mac(mpdu, 10), mac(mpdu, 16), u16(mpdu, 22) ushr 4, mpdu.copyOfRange(hdr, end))
            }
            else -> null
        }
    }

    /** The information elements of a beacon or probe body from [off]: (id, data). */
    fun elements(body: ByteArray, off: Int): List<Pair<Int, ByteArray>> {
        val out = ArrayList<Pair<Int, ByteArray>>()
        var p = off
        while (p + 2 <= body.size) {
            val id = u8(body, p)
            val l = u8(body, p + 1)
            if (p + 2 + l > body.size) break
            out += id to body.copyOfRange(p + 2, p + 2 + l)
            p += 2 + l
        }
        return out
    }

    /** What a beacon or probe response body tells about its network. */
    fun bss(f: WifiFrame): WifiBss? {
        if (!f.isBeacon && !f.isProbeResponse) return null
        val b = f.body
        if (b.size < 12) return null
        var tsf = 0L
        for (k in 7 downTo 0) tsf = (tsf shl 8) or u8(b, k).toLong()
        val interval = u16(b, 8)
        val cap = u16(b, 10)
        val ies = elements(b, 12)
        val raw = ies.firstOrNull { it.first == 0 }?.second
        val hidden = raw == null || raw.isEmpty() || raw.all { it.toInt() == 0 }
        val ssid = if (hidden) null else String(raw, Charsets.UTF_8).filter { it >= ' ' }
        val channel = ies.firstOrNull { it.first == 3 }?.second?.takeIf { it.isNotEmpty() }?.let { u8(it, 0) }
        val rsn = ies.firstOrNull { it.first == 48 }?.second
        val wpa = ies.any { it.first == 221 && it.second.size >= 4 && u8(it.second, 0) == 0x00 && u8(it.second, 1) == 0x50 && u8(it.second, 2) == 0xF2 && u8(it.second, 3) == 1 }
        var pmfC = false
        var pmfR = false
        var sec = when {
            rsn != null -> WifiSec.Wpa2
            wpa -> WifiSec.Wpa
            cap and 0x10 != 0 -> WifiSec.Wep
            else -> WifiSec.Open
        }
        if (rsn != null) {
            // RSN: version, group cipher, pairwise count + suites, AKM count + suites, capabilities.
            var p = 2 + 4
            if (p + 2 <= rsn.size) {
                val pc = u16(rsn, p); p += 2 + 4 * pc
                if (p + 2 <= rsn.size) {
                    val ac = u16(rsn, p); p += 2
                    val akms = (0 until ac).mapNotNull { k -> if (p + 4 * k + 4 <= rsn.size) u8(rsn, p + 4 * k + 3) else null }
                    p += 4 * ac
                    if (akms.any { it == 8 || it == 24 }) sec = WifiSec.Wpa3
                    if (akms.any { it == 18 }) sec = WifiSec.Owe
                    if (p + 2 <= rsn.size) {
                        val caps = u16(rsn, p)
                        pmfR = caps and 0x40 != 0
                        pmfC = caps and 0x80 != 0
                    }
                }
            }
        }
        return WifiBss(ssid, hidden, channel, sec, pmfC, pmfR, tsf, interval)
    }

    /** Reason code of a deauthentication or disassociation. */
    fun reason(f: WifiFrame): Int? = if ((f.isDeauth || f.isDisassoc) && f.body.size >= 2) u16(f.body, 0) else null

    /** 2.4 GHz channel 1 to 14 → centre frequency. */
    fun channelHz(ch: Int): Long = if (ch == 14) 2_484_000_000L else 2_407_000_000L + 5_000_000L * ch
}

/** A network heard, as the detector keeps it. */
data class WifiNet(
    val bssid: Long,
    val ssid: String?,
    val hidden: Boolean,
    /** The name a hidden network gave away in a probe response. */
    val revealed: String?,
    val channel: Int?,
    val security: WifiSec,
    val pmfRequired: Boolean,
    val pmfCapable: Boolean,
    val beacons: Int,
    val levelDb: Float,
    val lastMs: Long,
)

/** Something that looks like an attack, or a network giving itself away. */
data class WifiAlert(
    val kind: Kind,
    val firstMs: Long,
    val lastMs: Long,
    val bssid: Long?,
    val ssid: String?,
    /** The device aimed at, or the second BSSID of a twin. */
    val other: Long?,
    val count: Int,
    /** For deauthentications: the sequence numbers do not follow the access point's own (forged). */
    val forged: Boolean = false,
    val names: List<String> = emptyList(),
) {
    enum class Kind { Deauth, EvilTwin, ClonedBssid, Karma, BeaconFlood, AuthFlood, HiddenRevealed }
}

/**
 * Watches the 802.11 frames for attacks:
 * - deauthentication and disassociation floods (a burst of them, or any sent to everyone), told forged when their
 *   sequence numbers do not follow the access point's beacons;
 * - an evil twin: the same name offered open by one access point and secured by another, or with another security;
 * - a cloned BSSID: one address beaconing with two unrelated clocks (TSF), i.e. two devices;
 * - Karma / Wi-Fi Pineapple: one access point answering probes for several different names;
 * - beacon floods (dozens of new networks within seconds) and authentication floods;
 * - hidden networks whose name a probe response gave away.
 */
class WifiWatch {
    private class Ap(val bssid: Long) {
        var ssid: String? = null
        var hidden = false
        var revealed: String? = null
        var channel: Int? = null
        var security = WifiSec.Open
        var pmfR = false
        var pmfC = false
        var beacons = 0
        var level = -99f
        var lastMs = 0L
        var firstMs = 0L
        var seq = -1
        var seqMs = 0L
        /** Clock offsets (TSF − arrival, µs) of the beacons, up to two devices: offset, count, last seen. */
        val clocks = ArrayList<DoubleArray>()
        val probeNames = LinkedHashMap<String, Long>()
        /** Where this access point sits in [bySsid]. */
        var indexed: String? = null
    }

    private val aps = LinkedHashMap<Long, Ap>()
    /** The access point last heard for each name and security, to find twins without scanning every access point. */
    private val bySsid = HashMap<String, HashMap<WifiSec, Ap>>()
    private val alerts = LinkedHashMap<String, WifiAlert>()
    private val deauths = ArrayDeque<Triple<Long, Long, Long>>()
    private val auths = ArrayDeque<Triple<Long, Long, Long>>()
    /** When each access point heard within the window sent its first beacon. */
    private val newAps = ArrayDeque<Long>()
    private var purgedMs = 0L
    var frames = 0
        private set

    fun networks(): List<WifiNet> = aps.values.filter { it.beacons > 0 || it.ssid != null }.map {
        WifiNet(it.bssid, it.ssid, it.hidden, it.revealed, it.channel, it.security, it.pmfR, it.pmfC, it.beacons, it.level, it.lastMs)
    }

    fun alerts(): List<WifiAlert> = alerts.values.sortedByDescending { it.lastMs }

    fun clear() { aps.clear(); bySsid.clear(); alerts.clear(); deauths.clear(); auths.clear(); newAps.clear(); purgedMs = 0; frames = 0 }

    private fun raise(key: String, a: WifiAlert) {
        val old = alerts[key]
        alerts[key] = if (old == null) a else a.copy(firstMs = old.firstMs, forged = a.forged || old.forged)
        if (old == null && alerts.size > MAX_ALERTS) alerts.entries.minByOrNull { it.value.lastMs }?.let { alerts.remove(it.key) }
    }

    private fun unindex(ap: Ap) {
        val name = ap.indexed ?: return
        ap.indexed = null
        val m = bySsid[name] ?: return
        m.entries.removeAll { it.value === ap }
        if (m.isEmpty()) bySsid.remove(name)
    }

    private fun forget(ap: Ap) { aps.remove(ap.bssid); unindex(ap) }

    /** Access points not heard for a while go, and the oldest when a beacon spam brings too many. */
    private fun purge(nowMs: Long, adding: Boolean) {
        if (nowMs - purgedMs >= 5_000 || nowMs < purgedMs) {
            purgedMs = nowMs
            aps.values.filter { nowMs - it.lastMs > AP_TTL_MS }.forEach { forget(it) }
        }
        if (adding) while (aps.size >= MAX_APS) forget(aps.values.minByOrNull { it.lastMs } ?: break)
    }

    /** One frame with a right FCS; [atUs] is its arrival on the sample clock. */
    fun frame(f: WifiFrame, levelDb: Float, atUs: Long, nowMs: Long) {
        frames++
        when {
            f.isBeacon || f.isProbeResponse -> bss(f, levelDb, atUs, nowMs)
            f.isDeauth || f.isDisassoc -> deauth(f, nowMs)
            f.isAuth -> auth(f, nowMs)
        }
    }

    private fun bss(f: WifiFrame, level: Float, atUs: Long, nowMs: Long) {
        val b = Wifi80211.bss(f) ?: return
        val id = f.addr3 ?: f.addr2 ?: return
        purge(nowMs, id !in aps)
        val ap = aps.getOrPut(id) { Ap(id).also { it.firstMs = nowMs } }
        ap.lastMs = nowMs
        ap.level = level
        if (f.isBeacon) {
            if (ap.beacons == 0 && nowMs - ap.firstMs < WINDOW_MS) {
                newAps.addLast(ap.firstMs)
                if (newAps.size > MAX_APS) newAps.removeFirst()
            }
            ap.beacons++
            ap.hidden = b.hidden
            if (!b.hidden) ap.ssid = b.ssid
            ap.channel = b.channel ?: ap.channel
            ap.security = b.security
            ap.pmfR = b.pmfRequired; ap.pmfC = b.pmfCapable
            f.seq?.let { ap.seq = it; ap.seqMs = nowMs }
            clock(ap, b.tsf.toDouble() - atUs, nowMs)
        } else {
            // A probe response: a hidden network's name, and the names this access point answers for.
            val name = b.ssid ?: return
            if (ap.hidden && ap.revealed != name) {
                ap.revealed = name
                raise("hidden/$id", WifiAlert(WifiAlert.Kind.HiddenRevealed, nowMs, nowMs, id, name, null, 1))
            }
            if (ap.ssid == null && !ap.hidden) ap.ssid = name
            ap.probeNames.remove(name)
            ap.probeNames[name] = nowMs
            ap.probeNames.entries.removeAll { nowMs - it.value > 120_000 }
            while (ap.probeNames.size > MAX_PROBE_NAMES) ap.probeNames.remove(ap.probeNames.keys.first())
            val names = ap.probeNames.keys.toList()
            if (names.size >= KARMA_NAMES) raise("karma/$id", WifiAlert(WifiAlert.Kind.Karma, nowMs, nowMs, id, ap.ssid, null, names.size, names = names.takeLast(8)))
        }
        twins(ap, nowMs)
        flood(nowMs)
    }

    /** Two unrelated clocks under one BSSID: two devices beaconing as one. */
    private fun clock(ap: Ap, offset: Double, nowMs: Long) {
        val c = ap.clocks.firstOrNull { kotlin.math.abs(it[0] - offset) < CLOCK_TOL_US }
        if (c != null) { c[0] += (offset - c[0]) * 0.2; c[1] += 1.0; c[2] = nowMs.toDouble() }
        else {
            ap.clocks.removeAll { nowMs - it[2] > 30_000 }
            if (ap.clocks.size < 2) ap.clocks += doubleArrayOf(offset, 1.0, nowMs.toDouble())
        }
        val live = ap.clocks.filter { nowMs - it[2] < 10_000 && it[1] >= 3 }
        if (live.size >= 2) raise("clone/${ap.bssid}", WifiAlert(WifiAlert.Kind.ClonedBssid, nowMs, nowMs, ap.bssid, ap.ssid, null, live.sumOf { it[1].toInt() }))
    }

    /** One name with another security (open against secured, or two different securities): one alert per name. */
    private fun twins(ap: Ap, nowMs: Long) {
        val name = ap.ssid
        if (ap.indexed != null && (ap.indexed != name || bySsid[ap.indexed]?.get(ap.security) !== ap)) unindex(ap)
        if (name == null) return
        val m = bySsid.getOrPut(name) { HashMap() }
        for ((sec, o) in m) {
            if (o === ap || sec == ap.security || o.ssid != name || o.security != sec || aps[o.bssid] !== o || nowMs - o.lastMs > 60_000) continue
            val (a, b) = if (ap.bssid < o.bssid) ap to o else o to ap
            raise("twin/$name", WifiAlert(WifiAlert.Kind.EvilTwin, nowMs, nowMs, a.bssid, name, b.bssid, 1))
            break
        }
        m[ap.security]?.takeIf { it !== ap && it.indexed == name }?.indexed = null
        m[ap.security] = ap
        ap.indexed = name
    }

    private fun flood(nowMs: Long) {
        while (newAps.isNotEmpty() && nowMs - newAps.first() >= WINDOW_MS) newAps.removeFirst()
        val fresh = newAps.size
        if (fresh >= FLOOD_NEW) raise("flood", WifiAlert(WifiAlert.Kind.BeaconFlood, nowMs, nowMs, null, null, null, fresh))
    }

    private fun deauth(f: WifiFrame, nowMs: Long) {
        val src = f.addr2 ?: return
        val bssid = f.addr3 ?: src
        // Aimed at a client, or at everyone; the access point is whichever end is the BSSID.
        val target = if (f.addr1 == bssid) src else f.addr1
        deauths.addLast(Triple(nowMs, bssid, target))
        while (deauths.isNotEmpty() && nowMs - deauths.first().first > WINDOW_MS) deauths.removeFirst()
        val ap = aps[bssid]
        // Forged: claims to come from the access point, but its sequence number is far from the beacons'.
        val forged = src == bssid && ap != null && ap.seq >= 0 && nowMs - ap.seqMs < 5_000 && f.seq != null &&
            Math.floorMod(f.seq - ap.seq, 4096).let { it > SEQ_GAP && it < 4096 - SEQ_GAP }
        val recent = deauths.count { it.second == bssid }
        val broadcast = deauths.count { it.second == bssid && it.third == Wifi80211.BROADCAST }
        if (recent >= DEAUTH_BURST || broadcast >= 2 || forged) {
            val targets = deauths.filter { it.second == bssid }.map { it.third }.distinct()
            raise("deauth/$bssid", WifiAlert(WifiAlert.Kind.Deauth, nowMs, nowMs, bssid, ap?.ssid ?: ap?.revealed, targets.singleOrNull(), recent, forged = forged))
        }
    }

    private fun auth(f: WifiFrame, nowMs: Long) {
        val src = f.addr2 ?: return
        val bssid = f.addr3 ?: f.addr1
        if (src == bssid) return
        auths.addLast(Triple(nowMs, bssid, src))
        while (auths.isNotEmpty() && nowMs - auths.first().first > WINDOW_MS) auths.removeFirst()
        val sources = auths.filter { it.second == bssid }.map { it.third }.distinct().size
        if (sources >= AUTH_SOURCES) raise("auth/$bssid", WifiAlert(WifiAlert.Kind.AuthFlood, nowMs, nowMs, bssid, aps[bssid]?.ssid, null, sources))
    }

    companion object {
        const val WINDOW_MS = 10_000L
        const val DEAUTH_BURST = 6
        const val SEQ_GAP = 400
        const val KARMA_NAMES = 3
        const val FLOOD_NEW = 25
        const val AUTH_SOURCES = 10
        /** Access points kept: a beacon spam brings thousands of made-up ones. */
        const val MAX_APS = 2_000
        /** An access point not heard for this long is dropped. */
        const val AP_TTL_MS = 10 * 60_000L
        const val MAX_ALERTS = 200
        const val MAX_PROBE_NAMES = 32
        /** Beacons of one device keep their clock offset within this, the arrival measured to the microsecond. */
        const val CLOCK_TOL_US = 3_000.0
    }
}
