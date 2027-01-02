package com.allnetworktools.data.sdr

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * HFDL, the HF datalink of airliners over oceans and poles (ARINC 635 / ICAO Doc 9741, as dumphfdl and OnAir read it):
 * 1800 symbol/s PSK, the carrier 1440 Hz above the dial frequency, upper sideband. A burst is a prekey, the A sequence
 * twice, M1 (one of 8 shifts of an m-sequence: the rate and the interleaver), M2, 9 training blocks, then data blocks
 * of 30 symbols each followed by a 15-symbol probe. Data are scrambled, interleaved over 40 rows, rate 1/2 K = 7
 * convolutional code; octets least significant bit first, FCS CRC-16/X.25. Ported from OnAir (GPL-3).
 */
object Hfdl {
    const val BAUD = 1800.0
    const val CARRIER_HZ = 1440.0
    const val PREKEY = 448
    const val A_LEN = 127
    const val M1_LEN = 127
    const val T_LEN = 15
    const val TRAIN = 9
    const val DATA_LEN = 30
    const val BLOCK_LEN = 45
    const val PRE_LEN = 2 * A_LEN + M1_LEN + 15 + TRAIN * T_LEN
    const val RRC_ALPHA = 0.35

    class Rate(val m1: Int, val bps: Int, val bitsPerSym: Int, val quarter: Boolean, val twoSlots: Boolean, val blocks: Int, val colShift: Int)

    val RATES = arrayOf(
        Rate(0, 300, 1, true, false, 72, 17), Rate(1, 600, 1, false, false, 72, 17),
        Rate(2, 1200, 2, false, false, 72, 17), Rate(3, 1800, 3, false, false, 72, 17),
        Rate(4, 300, 1, true, true, 168, 23), Rate(5, 600, 1, false, true, 168, 23),
        Rate(6, 1200, 2, false, true, 168, 23), Rate(7, 1800, 3, false, true, 168, 23),
    )

    fun rate(m1: Int) = RATES[m1.coerceIn(0, 7)]
    fun burstSyms(m1: Int) = PRE_LEN + rate(m1).blocks * BLOCK_LEN
    fun codedBits(m1: Int) = rate(m1).let { it.blocks * DATA_LEN * it.bitsPerSym }
    fun payloadOctets(m1: Int): Int = (codedBits(m1) / (if (rate(m1).quarter) 4 else 2) - 6) / 8

    private val A_OCT = intArrayOf(0x5B, 0xBC, 0x74, 0x57, 0x03, 0xD9, 0x89, 0x39, 0xF2, 0x08, 0xD5, 0x36, 0x94, 0x2C, 0x32, 0xFE)
    private const val M_BASE = "0111011011110100010110010111110001000000110011011000111001110101110000100110000010101011010010010100111100100011010100001111111"
    private val M_SHIFT = intArrayOf(72, 82, 113, 123, 61, 103, 93, 9)
    val T = intArrayOf(1, 1, 1, -1, 1, 1, -1, -1, 1, -1, 1, -1, -1, -1, -1)

    fun aBit(k: Int) = (A_OCT[(k shr 3) and 15] shr (7 - (k and 7))) and 1
    fun mBit(shift: Int, k: Int) = M_BASE[(M_SHIFT[shift and 7] + k % 127) % 127] - '0'

    private val preambles = Array(8) { m ->
        val o = FloatArray(PRE_LEN); var i = 0
        repeat(2) { for (k in 0 until 127) o[i++] = if (aBit(k) != 0) -1f else 1f }
        for (k in 0 until 127) o[i++] = if (mBit(m, k) != 0) -1f else 1f
        for (k in 0 until 15) o[i++] = if (mBit(m, k) != 0) -1f else 1f
        repeat(TRAIN) { for (t in T) o[i++] = t.toFloat() }
        o
    }

    /** The 531 known symbols from A1 to the last training block, ±1. */
    fun preamble(m1: Int): FloatArray = preambles[m1.coerceIn(0, 7)]

    /** ±1 per data symbol: a 15-bit m-sequence from 0x4D4B, restarted every 120 data symbols. */
    fun scrambler(n: Int): IntArray {
        var st = 0x4D4B
        return IntArray(n) { i ->
            if (i % 120 == 0) st = 0x4D4B
            val b = Integer.bitCount(st and 0x4001) and 1
            st = ((st shl 1) or b) and 0x7FFF
            if (b != 0) -1 else 1
        }
    }

    private val interleaves = arrayOfNulls<IntArray>(8)

    /** out[j] = where the j-th decoder-order bit is sent. */
    fun interleave(m1: Int): IntArray = synchronized(interleaves) {
        interleaves[m1 and 7] ?: run {
            val n = codedBits(m1); val cols = n / 40; val sh = rate(m1).colShift
            val cell = IntArray(n)
            var row = 0; var col = 0
            for (i in 0 until n) {
                cell[row * cols + col] = i
                row++
                if (row == 40) { row = 0; col++ }
                col = (col + cols - sh % cols) % cols
            }
            row = 0; col = 0
            val tab = IntArray(n) {
                val v = cell[row * cols + col]
                row = (row + 9) % 40
                if (row == 0) col++
                v
            }
            interleaves[m1 and 7] = tab
            tab
        }
    }

    private fun parity(v: Int) = Integer.bitCount(v) and 1
    internal val OUT0 = IntArray(128) { parity(it and 0x6D) }
    internal val OUT1 = IntArray(128) { parity(it and 0x4F) }

    fun convEncode(bits: IntArray): IntArray {
        val o = IntArray(2 * bits.size); var sr = 0
        for (i in bits.indices) {
            sr = ((sr shl 1) or (bits[i] and 1)) and 0x7F
            o[2 * i] = OUT0[sr]; o[2 * i + 1] = OUT1[sr]
        }
        return o
    }

    /** CRC-16/X.25, sent low octet first. */
    fun fcs(p: ByteArray, from: Int = 0, n: Int = p.size - from): Int {
        var c = 0xFFFF
        for (i in from until from + n) {
            c = c xor (p[i].toInt() and 0xFF)
            repeat(8) { c = if (c and 1 != 0) (c ushr 1) xor 0x8408 else c ushr 1 }
        }
        return c xor 0xFFFF
    }

    fun fcsOk(p: ByteArray, from: Int, n: Int): Boolean {
        if (n < 2) return false
        val f = fcs(p, from, n - 2)
        return (p[from + n - 2].toInt() and 0xFF) == (f and 0xFF) && (p[from + n - 1].toInt() and 0xFF) == (f ushr 8)
    }

    // ---- PSK: v holds the bits, the first sent in bit 0 (the most significant bit of the Gray label)
    private fun pskPhase(bps: Int, v: Int): Int {
        var g = 0
        for (q in 0 until bps) g = g or (((v shr q) and 1) shl (bps - 1 - q))
        var k = g; k = k xor (k shr 1); k = k xor (k shr 2)
        return k and ((1 shl bps) - 1)
    }

    private val PSK = Array(4) { bps ->
        if (bps < 2) emptyArray() else Array(1 shl bps) { v ->
            val ph = 2 * PI * pskPhase(bps, v) / (1 shl bps)
            Z(cos(ph).toFloat(), sin(ph).toFloat())
        }
    }

    internal fun psk(bps: Int, v: Int): Z = if (bps == 1) Z(if (v and 1 != 0) -1f else 1f, 0f) else PSK[bps][v and ((1 shl bps) - 1)]

    /** The odds of each bit (natural logarithm, positive = 0) of a symbol received as [y], the mean power of its error 1 / [scale]; 30 at most. */
    internal fun softBits(bps: Int, y: Z, scale: Float, out: FloatArray, at: Int) {
        if (bps == 1) { out[at] = (4 * y.re * scale).coerceIn(-30f, 30f); return }
        var top = -1e30f
        for (z in PSK[bps]) top = max(top, y.re * z.re + y.im * z.im)
        for (b in 0 until bps) {
            var zero = 1e-13f; var one = 1e-13f
            for (v in PSK[bps].indices) {
                val z = PSK[bps][v]
                val p = exp(2 * scale * (y.re * z.re + y.im * z.im - top))
                if ((v shr b) and 1 == 0) zero += p else one += p
            }
            out[at + b] = ln(zero / one)
        }
    }

    /** The complex symbols of one burst, prekey included. */
    internal fun burstSymbols(m1: Int, pdu: ByteArray): Array<Z> {
        val r = rate(m1); val n = codedBits(m1)
        val bits = IntArray(n / (if (r.quarter) 4 else 2))
        for (i in 0 until min(pdu.size, payloadOctets(m1))) for (b in 0 until 8) bits[i * 8 + b] = (pdu[i].toInt() shr b) and 1
        var c = convEncode(bits)
        if (r.quarter) c = IntArray(c.size * 2) { c[it / 2] }
        val pos = interleave(m1)
        val chan = IntArray(n)
        for (j in 0 until n) chan[pos[j]] = c[j]
        val s = ArrayList<Z>(PREKEY + burstSyms(m1))
        for (k in 0 until PREKEY) s.add(Z(T[k % T_LEN].toFloat(), 0f))
        for (v in preamble(m1)) s.add(Z(v, 0f))
        val scr = scrambler(r.blocks * DATA_LEN)
        var di = 0
        for (b in 0 until r.blocks) {
            for (k in 0 until DATA_LEN) {
                var v = 0
                for (q in 0 until r.bitsPerSym) v = v or (chan[di * r.bitsPerSym + q] shl q)
                s.add(psk(r.bitsPerSym, v) * scr[di].toFloat()); di++
            }
            for (t in T) s.add(Z(t.toFloat(), 0f))
        }
        return s.toTypedArray()
    }

    /** Channel-order soft bits of the data symbols → the burst's octets. */
    fun decodeSoft(m1: Int, chan: FloatArray): ByteArray = HfdlCode().decode(m1, chan, FloatArray(chan.size))

    /** Root raised cosine at [t] symbols. */
    fun rrc(t: Double, a: Double = RRC_ALPHA): Double = when {
        abs(t) < 1e-9 -> 1 - a + 4 * a / PI
        abs(abs(t) - 1 / (4 * a)) < 1e-9 -> a / sqrt(2.0) * ((1 + 2 / PI) * sin(PI / (4 * a)) + (1 - 2 / PI) * cos(PI / (4 * a)))
        else -> (sin(PI * t * (1 - a)) + 4 * a * t * cos(PI * t * (1 + a))) / (PI * t * (1 - (4 * a * t) * (4 * a * t)))
    }

    /**
     * One burst as received in upper sideband at [rate] (complex, the dial at 0 Hz): RRC pulses on the carrier
     * 1440 Hz + [offsetHz], [lead] seconds of silence first. Used by the tests.
     */
    fun modulate(m1: Int, pdu: ByteArray, rate: Int = HfAudioFront.RATE, offsetHz: Double = 0.0, lead: Double = 0.2, amp: Float = 0.3f): Pair<FloatArray, FloatArray> {
        val s = burstSymbols(m1, pdu)
        val sps = rate / BAUD
        val n = (lead * rate + (s.size + 8) * sps).toInt()
        val re = FloatArray(n); val im = FloatArray(n)
        val t0 = lead * rate
        for (i in 0 until n) {
            val u = (i - t0) / sps
            val k0 = max(0, ceil(u - 6).toInt()); val k1 = min(s.size - 1, floor(u + 6).toInt())
            var ar = 0.0; var ai = 0.0
            for (k in k0..k1) { val h = rrc(u - k); ar += s[k].re * h; ai += s[k].im * h }
            val ph = 2 * PI * (CARRIER_HZ + offsetHz) * i / rate
            val c = cos(ph); val sn = sin(ph)
            re[i] = (amp * (ar * c - ai * sn)).toFloat(); im[i] = (amp * (ar * sn + ai * c)).toFloat()
        }
        return re to im
    }

    // ---------------------------------------------------------------- ground stations

    class Station(val id: Int, val name: String, val lat: Double, val lon: Double, val khz: IntArray)

    val STATIONS = listOf(
        Station(1, "San Francisco", 37.6, -122.4, intArrayOf(21934, 17919, 13276, 11327, 10081, 8927, 6559, 5508)),
        Station(2, "Molokai", 21.2, -157.2, intArrayOf(21937, 17919, 13324, 13312, 13276, 11348, 11312, 10027, 8936, 8912, 6565, 5514)),
        Station(3, "Reykjavik", 64.1, -21.9, intArrayOf(17985, 15025, 11184, 8977, 6712, 5720, 3900)),
        Station(4, "Riverhead", 40.9, -72.6, intArrayOf(21931, 17919, 13276, 11387, 8912, 6661, 5652)),
        Station(5, "Auckland", -37.0, 174.8, intArrayOf(17916, 13351, 10084, 8921, 6535, 5583)),
        Station(6, "Hat Yai", 6.9, 100.4, intArrayOf(21949, 17928, 13270, 10066, 8825, 6535, 5655)),
        Station(7, "Shannon", 52.7, -8.9, intArrayOf(11384, 10081, 8942, 8843, 6532, 5547, 3455, 2998)),
        Station(8, "Johannesburg", -26.1, 28.2, intArrayOf(21949, 17922, 13321, 11321, 8834, 5529, 4681, 3016)),
        Station(9, "Barrow", 71.3, -156.8, intArrayOf(21937, 21928, 17934, 17919, 11354, 10093, 10027, 8936, 8927, 6646, 5544, 5538, 5529, 4687, 4654, 3497, 3007, 2992, 2944)),
        Station(10, "Muan", 34.9, 126.4, intArrayOf(21931, 17958, 13342, 10060, 8939, 6619, 5502, 2941)),
        Station(11, "Albrook", 9.0, -79.6, intArrayOf(17901, 13264, 10063, 8894, 6589, 5589)),
        Station(13, "Santa Cruz", -17.6, -63.1, intArrayOf(21997, 17916, 13315, 11318, 8957, 6628, 4660)),
        Station(14, "Krasnoyarsk", 56.2, 92.5, intArrayOf(21990, 17912, 13321, 10087, 8886, 6596, 5622)),
        Station(15, "Al Muharraq", 26.3, 50.6, intArrayOf(21982, 17967, 13354, 11348, 8885, 5544)),
        Station(16, "Agana", 13.5, 144.8, intArrayOf(21928, 17919, 13312, 11306, 8927, 6652, 5451)),
        Station(17, "Canarias", 27.9, -15.4, intArrayOf(21955, 17928, 13303, 11348, 8948, 6529)),
    )

    fun station(id: Int): Station? = STATIONS.firstOrNull { it.id == id }

    /** The frequencies (kHz) a 20-bit mask selects at a station; unknown bits are left out. */
    fun maskKhz(gsId: Int, mask: Int): List<Int> {
        val s = station(gsId) ?: return emptyList()
        return (0 until 20).filter { (mask shr it) and 1 != 0 && it < s.khz.size }.map { s.khz[it] }
    }

    fun stationsOn(khz: Int): List<Station> = STATIONS.filter { khz in it.khz }

    // ---------------------------------------------------------------- builders (tests)

    private fun withFcs(o: ByteArray): ByteArray { val f = fcs(o); return o + byteArrayOf(f.toByte(), (f ushr 8).toByte()) }

    fun spdu(gsId: Int, utc: Boolean, frameIndex: Int, mask: Int, systable: Int = 50, other: List<Triple<Int, Boolean, Int>> = emptyList()): ByteArray {
        val b = ByteArray(64)
        b[0] = 0x20; b[1] = ((gsId and 0x7F) or (if (utc) 0x80 else 0)).toByte()
        b[2] = frameIndex.toByte(); b[3] = ((frameIndex shr 8) and 0xF).toByte()
        b[53] = systable.toByte(); b[54] = (((systable shr 8) and 0xF) or ((mask and 0xF) shl 4)).toByte()
        b[55] = (mask shr 4).toByte(); b[56] = (mask shr 12).toByte()
        val a = other.getOrNull(0) ?: Triple(0, false, 0); val c = other.getOrNull(1) ?: Triple(0, false, 0)
        b[57] = ((a.first and 0x7F) or (if (a.second) 0x80 else 0)).toByte()
        b[58] = a.third.toByte(); b[59] = (a.third shr 8).toByte()
        b[60] = (((a.third shr 16) and 0xF) or ((c.first and 0xF) shl 4)).toByte()
        b[61] = (((c.first shr 4) and 7) or (if (c.second) 8 else 0) or ((c.third and 0xF) shl 4)).toByte()
        b[62] = (c.third shr 4).toByte(); b[63] = (c.third shr 12).toByte()
        return withFcs(b)
    }

    fun lpdu(type: Int, body: ByteArray): ByteArray = withFcs(byteArrayOf(type.toByte()) + body)

    private fun icaoWire(icao: Int) = byteArrayOf(
        Integer.reverse(icao shr 16 and 0xFF).ushr(24).toByte(),
        Integer.reverse(icao shr 8 and 0xFF).ushr(24).toByte(),
        Integer.reverse(icao and 0xFF).ushr(24).toByte(),
    )

    fun logonConfirm(icao: Int, acId: Int) = lpdu(0x9F, icaoWire(icao) + byteArrayOf(acId.toByte(), 0, 0, 0))
    fun unnumbered(hfnpdu: ByteArray) = lpdu(0x0D, hfnpdu)

    private fun coordRaw(deg: Double): Int = (deg * 524288.0 / 180.0).roundToInt().coerceIn(-524288, 524287) and 0xFFFFF

    private fun posTime(flight: String, lat: Double, lon: Double, utcSec: Int): ByteArray {
        val la = coordRaw(lat); val lo = coordRaw(lon); val t2 = max(0, utcSec) / 2
        return ByteArray(6) { (flight.getOrNull(it) ?: ' ').code.toByte() } + byteArrayOf(
            la.toByte(), (la shr 8).toByte(), (((la shr 16) and 0xF) or ((lo and 0xF) shl 4)).toByte(),
            (lo shr 4).toByte(), (lo shr 12).toByte(), t2.toByte(), (t2 shr 8).toByte(),
        )
    }

    fun perfData(flight: String, lat: Double, lon: Double, utcSec: Int, gsId: Int, freqId: Int): ByteArray {
        val o = (byteArrayOf(0xFF.toByte(), 0xD1.toByte()) + posTime(flight, lat, lon, utcSec) + byteArrayOf(2, 1, gsId.toByte(), freqId.toByte())).copyOf(47)
        o[27] = 3; o[35] = 12
        return o
    }

    fun acarsHfnpdu(reg: String, label: String, block: Char, text: String): ByteArray {
        val f = Acars.frame('2', reg, 0x15.toChar(), label, block, text)
        return byteArrayOf(0xFF.toByte(), 0xFF.toByte()) + f.copyOfRange(4, f.size)
    }

    fun mpduDown(gsId: Int, acId: Int, lpdus: List<ByteArray>): ByteArray {
        var h = byteArrayOf((0x03 or ((lpdus.size and 0xF) shl 2)).toByte(), gsId.toByte(), acId.toByte(), 0, 0, 0)
        for (l in lpdus) h += byteArrayOf((l.size - 1).toByte())
        var o = withFcs(h)
        for (l in lpdus) o += l
        return o
    }

    fun mpduUp(gsId: Int, acId: Int, lpdus: List<ByteArray>): ByteArray {
        var h = byteArrayOf(0x01, gsId.toByte(), acId.toByte(), ((lpdus.size and 0xF) shl 4).toByte())
        for (l in lpdus) h += byteArrayOf((l.size - 1).toByte())
        var o = withFcs(h)
        for (l in lpdus) o += l
        return o
    }

    // ---------------------------------------------------------------- parser

    /** The messages of one burst's PDU (padding after it allowed); null when no check sequence is right. */
    fun parse(p: ByteArray, base: HfdlMessage = HfdlMessage()): List<HfdlMessage>? {
        val n = p.size
        if (n < 4) return null
        fun u(i: Int) = p[i].toInt() and 0xFF
        if (u(0) and 1 == 0) {
            if (n < 66 || !fcsOk(p, 0, 66)) return null
            val gs = u(1) and 0x7F
            val mask0 = (u(54) shr 4) or (u(55) shl 4) or (u(56) shl 12)
            val id1 = u(57) and 0x7F; val id2 = (u(60) shr 4) or ((u(61) and 7) shl 4)
            val m1 = u(58) or (u(59) shl 8) or ((u(60) and 0xF) shl 16)
            val m2 = (u(61) shr 4) or (u(62) shl 4) or (u(63) shl 12)
            val others = buildList {
                if (id1 != 0) add(id1 to maskKhz(id1, m1))
                if (id2 != 0) add(id2 to maskKhz(id2, m2))
            }
            return listOf(base.copy(kind = HfdlMessage.Kind.Squitter, uplink = true, gsId = gs, utcSync = u(1) and 0x80 != 0,
                frameIndex = u(2) or ((u(3) and 0xF) shl 8), systable = u(53) or ((u(54) and 0xF) shl 8),
                activeKhz = maskKhz(gs, mask0), heard = others))
        }
        val down = u(0) and 2 != 0
        val gs = u(1) and 0x7F
        val parts = ArrayList<Pair<Int, Int>>()
        val hdr: Int
        if (down) {
            val cnt = (u(0) shr 2) and 0xF
            hdr = 6 + cnt
            if (n < hdr + 2) return null
            for (i in 0 until cnt) parts.add(u(2) to u(6 + i) + 1)
        } else {
            val nac = ((u(0) and 0x70) shr 4) + 1
            var at = 2
            repeat(nac) {
                if (n < at + 2) return null
                val ac = u(at); val cnt = (u(at + 1) shr 4) and 0xF
                if (n < at + 2 + cnt) return null
                for (i in 0 until cnt) parts.add(ac to u(at + 2 + i) + 1)
                at += 2 + cnt
            }
            hdr = at
        }
        if (n < hdr + 2 || !fcsOk(p, 0, hdr + 2)) return null
        val out = ArrayList<HfdlMessage>()
        var at = hdr + 2
        for ((ac, len) in parts) {
            if (at + len > n) break
            val m = base.copy(uplink = !down, gsId = gs, acId = ac)
            out.add(if (len >= 3 && fcsOk(p, at, len)) readLpdu(p, at, len, m) else m.copy(kind = HfdlMessage.Kind.Bad))
            at += len
        }
        if (parts.isEmpty()) out.add(base.copy(kind = HfdlMessage.Kind.Other, uplink = !down, gsId = gs, acId = if (down) u(2) else -1))
        return out
    }

    private fun readLpdu(p: ByteArray, at: Int, size: Int, m: HfdlMessage): HfdlMessage {
        val len = size - 2
        fun u(i: Int) = p[at + i].toInt() and 0xFF
        fun icao() = if (len >= 4) (Integer.reverse(u(1)) ushr 24 shl 16) or (Integer.reverse(u(2)) ushr 24 shl 8) or (Integer.reverse(u(3)) ushr 24) else 0
        return when (u(0)) {
            0x0D, 0x1D -> readHfnpdu(p, at + 1, len - 1, m)
            0x8F, 0xBF, 0x4F -> m.copy(kind = HfdlMessage.Kind.LogonRequest, icao = icao())
            0x9F, 0x5F -> m.copy(kind = HfdlMessage.Kind.LogonConfirm, icao = icao(), acId = if (len >= 5) u(4) else m.acId)
            0x2F -> m.copy(kind = HfdlMessage.Kind.LogonDenied, icao = icao())
            0x3F -> m.copy(kind = HfdlMessage.Kind.Logoff, icao = icao())
            else -> m.copy(kind = HfdlMessage.Kind.Other)
        }
    }

    private fun readHfnpdu(p: ByteArray, at: Int, n: Int, m: HfdlMessage): HfdlMessage {
        fun u(i: Int) = p[at + i].toInt() and 0xFF
        if (n < 2 || u(0) != 0xFF) return m.copy(kind = HfdlMessage.Kind.Data)
        return when (u(1)) {
            0xFF -> m.copy(kind = HfdlMessage.Kind.Acars, acars = readAcars(p, at + 2, n - 2, m))
            0xD1 -> if (n < 47) m.copy(kind = HfdlMessage.Kind.Performance) else posTime(p, at, m.copy(kind = HfdlMessage.Kind.Performance))
            0xD5 -> {
                if (n < 15) return m.copy(kind = HfdlMessage.Kind.Frequency)
                val heard = ArrayList<Pair<Int, List<Int>>>()
                var q = 15
                while (q + 6 <= n && heard.size < 6) {
                    val gs = u(q) and 0x7F
                    heard.add(gs to maskKhz(gs, u(q + 1) or (u(q + 2) shl 8) or ((u(q + 3) and 0xF) shl 16)))
                    q += 6
                }
                posTime(p, at, m.copy(kind = HfdlMessage.Kind.Frequency, heard = heard))
            }
            0xD0, 0xD2 -> m.copy(kind = HfdlMessage.Kind.SystemTable, systable = if (n >= 5) (u(3) shr 4) or (u(4) shl 4) else -1)
            else -> m.copy(kind = HfdlMessage.Kind.Data)
        }
    }

    private fun posTime(p: ByteArray, at: Int, m: HfdlMessage): HfdlMessage {
        fun u(i: Int) = p[at + i].toInt() and 0xFF
        val fl = (2 until 8).map { u(it) }.filter { it in 0x20..0x7E }.map { it.toChar() }.joinToString("").trim()
        val la = u(8) or (u(9) shl 8) or ((u(10) and 0xF) shl 16)
        val lo = (u(10) shr 4) or (u(11) shl 4) or (u(12) shl 12)
        fun deg(r: Int) = (if (r and 0x80000 != 0) r - 0x100000 else r) * 180.0 / 524288.0
        val lat = deg(la); val lon = deg(lo)
        val ok = abs(lat) <= 90 && abs(lon) <= 180 && !(la == 0 && lo == 0)
        return m.copy(flight = fl.ifEmpty { null }, lat = if (ok) lat else null, lon = if (ok) lon else null, utcSec = (u(13) or (u(14) shl 8)) * 2)
    }

    private fun readAcars(p: ByteArray, at0: Int, n0: Int, m: HfdlMessage): AcarsMessage? {
        var at = at0; var n = n0
        if (n > 0 && (p[at].toInt() and 0x7F) == Acars.SOH) { at++; n-- }
        if (n > 0 && (p[at + n - 1].toInt() and 0x7F) == Acars.DEL) n--
        if (n < 13 + 2) return null
        val blk = p.copyOfRange(at, at + n)
        if (Acars.crc(blk, 0, blk.size) != 0) return null
        val body = ByteArray(blk.size - 2) { Acars.withParity(blk[it].toInt()).toByte() }
        return Acars.parse(body, body.size, m.freqKhz / 1000.0, m.timeMs)
    }
}

/** One SPDU or LPDU of an HFDL burst. */
data class HfdlMessage(
    val timeMs: Long = 0,
    val freqKhz: Int = 0,
    val bps: Int = 0,
    val snrDb: Double = 0.0,
    val kind: Kind = Kind.Other,
    val uplink: Boolean = false,
    val gsId: Int = 0,
    val acId: Int = -1,
    /** 24-bit address when the PDU names it, or when a logon heard earlier gave it. */
    val icao: Int = 0,
    val frameIndex: Int = -1,
    val utcSync: Boolean = false,
    val systable: Int = -1,
    /** Squitter: frequencies in use at the sender. */
    val activeKhz: List<Int> = emptyList(),
    /** Squitter: other stations and their frequencies; frequency data: stations heard by the aircraft. */
    val heard: List<Pair<Int, List<Int>>> = emptyList(),
    val flight: String? = null,
    val lat: Double? = null,
    val lon: Double? = null,
    /** Seconds of the day the aircraft gave. */
    val utcSec: Int = -1,
    val acars: AcarsMessage? = null,
) {
    enum class Kind { Squitter, LogonRequest, LogonConfirm, LogonDenied, Logoff, Performance, Frequency, Acars, SystemTable, Data, Bad, Other }

    val station: Hfdl.Station? get() = Hfdl.station(gsId)
}

/** A point of the constellation. */
internal data class Z(val re: Float, val im: Float) {
    operator fun times(f: Float) = Z(re * f, im * f)
}

/**
 * HFDL receiver for one channel: 12 kS/s complex upper sideband with the dial at 0 Hz (HfAudioFront). The carrier is
 * mixed to 0 Hz, low-passed and resampled to 4 samples per symbol (7200 Hz), then RRC-matched. Bursts are found by
 * correlating A1 + A2 in 8-symbol pieces added without their phase, up to 600 Hz either side (a crystal 20 ppm off is
 * 440 Hz at 21.9 MHz). Both sequences together then give the offset and the time; the burst is taken again from the
 * samples before the matched filter with both put right, M1 gives the rate, and [HfdlBurst] reads the whole of it.
 */
class HfdlDecoder(var freqKhz: Int = 0, private val onMessage: (HfdlMessage) -> Unit) {
    private val inRate = HfAudioFront.RATE.toDouble()
    private val lp = kaiserLowPass(73, 1900.0 / inRate)
    private val lr = FloatArray(lp.size); private val li = FloatArray(lp.size); private var lpos = 0
    private var mr = 1.0; private var mi = 0.0; private var mixN = 0
    private val rotR = cos(-2 * PI * Hfdl.CARRIER_HZ / inRate); private val rotI = sin(-2 * PI * Hfdl.CARRIER_HZ / inRate)
    private val h4r = FloatArray(4); private val h4i = FloatArray(4)
    private var n12 = 0L; private var tNext = 0.0
    private val mf = FloatArray(2 * WING + 1) { Hfdl.rrc((it - WING).toDouble() / SPS).toFloat() / SPS }
    private val mhr = FloatArray(mf.size); private val mhi = FloatArray(mf.size); private var mpos = 0

    /** The samples before the matched filter, after it (as if on tune), and the size of the latter. */
    private var ur = FloatArray(1 shl 15); private var ui = FloatArray(ur.size)
    private var xr = FloatArray(ur.size); private var xi = FloatArray(ur.size); private var xa = FloatArray(ur.size)
    private var xn = 0; private var xBase = 0L
    private var searchAt = 0L; private var waitUntil = 0L

    private val ar = FloatArray(HYP); private val ai = FloatArray(HYP); private val br = FloatArray(HYP); private val bi = FloatArray(HYP)
    private val sums = FloatArray(2 * HYP)
    private val fft = Fft(FFT)
    private val fr = FloatArray(FFT); private val fi = FloatArray(FFT)
    private val tr = FloatArray(2 * WING + 2); private val ti = FloatArray(tr.size)
    /** The burst every half symbol, [LEAD] of them before its first. */
    private val hr = DoubleArray(LEAD + 2 * Hfdl.burstSyms(7)); private val hi = DoubleArray(hr.size)
    private var cr = 0.0; private var ci = 0.0
    private val reader = HfdlBurst()
    private val acIcao = HashMap<Int, Int>()

    @Volatile var bursts = 0; private set
    @Volatile var good = 0; private set
    @Volatile var bad = 0; private set
    @Volatile var lastSnrDb = Double.NaN; private set
    @Volatile var lastCfoHz = Double.NaN; private set
    var nowMs: () -> Long = System::currentTimeMillis

    fun reset() {
        xn = 0; xBase = 0; searchAt = 0; waitUntil = 0; n12 = 0; tNext = 0.0
        lr.fill(0f); li.fill(0f); mhr.fill(0f); mhi.fill(0f); h4r.fill(0f); h4i.fill(0f)
    }

    fun feed(re: FloatArray, im: FloatArray, n: Int) {
        val step = inRate / FS
        for (j in 0 until n) {
            val a = re[j]; val b = im[j]
            val yr = a * mr - b * mi; val yi = a * mi + b * mr
            val t = mr * rotR - mi * rotI; mi = mr * rotI + mi * rotR; mr = t
            if (++mixN >= 4096) { val g = sqrt(mr * mr + mi * mi); mr /= g; mi /= g; mixN = 0 }
            lr[lpos] = yr.toFloat(); li[lpos] = yi.toFloat()
            lpos = (lpos + 1) % lp.size
            var fr = 0f; var fi = 0f
            var k = lpos
            for (q in lp.indices) { fr += lr[k] * lp[q]; fi += li[k] * lp[q]; k++; if (k == lp.size) k = 0 }
            h4r[0] = h4r[1]; h4r[1] = h4r[2]; h4r[2] = h4r[3]; h4r[3] = fr
            h4i[0] = h4i[1]; h4i[1] = h4i[2]; h4i[2] = h4i[3]; h4i[3] = fi
            n12++
            while (tNext <= (n12 - 2).toDouble()) {
                val f = (tNext - (n12 - 3)).toFloat()
                if (f >= 0) symSample(cubic(h4r, f), cubic(h4i, f))
                tNext += step
            }
        }
        process()
    }

    private fun cubic(h: FloatArray, u: Float): Float {
        val a = h[0]; val b = h[1]; val c = h[2]; val d = h[3]
        val c1 = 0.5f * (c - a); val c2 = a - 2.5f * b + 2f * c - 0.5f * d; val c3 = 0.5f * (d - a) + 1.5f * (b - c)
        return ((c3 * u + c2) * u + c1) * u + b
    }

    private fun symSample(r: Float, i: Float) {
        mhr[mpos] = r; mhi[mpos] = i
        mpos = (mpos + 1) % mf.size
        var ar = 0f; var ai = 0f; var k = mpos
        for (q in mf.indices) { ar += mhr[k] * mf[q]; ai += mhi[k] * mf[q]; k++; if (k == mf.size) k = 0 }
        if (xn == xr.size) { ur = ur.copyOf(xn * 2); ui = ui.copyOf(xn * 2); xr = xr.copyOf(xn * 2); xi = xi.copyOf(xn * 2); xa = xa.copyOf(xn * 2) }
        ur[xn] = r; ui[xn] = i
        xr[xn] = ar; xi[xn] = ai; xa[xn] = sqrt(ar * ar + ai * ai); xn++
    }

    /** How much of the samples from [s] on is A1 A2, 0 to 1, at the best of the offsets 100 Hz apart. */
    private fun coarse(s: Long): Float {
        val i0 = (s - xBase).toInt()
        if (i0 < 0 || i0 + (SEARCH - 1) * SPS >= xn) return 0f
        var all = 0f
        for (q in 0 until SEARCH) all += xa[i0 + q * SPS]
        if (all <= 1e-6f * SEARCH) return 0f
        sums.fill(0f)
        var q = 0
        while (q < SEARCH) {
            ar.fill(0f); ai.fill(0f); br.fill(0f); bi.fill(0f)
            val n = min(CHUNK, SEARCH - q)
            for (c in 0 until n) {
                val i = i0 + (q + c) * SPS
                val x = xr[i] * REF[q + c]; val y = xi[i] * REF[q + c]; val o = c * HYP
                // An offset and its opposite share the same four products.
                for (h in 0 until HYP) { val u = COS[o + h]; val v = SIN[o + h]; ar[h] += x * u; ai[h] += y * v; br[h] += y * u; bi[h] += x * v }
            }
            for (h in 0 until HYP) {
                val a = ar[h] + ai[h]; val b = br[h] - bi[h]; val c = ar[h] - ai[h]; val d = br[h] + bi[h]
                sums[2 * h] += sqrt(a * a + b * b); sums[2 * h + 1] += sqrt(c * c + d * d)
            }
            q += CHUNK
        }
        return sums.max() / all
    }

    private fun process() {
        val end = xBase + xn
        val span = SEARCH.toLong() * SPS + 16
        if (searchAt < xBase) searchAt = xBase
        if (end < waitUntil) return
        while (searchAt + span + (Hfdl.PRE_LEN + 8).toLong() * SPS < end) {
            val s = searchAt
            val m = coarse(s)
            if (m < THRESHOLD) { searchAt += 2; continue }
            var best = s; var bm = m
            for (q in s - 2..s + 10) {
                if (q < xBase) continue
                val v = coarse(q)
                if (v > bm) { bm = v; best = q }
            }
            if (!burst(best, end)) return
            if (searchAt <= s) searchAt = s + SPS * 4
        }
        val keep = searchAt - 128
        if (keep - xBase > 40_000) {
            val d = (keep - xBase).toInt()
            for (x in arrayOf(ur, ui, xr, xi, xa)) System.arraycopy(x, d, x, 0, xn - d)
            xn -= d; xBase = keep
        }
    }

    /** The carrier's offset, Hz: the line left when A1 A2, from [s] on, lose their signs. */
    private fun offset(s: Long): Double {
        fr.fill(0f); fi.fill(0f)
        val i0 = (s - xBase).toInt()
        for (q in 0 until SEARCH) { fr[q] = xr[i0 + q * SPS] * REF[q]; fi[q] = xi[i0 + q * SPS] * REF[q] }
        fft.forward(fr, fi)
        fun size(b: Int): Float { val j = b and (FFT - 1); return sqrt(fr[j] * fr[j] + fi[j] * fi[j]) }
        val far = (MAX_CFO * FFT / Hfdl.BAUD).toInt()
        var at = 0; var top = -1f
        for (b in -far..far) { val v = size(b); if (v > top) { top = v; at = b } }
        return (at + summit(size(at - 1), top, size(at + 1))) * Hfdl.BAUD / FFT
    }

    /** Where between -1 and 1 a parabola through three values has its top. */
    private fun summit(a: Float, b: Float, c: Float): Double {
        val bend = a - 2 * b + c
        return if (bend < 0) (0.5 * (a - c) / bend).coerceIn(-1.0, 1.0) else 0.0
    }

    /**
     * The first [n] half symbols of a burst whose first symbol is at [t0], into [hr] and [hi]: the samples before the
     * matched filter through one moved by the offset [hz] and by the fraction of a sample, so that a carrier far off
     * tune loses nothing (the filter on tune cuts 2.5 dB of one 440 Hz off).
     */
    private fun take(t0: Double, hz: Double, n: Int) {
        val c = t0 - xBase - WING - 2 * LEAD
        val i0 = floor(c).toInt(); val w = 2 * PI * hz / FS
        for (q in tr.indices) {
            val d = q - WING - (c - i0)
            val h = Hfdl.rrc(d / SPS) / SPS
            tr[q] = (h * cos(w * d)).toFloat(); ti[q] = (-h * sin(w * d)).toFloat()
        }
        for (i in 0 until LEAD + n) {
            var a = 0f; var b = 0f
            val o = i0 + 2 * i - WING
            for (q in max(0, -o) until min(tr.size, xn - o)) { val x = ur[o + q]; val y = ui[o + q]; a += x * tr[q] - y * ti[q]; b += x * ti[q] + y * tr[q] }
            val u = cos(2 * w * (i - LEAD)); val v = sin(2 * w * (i - LEAD))
            hr[i] = a * u + b * v; hi[i] = b * u - a * v
        }
    }

    /** What the [n] signs of [ref] from [from] on make of the half symbols [lag] behind them: [cr], [ci] and its power. */
    private fun against(ref: FloatArray, from: Int, n: Int, lag: Int = 0): Double {
        cr = 0.0; ci = 0.0
        for (q in from until from + n) { val i = LEAD + 2 * q + lag; cr += hr[i] * ref[q]; ci += hi[i] * ref[q] }
        return cr * cr + ci * ci
    }

    /** False when more samples are needed, else searchAt has moved on. */
    private fun burst(s0: Long, end: Long): Boolean {
        var hz = offset(s0)
        val near = FloatArray(5) { take((s0 + it - 2).toDouble(), hz, 2 * SEARCH); sqrt(against(REF, 0, SEARCH)).toFloat() }
        var bd = 1
        for (d in 2..3) if (near[d] > near[bd]) bd = d
        val t0 = s0 + bd - 2 + summit(near[bd - 1], near[bd], near[bd + 1])
        take(t0, hz, 2 * SEARCH)
        val p1 = against(REF, 0, Hfdl.A_LEN); val r1 = cr; val i1 = ci
        val p2 = against(REF, Hfdl.A_LEN, Hfdl.A_LEN); val r2 = cr; val i2 = ci
        var all = 0.0
        for (i in LEAD until LEAD + 2 * SEARCH step 2) all += hr[i] * hr[i] + hi[i] * hi[i]
        // Both halves of the sequence must be there: half a sequence early or late, one of them is.
        if ((r1 + r2) * (r1 + r2) + (i1 + i2) * (i1 + i2) < GATE * SEARCH * all || min(p1, p2) < GATE * max(p1, p2)) {
            searchAt = max(searchAt, s0) + 2
            return true
        }
        hz += atan2(i2 * r1 - r2 * i1, r2 * r1 + i2 * i1) * Hfdl.BAUD / (2 * PI * Hfdl.A_LEN)
        take(t0, hz, 2 * Hfdl.PRE_LEN)
        val m1 = rateWord()
        if (m1 < 0) { searchAt = max(searchAt + 2, s0 + SEARCH * SPS); return true }
        val nsym = Hfdl.burstSyms(m1)
        val need = ceil(t0).toLong() + nsym.toLong() * SPS + 2 * WING
        if (need >= end) { waitUntil = need + 1; return false }
        bursts++
        take(t0, hz, 2 * nsym)
        val msgs = reader.read(m1, hr, hi, LEAD, HfdlMessage(timeMs = nowMs(), freqKhz = freqKhz, bps = Hfdl.rate(m1).bps))
        lastCfoHz = hz; lastSnrDb = reader.snrDb
        if (msgs == null) { bad++; searchAt = s0 + SEARCH * SPS; return true }
        good++
        searchAt = t0.toLong() + (nsym - 40).toLong() * SPS
        // Weak bursts often keep their head alone: one line says so, not one for each part lost.
        for (m in if (msgs.all { it.kind == HfdlMessage.Kind.Bad }) msgs.take(1) else msgs) onMessage(note(m))
        return true
    }

    /**
     * Which of its 8 shifts M1 is (M2 goes on with it), by the power it gives on the three strongest paths of the
     * preamble: their phases may have turned meanwhile. -1 when none stands out.
     */
    private fun rateWord(): Int {
        val path = DoubleArray(33) { against(REF, 0, SEARCH, it - 16) }
        val top = path.max()
        val power = DoubleArray(8)
        repeat(3) {
            val l = path.indices.maxBy { path[it] }
            if (path[l] < 0.2 * top) return@repeat
            for (m in power.indices) power[m] += path[l] * against(Hfdl.preamble(m), SEARCH, Hfdl.M1_LEN + Hfdl.T_LEN, l - 16)
            for (i in max(0, l - 1)..min(path.size - 1, l + 1)) path[i] = 0.0
        }
        val best = power.indices.maxBy { power[it] }
        return if (power[best] > 4 * (power.sum() - power[best]) / 7) best else -1
    }

    /** Fills the ICAO address from the logons heard. */
    private fun note(m: HfdlMessage): HfdlMessage {
        val slot = (m.gsId shl 8) or (m.acId and 0xFF)
        if (m.kind == HfdlMessage.Kind.LogonConfirm && m.icao != 0 && m.acId >= 0) acIcao[slot] = m.icao
        if (m.icao == 0 && m.acId > 0) acIcao[slot]?.let { return m.copy(icao = it) }
        return m
    }

    private companion object {
        const val FS = 7200.0
        const val SPS = 4
        /** Samples on each side of the matched filter's middle: 6 symbols. */
        const val WING = 6 * SPS
        const val LEAD = 16
        const val SEARCH = 2 * Hfdl.A_LEN
        const val CHUNK = 8
        /** Offsets looked at, 100 Hz apart: 0 and 6 on each side. */
        const val HYP = 7
        const val MAX_CFO = 560.0
        const val FFT = 2048
        const val THRESHOLD = 0.50f
        const val GATE = 0.12
        val REF = Hfdl.preamble(0)
        val COS = FloatArray(CHUNK * HYP) { cos(2 * PI * 100 * (it % HYP) * (it / HYP) / Hfdl.BAUD).toFloat() }
        val SIN = FloatArray(CHUNK * HYP) { sin(2 * PI * 100 * (it % HYP) * (it / HYP) / Hfdl.BAUD).toFloat() }
    }
}
