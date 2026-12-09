package com.allnetworktools.data.sdr

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * MT63 (Pawel Jalocha SP9VRC): 64 carriers in differential BPSK, one symbol every 200 samples of an internal rate of
 * twice the bandwidth, the carriers 4 FFT bins of 512 apart; each 7-bit character a Walsh-Hadamard codeword over the
 * 64 carriers, spread over the next 32 (short) or 64 (long) symbols. Coding layer and receiver ported from OnAir
 * (GPL-3.0-or-later, Copyright (C) 2026 Kristijonas Adomaitis and OnAir contributors), the pulse table from fldigi.
 */
object Mt63 {
    const val CARRIERS = 64
    const val FFT = 512
    const val SYM_SEP = 200
    const val CARR_SEP = 4
    const val BNOM = FFT - 128

    private val HALF = doubleArrayOf(
        -0.00000, 0.00011, 0.00042, 0.00093, 0.00161, 0.00239, 0.00316, 0.00381, 0.00414, 0.00398, 0.00315, 0.00153, -0.00094, -0.00427, -0.00836, -0.01306,
        -0.01817, -0.02347, -0.02872, -0.03371, -0.03822, -0.04202, -0.04485, -0.04642, -0.04638, -0.04430, -0.03974, -0.03227, -0.02152, -0.00725, 0.01062, 0.03193,
        0.05629, 0.08310, 0.11159, 0.14087, 0.17004, 0.19826, 0.22487, 0.24941, 0.27171, 0.29193, 0.31049, 0.32812, 0.34574, 0.36437, 0.38508, 0.40887,
        0.43653, 0.46858, 0.50521, 0.54622, 0.59103, 0.63870, 0.68805, 0.73768, 0.78616, 0.83206, 0.87411, 0.91123, 0.94254, 0.96742, 0.98544, 0.99634, 0.99999,
    )
    private fun tab(k0: Int): Double { val k = k0.coerceIn(0, 128); return HALF[if (k <= 64) k else 128 - k] }

    /** The symbol pulse at [n] (0 to 512, fractional), Catmull-Rom over the table. */
    fun pulse(n: Double): Double {
        if (n < 0 || n > FFT) return 0.0
        val x = n / 4.0
        val i = minOf(127, floor(x).toInt())
        val f = x - i
        val p0 = tab(i - 1); val p1 = tab(i); val p2 = tab(i + 1); val p3 = tab(i + 2)
        return 0.5 * (2 * p1 + (-p0 + p2) * f + (2 * p0 - 5 * p1 + 4 * p2 - p3) * f * f + (-p0 + 3 * p1 - 3 * p2 + p3) * f * f * f)
    }

    val WINDOW = FloatArray(FFT) { pulse(it.toDouble()).toFloat() }

    fun intlLen(long: Boolean) = if (long) 64 else 32
    private fun stepOf(long: Boolean, i: Int) = if (long) (i + 1) and 63 else 4 + (i and 3)
    fun intlDelay(long: Boolean, carrier: Int): Int { val l = intlLen(long); var p = 0; for (j in 0 until carrier) p = (p + stepOf(long, j)) % l; return p }

    fun walshEncode(code: Int): IntArray {
        val c = code and 127; val row = c and 63; val sgn = if (c >= 64) -1 else 1
        return IntArray(CARRIERS) { i -> sgn * (if (Integer.bitCount(i and row) and 1 == 1) -1 else 1) }
    }

    /** Soft vector (> 0: w = +1) to a code, with the peak over the rms of the other correlations. */
    fun walshDecode(s: FloatArray): Pair<Int, Float> {
        val a = s.copyOf()
        var h = 1
        while (h < CARRIERS) {
            var i = 0
            while (i < CARRIERS) { for (j in i until i + h) { val x = a[j]; val y = a[j + h]; a[j] = x + y; a[j + h] = x - y }; i += 2 * h }
            h = h shl 1
        }
        var best = 0
        for (i in 1 until CARRIERS) if (abs(a[i]) > abs(a[best])) best = i
        var rest = 0.0
        for (i in 0 until CARRIERS) if (i != best) rest += a[i].toDouble() * a[i]
        val conf = (abs(a[best]) / sqrt(rest / (CARRIERS - 1) + 1e-6)).toFloat()
        return (if (a[best] < 0) best + 64 else best) to conf
    }

    /** Transmit side, for the tests: one character in, the 64 bits of this symbol out (1 = keep the phase). */
    class Encoder(private val long: Boolean) {
        private val l = intlLen(long)
        private val pipe = IntArray(l * CARRIERS).also { p -> var r = 1L; for (i in p.indices) { r = (r * 1664525 + 1013904223) and 0xFFFFFFFFL; p[i] = (r shr 31).toInt() } }
        private var ptr = 0
        fun process(code: Int): IntArray {
            val w = walshEncode(code)
            for (i in 0 until CARRIERS) pipe[ptr * CARRIERS + i] = if (w[i] < 0) 1 else 0
            val bits = IntArray(CARRIERS) { i -> pipe[(((ptr - intlDelay(long, i)) % l + l) % l) * CARRIERS + i] }
            ptr = (ptr + 1) % l
            return bits
        }
    }

    class Deinterleaver(long: Boolean) {
        private val len = intlLen(long)
        private val delay = IntArray(CARRIERS) { intlDelay(long, it) }
        private val ring = FloatArray(len * CARRIERS)
        private var pos = 0
        private var filled = 0
        fun push(u: FloatArray): Pair<Int, Float>? {
            u.copyInto(ring, pos * CARRIERS)
            pos = (pos + 1) % len
            if (filled < len) { filled++; if (filled < len) return null }
            val s = FloatArray(CARRIERS) { i -> ring[((pos + delay[i]) % len) * CARRIERS + i] }
            return walshDecode(s)
        }
    }

    /** Complex 12 kS/s of MT63 sending [text] around the audio [centreHz] (for the tests). */
    fun modulate(text: String, bw: Int = 1000, centreHz: Double = 1_500.0, long: Boolean = false, idle: Int = 40): Pair<FloatArray, FloatArray> {
        val enc = Encoder(long)
        val codes = IntArray(idle) + text.map { it.code and 127 }.toIntArray() + IntArray(intlLen(long) + idle)
        val rate = 2.0 * bw
        val phase = IntArray(CARRIERS) { 1 }
        val amps = ArrayList<IntArray>()
        for (c in codes) { val b = enc.process(c); for (i in 0 until CARRIERS) if (b[i] == 0) phase[i] = -phase[i]; amps += phase.copyOf() }
        val n = ((amps.size * SYM_SEP + FFT) / rate * 12_000).toInt()
        val re = FloatArray(n); val im = FloatArray(n)
        val fHz = DoubleArray(CARRIERS) { i -> val b = (BNOM + CARR_SEP * i) % FFT; (if (b >= FFT / 2) b - FFT else b) * rate / FFT }
        for (t in 0 until n) {
            val ni = t * rate / 12_000
            var ar = 0.0; var ai = 0.0
            val k1 = floor(ni / SYM_SEP).toInt(); val k0 = maxOf(0, k1 - 2)
            for (k in k0..minOf(amps.size - 1, k1)) {
                val p = pulse(ni - k * SYM_SEP)
                if (p == 0.0) continue
                for (i in 0 until CARRIERS) {
                    val ph = 2 * PI * (centreHz + fHz[i]) * t / 12_000
                    ar += p * amps[k][i] * cos(ph); ai += p * amps[k][i] * sin(ph)
                }
            }
            re[t] = (ar / 8).toFloat(); im[t] = (ai / 8).toFloat()
        }
        return re to im
    }
}

/**
 * The MT63 receiver at one bandwidth ([bw], 500, 1000 or 2000 Hz): the signal's centre found as the flattest, loudest
 * block of that width in the audio; mixed down and decimated to the internal rate; the symbol timing, the comb's bin
 * and the residual frequency found together over 16 symbols (the phase changes must be 0 or π); then each symbol at
 * three instants (early, on time, late) for the timing loop, the frequency loop on the squared phase change, and both
 * interleaves decoded: the cleaner Walsh codewords tell which one is sent.
 */
class Mt63Decoder(val bw: Int = 1000, private val onChar: (Char) -> Unit) {
    private val rate = 2.0 * bw
    private val dec = (HfAudioFront.RATE / rate).toInt()
    private val decim = FloatDecimator(dec, 0.37 * rate / HfAudioFront.RATE, 32 * dec + 1)
    private var fc = 1_500.0
    private var theta = 0.0
    private var y = FloatArray(1 shl 15); private var yi = FloatArray(1 shl 15)
    private var ny = 0
    private val fft = Fft(Mt63.FFT)
    private var locked = false
    private var nextStart = 0
    private var comb = Mt63.BNOM
    private var tauAcc = 0f
    private val prev = Array(3) { FloatArray(2 * Mt63.CARRIERS) }
    private var dS = Mt63.Deinterleaver(false)
    private var dL = Mt63.Deinterleaver(true)
    private var qS = 0f; private var qL = 0f
    private var low = 0
    private var sinceLock = 0
    private var sinceSearch = 0
    var centreHz: Double = fc; private set
    val isLocked: Boolean get() = locked

    // The block search: the loudest bw-wide stretch of the averaged spectrum.
    private val blockN = 4096
    private val bFft = Fft(blockN)
    private val br = FloatArray(blockN); private val bi = FloatArray(blockN)
    private val bAcc = DoubleArray(blockN)
    private var bFill = 0
    private var bBlocks = 0

    private var mr = FloatArray(0); private var mi = FloatArray(0)
    private val or2 = FloatArray(8192); private val oi2 = FloatArray(8192)

    fun feed(re: FloatArray, im: FloatArray, n: Int) {
        if (!locked) for (k in 0 until n) {
            br[bFill] = re[k]; bi[bFill] = im[k]
            if (++bFill == blockN) { bFill = 0; block() }
        }
        if (mr.size < n) { mr = FloatArray(n); mi = FloatArray(n) }
        var off = 0
        while (off < n) {
            val m = minOf(n - off, dec * (or2.size - 1))
            for (k in 0 until m) {
                val c = cos(theta).toFloat(); val s = sin(theta).toFloat()
                mr[k] = re[off + k] * c + im[off + k] * s; mi[k] = im[off + k] * c - re[off + k] * s
                theta += 2 * PI * fc / HfAudioFront.RATE
                if (theta > PI) theta -= 2 * PI
            }
            val c = decim.process(mr, mi, m, or2, oi2)
            for (j in 0 until c) push(or2[j], oi2[j])
            off += m
        }
    }

    private fun block() {
        for (k in 0 until blockN) { val w = (0.5 - 0.5 * cos(2 * PI * k / blockN)).toFloat(); br[k] *= w; bi[k] *= w }
        bFft.forward(br, bi)
        for (k in 0 until blockN) bAcc[k] += (br[k] * br[k] + bi[k] * bi[k]).toDouble()
        if (++bBlocks < 4) return
        bBlocks = 0
        val bin = HfAudioFront.RATE.toDouble() / blockN
        val w = (bw / bin).toInt()
        val lo = (100 / bin).toInt(); val hi = (3_900 / bin).toInt()
        var best = -1.0; var at = fc
        var sum = 0.0
        for (k in lo until lo + w) sum += bAcc[k]
        for (k in lo until hi - w) {
            if (sum > best) { best = sum; at = (k + w / 2.0) * bin }
            sum += bAcc[k + w] - bAcc[k]
        }
        if (!locked && abs(at - fc) > 4) { fc = at; centreHz = fc; ny = 0 }
        bAcc.fill(0.0)
    }

    private fun push(r: Float, i: Float) {
        if (ny == y.size) {
            // Keep the last part: what the synchroniser and the next symbols still need.
            val keep = minOf(ny, 2 * (Mt63.SYM_SEP * 18 + Mt63.FFT + 64))
            // A whole number of FFT lengths: the carriers' phase reference (the start modulo 512) stays the same.
            var drop = ny - keep
            drop -= drop % Mt63.FFT
            System.arraycopy(y, drop, y, 0, keep); System.arraycopy(yi, drop, yi, 0, keep)
            ny = keep; nextStart -= drop
        }
        y[ny] = r; yi[ny] = i; ny++
        if (!locked) {
            if (++sinceSearch >= Mt63.SYM_SEP * 4 && ny >= NEED) { sinceSearch = 0; trySync() }
        } else if (nextStart + Mt63.FFT + EL <= ny) symbol()
    }

    private val fr = FloatArray(Mt63.FFT); private val fi = FloatArray(Mt63.FFT)

    /** One window's FFT, the carriers of the comb at [b0] into [out] (re, im pairs), the carrier rotation taken out. */
    private fun frame(start: Int, b0: Int, out: FloatArray) {
        for (k in 0 until Mt63.FFT) { val w = Mt63.WINDOW[k]; fr[k] = y[start + k] * w; fi[k] = yi[start + k] * w }
        fft.forward(fr, fi)
        for (c in 0 until Mt63.CARRIERS) {
            val kb = (b0 + Mt63.CARR_SEP * c) and (Mt63.FFT - 1)
            // The carriers run on across windows: a window starting at [start] sees each turned by 2π kb start / 512.
            val a = -2 * PI * kb * (start.toLong() % Mt63.FFT) / Mt63.FFT
            val cr = cos(a).toFloat(); val ci = sin(a).toFloat()
            out[2 * c] = fr[kb] * cr - fi[kb] * ci; out[2 * c + 1] = fr[kb] * ci + fi[kb] * cr
        }
    }

    private fun trySync() {
        val base = ny - NEED
        val z = Array(SYNC_SYMS) { FloatArray(2 * Mt63.CARRIERS) }
        var bestM = -1.0; var bestB = comb; var bestTau = 0; var bestS = 0.0 to 0.0; var bestA = 1.0
        for (ti in 0 until PHASES) {
            val t0 = base + 40 + ti * (Mt63.SYM_SEP / PHASES)
            for (b0 in Mt63.BNOM - SEARCH..Mt63.BNOM + SEARCH) {
                var sr = 0.0; var si = 0.0; var a = 0.0
                for (k in 0 until SYNC_SYMS) frame(t0 + Mt63.SYM_SEP * k, b0, z[k])
                for (k in 1 until SYNC_SYMS) for (c in 0 until Mt63.CARRIERS) {
                    val xr = z[k][2 * c]; val xi = z[k][2 * c + 1]; val pr = z[k - 1][2 * c]; val pi = z[k - 1][2 * c + 1]
                    val rr = (xr * pr + xi * pi).toDouble(); val ri = (xi * pr - xr * pi).toDouble()
                    val m = hypot(rr, ri) + 1e-20
                    sr += (rr * rr - ri * ri) / m; si += 2 * rr * ri / m; a += m
                }
                val mm = hypot(sr, si)
                if (mm > bestM) { bestM = mm; bestB = b0; bestTau = t0; bestS = sr to si; bestA = a }
            }
        }
        val q = bestM / bestA
        if (q < 0.22) return
        // The residual frequency from the squared phase change, then go live.
        val delta = 0.5 * atan2(bestS.second, bestS.first) / (2 * PI * (Mt63.SYM_SEP / rate))
        fc += delta; centreHz = fc
        comb = bestB
        nextStart = bestTau + Mt63.SYM_SEP * ((ny - Mt63.FFT - EL - bestTau) / Mt63.SYM_SEP)
        while (nextStart + Mt63.FFT + EL <= ny) nextStart += Mt63.SYM_SEP
        val os = intArrayOf(-EL, 0, EL)
        for (o in 0 until 3) frame(nextStart - Mt63.SYM_SEP + os[o], comb, prev[o])
        dS = Mt63.Deinterleaver(false); dL = Mt63.Deinterleaver(true)
        qS = 0f; qL = 0f; low = 0; sinceLock = 0; tauAcc = 0f
        locked = true
    }

    private val z = FloatArray(2 * Mt63.CARRIERS)
    private val u = FloatArray(Mt63.CARRIERS)
    private var lastS: Pair<Int, Float>? = null
    private var lastL: Pair<Int, Float>? = null

    private fun symbol() {
        val os = intArrayOf(-EL, 0, EL)
        val e = DoubleArray(3)
        var sr = 0.0; var si = 0.0
        for (o in 0 until 3) {
            frame(nextStart + os[o], comb, z)
            val p = prev[o]
            for (c in 0 until Mt63.CARRIERS) {
                val rr = z[2 * c] * p[2 * c] + z[2 * c + 1] * p[2 * c + 1]
                val ri = z[2 * c + 1] * p[2 * c] - z[2 * c] * p[2 * c + 1]
                e[o] += abs(rr).toDouble()
                if (o == 1) {
                    val den = 0.5f * (z[2 * c] * z[2 * c] + z[2 * c + 1] * z[2 * c + 1] + p[2 * c] * p[2 * c] + p[2 * c + 1] * p[2 * c + 1]) + 1e-20f
                    u[c] = -(rr / den).coerceIn(-1f, 1f)
                    val m = hypot(rr, ri) + 1e-20f
                    sr += ((rr * rr - ri * ri) / m).toDouble(); si += (2 * rr * ri / m).toDouble()
                }
            }
            z.copyInto(p)
        }
        dS.push(u)?.let { lastS = it; qS += 0.12f * (minOf(it.second, 15f) - qS) }
        dL.push(u)?.let { lastL = it; qL += 0.12f * (minOf(it.second, 15f) - qL) }
        nextStart += Mt63.SYM_SEP
        sinceLock++
        // Timing: towards the instant whose phase changes are cleaner.
        tauAcc += ((e[2] - e[0]) / (e[0] + e[2] + 1e-20)).toFloat()
        if (tauAcc > 0.12f) { nextStart += 1; tauAcc = 0f } else if (tauAcc < -0.12f) { nextStart -= 1; tauAcc = 0f }
        // Frequency: the squared phase change turns by twice the error.
        val df = (0.5 * atan2(si, sr) / (2 * PI * (Mt63.SYM_SEP / rate))).coerceIn(-2.0, 2.0)
        fc += 0.15 * df; centreHz = fc
        val q = maxOf(qS, qL)
        if (sinceLock > 110 && q < DROP) { if (++low > 60) { locked = false; return } } else if (q >= DROP) low = 0
        if (sinceLock < 70 && q < LOCK) return
        val last = if (qL > qS) lastL else lastS
        if (last != null && last.second > CHAR_CONF && last.first != 0) {
            val ch = last.first
            if (ch == 13 || ch == 10) onChar('\n') else if (ch in 32..126) onChar(ch.toChar())
        }
    }

    /** The internal-rate samples directly (for the tests). */
    internal fun feedInternal(r: FloatArray, i: FloatArray, n: Int) { for (k in 0 until n) push(r[k], i[k]) }

    companion object {
        const val SYNC_SYMS = 16
        const val PHASES = 8
        const val SEARCH = 12
        const val EL = 24
        const val CHAR_CONF = 5f
        const val LOCK = 6.5f
        const val DROP = 3.8f
        val NEED = Mt63.SYM_SEP * (SYNC_SYMS + 1) + Mt63.FFT + 40
    }
}
