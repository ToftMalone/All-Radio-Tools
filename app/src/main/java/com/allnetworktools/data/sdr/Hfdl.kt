package com.allnetworktools.data.sdr

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.log10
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
    private val OUT0 = IntArray(128) { parity(it and 0x6D) }
    private val OUT1 = IntArray(128) { parity(it and 0x4F) }

    fun convEncode(bits: IntArray): IntArray {
        val o = IntArray(2 * bits.size); var sr = 0
        for (i in bits.indices) {
            sr = ((sr shl 1) or (bits[i] and 1)) and 0x7F
            o[2 * i] = OUT0[sr]; o[2 * i + 1] = OUT1[sr]
        }
        return o
    }

    /** Soft Viterbi: two values per bit (positive = 0), [n] bits out. */
    fun viterbi(soft: FloatArray, n: Int): IntArray {
        var m = FloatArray(64) { -1e30f }; var nm = FloatArray(64)
        m[0] = 0f
        val surv = LongArray(n)
        for (t in 0 until n) {
            val s0 = soft[2 * t]; val s1 = soft[2 * t + 1]
            var bits = 0L
            var mx = -1e30f
            for (ns in 0 until 64) {
                val b = ns and 1
                var best = -1e30f; var bp = 0
                for (p in 0..1) {
                    val ps = (ns shr 1) or (p shl 5)
                    val reg = ((ps shl 1) or b) and 0x7F
                    val v = m[ps] + (if (OUT0[reg] != 0) -s0 else s0) + (if (OUT1[reg] != 0) -s1 else s1)
                    if (v > best) { best = v; bp = p }
                }
                nm[ns] = best
                if (best > mx) mx = best
                bits = bits or (bp.toLong() shl ns)
            }
            surv[t] = bits
            for (s in 0 until 64) nm[s] -= mx
            val x = m; m = nm; nm = x
        }
        var s = 0
        for (i in 1 until 64) if (m[i] > m[s]) s = i
        val out = IntArray(n)
        for (t in n - 1 downTo 0) {
            out[t] = s and 1
            s = (s shr 1) or (((surv[t] ushr s) and 1L).toInt() shl 5)
        }
        return out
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

    private fun pskLabel(bps: Int, k: Int): Int {
        val g = k xor (k shr 1); var v = 0
        for (q in 0 until bps) v = v or (((g shr (bps - 1 - q)) and 1) shl q)
        return v
    }

    private val PSK = Array(4) { bps ->
        if (bps < 2) emptyArray() else Array(1 shl bps) { v ->
            val ph = 2 * PI * pskPhase(bps, v) / (1 shl bps)
            Z(cos(ph).toFloat(), sin(ph).toFloat())
        }
    }

    internal fun psk(bps: Int, v: Int): Z = if (bps == 1) Z(if (v and 1 != 0) -1f else 1f, 0f) else PSK[bps][v and ((1 shl bps) - 1)]

    internal fun decide(bps: Int, y: Z): Int {
        if (bps == 1) return if (y.re < 0) 1 else 0
        val m = 1 shl bps
        val k = ((atan2(y.im, y.re) / (2 * PI / m)).roundToInt() % m + m) % m
        return pskLabel(bps, k)
    }

    internal fun softBits(bps: Int, y: Z, scale: Float, out: FloatArray, at: Int) {
        if (bps == 1) { out[at] = y.re * scale; return }
        val m = 1 shl bps
        val d = FloatArray(m) { (y - psk(bps, it)).norm() }
        for (b in 0 until bps) {
            var m0 = 1e30f; var m1 = 1e30f
            for (v in 0 until m) if ((v shr b) and 1 != 0) m1 = min(m1, d[v]) else m0 = min(m0, d[v])
            out[at + b] = (m1 - m0) * scale * 0.5f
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
    fun decodeSoft(m1: Int, chan: FloatArray): ByteArray {
        val r = rate(m1); val n = codedBits(m1); val pos = interleave(m1)
        var d = FloatArray(n) { chan[pos[it]] }
        if (r.quarter) { val h = FloatArray(n / 2) { d[2 * it] + d[2 * it + 1] }; d = h }
        val bits = viterbi(d, d.size / 2)
        return ByteArray(payloadOctets(m1)) { i -> var o = 0; for (b in 0 until 8) o = o or (bits[i * 8 + b] shl b); o.toByte() }
    }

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

    /** Every frequency of the table, each once, sorted. */
    val FREQUENCIES_KHZ: List<Int> by lazy { STATIONS.flatMap { it.khz.toList() }.distinct().sorted() }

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

    fun logonRequest(icao: Int) = lpdu(0x8F, icaoWire(icao))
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

    fun freqData(flight: String, lat: Double, lon: Double, utcSec: Int, heard: List<Pair<Int, Int>>): ByteArray {
        var o = byteArrayOf(0xFF.toByte(), 0xD5.toByte()) + posTime(flight, lat, lon, utcSec)
        for ((id, m) in heard.take(6)) o += byteArrayOf(id.toByte(), m.toByte(), (m shr 8).toByte(), (((m shr 16) and 0xF) or ((m and 0xF) shl 4)).toByte(), (m shr 4).toByte(), (m shr 12).toByte())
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

/** A small complex number for the burst decoder. */
internal data class Z(val re: Float, val im: Float) {
    operator fun plus(o: Z) = Z(re + o.re, im + o.im)
    operator fun minus(o: Z) = Z(re - o.re, im - o.im)
    operator fun times(o: Z) = Z(re * o.re - im * o.im, re * o.im + im * o.re)
    operator fun times(f: Float) = Z(re * f, im * f)
    operator fun div(f: Float) = Z(re / f, im / f)
    fun conj() = Z(re, -im)
    fun norm() = re * re + im * im
    fun abs() = sqrt(norm())
    fun arg() = atan2(im, re)

    companion object {
        val ZERO = Z(0f, 0f)
        fun polar(r: Float, th: Double) = Z((r * cos(th)).toFloat(), (r * sin(th)).toFloat())
    }
}

/**
 * HFDL receiver for one channel: 12 kS/s complex upper sideband with the dial at 0 Hz (HfAudioFront). The carrier is
 * mixed to 0 Hz, low-passed and resampled to 4 samples per symbol (7200 Hz), then RRC-matched. Bursts are found by
 * correlating A1 + A2 in 8-symbol pieces added without their phase (a few hundred Hz off does not matter), then the
 * offset is refined coherently (±250 Hz), the timing from the correlation peak, the rate from M1. An adaptive
 * equaliser (25 half-symbol taps, 6 feedback taps, normalised LMS) trained on the preamble and probes decodes the data;
 * a burst it cannot decode is tried with a gain/phase tracker alone, then with the probes alone. Port of OnAir.
 */
class HfdlDecoder(var freqKhz: Int = 0, private val onMessage: (HfdlMessage) -> Unit) {
    private val inRate = HfAudioFront.RATE.toDouble()
    private val lp = kaiserLowPass(73, 1700.0 / inRate)
    private val lr = FloatArray(lp.size); private val li = FloatArray(lp.size); private var lpos = 0
    private var mr = 1.0; private var mi = 0.0; private var mixN = 0
    private val rotR = cos(-2 * PI * Hfdl.CARRIER_HZ / inRate); private val rotI = sin(-2 * PI * Hfdl.CARRIER_HZ / inRate)
    private val h4r = FloatArray(4); private val h4i = FloatArray(4)
    private var n12 = 0L; private var tNext = 0.0
    private val mf: FloatArray = run {
        val h = FloatArray(12 * SPS + 1) { Hfdl.rrc((it - 6.0 * SPS) / SPS).toFloat() }
        val s = h.sum(); FloatArray(h.size) { h[it] / s }
    }
    private val mhr = FloatArray(mf.size); private val mhi = FloatArray(mf.size); private var mpos = 0

    private var xr = FloatArray(1 shl 15); private var xi = FloatArray(xr.size); private var xa = FloatArray(xr.size)
    private var xn = 0; private var xBase = 0L
    private var searchAt = 0L; private var waitUntil = 0L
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
        if (xn == xr.size) { xr = xr.copyOf(xn * 2); xi = xi.copyOf(xn * 2); xa = xa.copyOf(xn * 2) }
        xr[xn] = ar; xi[xn] = ai; xa[xn] = sqrt(ar * ar + ai * ai); xn++
    }

    private fun x(pos: Double): Z {
        val i = floor(pos).toInt(); val f = (pos - i).toFloat()
        fun at(k: Int) = if (k in 0 until xn) Z(xr[k], xi[k]) else Z.ZERO
        val a = at(i - 1); val b = at(i); val c = at(i + 1); val d = at(i + 2)
        val c1 = (c - a) * 0.5f; val c2 = a - b * 2.5f + c * 2f - d * 0.5f; val c3 = (d - a) * 0.5f + (b - c) * 1.5f
        return ((c3 * f + c2) * f + c1) * f + b
    }

    private fun coarse(s: Long): Double {
        val i0 = (s - xBase).toInt()
        if (i0 < 0 || i0 + (SEARCH - 1) * SPS >= xn) return 0.0
        var sumA = 0.0
        for (q in 0 until SEARCH) sumA += xa[i0 + q * SPS]
        if (sumA <= 1e-6 * SEARCH) return 0.0
        val sumC = FloatArray(HYP)
        val ar = FloatArray(HYP); val ai = FloatArray(HYP)
        var q = 0
        while (q < SEARCH) {
            ar.fill(0f); ai.fill(0f)
            val q1 = min(SEARCH, q + CHUNK)
            while (q < q1) {
                val pr = xr[i0 + q * SPS]; val pi = xi[i0 + q * SPS]
                for (h in 0 until HYP) { val rr = REF_R[h][q]; val ri = REF_I[h][q]; ar[h] += pr * rr - pi * ri; ai[h] += pr * ri + pi * rr }
                q++
            }
            for (h in 0 until HYP) sumC[h] += sqrt(ar[h] * ar[h] + ai[h] * ai[h])
        }
        return sumC.max() / sumA
    }

    private fun refProducts(t0: Double, n: Int): Array<Z> {
        val ref = Hfdl.preamble(0)
        return Array(n) { q -> x(t0 + q * SPS - xBase) * ref[q] }
    }

    private fun corrAt(y: Array<Z>, f: Double, k0: Int, k1: Int): Z {
        var ar = 0.0; var ai = 0.0
        for (q in k0 until k1) {
            val th = -2 * PI * f * q / Hfdl.BAUD
            val c = cos(th); val s = sin(th)
            ar += y[q].re * c - y[q].im * s; ai += y[q].re * s + y[q].im * c
        }
        return Z(ar.toFloat(), ai.toFloat())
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
            if (burst(best, end) < 0) return
            if (searchAt <= s) searchAt = s + SPS * 4
        }
        val keep = searchAt - 64
        if (keep - xBase > 40_000) {
            val d = (keep - xBase).toInt()
            System.arraycopy(xr, d, xr, 0, xn - d); System.arraycopy(xi, d, xi, 0, xn - d); System.arraycopy(xa, d, xa, 0, xn - d)
            xn -= d; xBase = keep
        }
    }

    /** -1 when more samples are needed, else 0 (searchAt moved on). */
    private fun burst(s0: Long, end: Long): Int {
        var y = refProducts(s0.toDouble(), SEARCH)
        var bf = 0.0; var bv = -1.0
        val mags = ArrayList<Double>()
        var f = -MAX_CFO
        while (f <= MAX_CFO + 1e-9) { val v = corrAt(y, f, 0, SEARCH).abs().toDouble(); mags.add(v); if (v > bv) { bv = v; bf = f }; f += 1.5 }
        run {
            val i = ((bf + MAX_CFO) / 1.5).roundToInt()
            if (i > 0 && i + 1 < mags.size) { val a = mags[i - 1]; val b = mags[i]; val c = mags[i + 1]; val den = a - 2 * b + c; if (den < 0) bf += 1.5 * 0.5 * (a - c) / den }
        }
        val tv = DoubleArray(5) { d -> corrAt(refProducts((s0 + d - 2).toDouble(), SEARCH), bf, 0, SEARCH).abs().toDouble() }
        var bd = 2
        for (d in 0 until 5) if (tv[d] > tv[bd]) bd = d
        var tau = (bd - 2).toDouble()
        if (bd in 1..3) { val den = tv[bd - 1] - 2 * tv[bd] + tv[bd + 1]; if (den < 0) tau += 0.5 * (tv[bd - 1] - tv[bd + 1]) / den }
        val t0 = s0 + tau
        y = refProducts(t0, SEARCH)
        val c1 = corrAt(y, bf, 0, Hfdl.A_LEN); val c2 = corrAt(y, bf, Hfdl.A_LEN, SEARCH)
        val df = (c2 * c1.conj()).arg() * Hfdl.BAUD / (2 * PI * Hfdl.A_LEN)
        if (abs(df) < 6) bf += df
        val call = corrAt(y, bf, 0, SEARCH)
        val h = call / SEARCH.toFloat()
        var se = 0.0
        for (v in y) se += v.norm()
        if (call.norm() < 0.3 * SEARCH * se || h.norm() < 1e-12f) { searchAt = max(searchAt, s0) + 2; return 0 }
        fun sym(i: Double) = x(t0 + i * SPS - xBase) * Z.polar(1f, -2 * PI * bf * i / Hfdl.BAUD)
        val ms = Array(Hfdl.M1_LEN) { sym((SEARCH + it).toDouble()) * h.conj() }
        var m1 = -1; var bs = -1e30
        for (sc in 0 until 8) {
            var sum = 0.0
            for (j in 0 until Hfdl.M1_LEN) sum += (if (Hfdl.mBit(sc, j) != 0) -1 else 1) * ms[j].re
            if (sum > bs) { bs = sum; m1 = sc }
        }
        var me = 0.0
        for (v in ms) me += v.norm()
        if (bs / sqrt(Hfdl.M1_LEN * me + 1e-30) < 0.3) { searchAt = max(searchAt + 2, s0 + SEARCH * SPS); return 0 }
        val nsym = Hfdl.burstSyms(m1)
        val need = ceil(t0).toLong() + (nsym + L + 8).toLong() * SPS
        if (need >= end) { waitUntil = need + 1; return -1 }
        bursts++
        val nu = 2 * nsym + 4 * L + 4
        val uoff = 2 * L + 2
        var u = Array(nu) { sym((it - uoff) / 2.0) }
        val r = Hfdl.rate(m1)
        val pre = Hfdl.preamble(m1)
        val scr = Hfdl.scrambler(r.blocks * Hfdl.DATA_LEN)
        var msgs: List<HfdlMessage>? = null
        var sig2 = 1.0
        for (mode in 0 until 3) {
            if (msgs != null) break
            val dataSym = arrayOfNulls<Z>(r.blocks * Hfdl.DATA_LEN)
            val probeErr = DoubleArray(r.blocks + 1)
            if (mode == 2) {
                u = retime(u, uoff, nu, t0, bf, r.blocks) ?: u
                val g = arrayOfNulls<Z>(r.blocks + 1); val ctr = DoubleArray(r.blocks + 1)
                fun at(i: Int) = u[uoff + 2 * i]
                run {
                    var a = Z.ZERO; val i0 = Hfdl.PRE_LEN - Hfdl.TRAIN * Hfdl.T_LEN
                    for (i in i0 until Hfdl.PRE_LEN) a += at(i) * pre[i]
                    g[0] = a / (Hfdl.PRE_LEN - i0).toFloat(); ctr[0] = 0.5 * (i0 + Hfdl.PRE_LEN)
                }
                for (b in 0 until r.blocks) {
                    val i0 = Hfdl.PRE_LEN + b * Hfdl.BLOCK_LEN + Hfdl.DATA_LEN
                    var a = Z.ZERO
                    for (q in 0 until Hfdl.T_LEN) a += at(i0 + q) * Hfdl.T[q].toFloat()
                    g[b + 1] = a / Hfdl.T_LEN.toFloat(); ctr[b + 1] = i0 + 0.5 * Hfdl.T_LEN
                }
                fun gainAt(i: Double): Z {
                    var k = 0
                    while (k + 2 < g.size && i > ctr[k + 1]) k++
                    val w = ((i - ctr[k]) / (ctr[k + 1] - ctr[k])).toFloat()
                    return g[k]!! * (1 - w) + g[k + 1]!! * w
                }
                var eAll = 0.0; var nAll = 0; var di = 0
                for (b in 0 until r.blocks) {
                    val i0 = Hfdl.PRE_LEN + b * Hfdl.BLOCK_LEN
                    for (q in 0 until Hfdl.DATA_LEN) {
                        val gi = gainAt((i0 + q).toDouble())
                        dataSym[di] = at(i0 + q) * gi.conj() / (gi.norm() + 1e-12f) * scr[di].toFloat(); di++
                    }
                    var e = 0.0
                    for (q in 0 until Hfdl.T_LEN) {
                        val gi = gainAt((i0 + Hfdl.DATA_LEN + q).toDouble())
                        e += (at(i0 + Hfdl.DATA_LEN + q) * gi.conj() / (gi.norm() + 1e-12f) - Z(Hfdl.T[q].toFloat(), 0f)).norm()
                    }
                    probeErr[b + 1] = e / Hfdl.T_LEN; eAll += e; nAll += Hfdl.T_LEN
                }
                probeErr[0] = if (r.blocks > 0) probeErr[1] else 1.0
                sig2 = max(1e-4, eAll / max(1, nAll))
            } else {
                val eq = Equaliser(u, uoff, h, mode == 0, r.bitsPerSym, scr)
                repeat(2) { pass ->
                    eq.restart()
                    for (i in 0 until Hfdl.PRE_LEN) eq.run(i, Z(pre[i], 0f), if (pass == 0) 0.25f else 0.1f, 0)
                }
                probeErr[0] = eq.errKnown / max(1, eq.nKnown)
                eq.errKnown = 0.0; eq.nKnown = 0
                var i = Hfdl.PRE_LEN; var di = 0
                for (b in 0 until r.blocks) {
                    for (q in 0 until Hfdl.DATA_LEN) { dataSym[di] = eq.run(i, null, 0.15f, di) * scr[di].toFloat(); i++; di++ }
                    val e0 = eq.errKnown; val n0 = eq.nKnown
                    for (q in 0 until Hfdl.T_LEN) { eq.run(i, Z(Hfdl.T[q].toFloat(), 0f), 0.5f, 0); i++ }
                    probeErr[b + 1] = (eq.errKnown - e0) / max(1, eq.nKnown - n0)
                }
                sig2 = max(1e-4, eq.errKnown / max(1, eq.nKnown))
            }
            val soft = FloatArray(Hfdl.codedBits(m1))
            for (s in dataSym.indices) {
                val blk = s / Hfdl.DATA_LEN
                val e = max(1e-4, 0.5 * (probeErr[blk] + probeErr[blk + 1]))
                Hfdl.softBits(r.bitsPerSym, dataSym[s]!!, (1.0 / e).toFloat(), soft, s * r.bitsPerSym)
            }
            val snr = -10 * log10(sig2)
            msgs = Hfdl.parse(Hfdl.decodeSoft(m1, soft), HfdlMessage(timeMs = nowMs(), freqKhz = freqKhz, bps = r.bps, snrDb = snr))
        }
        searchAt = t0.toLong() + (nsym - 40).toLong() * SPS
        lastCfoHz = bf; lastSnrDb = -10 * log10(sig2)
        if (msgs == null) { bad++; searchAt = s0 + SEARCH * SPS; return 0 }
        good++
        for (m in msgs) onMessage(note(m))
        return 0
    }

    /** Symbol timing over the burst from the probes (offset and drift), the samples taken again; null when unsure. */
    private fun retime(u: Array<Z>, uoff: Int, nu: Int, t0: Double, bf: Double, nb: Int): Array<Z>? {
        var sw = 0.0; var sx = 0.0; var sy = 0.0; var sxx = 0.0; var sxy = 0.0
        for (b in 0 until nb) {
            val i0 = Hfdl.PRE_LEN + b * Hfdl.BLOCK_LEN + Hfdl.DATA_LEN
            val c = DoubleArray(3) { d ->
                var a = Z.ZERO
                for (q in 0 until Hfdl.T_LEN) a += u[uoff + 2 * (i0 + q) + d - 1] * Hfdl.T[q].toFloat()
                a.abs().toDouble()
            }
            val den = c[0] - 2 * c[1] + c[2]
            if (den >= 0 || c[1] < c[0] || c[1] < c[2]) continue
            val tau = 0.25 * (c[0] - c[2]) / den; val w = c[1] * c[1]; val xx = i0 + 0.5 * Hfdl.T_LEN
            sw += w; sx += w * xx; sy += w * tau; sxx += w * xx * xx; sxy += w * xx * tau
        }
        val dd = sw * sxx - sx * sx
        if (sw <= 0 || dd <= 1e-9 * sw * sw) return null
        val slope = (sw * sxy - sx * sy) / dd; val off = (sy - slope * sx) / sw
        if (abs(slope) >= 4e-4 || abs(off) >= 0.5) return null
        return Array(nu) { m ->
            val si = (m - uoff) / 2.0
            x(t0 + (si + off + slope * si) * SPS - xBase) * Z.polar(1f, -2 * PI * bf * si / Hfdl.BAUD)
        }
    }

    private class Equaliser(val u: Array<Z>, val uoff: Int, h: Z, val adapt: Boolean, val bps: Int, val scr: IntArray) {
        val w = Array(2 * L + 1) { Z.ZERO }
        val b = Array(NB) { Z.ZERO }
        val dp = Array(NB) { Z.ZERO }
        var theta = 0.0
        var errKnown = 0.0; var nKnown = 0

        init { w[L] = h.conj() / (h.norm() + 1e-30f) }

        fun restart() { dp.fill(Z.ZERO); theta = 0.0; errKnown = 0.0; nKnown = 0 }

        fun run(i: Int, ref: Z?, mu: Float, di: Int): Z {
            val v0 = uoff + 2 * i - L
            var yv = Z.ZERO; var nrm = 1e-9f
            for (q in w.indices) { val v = u[v0 + q]; yv += w[q] * v; nrm += v.norm() }
            for (q in 0 until NB) { yv += b[q] * dp[q]; nrm += dp[q].norm() }
            val rr = Z.polar(1f, -theta)
            val z = yv * rr
            val d = ref ?: run {
                val sg = scr[di].toFloat()
                Hfdl.psk(bps, Hfdl.decide(bps, z * sg)) * sg
            }
            val e = d - z
            if (ref != null) { errKnown += e.norm(); nKnown++ }
            val big = e * rr.conj()
            val g = mu / nrm
            if (adapt) {
                for (q in w.indices) w[q] += big * u[v0 + q].conj() * g
                for (q in 0 until NB) b[q] += big * dp[q].conj() * g
            }
            theta += 0.03 * (z * d.conj()).im / (d.norm() + 1e-9f)
            for (q in NB - 1 downTo 1) dp[q] = dp[q - 1]
            dp[0] = d
            return z
        }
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
        const val SEARCH = 2 * Hfdl.A_LEN
        const val CHUNK = 8
        const val MAX_CFO = 250.0
        const val HYP = 9
        const val THRESHOLD = 0.50
        const val L = 12
        const val NB = 6
        val REF_R: Array<FloatArray>
        val REF_I: Array<FloatArray>

        init {
            val ref = Hfdl.preamble(0)
            REF_R = Array(HYP) { h -> FloatArray(SEARCH) { q -> (ref[q] * cos(-2 * PI * (h - HYP / 2) * 100.0 * q / Hfdl.BAUD)).toFloat() } }
            REF_I = Array(HYP) { h -> FloatArray(SEARCH) { q -> (ref[q] * sin(-2 * PI * (h - HYP / 2) * 100.0 * q / Hfdl.BAUD)).toFloat() } }
        }
    }
}
