package com.allnetworktools.data.sdr

import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Graw DFM radiosondes (DFM-06, DFM-09, DFM-17), launched by Germany's DWD, Czechia and others: Manchester FSK at 2500 Bd, two symbols a
 * bit (1250 bit/s); a frame is the header 0x45CF and three blocks, a configuration block of 7 nibbles and two data blocks of 13, each
 * nibble in an interleaved Hamming(8,4) code word. The serial number comes in two halves in the configuration blocks, the GPS fix spread
 * over the data blocks 0 to 8.
 *
 * Format from the open-source rs1729/RS "dfm09mod" decoder (GPL-3.0), written afresh here.
 */
object Dfm {
    /** The symbol (chip) rate: two a bit. */
    const val BAUD = 2500.0
    const val FRAME_BITS = 280
    /** The header bits 0x45CF. */
    val HEADER = intArrayOf(0, 1, 0, 0, 0, 1, 0, 1, 1, 1, 0, 0, 1, 1, 1, 1)
    private const val CONF = 16
    private const val DAT1 = 16 + 56
    private const val DAT2 = 16 + 160
    /** Where each block starts and how many code words it has. */
    private val PARTS = arrayOf(CONF to 7, DAT1 to 13, DAT2 to 13)
    private val H = arrayOf(
        intArrayOf(0, 1, 1, 1, 1, 0, 0, 0),
        intArrayOf(1, 0, 1, 1, 0, 1, 0, 0),
        intArrayOf(1, 1, 0, 1, 0, 0, 1, 0),
        intArrayOf(1, 1, 1, 0, 0, 0, 0, 1),
    )
    private val HE = intArrayOf(0x7, 0xB, 0xD, 0xE, 0x8, 0x4, 0x2, 0x1)
    private val G = arrayOf(
        intArrayOf(1, 0, 0, 0), intArrayOf(0, 1, 0, 0), intArrayOf(0, 0, 1, 0), intArrayOf(0, 0, 0, 1),
        intArrayOf(0, 1, 1, 1), intArrayOf(1, 0, 1, 1), intArrayOf(1, 1, 0, 1), intArrayOf(1, 1, 1, 0),
    )

    /**
     * One interleaved block of [l] code words (7 or 13) from [frame] at [at]: its 4·[l] data bits, or null when a code
     * word has more than one wrong bit.
     */
    fun block(frame: IntArray, at: Int, l: Int): IntArray? {
        val out = IntArray(4 * l)
        for (i in 0 until l) {
            val cw = IntArray(8) { j -> frame[at + l * j + i] }
            var syn = 0
            for (r in 0 until 4) { var p = 0; for (j in 0 until 8) p = p xor (H[r][j] and cw[j]); syn = (syn shl 1) or p }
            if (syn != 0) { val j = HE.indexOf(syn); if (j < 0) return null; cw[j] = cw[j] xor 1 }
            for (j in 0 until 4) out[4 * i + j] = cw[j]
        }
        return out
    }

    /** The 16 code words, bit j of word d at bit j. */
    private val WORDS = IntArray(16) { d -> var w = 0; for (r in 0 until 8) { var v = 0; for (j in 0 until 4) v = v xor (G[r][j] and ((d shr (3 - j)) and 1)); w = w or (v shl r) }; w }

    /**
     * How much better than any other the nearest code word must match the soft values, in the size of the bits around
     * it: a little over half, as the bits' mean size in noise falls short of a clean bit's.
     */
    private const val MARGIN = 0.65f

    /**
     * Soft decision on the code words of a 280-bit [frame], from how sure each bit was ([soft]: positive for a 1, ±1 for
     * a bit of the mean size around it). Each word becomes the code word that best matches the soft values when it
     * beats every other by [margin]: two weak wrong bits are mended (the hard decision refuses them) and three no longer
     * turn into a wrong nibble. A word with no clear winner is left with two wrong bits, so that [block] refuses it. At
     * 8 dB per bit, a fifth more blocks than the hard decision and fewer wrong ones (39 of 180 and 3 wrong, against 32 and 5).
     */
    fun mend(frame: IntArray, soft: FloatArray, margin: Float = MARGIN) {
        for ((at, l) in PARTS) for (i in 0 until l) {
            var best = 0
            var m1 = Float.NEGATIVE_INFINITY
            var m2 = Float.NEGATIVE_INFINITY
            for (d in 0 until 16) {
                var m = 0f
                val w = WORDS[d]
                for (j in 0 until 8) { val r = soft[at + l * j + i]; m += if ((w shr j) and 1 == 1) r else -r }
                if (m > m1) { m2 = m1; m1 = m; best = d } else if (m > m2) m2 = m
            }
            // Two code words differ in at least four bits; half the difference of their matches is how far apart they are.
            val w = if ((m1 - m2) / 2 >= margin) WORDS[best] else WORDS[best] xor 0x3
            for (j in 0 until 8) frame[at + l * j + i] = (w shr j) and 1
        }
    }

    /**
     * Puts the blocks of [other], another reading of the same frame, in the place of those of [frame]: [all] that check, or only where
     * [frame]'s own does not.
     */
    fun patch(frame: IntArray, other: IntArray, all: Boolean) {
        for ((at, l) in PARTS) if (block(other, at, l) != null && (all || block(frame, at, l) == null)) System.arraycopy(other, at, frame, at, 8 * l)
    }

    fun bits(b: IntArray, from: Int, n: Int): Long { var v = 0L; for (i in 0 until n) v = (v shl 1) or b[from + i].toLong(); return v }

    /** The three blocks of a 280-bit frame (header included): configuration, data 1, data 2, each null when damaged. */
    fun blocks(frame: IntArray): Triple<IntArray?, IntArray?, IntArray?> =
        Triple(block(frame, CONF, 7), block(frame, DAT1, 13), block(frame, DAT2, 13))

    // ---- Encoder, for the tests --------------------------------------------------------------------------------

    private fun encodeBlock(data: IntArray, l: Int): IntArray {
        val cws = Array(l) { i -> IntArray(8) { r -> var v = 0; for (j in 0 until 4) v = v xor (G[r][j] and data[4 * i + j]); v } }
        return IntArray(8 * l) { k -> val j = k / l; val i = k % l; cws[i][j] }
    }

    fun nibbleBits(nibs: IntArray) = IntArray(nibs.size * 4) { (nibs[it / 4] shr (3 - it % 4)) and 1 }

    /** A frame from its three blocks of nibbles (7, 13 and 13). */
    fun frame(conf: IntArray, dat1: IntArray, dat2: IntArray): IntArray =
        HEADER + encodeBlock(nibbleBits(conf), 7) + encodeBlock(nibbleBits(dat1), 13) + encodeBlock(nibbleBits(dat2), 13)
}

/**
 * What the blocks of one sonde say, put together frame after frame: the serial number once both halves agree twice, the
 * fix once data block 8 closes the cycle. A frame comes out at each block 8 with a position and a serial.
 *
 * The data blocks do not say whose they are: a fix far from the last one may be another sonde's, heard while this one fades, or a wrong
 * nibble the code words let through. It is held back until the serial number has been read again, and the first fix until a second one agrees.
 */
class DfmDecoder(private val onFrame: (SondeFrame) -> Unit) {
    private var nulCh = 0
    private var maxCh = 0
    private var sn6 = 0L
    private var snCh = -1
    private val chX = LongArray(2)
    private var chXbit = 0
    private var snX = 0L
    var serial: String? = null
        private set
    var model = "DFM"
        private set
    private var posMode = -1
    private var frameNumber: Int? = null
    private var lat: Double? = null
    private var lon: Double? = null
    private var alt: Double? = null
    private var speed: Double? = null
    private var course: Double? = null
    private var climb: Double? = null
    private var sats: Int? = null
    /** The last fix handed on (latitude, longitude, altitude), and before there is any, the one that waits for a second to agree. */
    private var placed: DoubleArray? = null
    private var first: DoubleArray? = null
    /** Whether the fixes since are far from it, and whether the serial number has been read again since they are. */
    private var strayed = false
    private var again = false

    fun frame(bits: IntArray) {
        val (conf, d1, d2) = Dfm.blocks(bits)
        conf?.let(::conf)
        d1?.let(::dat)
        d2?.let(::dat)
    }

    private fun conf(c: IntArray) {
        val id = Dfm.bits(c, 0, 4).toInt()
        if (id > 4 && Dfm.bits(c, 8, 20) == 0L) nulCh = Dfm.bits(c, 0, 8).toInt()
        if (id > 5 && id > maxCh && Dfm.bits(c, 4, 4) == 0xCL) maxCh = id
        if (id <= 5 || (id != (nulCh shr 4) + 1 && id != maxCh)) return
        val sn2 = Dfm.bits(c, 0, 8).toInt()
        val ch = sn2 shr 4
        if (nulCh and 0x58 == 0x58) {
            // DFM-06: the serial whole in one block, trusted when two blocks agree.
            val v = Dfm.bits(c, 4, 24)
            if (v == sn6 && v != 0L) { named("%06X".format(v)); model = "DFM-06" }
            sn6 = v
        } else if (sn2 and 0xF == 0xC || sn2 and 0xF == 0) {
            val v = Dfm.bits(c, 8, 20)
            val half = (v and 0xF).toInt()
            if (half >= 2) return
            if (snCh != ch) { chXbit = 0; chX.fill(0) }
            snCh = ch
            chX[half] = (v shr 4) and 0xFFFF
            chXbit = chXbit or (1 shl half)
            if (chXbit == 3) {
                val sn = (chX[0] shl 16) or chX[1]
                if (sn == snX || snX == 0L) {
                    named("$sn")
                    model = when (ch) { 0xA -> "DFM-09"; 0xB -> "DFM-17"; 0xC -> "DFM-09P"; 0xD -> "DFM-17P"; else -> "DFM" }
                }
                snX = sn
                chXbit = 0
            }
        }
    }

    private fun named(s: String) {
        if (s == serial) again = strayed
        // Another sonde: nothing of the first one's position is its own.
        else if (serial != null) { lat = null; lon = null; alt = null; placed = null; first = null; strayed = false; again = false }
        serial = s
    }

    /** Whether the fix is this sonde's: near the last one, or the serial number has been read since it left there. */
    private fun own(la: Double, lo: Double, al: Double): Boolean {
        val p = placed
        if (p == null) {
            val f = first
            first = doubleArrayOf(la, lo, al)
            if (f == null || Sonde.far(f[0], f[1], f[2], la, lo, al)) return false
        } else if (!again && Sonde.far(p[0], p[1], p[2], la, lo, al)) {
            // Both halves of the serial number have to come from now on.
            if (!strayed) { strayed = true; chXbit = 0; sn6 = 0L }
            return false
        }
        placed = doubleArrayOf(la, lo, al); strayed = false; again = false
        return true
    }

    private fun dat(d: IntArray) {
        val id = Dfm.bits(d, 48, 4).toInt()
        fun s16(at: Int) = Dfm.bits(d, at, 16).toInt().toShort().toInt()
        fun u16(at: Int) = Dfm.bits(d, at, 16).toInt()
        fun s32(at: Int) = Dfm.bits(d, at, 32).toInt()
        if (id == 0) {
            val m = Dfm.bits(d, 16, 8).toInt()
            posMode = if (m in 2..4) m else -1
            if (posMode <= 2) frameNumber = Dfm.bits(d, 24, 8).toInt()
        }
        if (posMode <= 2) when (id) {
            2 -> { lat = s32(0) / 1e7; speed = s16(32) / 100.0 }
            3 -> { lon = s32(0) / 1e7; course = u16(32) / 100.0 }
            4 -> { alt = s32(0) / 100.0; climb = s16(32) / 100.0 }
        } else when (id) {
            0 -> speed = s16(32) / 100.0
            1 -> { lat = s32(0) / 1e7; course = u16(32) / 100.0 }
            2 -> { lon = s32(0) / 1e7; climb = s16(32) / 100.0 }
            3 -> alt = s32(0) / 100.0
        }
        if (id == 8) {
            sats = Dfm.bits(d, 32, 8).toInt()
            val sn = serial ?: return
            val la = lat; val lo = lon; val al = alt
            // A fix still at zero (no GPS yet) is not a position.
            val there = la != null && lo != null && al != null && !(la == 0.0 && lo == 0.0)
            val fix = there && own(la!!, lo!!, al!!)
            // What is not this sonde's for sure is not shown at all, but for a first fix the sonde is: without it.
            if (there && !fix && placed != null) return
            SdrHealth.good()
            onFrame(SondeFrame(model, sn, frameNumber, null, if (fix) la else null, if (fix) lo else null, if (fix) al else null,
                speed, course, climb, sats))
        }
    }
}

/**
 * The DFM bit stream from complex baseband at [sampleRate]: brought down to about 50 kS/s, centred on the sonde (this
 * radio's error and the sonde's drift) and narrowed to ±4.5 kHz. Each chip (2500 a second, two a bit) is one of two tones,
 * about ±2.25 kHz, and the energy of each tone's correlation over the last chip is compared (no threshold at low signal,
 * as an FM discriminator has: some 2 dB further). The Manchester header (1 as "01", 0 as "10") is found by correlation at either polarity,
 * then the 280 bits are read chip pair by chip pair, the bit clock following the sonde's: each bit changes tone halfway,
 * which says how early or late it was read. How sure each bit was is kept for the soft decision on the code words
 * ([Dfm.mend]), and the frame is handed on with its words so decided. A frame none of whose blocks checks is taken for
 * noise and passed over.
 *
 * Beside it [DfmLines] reads a steady sonde 4 dB weaker, and 20 ppm off tune as well, but only some time after: each frame is held until it
 * has had its say (half a second at the most), then handed on once, in its turn, with the best of both readings. This one alone still
 * hears single frames, and sondes whose clock or deviation is far off.
 */
class DfmDemodulator(sampleRate: Double, private val onFrame: (IntArray) -> Unit) {
    private val decim = maxOf(1, (sampleRate / 50_000.0).roundToInt())
    private val lp = if (decim > 1) FloatDecimator(decim, 20_000.0 / sampleRate, 48) else null
    private val rate = sampleRate / decim
    /** A frame read, where it starts, until no better reading of it can come. */
    private class Held(val at: Long, val bits: IntArray)
    private val held = ArrayList<Held>()
    private var told = Long.MIN_VALUE / 2
    private val lines = if (rate == DfmLines.RATE) DfmLines({ at, bits -> hold(at, bits, true) }) { upTo -> handOn(upTo) } else null
    private val centre = CarrierCentre(rate, CHANNEL_HZ, taps = (rate * 1.6e-3).roundToInt() or 1, bursty = false)
    // What the offset is learned from: the noise of a channel open to every sonde would pull it about.
    private val near = FloatDecimator(1, 12_000.0 / rate, 7)
    private var dRe = FloatArray(0)
    private var dIm = FloatArray(0)
    private var cRe = FloatArray(0)
    private var cIm = FloatArray(0)
    private val chip = rate / Dfm.BAUD
    private val win = chip.roundToInt().coerceAtLeast(1)
    private val headerChips = IntArray(32).also { h -> Dfm.HEADER.forEachIndexed { i, b -> h[2 * i] = if (b == 1) -1 else 1; h[2 * i + 1] = if (b == 1) 1 else -1 } }
    private val headerAt = IntArray(32) { ((it + 0.5) * chip).roundToInt() }
    // The frame's chips, one more, and room for a sonde clock off by 0.3 %.
    private val frameSpan = ((2 * Dfm.FRAME_BITS + 2) * chip * 1.003).toInt() + 4
    private val cap = 1 shl 16
    private val s = FloatArray(cap)
    private var count = 0
    private var scanFrom = 0
    /** Samples dropped from [s] so far. */
    private var gone = 0L
    private var boxIdx = 0
    private val upRe = FloatArray(win); private val upIm = FloatArray(win)
    private val dnRe = FloatArray(win); private val dnIm = FloatArray(win)
    private var sUr = 0f; private var sUi = 0f; private var sDr = 0f; private var sDi = 0f
    // The tones' oscillator: cos and sin of the phase, turned by one sample's worth each sample.
    private var nc = 1f
    private var ns = 0f
    private val rc = kotlin.math.cos(2 * kotlin.math.PI * TONE_HZ / rate).toFloat()
    private val rs = kotlin.math.sin(2 * kotlin.math.PI * TONE_HZ / rate).toFloat()
    private var renorm = 0
    private val soft = FloatArray(Dfm.FRAME_BITS)
    private val sizes = FloatArray(Dfm.FRAME_BITS + 1)

    fun feed(re: FloatArray, im: FloatArray, n: Int) {
        var m = n
        var xr = re
        var xi = im
        if (lp != null) {
            if (dRe.size < n / decim + 2) { dRe = FloatArray(n / decim + 2); dIm = FloatArray(dRe.size) }
            m = lp.process(re, im, n, dRe, dIm)
            xr = dRe; xi = dIm
        }
        if (cRe.size < m) { cRe = FloatArray(m); cIm = FloatArray(m) }
        near.process(xr, xi, m, cRe, cIm)
        centre.process(cRe, cIm, m, cRe, cIm)
        for (i in 0 until m) {
            val ar = cRe[i]
            val ai = cIm[i]
            // The signal brought down by the upper tone and up by the lower one, each summed over the last chip.
            val ur = ar * nc + ai * ns; val ui = ai * nc - ar * ns
            val dr = ar * nc - ai * ns; val di = ai * nc + ar * ns
            sUr += ur - upRe[boxIdx]; upRe[boxIdx] = ur
            sUi += ui - upIm[boxIdx]; upIm[boxIdx] = ui
            sDr += dr - dnRe[boxIdx]; dnRe[boxIdx] = dr
            sDi += di - dnIm[boxIdx]; dnIm[boxIdx] = di
            if (++boxIdx == win) boxIdx = 0
            val t = nc * rc - ns * rs
            ns = ns * rc + nc * rs
            nc = t
            if (++renorm == 1024) { renorm = 0; val g = 1f / kotlin.math.sqrt(nc * nc + ns * ns); nc *= g; ns *= g }
            if (count == cap) compact()
            s[count++] = (sUr * sUr + sUi * sUi) - (sDr * sDr + sDi * sDi)
        }
        scan()
        if (lines != null) lines.feed(xr, xi, m) else handOn(Long.MAX_VALUE)
    }

    /** At the end of a recording: hands on what was still held. */
    fun end() = handOn(Long.MAX_VALUE)

    private fun hold(at: Long, bits: IntArray, surer: Boolean) {
        // Half a frame apart or less, it is the same one.
        val half = (Dfm.FRAME_BITS * chip).toLong()
        if (at < told + half) return
        val same = held.firstOrNull { abs(it.at - at) < half }
        if (same != null) { Dfm.patch(same.bits, bits, surer); return }
        if (Dfm.blocks(bits).toList().all { it == null }) return
        held.add(held.indexOfFirst { it.at > at }.let { if (it < 0) held.size else it }, Held(at, bits))
    }

    private fun handOn(upTo: Long) {
        while (held.isNotEmpty() && held[0].at < upTo) { val f = held.removeAt(0); told = f.at; onFrame(f.bits) }
    }

    private fun compact() {
        scan()
        val drop = if (scanFrom == 0) count / 2 else scanFrom
        System.arraycopy(s, drop, s, 0, count - drop)
        count -= drop
        gone += drop
        scanFrom = 0
        // The running sums' rounding, cleared now and then.
        sUr = upRe.sum(); sUi = upIm.sum(); sDr = dnRe.sum(); sDi = dnIm.sum()
    }

    /**
     * Correlation of the header at sample [at], from -1 to 1, normalised by the energy under it: a header half in
     * silence, where one sample would match by itself, scores low.
     */
    private fun corr(at: Int): Float {
        var mean = 0f
        for (o in headerAt) mean += s[at + o]
        mean /= headerAt.size
        var c = 0f
        var e = 0f
        for (k in headerAt.indices) { val v = s[at + headerAt[k]] - mean; c += headerChips[k] * v; e += v * v }
        return if (e > 0) c / kotlin.math.sqrt(e * headerAt.size) else 0f
    }

    /** The tones' energy difference between samples, at [x]. */
    private fun y(x: Double): Float {
        val i = x.toInt()
        val f = (x - i).toFloat()
        return s[i] + f * (s[i + 1] - s[i])
    }

    /**
     * The tones' energy differences in [soft] divided by the mean size of the bits around each
     * ([SOFT_SPAN] either side): the energy follows the signal's power, which may fade or rise within the frame (a
     * spinning sonde, multipath), and the code words' margin must not follow it.
     */
    private fun normalise() {
        val n = Dfm.FRAME_BITS
        sizes[0] = 0f
        for (k in 0 until n) sizes[k + 1] = sizes[k] + abs(soft[k])
        for (k in 0 until n) {
            val lo = maxOf(0, k - SOFT_SPAN)
            val hi = minOf(n, k + SOFT_SPAN + 1)
            val mean = (sizes[hi] - sizes[lo]) / (hi - lo)
            soft[k] = if (mean > 0f) soft[k] / mean else 0f
        }
    }

    private fun scan() {
        var at = scanFrom
        // The frame may start up to three bits after the first match.
        while (at + 6 * win + frameSpan < count) {
            val r = corr(at)
            if (abs(r) > TRIGGER) {
                var best = at
                var bestR = abs(r)
                // The header looks like itself one bit over: the best of the next three bits is the real start.
                for (d in 1..6 * win) {
                    val r2 = abs(corr(at + d))
                    if (r2 > bestR) { bestR = r2; best = at + d }
                }
                if (bestR < MATCH) { at++; continue }
                val sign = if (corr(best) > 0) 1 else -1
                // The size of a chip's level, from the header.
                var mean = 0f
                for (o in headerAt) mean += s[best + o]
                mean /= headerAt.size
                var amp = 0f
                for (o in headerAt) amp += abs(s[best + o] - mean)
                amp /= headerAt.size
                val x0 = best + 0.5 * chip
                var x = x0
                var period = chip
                val bits = IntArray(Dfm.FRAME_BITS) { k ->
                    // The phase steps kept within a chip of where the clamped rate could have taken the bit, so that
                    // a frame of noise does not walk the reads past the samples waited for.
                    x = x.coerceIn(x0 + 2 * k * chip * 0.997 - chip, x0 + 2 * k * chip * 1.003 + chip)
                    val a = y(x)
                    val b = y(x + period)
                    // Halfway through the bit's change of tone the energy difference is midway: read late, it is
                    // already nearer the second chip.
                    if (amp > 0f) {
                        val e = ((y(x + period / 2) - (a + b) / 2) * (if (b > a) 1f else -1f) / amp).coerceIn(-1f, 1f)
                        x -= KP * e * period / 2
                        period = (period - KI * e * period / 2).coerceIn(chip * 0.997, chip * 1.003)
                    }
                    x += 2 * period
                    soft[k] = (b - a) * sign
                    if ((b - a) * sign > 0) 1 else 0
                }
                normalise()
                Dfm.mend(bits, soft)
                if (Dfm.blocks(bits).toList().all { it == null }) { at = best + 1; continue }
                hold(gone + best, bits, false)
                at = best + ((2 * Dfm.FRAME_BITS - 1) * chip).toInt()
                continue
            }
            at++
        }
        scanFrom = at
    }

    private companion object {
        /**
         * Half the channel kept around the centred sonde: the ±2.4–3.5 kHz shift and the chips' 2500 Bd fit in ±4.5 kHz,
         * which lets in a quarter less noise than ±6 kHz did (at 8.5 dB per bit, a ±3 kHz sonde 3 kHz off: 86 blocks of
         * 180 instead of 51).
         */
        const val CHANNEL_HZ = 4_500.0
        /** Header correlation that starts a closer look, and the one a frame start needs. */
        const val TRIGGER = 0.6f
        const val MATCH = 0.7f
        /**
         * The tones looked for: ±2.25 kHz, the deviation of rs1729's model (modulation index 1.8, what is left of 2.4 once
         * the Gaussian filter has rounded the chips off), which beats both 2.6 kHz and a discriminator on such chips.
         */
        const val TONE_HZ = 2_250.0
        /** How much of its timing error each bit corrects, in phase and in rate. */
        const val KP = 0.05
        const val KI = 0.001
        /** The bits either side of each whose mean size scales its soft value: 26 ms in all, short beside a fade. */
        const val SOFT_SPAN = 16
    }
}
