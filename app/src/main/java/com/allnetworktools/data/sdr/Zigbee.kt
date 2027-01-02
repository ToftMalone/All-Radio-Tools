// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Kristijonas Adomaitis and OnAir contributors
// Ported to Kotlin from OnAir SDR (https://on-air.dev) and changed for All Radio Tools, 2026.

package com.allnetworktools.data.sdr

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * IEEE 802.15.4 / Zigbee frames, receive only, ported from OnAir (core/src/zigbee/zigbee_proto, GPL-3.0-or-later): the MAC header
 * (frame type, security, PAN ID, short and extended addresses, sequence number), MAC commands, the Zigbee beacon payload,
 * the Zigbee NWK header and the APS header where the NWK payload is not encrypted. Encrypted payloads are only named.
 */
object Zigbee {
    fun channelHz(ch: Int) = 2_405_000_000L + 5_000_000L * (ch - 11)

    /** IEEE 802.15.4-2006 table 24: the 32-chip sequence of each 4-bit symbol, chip c0 in the most significant bit. */
    val CHIPS = longArrayOf(
        0xD9C3522EL, 0xED9C3522L, 0x2ED9C352L, 0x22ED9C35L, 0x522ED9C3L, 0x3522ED9CL, 0xC3522ED9L, 0x9C3522EDL,
        0x8C96077BL, 0xB8C96077L, 0x7B8C9607L, 0x77B8C960L, 0x077B8C96L, 0x6077B8C9L, 0x96077B8CL, 0xC96077B8L,
    ).map { it.toInt() }.toIntArray()

    /** The FCS: CRC-16/KERMIT ("123456789" gives 0x2189), sent least significant byte first. */
    fun crc16(d: ByteArray, n: Int): Int {
        var c = 0
        for (i in 0 until n) {
            c = c xor (d[i].toInt() and 0xFF)
            repeat(8) { c = if (c and 1 != 0) (c ushr 1) xor 0x8408 else c ushr 1 }
        }
        return c and 0xFFFF
    }

    const val BEACON = 0
    const val DATA = 1
    const val ACK = 2
    const val COMMAND = 3

    fun frameTypeName(t: Int) = when (t) { 0 -> "Beacon"; 1 -> "Data"; 2 -> "Ack"; 3 -> "MAC cmd"; 5 -> "Multipurpose"; 6 -> "Fragment"; 7 -> "Extended"; else -> "Reserved" }

    private fun macCommand(c: Int) = when (c) {
        1 -> "Association request"; 2 -> "Association response"; 3 -> "Disassociation notification"; 4 -> "Data request"
        5 -> "PAN ID conflict notification"; 6 -> "Orphan notification"; 7 -> "Beacon request"; 8 -> "Coordinator realignment"; 9 -> "GTS request"
        else -> "Command"
    }

    private fun nwkCommand(c: Int) = when (c) {
        1 -> "Route request"; 2 -> "Route reply"; 3 -> "Network status"; 4 -> "Leave"; 5 -> "Route record"; 6 -> "Rejoin request"
        7 -> "Rejoin response"; 8 -> "Link status"; 9 -> "Network report"; 10 -> "Network update"; 11 -> "End device timeout request"
        12 -> "End device timeout response"; else -> "NWK command"
    }

    fun profileName(p: Int) = when (p) {
        0x0000 -> "ZDO"; 0x0101 -> "Industrial plant monitoring"; 0x0104 -> "Home Automation"; 0x0105 -> "Commercial Building Automation"
        0x0107 -> "Telecom Applications"; 0x0108 -> "Personal Home & Hospital Care"; 0x0109 -> "Smart Energy"; 0xA1E0 -> "Green Power"
        0xC05E -> "ZigBee Light Link"; else -> null
    }

    fun clusterName(c: Int, profile: Int): String? = if (profile == 0) {
        val rsp = c and 0x8000 != 0
        fun rr(n: String) = n + if (rsp) "_rsp" else "_req"
        when (c and 0x7FFF) {
            0x0000 -> rr("NWK_addr"); 0x0001 -> rr("IEEE_addr"); 0x0002 -> rr("Node_Desc"); 0x0003 -> rr("Power_Desc"); 0x0004 -> rr("Simple_Desc")
            0x0005 -> rr("Active_EP"); 0x0006 -> rr("Match_Desc"); 0x0013 -> "Device_annce"; 0x0020 -> rr("End_Device_Bind"); 0x0021 -> rr("Bind")
            0x0022 -> rr("Unbind"); 0x0030 -> rr("Mgmt_NWK_Disc"); 0x0031 -> rr("Mgmt_Lqi"); 0x0032 -> rr("Mgmt_Rtg"); 0x0034 -> rr("Mgmt_Leave")
            0x0036 -> rr("Mgmt_Permit_Joining"); 0x0038 -> rr("Mgmt_NWK_Update"); else -> "ZDO"
        }
    } else when (c) {
        0x0000 -> "Basic"; 0x0001 -> "Power Configuration"; 0x0003 -> "Identify"; 0x0004 -> "Groups"; 0x0005 -> "Scenes"; 0x0006 -> "On/Off"
        0x0008 -> "Level Control"; 0x000A -> "Time"; 0x0019 -> "OTA Upgrade"; 0x0020 -> "Poll Control"; 0x0102 -> "Window Covering"
        0x0201 -> "Thermostat"; 0x0300 -> "Color Control"; 0x0400 -> "Illuminance"; 0x0402 -> "Temperature"; 0x0403 -> "Pressure"
        0x0405 -> "Humidity"; 0x0406 -> "Occupancy"; 0x0500 -> "IAS Zone"; 0x0702 -> "Metering"; 0x0B04 -> "Electrical Measurement"
        0x1000 -> "Touchlink"; else -> null
    }

    private val ouis = mapOf(
        0x00124B to "Texas Instruments", 0x000D6F to "Silicon Labs (Ember)", 0x000B57 to "Silicon Labs", 0x842E14 to "Silicon Labs",
        0x90FD9F to "Silicon Labs", 0x14B457 to "Silicon Labs (IKEA)", 0x680AE2 to "Silicon Labs", 0x60A423 to "Silicon Labs",
        0x8CF681 to "Silicon Labs", 0xEC1BBD to "Silicon Labs", 0xD0CF5E to "Silicon Labs", 0x001788 to "Signify (Philips Hue)",
        0x00158D to "Lumi (Xiaomi Aqara)", 0x04CF8C to "Xiaomi", 0x54EF44 to "Lumi (Xiaomi)", 0x286D97 to "Samsung SmartThings",
        0x24FD5B to "Samsung SmartThings", 0x0013A2 to "Digi (MaxStream)", 0x0004A3 to "Microchip", 0x000781 to "Itron",
        0x001EC0 to "Microchip (Atmel)", 0x00212E to "dresden elektronik", 0x0021ED to "Chipcon (Texas Instruments)",
    )

    fun vendor(ext: Long): String? = ouis[(ext ushr 40).toInt()]

    fun ext(e: Long) = (7 downTo 0).joinToString(":") { "%02X".format((e ushr (8 * it)) and 0xFF) }
    fun short(a: Int) = "0x%04X".format(a)

    class Frame(
        val type: Int, val secured: Boolean, val ackReq: Boolean, val version: Int, val seq: Int,
        val destMode: Int, val srcMode: Int, val destPan: Int?, val srcPan: Int?,
        val destShort: Int, val srcShort: Int, val destExt: Long, val srcExt: Long,
        val encrypted: Boolean, val info: String,
        /** Zigbee NWK addresses, when the frame has that header. */
        val nwkSrc: Int?, val nwkDest: Int?, val nwkSrcExt: Long?,
        /** From a Zigbee beacon. */
        val extPanId: Long?, val permitJoin: Boolean?,
        val length: Int,
    ) {
        val src get() = when (srcMode) { 3 -> ext(srcExt); 2 -> short(srcShort); else -> "-" }
        val dst get() = when (destMode) { 3 -> ext(destExt); 2 -> if (destShort == 0xFFFF) "broadcast" else short(destShort); else -> "-" }
        val pan get() = srcPan ?: destPan
    }

    /** A PSDU with its FCS (already checked); null when its header cannot be read. */
    fun parse(d: ByteArray): Frame? {
        val total = d.size
        if (total < 5) return null
        val n = total - 2
        val fc = le16(d, 0)
        val type = fc and 7
        val secured = (fc shr 3) and 1 != 0
        val ackReq = (fc shr 5) and 1 != 0
        val comp = (fc shr 6) and 1 != 0
        val seqSup = (fc shr 8) and 1 != 0
        val dm = (fc shr 10) and 3
        val ver = (fc shr 12) and 3
        val sm = (fc shr 14) and 3
        if (dm == 1 || sm == 1 || ver == 3) return null
        var i = 2
        var seq = -1
        if (ver < 2 || !seqSup) { if (n < i + 1) return null; seq = d[i++].toInt() and 0xFF }
        var destPanP = false
        var srcPanP = false
        if (ver < 2) {
            destPanP = dm != 0
            srcPanP = sm != 0 && !comp
        } else {
            val dp = dm != 0; val sp = sm != 0
            when {
                !dp && !sp -> destPanP = comp
                !dp && sp -> srcPanP = !comp
                dp && !sp -> destPanP = !comp
                dm == 3 && sm == 3 -> destPanP = comp
                else -> { destPanP = true; srcPanP = !comp }
            }
        }
        var destPan: Int? = null; var srcPan: Int? = null
        var ds = 0; var ss = 0; var de = 0L; var se = 0L
        if (destPanP) { if (n < i + 2) return null; destPan = le16(d, i); i += 2 }
        if (dm == 2) { if (n < i + 2) return null; ds = le16(d, i); i += 2 } else if (dm == 3) { if (n < i + 8) return null; de = le64(d, i); i += 8 }
        if (srcPanP) { if (n < i + 2) return null; srcPan = le16(d, i); i += 2 } else if (sm != 0 && destPan != null) srcPan = destPan
        if (sm == 2) { if (n < i + 2) return null; ss = le16(d, i); i += 2 } else if (sm == 3) { if (n < i + 8) return null; se = le64(d, i); i += 8 }
        var mic = 0
        var encrypted = false
        if (secured) {
            if (n < i + 1) return null
            val sc = d[i++].toInt() and 0xFF
            val level = sc and 7; val keyMode = (sc shr 3) and 3
            val noCounter = ver >= 2 && (sc shr 5) and 1 != 0
            if (!noCounter) i += 4
            i += when (keyMode) { 0 -> 0; 1 -> 1; 2 -> 5; else -> 9 }
            if (n < i) return null
            mic = if (level and 3 == 0) 0 else 4 shl ((level and 3) - 1)
            encrypted = level >= 4
        }
        if (n < i + mic) return null
        val p = d.copyOfRange(i, n - mic)
        val pl = p.size
        var info = ""
        var nwkSrc: Int? = null; var nwkDest: Int? = null; var nwkSrcExt: Long? = null
        var extPan: Long? = null; var permit: Boolean? = null
        fun frame() = Frame(type, secured, ackReq, ver, seq, dm, sm, destPan, srcPan, ds, ss, de, se, encrypted, info, nwkSrc, nwkDest, nwkSrcExt, extPan, permit, total)
        if (type == ACK) { info = "Ack #$seq"; return frame() }
        Thread15.whart(d)?.let { info = it; encrypted = type == DATA && it.contains("encrypted"); return frame() }
        if (encrypted) { info = "${frameTypeName(type)}, MAC payload encrypted ($pl bytes)"; return frame() }
        when (type) {
            BEACON -> {
                var k = 0
                var coord = false
                if (pl >= 2) {
                    val sf = le16(p, 0)
                    coord = (sf shr 14) and 1 != 0
                    permit = (sf shr 15) and 1 != 0
                    k = 2
                    if (pl >= k + 1) { val cnt = p[k].toInt() and 7; k += 1; if (cnt != 0) k += 1 + cnt * 3 }
                    if (pl >= k + 1) { val s = p[k].toInt() and 7; val e = (p[k].toInt() shr 4) and 7; k += 1 + s * 2 + e * 8 }
                }
                info = Thread15.beacon(p, permit) ?: if (k <= pl && pl - k >= 15 && p[k].toInt() == 0) {
                    val stack = p[k + 1].toInt() and 15
                    val router = (p[k + 2].toInt() shr 2) and 1 != 0
                    val endDev = (p[k + 2].toInt() shr 7) and 1 != 0
                    extPan = le64(p, k + 3)
                    "Zigbee beacon: PAN ${short(srcPan ?: 0)}, ext PAN ${ext(extPan)}, stack profile $stack" + (if (router) ", router slots" else "") + (if (endDev) ", end-device slots" else "") + ", join " + if (permit == true) "open" else "closed"
                } else "Beacon: PAN ${short(srcPan ?: 0)}" + (if (coord) ", PAN coordinator" else "") + if (permit == true) ", join allowed" else ""
            }
            COMMAND -> {
                val cmd = if (pl >= 1) p[0].toInt() and 0xFF else -1
                info = macCommand(cmd) + when {
                    cmd == 1 && pl >= 2 -> { val c = p[1].toInt(); ": " + (if (c and 2 != 0) "full-function" else "reduced-function") + (if (c and 4 != 0) ", mains powered" else ", battery") + if (c and 8 != 0) ", rx on when idle" else "" }
                    cmd == 2 && pl >= 4 -> { val st = p[3].toInt() and 0xFF; ": address ${short(le16(p, 1))}, " + when (st) { 0 -> "joined"; 1 -> "PAN at capacity"; 2 -> "access denied"; else -> "refused" } }
                    else -> ""
                }
            }
            DATA -> {
                info = Thread15.lowpan(p) ?: "Data, $pl bytes (not Zigbee NWK)"
                if (pl >= 8) {
                    val nfc = le16(p, 0)
                    val proto = (nfc shr 2) and 15
                    val nt = nfc and 3
                    if ((proto == 1 || proto == 2) && nt != 2) {
                        val nsec = (nfc shr 9) and 1 != 0
                        val dExt = (nfc shr 11) and 1 != 0; val sExt = (nfc shr 12) and 1 != 0
                        val mcast = (nfc shr 8) and 1 != 0; val sroute = (nfc shr 10) and 1 != 0
                        nwkDest = le16(p, 2); nwkSrc = le16(p, 4)
                        val radius = p[6].toInt() and 0xFF; val nseq = p[7].toInt() and 0xFF
                        var j = 8
                        var ok = true
                        if (dExt) { if (pl < j + 8) ok = false else j += 8 }
                        if (ok && sExt) { if (pl < j + 8) ok = false else { nwkSrcExt = le64(p, j); j += 8 } }
                        if (ok && mcast) { if (pl < j + 1) ok = false else j += 1 }
                        if (ok && sroute) { if (pl < j + 1) ok = false else { j += 2 + 2 * (p[j].toInt() and 0xFF); if (pl < j) ok = false } }
                        if (ok) {
                            val who = "${short(nwkSrc)} > ${short(nwkDest)}"
                            info = when {
                                nsec -> { encrypted = true; "Zigbee NWK ${if (nt == 1) "command" else "data"} $who, radius $radius, seq $nseq, payload encrypted (network key)" }
                                nt == 1 -> "Zigbee NWK ${nwkCommand(if (pl > j) p[j].toInt() and 0xFF else -1)} $who, radius $radius"
                                else -> aps(p, j, pl)?.let { "Zigbee $who, $it" } ?: "Zigbee NWK data $who, radius $radius, seq $nseq"
                            }
                        }
                    }
                }
            }
            else -> info = "${frameTypeName(type)} ${if (sm == 3) ext(se) else short(ss)} > ${if (dm == 3) ext(de) else short(ds)}"
        }
        return frame()
    }

    /** The APS header of an unencrypted NWK data frame: cluster, profile and endpoints. */
    private fun aps(p: ByteArray, at: Int, n: Int): String? {
        if (n < at + 1) return null
        val fc = p[at].toInt() and 0xFF
        val t = fc and 3; val delivery = (fc shr 2) and 3; val secured = fc and 0x20 != 0
        var i = at + 1
        if (t != 0) return if (t == 1) "APS command" + (if (secured) ", APS encrypted" else "") else "APS ack"
        var dEp = -1
        if (delivery == 0 || delivery == 2) { if (n < i + 1) return null; dEp = p[i++].toInt() and 0xFF } else if (delivery == 3) i += 2
        if (n < i + 6) return null
        val cluster = le16(p, i); val profile = le16(p, i + 2); val sEp = p[i + 4].toInt() and 0xFF
        val cn = clusterName(cluster, profile)
        val pn = profileName(profile)
        return "APS cluster 0x%04X".format(cluster) + (cn?.let { " $it" } ?: "") + ", profile 0x%04X".format(profile) + (pn?.let { " ($it)" } ?: "") +
            ", ep $sEp > $dEp" + if (secured) ", APS encrypted" else ""
    }

    /** A MAC frame with its FCS (tests). */
    fun buildMac(type: Int, seq: Int, pan: Int, dst: Int, src: Int, payload: ByteArray, ackReq: Boolean = false): ByteArray {
        val fc = type or (if (ackReq) 1 shl 5 else 0) or (1 shl 6) or (2 shl 10) or (2 shl 14)
        val b = byteArrayOf(fc.toByte(), (fc shr 8).toByte(), seq.toByte(), pan.toByte(), (pan shr 8).toByte(), dst.toByte(), (dst shr 8).toByte(), src.toByte(), (src shr 8).toByte()) + payload
        val c = crc16(b, b.size)
        return b + byteArrayOf(c.toByte(), (c shr 8).toByte())
    }
}

/** A frame received with a good FCS. */
class ZigbeeHeard(val frame: Zigbee.Frame, val raw: ByteArray, val channel: Int, val snrDb: Double)

/**
 * The 2.4 GHz O-QPSK PHY at 4 MS/s (two samples a chip), one channel centred and filtered to ±1 MHz, read coherently: half of the
 * 41-byte frames come through at 3.6 dB of Eb/N0, where telling each chip from the one before it took 9.5.
 *
 * - Found: with half-sine chips the phase turns by a quarter of a turn over each chip, one way or the other, whatever the carrier.
 *   The signs of these turns are held against those of symbol 0, added up over the eight symbols of the preamble.
 * - Placed: the preamble and the start-of-frame delimiter (7, A) against their own waveform give the start to a quarter of a sample,
 *   the carrier and its phase, and by how much the sender's quarters of a turn are too long or too short.
 * - Read: each symbol is the row of 32 chips that stands out most along the phase the symbols before it left. When the FCS fails, the
 *   least clear symbols take their runner-up.
 *
 * A frame is read as its samples come in; what starts meanwhile waits, and is dropped when the frame turns out to be a good one.
 */
class ZigbeeReceiver(@Volatile var channel: Int, private val onFrame: (ZigbeeHeard) -> Unit) {
    /** The chips of the 16 symbols as ±1, 32 a row. */
    private val rows = FloatArray(16 * 32) { if ((Zigbee.CHIPS[it shr 5] ushr (31 - (it and 31))) and 1 == 1) 1f else -1f }

    // ---- The samples ----
    private val rawR = FloatArray(TAPS - 1 + CHUNK)
    private val rawI = FloatArray(TAPS - 1 + CHUNK)
    /** Centred and filtered: [size] of them, the first one the [base]th since the start. */
    private val xr = FloatArray(SIZE)
    private val xi = FloatArray(SIZE)
    private var size = HEAD
    private var base = -HEAD.toLong()
    private var dcR = 0f
    private var dcI = 0f
    private var centred = 0
    /**
     * The half-band filter: the middle tap is 0.5, every second one zero, and these four stand on both sides. The lobe is ±1.5 MHz wide, but
     * the finder multiplies noise by noise: halving the band wins more there than the edges of the chips lose.
     */
    private val half = FloatArray(4) { val m = 2 * it + 1; (sin(PI * m / 2) / (PI * m) * (0.54 + 0.46 * cos(PI * m / 8))).toFloat() }
        .also { h -> val s = 4 * h.sum(); for (i in h.indices) h[i] /= s }
    /** Mean power of a sample of noise, and what the samples of the group under way add up to. */
    private var noise = 0f
    private var power = 0f

    /** Complex samples at 4 MS/s with the channel at zero. */
    fun feed(re: FloatArray, im: FloatArray, n: Int) {
        var off = 0
        while (off < n) {
            val m = minOf(CHUNK, n - off)
            if (size + m > SIZE) slide()
            filter(re, im, off, m)
            search(m)
            take()
            off += m
        }
    }

    /** HackRF bytes at 4 MS/s. */
    fun feedBytes(buf: ByteArray, len: Int, re: FloatArray, im: FloatArray) {
        var off = 0
        while (off < len) {
            val m = minOf(re.size * 2, len - off) / 2
            for (i in 0 until m) { re[i] = buf[off + 2 * i].toFloat(); im[i] = buf[off + 2 * i + 1].toFloat() }
            feed(re, im, m)
            off += 2 * m
        }
    }

    /** The [n] samples from [off] on, behind those already in, without the radio's own offset nor the noise outside the channel. */
    private fun filter(re: FloatArray, im: FloatArray, off: Int, n: Int) {
        // The mean of all that came so far, then a slow one: a strong frame must not pull it.
        var a = 0f
        var b = 0f
        for (i in off until off + n) { a += re[i]; b += im[i] }
        centred = minOf(centred + n, DC_SAMPLES)
        dcR += (a - n * dcR) / centred
        dcI += (b - n * dcI) / centred
        for (i in 0 until n) { rawR[TAPS - 1 + i] = re[off + i] - dcR; rawI[TAPS - 1 + i] = im[off + i] - dcI }
        halfBand(rawR, xr, n)
        halfBand(rawI, xi, n)
    }

    private fun halfBand(from: FloatArray, to: FloatArray, n: Int) {
        val h0 = half[0]
        val h1 = half[1]
        val h2 = half[2]
        val h3 = half[3]
        val o = size
        for (i in 0 until n) {
            to[o + i] = 0.5f * from[i + 7] + h0 * (from[i + 6] + from[i + 8]) + h1 * (from[i + 4] + from[i + 10]) +
                h2 * (from[i + 2] + from[i + 12]) + h3 * (from[i] + from[i + 14])
        }
        System.arraycopy(from, n, from, 0, TAPS - 1)
    }

    /** Lets go of the samples nothing waits for, by whole preambles: the finder goes by a sample's place among them. */
    private fun slide() {
        val oldest = if (waiting > 0) starts[0] else if (best >= 0) best else size
        val by = (oldest - BACK) and -PREAMBLE
        System.arraycopy(xr, by, xr, 0, size - by)
        System.arraycopy(xi, by, xi, 0, size - by)
        size -= by
        base += by
        done = maxOf(0, done - by)
        at -= by
        if (best >= 0) best -= by
        for (i in 0 until waiting) starts[i] -= by
    }

    // ---- The finder ----
    /** Which way the phase turns over chips 1 to 31 of symbol 0, and the same as a word, 1 for backwards, the last chip lowest. */
    private val turn0 = FloatArray(31) { val k = it + 1; rows[k] * rows[k - 1] * (if (k and 1 == 0) -1 else 1) }
    private val word0 = turn0.fold(0) { w, t -> (w shl 1) or (if (t < 0) 1 else 0) }
    /** The ways of the last 32 turns, for the chips that begin on even samples and those on odd ones. */
    private val words = IntArray(2)
    /** Turns right less turns wrong of a symbol 0 ending at each of the last 512 samples, and their sums over the eight symbols before. */
    private val right = ByteArray(PREAMBLE)
    private val sums = IntArray(SYMBOL)
    /** The clearest preamble of the last few samples, by its last sample (-1: none), and how clear it is. */
    private var best = -1
    private var clearest = 0f
    /** The preambles to look at, by their last sample, in order. The symbols of a strong frame look like up to sixty. */
    private val starts = IntArray(256)
    private var waiting = 0
    /** Where the last good frame ended. */
    private var done = 0

    /** One popcount and two sums a sample; the next [n] samples become part of [size]. */
    private fun search(n: Int) {
        for (o in size until size + n) {
            val a = xr[o]
            val b = xi[o]
            val turn = b * xr[o - 2] - a * xi[o - 2]
            val w = (words[o and 1] shl 1) or (turn.toRawBits() ushr 31)
            words[o and 1] = w
            val c = 31 - 2 * Integer.bitCount((w xor word0) and 0x7FFFFFFF)
            val sum = sums[o and (SYMBOL - 1)] + c - right[o and (PREAMBLE - 1)]
            sums[o and (SYMBOL - 1)] = sum
            right[o and (PREAMBLE - 1)] = c.toByte()
            if (sum >= FOUND) weigh(o)
            if (best >= 0 && o - best > NEAR) {
                if (waiting < starts.size) starts[waiting++] = best
                best = -1
            }
            power += a * a + b * b
            if (o and (GROUP - 1) == GROUP - 1) {
                val p = power / GROUP
                power = 0f
                // The quiet groups are the noise; the others raise it a little, lest it stay low once the gain went up.
                noise = if (noise == 0f) p else if (p < 2 * noise) noise + 0.05f * (p - noise) else 1.002f * noise
            }
        }
        size += n
    }

    /** The preamble ending at sample [o], each turn by its size: it must stand out of the noise and be the clearest of its neighbours. */
    private fun weigh(o: Int) {
        var t = 0f
        var e = 0f
        var each = 0f
        for (m in 0 until PREAMBLE step SYMBOL) {
            var ts = 0f
            var es = 0f
            var i = o - m - 60
            for (k in 0 until 31) {
                val a = xr[i]
                val b = xi[i]
                ts += turn0[k] * (b * xr[i - 2] - a * xi[i - 2])
                es += a * a + b * b
                i += 2
            }
            t += ts
            e += es
            // By the power of its own symbol: by that of all, the first symbols of a strong frame would weigh as much as its whole preamble.
            each += ts / (es + 1e-20f)
        }
        if (t >= CLEAR * e && (best < 0 || each > clearest)) { best = o; clearest = each }
    }

    /** Looks at the starts found, in order, as far as the samples go. */
    private fun take() {
        while (waiting > 0) {
            if (starts[0] >= done) {
                if (!reading) {
                    if (starts[0] + AHEAD > size) return
                    reading = place(starts[0] - PREAMBLE)
                }
                if (reading) {
                    val end = read()
                    if (end == WAIT) return
                    if (end > 0) done = end
                    reading = false
                }
            }
            System.arraycopy(starts, 1, starts, 0, --waiting)
        }
    }

    // ---- Where a frame starts, its carrier and its phase ----
    /** A chip's half sine over its four samples, the first of them 0 to 3 quarters of a sample after its start. */
    private val pulse = FloatArray(16) { sin(PI / 4 * ((it and 3) + (it shr 2) / 4.0)).toFloat() }
    /** How fast it changes there, scaled so that a sum over it, against one over the half sine, comes out in samples. */
    private val slope = FloatArray(16) { (4 / PI * cos(PI / 4 * ((it and 3) + (it shr 2) / 4.0))).toFloat() }
    /** The preamble and the delimiter as they are sent, for the same four fractions of a sample. */
    private val knownR = Array(4) { known(it, 0) }
    private val knownI = Array(4) { known(it, 1) }
    private val fft = Fft(128)
    private val spR = FloatArray(128)
    private val spI = FloatArray(128)
    /** The samples around the known symbols, turned back by the carrier. */
    private val offR = FloatArray((KNOWN + 2 * SHIFTS) * SYMBOL + 8)
    private val offI = FloatArray((KNOWN + 2 * SHIFTS) * SYMBOL + 8)
    /** What each known symbol adds up to. */
    private val sumR = FloatArray(KNOWN)
    private val sumI = FloatArray(KNOWN)

    /** The even chips of the known symbols ([rail] 0) or the odd ones (1), [late] quarters of a sample after the start. */
    private fun known(late: Int, rail: Int): FloatArray {
        val out = FloatArray(KNOWN * SYMBOL)
        for (c in rail until KNOWN * 32 step 2) {
            for (j in 0 until 4) if (2 * c + j < out.size) out[2 * c + j] += rows[32 * symbolAt(c shr 5) + (c and 31)] * pulse[4 * late + j]
        }
        return out
    }

    /** The symbol sent at place [k] of the known ones. */
    private fun symbolAt(k: Int) = if (k < 8) 0 else if (k == 8) 7 else 10

    /** Whether a frame starts about sample [from]; its first symbol after the delimiter is then the next one to read. */
    private fun place(from: Int): Boolean {
        // The preamble against a symbol 0 over and over, in 64 pieces whose spectrum peaks at the carrier, 3.9 kHz a step up to ±187 kHz.
        var top = 0f
        var bin = 0
        var start = from
        for (i in from - 1..from + 1) {
            for (g in 0 until 64) {
                var r = 0f
                var q = 0f
                for (k in 8 * g until 8 * g + 8) {
                    val w = SYMBOL + (k and (SYMBOL - 1))
                    r += xr[i + k] * knownR[0][w] + xi[i + k] * knownI[0][w]
                    q += xi[i + k] * knownR[0][w] - xr[i + k] * knownI[0][w]
                }
                spR[g] = r; spI[g] = q
                spR[64 + g] = 0f; spI[64 + g] = 0f
            }
            fft.forward(spR, spI)
            for (k in -48..48) {
                val p = spR[k and 127] * spR[k and 127] + spI[k and 127] * spI[k and 127]
                if (p > top) { top = p; bin = k; start = i }
            }
        }
        if (top < 0.6f * LIKE * PREAMBLE * energy(start, PREAMBLE)) return false
        var carrier = 2 * PI * bin / 128 / 8
        // The sum over the preamble may peak a few symbols early or late, which the delimiter tells. Then the place by quarters of a sample.
        turnBack(start - SHIFTS * SYMBOL - 2, offR.size, carrier)
        var shift = 0
        var most = -1f
        for (s in 0..2 * SHIFTS) { val p = against(8 + 4 * SYMBOL * s); if (p > most) { most = p; shift = s } }
        var late = 0
        most = -1f
        for (q in -2..2) { val p = against(8 + 4 * SYMBOL * shift + q); if (p > most) { most = p; late = q } }
        start += (shift - SHIFTS) * SYMBOL
        // The carrier again, from how the phases of the ten symbols lean.
        against(8 + 4 * SYMBOL * shift + late)
        for (pass in 0 until 2) {
            val r = sumR.sum()
            val q = sumI.sum()
            var lean = 0f
            var size = 0f
            for (k in 0 until KNOWN) {
                val d = k - (KNOWN - 1) / 2f
                lean += d * (sumI[k] * r - sumR[k] * q)
                size += d * d * maxOf(0f, sumR[k] * r + sumI[k] * q)
            }
            if (size > 0) carrier += (lean / size).coerceIn(-0.5f, 0.5f) / SYMBOL
            turnBack(start - 2, KNOWN * SYMBOL + 4, carrier)
            most = against(8 + late)
        }
        if (most < LIKE * KNOWN * SYMBOL * energy(start, KNOWN * SYMBOL)) return false
        begin(start + late / 4.0, start - 2, carrier, missed(8 + late))
        return true
    }

    /** [n] samples from [from] on, turned back by [carrier] radians a sample, into [offR] and [offI]. */
    private fun turnBack(from: Int, n: Int, carrier: Double) {
        val cr = cos(carrier)
        val ci = sin(carrier)
        var c = 1.0
        var s = 0.0
        for (i in 0 until n) {
            val a = c.toFloat()
            val b = s.toFloat()
            offR[i] = xr[from + i] * a + xi[from + i] * b
            offI[i] = xi[from + i] * a - xr[from + i] * b
            val t = c * cr - s * ci
            s = c * ci + s * cr
            c = t
        }
    }

    /** The known symbols against [offR] and [offI] from the [q]th quarter of a sample on: the square of their sum, each one's in [sumR] and [sumI]. */
    private fun against(q: Int): Float {
        val i = (q + 3) shr 2
        val a = knownR[4 * i - q]
        val b = knownI[4 * i - q]
        var r = 0f
        var s = 0f
        for (m in 0 until KNOWN) {
            var x = 0f
            var y = 0f
            for (k in SYMBOL * m until SYMBOL * (m + 1)) {
                x += offR[i + k] * a[k] + offI[i + k] * b[k]
                y += offI[i + k] * a[k] - offR[i + k] * b[k]
            }
            sumR[m] = x
            sumI[m] = y
            r += x
            s += y
        }
        return r * r + s * s
    }

    private fun energy(from: Int, n: Int): Float {
        var e = 0f
        for (i in from until from + n) e += xr[i] * xr[i] + xi[i] * xi[i]
        return e
    }

    // ---- What the sender's quarters of a turn miss by ----
    /**
     * A sender that makes its chips as FSK may not turn by exactly a quarter at each. What it misses by, [loose], adds up to another phase
     * for each symbol: that many times the turns one way less those the other way, counted from symbol 0's, which the carrier found over the
     * preamble has in it. Over the whole symbol, and on average along it; the first turn, [entry], depends on the symbol before.
     */
    private var loose = 0f
    private val net = FloatArray(16) { s -> var n = -4f; for (k in 1 until 32) n += turn(32 * s + k, 32 * s + k - 1); n }
    private val mid = FloatArray(16) { s ->
        var n = 0f
        var all = 0f
        for (k in 0 until 32) { if (k > 0) n += turn(32 * s + k, 32 * s + k - 1); all += n - (k + 1) / 8f }
        all / 32
    }
    /** The last symbol, and the turns it was counted with. */
    private var before = 0
    private var counted = 0f

    /** Which way the phase turns on chip [k] of [rows] behind chip [last]. */
    private fun turn(k: Int, last: Int) = rows[k] * rows[last] * (if (k and 1 == 0) -1 else 1)
    private fun entry(symbol: Int, last: Int) = turn(32 * symbol, 32 * last + 31)

    /** The same count along the chips of the known symbols, the straight line through it (its height and slope), and what is left without the line. */
    private val path = FloatArray(KNOWN * 32).also { p ->
        var n = 0f
        for (c in p.indices) {
            val s = 32 * symbolAt(c shr 5) + (c and 31)
            if (c > 0) n += turn(s, if (c and 31 > 0) s - 1 else 32 * symbolAt((c shr 5) - 1) + 31)
            p[c] = n - (c + 1) / 8f
        }
    }
    private val slant = path.indices.let { all ->
        val m = (path.size - 1) / 2f
        all.sumOf { ((it - m) * path[it]).toDouble() }.toFloat() / all.sumOf { ((it - m) * (it - m)).toDouble() }.toFloat()
    }
    private val height = path.average().toFloat() - slant * (path.size - 1) / 2
    private val wander = FloatArray(path.size) { path[it] - height - slant * it }
    private val wandered = wander.sumOf { (it * it).toDouble() }.toFloat()

    /** What [leaning] gives for the known symbols just as they should be, for the four fractions of a sample: each chip also hears its neighbours. */
    private val lean0 = FloatArray(4)
    private val power0 = FloatArray(4)
    private var leant = 0f
    private var loud = 0f

    init { for (q in 0..3) { leaning(knownR[q], knownI[q], 0, 4 * q, 1f, 0f); lean0[q] = leant; power0[q] = loud } }

    /** How far each chip of the known symbols, from sample [i] on, stands off the phase [c], [s], held against [wander], and the power of the chips. */
    private fun leaning(re: FloatArray, im: FloatArray, i: Int, p: Int, c: Float, s: Float) {
        leant = 0f
        loud = 0f
        for (k in 0 until path.size - 1) {
            var x = 0f
            var y = 0f
            for (j in 0 until 4) { x += pulse[p + j] * re[i + 2 * k + j]; y += pulse[p + j] * im[i + 2 * k + j] }
            loud += x * x + y * y
            leant += wander[k] * rows[32 * symbolAt(k shr 5) + (k and 31)] * (if (k and 1 == 0) y * c - x * s else -x * c - y * s)
        }
    }

    /** What the sender's quarters of a turn miss by, in radians, from the known symbols [q] quarters of a sample on in [offR] and [offI]. */
    private fun missed(q: Int): Float {
        val i = (q + 3) shr 2
        val late = 4 * i - q
        val r = sumR.sum()
        val s = sumI.sum()
        val all = sqrt(r * r + s * s) + 1e-20f
        leaning(offR, offI, i, 4 * late, r / all, s / all)
        // A clean chip adds up to 2, the energy of its half sine.
        val a = all / (2 * path.size)
        val noise = maxOf(0f, loud / (a * a) - power0[late]) / path.size / 8
        // The fainter the chips, the less it is believed: most senders miss by 2 % or less.
        return (leant / a - lean0[late]) / 2 / (wandered + noise / (USUAL * USUAL))
    }

    // ---- The symbols after the delimiter ----
    private var reading = false
    /** The sample the next symbol starts at, and how long one lasts. */
    private var at = 0.0
    private var period = 0.0
    /** The phase to expect at the start of the next symbol, as large as what it was taken from, and its turn from one symbol to the next. */
    private var refR = 0f
    private var refI = 0f
    private var stepR = 0f
    private var stepI = 0f
    private var drift = 0f
    /** The carrier's turn over the samples of a symbol, and over 0 to 3 quarters of one. */
    private val turnR = FloatArray(SYMBOL + 2)
    private val turnI = FloatArray(SYMBOL + 2)
    private val lateR = FloatArray(4)
    private val lateI = FloatArray(4)
    /** Symbols read and to read; the closest row of each, the runner-up, and how much less it stood out. */
    private var count = 0
    private var total = 0
    private val first = IntArray(256)
    private val second = IntArray(256)
    private val gap = FloatArray(256)
    /** What the rows read stood out by in all, and the energy of their samples. */
    private var stood = 0f
    private var heard = 0f
    private val along = FloatArray(32)
    private val across = FloatArray(32)
    /** The same for the last eight rows, when the sender's quarters of a turn miss by more than [WIDE]. */
    private val wideAlong = FloatArray(32)
    private val wideAcross = FloatArray(32)
    private val stand = FloatArray(16)

    /**
     * The frame starts at [start]; the carrier was [found] to turn by that many radians a sample, and the sender's quarters of a turn miss by
     * [miss]. The known symbols were summed with their phase counted from sample [origin].
     */
    private fun begin(start: Double, origin: Int, found: Double, miss: Float) {
        // The carrier found went through the middle of what the chips miss by.
        val carrier = found - miss * slant / 2
        // One crystal mostly makes the sender's carrier and its chips: both are off by as much. The symbols correct it as they come.
        period = SYMBOL / (1 + carrier * SAMPLE_RATE / (2 * PI) / 2.44e9)
        at = start + KNOWN * period
        var r = 0f
        var q = 0f
        for (k in 0 until KNOWN) {
            var off = 0f
            for (c in 32 * k until 32 * k + 32) off += wander[c] / 32
            val c = cos(miss * off)
            val s = sin(miss * off)
            r = KEEP * r + sumR[k] * c + sumI[k] * s
            q = KEEP * q + sumI[k] * c - sumR[k] * s
        }
        val phase = found * (at - origin) + miss * wander.last()
        val c = cos(phase).toFloat()
        val s = sin(phase).toFloat()
        refR = r * c - q * s
        refI = r * s + q * c
        stepR = cos(carrier * period).toFloat()
        stepI = sin(carrier * period).toFloat()
        drift = 0f
        loose = miss
        before = symbolAt(KNOWN - 1)
        counted = net[before] + entry(before, symbolAt(KNOWN - 2))
        for (i in turnR.indices) { turnR[i] = cos(carrier * i).toFloat(); turnI[i] = sin(carrier * i).toFloat() }
        for (i in lateR.indices) { lateR[i] = cos(carrier * i / 4).toFloat(); lateI[i] = sin(carrier * i / 4).toFloat() }
        count = 0
        total = 2
        stood = 0f
        heard = 0f
    }

    /** Reads on: where the frame ends once it is out, 0 when there is none, [WAIT] when samples are missing. */
    private fun read(): Int {
        while (count < total) {
            if (!symbol()) return WAIT
            if (count == 2) {
                val length = (first[0] or (first[1] shl 4)) and 0x7F
                if (length < 5) return 0
                total = 2 + 2 * length
            }
            if (count >= 12 && stood * stood < SHARE * count * SYMBOL * heard) return 0
        }
        val length = (total - 2) / 2
        for (i in 0 until length) pack(i)
        if (!fcsOk(length)) {
            if (!mend(length)) return 0
            mended++
        }
        emit(psdu.copyOf(length), heard / (total * SYMBOL))
        return at.toInt()
    }

    /** The next symbol; false when its samples are not all in. */
    private fun symbol(): Boolean {
        val q = (4 * at + 0.5).toInt()
        val i = (q + 3) shr 2
        val late = 4 * i - q
        if (i + SYMBOL + 2 > size) return false
        at += period
        val ref = sqrt(refR * refR + refI * refI) + 1e-20f
        val a = refR / ref
        val b = refI / ref
        val c = a * lateR[late] - b * lateI[late]
        val s = a * lateI[late] + b * lateR[late]
        for (j in 0 until SYMBOL + 2) {
            offR[j] = xr[i + j] * turnR[j] + xi[i + j] * turnI[j]
            offI[j] = xi[i + j] * turnR[j] - xr[i + j] * turnI[j]
        }
        // Each chip through its half sine, along the phase expected and across it; the odd chips are a quarter of a turn ahead.
        val p0 = pulse[4 * late]
        val p1 = pulse[4 * late + 1]
        val p2 = pulse[4 * late + 2]
        val p3 = pulse[4 * late + 3]
        for (m in 0 until 32 step 2) {
            val k = 2 * m
            val er = p0 * offR[k] + p1 * offR[k + 1] + p2 * offR[k + 2] + p3 * offR[k + 3]
            val ei = p0 * offI[k] + p1 * offI[k + 1] + p2 * offI[k + 2] + p3 * offI[k + 3]
            along[m] = er * c + ei * s
            across[m] = ei * c - er * s
            val or = p0 * offR[k + 2] + p1 * offR[k + 3] + p2 * offR[k + 4] + p3 * offR[k + 5]
            val oi = p0 * offI[k + 2] + p1 * offI[k + 3] + p2 * offI[k + 4] + p3 * offI[k + 5]
            along[m + 1] = oi * c - or * s
            across[m + 1] = -or * c - oi * s
        }
        // The last eight rows turn the other way: the more the sender misses by, the further apart their first and last chips.
        val wide = abs(loose) > WIDE
        if (wide) for (m in 0 until 32) {
            val t = -loose * (m + 1) / 4
            val cm = cos(t)
            val sm = sin(t)
            wideAlong[m] = along[m] * cm + across[m] * sm
            wideAcross[m] = across[m] * cm - along[m] * sm
        }
        // They are the first eight with their odd chips the other way round.
        for (r in 0 until 8) {
            var even = 0f
            var odd = 0f
            for (m in 32 * r until 32 * r + 32 step 2) { even += rows[m] * along[m and 31]; odd += rows[m + 1] * along[(m and 31) + 1] }
            stand[r] = even + odd
            if (wide) {
                even = 0f
                odd = 0f
                for (m in 32 * r until 32 * r + 32 step 2) { even += rows[m] * wideAlong[m and 31]; odd += rows[m + 1] * wideAlong[(m and 31) + 1] }
            }
            stand[r + 8] = even - odd
        }
        var b1 = 0
        var b2 = -1
        for (r in 1 until 16) if (stand[r] > stand[b1]) { b2 = b1; b1 = r } else if (b2 < 0 || stand[r] > stand[b2]) b2 = r
        first[count] = b1
        second[count] = b2
        gap[count] = stand[b1] - stand[b2]
        count++
        stood += stand[b1]
        heard += energy(i, SYMBOL)
        var off = 0f
        val straight = wide && b1 >= 8
        val side = if (straight) wideAcross else across
        for (m in 0 until 32) off += rows[32 * b1 + m] * side[m]
        at -= (CLOCK * early(32 * b1, late, c, s) / (stand[b1] + 1e-20f)).coerceIn(-0.25f, 0.25f)
        // The phase from the symbols so far, the last ones most, and the carrier after it, slowly.
        val entry = entry(b1, before)
        val turned = loose * (mid[b1] + entry + if (straight) 33 / 8f else 0f)
        val cm = cos(turned)
        val sm = sin(turned)
        val r = KEEP * ref + stand[b1] * cm + off * sm
        off = off * cm - stand[b1] * sm
        val miss = off / (sqrt((r - KEEP * ref) * (r - KEEP * ref) + off * off) + 1e-20f)
        drift += LOOP * miss
        loose += LOOSE * miss * counted / 64
        before = b1
        counted = net[b1] + entry
        val x = drift + loose * counted
        val nr = a * r - b * off
        val ni = a * off + b * r
        val sx = sin(x)
        val cx = cos(x)
        val sr = stepR * cx - stepI * sx
        val si = stepI * cx + stepR * sx
        refR = nr * sr - ni * si
        refI = nr * si + ni * sr
        return true
    }

    /** How early the last symbol came, its chips those from [row] on: they are held against the slope of their half sine, along the phase [c], [s]. */
    private fun early(row: Int, late: Int, c: Float, s: Float): Float {
        var t = 0f
        for (m in 0 until 32) {
            var r = 0f
            var q = 0f
            for (j in 0 until 4) { r += slope[4 * late + j] * offR[2 * m + j]; q += slope[4 * late + j] * offI[2 * m + j] }
            t += rows[row + m] * (if (m and 1 == 0) r * c + q * s else q * c - r * s)
        }
        return t
    }

    // ---- The frame ----
    private val psdu = ByteArray(127)
    private val weak = IntArray(WEAK)
    private val cost = FloatArray(SETS.size)
    private val recent = ArrayDeque<Pair<Long, Int>>()

    /** Frames whose FCS passed only once their least clear symbols were mended. */
    @Volatile var mended = 0; private set

    /** Frames received with a good FCS. */
    @Volatile var frames = 0; private set

    private fun pack(i: Int) { psdu[i] = (first[2 + 2 * i] or (first[3 + 2 * i] shl 4)).toByte() }

    private fun fcsOk(length: Int) =
        Zigbee.crc16(psdu, length - 2) == ((psdu[length - 2].toInt() and 0xFF) or ((psdu[length - 1].toInt() and 0xFF) shl 8))

    /**
     * Gives up to three of the [WEAK] least clear symbols their runner-up, the sets that cost the least first, until the FCS passes: with
     * [TRIES] sets a frame too weak to be read comes out wrong once in 5000 (16 bits, 13 checks).
     */
    private fun mend(length: Int): Boolean {
        if (!SoftMend.enabled) return false
        for (n in 0 until WEAK) {
            weak[n] = -1
            for (j in 2 until total) if ((weak[n] < 0 || gap[j] < gap[weak[n]]) && (0 until n).none { weak[it] == j }) weak[n] = j
        }
        for (s in SETS.indices) { cost[s] = 0f; for (n in 0 until WEAK) if (SETS[s] shr n and 1 == 1) cost[s] += gap[weak[n]] }
        repeat(TRIES) {
            var s = 0
            for (n in 1 until SETS.size) if (cost[n] < cost[s]) s = n
            cost[s] = Float.MAX_VALUE
            swap(SETS[s])
            if (fcsOk(length)) return true
            swap(SETS[s])
        }
        return false
    }

    private fun swap(set: Int) {
        for (n in 0 until WEAK) if (set shr n and 1 == 1) {
            val j = weak[n]
            val r = first[j]
            first[j] = second[j]
            second[j] = r
            pack((j - 2) / 2)
        }
    }

    private fun emit(psdu: ByteArray, level: Float) {
        SdrHealth.good()
        // The same frame sent again within 10 ms (its acknowledgement was lost) is one frame.
        val h = psdu.contentHashCode()
        val now = base + at.toInt()
        while (recent.isNotEmpty() && now - recent.first().first > 40_000) recent.removeFirst()
        if (recent.any { it.second == h }) return
        recent.addLast(now to h)
        val f = Zigbee.parse(psdu) ?: return
        frames++
        onFrame(ZigbeeHeard(f, psdu, channel, 10 * log10(maxOf(1e-3f, level / maxOf(noise, 1e-6f * level)).toDouble())))
    }

    companion object {
        const val SAMPLE_RATE = 4_000_000
        private const val SYMBOL = 64
        private const val PREAMBLE = 8 * SYMBOL
        /** Symbols known beforehand: the preamble and the delimiter. */
        private const val KNOWN = 10
        private const val TAPS = 15
        /** Samples taken at once, and those kept: the longest frame (266 symbols) may wait for another one to be over. */
        private const val CHUNK = 4096
        private const val SIZE = 32_768
        private const val HEAD = 2 * PREAMBLE
        /** The radio's offset is a mean over 25 ms. */
        private const val DC_SAMPLES = 100_000
        private const val GROUP = 256
        /**
         * The finder: 2.7 times what noise adds up to over the 248 turns of a preamble (19 000 times a second in noise), then 3.5 times once the
         * turns are weighed (330 times): lower, the false starts cost more than they bring; higher, weak preambles go. Starts within [NEAR] samples are one.
         */
        private const val FOUND = 42
        private const val CLEAR = 0.157f
        private const val NEAR = 96
        /** Symbols the finder may be early or late by; samples looked at before the preamble's end and after it. */
        private const val SHIFTS = 3
        private const val BACK = PREAMBLE + SHIFTS * SYMBOL + 8
        private const val AHEAD = (KNOWN - 8 + SHIFTS) * SYMBOL + 8
        /** Share of the power the known symbols' waveform must explain (0.2 for a frame just strong enough to be read), and that the symbols read must. */
        private const val LIKE = 0.08f
        private const val SHARE = 0.1f
        /** What is kept of the phase from one symbol to the next, and how fast the carrier follows it. */
        private const val KEEP = 0.9f
        private const val LOOP = 0.02f
        /** Share of a symbol's lead or lag that moves the next ones: 100 ppm of clock leave them 0.13 samples behind. */
        private const val CLOCK = 0.05f
        /** How fast what the sender's quarters of a turn miss by follows the symbols; what it mostly is, and from where on it blurs a symbol by itself (radians). */
        private const val LOOSE = 0.1f
        private const val USUAL = 0.03f
        private const val WIDE = 0.05f
        private const val WEAK = 8
        private const val TRIES = 12
        private const val WAIT = -1
        /** The sets of one to three among eight. */
        private val SETS = (1 until (1 shl WEAK)).filter { Integer.bitCount(it) <= 3 }.toIntArray()
    }
}
