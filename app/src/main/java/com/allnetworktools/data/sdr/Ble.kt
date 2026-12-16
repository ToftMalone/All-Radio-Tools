package com.allnetworktools.data.sdr

import com.allnetworktools.data.Ad
import com.allnetworktools.data.AdStructure
import com.allnetworktools.data.BleAddrKind
import kotlin.math.abs
import kotlin.math.log10

/**
 * Bluetooth Low Energy as it goes over the air (Core 5.x, Vol 6 Part B), what a radio hears on an advertising channel:
 * 1 Mbit/s GFSK, an alternating preamble, the advertising access address 0x8E89BED6, then the PDU and its CRC-24
 * (preset 0x555555), both whitened by the channel's x^7 + x^4 + 1 sequence. Every field goes least significant bit first.
 */
object BleLink {
    const val ADV_AA = 0x8E89BED6.toInt()
    const val ADV_CRC_INIT = 0x555555

    // PDU types on the primary advertising channels.
    const val ADV_IND = 0
    const val ADV_DIRECT_IND = 1
    const val ADV_NONCONN_IND = 2
    const val SCAN_REQ = 3
    const val SCAN_RSP = 4
    const val CONNECT_IND = 5
    const val ADV_SCAN_IND = 6
    const val ADV_EXT_IND = 7

    val ADV_CHANNELS = listOf(37, 38, 39)

    fun channelHz(ch: Int): Long = when (ch) {
        37 -> 2_402_000_000L
        38 -> 2_426_000_000L
        39 -> 2_480_000_000L
        in 0..10 -> 2_404_000_000L + 2_000_000L * ch
        in 11..36 -> 2_428_000_000L + 2_000_000L * (ch - 11)
        else -> throw IllegalArgumentException("BLE channel $ch")
    }

    /**
     * The whitening sequence of [channel], [count] bits in air order. The register's position 0 starts at 1 and
     * positions 1 to 6 hold the channel index, most significant bit first; each bit sent is position 6, which is fed back
     * into position 0 and into position 4.
     */
    fun whitening(channel: Int, count: Int): ByteArray {
        // Bit k + 1 of r is position k.
        var r = ((Integer.reverse(channel) ushr 24) and 0xFC) or 2
        return ByteArray(count) {
            val out = (r ushr 7) and 1
            if (out != 0) r = r xor 0x11
            r = (r shl 1) and 0xFF
            out.toByte()
        }
    }

    /** CRC-24 (x^24 + x^10 + x^9 + x^6 + x^4 + x^3 + x + 1) of [n] bytes from [from]: the register, position 23 on top. */
    fun crc24(data: ByteArray, n: Int = data.size, init: Int = ADV_CRC_INIT, from: Int = 0): Int {
        var s = init and 0xFFFFFF
        for (i in from until from + n) {
            var d = data[i].toInt()
            repeat(8) {
                val fb = ((s ushr 23) xor d) and 1
                s = (s shl 1) and 0xFFFFFF
                if (fb != 0) s = s xor 0x00065B
                d = d shr 1
            }
        }
        return s
    }

    /** The CRC as its three bytes follow the PDU: position 23 goes first, and each byte least significant bit first. */
    fun crcBytes(crc: Int): ByteArray {
        val r = Integer.reverse(crc) ushr 8
        return byteArrayOf(r.toByte(), (r ushr 8).toByte(), (r ushr 16).toByte())
    }

    fun crcOk(buf: ByteArray, pduBytes: Int, init: Int = ADV_CRC_INIT): Boolean {
        val c = crcBytes(crc24(buf, pduBytes, init))
        return c[0] == buf[pduBytes] && c[1] == buf[pduBytes + 1] && c[2] == buf[pduBytes + 2]
    }

    /** The preamble and the access address in air order: the preamble alternates and ends opposite the address's first bit. */
    fun syncBits(aa: Int = ADV_AA): ByteArray = ByteArray(40) { i -> if (i < 8) (((aa and 1) + i) and 1).toByte() else ((aa ushr (i - 8)) and 1).toByte() }

    /** A whole packet's air bits: sync, then the PDU and its CRC whitened for [channel] (tests, and a transmitter). */
    fun airBits(pdu: ByteArray, channel: Int, crcInit: Int = ADV_CRC_INIT): ByteArray {
        val all = pdu + crcBytes(crc24(pdu, pdu.size, crcInit))
        val w = whitening(channel, all.size * 8)
        return syncBits() + ByteArray(all.size * 8) { i -> (((all[i / 8].toInt() ushr (i % 8)) and 1) xor w[i].toInt()).toByte() }
    }

    /** A PDU: the two header bytes then [payload]. */
    fun pdu(type: Int, payload: ByteArray, txRandom: Boolean = false, rxRandom: Boolean = false, chSel: Boolean = false): ByteArray =
        byteArrayOf((type or (if (chSel) 0x20 else 0) or (if (txRandom) 0x40 else 0) or (if (rxRandom) 0x80 else 0)).toByte(), payload.size.toByte()) + payload

    fun addrBytes(a: Long) = ByteArray(6) { (a ushr (8 * it)).toByte() }

    fun addr(p: ByteArray, at: Int): Long {
        var v = 0L
        for (i in 5 downTo 0) v = (v shl 8) or (p[at + i].toLong() and 0xFF)
        return v
    }

    fun addrText(a: Long) = (5 downTo 0).joinToString(":") { "%02X".format((a ushr (8 * it)) and 0xFF) }

    /** What a random address is, from its two top bits; a public one is the maker's own. */
    fun addrKind(a: Long, random: Boolean): BleAddrKind = if (!random) BleAddrKind.Public else when (((a ushr 46) and 3).toInt()) {
        1 -> BleAddrKind.Resolvable
        0 -> BleAddrKind.NonResolvable
        else -> BleAddrKind.Static
    }

    /** Whether a PDU of [type] may be [len] bytes long on an advertising channel. */
    fun plausible(type: Int, len: Int) = when (type) {
        ADV_IND, ADV_NONCONN_IND, ADV_SCAN_IND, SCAN_RSP -> len in 6..37
        ADV_DIRECT_IND, SCAN_REQ -> len == 12
        CONNECT_IND -> len == 34
        ADV_EXT_IND -> len in 1..255
        else -> false
    }

    fun parse(pdu: ByteArray): BleAdvPdu? {
        if (pdu.size < 2) return null
        val h = pdu[0].toInt() and 0xFF
        val type = h and 0x0F
        val len = pdu[1].toInt() and 0xFF
        if (pdu.size < 2 + len || !plausible(type, len)) return null
        val p = pdu.copyOfRange(2, 2 + len)
        val tx = h and 0x40 != 0
        val rx = h and 0x80 != 0
        return when (type) {
            ADV_IND, ADV_NONCONN_IND, ADV_SCAN_IND, SCAN_RSP ->
                BleAdvPdu(type, tx, rx, addr(p, 0), null, Ad.parse(p.copyOfRange(6, p.size)))
            ADV_DIRECT_IND -> BleAdvPdu(type, tx, rx, addr(p, 0), addr(p, 6))
            SCAN_REQ -> BleAdvPdu(type, tx, rx, addr(p, 0), addr(p, 6))
            CONNECT_IND -> BleAdvPdu(type, tx, rx, addr(p, 0), addr(p, 6), connect = connect(p, 12))
            ADV_EXT_IND -> {
                val ext = extHeader(p) ?: return null
                BleAdvPdu(type, tx, rx, ext.advA, ext.targetA, ext = ext)
            }
            else -> null
        }
    }

    private fun u16(p: ByteArray, at: Int) = (p[at].toInt() and 0xFF) or ((p[at + 1].toInt() and 0xFF) shl 8)

    private fun connect(p: ByteArray, at: Int): BleConnect {
        val aa = u16(p, at) or (u16(p, at + 2) shl 16)
        val crcInit = u16(p, at + 4) or ((p[at + 6].toInt() and 0xFF) shl 16)
        var map = 0L
        for (i in 4 downTo 0) map = (map shl 8) or (p[at + 16 + i].toLong() and 0xFF)
        val last = p[at + 21].toInt() and 0xFF
        return BleConnect(aa, crcInit, p[at + 7].toInt() and 0xFF, u16(p, at + 8), u16(p, at + 10), u16(p, at + 12), u16(p, at + 14), map and 0x1F_FFFF_FFFFL, last and 0x1F, last ushr 5)
    }

    /** The common extended advertising payload format (Vol 6 Part B 2.3.4): what an ADV_EXT_IND tells of its advert. */
    fun extHeader(p: ByteArray): BleExtHeader? {
        val hl = p[0].toInt() and 0x3F
        val mode = (p[0].toInt() ushr 6) and 3
        if (1 + hl > p.size) return null
        if (hl == 0) return BleExtHeader(mode, null, null, null, null, null, null)
        val f = p[1].toInt() and 0xFF
        var o = 2
        val end = 1 + hl
        fun take(n: Int): Int? = if (o + n <= end) o.also { o += n } else null
        val advA = if (f and 0x01 != 0) take(6)?.let { addr(p, it) } ?: return null else null
        val targetA = if (f and 0x02 != 0) take(6)?.let { addr(p, it) } ?: return null else null
        if (f and 0x04 != 0) take(1) ?: return null
        val adi = if (f and 0x08 != 0) take(2)?.let { u16(p, it) } ?: return null else null
        var auxChannel: Int? = null
        var auxUs: Int? = null
        if (f and 0x10 != 0) {
            val a = take(3) ?: return null
            val v = (p[a].toInt() and 0xFF) or ((p[a + 1].toInt() and 0xFF) shl 8) or ((p[a + 2].toInt() and 0xFF) shl 16)
            auxChannel = v and 0x3F
            auxUs = ((v ushr 8) and 0x1FFF) * (if (v and 0x80 != 0) 300 else 30)
        }
        if (f and 0x20 != 0) take(18) ?: return null
        val txPower = if (f and 0x40 != 0) take(1)?.let { p[it].toInt() } ?: return null else null
        return BleExtHeader(mode, advA, targetA, adi, auxChannel, auxUs, txPower)
    }
}

/** The link a CONNECT_IND sets up (its LLData). */
class BleConnect(
    val accessAddress: Int,
    val crcInit: Int,
    val winSize: Int,
    val winOffset: Int,
    val intervalUnits: Int,
    val latency: Int,
    val timeoutUnits: Int,
    /** One bit per data channel 0 to 36 that the link may use. */
    val channelMap: Long,
    val hop: Int,
    val sca: Int,
) {
    val intervalMs get() = intervalUnits * 1.25
    val timeoutMs get() = timeoutUnits * 10
    val channels get() = java.lang.Long.bitCount(channelMap)
}

/** What an ADV_EXT_IND carries: where the advert's data follows (a secondary channel), and who sends it when told. */
class BleExtHeader(
    /** 0: neither connectable nor scannable, 1: connectable, 2: scannable. */
    val mode: Int,
    val advA: Long?,
    val targetA: Long?,
    val adi: Int?,
    val auxChannel: Int?,
    val auxOffsetUs: Int?,
    val txPower: Int?,
)

/**
 * An advertising channel PDU. [sender] sent it (the advertiser, or the scanner of a SCAN_REQ, the initiator of a
 * CONNECT_IND) and [peer] is the other end when it names one; [senderRandom] and [peerRandom] are the TxAdd and RxAdd bits.
 */
class BleAdvPdu(
    val type: Int,
    val senderRandom: Boolean,
    val peerRandom: Boolean,
    val sender: Long?,
    val peer: Long?,
    val ads: List<AdStructure> = emptyList(),
    val connect: BleConnect? = null,
    val ext: BleExtHeader? = null,
) {
    /** An advertiser's own advert (not a scan response, a scan request or a connection request). */
    val isAdvert get() = type == BleLink.ADV_IND || type == BleLink.ADV_DIRECT_IND || type == BleLink.ADV_NONCONN_IND || type == BleLink.ADV_SCAN_IND || type == BleLink.ADV_EXT_IND
}

/** A packet with a good CRC. [atUs] is when its access address ended, on the sample clock. */
class BlePacket(val pdu: ByteArray, val channel: Int, val levelDb: Float, val snrDb: Float, val cfoHz: Float, val atUs: Long, val mended: Int)

/**
 * 1 Mbit/s GFSK at 4 MS/s, the channel centred. A 15-tap filter keeps the channel (about ±0.7 MHz), the phase turn between
 * samples summed over a bit gives a soft value for each of the four sample phases; each phase's hard bits, against the
 * power-weighted mean turn of the last 32 bits (the carrier offset), look for the access address (3 errors allowed, either
 * IQ orientation). On a match the bit amplitude and the carrier offset are fitted to the 32 known bits, the header is
 * read and dewhitened to learn the length, then the PDU and CRC; a CRC that fails is mended from the bits' margins.
 */
class BleReceiver(val channel: Int, private val onPacket: (BlePacket) -> Unit) {
    private val white = BleLink.whitening(channel, MAX_BITS)
    private val aaSign = FloatArray(32) { if ((BleLink.ADV_AA ushr it) and 1 == 1) 1f else -1f }

    private var k = 0L
    private var dcR = 0.0
    private var dcI = 0.0
    private val nt = 15
    private val taps = FloatArray(nt).also { t ->
        // ±720 kHz: the GFSK main lobe and a carrier offset of up to some 180 kHz pass; measured against wider and narrower.
        val fc = 0.18
        val v = DoubleArray(nt) { i ->
            val m = i - (nt - 1) / 2.0
            (if (m == 0.0) 2 * fc else kotlin.math.sin(2 * Math.PI * fc * m) / (Math.PI * m)) * (0.54 - 0.46 * kotlin.math.cos(2 * Math.PI * i / (nt - 1)))
        }
        val s = v.sum()
        for (i in 0 until nt) t[i] = (v[i] / s).toFloat()
    }
    private val hr = FloatArray(2 * nt)
    private val hi = FloatArray(2 * nt)
    private var hp = 0
    private var pr = 0f
    private var pi = 0f
    private var pp = 0f
    private val dLast = FloatArray(SPS)
    private var dsum = 0f
    private val dRing = FloatArray(RING)
    private val pRing = FloatArray(RING)
    private val wRing = FloatArray(32 * SPS)
    private val qRing = FloatArray(32 * SPS)
    private var wPos = 0
    private var sumW = 0.0
    private var sumQ = 0.0
    private var noise = 0.0
    private val regs = IntArray(SPS)
    private val active = ArrayList<Collector>()
    private val recent = ArrayDeque<LongArray>()

    /** Packets with a good CRC, and access addresses matched. */
    var packets = 0
        private set
    var syncs = 0
        private set

    fun reset() {
        k = 0; dcR = 0.0; dcI = 0.0; hp = 0; pr = 0f; pi = 0f; pp = 0f; dsum = 0f; wPos = 0; sumW = 0.0; sumQ = 0.0; noise = 0.0
        hr.fill(0f); hi.fill(0f); dLast.fill(0f); dRing.fill(0f); pRing.fill(0f); wRing.fill(0f); qRing.fill(0f); regs.fill(0)
        active.clear(); recent.clear()
    }

    private inner class Collector(val slot: Int, val pol: Float, val bias: Float, val amp: Float, val atK: Long, val level: Double, val cfoHz: Float) {
        val bits = ByteArray(MAX_BITS)
        val margin = FloatArray(MAX_BITS)
        var n = 0
        var total = -1
        var done = false

        fun push(d: Float) {
            val v = pol * (d - bias)
            bits[n] = ((if (v > 0) 1 else 0) xor white[n].toInt()).toByte()
            margin[n] = abs(v) / amp
            n++
            if (n == 16) {
                val type = bits[0] + 2 * bits[1] + 4 * bits[2] + 8 * bits[3]
                var len = 0
                for (i in 0 until 8) len = len or (bits[8 + i].toInt() shl i)
                if (!BleLink.plausible(type, len)) { done = true; return }
                total = 16 + 8 * len + 24
            }
            if (n == total) { done = true; finish() }
        }

        private fun finish() {
            val pduBytes = total / 8 - 3
            val buf = ByteArray(pduBytes + 3)
            fun check(): Boolean { SoftMend.packLsb(bits, 0, buf, pduBytes + 3); return BleLink.crcOk(buf, pduBytes) }
            var mended = 0
            if (!check()) {
                // The length was read, not checked by anything: it is not to be flipped.
                for (i in 8 until 16) margin[i] = Float.MAX_VALUE
                mended = SoftMend.mend(bits, margin, 0, total, SoftMend.Gate.Synced) { check() }
                if (mended == 0) return
            }
            val pdu = buf.copyOf(pduBytes)
            val h = pdu.contentHashCode().toLong()
            while (recent.isNotEmpty() && atK - recent.first()[0] > 8_000) recent.removeFirst()
            if (recent.any { it[1] == h && abs(it[0] - atK) < 8 }) return
            recent.addLast(longArrayOf(atK, h))
            packets++
            SdrHealth.good()
            val snr = 10 * log10(maxOf(1e-3, level / maxOf(noise, 1e-12)))
            onPacket(BlePacket(pdu, channel, (10 * log10(maxOf(level, 1e-12))).toFloat(), snr.toFloat(), cfoHz, atK / SPS, mended))
        }
    }

    /** Complex samples at 4 MS/s with the channel at zero, full scale 1. */
    fun feed(re: FloatArray, im: FloatArray, count: Int) {
        for (i in 0 until count) {
            val a = if (k < 10_000) 1.0 / (k + 1) else 1e-4
            dcR += a * (re[i] - dcR); dcI += a * (im[i] - dcI)
            val ur = (re[i] - dcR).toFloat()
            val ui = (im[i] - dcI).toFloat()
            hr[hp] = ur; hr[hp + nt] = ur; hi[hp] = ui; hi[hp + nt] = ui
            hp = (hp + 1) % nt
            var xr = 0f
            var xi = 0f
            for (j in 0 until nt) { xr += taps[j] * hr[hp + j]; xi += taps[j] * hi[hp + j] }
            val p = xr * xr + xi * xi
            val cross = xi * pr - xr * pi
            // The sine of the phase turn, bounded so that the silence between packets cannot swamp anything.
            val d = (cross / ((p + pp) * 0.5f + 1e-12f)).coerceIn(-1f, 1f)
            pr = xr; pi = xi; pp = p
            if (k < 4_000) noise += (p - noise) / (k + 1) else if (p < 2 * noise) noise += 2e-4 * (p - noise) else noise += 2e-6 * (p - noise)
            val slot = (k and 3).toInt()
            dsum += d - dLast[slot]; dLast[slot] = d
            val r = (k and (RING - 1).toLong()).toInt()
            dRing[r] = dsum; pRing[r] = p
            sumW += cross - wRing[wPos]; wRing[wPos] = cross
            sumQ += p - qRing[wPos]; qRing[wPos] = p
            wPos = (wPos + 1) % wRing.size
            if (active.isNotEmpty()) {
                for (c in active) if (c.slot == slot) c.push(dsum)
                active.removeAll { it.done }
            }
            val bias = (sumW / maxOf(sumQ, 1e-12) * SPS).toFloat()
            val reg = (regs[slot] ushr 1) or ((if (dsum > bias) 1 else 0) shl 31)
            regs[slot] = reg
            val e = Integer.bitCount(reg xor BleLink.ADV_AA)
            if (e <= AA_ERRORS) start(slot, 1f) else if (32 - e <= AA_ERRORS) start(slot, -1f)
            k++
        }
    }

    /** Signed 8-bit IQ pairs, as the radios give them. */
    fun feed(buf: ByteArray, len: Int, re: FloatArray, im: FloatArray) {
        var off = 0
        while (off + 1 < len) {
            val m = minOf(re.size, (len - off) / 2)
            for (i in 0 until m) { re[i] = buf[off + 2 * i] / 128f; im[i] = buf[off + 2 * i + 1] / 128f }
            feed(re, im, m)
            off += 2 * m
        }
    }

    /** The access address just matched on [slot]: fit the bit amplitude and the offset to it, then read what follows. */
    private fun start(slot: Int, pol: Float) {
        if (active.size >= 16 || k < 32 * SPS) return
        var sds = 0.0
        var sd = 0.0
        var ss = 0.0
        var lv = 0.0
        val ring = dRing
        for (j in 0 until 32) {
            val r = ((k - SPS * (31 - j)) and (RING - 1).toLong()).toInt()
            val s = pol * aaSign[j]
            val d = ring[r]
            sds += d * s; sd += d; ss += s
        }
        for (j in 0 until 32 * SPS) lv += pRing[((k - j) and (RING - 1).toLong()).toInt()]
        val nn = 32.0
        val det = nn * nn - ss * ss
        val amp = (sds * nn - sd * ss) / det
        val c = (sd * nn - sds * ss) / det
        if (amp <= 0) return
        var res = 0.0
        for (j in 0 until 32) {
            val r = ((k - SPS * (31 - j)) and (RING - 1).toLong()).toInt()
            val e = ring[r] - amp * pol * aaSign[j] - c
            res += e * e
        }
        // Noise that happened to match leaves the bits barely above their spread; a packet's stand well clear.
        if (amp * amp < 3 * res / nn) return
        syncs++
        // The mean turn per sample is the carrier offset; an inverted IQ turns it round.
        val cfo = (c / SPS * SAMPLE_RATE / (2 * Math.PI) * pol).toFloat()
        active += Collector(slot, pol, c.toFloat(), amp.toFloat(), k, lv / (32 * SPS), cfo)
    }

    companion object {
        const val SAMPLE_RATE = 4_000_000
        const val SPS = 4
        const val AA_ERRORS = 3
        const val MAX_BITS = 16 + 255 * 8 + 24
        private const val RING = 256
    }
}

data class BleDevice(
    val address: Long,
    val random: Boolean,
    val kind: BleAddrKind,
    val ads: List<AdStructure>,
    val name: String?,
    /** A bit per PDU type heard from it. */
    val types: Int,
    val packets: Int,
    val levelDb: Float,
    val firstMs: Long,
    val lastMs: Long,
    /** Its advertising interval, from the shortest gap between its adverts on this channel. */
    val intervalMs: Int?,
    /** How many devices asked it for more (scan requests). */
    val scanners: Int,
    /** Whom its directed adverts call. */
    val target: Long?,
) {
    val connectable get() = types and ((1 shl BleLink.ADV_IND) or (1 shl BleLink.ADV_DIRECT_IND)) != 0
}

data class BleScanner(val address: Long, val random: Boolean, val kind: BleAddrKind, val requests: Int, val targets: Int, val levelDb: Float, val lastMs: Long)

data class BleConnection(val atMs: Long, val initiator: Long, val initiatorRandom: Boolean, val advertiser: Long, val advertiserRandom: Boolean, val params: BleConnect, val levelDb: Float)

data class BleAlert(val kind: Kind, val firstMs: Long, val lastMs: Long, val count: Int) {
    enum class Kind { ApplePopups, FastPairPopups, SwiftPairPopups, AdvertFlood }
}

/**
 * Everything heard on an advertising channel, by device: adverts and scan responses (merged), who scans whom, the
 * connections set up, and the floods of pairing pop-ups that tools such as a Flipper Zero send from ever new addresses
 * (Apple proximity pairing and nearby actions, Google Fast Pair, Microsoft Swift Pair) or a mere flood of new devices.
 */
class BleWatch {
    private class Dev(val address: Long, val random: Boolean) {
        val ads = LinkedHashMap<String, AdStructure>()
        var types = 0
        var packets = 0
        var level = -99f
        var firstMs = 0L
        var lastMs = 0L
        var lastAdvUs = -1L
        val gaps = ArrayDeque<Long>()
        val scanners = HashSet<Long>()
        var target: Long? = null
    }

    private class Scan(val address: Long, val random: Boolean) {
        var requests = 0
        val targets = HashSet<Long>()
        /** Targets beyond [MAX_TARGETS], not kept: one bit per hashed address, so a repeat is not counted twice. */
        var moreTargets: LongArray? = null

        fun addMore(tk: Long) {
            val bits = moreTargets ?: LongArray(OVERFLOW_BITS / 64).also { moreTargets = it }
            // SplitMix64 finaliser: random-like spread, which linear counting assumes.
            var z = tk + -0x61c8864680b583ebL
            z = (z xor (z ushr 30)) * -0x40a7b892e31b1a47L
            z = (z xor (z ushr 27)) * -0x6b2fb644ecceee15L
            z = z xor (z ushr 31)
            val h = (z ushr (64 - OVERFLOW_LOG2)).toInt()
            bits[h ushr 6] = bits[h ushr 6] or (1L shl (h and 63))
        }

        /** Distinct targets beyond the kept ones, estimated by linear counting on the bitmap. */
        fun moreCount(): Int {
            val bits = moreTargets ?: return 0
            val empty = OVERFLOW_BITS - bits.sumOf { java.lang.Long.bitCount(it) }
            val m = OVERFLOW_BITS.toDouble()
            return Math.round(m * Math.log(m / maxOf(empty, 1))).toInt()
        }
        var level = -99f
        var lastMs = 0L
    }

    private val devs = LinkedHashMap<Long, Dev>()
    private val scans = LinkedHashMap<Long, Scan>()
    private val conns = ArrayDeque<BleConnection>()
    private val alerts = LinkedHashMap<BleAlert.Kind, BleAlert>()
    private val popups = BleAlert.Kind.entries.associateWith { ArrayDeque<Pair<Long, Long>>() }
    var packets = 0
        private set

    private fun key(a: Long, random: Boolean) = a or (if (random) 1L shl 48 else 0L)

    fun clear() {
        devs.clear(); scans.clear(); conns.clear(); alerts.clear(); popups.values.forEach { it.clear() }; packets = 0
    }

    fun packet(p: BleAdvPdu, levelDb: Float, atUs: Long, nowMs: Long) {
        packets++
        when (p.type) {
            BleLink.SCAN_REQ -> {
                val from = p.sender ?: return
                val sk = key(from, p.senderRandom)
                if (sk !in scans && scans.size >= MAX_DEVICES) scans.entries.minByOrNull { it.value.lastMs }?.let { scans.remove(it.key) }
                val s = scans.getOrPut(sk) { Scan(from, p.senderRandom) }
                s.requests++; s.level = levelDb; s.lastMs = nowMs
                p.peer?.let { t ->
                    val tk = key(t, p.peerRandom)
                    if (s.targets.size < MAX_TARGETS) s.targets += tk else if (tk !in s.targets) s.addMore(tk)
                    devs[tk]?.scanners?.let { if (it.size < MAX_TARGETS) it += sk }
                }
                return
            }
            BleLink.CONNECT_IND -> {
                val c = p.connect ?: return
                conns.addFirst(BleConnection(nowMs, p.sender ?: return, p.senderRandom, p.peer ?: return, p.peerRandom, c, levelDb))
                while (conns.size > 50) conns.removeLast()
                return
            }
        }
        val a = p.sender ?: return
        val k = key(a, p.senderRandom)
        val fresh = k !in devs
        val d = devs.getOrPut(k) { Dev(a, p.senderRandom).also { it.firstMs = nowMs } }
        d.types = d.types or (1 shl p.type)
        d.packets++
        d.level = levelDb
        d.lastMs = nowMs
        if (p.ads.isNotEmpty()) Ad.merge(d.ads, p.ads)
        if (p.type == BleLink.ADV_DIRECT_IND) d.target = p.peer
        if (p.isAdvert) {
            val gap = atUs - d.lastAdvUs
            // Adverts come every interval plus a random 0 to 10 ms: the shortest gap is the interval.
            if (d.lastAdvUs >= 0 && gap in 15_000L..12_000_000L) { d.gaps.addLast(gap); if (d.gaps.size > 16) d.gaps.removeFirst() }
            d.lastAdvUs = atUs
        }
        popup(p, k, nowMs, fresh)
        if (devs.size > MAX_DEVICES) devs.entries.minByOrNull { it.value.lastMs }?.let { devs.remove(it.key) }
    }

    /** Pairing pop-ups from many addresses at once, or a flood of new ones. */
    private fun popup(p: BleAdvPdu, k: Long, nowMs: Long, fresh: Boolean) {
        val kinds = ArrayList<BleAlert.Kind>(2)
        if (p.ads.isNotEmpty()) {
            val m = Ad.manufacturer(p.ads)
            val apple = m[0x004C]
            if (apple != null && apple.isNotEmpty() && (apple[0].toInt() == 0x07 || apple[0].toInt() == 0x0F)) kinds += BleAlert.Kind.ApplePopups
            val ms = m[0x0006]
            if (ms != null && ms.size >= 2 && ms[0].toInt() == 0x03 && ms[1].toInt() == 0x00) kinds += BleAlert.Kind.SwiftPairPopups
            // Fast Pair's discoverable advert: the 24-bit model id alone.
            if (Ad.serviceData(p.ads)[0xFE2C]?.size == 3) kinds += BleAlert.Kind.FastPairPopups
        }
        if (fresh) kinds += BleAlert.Kind.AdvertFlood
        for (kind in kinds) {
            val q = popups.getValue(kind)
            q.addLast(nowMs to k)
            while (q.isNotEmpty() && nowMs - q.first().first > WINDOW_MS) q.removeFirst()
            val n = q.map { it.second }.distinct().size
            if (n >= (if (kind == BleAlert.Kind.AdvertFlood) FLOOD_NEW else POPUP_ADDRESSES)) {
                val old = alerts[kind]
                alerts[kind] = BleAlert(kind, old?.firstMs ?: nowMs, nowMs, maxOf(n, old?.count ?: 0))
            }
        }
    }

    fun devices(): List<BleDevice> = devs.values.map { d ->
        val list = d.ads.values.toList()
        BleDevice(
            d.address, d.random, BleLink.addrKind(d.address, d.random), list, Ad.name(list), d.types, d.packets, d.level, d.firstMs, d.lastMs,
            d.gaps.minOrNull()?.let { ((it + 500) / 1000).toInt() }, d.scanners.size, d.target,
        )
    }

    fun scanners(): List<BleScanner> = scans.values.map { BleScanner(it.address, it.random, BleLink.addrKind(it.address, it.random), it.requests, it.targets.size + it.moreCount(), it.level, it.lastMs) }

    fun connections(): List<BleConnection> = conns.toList()

    fun alerts(): List<BleAlert> = alerts.values.sortedByDescending { it.lastMs }

    companion object {
        const val WINDOW_MS = 10_000L
        /** Different addresses sending pairing pop-ups within the window. */
        const val POPUP_ADDRESSES = 6
        /** New devices within the window. */
        const val FLOOD_NEW = 40
        /** Devices and scanners kept: an advert or scan-request spam brings thousands of made-up addresses. */
        const val MAX_DEVICES = 2_000
        /** Targets kept per scanner, and scanners per device. */
        const val MAX_TARGETS = 64
        private const val OVERFLOW_LOG2 = 11
        /** Bits of the per-scanner bitmap counting targets beyond [MAX_TARGETS] (256 bytes). */
        private const val OVERFLOW_BITS = 1 shl OVERFLOW_LOG2
    }
}
