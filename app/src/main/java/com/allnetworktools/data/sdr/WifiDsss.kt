package com.allnetworktools.data.sdr

import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/** One 802.11b frame: the MPDU (FCS included), its rate, its preamble, and how it was received. */
class DsssFrame(
    val mpdu: ByteArray,
    /** 1 or 2 Mbit/s. */
    val rateMbps: Int,
    val shortPreamble: Boolean,
    val fcsOk: Boolean,
    /** Level of the despread symbols, dB of full scale, and the signal to noise ratio after despreading. */
    val levelDb: Float,
    val snrDb: Float,
    /** Where the frame started, in microseconds of the sample stream (monotonic, across retunes). */
    val atUs: Long,
)

/**
 * IEEE 802.11b DSSS receiver (clause 16 of 802.11-2016): 1 Mbit/s DBPSK and 2 Mbit/s DQPSK, long and short
 * preambles, at [sampleRate] samples per second (5 to 20 MS/s, a whole number per microsecond). Frames at 5.5 and
 * 11 Mbit/s (CCK) are counted but not decoded: management frames, and what attack tools send, go at 1 or 2 Mbit/s.
 *
 * Each burst of energy is checked for the Barker code: the despread power must stand at one sampling phase of the
 * microsecond. The carrier offset comes from the squared differential products of the SYNC field, the symbol timing
 * follows the frame with an early-late gate, the self-synchronising descrambler (x^7 + x^4 + 1) needs no seed, and
 * the PLCP header's CRC-16 and the frame's FCS are checked.
 */
class DsssReceiver(private val sampleRate: Int, private val onFrame: (DsssFrame) -> Unit) {
    private val n = sampleRate / 1_000_000
    /** Barker-11 averaged over each sample of a microsecond: the matched filter for one symbol. */
    private val tmpl = FloatArray(n)

    init {
        require(n in 4..40 && sampleRate % 1_000_000 == 0) { "rate $sampleRate" }
        // Sample i covers [i/n, (i+1)/n) µs, chip c covers [c/11, (c+1)/11).
        for (i in 0 until n) {
            var acc = 0.0
            val a = i.toDouble() / n
            val b = (i + 1).toDouble() / n
            for (c in 0 until 11) {
                val lo = max(a, c / 11.0)
                val hi = min(b, (c + 1) / 11.0)
                if (hi > lo) acc += BARKER[c] * (hi - lo)
            }
            tmpl[i] = (acc * n).toFloat()
        }
    }

    /** Frames decoded, bursts that were not DSSS (OFDM, Bluetooth…), CCK frames skipped, since the start. */
    var frames = 0
        private set
    var otherBursts = 0
        private set
    var cckFrames = 0
        private set

    private val cap = 1 shl 21
    /** Samples a burst may need before its SFD is found. */
    private val MAX_SYNC_SAMPLES = (MAX_SYNC + 8) * n
    private val re = FloatArray(cap)
    private val im = FloatArray(cap)
    private var len = 0
    /** Absolute sample index of re[0]. */
    private var base = 0L

    /** Where the search for bursts has got to (absolute sample index). */
    private var scan = 0L
    /** Per-microsecond sums for the trigger: Σ(x·x*₊₁µs)², Σ|x|²|x₊₁µs|², over the last [TRIG_US] microseconds. */
    private val lagRe = DoubleArray(TRIG_US)
    private val lagIm = DoubleArray(TRIG_US)
    private val lagNorm = DoubleArray(TRIG_US)
    private var slot = 0
    private var filled = 0

    fun reset() {
        len = 0; scan = base; filled = 0
    }

    fun feed(buf: ByteArray, count: Int) {
        var i = 0
        while (i + 1 < count) {
            if (len == cap) drop(base + len - cap / 2)
            re[len] = buf[i] / 128f
            im[len] = buf[i + 1] / 128f
            len++
            i += 2
        }
        run()
    }

    /** Complex float samples (tests). */
    fun feed(sRe: FloatArray, sIm: FloatArray, count: Int) {
        for (i in 0 until count) {
            if (len == cap) drop(base + len - cap / 2)
            re[len] = sRe[i]; im[len] = sIm[i]; len++
        }
        run()
    }

    private fun drop(before: Long) {
        val k = (before - base).toInt().coerceIn(0, len)
        if (k == 0) return
        System.arraycopy(re, k, re, 0, len - k)
        System.arraycopy(im, k, im, 0, len - k)
        len -= k
        base += k
        if (scan < base) { scan = base; filled = 0 }
    }

    /**
     * Looks for bursts one microsecond at a time. DSSS repeats its Barker code every microsecond, turned by the data:
     * the product of each sample with the one a microsecond later, squared, keeps its angle over a symbol and the
     * next (DBPSK preamble), where noise, OFDM and most other signals average out. That holds down to a few dB under
     * the noise before despreading, far weaker than an energy detector would notice.
     */
    private fun run() {
        while (scan + (ACQ_US + 4L) * n + MAX_SYNC_SAMPLES < base + len) {
            val s = (scan - base).toInt()
            var lr = 0.0
            var li = 0.0
            var ln = 0.0
            var j = s
            while (j < s + n) {
                val k = j + n
                // p = x_j · conj(x_j+n)
                val pr = re[j] * re[k] + im[j] * im[k]
                val pi = im[j] * re[k] - re[j] * im[k]
                lr += pr * pr - pi * pi
                li += 2 * pr * pi
                ln += pr * pr + pi * pi
                j += 2
            }
            lagRe[slot] = lr; lagIm[slot] = li; lagNorm[slot] = ln
            slot = (slot + 1) % TRIG_US
            if (filled < TRIG_US) filled++
            scan += n
            if (filled < TRIG_US) continue
            val m = kotlin.math.hypot(lagRe.sum(), lagIm.sum()) / lagNorm.sum().coerceAtLeast(1e-30)
            if (m < TRIGGER) continue
            // A DSSS burst began within the window.
            val start = scan - TRIG_US.toLong() * n
            val end = burst(start)
            // A frame longer than what is buffered: the same burst is taken again once more samples are in.
            if (end == WAIT) { scan = start; filled = 0; return }
            scan = end
            filled = 0
        }
        // Keeps what the trigger window still looks over.
        drop(scan - (filled + 4L) * n)
    }

    private val phaseE = DoubleArray(n)
    private val weights = FloatArray(2 * max(1, n / 10) + 1)

    private fun corrAt(at: Long) {
        val s = (at - base).toInt()
        var r = 0f
        var q = 0f
        for (j in 0 until n) { r += re[s + j] * tmpl[j]; q += im[s + j] * tmpl[j] }
        cr = r; ci = q
    }
    private var cr = 0f
    private var ci = 0f

    /**
     * The burst starting near [start]: returns where scanning goes on, or [WAIT] when more samples are needed
     * first. What turns out not to be a decodable frame is passed over by a tenth of a millisecond.
     */
    private fun burst(start: Long): Long {
        if (start + (ACQ_US + 2L) * n + MAX_SYNC_SAMPLES > base + len) return WAIT
        // Sampling phase: the one where the despread energy over the first symbols is highest.
        var bestPhase = 0
        var bestE = 0.0
        var total = 0.0
        val syms = ACQ_US - 2
        for (ph in 0 until n) {
            var e = 0.0
            for (k in 0 until syms) { corrAt(start + k.toLong() * n + ph); e += cr * cr + ci * ci }
            phaseE[ph] = e
            total += e
            if (e > bestE) { bestE = e; bestPhase = ph }
        }
        // Barker energy sits at one phase (and its neighbours once filtered): well above the average over phases.
        if (bestE < (1.4 + 0.06 * n) * total / n) {
            otherBursts++
            return start + TRIG_US.toLong() * n
        }
        // Each neighbouring phase weighs its energy over the noise share (the average over all phases).
        val noise = (total - bestE) / (n - 1)
        for (t in -taps..taps) {
            val e = phaseE[Math.floorMod(bestPhase + t, n)]
            weights[t + taps] = (((e - noise) / (bestE - noise).coerceAtLeast(1e-12)).coerceIn(0.0, 1.0)).toFloat()
        }
        val r = decode(start + bestPhase)
        return when {
            r == WAIT -> WAIT
            r < 0 -> { otherBursts++; start + SKIP_US.toLong() * n }
            else -> r
        }
    }

    // ---- Demodulation ----

    /** Neighbouring sampling phases combined on each side of the main one: the radio's filter spreads a chip over them. */
    private val taps = max(1, n / 10)

    private inner class Demod {
        var pos = 0L
        /** Last symbol's despread value at each phase −taps..taps around [pos]. */
        val prevRe = FloatArray(2 * taps + 1)
        val prevIm = FloatArray(2 * taps + 1)
        /** Weight of each phase: its share of the despread energy. */
        val weight = FloatArray(2 * taps + 1).also { it[taps] = 1f }
        var rot = 0.0
        var el = 0.0
        var count = 0
        var mag = 0.0
        var err = 0.0
        var reg = 0
    }

    /**
     * The next symbol's differential product, derotated, in [zRe]/[zIm]: the products y_k·conj(y_k−1) of the
     * neighbouring phases are added up weighted by their energy (a differential rake), so the energy the filter
     * moved to the next samples is not lost. False when the samples are not in yet.
     */
    private fun next(d: Demod, track: Boolean): Boolean {
        if (d.pos - taps < base || d.pos + n + taps + 1 > base + len) return false
        var zr = 0f
        var zi = 0f
        var pe = 0f
        var p0 = 0f
        var pl = 0f
        for (t in -taps..taps) {
            corrAt(d.pos + t)
            val r = cr
            val q = ci
            val k = t + taps
            val w = d.weight[k]
            if (w > 0f) {
                zr += w * (r * d.prevRe[k] + q * d.prevIm[k])
                zi += w * (q * d.prevRe[k] - r * d.prevIm[k])
            }
            d.prevRe[k] = r; d.prevIm[k] = q
            val e = r * r + q * q
            if (t == -1) pe = e else if (t == 0) p0 = e else if (t == 1) pl = e
        }
        if (track) {
            d.el += (pl - pe).toDouble()
            d.mag += p0.toDouble()
            // A sample is a big step (a fifth of a microsecond at 5 MS/s): only once the drift is about half of one.
            if (++d.count >= 64) {
                if (d.el > 0.5 * d.mag) shift(d, 1) else if (d.el < -0.5 * d.mag) shift(d, -1)
                d.el = 0.0; d.mag = 0.0; d.count = 0
            }
        }
        val c = cos(d.rot).toFloat()
        val s = sin(d.rot).toFloat()
        zRe = zr * c + zi * s
        zIm = zi * c - zr * s
        d.pos += n
        return true
    }

    /** Moves the sampling by one sample; the phases' memories and weights slide with it. */
    private fun shift(d: Demod, by: Int) {
        d.pos += by
        val m = 2 * taps + 1
        fun slide(a: FloatArray) {
            if (by > 0) { for (k in 0 until m - 1) a[k] = a[k + 1] } else { for (k in m - 1 downTo 1) a[k] = a[k - 1] }
        }
        slide(d.prevRe); slide(d.prevIm)
        if (by > 0) { d.prevRe[m - 1] = 0f; d.prevIm[m - 1] = 0f } else { d.prevRe[0] = 0f; d.prevIm[0] = 0f }
    }

    private var zRe = 0f
    private var zIm = 0f

    /** Descrambler: out = in ⊕ s[−4] ⊕ s[−7], the register holding the scrambled bits received. */
    private fun descramble(d: Demod, bit: Int): Int {
        val out = bit xor ((d.reg ushr 3) and 1) xor ((d.reg ushr 6) and 1)
        d.reg = ((d.reg shl 1) or bit) and 0x7F
        return out
    }

    private fun dbpsk(d: Demod): Int {
        val bit = if (zRe < 0) 1 else 0
        // Decision-directed carrier tracking.
        val e = atan2(if (bit == 1) -zIm else zIm, if (bit == 1) -zRe else zRe).toDouble()
        d.rot += 0.05 * e
        d.err += e * e
        return bit
    }

    /** The dibit of a DQPSK symbol: 00 → 0, 01 → π/2, 11 → π, 10 → −π/2 (Table 16-4), d0 first. */
    private fun dqpsk(d: Demod): Int {
        val q = when {
            kotlin.math.abs(zRe) >= kotlin.math.abs(zIm) -> if (zRe >= 0) 0 else 2
            else -> if (zIm >= 0) 1 else 3
        }
        val turn = q * Math.PI / 2
        var e = atan2(zIm.toDouble(), zRe.toDouble()) - turn
        while (e > Math.PI) e -= 2 * Math.PI
        while (e < -Math.PI) e += 2 * Math.PI
        d.rot += 0.05 * e
        d.err += e * e
        return DIBIT[q]
    }

    private val bits = ByteArray(8 * 2400)

    /** Demodulates from [at] (a symbol start); returns where scanning goes on, -1 for no frame, [WAIT] for more samples. */
    private fun decode(at: Long): Long {
        val d = Demod()
        d.pos = at
        weights.copyInto(d.weight)
        // Carrier offset from the first symbols: z² removes the DBPSK modulation.
        var sr = 0.0
        var si = 0.0
        val probe = Demod().also { it.pos = at; weights.copyInto(it.weight) }
        for (k in 0 until ACQ_US - 4) {
            if (!next(probe, false)) return WAIT
            if (k == 0) continue
            sr += zRe * zRe - zIm * zIm
            si += 2 * zRe * zIm
        }
        d.rot = atan2(si, sr) / 2
        // Prime the differential detector with one symbol.
        if (!next(d, false)) return WAIT
        // SYNC then SFD: the last 16 descrambled bits are watched for either preamble's SFD.
        var window = 0
        var shortPre = false
        var found = false
        for (k in 0 until MAX_SYNC) {
            if (!next(d, true)) return WAIT
            val b = descramble(d, dbpsk(d))
            window = ((window shl 1) or b) and 0xFFFF
            if (k >= 16 && window == SFD_LONG) { found = true; break }
            if (k >= 16 && window == SFD_SHORT) { found = true; shortPre = true; break }
        }
        if (!found) return -1
        d.err = 0.0
        // PLCP header: 48 bits, at 1 Mbit/s (long) or 2 Mbit/s (short).
        val h = IntArray(48)
        var i = 0
        while (i < 48) {
            if (!next(d, true)) return WAIT
            if (shortPre) {
                val dibit = dqpsk(d)
                h[i++] = descramble(d, dibit shr 1)
                h[i++] = descramble(d, dibit and 1)
            } else h[i++] = descramble(d, dbpsk(d))
        }
        if (!crcOk(h)) return -1
        var signal = 0
        var length = 0
        for (b in 0 until 8) signal = signal or (h[b] shl b)
        for (b in 0 until 16) length = length or (h[16 + b] shl b)
        val rate = when (signal) { 0x0A -> 1; 0x14 -> 2; 0x37, 0x6E -> { cckFrames++; return d.pos + length.toLong() * n }; else -> return -1 }
        val nBits = length * rate
        if (nBits < 14 * 8 || nBits > bits.size || nBits % 8 != 0) return -1
        // The PSDU, all symbols first (both DQPSK readings are kept for the FCS to choose).
        val startUs = (at / n)
        var got = 0
        var symErr = 0.0
        var level = 0.0
        while (got < nBits) {
            if (!next(d, true)) return WAIT
            level += sqrt((zRe * zRe + zIm * zIm).toDouble())
            if (rate == 1) {
                bits[got++] = descramble(d, dbpsk(d)).toByte()
            } else {
                val dibit = dqpsk(d)
                bits[got++] = descramble(d, dibit shr 1).toByte()
                bits[got++] = descramble(d, dibit and 1).toByte()
            }
            symErr = d.err
        }
        val symbols = nBits / rate
        val mpdu = ByteArray(nBits / 8)
        for (b in mpdu.indices) {
            var v = 0
            for (j in 0 until 8) v = v or (bits[b * 8 + j].toInt() shl j)
            mpdu[b] = v.toByte()
        }
        val fcs = Wifi80211.fcsOk(mpdu)
        // Phase error spread → SNR of the despread symbols (differential detection doubles the noise).
        val meanErr = symErr / symbols
        val snr = (10 * log10(1.0 / meanErr.coerceAtLeast(1e-6))).toFloat()
        val lvl = (10 * log10((level / symbols).coerceAtLeast(1e-12))).toFloat()
        if (fcs) frames++
        onFrame(DsssFrame(mpdu, rate, shortPre, fcs, lvl, snr, startUs))
        return d.pos
    }

    /** The PLCP header's CRC-16 (x^16+x^12+x^5+1, ones at the start, complemented, sent from x^15 down). */
    private fun crcOk(h: IntArray): Boolean = crc(h, 32) == (0 until 16).fold(0) { acc, j -> acc or (h[32 + j] shl (15 - j)) }

    companion object {
        /** +1 −1 +1 +1 −1 +1 +1 +1 −1 −1 −1, the first chip first. */
        val BARKER = intArrayOf(1, -1, 1, 1, -1, 1, 1, 1, -1, -1, -1)
        /** Dibit (d0 d1) for each quadrant 0, π/2, π, 3π/2. */
        private val DIBIT = intArrayOf(0b00, 0b01, 0b11, 0b10)
        /** 0xF3A0 and 0x05CF sent least significant bit first, as they arrive in the 16-bit window (first bit highest). */
        val SFD_LONG = Integer.reverse(0xF3A0) ushr 16
        val SFD_SHORT = Integer.reverse(0x05CF) ushr 16
        private const val ACQ_US = 24
        private const val MAX_SYNC = 180
        private const val WAIT = -2L
        /** Microseconds the burst trigger looks over, and its threshold (1 for a clean DSSS preamble, ~0.1 for noise). */
        private const val TRIG_US = 16
        private const val TRIGGER = 0.35
        private const val SKIP_US = 100

        /** The header CRC over the first [count] bits in sending order. */
        fun crc(bits: IntArray, count: Int): Int {
            var reg = 0xFFFF
            for (i in 0 until count) {
                val fb = bits[i] xor (reg ushr 15)
                reg = (reg shl 1) and 0xFFFF
                if (fb != 0) reg = reg xor 0x1021
            }
            return reg.inv() and 0xFFFF
        }
    }
}
