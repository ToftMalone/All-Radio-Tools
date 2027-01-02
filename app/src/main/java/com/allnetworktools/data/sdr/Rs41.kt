package com.allnetworktools.data.sdr

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/** What one radiosonde frame (RS41, M10 or M20) told about its sonde. */
data class SondeFrame(
    /** Model: "RS41" (then "RS41-SGP" and the like, once it has said), "M10", "M10+" or "M20". */
    val model: String,
    val serial: String?,
    val frameNumber: Int?,
    val batteryV: Double?,
    val lat: Double?,
    val lon: Double?,
    val altitudeM: Double?,
    /** Horizontal speed (m/s), course (degrees) and climb rate (m/s). */
    val speedMs: Double?,
    val courseDeg: Double?,
    val climbMs: Double?,
    val satellites: Int?,
    /** The weather measured (RS41), once enough of the sonde's calibration has come. */
    val tempC: Double? = null,
    val humidity: Double? = null,
    val pressureHpa: Double? = null,
    /** An RS41-SGM whose payload is encrypted: neither position nor weather, only the status block can be read. */
    val encrypted: Boolean = false,
)

/**
 * Vaisala RS41 radiosonde frames (format as decoded by the open-source rs1729/RS "rs41mod" decoder):
 * GFSK 4800 bit/s, bytes sent LSB first, the whole frame XOR-scrambled by a 64-byte mask, an 8-byte header,
 * then blocks [id][length][data][CRC-16/CCITT-FALSE].
 */
object Rs41 {
    const val BAUD = 4800
    const val STD_LEN = 320
    const val EXT_LEN = 518
    /** The header as transmitted, bit by bit in time order. */
    const val HEADER_BITS = "0000100001101101010100111000100001000100011010010100100000011111"

    val MASK = intArrayOf(
        0x96, 0x83, 0x3E, 0x51, 0xB1, 0x49, 0x08, 0x98, 0x32, 0x05, 0x59, 0x0E, 0xF9, 0x44, 0xC6, 0x26,
        0x21, 0x60, 0xC2, 0xEA, 0x79, 0x5D, 0x6D, 0xA1, 0x54, 0x69, 0x47, 0x0C, 0xDC, 0xE8, 0x5C, 0xF1,
        0xF7, 0x76, 0x82, 0x7F, 0x07, 0x99, 0xA2, 0x2C, 0x93, 0x7C, 0x30, 0x63, 0xF5, 0x10, 0x2E, 0x61,
        0xD0, 0xBC, 0xB4, 0xB6, 0x06, 0xAA, 0xF4, 0x23, 0x78, 0x6E, 0x3B, 0xAE, 0xBF, 0x7B, 0x4C, 0xC1,
    )

    fun crc16(b: ByteArray, from: Int, len: Int): Int {
        var r = 0xFFFF
        for (i in from until from + len) {
            r = r xor ((b[i].toInt() and 0xFF) shl 8)
            repeat(8) { r = if (r and 0x8000 != 0) (r shl 1) xor 0x1021 else r shl 1; r = r and 0xFFFF }
        }
        return r
    }

    /** Frame length announced by the byte before the first block: 0x0F or 0xF0, whichever is nearer bit for bit. */
    fun length(frame: ByteArray): Int {
        val b = frame[0x38].toInt() and 0xFF
        return if (Integer.bitCount(b xor 0xF0) < Integer.bitCount(b xor 0x0F)) EXT_LEN else STD_LEN
    }

    // Reed-Solomon RS(255, 231) over GF(2^8) with x^8+x^4+x^3+x^2+1, roots α^0..α^23, as rs41mod uses it. Two
    // codewords are interleaved: the even and odd bytes from 0x38 to the end of a long frame (a short one is zero
    // padded), with their 24 parity bytes each at 0x08 and 0x20. Codeword byte i is the coefficient of x^i.
    private const val RS_R = 24
    private const val RS_K = 231
    private const val MSG_POS = 0x38
    private const val PAR_POS = 0x08
    /** Bytes of a codeword tried both ways by [mend]. */
    private const val SWAPS = 6
    private val EXP = IntArray(512)
    private val LOG = IntArray(256)
    private val GEN: IntArray

    init {
        var x = 1
        for (i in 0 until 255) { EXP[i] = x; LOG[x] = i; x = x shl 1; if (x and 0x100 != 0) x = x xor 0x11D }
        for (i in 255 until 512) EXP[i] = EXP[i - 255]
        var g = intArrayOf(1)
        for (i in 0 until RS_R) {
            val n = IntArray(g.size + 1)
            for (k in g.indices) { n[k + 1] = n[k + 1] xor g[k]; n[k] = n[k] xor mul(g[k], EXP[i]) }
            g = n
        }
        GEN = g
    }

    private fun mul(a: Int, b: Int) = if (a == 0 || b == 0) 0 else EXP[LOG[a] + LOG[b]]
    private fun inv(a: Int) = EXP[255 - LOG[a]]
    private fun pow(i: Int) = EXP[((i % 255) + 255) % 255]

    /** The 24 parity bytes of a 231-byte message (for tests and for checking). */
    fun rsParity(msg: IntArray): IntArray {
        val r = IntArray(255)
        for (i in 0 until RS_K) r[RS_R + i] = msg[i]
        for (d in 254 downTo RS_R) {
            val c = r[d]
            if (c != 0) for (k in 0..RS_R) r[d - RS_R + k] = r[d - RS_R + k] xor mul(c, GEN[k])
        }
        return r.copyOf(RS_R)
    }

    /** What the 24 checks of the codeword [cw] give: all zero when it is whole. */
    private fun syndromes(cw: IntArray) = IntArray(RS_R) { j -> var v = 0; for (i in 254 downTo 0) v = (if (v == 0) 0 else EXP[LOG[v] + j]) xor cw[i]; v }

    /**
     * From a codeword's checks [s], not all zero: its bad bytes, up to 12, into [pos] and what each is off by into [off]. Returns how
     * many, or −1 if it cannot.
     */
    private fun locate(s: IntArray, pos: IntArray, off: IntArray): Int {
        // Berlekamp-Massey for the error locator.
        val c = IntArray(RS_R + 1).also { it[0] = 1 }
        var bb = IntArray(RS_R + 1).also { it[0] = 1 }
        var l = 0
        var m = 1
        var bd = 1
        for (n in 0 until RS_R) {
            var d = s[n]
            for (i in 1..l) d = d xor mul(c[i], s[n - i])
            if (d == 0) { m++; continue }
            val coef = mul(d, inv(bd))
            val t = if (2 * l <= n) c.copyOf() else bb
            for (i in 0..RS_R - m) c[i + m] = c[i + m] xor mul(coef, bb[i])
            if (2 * l <= n) { l = n + 1 - l; bb = t; bd = d; m = 1 } else m++
            if (l > RS_R / 2) return -1
        }
        // Error evaluator Ω = S·Λ mod x^24, then Chien search and Forney (first root α^0: e = X·Ω(X⁻¹)/Λ'(X⁻¹)).
        val om = IntArray(RS_R)
        for (i in 0 until RS_R) for (k in 0..minOf(i, l)) om[i] = om[i] xor mul(c[k], s[i - k])
        var found = 0
        for (i in 0 until 255) {
            val x = (255 - i) % 255
            var lam = 0
            for (k in l downTo 0) lam = (if (lam == 0) 0 else EXP[LOG[lam] + x]) xor c[k]
            if (lam != 0) continue
            if (found == l) return -1
            val xi = EXP[x]
            var o = 0
            for (k in RS_R - 1 downTo 0) o = mul(o, xi) xor om[k]
            var dl = 0
            var xp = 1
            for (k in 1..l step 2) { dl = dl xor mul(c[k], xp); xp = mul(xp, mul(xi, xi)) }
            if (dl == 0) return -1
            pos[found] = i
            off[found++] = mul(EXP[i], mul(o, inv(dl)))
        }
        return if (found == l) l else -1
    }

    /** Corrects up to 12 bad bytes of [cw] in place; returns how many were bad, or −1 if it cannot. */
    fun rsDecode(cw: IntArray): Int {
        val s = syndromes(cw)
        if (s.all { it == 0 }) return 0
        val pos = IntArray(RS_R / 2)
        val off = IntArray(RS_R / 2)
        val n = locate(s, pos, off)
        for (k in 0 until n) cw[pos[k]] = cw[pos[k]] xor off[k]
        return n
    }

    /** Where byte [i] of codeword [w] is in the frame. */
    private fun place(w: Int, i: Int) = if (i < RS_R) PAR_POS + RS_R * w + i else MSG_POS + 2 * (i - RS_R) + w

    /**
     * Corrects in place what [correct] alone could not, from how sure each byte of [frame] was ([sure]) and its second choice (what
     * [other] changes in it): the six least sure bytes of each codeword are swapped for theirs in every combination until twelve wrong
     * bytes or fewer are left. Six well chosen swaps read a frame some 0.3 dB weaker. A codeword that cannot be mended is left as it is.
     */
    fun mend(frame: ByteArray, sure: FloatArray, other: IntArray) {
        val pos = IntArray(RS_R / 2)
        val off = IntArray(RS_R / 2)
        val weak = IntArray(SWAPS)
        for (w in 0..1) {
            val cw = IntArray(255) { val at = place(w, it); if (at < frame.size) frame[at].toInt() and 0xFF else 0 }
            val s = syndromes(cw)
            if (s.all { it == 0 }) continue
            var n = 0
            for (i in 0 until 255) {
                val at = place(w, i)
                if (at >= frame.size) break
                if (n == SWAPS && sure[at] >= sure[place(w, weak[n - 1])]) continue
                var j = if (n < SWAPS) n++ else n - 1
                while (j > 0 && sure[place(w, weak[j - 1])] > sure[at]) { weak[j] = weak[j - 1]; j-- }
                weak[j] = i
            }
            // In the order of a Gray code: one swap more or less at a time, which changes the checks by that byte's alone.
            for (t in 0 until (1 shl SWAPS)) {
                if (t > 0) {
                    val i = weak[Integer.numberOfTrailingZeros(t)]
                    val d = other[place(w, i)]
                    cw[i] = cw[i] xor d
                    for (j in 0 until RS_R) s[j] = s[j] xor mul(d, pow(i * j))
                }
                val bad = if (s.all { it == 0 }) 0 else locate(s, pos, off)
                // A "fix" in the padding of a short frame is none.
                if (bad < 0 || (0 until bad).any { place(w, pos[it]) >= frame.size }) continue
                for (k in 0 until bad) cw[pos[k]] = cw[pos[k]] xor off[k]
                for (i in 0 until 255) { val at = place(w, i); if (at < frame.size) frame[at] = cw[i].toByte() }
                break
            }
        }
    }

    /**
     * Applies the frame's Reed-Solomon correction. Returns the corrected frame and how many bytes were mended, or
     * null if either codeword is beyond repair (the blocks' own CRCs then decide what is kept).
     */
    fun correct(frame: ByteArray): Pair<ByteArray, Int>? {
        if (frame.size < STD_LEN) return null
        val buf = frame.copyOf(EXT_LEN)
        var total = 0
        for (w in 0..1) {
            val cw = IntArray(255)
            for (i in 0 until RS_R) cw[i] = buf[PAR_POS + RS_R * w + i].toInt() and 0xFF
            for (i in 0 until RS_K) cw[RS_R + i] = buf[MSG_POS + 2 * i + w].toInt() and 0xFF
            val before = cw.copyOf()
            val n = rsDecode(cw)
            if (n < 0) return null
            for (i in 0 until 255) if (cw[i] != before[i]) {
                val at = place(w, i)
                if (at >= frame.size) return null // a "fix" in the padding of a short frame: not this frame
                buf[at] = cw[i].toByte()
            }
            total += n
        }
        return buf.copyOf(frame.size) to total
    }

    private fun u16(b: ByteArray, o: Int) = (b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8)
    private fun s16(b: ByteArray, o: Int) = u16(b, o).toShort().toInt()
    private fun s32(b: ByteArray, o: Int) = u16(b, o) or (u16(b, o + 2) shl 16)

    /** WGS84 ECEF (m) to latitude, longitude (degrees) and ellipsoidal height (m). */
    fun ecefToGeo(x: Double, y: Double, z: Double): Triple<Double, Double, Double> {
        val a = 6378137.0
        val b = 6356752.31424518
        val e2 = (a * a - b * b) / (a * a)
        val ee2 = (a * a - b * b) / (b * b)
        val lam = atan2(y, x)
        val p = sqrt(x * x + y * y)
        val t = atan2(z * a, p * b)
        val phi = atan2(z + ee2 * b * sin(t) * sin(t) * sin(t), p - e2 * a * cos(t) * cos(t) * cos(t))
        val r = a / sqrt(1 - e2 * sin(phi) * sin(phi))
        return Triple(Math.toDegrees(phi), Math.toDegrees(lam), p / cos(phi) - r)
    }

    /**
     * Whether a descrambled [frame] is one: its Reed-Solomon code can be corrected, or it still tells a serial number or a position. Any
     * other block that checks may do so by chance, and noise is often tried.
     */
    fun sound(frame: ByteArray): Boolean = parse(frame)?.let { it.serial != null || it.lat != null || correct(frame) != null } ?: false

    /**
     * Parses a descrambled frame after its Reed-Solomon correction; blocks whose CRC still fails are skipped. Null if
     * no block was valid. [calibration] gives what is known of the sonde of a serial number, completed here; without it
     * the weather is not worked out ([Rs41Reader]).
     */
    fun parse(raw: ByteArray, calibration: ((String) -> Rs41Calibration)? = null): SondeFrame? {
        val frame = correct(raw)?.first ?: raw
        val len = minOf(length(frame), frame.size)
        var pos = 0x39
        var serial: String? = null
        var nb: Int? = null
        var batt: Double? = null
        var geo: Triple<Double, Double, Double>? = null
        var speed: Double? = null
        var course: Double? = null
        var climb: Double? = null
        var sats: Int? = null
        var cal: Rs41Calibration? = null
        var weatherAt = -1
        var weatherLen = 0
        var encrypted = false
        var valid = 0
        while (pos + 4 <= len) {
            val id = frame[pos].toInt() and 0xFF
            val n = frame[pos + 1].toInt() and 0xFF
            if (pos + 2 + n + 2 > len) break
            val ok = crc16(frame, pos + 2, n) == u16(frame, pos + 2 + n)
            val d = pos + 2
            if (ok) {
                valid++
                when (id) {
                    0x79 -> if (n >= 11) {
                        nb = u16(frame, d)
                        serial = String(frame, d + 2, 8, Charsets.US_ASCII).trim { it <= ' ' }.takeIf { s -> s.all { it.isLetterOrDigit() } }
                        batt = (frame[d + 10].toInt() and 0xFF) / 10.0
                        cal = serial?.let { calibration?.invoke(it) }
                        if (n >= 40) cal?.put(frame[d + 23].toInt() and 0xFF, frame, d + 24)
                    }
                    // The measurements: with the pressure's, or without (RS41-SGM).
                    0x7A, 0x7F -> if (n >= (if (id == 0x7A) 42 else 27)) { weatherAt = d; weatherLen = n }
                    0x80 -> encrypted = true
                    // The satellites of the firmware that sends 0x82: a 4-bit status for each one heard, after the list of them.
                    0x83 -> if (n >= 41) sats = (25 until 41).sumOf { i -> val s = frame[d + i].toInt() and 0xFF; (if (s and 15 != 0) 1 else 0) + (if (s shr 4 != 0) 1 else 0) }
                    0x7B, 0x82 -> if (n >= 18) {
                        val x = s32(frame, d) / 100.0
                        val y = s32(frame, d + 4) / 100.0
                        val z = s32(frame, d + 8) / 100.0
                        val g = ecefToGeo(x, y, z)
                        if (g.third in -1000.0..80_000.0) {
                            geo = g
                            val vx = s16(frame, d + 12) / 100.0
                            val vy = s16(frame, d + 14) / 100.0
                            val vz = s16(frame, d + 16) / 100.0
                            val phi = Math.toRadians(g.first)
                            val lam = Math.toRadians(g.second)
                            val vN = -vx * sin(phi) * cos(lam) - vy * sin(phi) * sin(lam) + vz * cos(phi)
                            val vE = -vx * sin(lam) + vy * cos(lam)
                            climb = vx * cos(phi) * cos(lam) + vy * cos(phi) * sin(lam) + vz * sin(phi)
                            speed = sqrt(vN * vN + vE * vE)
                            course = (Math.toDegrees(atan2(vE, vN)) + 360) % 360
                            if (id == 0x7B && n >= 19) sats = frame[d + 18].toInt() and 0xFF
                        }
                    }
                }
            }
            pos += 2 + n + 2
        }
        if (valid == 0) return null
        val w = if (weatherAt >= 0) cal?.weather(frame, weatherAt, weatherLen, geo?.third) else null
        return SondeFrame(
            if (encrypted) "RS41-SGM" else cal?.type ?: "RS41", serial, nb, batt, geo?.first, geo?.second, geo?.third, speed, course, climb, sats,
            w?.tempC, w?.humidity, w?.pressureHpa, encrypted,
        )
    }
}

/**
 * The RS41's frames from complex baseband at [sampleRate] (50 kS/s in the sonde tool), the channel open to a sonde anywhere within 12 kHz of
 * its middle: 20 ppm of this radio's error is 8 kHz. A frame is found by the end of its preamble and its header
 * ([FarSync]), then read by following its phase ([CpmReader]), and its Reed-Solomon code is given how sure each byte was. Half the frames are
 * read at 6.5 dB per bit for a ±2.4 kHz sonde (8.6 with the FM discriminator there was, 9.4 and more off tune), at 4.4 for one of ±1.9 kHz.
 */
class Rs41Demodulator(sampleRate: Double, private val onFrame: (ByteArray) -> Unit) {
    private val sync = FarSync(
        sampleRate, Rs41.BAUD.toDouble(), BT, INDEXES, listOf(ByteArray(PREAMBLE + HEADER) { if (it < PREAMBLE) (it and 1).toByte() else header(it - PREAMBLE) }),
        REACH_HZ, 0.2f, 0.02, bits(Rs41.STD_LEN), bits(Rs41.EXT_LEN),
    ) { read(it) }
    private val readers = INDEXES.map { CpmReader(CpmShape.gaussian(it, BT), clock = 0.01f, stretch = 0.01f) }
    private val soft = FloatArray(Rs41.EXT_LEN * 8 + 8)
    private val known = Array(2) { up -> ByteArray(HEADER) { (header(it).toInt() xor up).toByte() } }

    var frames = 0
        private set

    fun feed(re: FloatArray, im: FloatArray, n: Int) = sync.feed(re, im, n)

    private fun read(s: FarSync): Int {
        var frame = bytes(s, Rs41.STD_LEN)
        if (Rs41.length(frame) == Rs41.EXT_LEN) {
            if (s.symbols < bits(Rs41.EXT_LEN)) return bits(Rs41.EXT_LEN)
            frame = bytes(s, Rs41.EXT_LEN)
        }
        if (!Rs41.sound(frame)) return 0
        frames++
        SdrHealth.good()
        onFrame(frame)
        return PREAMBLE + frame.size * 8
    }

    /** The [len] bytes of the frame found, descrambled and mended. */
    private fun bytes(s: FarSync, len: Int): ByteArray {
        val up = if (s.swapped) 1 else 0
        readers[s.index].read(s.re, s.im, s.to, s.start + (PREAMBLE + 0.5) * s.sps, s.sps, s.turn, len * 8, soft, known = known[up], trust = PREAMBLE + HEADER)
        val frame = ByteArray(len)
        val sure = FloatArray(len) { Float.MAX_VALUE }
        val other = IntArray(len)
        for (k in 0 until len * 8) {
            val bit = 1 shl (k % 8)
            if ((soft[k] > 0) != s.swapped) frame[k / 8] = (frame[k / 8].toInt() or bit).toByte()
            val a = abs(soft[k])
            if (a < sure[k / 8]) { sure[k / 8] = a; other[k / 8] = bit }
        }
        for (i in frame.indices) frame[i] = (frame[i].toInt() xor Rs41.MASK[i % 64]).toByte()
        if (Rs41.correct(frame) == null) Rs41.mend(frame, sure, other)
        return frame
    }

    private companion object {
        const val BT = 0.5
        /** Modulation indexes looked for: deviations of 1.7 to 2.9 kHz. The datasheet's 4.8 kHz between tones is 1.0; sondes are heard down to 0.78. */
        val INDEXES = doubleArrayOf(0.7, 0.8, 0.9, 1.0, 1.1, 1.2)
        /** Bits of the preamble, which alternates, looked for with the 64 of the header: a sonde sends 320. */
        const val PREAMBLE = 32
        const val HEADER = 64
        const val REACH_HZ = 12_000.0

        fun header(k: Int): Byte = (Rs41.HEADER_BITS[k] - '0').toByte()
        /** What a frame of [len] bytes lasts from the preamble's first bit looked for, and what the reader needs behind it. */
        fun bits(len: Int) = PREAMBLE + len * 8 + 4
    }
}

/**
 * Plain complex FIR low-pass and decimator for float samples. Its window is Blackman's, or Kaiser's when told how far down the rest must be ([downDb]):
 * that one cuts more sharply with as many taps.
 */
class FloatDecimator(private val decim: Int, cutoff: Double, taps: Int = 64, downDb: Double? = null) {
    private val h: FloatArray
    private val n = taps
    private val hr = FloatArray(taps * 2)
    private val hi = FloatArray(taps * 2)
    private var pos = 0
    private var phase = 0

    init {
        val raw = DoubleArray(taps) { i ->
            val m = i - (taps - 1) / 2.0
            val sinc = if (m == 0.0) 2 * cutoff else sin(2 * PI * cutoff * m) / (PI * m)
            sinc * (0.42 - 0.5 * cos(2 * PI * i / (taps - 1)) + 0.08 * cos(4 * PI * i / (taps - 1)))
        }
        val sum = raw.sum()
        h = if (downDb != null) kaiserLowPass(taps, cutoff, downDb) else FloatArray(taps) { (raw[it] / sum).toFloat() }
    }

    fun process(re: FloatArray, im: FloatArray, len: Int, outRe: FloatArray, outIm: FloatArray): Int {
        var o = 0
        for (i in 0 until len) {
            hr[pos] = re[i]; hr[pos + n] = re[i]
            hi[pos] = im[i]; hi[pos + n] = im[i]
            pos++
            if (pos == n) pos = 0
            if (++phase == decim) {
                phase = 0
                var ar = 0f
                var ai = 0f
                for (k in 0 until n) { ar += h[k] * hr[pos + k]; ai += h[k] * hi[pos + k] }
                outRe[o] = ar; outIm[o] = ai; o++
            }
        }
        return o
    }
}

/** What is known about one sonde, built from its successive frames. */
class Sonde(val serial: String, model: String) {
    var model = model
        internal set
    var frameNumber: Int? = null
    var batteryV: Double? = null
    var lat: Double? = null
    var lon: Double? = null
    var altitudeM: Double? = null
    var maxAltitudeM: Double? = null
    var speedMs: Double? = null
    var courseDeg: Double? = null
    var climbMs: Double? = null
    var satellites: Int? = null
    var tempC: Double? = null
    var humidity: Double? = null
    var pressureHpa: Double? = null
    var encrypted = false
    var frames = 0
    var lastSeenMs = 0L
    val track = ArrayList<DoubleArray>() // lat, lon, altitude
    /** Wind profile from the sonde's own drift: altitude, east and north speed, one sample per 100 m layer. */
    val winds = LinkedHashMap<Int, DoubleArray>()

    companion object {
        /** Whether two fixes (latitude, longitude, altitude) are farther apart than a sonde goes between two frames, some of them lost. */
        internal fun far(la: Double, lo: Double, al: Double, la2: Double, lo2: Double, al2: Double) =
            abs(la - la2) > 0.02 || abs(lo - lo2) * cos(Math.toRadians(la)) > 0.02 || abs(al - al2) > 1_000
    }
}

/**
 * Groups frames by serial number. A frame whose identity was lost goes to the last sonde heard, unless its model or its position says that
 * it is another one's.
 */
class SondeTracker {
    val sondes = LinkedHashMap<String, Sonde>()
    private var last: String? = null

    fun update(f: SondeFrame, nowMs: Long) {
        val serial = f.serial ?: last ?: return
        if (f.serial == null) sondes[serial]?.let { s ->
            if (!s.model.startsWith(f.model) && !f.model.startsWith(s.model)) return
            val la = s.lat; val lo = s.lon; val al = s.altitudeM
            if (la != null && lo != null && al != null && f.lat != null && f.lon != null && f.altitudeM != null && Sonde.far(la, lo, al, f.lat, f.lon, f.altitudeM)) return
        }
        last = serial
        val s = sondes.getOrPut(serial) { Sonde(serial, f.model) }
        s.frames++
        s.lastSeenMs = nowMs
        f.frameNumber?.let { s.frameNumber = it }
        f.batteryV?.let { s.batteryV = it }
        f.satellites?.let { s.satellites = it }
        // "RS41", then exactly which one.
        if (f.model.length > s.model.length && f.model.startsWith(s.model)) s.model = f.model
        f.tempC?.let { s.tempC = it }
        f.humidity?.let { s.humidity = it }
        f.pressureHpa?.let { s.pressureHpa = it }
        if (f.encrypted) s.encrypted = true else if (f.lat != null) s.encrypted = false
        if (f.lat != null && f.lon != null && f.altitudeM != null) {
            s.lat = f.lat; s.lon = f.lon; s.altitudeM = f.altitudeM
            s.maxAltitudeM = maxOf(s.maxAltitudeM ?: f.altitudeM, f.altitudeM)
            s.speedMs = f.speedMs; s.courseDeg = f.courseDeg; s.climbMs = f.climbMs
            if (f.speedMs != null && f.courseDeg != null) {
                val (e, n) = SondeLanding.components(f.speedMs, f.courseDeg)
                s.winds[(f.altitudeM / 100).toInt()] = doubleArrayOf(f.altitudeM, e, n)
            }
            // One point every ~10 m of altitude change keeps a whole flight (up to ~35 km) to a few thousand points.
            val prev = s.track.lastOrNull()
            if (prev == null || kotlin.math.abs(prev[2] - f.altitudeM) >= 10 || s.track.size < 2) {
                s.track += doubleArrayOf(f.lat, f.lon, f.altitudeM)
                if (s.track.size > 5000) s.track.removeAt(0)
            }
        }
    }

    /** Sondes not heard for 30 min are forgotten. */
    fun prune(nowMs: Long) {
        sondes.values.removeAll { nowMs - it.lastSeenMs > 30 * 60_000 }
    }
}
