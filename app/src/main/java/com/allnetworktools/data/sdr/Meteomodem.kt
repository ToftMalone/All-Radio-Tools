package com.allnetworktools.data.sdr

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Meteomodem M10 and M20 radiosondes, launched by Météo-France. Frame formats as documented by the open-source
 * rs1729/RS decoders (m10mod, mXXmod): FSK symbols at 9615 Bd (M10) or 9600 Bd (M20), two a bit (BAUD_RATE with
 * symlen 2 there), so 4807 and 4800 bit/s, MSB first, a bit being 1 when its two symbols differ. Byte 0 is the frame
 * length, byte 1 the type, and the last two bytes a 16-bit check over everything before them.
 */
object Meteomodem {
    /** Symbol rates (two symbols a bit). */
    const val M10_BAUD = 9615.0
    const val M20_BAUD = 9600.0
    const val M10_LEN = 0x64 + 1
    const val M20_LEN = 0x45 + 1

    /** Frame starts the demodulator looks for: length and type bytes, with the symbol rate of that model. */
    val HEADERS = listOf(
        Triple(byteArrayOf(0x64, 0x9F.toByte()), M10_BAUD, M10_LEN), // M10, Trimble GPS
        Triple(byteArrayOf(0x64, 0xAF.toByte()), M10_BAUD, M10_LEN), // M10+, Gtop GPS
        Triple(byteArrayOf(0x45, 0x20), M20_BAUD, M20_LEN), // M20
    )

    private fun updateCheck(c: Int, byte: Int): Int {
        var b = byte and 0xFF
        val c1 = c and 0xFF
        b = (b shr 1) or ((b and 1) shl 7)
        b = b xor ((b shr 2) and 0xFF)
        val t6 = (c and 1) xor ((c shr 2) and 1) xor ((c shr 4) and 1)
        val t7 = ((c shr 1) and 1) xor ((c shr 3) and 1) xor ((c shr 5) and 1)
        val t = (c and 0x3F) or (t6 shl 6) or (t7 shl 7)
        var s = (c shr 7) and 0xFF
        s = s xor ((s shr 2) and 0xFF)
        val c0 = b xor t xor s
        return ((c1 shl 8) or c0) and 0xFFFF
    }

    /** The frame check over the first [len] bytes. */
    fun check(f: ByteArray, len: Int): Int {
        var cs = 0
        for (i in 0 until len) cs = updateCheck(cs, f[i].toInt())
        return cs and 0xFFFF
    }

    private fun u8(b: ByteArray, o: Int) = b[o].toInt() and 0xFF
    private fun be16s(b: ByteArray, o: Int) = ((u8(b, o) shl 8) or u8(b, o + 1)).toShort().toInt()
    private fun be24(b: ByteArray, o: Int) = (u8(b, o) shl 16) or (u8(b, o + 1) shl 8) or u8(b, o + 2)
    private fun be32(b: ByteArray, o: Int) = (u8(b, o) shl 24) or (u8(b, o + 1) shl 16) or (u8(b, o + 2) shl 8) or u8(b, o + 3)

    /** True when [f] is a complete frame of a known model whose check matches. */
    fun valid(f: ByteArray): Boolean {
        if (f.size < 3) return false
        val len = when {
            u8(f, 0) == 0x64 && (u8(f, 1) == 0x9F || u8(f, 1) == 0xAF) -> M10_LEN
            u8(f, 0) == 0x45 && u8(f, 1) == 0x20 -> M20_LEN
            else -> return false
        }
        if (f.size < len) return false
        val cs = (u8(f, len - 2) shl 8) or u8(f, len - 1)
        return check(f, len - 2) == cs
    }

    private fun course(ve: Double, vn: Double): Double {
        val d = Math.toDegrees(atan2(ve, vn))
        return if (d < 0) d + 360 else d
    }

    /** Decodes a frame that passed [valid]. */
    fun parse(f: ByteArray): SondeFrame? {
        if (!valid(f)) return null
        return when (u8(f, 1)) {
            0x9F -> {
                // Trimble GPS packet: ENU velocity in 0.005 m/s, position in 2^32/360 units, altitude in mm.
                val ve = be16s(f, 0x04) / 200.0
                val vn = be16s(f, 0x06) / 200.0
                val vu = be16s(f, 0x08) / 200.0
                val scale = (1 shl 30) / 90.0
                val lat = be32(f, 0x0E) / scale
                val lon = be32(f, 0x12) / scale
                val alt = be32(f, 0x16) / 1000.0
                val sats = u8(f, 0x1E)
                val ok = u8(f, 0x02) == 0x20 && lat in -90.0..90.0 && lon in -180.0..180.0 && alt in -500.0..60_000.0
                SondeFrame(
                    "M10", m10Serial(f), u8(f, 0x62), m10Battery(f),
                    lat.takeIf { ok }, lon.takeIf { ok }, alt.takeIf { ok },
                    sqrt(ve * ve + vn * vn).takeIf { ok }, course(ve, vn).takeIf { ok }, vu.takeIf { ok }, sats.takeIf { ok },
                )
            }
            0xAF -> {
                // Gtop GPS: position in 1e-6 degrees, altitude in cm (24 bits, signed), ENU velocity in cm/s.
                val lat = be32(f, 0x04) / 1e6
                val lon = be32(f, 0x08) / 1e6
                val alt = (be24(f, 0x0C).let { if (it and 0x800000 != 0) it - 0x1000000 else it }) / 100.0
                val ve = be16s(f, 0x0F) / 100.0
                val vn = be16s(f, 0x11) / 100.0
                val vu = be16s(f, 0x13) / 100.0
                val ok = lat in -90.0..90.0 && lon in -180.0..180.0 && (lat != 0.0 || lon != 0.0) && alt in -500.0..60_000.0
                SondeFrame(
                    "M10+", m10Serial(f), u8(f, 0x62), m10Battery(f),
                    lat.takeIf { ok }, lon.takeIf { ok }, alt.takeIf { ok },
                    sqrt(ve * ve + vn * vn).takeIf { ok }, course(ve, vn).takeIf { ok }, vu.takeIf { ok }, null,
                )
            }
            0x20 -> {
                // Position in 1e-6 degrees, altitude in cm, velocities in cm/s.
                val lat = be32(f, 0x1C) / 1e6
                val lon = be32(f, 0x20) / 1e6
                val alt = be24(f, 0x08) / 100.0
                val ve = be16s(f, 0x0B) / 100.0
                val vn = be16s(f, 0x0D) / 100.0
                val vu = be16s(f, 0x18) / 100.0
                val ok = lat in -90.0..90.0 && lon in -180.0..180.0 && (lat != 0.0 || lon != 0.0) && alt < 60_000
                SondeFrame(
                    "M20", m20Serial(f), u8(f, 0x15), u8(f, 0x26) * 3.3 / 255, // upper 8 bits of the ADC
                    lat.takeIf { ok }, lon.takeIf { ok }, alt.takeIf { ok },
                    sqrt(ve * ve + vn * vn).takeIf { ok }, course(ve, vn).takeIf { ok }, vu.takeIf { ok }, null,
                )
            }
            else -> null
        }
    }

    /** Battery voltage of an M10 (four AA cells): a 10-bit ADC reading behind a 2.709 divider, 2.5 V full scale. */
    fun m10Battery(f: ByteArray): Double = ((u8(f, 0x46) shl 8) or u8(f, 0x45)) * 2.709 * 2.5 / 1023

    /** Serial number as printed on the M10 label, e.g. "805-2-31234". */
    fun m10Serial(f: ByteArray): String {
        val b2 = u8(f, 0x5D + 2)
        val w = u8(f, 0x5D + 3) or (u8(f, 0x5D + 4) shl 8)
        return "%X%02d-%X-%d%04d".format((b2 shr 4) and 0xF, b2 and 0xF, u8(f, 0x5D) and 0xF, (w shr 13) and 7, w and 0x1FFF)
    }

    /** Serial number of an M20, e.g. "108-2-10123": year and month of make, then the unit. */
    fun m20Serial(f: ByteArray): String {
        val sn = u8(f, 0x12) or (u8(f, 0x13) shl 8) or (u8(f, 0x14) shl 16)
        val ym = sn and 0x7F
        return "%d%02d-%d-%d%04d".format(ym / 12, ym % 12 + 1, ((sn shr 7) and 7) + 1, (sn shr 23) and 1, (sn shr 10) and 0x1FFF)
    }
}

/**
 * Demodulator for Meteomodem sondes from complex baseband at [sampleRate] (100 kS/s in the sonde tool). The channel is
 * centred on the sonde (this radio's error and the sonde's drift) and narrowed to ±10 kHz; each symbol (9615 Bd for the
 * M10, 9600 Bd for the M20, two symbols a bit) is one of two tones, about ±4.3 kHz, and the energy of each tone's
 * correlation over the last symbol is compared (no threshold at low signal, as an FM discriminator has, about 3 dB
 * further). Frames are found by correlation
 * with the symbols of each model's first two bytes (either polarity). Every bit ends with a change of level, so the level
 * each bit ends on is read from both symbols of that change (twice the energy of one symbol), and a bit is 1 when it
 * ends on the same level as the bit before. The bit clock follows the sonde's (those changes say how early or late it
 * reads), the weakest levels of a frame that fails its check are mended against it, and only frames whose check matches
 * are passed on.
 */
class MeteomodemDemodulator(private val sampleRate: Double, private val onFrame: (ByteArray) -> Unit) {
    private class Pattern(val bytes: ByteArray, val baud: Double, val len: Int, sampleRate: Double) {
        val symLen = sampleRate / baud
        val symbols: IntArray = run {
            // Each pair of symbols differs for a 1 and repeats for a 0, and the next pair starts on the other level.
            val out = IntArray(bytes.size * 16)
            var prev = 1
            var k = 0
            for (b in bytes) for (i in 7 downTo 0) {
                val bit = (b.toInt() shr i) and 1
                val s1 = -prev
                val s2 = if (bit == 1) -s1 else s1
                out[k++] = s1; out[k++] = s2
                prev = s2
            }
            out
        }
        val offsets = IntArray(symbols.size) { ((it + 0.5) * symLen).roundToInt() }
        /** Samples a frame needs from its start: its symbols, one more either side, and room for a sonde clock off by 0.2 %. */
        val span: Int get() = ((len * 16 + 2) * symLen * 1.002).toInt() + 4
    }

    private val patterns = Meteomodem.HEADERS.map { (b, baud, len) -> Pattern(b, baud, len, sampleRate) }
    private val centre = CarrierCentre(sampleRate, CHANNEL_HZ, taps = 61, bursty = false)
    private var cRe = FloatArray(0)
    private var cIm = FloatArray(0)
    private val win = (sampleRate / Meteomodem.M10_BAUD).roundToInt().coerceAtLeast(1)
    private val cap = 1 shl 17
    private val s = FloatArray(cap)
    private var count = 0
    private var boxIdx = 0
    private val upRe = FloatArray(win); private val upIm = FloatArray(win)
    private val dnRe = FloatArray(win); private val dnIm = FloatArray(win)
    private var sUr = 0f; private var sUi = 0f; private var sDr = 0f; private var sDi = 0f
    // The tones' oscillator: cos and sin of the phase, turned by one sample's worth each sample.
    private var nc = 1f
    private var ns = 0f
    private val rc = cos(2 * PI * TONE_HZ / sampleRate).toFloat()
    private val rs = sin(2 * PI * TONE_HZ / sampleRate).toFloat()
    private var renorm = 0
    private var scanFrom = 0
    private var z = FloatArray(0)
    private var lv = ByteArray(0)

    var frames = 0
        private set

    fun feed(re: FloatArray, im: FloatArray, n: Int) {
        if (cRe.size < n) { cRe = FloatArray(n); cIm = FloatArray(n) }
        centre.process(re, im, n, cRe, cIm)
        for (i in 0 until n) {
            val xr = cRe[i]
            val xi = cIm[i]
            // The signal brought down by the upper tone and up by the lower one, each summed over the last symbol.
            val ur = xr * nc + xi * ns; val ui = xi * nc - xr * ns
            val dr = xr * nc - xi * ns; val di = xi * nc + xr * ns
            sUr += ur - upRe[boxIdx]; upRe[boxIdx] = ur
            sUi += ui - upIm[boxIdx]; upIm[boxIdx] = ui
            sDr += dr - dnRe[boxIdx]; dnRe[boxIdx] = dr
            sDi += di - dnIm[boxIdx]; dnIm[boxIdx] = di
            if (++boxIdx == win) boxIdx = 0
            val t = nc * rc - ns * rs
            ns = ns * rc + nc * rs
            nc = t
            if (++renorm == 1024) { renorm = 0; val g = 1f / sqrt(nc * nc + ns * ns); nc *= g; ns *= g }
            if (count == cap) compact()
            s[count++] = (sUr * sUr + sUi * sUi) - (sDr * sDr + sDi * sDi)
        }
        scan()
    }

    private fun compact() {
        scan()
        if (scanFrom == 0) scanFrom = count / 2
        val drop = scanFrom
        System.arraycopy(s, drop, s, 0, count - drop)
        count -= drop
        scanFrom = 0
        // The running sums' rounding, cleared now and then.
        sUr = upRe.sum(); sUi = upIm.sum(); sDr = dnRe.sum(); sDi = dnIm.sum()
    }

    /** Normalised correlation of [p] at sample [at]. */
    private fun corr(p: Pattern, at: Int): Float {
        var mean = 0f
        for (o in p.offsets) mean += s[at + o]
        mean /= p.offsets.size
        var c = 0f
        var norm = 0f
        for (k in p.offsets.indices) {
            val v = s[at + p.offsets[k]] - mean
            c += p.symbols[k] * v
            norm += abs(v)
        }
        return if (norm > 0) c / norm else 0f
    }

    /** The tones' energy difference between samples, at [x]. */
    private fun y(x: Double): Float {
        val i = x.toInt()
        val f = (x - i).toFloat()
        return s[i] + f * (s[i + 1] - s[i])
    }

    /** The frame of [p] whose first symbol is centred on sample [at], or null when it fails its check, mended or not. */
    private fun read(p: Pattern, at: Int): ByteArray? {
        val n = p.len * 8
        if (z.size < n + 1) { z = FloatArray(n + 1); lv = ByteArray(n + 1) }
        var period = p.symLen
        var x = at + 0.5 * period
        // The size of a change of level, from the header's.
        var amp = 0f
        for (k in 0 until 16) amp += abs(y(x + (2 * k - 1) * period) - y(x + 2 * k * period))
        amp /= 32
        if (amp <= 0f) return null
        // z[k]: the level bit k - 1 ends on, from the symbol that ends it and the one after (always the other level).
        var before = y(x - period)
        for (k in 0..n) {
            val a = y(x)
            z[k] = before - a
            // Halfway through the change the energy difference is midway between the two levels: read late, it is
            // already nearer the second.
            val e = ((y(x - period / 2) - (before + a) / 2) * (if (a > before) 1f else -1f) / amp).coerceIn(-1f, 1f)
            x -= KP * e * period / 2
            period = (period - KI * e * period / 2).coerceIn(p.symLen * 0.998, p.symLen * 1.002)
            if (k == n) break
            before = y(x + period)
            x += 2 * period
        }
        for (i in 0..n) lv[i] = if (z[i] > 0) 1 else 0
        val f = ByteArray(p.len)
        fun build(): Boolean {
            java.util.Arrays.fill(f, 0)
            for (k in 0 until n) if (lv[k + 1] == lv[k]) f[k / 8] = (f[k / 8].toInt() or (0x80 shr (k % 8))).toByte()
            return Meteomodem.valid(f)
        }
        if (build()) return f
        for (i in 0..n) z[i] = abs(z[i])
        return if (SoftMend.mend(lv, z, 0, n + 1) { build() } > 0) f else null
    }

    private fun scan() {
        val longest = patterns.maxOf { it.span }
        while (scanFrom + longest < count) {
            if (scanFrom <= win + 2) { scanFrom = win + 3; continue }
            var next = scanFrom + 1
            for (p in patterns) {
                if (abs(corr(p, scanFrom)) < THRESHOLD) continue
                // The match peaks within the next symbol: the frame is read from there.
                var best = scanFrom
                var bestC = 0f
                for (d in 0..win) { val c = abs(corr(p, scanFrom + d)); if (c > bestC) { bestC = c; best = scanFrom + d } }
                val f = read(p, best)
                if (f != null) {
                    frames++
                    SdrHealth.good()
                    onFrame(f)
                    next = best + (p.len * 16 * p.symLen).toInt()
                    break
                }
                next = maxOf(next, best + 1)
            }
            scanFrom = next
        }
    }

    private companion object {
        const val THRESHOLD = 0.7f
        /**
         * Half the channel kept around the centred sonde: ±10 kHz holds the ±4.3–5.8 kHz shift at 9615 Bd, with a sixth
         * less noise than ±12 kHz.
         */
        const val CHANNEL_HZ = 10_000.0
        /** The tones looked for: between ±4.3 kHz (modulation index 0.9) and ±5.8 kHz (1.2), both quoted by rs1729. */
        const val TONE_HZ = 5_000.0
        /** How much of its timing error each change of level corrects, in phase and in rate. */
        const val KP = 0.05
        const val KI = 0.001
    }
}
