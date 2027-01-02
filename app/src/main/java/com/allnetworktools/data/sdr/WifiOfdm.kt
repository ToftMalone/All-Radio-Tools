package com.allnetworktools.data.sdr

import kotlin.math.IEEErem
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * A Wi-Fi frame sent in OFDM: the MPDU with its FCS, checked. [leanDb]: how much louder one half of the channel came in than
 * the other. The channel 20 MHz away folds onto the one listened to, through the slope of the radio's filter: a loud frame
 * from there is read here too, one half far fainter than the other.
 */
class OfdmFrame(val mpdu: ByteArray, val rateMbps: Int, val levelDb: Float, val snrDb: Float, val cfoHz: Float, val atSample: Long, val leanDb: Float = 0f)

/** How the bits of a frame are sent: a rate of 802.11a/g, or with [ht] of 802.11n on one stream at 20 MHz. */
class OfdmMode(val ht: Boolean, val mbps: Int, val bpsc: Int, kept: String) {
    /** The data subcarriers, lowest first. */
    val carriers = if (ht) Ofdm.HT_DATA else Ofdm.DATA
    /** Coded bits a symbol. */
    val coded = carriers.size * bpsc
    /** Of the rate 1/2 code's bits, over and over, the ones sent. */
    val kept = BooleanArray(kept.length) { kept[it] == '1' }
    /** Data bits a symbol. */
    val data = coded * kept.length / kept.count { it == '1' } / 2
    /** Where coded bit k of a symbol goes. */
    val map = Ofdm.interleaver(bpsc, ht)
}

/** The parts of 802.11a/g and 802.11n OFDM (IEEE 802.11 clauses 17 and 19) both the receiver and the tests' transmitter use. */
object Ofdm {
    const val SAMPLE_RATE = 20_000_000

    /** The long training symbol, subcarriers -26 to 26. */
    val LONG = intArrayOf(
        1, 1, -1, -1, 1, 1, -1, 1, -1, 1, 1, 1, 1, 1, 1, -1, -1, 1, 1, -1, 1, -1, 1, 1, 1, 1, 0,
        1, -1, -1, 1, 1, -1, 1, -1, 1, -1, -1, -1, -1, -1, 1, 1, -1, -1, 1, -1, 1, -1, 1, 1, 1, 1,
    )
    val PILOTS = intArrayOf(-21, -7, 7, 21)
    val PILOT_SIGN = intArrayOf(1, 1, 1, -1)
    /** The 48 data subcarriers, lowest first. */
    val DATA = (-26..26).filter { it != 0 && it !in PILOTS }.toIntArray()

    /** Those of 802.11n at 20 MHz: 52, with the same pilots. */
    val HT_DATA = (-28..28).filter { it != 0 && it !in PILOTS }.toIntArray()

    /** The training symbol of 802.11n, subcarriers -28 to 28. */
    val HT_LONG = intArrayOf(1, 1) + LONG + intArrayOf(-1, -1)

    /** The scrambler's sequence (x^7 + x^4 + 1) from [first] seven bits. */
    fun scramble(first: IntArray, n: Int): IntArray {
        val s = IntArray(max(n, 7))
        for (i in 0 until 7) s[i] = first[i]
        for (i in 7 until n) s[i] = s[i - 7] xor s[i - 4]
        return s
    }

    /** The pilots' sign of each symbol, SIGNAL first: the scrambler's sequence started from all ones, 0 for +1. */
    val POLARITY = scramble(intArrayOf(0, 0, 0, 0, 1, 1, 1), 127).let { s -> IntArray(127) { 1 - 2 * s[it] } }

    /** Where coded bit k of a symbol goes, [bpsc] bits a subcarrier. */
    fun interleaver(bpsc: Int, ht: Boolean = false): IntArray {
        val n = (if (ht) 52 else 48) * bpsc
        val cols = if (ht) 13 else 16
        val s = max(bpsc / 2, 1)
        return IntArray(n) { k ->
            val i = n / cols * (k % cols) + k / cols
            s * (i / s) + (i + n - cols * i / n) % s
        }
    }

    private const val HALF = "11"
    private const val TWO_THIRDS = "1110"
    private const val THREE_QUARTERS = "111001"
    private const val FIVE_SIXTHS = "1110011001"

    /** By the RATE field, first bit highest. */
    val RATES = mapOf(
        0b1101 to OfdmMode(false, 6, 1, HALF), 0b1111 to OfdmMode(false, 9, 1, THREE_QUARTERS),
        0b0101 to OfdmMode(false, 12, 2, HALF), 0b0111 to OfdmMode(false, 18, 2, THREE_QUARTERS),
        0b1001 to OfdmMode(false, 24, 4, HALF), 0b1011 to OfdmMode(false, 36, 4, THREE_QUARTERS),
        0b0001 to OfdmMode(false, 48, 6, TWO_THIRDS), 0b0011 to OfdmMode(false, 54, 6, THREE_QUARTERS),
    )

    /** By the MCS of 802.11n, one stream; 6.5 Mbit/s, that of Xbox controllers, first. */
    val HT = listOf(
        OfdmMode(true, 6, 1, HALF), OfdmMode(true, 13, 2, HALF), OfdmMode(true, 19, 2, THREE_QUARTERS), OfdmMode(true, 26, 4, HALF),
        OfdmMode(true, 39, 4, THREE_QUARTERS), OfdmMode(true, 52, 6, TWO_THIRDS), OfdmMode(true, 58, 6, THREE_QUARTERS), OfdmMode(true, 65, 6, FIVE_SIXTHS),
    )

    /** The check of an HT-SIG's first 34 bits, first bit sent highest. */
    fun htCrc(bits: ByteArray): Int {
        var c = 0xFF
        for (i in 0 until 34) c = ((c shl 1) and 0xFF) xor (if ((c ushr 7) xor bits[i].toInt() == 1) 7 else 0)
        return c xor 0xFF
    }
}

/**
 * The channel as a few echoes, [TAPS] samples long: what else its estimates on the [carriers] hold is noise, and goes.
 * Least squares, made ready once: the estimates are put on a base of what such echoes can give.
 */
private class Echoes(private val carriers: IntArray) {
    private val n = carriers.size
    /** The base, one vector after another. */
    private val br = FloatArray(TAPS * n)
    private val bi = FloatArray(TAPS * n)
    private val outR = FloatArray(n)
    private val outI = FloatArray(n)

    init {
        // Each delay's phases over the carriers, made orthogonal to the earlier ones. The rows past the carriers hold back delays
        // that the carriers hardly tell apart.
        val m = n + TAPS
        val vr = Array(TAPS) { l -> DoubleArray(m) { if (it < n) cos(2 * PI * carriers[it] * (FIRST + l) / 64) else if (it == n + l) sqrt(HOLD) else 0.0 } }
        val vi = Array(TAPS) { l -> DoubleArray(m) { if (it < n) -sin(2 * PI * carriers[it] * (FIRST + l) / 64) else 0.0 } }
        for (l in 0 until TAPS) {
            val r = vr[l]; val q = vi[l]
            for (p in 0 until l) {
                val x = vr[p]; val y = vi[p]
                var a = 0.0
                var b = 0.0
                for (i in 0 until m) { a += x[i] * r[i] + y[i] * q[i]; b += x[i] * q[i] - y[i] * r[i] }
                for (i in 0 until m) { r[i] -= a * x[i] - b * y[i]; q[i] -= a * y[i] + b * x[i] }
            }
            val g = 1 / sqrt((0 until m).sumOf { r[it] * r[it] + q[it] * q[it] })
            for (i in 0 until m) { r[i] *= g; q[i] *= g }
            for (i in 0 until n) { br[l * n + i] = r[i].toFloat(); bi[l * n + i] = q[i].toFloat() }
        }
    }

    /**
     * Smooths the estimates ([hr], [hi]), by carrier modulo 64, whose noise has the power [noise] each. Left alone, and false,
     * when they hold more than these echoes: later ones, in a strong signal, would be worth more than the noise taken off.
     */
    fun smooth(hr: FloatArray, hi: FloatArray, noise: Float): Boolean {
        outR.fill(0f); outI.fill(0f)
        for (l in 0 until TAPS) {
            val o = l * n
            var a = 0f
            var b = 0f
            for (i in 0 until n) { val k = carriers[i] and 63; a += br[o + i] * hr[k] + bi[o + i] * hi[k]; b += br[o + i] * hi[k] - bi[o + i] * hr[k] }
            for (i in 0 until n) { outR[i] += a * br[o + i] - b * bi[o + i]; outI[i] += a * bi[o + i] + b * br[o + i] }
        }
        var rest = 0f
        for (i in 0 until n) { val k = carriers[i] and 63; val x = hr[k] - outR[i]; val y = hi[k] - outI[i]; rest += x * x + y * y }
        // Three times the noise expected. At twice, a third of the weak frames with an echo a microsecond late went unsmoothed, and lost.
        if (rest > 3 * (n - TAPS) * noise) return false
        for (i in 0 until n) { val k = carriers[i] and 63; hr[k] = outR[i]; hi[k] = outI[i] }
        return true
    }

    private companion object {
        /** Half a microsecond of echoes. More would let more noise in: 0.2 dB with 12, 0.4 with 16. */
        const val TAPS = 10
        /** The first delay, two samples before the place found: the symbols are read [OfdmReceiver.EARLY] samples early. */
        const val FIRST = OfdmReceiver.EARLY - 2
        const val HOLD = 0.3
    }
}

/**
 * Receives 802.11a/g frames, and those of 802.11n sent on one stream at 20 MHz, at 20 MS/s, the channel centred. An Xbox
 * console speaks the first, at 6 Mbit/s, its controllers the second, at 6.5. The short training field's 16-sample repetition triggers and gives the carrier offset, the
 * long one the timing and the channel, smoothed to a few echoes; the pilots then follow the phase and the clocks' drift. Half of
 * the 30-byte frames are read at -1.5 dB over the 20 MHz. Only frames whose FCS
 * holds come out. [wanted] looks at a frame's length and first [START] bytes, not checked yet, and spares the rest of the
 * work on those of no interest; [maxLength]: longer ones are stepped over.
 */
class OfdmReceiver(private val wanted: (length: Int, start: ByteArray) -> Boolean = { _, _ -> true }, private val maxLength: Int = MAX_LEN, private val onFrame: (OfdmFrame) -> Unit) {
    private val re = FloatArray(CAP)
    private val im = FloatArray(CAP)
    private var len = 0
    private var base = 0L
    private var scan = 0
    private val dc = DcMean()

    private val fft = Fft(64)
    private val fr = FloatArray(64)
    private val fi = FloatArray(64)
    private val hr = FloatArray(64)
    private val hi = FloatArray(64)
    private val ltR = FloatArray(64)
    private val ltI = FloatArray(64)
    private val viterbi = Viterbi7(Viterbi7.WIFI)
    /** Room for a whole symbol more than the longest frame. */
    private val soft = FloatArray(2 * (22 + 8 * maxLength + 260))
    private val bits = ByteArray(22 + 8 * maxLength)
    private val points = FloatArray(312)
    private val signal = Ofdm.RATES.getValue(0b1101)
    private val segR = FloatArray(SEARCH + 128)
    private val segI = FloatArray(SEARCH + 128)
    private val corr = FloatArray(SEARCH + 64)
    private val echoes = Echoes((-26..26).filter { it != 0 }.toIntArray())
    private val echoesHt = Echoes((-28..28).filter { it != 0 }.toIntArray())
    /** The noise's power in one subcarrier of one symbol. */
    private var floor = 0f
    /** The channel was taken for a few echoes, as it is most often. */
    private var smoothed = false
    /** The channel of an 802.11n frame's first training. */
    private val ltHr = FloatArray(64)
    private val ltHi = FloatArray(64)
    private var lean = 0f

    /** Preambles found, headers read and frames with a good FCS. */
    var preambles = 0
        private set
    var headers = 0
        private set
    var frames = 0
        private set

    init {
        // The long training symbol in time, through the forward FFT: conjugate in, conjugate out.
        for (k in -26..26) ltR[k and 63] = Ofdm.LONG[k + 26].toFloat()
        fft.forward(ltR, ltI)
        for (i in 0 until 64) ltI[i] = -ltI[i]
    }

    /** The 802.11n and ac frames not read, by why: for the debug log. */
    val skipped = java.util.TreeMap<String, Int>()

    private fun skip(why: String) { skipped[why] = (skipped[why] ?: 0) + 1 }

    /** What comes next was taken elsewhere: another channel, or another gain. */
    fun reset() { len = 0; scan = 0; dc.reset() }

    /** [count] bytes of signed 8-bit IQ pairs, as the radio gives them, the first at [from]. */
    fun feed(buf: ByteArray, count: Int, from: Int = 0) {
        val n = count / 2
        if (n == 0) return
        dc.feed(buf, from, n)
        val zr = dc.re
        val zi = dc.im
        var i = 0
        while (i < n) {
            val m = minOf(n - i, CAP - len)
            for (k in 0 until m) { re[len + k] = (buf[from + 2 * (i + k)] - zr) / 128f; im[len + k] = (buf[from + 2 * (i + k) + 1] - zi) / 128f }
            len += m; i += m
            run()
        }
    }

    /** Complex samples (tests). */
    fun feed(r: FloatArray, q: FloatArray, n: Int) {
        var i = 0
        while (i < n) {
            val m = minOf(n - i, CAP - len)
            System.arraycopy(r, i, re, len, m); System.arraycopy(q, i, im, len, m)
            len += m; i += m
            run()
        }
    }

    private fun run() {
        // The last blocks of 16 products a 16-sample period apart, and their sums, sliding a block at a time.
        val cr = FloatArray(BLOCKS)
        val ci = FloatArray(BLOCKS)
        val e = FloatArray(BLOCKS)
        var sr = 0.0
        var si = 0.0
        var se = 0.0
        var slot = 0
        var filled = 0
        while (scan + 32 + SEARCH + 200 < len) {
            var a = 0f
            var b = 0f
            var p = 0f
            for (n in scan until scan + 16) {
                val xr = re[n]; val xi = im[n]; val yr = re[n + 16]; val yi = im[n + 16]
                a += xr * yr + xi * yi; b += xr * yi - xi * yr; p += xr * xr + xi * xi + yr * yr + yi * yi
            }
            p /= 2
            sr += a - cr[slot]; si += b - ci[slot]; se += p - e[slot]
            cr[slot] = a; ci[slot] = b; e[slot] = p
            slot = (slot + 1) % BLOCKS; if (filled < BLOCKS) filled++
            scan += 16
            if (filled < 4 || (sr * sr + si * si) * 16 * filled < TRIGGER * se * se || se < 1e-7) continue
            val next = packet(scan - 48, (atan2(si, sr) / 16).toFloat())
            if (next == WAIT) break
            if (next > scan) scan = next
            cr.fill(0f); ci.fill(0f); e.fill(0f)
            sr = 0.0; si = 0.0; se = 0.0; filled = 0
        }
        // The blocks summed up so far come again with what follows: a frame may be starting in them.
        scan -= 16 * filled
        // What is left moves to the front, with the start of a frame still coming.
        val from = minOf(scan, len)
        if (from > CAP / 2 || len == CAP) {
            System.arraycopy(re, from, re, 0, len - from); System.arraycopy(im, from, im, 0, len - from)
            len -= from; base += from; scan = 0
        }
    }

    /**
     * A frame whose short training field was noticed around [near], turning by [w0] a sample. Returns where to go on
     * looking, or [WAIT] when its end has not come yet.
     */
    private fun packet(near: Int, w0: Float): Int {
        if (narrow(near) || rising(near)) return near + 64
        val cs = cos(w0)
        val sn = sin(w0)
        var c = 1f
        var s = 0f
        for (i in 0 until SEARCH + 128) {
            segR[i] = re[near + i] * c + im[near + i] * s
            segI[i] = im[near + i] * c - re[near + i] * s
            val t = c * cs - s * sn; s = s * cs + c * sn; c = t
        }
        // Where the signal repeats every 64 samples but no longer every 16: about the start of the long field.
        var rough = 0
        var most = Float.NEGATIVE_INFINITY
        var p64 = 0f
        var p16 = 0f
        for (i in 0 until SEARCH + 64) {
            p64 += segR[i] * segR[i + 64] + segI[i] * segI[i + 64]; p16 += segR[i] * segR[i + 16] + segI[i] * segI[i + 16]
            if (i < 64) continue
            val o = i - 64
            p64 -= segR[o] * segR[o + 64] + segI[o] * segI[o + 64]; p16 -= segR[o] * segR[o + 16] + segI[o] * segI[o + 16]
            if (p64 - p16 > most) { most = p64 - p16; rough = o }
        }
        val low = (rough - 24).coerceAtLeast(0)
        val high = (rough + 48).coerceAtMost(SEARCH)
        for (q in low until high + 64) {
            var a = 0f
            var b = 0f
            for (i in 0 until 64) { a += segR[q + i] * ltR[i] + segI[q + i] * ltI[i]; b += segI[q + i] * ltR[i] - segR[q + i] * ltI[i] }
            corr[q] = a * a + b * b
        }
        var at = low
        for (q in low + 1 until high) if (corr[q] + corr[q + 64] > corr[at] + corr[at + 64]) at = q
        var energy = 0f
        for (i in at until at + 128) energy += segR[i] * segR[i] + segI[i] * segI[i]
        // Both symbols alike and like the training symbol: 1 for a clean one, about 1/64 for noise.
        val like = (corr[at] + corr[at + 64]) / (energy * 52f * 64f + 1e-20f)
        if (like < LIKE) return near + 64
        preambles++
        val power = energy / 128
        val t0 = near + at
        var pr = 0f
        var pi = 0f
        for (i in at until at + 64) { pr += segR[i] * segR[i + 64] + segI[i] * segI[i + 64]; pi += segR[i] * segI[i + 64] - segI[i] * segR[i + 64] }
        val w = w0 + atan2(pi, pr) / 64f
        if (t0 + 128 + 80 * 5 > len) return WAIT
        // The channel, from both training symbols; their difference is the noise.
        symbol(t0, t0, w)
        for (i in 0 until 64) { hr[i] = fr[i]; hi[i] = fi[i] }
        symbol(t0 + 64, t0, w)
        var noise = 0f
        var sig = 0f
        var below = 1e-12f
        for (k in -26..26) {
            if (k == 0) continue
            val i = k and 63
            val l = Ofdm.LONG[k + 26]
            val dr = hr[i] - fr[i]; val di = hi[i] - fi[i]
            noise += dr * dr + di * di
            hr[i] = (hr[i] + fr[i]) / 2 * l; hi[i] = (hi[i] + fi[i]) / 2 * l
            sig += hr[i] * hr[i] + hi[i] * hi[i]
            if (k == -1) below += sig
        }
        lean = abs(10 * log10(max(sig - below, 1e-12f) / below))
        val snr = 10 * log10(max(1e-3f, 2 * sig / max(noise, 1e-12f)))
        floor = noise / 104
        smoothed = echoes.smooth(hr, hi, floor / 2)
        // SIGNAL: the rate and the length, in BPSK.
        val track = Track()
        demap(t0 + 144, t0, w, track, signal, 0, 0)
        viterbi.decode(soft, 0, 24, bits)
        var rate = 0
        for (i in 0 until 4) rate = (rate shl 1) or bits[i].toInt()
        val length = number(5, 12)
        var parity = 0
        for (i in 0 until 18) parity = parity xor bits[i].toInt()
        val mode = Ofdm.RATES[rate] ?: return t0 + 128
        if (parity != 0 || bits[4].toInt() != 0 || length < 14) return t0 + 128
        headers++
        val end = t0 + 208 + 80 * symbols(length, mode)
        // Where to go on behind a frame that is not read. One parity bit is all that checks the header: misread in a weak frame, it
        // announces up to five milliseconds, and a whole stay's frames were stepped over with it.
        val past = if (snr > SURE) minOf(end, len) else t0 + 128
        // Newer Wi-Fi announces 6 Mbit/s here, and a length that covers what really follows.
        if (mode === signal) {
            val ahead = track.copy()
            if (turned(t0 + 224, t0, w, ahead, 1)) return ht(t0, w, track, end, past, power, snr)
            if (length > 14 && turned(t0 + 304, t0, w, ahead, 2)) { skip("ac"); return past }
        }
        if (length > maxLength) return past
        if (end > len) return WAIT
        return when (data(t0 + 224, 80, t0, w, track, mode, length, false) { emit(it, mode, power, snr, w, t0) }) {
            Outcome.Read -> end
            Outcome.Unwanted -> past
            Outcome.Wrong -> t0 + 128
        }
    }

    /**
     * Bluetooth, Zigbee and the like trigger too. So narrow, they look like themselves after any few samples, and nearly as
     * much after 4 as after 16; a training field hardly does after 4 (0.17 of its power, two thirds with an echo as strong as itself).
     */
    private fun narrow(near: Int): Boolean {
        var ar = 0f; var ai = 0f
        var br = 0f; var bi = 0f
        var p = 0f
        for (i in near until near + 128) {
            val xr = re[i]; val xi = im[i]
            ar += xr * re[i + 4] + xi * im[i + 4]; ai += xr * im[i + 4] - xi * re[i + 4]
            br += xr * re[i + 16] + xi * im[i + 16]; bi += xr * im[i + 16] - xi * re[i + 16]
            p += xr * xr + xi * xi
        }
        return sqrt(ar * ar + ai * ai) > max(0.3f * p, 0.72f * sqrt(br * br + bi * bi))
    }

    /**
     * What was noticed lies before a far stronger signal: what the radio's offset on zero leaves, after loud frames, in a faint noise.
     * The long field of a frame starting only now would be past the search; its short one is noticed again from here on.
     */
    private fun rising(near: Int): Boolean {
        var before = 0f
        var after = 0f
        for (i in near until near + 64) before += re[i] * re[i] + im[i] * im[i]
        // As far as [narrow] looks: a frame's first samples there keep it from telling the offset for what it is.
        for (i in near + 64 until near + 144) after += re[i] * re[i] + im[i] * im[i]
        return after > 5 * before
    }

    private fun symbols(length: Int, m: OfdmMode) = (16 + 8 * length + 6 + m.data - 1) / m.data

    private fun number(at: Int, n: Int): Int { var v = 0; for (i in 0 until n) v = v or (bits[at + i].toInt() shl i); return v }

    private fun emit(mpdu: ByteArray, m: OfdmMode, power: Float, snr: Float, w: Float, t0: Int) {
        frames++
        SdrHealth.good()
        onFrame(OfdmFrame(mpdu, m.mbps, 10 * log10(max(power, 1e-12f)), snr, (w / (2 * PI) * Ofdm.SAMPLE_RATE).toFloat(), base + t0, lean))
    }

    /** An 802.11n frame, past its first header; [end] is what that one announced, [past] where to go on when its own is broken. */
    private fun ht(t0: Int, w: Float, track: Track, end: Int, past: Int, power: Float, snr: Float): Int {
        // Its own header, on two symbols turned by a quarter.
        demap(t0 + 224, t0, w, track, signal, 1, 0, quarter = true)
        demap(t0 + 304, t0, w, track, signal, 2, 1, quarter = true)
        viterbi.decode(soft, 0, 48, bits)
        var crc = 0
        for (i in 34 until 42) crc = (crc shl 1) or bits[i].toInt()
        if (crc != Ofdm.htCrc(bits)) { skip("n header"); return past }
        val mode = Ofdm.HT.getOrNull(number(0, 7))
        val length = number(8, 16)
        val aggregated = bits[27].toInt() == 1
        // 40 MHz, several streams, STBC and LDPC are stepped over.
        if (mode == null || bits[7].toInt() != 0 || length !in 14..maxLength || number(28, 2) != 0 || bits[30].toInt() != 0 || number(32, 2) != 0) {
            skip(listOfNotNull("n", "mcs${number(0, 7)}", "40MHz".takeIf { bits[7].toInt() != 0 }, "long".takeIf { length > maxLength }, "stbc".takeIf { number(28, 2) != 0 }, "ldpc".takeIf { bits[30].toInt() != 0 }, "ess".takeIf { number(32, 2) != 0 }).joinToString(" "))
            return minOf(end, len)
        }
        val short = bits[31].toInt() == 1
        val period = if (short) 72 else 80
        val start = t0 + 128 + 80 * 5
        val last = maxOf(end, start + period * symbols(length, mode))
        if (last > len) return WAIT
        // The channel again: the training symbol of these frames has more subcarriers, and may be sent from more antennas.
        for (i in 0 until 64) { ltHr[i] = hr[i]; ltHi[i] = hi[i] }
        symbol(start - 64, t0, w)
        for (k in -28..28) { val i = k and 63; val l = Ofdm.HT_LONG[k + 28]; hr[i] = fr[i] * l; hi[i] = fi[i] * l }
        if (smoothed && echoesHt.smooth(hr, hi, floor)) join()
        data(start + period - 64, period, t0, w, track.restart(), mode, length, aggregated) { emit(it, mode, power, snr, w, t0) }
        return last
    }

    /**
     * The channel of an 802.11n frame's own training, one symbol, averaged with that of the older one, two symbols, turned and
     * scaled to it: when the same antenna sent both, which shows in no more being left between them than the noise.
     */
    private fun join() {
        var r = 0f
        var q = 0f
        var e = 1e-20f
        for (k in -26..26) {
            if (k == 0) continue
            val i = k and 63
            r += hr[i] * ltHr[i] + hi[i] * ltHi[i]; q += hi[i] * ltHr[i] - hr[i] * ltHi[i]; e += ltHr[i] * ltHr[i] + ltHi[i] * ltHi[i]
        }
        r /= e; q /= e
        var rest = 0f
        for (k in -26..26) {
            if (k == 0) continue
            val i = k and 63
            val x = ltHr[i] * r - ltHi[i] * q; val y = ltHr[i] * q + ltHi[i] * r
            rest += (hr[i] - x) * (hr[i] - x) + (hi[i] - y) * (hi[i] - y)
            ltHr[i] = x; ltHi[i] = y
        }
        // Both smoothed, about 14 times the noise of a subcarrier are left; the average wins up to twice that.
        if (rest > 28 * floor) return
        for (k in -26..26) { if (k == 0) continue; val i = k and 63; hr[i] = (hr[i] + 2 * ltHr[i]) / 3; hi[i] = (hi[i] + 2 * ltHi[i]) / 3 }
    }

    /**
     * The data symbols, the first at [at] and one every [period]: hands over the frames whose FCS holds. Of frames sent
     * together, each is checked alone, and the whole is always [Outcome.Read].
     */
    private fun data(at: Int, period: Int, t0: Int, w: Float, track: Track, m: OfdmMode, length: Int, aggregated: Boolean, out: (ByteArray) -> Unit): Outcome {
        val count = symbols(length, m)
        val total = 16 + 8 * length + 6
        // Frames sent together each come after four bytes.
        val head = if (aggregated) 4 else 0
        // The pilots' signs go on from the headers' symbols.
        val n0 = if (m.ht) 3 else 1
        var ready = 0
        val first = 16 + 8 * (head + START)
        if (total > first + LAG + 64) {
            ready = (first + LAG + m.data - 1) / m.data
            for (s in 0 until ready) demap(at + period * s, t0, w, track, m, n0 + s, s)
            viterbi.decode(soft, 0, first + LAG, bits, tailed = false)
            val start = bytes(first, head + START)
            val size = if (aggregated) (start[0].toInt() and 0xFF ushr 4) or ((start[1].toInt() and 0xFF) shl 4) else length
            if (!wanted(size, start.copyOfRange(head, head + START))) return Outcome.Unwanted
        }
        for (s in ready until count) demap(at + period * s, t0, w, track, m, n0 + s, s)
        viterbi.decode(soft, 0, total, bits)
        val all = bytes(total, length)
        if (!aggregated) return if (Wifi80211.fcsOk(all)) { out(all); Outcome.Read } else Outcome.Wrong
        var p = 0
        while (p + 4 <= length) {
            val size = (all[p].toInt() and 0xFF ushr 4) or ((all[p + 1].toInt() and 0xFF) shl 4)
            // Lost: the next delimiter is on a multiple of four.
            if (all[p + 3].toInt() != 0x4E || p + 4 + size > length) { p += 4; continue }
            if (size >= 14) all.copyOfRange(p + 4, p + 4 + size).let { if (Wifi80211.fcsOk(it)) out(it) }
            p += 4 + (size + 3) / 4 * 4
        }
        return Outcome.Read
    }

    /** What became of a frame's data. [Unwanted] was not checked: behind a misread header, it is what any noise gives. */
    private enum class Outcome { Read, Unwanted, Wrong }

    /** The first [count] bytes of the [n] bits decoded, the scrambler taken off. */
    private fun bytes(n: Int, count: Int): ByteArray {
        val seq = Ofdm.scramble(IntArray(7) { bits[it].toInt() }, n)
        return ByteArray(count) { b ->
            var v = 0
            for (j in 0 until 8) { val i = 16 + 8 * b + j; v = v or ((bits[i].toInt() xor seq[i]) shl j) }
            v.toByte()
        }
    }

    /**
     * What the pilots show drifting: the timing, as a phase a subcarrier; the [phase] of a symbol and its [turn] from one to the
     * next. One symbol's pilots alone give the phase too roughly for a weak frame: what they say counts for what it is worth
     * beside what the earlier ones foretell (a Kalman filter; [pp], [pt] and [tt] are how unsure the two are, and together).
     */
    private class Track {
        var slope = 0f
        var phase = 0f
        private var turn = 0f
        private var pp = 0.01f
        private var pt = 0f
        private var tt = 0.03f

        /** The next symbol, its pilots [seen] at that phase, give or take [unsure] (squared). */
        fun next(seen: Float, unsure: Float) {
            phase += turn
            pp += 2 * pt + tt + 1e-4f; pt += tt; tt += 1e-5f
            val off = (seen - phase).IEEErem(2 * PI.toFloat())
            val a = pp / (pp + unsure)
            val b = pt / (pp + unsure)
            phase += a * off; turn += b * off
            tt -= b * pt; pt -= a * pt; pp -= a * pp
        }

        /** The same, to look ahead. */
        fun copy() = Track().also { it.slope = slope; it.phase = phase; it.turn = turn; it.pp = pp; it.pt = pt; it.tt = tt }

        /** For the same symbols behind a new training, which takes off the phase and the timing so far. */
        fun restart() = copy().also { it.slope = 0f; it.phase = 0f; it.pp = 0.01f; it.pt = 0f }
    }

    /** The 64 subcarriers of the symbol at [at], the carrier turning by [w] a sample since [t0]. */
    private fun symbol(at: Int, t0: Int, w: Float) {
        // A little early, in the guard interval: an echo or a late estimate then costs nothing.
        val from = at - EARLY
        val step = w.toDouble()
        var c = cos(step * (from - t0))
        var s = sin(step * (from - t0))
        val cs = cos(step)
        val sn = sin(step)
        for (i in 0 until 64) {
            val xr = re[from + i]; val xi = im[from + i]
            fr[i] = (xr * c + xi * s).toFloat(); fi[i] = (xi * c - xr * s).toFloat()
            val t = c * cs - s * sn; s = s * cs + c * sn; c = t
        }
        fft.forward(fr, fi)
    }

    /** Has [t] follow the pilots of the symbol just transformed, the [n]th after the training. */
    private fun pilots(t: Track, m: OfdmMode, n: Int) {
        val pol = Ofdm.POLARITY[n % 127]
        var cr = 0f
        var ci = 0f
        val phR = FloatArray(4)
        val phI = FloatArray(4)
        for (j in 0 until 4) {
            val k = Ofdm.PILOTS[j]; val i = k and 63
            // In 802.11n the signs also go round the four pilots.
            val g = (pol * Ofdm.PILOT_SIGN[if (m.ht) (n - 3 + j) % 4 else j]).toFloat()
            val zr = g * (fr[i] * hr[i] + fi[i] * hi[i]); val zi = g * (fi[i] * hr[i] - fr[i] * hi[i])
            val c = cos(t.slope * k); val s = sin(t.slope * k)
            phR[j] = zr * c + zi * s; phI[j] = zi * c - zr * s
            cr += phR[j]; ci += phI[j]
        }
        // How far the outer pilots turn from the mean: the clocks drifting apart.
        var num = 0f
        var den = 1e-20f
        val mean = sqrt(cr * cr + ci * ci) + 1e-20f
        for (j in 0 until 4) {
            val k = Ofdm.PILOTS[j]
            num += k * (phI[j] * cr - phR[j] * ci) / mean
            den += k * k * abs(phR[j] * cr + phI[j] * ci) / mean
        }
        t.slope += 0.15f * (num / den).coerceIn(-0.05f, 0.05f)
        t.next(atan2(ci, cr), floor / (2 * mean))
    }

    /**
     * Soft bits of the symbol whose useful part is at [at], the [n]th after the training (0 is SIGNAL), deinterleaved into
     * [soft] as the [slot]th of its kind; [quarter]: its points are on the other axis.
     */
    private fun demap(at: Int, t0: Int, w: Float, t: Track, m: OfdmMode, n: Int, slot: Int, quarter: Boolean = false) {
        symbol(at, t0, w)
        val bpsc = m.bpsc
        pilots(t, m, n)
        val cs = cos(t.slope)
        val sn = sin(t.slope)
        var c = cos(t.phase - 29 * t.slope)
        var s = sin(t.phase - 29 * t.slope)
        var kk = -29
        for (d in m.carriers.indices) {
            val k = m.carriers[d]; val i = k and 63
            val zr = fr[i] * hr[i] + fi[i] * hi[i]; val zi = fi[i] * hr[i] - fr[i] * hi[i]
            while (kk < k) { val u = c * cs - s * sn; s = s * cs + c * sn; c = u; kk++ }
            val x = zr * c + zi * s; val y = zi * c - zr * s
            val o = d * bpsc
            when (bpsc) {
                1 -> points[o] = if (quarter) -y else -x
                2 -> { points[o] = -x; points[o + 1] = -y }
                4 -> {
                    val g = 2 * (hr[i] * hr[i] + hi[i] * hi[i]) / sqrt(10f)
                    points[o] = -x; points[o + 1] = abs(x) - g; points[o + 2] = -y; points[o + 3] = abs(y) - g
                }
                else -> {
                    val g = 2 * (hr[i] * hr[i] + hi[i] * hi[i]) / sqrt(42f)
                    points[o] = -x; points[o + 1] = abs(x) - 2 * g; points[o + 2] = abs(points[o + 1]) - g
                    points[o + 3] = -y; points[o + 4] = abs(y) - 2 * g; points[o + 5] = abs(points[o + 4]) - g
                }
            }
        }
        // The bits not sent say nothing.
        var k = 0
        val off = 2 * m.data * slot
        for (j in 0 until 2 * m.data) soft[off + j] = if (m.kept[j % m.kept.size]) points[m.map[k++]] else 0f
    }

    /**
     * The points of the symbol at [at], the [n]th after the training, lie on the imaginary axis: the mark of an 802.11n or ac
     * header behind a 6 Mbit/s SIGNAL. The pilots stay on the real one in every kind of frame: they tell how far the whole
     * symbol has turned. Without them one weak 6 Mbit/s frame in eight was taken for 802.11n and lost.
     */
    private fun turned(at: Int, t0: Int, w: Float, t: Track, n: Int): Boolean {
        symbol(at, t0, w)
        pilots(t, signal, n)
        val c = cos(t.phase)
        val s = sin(t.phase)
        var a = 0f
        var b = 0f
        for (k in Ofdm.DATA) {
            val i = k and 63
            val zr = fr[i] * hr[i] + fi[i] * hi[i]; val zi = fi[i] * hr[i] - fr[i] * hi[i]
            val x = zr * c + zi * s; val y = zi * c - zr * s
            a += x * x; b += y * y
        }
        return b > 1.2f * a
    }

    companion object {
        private const val CAP = 1 shl 17
        /** Longest frame decoded, FCS included: beacons and controller reports are far shorter. */
        const val MAX_LEN = 600
        /** Bytes given to [wanted]: the header and the start of a beacon's name. */
        const val START = 39
        /** Bits decoded past the ones wanted, for these to be settled. */
        private const val LAG = 40
        /** Samples searched for the long training field after the trigger. */
        private const val SEARCH = 272
        /** Blocks of 16 samples the short training field is looked for in: it gives nine. */
        private const val BLOCKS = 8
        /**
         * How alike two periods of it must be: the squared correlation (0 to 1) times the samples it is made of. Noise alone
         * passes exp(-10) of the time, and a whole field from a correlation of 0.28, 4 dB under the noise.
         */
        private const val TRIGGER = 10f
        private const val LIKE = 0.2f
        /** From this many decibels on, a header is practically always right; nearly all frames are read from 1 dB on. */
        private const val SURE = 10f
        /** Samples of the guard interval each symbol is read from. */
        internal const val EARLY = 4
        private const val WAIT = -1
    }
}
