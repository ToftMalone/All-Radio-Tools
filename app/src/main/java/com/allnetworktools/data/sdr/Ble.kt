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
 * 1 Mbit/s GFSK at 4 MS/s, the channel centred. [GfskWatch] finds the bursts by their preamble and access address, on tune or not and with
 * the IQ either way round; [CpmReader] reads them by following the carrier's phase, half a byte beyond the header first, to learn the length,
 * then to the end. An advert whose CRC fails is read once more as long as the longest legacy one, its length may have been misread, and mended
 * with the rows of bits that came closest: half of the 37-byte adverts are read at 5.3 dB Eb/N0, where a discriminator needs 10.2.
 */
class BleReceiver(val channel: Int, private val onPacket: (BlePacket) -> Unit) {
    private val white = BleLink.whitening(channel, MAX_BITS)
    private val sync = BleLink.syncBits()
    private val turned = ByteArray(sync.size) { (1 - sync[it]).toByte() }
    private val exact = CpmReader(SHAPE, hold = 10.0, clock = 0f, stretch = 0.01f)
    /** For the adverts sent with other makers' chips, an nRF24's above all: two thirds of the standard's deviation. */
    private val narrow = CpmReader(CpmShape.gaussian(0.33, 0.5), hold = 10.0, clock = 0f, stretch = 0.01f)
    private var reader = exact
    private val soft = FloatArray(SYNC + MAX_BITS + 1)
    private val buf = ByteArray(MAX_BITS / 8)
    private val watch = GfskWatch(sync, SHAPE, 10, 10f, 0.2f, HEADER, SYNC + MAX_BITS + 1) { read(it) }

    /** Packets with a good CRC, and access addresses matched. */
    var packets = 0
        private set
    var syncs = 0
        private set

    fun reset() = watch.clear()

    /** Bit [i] after the access address, as the sender had it before whitening. */
    private fun bit(w: GfskWatch, i: Int) = reader.symbols[SYNC + i].toInt() xor white[i].toInt() xor (if (w.swapped) 1 else 0)

    /** The bits from the header to the end of the CRC, by the header read; 0 where it cannot be one. */
    private fun length(w: GfskWatch): Int {
        var type = 0; var len = 0
        for (i in 0 until 4) type = type or (bit(w, i) shl i)
        for (i in 0 until 8) len = len or (bit(w, 8 + i) shl i)
        return if (BleLink.plausible(type, len)) 16 + 8 * len + 24 else 0
    }

    private fun read(w: GfskWatch): Int {
        if (w.bits == HEADER) syncs++
        reader = exact
        read(w, 0f)
        var total = length(w)
        // One bit more than the packet's: what follows a bit proves it.
        if (w.bits == HEADER) return if (total > 0) SYNC + total + 1 else LEGACY
        if (total in 1 until w.bits - SYNC + 1 && passes(w, total)) { hand(w, total, 0); return 0 }
        if (w.bits < LEGACY) return LEGACY
        // The reader follows a deviation a tenth off by itself, as far as the standard allows; one a fifth off has to be given to it.
        var best = 0f; var fit = reader.fit
        for (wider in WIDER) { read(w, wider); if (reader.fit > fit) { fit = reader.fit; best = wider } }
        if (best != WIDER.last()) read(w, best)
        total = length(w)
        if (best != 0f && total in 1 until w.bits - SYNC + 1 && passes(w, total)) { hand(w, total, 0); return 0 }
        if (best == WIDER.first()) {
            reader = narrow
            read(w, 0f)
            if (reader.fit > fit) {
                total = length(w)
                if (total in 1 until w.bits - SYNC + 1 && passes(w, total)) { hand(w, total, 0); return 0 }
            } else { reader = exact; read(w, best) }
        }
        // The length may be wrong too: what the bits say has to agree with where the power falls.
        val end = if (w.bits > LEGACY) total else end(w) - SYNC
        var got = 0
        val mended = reader.mend(SYNC, minOf(w.bits, SYNC + end + 2), TRIES) {
            got = length(w)
            got > 0 && got <= w.bits - SYNC && abs(got - end) <= 24 && passes(w, got)
        }
        if (mended > 0) hand(w, got, mended)
        return 0
    }

    private fun read(w: GfskWatch, wider: Float) {
        reader.read(w.re, w.im, w.size, w.at, GfskTape.SPS.toDouble(), w.turn, w.bits, soft, if (w.swapped) turned else sync, trust = SYNC, wider = wider)
    }

    private fun passes(w: GfskWatch, total: Int): Boolean {
        for (b in 0 until total / 8) { var v = 0; for (i in 0 until 8) v = v or (bit(w, 8 * b + i) shl i); buf[b] = v.toByte() }
        return BleLink.crcOk(buf, total / 8 - 3)
    }

    /** The bit at which the burst ends: where the sum of the power, less what lies halfway from the noise to the burst, is the highest. */
    private fun end(w: GfskWatch): Int {
        val from = w.at.toInt() - GfskTape.SPS / 2
        fun sample(bit: Int) = GfskTape.SPS * bit + from
        val middle = (w.power(sample(0), sample(SYNC)) + w.floor) / 2
        // No packet holds less than an address.
        var sum = 0f; var top = 0f; var at = SYNC + 16 + 48 + 24
        for (b in SYNC until LEGACY) {
            for (i in sample(b) until minOf(w.size, sample(b + 1))) sum += w.re[i] * w.re[i] + w.im[i] * w.im[i] - middle
            if (b + 1 <= at) top = sum else if (sum > top) { top = sum; at = b + 1 }
        }
        return at
    }

    private fun hand(w: GfskWatch, total: Int, mended: Int) {
        w.read(SYNC + total)
        packets++
        SdrHealth.good()
        val from = w.at.toInt()
        val level = w.power(from, from + SPS * (SYNC + total)).toDouble()
        val snr = 10 * log10(maxOf(1e-3, level / maxOf(w.floor.toDouble(), 1e-12)))
        // An inverted IQ turns the offset round.
        val cfo = (if (w.swapped) -w.turn else w.turn) * SAMPLE_RATE / (2 * Math.PI)
        val at = (w.time / SPS).toLong() + SYNC
        onPacket(BlePacket(buf.copyOf(total / 8 - 3), channel, (10 * log10(maxOf(level, 1e-12))).toFloat(), snr.toFloat(), cfo.toFloat(), at, mended))
    }

    /** Complex samples at 4 MS/s with the channel at zero, full scale 1. */
    fun feed(re: FloatArray, im: FloatArray, count: Int) = watch.feed(re, im, count)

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

    companion object {
        const val SAMPLE_RATE = 4_000_000
        const val SPS = GfskTape.SPS
        const val MAX_BITS = 16 + 255 * 8 + 24
        private val SHAPE = CpmShape.gaussian(0.5, 0.5)
        /** The other deviations tried, +/-200 and 300 kHz, as what a bit turns beyond the shape's. */
        private val WIDER = floatArrayOf((-0.1 * Math.PI).toFloat(), (0.1 * Math.PI).toFloat())
        /** Preamble and access address; with the header behind them; with the longest legacy packet, 37 bytes, and a bit more. */
        private const val SYNC = 40
        private const val HEADER = SYNC + 16 + 4
        private const val LEGACY = SYNC + 16 + 37 * 8 + 24 + 1
        /** Rows of bits tried against the CRC-24: with the three plain readings, a wrong packet for some 500 000 too weak to be read. */
        private const val TRIES = 30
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
