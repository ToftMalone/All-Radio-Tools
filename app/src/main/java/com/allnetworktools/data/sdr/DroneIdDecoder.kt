package com.allnetworktools.data.sdr

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/** A DroneID burst whose reference symbols were recognised. */
class DroneIdReading(
    /** Likeness to the two reference symbols, 0 to 1. */
    val match: Double,
    /** The 173 bytes sent, when their CRC is right. */
    val bytes: ByteArray?,
) {
    val packet: DroneIdPacket? = bytes?.let { DroneIdPacket.parse(it) }
}

/**
 * Reads a DroneID burst of DJI drones from complex samples. The layout comes from proto17/dji_droneid (MIT, © 2022 David
 * Protzman): 15 kHz subcarriers, 600 of them in use, nine symbols (the first, of no use, left out by some models), the
 * fourth and sixth being known references (Zadoff-Chu, roots 600 and 147), the six others QPSK; then the scrambler, the
 * rate matching and the turbo code of LTE, and a CRC-24.
 *
 * Recent models encrypt what they send: the burst is read, not its content, which is left as it is.
 */
class DroneIdDecoder {
    private val big = Fft(BIG)
    private val small = Fft(N)
    private val refs = intArrayOf(600, 147).map { reference(it) }
    /** Conjugate spectrum of each reference symbol, for the search. */
    private val refSpectra = refs.map { (r, i) ->
        val re = FloatArray(BIG); val im = FloatArray(BIG)
        val tr = FloatArray(N); val ti = FloatArray(N)
        inverse(r, i, tr, ti)
        tr.copyInto(re); ti.copyInto(im)
        big.forward(re, im)
        re to im
    }
    private val scrambler = LteGold.sequence(0x12345678, BITS)

    /**
     * The burst somewhere in [n] samples of [re], [im] at [rate], around [offsetHz] from the tuned frequency; null when
     * its references are not there.
     */
    fun read(re: FloatArray, im: FloatArray, n: Int, rate: Double, offsetHz: Double): DroneIdReading? {
        val xr = FloatArray(BIG)
        val xi = FloatArray(BIG)
        val len = resample(re, im, n, rate, offsetHz, xr, xi)
        if (len < 8 * N) return null
        val spot = find(xr, xi, len) ?: return null
        val start = spot.at - 3 * (N + CP) - LONG
        // The last symbol must be there; the first carries nothing.
        if (start + LONG + N + CP < 0 || start + LENGTH > len + 40) return DroneIdReading(spot.match, null)
        rotate(xr, xi, len, -spot.shiftHz / RATE)
        // What is left of the frequency error, from the copies before each symbol.
        var a = 0.0
        var b = 0.0
        for (s in 1 until SYMBOLS) {
            val from = start + startOf(s) - CP + 12
            for (i in max(0, from) until min(len - N, from + CP - 16)) {
                a += xr[i] * xr[i + N] + xi[i] * xi[i + N]
                b += xr[i] * xi[i + N] - xi[i] * xr[i + N]
            }
        }
        rotate(xr, xi, len, -atan2(b, a) / (2 * PI) / N)
        val bytes = demodulate(xr, xi, len, start)?.let { TurboK1408.decode(it) }
        return DroneIdReading(spot.match, bytes)
    }

    private class Spot(val at: Int, val shiftHz: Double, val match: Double)

    /** Looks for the two references, two symbols apart, over the frequency errors a pair of crystals can have. */
    private fun find(xr: FloatArray, xi: FloatArray, len: Int): Spot? {
        val fr = xr.copyOf()
        val fi = xi.copyOf()
        big.forward(fr, fi)
        val energy = DoubleArray(len + 1)
        for (i in 0 until len) energy[i + 1] = energy[i] + xr[i] * xr[i] + xi[i] * xi[i]
        val gap = 2 * (N + CP)
        val last = len - gap - N
        if (last <= 0) return null
        var best: Spot? = null
        val mags = Array(2) { FloatArray(BIG) }
        val pr = FloatArray(BIG)
        val pi = FloatArray(BIG)
        for (m in -SHIFTS..SHIFTS) {
            val shift = m * SHIFT_BINS
            for (k in 0..1) {
                val (zr, zi) = refSpectra[k]
                for (j in 0 until BIG) {
                    val q = (j + shift) and (BIG - 1)
                    // Conjugated, so that the forward transform goes back to time.
                    pr[j] = fr[q] * zr[j] + fi[q] * zi[j]
                    pi[j] = -(fi[q] * zr[j] - fr[q] * zi[j])
                }
                big.forward(pr, pi)
                for (t in 0 until len) mags[k][t] = hypot(pr[t], pi[t]) / BIG
            }
            for (t in 0 until last) {
                val e1 = energy[t + N] - energy[t]
                val e2 = energy[t + gap + N] - energy[t + gap]
                val c1 = mags[0][t] / Math.sqrt(e1 * N + 1e-12)
                val c2 = mags[1][t + gap] / Math.sqrt(e2 * N + 1e-12)
                val c = min(c1, c2)
                if (c > MIN_MATCH && c > (best?.match ?: 0.0)) best = Spot(t, shift * RATE / BIG, c)
            }
        }
        return best
    }

    /** Soft bits of the six data symbols, descrambled: positive for 0. */
    private fun demodulate(xr: FloatArray, xi: FloatArray, len: Int, start: Int): FloatArray? {
        val sr = Array(SYMBOLS) { FloatArray(CARRIERS) }
        val si = Array(SYMBOLS) { FloatArray(CARRIERS) }
        val tr = FloatArray(N)
        val ti = FloatArray(N)
        for (s in 1 until SYMBOLS) {
            val from = start + startOf(s) - EARLY
            for (i in 0 until N) { val k = from + i; val ok = k in 0 until len; tr[i] = if (ok) xr[k] else 0f; ti[i] = if (ok) xi[k] else 0f }
            small.forward(tr, ti)
            for (c in 0 until CARRIERS) { val b = bin(c); sr[s][c] = tr[b]; si[s][c] = ti[b] }
        }
        // The channel, seen on each reference.
        val hr = Array(2) { FloatArray(CARRIERS) }
        val hi = Array(2) { FloatArray(CARRIERS) }
        for (k in 0..1) {
            val (zr, zi) = refs[k]
            val s = 3 + 2 * k
            for (c in 0 until CARRIERS) {
                hr[k][c] = sr[s][c] * zr[c] + si[s][c] * zi[c]
                hi[k][c] = si[s][c] * zr[c] - sr[s][c] * zi[c]
            }
        }
        // It turns from one to the other by what is left of the frequency error.
        var a = 0.0
        var b = 0.0
        for (c in 0 until CARRIERS) { a += hr[0][c] * hr[1][c] + hi[0][c] * hi[1][c]; b += hr[0][c] * hi[1][c] - hi[0][c] * hr[1][c] }
        val turn = atan2(b, a) / 2 // per symbol
        // And along the carriers by the delay: taken off before smoothing.
        val mr = FloatArray(CARRIERS)
        val mi = FloatArray(CARRIERS)
        val c1 = cos(-turn).toFloat(); val s1 = sin(-turn).toFloat()
        for (c in 0 until CARRIERS) {
            // Both brought to the symbol between them.
            mr[c] = hr[0][c] * c1 - hi[0][c] * -s1 + hr[1][c] * c1 - hi[1][c] * s1
            mi[c] = hr[0][c] * -s1 + hi[0][c] * c1 + hr[1][c] * s1 + hi[1][c] * c1
        }
        a = 0.0; b = 0.0
        for (c in 1 until CARRIERS) { a += mr[c - 1] * mr[c] + mi[c - 1] * mi[c]; b += mr[c - 1] * mi[c] - mi[c - 1] * mr[c] }
        val slope = atan2(b, a)
        val pr = FloatArray(CARRIERS)
        val pi = FloatArray(CARRIERS)
        for (c in 0 until CARRIERS) { val w = -slope * c; val x = cos(w).toFloat(); val y = sin(w).toFloat(); pr[c] = mr[c] * x - mi[c] * y; pi[c] = mr[c] * y + mi[c] * x }
        val qr = FloatArray(CARRIERS)
        val qi = FloatArray(CARRIERS)
        for (c in 0 until CARRIERS) {
            var u = 0f; var v = 0f; var w = 0f
            for (d in -SMOOTH..SMOOTH) { val k = c + d; if (k !in 0 until CARRIERS) continue; val g = (SMOOTH + 1 - abs(d)).toFloat(); u += pr[k] * g; v += pi[k] * g; w += g }
            val t = slope * c; val x = cos(t).toFloat(); val y = sin(t).toFloat()
            u /= w; v /= w
            qr[c] = u * x - v * y; qi[c] = u * y + v * x
        }
        val out = FloatArray(BITS)
        var o = 0
        for (s in DATA) {
            val w = -turn * (s - 4)
            var x = cos(w).toFloat(); var y = sin(w).toFloat()
            fun at(c: Int, f: (Float, Float) -> Unit) {
                val r = sr[s][c] * qr[c] + si[s][c] * qi[c]
                val i = si[s][c] * qr[c] - sr[s][c] * qi[c]
                f(r * x - i * y, r * y + i * x)
            }
            // The phase common to the symbol, by the points it falls near.
            var er = 0.0; var ei = 0.0
            for (c in 0 until CARRIERS) at(c) { r, i ->
                val dr = if (r >= 0) 1f else -1f; val di = if (i >= 0) 1f else -1f
                er += r * dr + i * di; ei += i * dr - r * di
            }
            val fix = -atan2(ei, er)
            val nx = (x * cos(fix) - y * sin(fix)).toFloat(); y = (x * sin(fix) + y * cos(fix)).toFloat(); x = nx
            for (c in 0 until CARRIERS) at(c) { r, i -> out[o++] = r; out[o++] = i }
        }
        var mean = 0.0
        for (v in out) mean += abs(v)
        mean /= BITS
        if (mean <= 0) return null
        for (i in out.indices) out[i] = (out[i] / mean).toFloat() * if (scrambler[i]) -1f else 1f
        return out
    }

    /** Brings [offsetHz] to 0 and the rate to 15.36 MS/s, letting through the 10 MHz of the burst. Answers the length. */
    private fun resample(re: FloatArray, im: FloatArray, n: Int, rate: Double, offsetHz: Double, outRe: FloatArray, outIm: FloatArray): Int {
        val sr = re.copyOf(n)
        val si = im.copyOf(n)
        rotate(sr, si, n, -offsetHz / rate)
        val step = rate / RATE
        val m = min(BIG - N, floor((n - 1) / step).toInt())
        val cut = 2 * 5.6e6 / rate // pass band of the low-pass, as a share of the rate
        val half = 16
        val phases = 256
        val taps = Array(phases + 1) { p ->
            FloatArray(2 * half) { k ->
                val d = k - half + 1 - p.toDouble() / phases
                val s = if (abs(d) < 1e-9) cut else sin(PI * cut * d) / (PI * d)
                (s * (0.54 + 0.46 * cos(PI * d / half))).toFloat()
            }
        }
        for (i in 0 until m) {
            val t = i * step
            val c = floor(t).toInt()
            val h = taps[((t - c) * phases + 0.5).toInt()]
            var a = 0f
            var b = 0f
            for (k in h.indices) { val j = c + k - half + 1; if (j in 0 until n) { a += sr[j] * h[k]; b += si[j] * h[k] } }
            outRe[i] = a; outIm[i] = b
        }
        return m
    }

    /** Turns the samples by [cycles] per sample. */
    private fun rotate(re: FloatArray, im: FloatArray, n: Int, cycles: Double) {
        val c = cos(2 * PI * cycles); val s = sin(2 * PI * cycles)
        var x = 1.0; var y = 0.0
        for (i in 0 until n) {
            val r = re[i]; val q = im[i]
            re[i] = (r * x - q * y).toFloat(); im[i] = (r * y + q * x).toFloat()
            val t = x * c - y * s; y = x * s + y * c; x = t
        }
    }

    /** The carriers of the reference of root [root], lowest frequency first, the middle one left out. */
    private fun reference(root: Int): Pair<FloatArray, FloatArray> {
        val r = FloatArray(CARRIERS)
        val i = FloatArray(CARRIERS)
        for (c in 0 until CARRIERS) {
            val k = (if (c < CARRIERS / 2) c else c + 1).toLong()
            val a = -PI * ((root * k * (k + 1)) % 1202) / 601
            r[c] = cos(a).toFloat(); i[c] = sin(a).toFloat()
        }
        return r to i
    }

    /** One symbol of time samples of mean power 1 from its carriers. */
    private fun inverse(r: FloatArray, i: FloatArray, outRe: FloatArray, outIm: FloatArray) {
        outRe.fill(0f); outIm.fill(0f)
        val g = 1 / Math.sqrt(CARRIERS.toDouble()).toFloat()
        for (c in 0 until CARRIERS) { outRe[bin(c)] = r[c] * g; outIm[bin(c)] = -i[c] * g }
        small.forward(outRe, outIm)
        for (k in 0 until N) outIm[k] = -outIm[k]
    }

    private fun bin(c: Int) = if (c < CARRIERS / 2) N - CARRIERS / 2 + c else c - CARRIERS / 2 + 1

    companion object {
        const val RATE = 15.36e6
        private const val N = 1024
        private const val BIG = 16384
        private const val CP = 72
        private const val LONG = 80
        private const val SYMBOLS = 9
        private const val LENGTH = SYMBOLS * N + 7 * CP + 2 * LONG
        private const val CARRIERS = 600
        private const val BITS = 7200
        private val DATA = intArrayOf(1, 2, 4, 6, 7, 8)
        /** Samples of the guard kept before a symbol: a path that comes first still falls in it. */
        private const val EARLY = 16
        private const val SMOOTH = 4
        private const val SHIFT_BINS = 8 // 7.5 kHz
        private const val SHIFTS = 26 // 195 kHz: 30 ppm at 5.8 GHz
        /** Noise reaches 0.15 over a whole search. */
        private const val MIN_MATCH = 0.3

        /** Where the useful part of symbol [s] starts in the burst. */
        private fun startOf(s: Int) = LONG + s * (N + CP) + if (s == SYMBOLS - 1) LONG - CP else 0
    }
}

/** The pseudo-random sequence of LTE (3GPP TS 36.211, 7.2). */
object LteGold {
    fun sequence(init: Int, n: Int): BooleanArray {
        var a = 1
        var b = init
        fun next(): Boolean {
            val out = (a xor b) and 1
            a = (a ushr 1) or ((((a ushr 3) xor a) and 1) shl 30)
            b = (b ushr 1) or ((((b ushr 3) xor (b ushr 2) xor (b ushr 1) xor b) and 1) shl 30)
            return out == 1
        }
        repeat(1600) { next() }
        return BooleanArray(n) { next() }
    }
}

/**
 * The turbo code of LTE (3GPP TS 36.212, 5.1.3 and 5.1.4) for blocks of 1408 bits, those of a DroneID: undoes the rate
 * matching of version 0, decodes, and checks the CRC-24A at the end.
 */
object TurboK1408 {
    private const val K = 1408
    private const val D = K + 4
    private const val ROWS = 45 // of the interleaver, 32 columns wide
    private const val PAD = ROWS * 32 - D
    private const val ROUNDS = 8
    private val COLUMNS = intArrayOf(0, 16, 8, 24, 4, 20, 12, 28, 2, 18, 10, 26, 6, 22, 14, 30, 1, 17, 9, 25, 5, 21, 13, 29, 3, 19, 11, 27, 7, 23, 15, 31)
    private val interleaver = IntArray(K) { i -> ((43L * i + 88L * i * i) % K).toInt() }

    /** Which of the 3 × [D] coded bits (stream × D + index) each place of the circular buffer holds, −1 for none. */
    internal val buffer: IntArray = run {
        val size = ROWS * 32
        val w = IntArray(3 * size)
        for (k in 0 until size) {
            val plain = COLUMNS[k / ROWS] + 32 * (k % ROWS)
            val third = (plain + 1) % size
            w[k] = if (plain < PAD) -1 else plain - PAD
            w[size + 2 * k] = if (plain < PAD) -1 else D + plain - PAD
            w[size + 2 * k + 1] = if (third < PAD) -1 else 2 * D + third - PAD
        }
        w
    }
    internal const val START = 2 * ROWS

    /** The 173 bytes before the CRC from the soft bits received (positive for 0), or null. */
    fun decode(soft: FloatArray): ByteArray? {
        val d = FloatArray(3 * D)
        var at = START
        for (s in soft) {
            while (buffer[at] < 0) at = (at + 1) % buffer.size
            d[buffer[at]] += s
            at = (at + 1) % buffer.size
        }
        val sys = FloatArray(K + 3); val p1 = FloatArray(K + 3)
        val sys2 = FloatArray(K + 3); val p2 = FloatArray(K + 3)
        for (i in 0 until K) { sys[i] = d[i]; p1[i] = d[D + i]; p2[i] = d[2 * D + i]; sys2[i] = d[interleaver[i]] }
        // The three last steps of each coder, shuffled over the streams.
        sys[K] = d[K]; p1[K] = d[D + K]; sys[K + 1] = d[2 * D + K]
        p1[K + 1] = d[K + 1]; sys[K + 2] = d[D + K + 1]; p1[K + 2] = d[2 * D + K + 1]
        sys2[K] = d[K + 2]; p2[K] = d[D + K + 2]; sys2[K + 1] = d[2 * D + K + 2]
        p2[K + 1] = d[K + 3]; sys2[K + 2] = d[D + K + 3]; p2[K + 2] = d[2 * D + K + 3]
        val prior = FloatArray(K)
        val prior2 = FloatArray(K)
        val gained = FloatArray(K)
        val bytes = ByteArray(K / 8)
        repeat(ROUNDS) {
            half(sys, p1, prior, gained)
            for (i in 0 until K) prior2[i] = 0.75f * gained[interleaver[i]]
            half(sys2, p2, prior2, gained)
            for (i in 0 until K) prior[interleaver[i]] = 0.75f * gained[i]
            bytes.fill(0)
            for (i in 0 until K) {
                val j = interleaver[i]
                if (sys2[i] + prior2[i] + gained[i] < 0) bytes[j / 8] = (bytes[j / 8].toInt() or (0x80 ushr (j % 8))).toByte()
            }
            if (crc24a(bytes) == 0 && bytes.any { it.toInt() != 0 }) return bytes.copyOf(K / 8 - 3)
        }
        return null
    }

    /** One of the two decoders (max-log-MAP over the 8 states): what the parity tells about each bit beyond [sys] and [prior]. */
    private fun half(sys: FloatArray, par: FloatArray, prior: FloatArray, out: FloatArray) {
        val steps = K + 3
        val back = FloatArray(8 * (steps + 1)) { FAR }
        back[8 * steps] = 0f
        for (t in steps - 1 downTo 0) {
            val u = sys[t] + if (t < K) prior[t] else 0f
            val p = par[t]
            var top = FAR
            for (s in 0 until 8) {
                // A bit of 0 counts for its soft value, a bit of 1 against it.
                val zero = back[8 * (t + 1) + NEXT[2 * s]] + u + if (PARITY[2 * s]) -p else p
                val one = if (t < K || TAIL[s]) back[8 * (t + 1) + NEXT[2 * s + 1]] - u + (if (PARITY[2 * s + 1]) -p else p) else FAR
                val v = max(if (t < K || !TAIL[s]) zero else FAR, one)
                back[8 * t + s] = v
                if (v > top) top = v
            }
            for (s in 0 until 8) back[8 * t + s] -= top
        }
        var fore = FloatArray(8) { FAR }
        var next = FloatArray(8)
        fore[0] = 0f
        for (t in 0 until K) {
            val u = sys[t] + prior[t]
            val p = par[t]
            next.fill(FAR)
            var zero = FAR
            var one = FAR
            for (s in 0 until 8) {
                val a = fore[s] + if (PARITY[2 * s]) -p else p
                val b = fore[s] + if (PARITY[2 * s + 1]) -p else p
                zero = max(zero, a + back[8 * (t + 1) + NEXT[2 * s]])
                one = max(one, b + back[8 * (t + 1) + NEXT[2 * s + 1]])
                next[NEXT[2 * s]] = max(next[NEXT[2 * s]], a + u)
                next[NEXT[2 * s + 1]] = max(next[NEXT[2 * s + 1]], b - u)
            }
            out[t] = (zero - one) / 2
            var top = FAR
            for (v in next) top = max(top, v)
            for (s in 0 until 8) next[s] -= top
            val swap = fore; fore = next; next = swap
        }
    }

    fun crc24a(b: ByteArray): Int {
        var c = 0
        for (x in b) {
            c = c xor ((x.toInt() and 0xFF) shl 16)
            repeat(8) { c = if (c and 0x800000 != 0) (c shl 1) xor 0x1864CFB else c shl 1 }
        }
        return c and 0xFFFFFF
    }

    private const val FAR = -1e9f
    /** The coder, 1 + D² + D³ fed back and 1 + D + D³ sent: the state holds its last three bits, the newest first. */
    private val NEXT = IntArray(16)
    private val PARITY = BooleanArray(16)
    /** The bit that brings each state towards 0, at the end of the block. */
    private val TAIL = BooleanArray(8)

    init {
        for (s in 0 until 8) {
            val s1 = s shr 2; val s2 = (s shr 1) and 1; val s3 = s and 1
            TAIL[s] = s2 xor s3 == 1
            for (u in 0..1) {
                val a = u xor s2 xor s3
                NEXT[2 * s + u] = (a shl 2) or (s1 shl 1) or s2
                PARITY[2 * s + u] = a xor s1 xor s3 == 1
            }
        }
    }
}
