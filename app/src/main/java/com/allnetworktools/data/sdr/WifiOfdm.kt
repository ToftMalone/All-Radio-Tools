package com.allnetworktools.data.sdr

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt

/** A Wi-Fi frame sent in OFDM: the MPDU with its FCS, checked. */
class OfdmFrame(val mpdu: ByteArray, val rateMbps: Int, val levelDb: Float, val snrDb: Float, val cfoHz: Float, val atSample: Long)

/** The parts of 802.11a/g OFDM (IEEE 802.11 clause 17) both the receiver and the tests' transmitter use. */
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
    fun interleaver(bpsc: Int): IntArray {
        val n = 48 * bpsc
        val s = max(bpsc / 2, 1)
        return IntArray(n) { k ->
            val i = n / 16 * (k % 16) + k / 16
            s * (i / s) + (i + n - 16 * i / n) % s
        }
    }

    /** The RATE field (first bit highest) and its data bits a symbol, for all eight rates. */
    val RATES = mapOf(0b1101 to (6 to 24), 0b1111 to (9 to 36), 0b0101 to (12 to 48), 0b0111 to (18 to 72), 0b1001 to (24 to 96), 0b1011 to (36 to 144), 0b0001 to (48 to 192), 0b0011 to (54 to 216))
}

/**
 * Receives 802.11a/g frames at 20 MS/s, the channel centred, at 6, 12 and 24 Mbit/s: the half-rate codes, those management
 * frames and Xbox controllers use. The short training field's 16-sample repetition triggers and gives the carrier offset, the
 * long one the timing and the channel; the pilots then follow the phase and the clocks' drift. Only frames whose FCS
 * holds come out. [wanted] looks at a frame's length and first [START] bytes, not checked yet, and spares the rest of the
 * work on those of no interest.
 */
class OfdmReceiver(private val wanted: (length: Int, start: ByteArray) -> Boolean = { _, _ -> true }, private val onFrame: (OfdmFrame) -> Unit) {
    private val re = FloatArray(CAP)
    private val im = FloatArray(CAP)
    private var len = 0
    private var base = 0L
    private var scan = 0
    private var dcR = 0f
    private var dcI = 0f
    private var dcSet = false

    private val fft = Fft(64)
    private val fr = FloatArray(64)
    private val fi = FloatArray(64)
    private val hr = FloatArray(64)
    private val hi = FloatArray(64)
    private val ltR = FloatArray(64)
    private val ltI = FloatArray(64)
    private val viterbi = Viterbi7(Viterbi7.WIFI)
    private val maps = mapOf(1 to Ofdm.interleaver(1), 2 to Ofdm.interleaver(2), 4 to Ofdm.interleaver(4))
    private val soft = FloatArray(2 * (22 + 8 * MAX_LEN) + 192)
    private val coded = FloatArray(192)
    private val bits = ByteArray(22 + 8 * MAX_LEN)
    private val segR = FloatArray(SEARCH + 128)
    private val segI = FloatArray(SEARCH + 128)
    private val corr = FloatArray(SEARCH + 64)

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

    fun reset() { len = 0; scan = 0 }

    /** Signed 8-bit IQ pairs, as the radio gives them. */
    fun feed(buf: ByteArray, count: Int) {
        val n = count / 2
        if (n == 0) return
        var sr = 0L
        var si = 0L
        for (i in 0 until n) { sr += buf[2 * i]; si += buf[2 * i + 1] }
        val a = if (dcSet) 0.2f else 1f
        dcSet = true
        dcR += a * (sr.toFloat() / n - dcR); dcI += a * (si.toFloat() / n - dcI)
        var i = 0
        while (i < n) {
            val m = minOf(n - i, CAP - len)
            for (k in 0 until m) { re[len + k] = (buf[2 * (i + k)] - dcR) / 128f; im[len + k] = (buf[2 * (i + k) + 1] - dcI) / 128f }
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
        // Four blocks of 16 products a 16-sample period apart, sliding a block at a time.
        val cr = FloatArray(4)
        val ci = FloatArray(4)
        val e = FloatArray(4)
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
            cr[slot] = a; ci[slot] = b; e[slot] = p
            slot = (slot + 1) and 3; filled++
            scan += 16
            if (filled < 4) continue
            val sr = cr[0] + cr[1] + cr[2] + cr[3]
            val si = ci[0] + ci[1] + ci[2] + ci[3]
            val se = (e[0] + e[1] + e[2] + e[3]) / 2
            if (sr * sr + si * si < TRIGGER * TRIGGER * se * se || se < 1e-7f) continue
            val next = packet(scan - 48, atan2(si, sr) / 16f, se / 64)
            if (next == WAIT) { scan -= 64; break }
            if (next > scan) scan = next
            filled = 0
        }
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
    private fun packet(near: Int, w0: Float, power: Float): Int {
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
        val t0 = near + at
        var pr = 0f
        var pi = 0f
        for (i in at until at + 64) { pr += segR[i] * segR[i + 64] + segI[i] * segI[i + 64]; pi += segR[i] * segI[i + 64] - segI[i] * segR[i + 64] }
        val w = w0 + atan2(pi, pr) / 64f
        if (t0 + 128 + 80 * 3 > len) return WAIT
        // The channel, from both training symbols; their difference is the noise.
        symbol(t0, t0, w)
        for (i in 0 until 64) { hr[i] = fr[i]; hi[i] = fi[i] }
        symbol(t0 + 64, t0, w)
        var noise = 0f
        var sig = 0f
        for (k in -26..26) {
            if (k == 0) continue
            val i = k and 63
            val l = Ofdm.LONG[k + 26]
            val dr = hr[i] - fr[i]; val di = hi[i] - fi[i]
            noise += dr * dr + di * di
            hr[i] = (hr[i] + fr[i]) / 2 * l; hi[i] = (hi[i] + fi[i]) / 2 * l
            sig += hr[i] * hr[i] + hi[i] * hi[i]
        }
        // SIGNAL: the rate and the length, in BPSK.
        val track = Track()
        demap(0, t0, w, track, 1, coded, 0)
        viterbi.decode(coded, 0, 24, bits)
        var rate = 0
        for (i in 0 until 4) rate = (rate shl 1) or bits[i].toInt()
        var length = 0
        for (i in 0 until 12) length = length or (bits[5 + i].toInt() shl i)
        var parity = 0
        for (i in 0 until 18) parity = parity xor bits[i].toInt()
        val (mbps, perSymbol) = Ofdm.RATES[rate] ?: return t0 + 128
        if (parity != 0 || bits[4].toInt() != 0 || length < 14) return t0 + 128
        headers++
        val symbols = (16 + 8 * length + 6 + perSymbol - 1) / perSymbol
        val end = t0 + 128 + 80 * (1 + symbols)
        // The other rates' frames are stepped over. So are those of newer Wi-Fi, which announce 6 Mbit/s here.
        val bpsc = when (mbps) { 6 -> 1; 12 -> 2; 24 -> 4; else -> 0 }
        if (bpsc == 0 || length > MAX_LEN) return minOf(end, len)
        if (mbps == 6 && turned(1, t0, w) || mbps == 6 && symbols > 1 && turned(2, t0, w)) return minOf(end, len)
        if (end > len) return WAIT
        val total = 16 + 8 * length + 6
        var ready = 0
        val first = 16 + 8 * START
        if (total > first + LAG + 64) {
            ready = (first + LAG + perSymbol - 1) / perSymbol
            for (s in 0 until ready) demap(s + 1, t0, w, track, bpsc, soft, s * 48 * bpsc)
            viterbi.decode(soft, 0, first + LAG, bits, tailed = false)
            if (!wanted(length, bytes(first, START))) return end
        }
        for (s in ready until symbols) demap(s + 1, t0, w, track, bpsc, soft, s * 48 * bpsc)
        viterbi.decode(soft, 0, total, bits)
        val mpdu = bytes(total, length)
        if (!Wifi80211.fcsOk(mpdu)) return t0 + 128
        frames++
        SdrHealth.good()
        val snr = 10 * log10(max(1e-3f, 2 * sig / max(noise, 1e-12f)))
        onFrame(OfdmFrame(mpdu, mbps, 10 * log10(max(power, 1e-12f)), snr, (w / (2 * PI) * Ofdm.SAMPLE_RATE).toFloat(), base + t0))
        return end
    }

    /** The first [count] bytes of the [n] bits decoded, the scrambler taken off. */
    private fun bytes(n: Int, count: Int): ByteArray {
        val seq = Ofdm.scramble(IntArray(7) { bits[it].toInt() }, n)
        return ByteArray(count) { b ->
            var v = 0
            for (j in 0 until 8) { val i = 16 + 8 * b + j; v = v or ((bits[i].toInt() xor seq[i]) shl j) }
            v.toByte()
        }
    }

    /** What the pilots show drifting: the timing, as a phase a subcarrier. */
    private class Track { var slope = 0f }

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

    private fun load(n: Int, t0: Int, w: Float) = symbol(t0 + 128 + 80 * n + 16, t0, w)

    /** Soft bits of symbol [n] (0 is SIGNAL), deinterleaved into [out] from [off]. */
    private fun demap(n: Int, t0: Int, w: Float, t: Track, bpsc: Int, out: FloatArray, off: Int) {
        load(n, t0, w)
        val pol = Ofdm.POLARITY[n % 127]
        var cr = 0f
        var ci = 0f
        val phR = FloatArray(4)
        val phI = FloatArray(4)
        for (j in 0 until 4) {
            val k = Ofdm.PILOTS[j]; val i = k and 63
            val g = (pol * Ofdm.PILOT_SIGN[j]).toFloat()
            val zr = g * (fr[i] * hr[i] + fi[i] * hi[i]); val zi = g * (fi[i] * hr[i] - fr[i] * hi[i])
            val c = cos(t.slope * k); val s = sin(t.slope * k)
            phR[j] = zr * c + zi * s; phI[j] = zi * c - zr * s
            cr += phR[j]; ci += phI[j]
        }
        // How far the outer pilots turn from the mean: the clocks drifting apart.
        var num = 0f
        var den = 1e-20f
        val m = sqrt(cr * cr + ci * ci) + 1e-20f
        for (j in 0 until 4) {
            val k = Ofdm.PILOTS[j]
            num += k * (phI[j] * cr - phR[j] * ci) / m
            den += k * k * abs(phR[j] * cr + phI[j] * ci) / m
        }
        t.slope += 0.15f * (num / den).coerceIn(-0.05f, 0.05f)
        val ph = atan2(ci, cr)
        val map = maps.getValue(bpsc)
        val cell = FloatArray(4)
        // Where each interleaved bit comes from.
        val tmp = coded2
        val cs = cos(t.slope)
        val sn = sin(t.slope)
        var c = cos(ph - 27 * t.slope)
        var s = sin(ph - 27 * t.slope)
        var kk = -27
        for (d in 0 until 48) {
            val k = Ofdm.DATA[d]; val i = k and 63
            val zr = fr[i] * hr[i] + fi[i] * hi[i]; val zi = fi[i] * hr[i] - fr[i] * hi[i]
            while (kk < k) { val u = c * cs - s * sn; s = s * cs + c * sn; c = u; kk++ }
            val x = zr * c + zi * s; val y = zi * c - zr * s
            when (bpsc) {
                1 -> cell[0] = -x
                2 -> { cell[0] = -x; cell[1] = -y }
                else -> {
                    val g = 2 * (hr[i] * hr[i] + hi[i] * hi[i]) / sqrt(10f)
                    cell[0] = -x; cell[1] = abs(x) - g; cell[2] = -y; cell[3] = abs(y) - g
                }
            }
            for (b in 0 until bpsc) tmp[d * bpsc + b] = cell[b]
        }
        for (k in 0 until 48 * bpsc) out[off + k] = tmp[map[k]]
    }

    private val coded2 = FloatArray(192)

    /** Symbol [n]'s points lie on the imaginary axis: the mark of an 802.11n or ac header behind a 6 Mbit/s SIGNAL. */
    private fun turned(n: Int, t0: Int, w: Float): Boolean {
        load(n, t0, w)
        var a = 0f
        var b = 0f
        for (k in Ofdm.DATA) {
            val i = k and 63
            val zr = fr[i] * hr[i] + fi[i] * hi[i]; val zi = fi[i] * hr[i] - fr[i] * hi[i]
            a += zr * zr; b += zi * zi
        }
        return b > 1.5f * a
    }

    companion object {
        private const val CAP = 1 shl 17
        /** Longest frame decoded, FCS included: beacons and controller reports are far shorter. */
        const val MAX_LEN = 600
        /** Bytes given to [wanted]: the header and a beacon's first element. */
        const val START = 38
        /** Bits decoded past the ones wanted, for these to be settled. */
        private const val LAG = 40
        /** Samples searched for the long training field after the trigger. */
        private const val SEARCH = 272
        /** How alike two periods of the short training field are (0 to 1) when it is noticed. */
        private const val TRIGGER = 0.5f
        private const val LIKE = 0.3f
        private const val EARLY = 4
        private const val WAIT = -1
    }
}
