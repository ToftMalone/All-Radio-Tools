package com.allnetworktools.data.sdr

import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * GSM-R, the railway's GSM (921–925 MHz in Europe), from 3GPP TS 45.002 / 45.003 / 44.018 (after OnAir's reading of
 * them). Only the downlink broadcast is read: the frequency correction burst (FCCH), the synchronisation burst (SCH:
 * BSIC and frame number) and the BCCH's System Information (the cell's identity, location area and neighbours).
 * Nothing addressed to a train or a phone is read.
 */
object Gsmr {
    const val SYMBOL_RATE = 1625000.0 / 6.0
    const val SPS = 4
    const val STREAM_RATE = SYMBOL_RATE * SPS
    const val BURST = 148
    const val FRAME_SAMPLES = 5000

    val SYNC = intArrayOf(1, 0, 1, 1, 1, 0, 0, 1, 0, 1, 1, 0, 0, 0, 1, 0, 0, 0, 0, 0, 0, 1, 0, 0, 0, 0, 0, 0, 1, 1, 1, 1,
        0, 0, 1, 0, 1, 1, 0, 1, 0, 1, 0, 0, 0, 1, 0, 1, 0, 1, 1, 1, 0, 1, 1, 0, 0, 0, 0, 1, 1, 0, 1, 1)
    val TSC = arrayOf(
        intArrayOf(0, 0, 1, 0, 0, 1, 0, 1, 1, 1, 0, 0, 0, 0, 1, 0, 0, 0, 1, 0, 0, 1, 0, 1, 1, 1),
        intArrayOf(0, 0, 1, 0, 1, 1, 0, 1, 1, 1, 0, 1, 1, 1, 1, 0, 0, 0, 1, 0, 0, 1, 0, 1, 1, 1),
        intArrayOf(0, 1, 0, 0, 0, 0, 1, 1, 1, 0, 1, 1, 1, 0, 1, 0, 0, 1, 0, 0, 0, 0, 1, 1, 1, 0),
        intArrayOf(0, 1, 0, 0, 0, 1, 1, 1, 1, 0, 1, 1, 0, 1, 0, 0, 0, 1, 0, 0, 0, 1, 1, 1, 1, 0),
        intArrayOf(0, 0, 0, 1, 1, 0, 1, 0, 1, 1, 1, 0, 0, 1, 0, 0, 0, 0, 0, 1, 1, 0, 1, 0, 1, 1),
        intArrayOf(0, 1, 0, 0, 1, 1, 1, 0, 1, 0, 1, 1, 0, 0, 0, 0, 0, 1, 0, 0, 1, 1, 1, 0, 1, 0),
        intArrayOf(1, 0, 1, 0, 0, 1, 1, 1, 1, 1, 0, 1, 1, 0, 0, 0, 1, 0, 1, 0, 0, 1, 1, 1, 1, 1),
        intArrayOf(1, 1, 1, 0, 1, 1, 1, 1, 0, 0, 0, 1, 0, 0, 1, 0, 1, 1, 1, 0, 1, 1, 1, 1, 0, 0),
    )

    /** The dummy burst (45.002 5.2.6): what a BCCH carrier sends in its unused slots. */
    val DUMMY = intArrayOf(0, 0, 0, 1, 1, 1, 1, 1, 0, 1, 1, 0, 1, 1, 1, 0, 1, 1, 0, 0, 0, 0, 0, 1, 0, 1, 0, 0, 1, 0, 0, 1, 1,
        1, 0, 0, 0, 0, 0, 1, 0, 0, 1, 0, 0, 0, 1, 0, 0, 0, 0, 0, 0, 0, 1, 1, 1, 1, 1, 0, 0,
        0, 1, 1, 1, 0, 0, 0, 1, 0, 1, 1, 1, 0, 0, 0, 1, 0, 1, 1, 1, 0, 0, 0, 1, 0, 1,
        0, 1, 1, 1, 0, 1, 0, 0, 1, 0, 1, 0, 0, 0, 1, 1, 0, 0, 1, 1, 0, 0, 1, 1, 1, 0, 0, 1, 1, 1,
        1, 0, 1, 0, 0, 1, 1, 1, 1, 1, 0, 0, 0, 1, 0, 0, 1, 0, 1, 1, 1, 1, 1, 0, 1, 0, 1, 0, 0, 0, 0)

    // ---- channel coding

    private fun crcRem(d: IntArray, n: Int, poly: Long, w: Int): Long {
        val mask = (1L shl w) - 1; val top = 1L shl (w - 1)
        var r = 0L
        for (i in 0 until n) { val fb = ((r and top) != 0L) != (d[i] != 0); r = (r shl 1) and mask; if (fb) r = r xor poly }
        return r
    }
    private const val FIRE = 0x0004820009L
    private const val SCH_POLY = 0x175L
    private fun parity(rem: Long, w: Int) = IntArray(w) { (((rem shr (w - 1 - it)) and 1L).toInt()) xor 1 }

    private fun convOut(s: Int, u: Int): Pair<Int, Int> { val a = (s shr 2) and 1; val b = (s shr 3) and 1; return (u xor a xor b) to (u xor (s and 1) xor a xor b) }

    fun convEncode(u: IntArray): IntArray {
        val c = IntArray(u.size * 2); var s = 0
        for ((k, b) in u.withIndex()) { val (c0, c1) = convOut(s, b); c[2 * k] = c0; c[2 * k + 1] = c1; s = ((s shl 1) or b) and 15 }
        return c
    }

    /** Soft Viterbi, llr positive = bit 0, the encoder ending in state 0. */
    fun convDecode(llr: FloatArray, nu: Int): IntArray {
        val neg = -1e30f
        var pm = FloatArray(16) { if (it == 0) 0f else neg }
        val from = ByteArray(nu * 16)
        for (k in 0 until nu) {
            val nx = FloatArray(16) { neg }
            val l0 = llr[2 * k]; val l1 = llr[2 * k + 1]
            for (s in 0 until 16) {
                if (pm[s] <= neg) continue
                for (u in 0..1) {
                    val (c0, c1) = convOut(s, u)
                    val m = pm[s] + (if (c0 != 0) -l0 else l0) * 0.5f + (if (c1 != 0) -l1 else l1) * 0.5f
                    val ns = ((s shl 1) or u) and 15
                    if (m > nx[ns]) { nx[ns] = m; from[k * 16 + ns] = (s shr 3).toByte() }
                }
            }
            pm = nx
        }
        val u = IntArray(nu); var s = 0
        for (k in nu - 1 downTo 0) { u[k] = s and 1; s = (s shr 1) or (from[k * 16 + s].toInt() shl 3) }
        return u
    }

    /** A 23-byte layer 2 frame to its 456 coded bits (octets sent least significant bit first). */
    fun xcchEncode(msg: ByteArray): IntArray {
        val u = IntArray(228)
        for (i in 0 until 184) u[i] = (msg[i shr 3].toInt() shr (i and 7)) and 1
        parity(crcRem(u, 184, FIRE, 40), 40).copyInto(u, 184)
        return convEncode(u)
    }

    /** 45.003 4.1.4: coded bit k to burst k mod 4, position 2((49k) mod 57) + ((k mod 8) div 4). */
    fun interleavePos(k: Int) = 2 * ((49 * k) % 57) + ((k % 8) / 4)

    fun xcchDecode(llr456: FloatArray): ByteArray? {
        val u = convDecode(llr456, 228)
        for (i in 224 until 228) if (u[i] != 0) return null
        val p = parity(crcRem(u, 184, FIRE, 40), 40)
        for (i in 0 until 40) if (p[i] != u[184 + i]) return null
        val m = ByteArray(23)
        for (i in 0 until 184) if (u[i] != 0) m[i shr 3] = (m[i shr 3].toInt() or (1 shl (i and 7))).toByte()
        return m
    }

    fun frameFromSch(t1: Int, t2: Int, t3: Int): Long = 51L * ((((t3 - t2) % 26) + 26) % 26) + t3 + 51L * 26 * t1

    fun schEncode(bsic: Int, fn: Long): IntArray {
        val t1 = (fn / (26 * 51)).toInt(); val t2 = (fn % 26).toInt(); val t3 = (fn % 51).toInt(); val t3p = (t3 - 1) / 10
        val sb = intArrayOf((bsic shl 2) or (t1 shr 9), (t1 shr 1) and 255, ((t1 and 1) shl 7) or (t2 shl 2) or (t3p shr 1), t3p and 1)
        val d = IntArray(39)
        for (i in 0 until 25) d[i] = (sb[i shr 3] shr (i and 7)) and 1
        parity(crcRem(d, 25, SCH_POLY, 10), 10).copyInto(d, 25)
        return convEncode(d)
    }

    /** BSIC and frame number, or null. */
    fun schDecode(llr78: FloatArray): Pair<Int, Long>? {
        val u = convDecode(llr78, 39)
        for (i in 35 until 39) if (u[i] != 0) return null
        val p = parity(crcRem(u, 25, SCH_POLY, 10), 10)
        for (i in 0 until 10) if (p[i] != u[25 + i]) return null
        val sb = IntArray(4)
        for (i in 0 until 25) if (u[i] != 0) sb[i shr 3] = sb[i shr 3] or (1 shl (i and 7))
        val t1 = ((sb[0] and 3) shl 9) or (sb[1] shl 1) or (sb[2] shr 7); val t2 = (sb[2] shr 2) and 31; val t3p = ((sb[2] and 3) shl 1) or (sb[3] and 1)
        if (t3p > 4 || t2 > 25) return null
        return (sb[0] shr 2) to frameFromSch(t1, t2, 10 * t3p + 1)
    }

    // ---- bursts

    fun normalBurst(d114: IntArray, tsc: Int, stealing: Int = 1): IntArray =
        IntArray(3) + d114.copyOfRange(0, 57) + intArrayOf(stealing) + TSC[tsc and 7] + intArrayOf(stealing) + d114.copyOfRange(57, 114) + IntArray(3)
    fun syncBurst(c78: IntArray): IntArray = IntArray(3) + c78.copyOfRange(0, 39) + SYNC + c78.copyOfRange(39, 78) + IntArray(3)
    fun fcchBurst(): IntArray = IntArray(BURST)

    /** erfc, Abramowitz and Stegun 7.1.26 (error under 1.5e-7). */
    private fun erfc(x: Double): Double {
        val z = abs(x); val t = 1 / (1 + 0.3275911 * z)
        val y = t * (0.254829592 + t * (-0.284496736 + t * (1.421413741 + t * (-1.453152027 + t * 1.061405429)))) * kotlin.math.exp(-z * z)
        return if (x >= 0) y else 2 - y
    }

    private val Q: DoubleArray by lazy {
        val sigma = sqrt(ln(2.0)) / (2 * PI * 0.3)
        val per = 256; val half = 4
        val q = DoubleArray(2 * half * per + 1)
        fun phi(x: Double) = 0.5 * erfc(-x / sqrt(2.0))
        var acc = 0.0; var prev = 0.0
        for (i in q.indices) {
            val t = i.toDouble() / per - half
            val g = phi((t + 0.5) / sigma) - phi((t - 0.5) / sigma)
            if (i > 0) acc += 0.5 * (g + prev) / per
            prev = g; q[i] = acc
        }
        for (i in q.indices) q[i] /= acc
        q
    }
    private fun qPulse(t: Double): Double {
        if (t <= -4) return 0.0
        if (t >= 4) return 1.0
        val p = (t + 4) * 256; val i = p.toInt(); val f = p - i
        return Q[i] + f * (Q[i + 1] - Q[i])
    }

    /** GMSK (BT 0.3) of one burst at [sps] samples a symbol, from 2 symbols before it, with ramps: a test signal. */
    fun gmskBurst(bits: IntArray, sps: Int): Pair<FloatArray, FloatArray> {
        val nb = bits.size
        val alpha = DoubleArray(nb); var prev = 0
        for (i in 0 until nb) { alpha[i] = 1.0 - 2.0 * (bits[i] xor prev); prev = bits[i] }
        val cum = DoubleArray(nb + 1); for (i in 0 until nb) cum[i + 1] = cum[i] + alpha[i]
        val total = (nb + 4) * sps
        val re = FloatArray(total); val im = FloatArray(total)
        for (n in 0 until total) {
            val t = (n - 2.0 * sps) / sps
            val lo = maxOf(0, floor(t - 4.5).toInt()); val hi = minOf(nb - 1, kotlin.math.ceil(t + 3.5).toInt())
            var ph = cum[minOf(nb, lo)]
            for (i in lo..hi) ph += alpha[i] * qPulse(t - (i + 0.5))
            ph *= PI / 2
            val ramp = 2.0 * sps; val nn = n - 2.0 * sps
            var w = 1.0
            if (nn < 0) w = 0.5 * (1 - cos(PI * (nn + ramp) / ramp)) else if (nn >= nb * sps.toDouble()) w = 0.5 * (1 + cos(PI * (nn - nb * sps) / ramp))
            if (nn < -ramp || nn >= nb * sps + ramp) w = 0.0
            re[n] = (w * cos(ph)).toFloat(); im[n] = (w * sin(ph)).toFloat()
        }
        return re to im
    }

    // ---- reception (stream at 4 samples a symbol)

    class Fcch(val center: Double, val freqErrHz: Double, val coherence: Float)

    /** The frequency correction bursts: a quarter turn per symbol held for 142 symbols. */
    fun findFcch(xr: FloatArray, xi: FloatArray, n: Int): List<Fcch> {
        val w = 128 * SPS
        if (n < w * 3) return emptyList()
        val w0 = PI / 2
        val dr = FloatArray(n); val di = FloatArray(n); val da = FloatArray(n)
        for (i in SPS until n) {
            dr[i] = xr[i] * xr[i - SPS] + xi[i] * xi[i - SPS]; di[i] = xi[i] * xr[i - SPS] - xr[i] * xi[i - SPS]
            da[i] = hypot(dr[i], di[i])
        }
        // a window far weaker than the stream on average is not this carrier (a neighbour's tone leaking through the filter)
        var mean = 0.0
        for (i in SPS until n) mean += da[i]
        val minA = 0.3 * mean / (n - SPS) * w
        val hits = ArrayList<Fcch>()
        var sr = 0.0; var si = 0.0; var a = 0.0
        fun refill(i0: Int) { sr = 0.0; si = 0.0; a = 0.0; for (i in 1..w) { sr += dr[i0 + i]; si += di[i0 + i]; a += da[i0 + i] } }
        refill(0)
        var runStart = -1; var runLast = -1; var peak = 0.0
        val coh = ArrayList<Float>()
        fun flush() {
            if (runStart >= 0 && runLast - runStart >= 60 && peak > 0.6) {
                var lo = -1; var hi = -1
                for (k in coh.indices) if (coh[k] >= 0.85 * peak) { if (lo < 0) lo = k; hi = k }
                if (lo >= 0) {
                    val center = runStart + (lo + hi) / 2 + w / 2.0
                    var ar = 0.0; var ai = 0.0
                    for (i in (center.toInt() - 200) until (center.toInt() + 200)) if (i in SPS until n) { ar += dr[i]; ai += di[i] }
                    val err = Math.IEEEremainder(atan2(ai, ar) - w0, 2 * PI) * STREAM_RATE / (2 * PI * SPS)
                    // the tone itself must be there at full strength, not the edge of a burst after a gap
                    var pw = 0.0; for (i in (center.toInt() - 200) until (center.toInt() + 200)) if (i in SPS until n) pw += da[i]
                    if (pw / 400 >= 0.25 * mean / (n - SPS)) hits += Fcch(center, err, peak.toFloat())
                }
            }
            runStart = -1; runLast = -1; peak = 0.0; coh.clear()
        }
        var i0 = 0
        while (i0 + w + 1 <= n - 1) {
            if (i0 > 0) { sr += dr[i0 + w] - dr[i0]; si += di[i0 + w] - di[i0]; a += da[i0 + w] - da[i0] }
            if (i0 % 4096 == 0) refill(i0)
            val c = if (a > 1e-12) hypot(sr, si) / a else 0.0
            val dw = Math.IEEEremainder(atan2(si, sr) - w0, 2 * PI)
            if (c > 0.55 && abs(dw) < 1.5 && a > minA) {
                if (runStart < 0) runStart = i0
                runLast = i0
                if (c > peak) peak = c
                coh += c.toFloat()
            } else if (runStart >= 0) flush()
            i0++
        }
        flush()
        val m = ArrayList<Fcch>()
        for (h in hits) { if (m.isNotEmpty() && h.center - m.last().center < 4 * SPS * 100) { if (h.coherence > m.last().coherence) m[m.size - 1] = h } else m += h }
        return m
    }

    class BurstRx(val ok: Boolean, val pos: Double, val snrDb: Float, val llr: FloatArray)

    private const val L = 5

    /** The burst of a known training sequence near [predicted]: least-squares channel, max-log BCJR soft output. */
    fun demodBurst(xr: FloatArray, xi: FloatArray, n: Int, predicted: Double, searchSyms: Int, train: IntArray, trainPos: Int): BurstRx {
        val none = BurstRx(false, 0.0, -99f, FloatArray(BURST))
        val tl = train.size
        val rows = tl - (L - 1)
        val s = FloatArray(tl) { if (train[it] != 0) -1f else 1f }
        val ata = Array(L) { DoubleArray(L) }
        for (m in L - 1 until tl) for (i in 0 until L) for (j in 0 until L) ata[i][j] += s[m - i].toDouble() * s[m - j]
        val inv = invert(ata) ?: return none
        val p = Array(L) { i -> FloatArray(rows) { m -> var v = 0.0; for (j in 0 until L) v += inv[i][j] * s[m + L - 1 - j]; v.toFloat() } }
        // derotated sample k of a burst at position q: multiplied by (−j)^k
        fun dr(q: Long, k: Int): Float { val i = (q + k.toLong() * SPS).toInt(); return when (k and 3) { 0 -> xr[i]; 1 -> xi[i]; 2 -> -xr[i]; else -> -xi[i] } }
        fun di(q: Long, k: Int): Float { val i = (q + k.toLong() * SPS).toInt(); return when (k and 3) { 0 -> xi[i]; 1 -> -xr[i]; 2 -> -xi[i]; else -> xr[i] } }
        val r = searchSyms.toLong() * SPS; val p0 = predicted.roundToLong()
        var bestE = -1.0; var bestP = 0L
        val last = (BURST - 1).toLong() * SPS
        for (q in p0 - r..p0 + r) {
            if (q < 0 || q + last >= n) continue
            var e = 0.0
            for (i in 0 until L) {
                var hr = 0f; var hi = 0f
                for (m in 0 until rows) { val k = trainPos + L - 1 + m; hr += p[i][m] * dr(q, k); hi += p[i][m] * di(q, k) }
                e += hr * hr + hi * hi
            }
            if (e > bestE) { bestE = e; bestP = q }
        }
        if (bestE < 0) return none
        val q = bestP
        val hR = FloatArray(L); val hI = FloatArray(L)
        for (i in 0 until L) for (m in 0 until rows) { val k = trainPos + L - 1 + m; hR[i] += p[i][m] * dr(q, k); hI[i] += p[i][m] * di(q, k) }
        var resid = 0.0
        for (m in 0 until rows) {
            val k = trainPos + L - 1 + m
            var pr = 0f; var pi = 0f
            for (l in 0 until L) { pr += hR[l] * s[m + L - 1 - l]; pi += hI[l] * s[m + L - 1 - l] }
            val er = dr(q, k) - pr; val ei = di(q, k) - pi
            resid += er * er + ei * ei
        }
        var hp = 0.0
        for (l in 0 until L) hp += hR[l] * hR[l] + hI[l] * hI[l]
        val nv = maxOf(resid / rows, hp * 1e-4)
        val snr = (10 * log10(hp / nv)).toFloat()
        // max-log BCJR over 16 states (the last four bits); three known zero tail bits at each end
        val nS = BURST
        val yr = FloatArray(nS) { dr(q, it) }; val yi = FloatArray(nS) { di(q, it) }
        val predR = FloatArray(32); val predI = FloatArray(32)
        for (st in 0 until 16) for (u in 0..1) {
            var vr = hR[0] * (if (u != 0) -1f else 1f); var vi = hI[0] * (if (u != 0) -1f else 1f)
            for (l in 1 until L) { val sg = if ((st shr (l - 1)) and 1 != 0) -1f else 1f; vr += hR[l] * sg; vi += hI[l] * sg }
            predR[st * 2 + u] = vr; predI[st * 2 + u] = vi
        }
        val inf = 1e30f
        val alpha = FloatArray((nS + 1) * 16) { -inf }; val beta = FloatArray((nS + 1) * 16) { -inf }; val gam = FloatArray(nS * 32)
        val inv2 = (1.0 / nv).toFloat()
        for (k in 0 until nS) {
            val forced = k < 3 || k >= nS - 3
            for (j in 0 until 32) {
                val u = j and 1
                gam[k * 32 + j] = if (forced && u == 1) -inf else { val er = yr[k] - predR[j]; val ei = yi[k] - predI[j]; -(er * er + ei * ei) * inv2 }
            }
        }
        alpha[0] = 0f
        for (k in 0 until nS) for (st in 0 until 16) {
            val a = alpha[k * 16 + st]; if (a <= -inf) continue
            for (u in 0..1) { val g = gam[k * 32 + st * 2 + u]; if (g <= -inf) continue; val ns = ((st shl 1) or u) and 15; val idx = (k + 1) * 16 + ns; if (a + g > alpha[idx]) alpha[idx] = a + g }
        }
        for (st in 0 until 16) beta[nS * 16 + st] = 0f
        for (k in nS - 1 downTo 0) for (st in 0 until 16) {
            var best = -inf
            for (u in 0..1) { val g = gam[k * 32 + st * 2 + u]; if (g <= -inf) continue; val b = beta[(k + 1) * 16 + (((st shl 1) or u) and 15)]; if (b <= -inf) continue; if (g + b > best) best = g + b }
            beta[k * 16 + st] = best
        }
        val llr = FloatArray(nS)
        for (k in 0 until nS) {
            var m0 = -inf; var m1 = -inf
            for (st in 0 until 16) {
                val a = alpha[k * 16 + st]; if (a <= -inf) continue
                for (u in 0..1) {
                    val g = gam[k * 32 + st * 2 + u]; val b = beta[(k + 1) * 16 + (((st shl 1) or u) and 15)]
                    if (g <= -inf || b <= -inf) continue
                    val v = a + g + b
                    if (u == 0) { if (v > m0) m0 = v } else if (v > m1) m1 = v
                }
            }
            llr[k] = (if (m0 <= -inf) -20f else if (m1 <= -inf) 20f else m0 - m1).coerceIn(-20f, 20f)
        }
        return BurstRx(snr > 1.5f, q.toDouble(), snr, llr)
    }

    private fun invert(m: Array<DoubleArray>): Array<DoubleArray>? {
        val a = Array(L) { i -> DoubleArray(2 * L) { j -> if (j < L) m[i][j] else if (j - L == i) 1.0 else 0.0 } }
        for (c in 0 until L) {
            var p = c
            for (r in c + 1 until L) if (abs(a[r][c]) > abs(a[p][c])) p = r
            if (abs(a[p][c]) < 1e-9) return null
            val t = a[p]; a[p] = a[c]; a[c] = t
            val dv = a[c][c]
            for (j in 0 until 2 * L) a[c][j] /= dv
            for (r in 0 until L) if (r != c) { val f = a[r][c]; if (f != 0.0) for (j in 0 until 2 * L) a[r][j] -= f * a[c][j] }
        }
        return Array(L) { i -> DoubleArray(L) { j -> a[i][L + j] } }
    }

    // ---- System Information (44.018 9.1.31–9.1.36)

    data class Lai(val mcc: Int, val mnc: Int, val mncDigits: Int, val lac: Int)

    data class Si(val type: Int, val lai: Lai? = null, val cellId: Int? = null, val arfcns: List<Int>? = null, val cellBarred: Boolean? = null)

    const val SI1 = 0x19
    const val SI2 = 0x1A
    const val SI2BIS = 0x02
    const val SI2TER = 0x03
    const val SI3 = 0x1B
    const val SI4 = 0x1C

    private fun getLai(m: ByteArray, at: Int): Lai? {
        val b = { i: Int -> m[at + i].toInt() and 0xFF }
        val m1 = b(0) and 15; val m2 = b(0) shr 4; val m3 = b(1) and 15; val n3 = b(1) shr 4; val n1 = b(2) and 15; val n2 = b(2) shr 4
        if (m1 > 9 || m2 > 9 || m3 > 9 || n1 > 9 || n2 > 9 || (n3 > 9 && n3 != 15)) return null
        val mcc = m1 * 100 + m2 * 10 + m3
        return if (n3 == 15) Lai(mcc, n1 * 10 + n2, 2, (b(3) shl 8) or b(4)) else Lai(mcc, n1 * 100 + n2 * 10 + n3, 3, (b(3) shl 8) or b(4))
    }

    private fun smod(n: Int, m: Int) = ((n - 1) % m + m) % m + 1
    private fun lvl(k: Int): Int { var l = 0; var t = k; while (t > 1) { l++; t = t shr 1 }; return l }

    /** The range formula of 44.018 Annex J: the k-th value of the W tree. */
    fun rangeValue(w: IntArray, k: Int, rootBits: Int): Int {
        var res = w[k]; var child = k
        while (child != 1) {
            val lv = lvl(child); val j = child - (1 shl lv); val up = 1 shl (lv - 1)
            val parent = up + (j % up); val left = j / up == 0
            val m = (1 shl (rootBits - lvl(parent))) - 1; val half = (m + 1) / 2
            res = smod(w[parent] + (if (left) -half else 0) + res, m)
            child = parent
        }
        return res
    }

    /** A 16-octet frequency list: the bit map 0, the range 1024/512/256/128 formats and the variable bit map. */
    fun decodeFreqList(cd: ByteArray, at: Int): List<Int>? {
        val c = { i: Int -> cd[at + i].toInt() and 0xFF }
        val inSet = BooleanArray(1024)
        var pos = 0
        fun get(nb: Int): Int { var v = 0; repeat(nb) { v = (v shl 1) or ((c(pos shr 3) shr (7 - (pos and 7))) and 1); pos++ }; return v }
        val f = c(0)
        if (f and 0xC0 == 0) {
            for (n in 1..124) if (c(15 - ((n - 1) shr 3)) and (1 shl ((n - 1) and 7)) != 0) inSet[n] = true
        } else {
            val (root, nW) = when {
                f and 0xC8 == 0x80 -> 10 to 16
                f and 0xCE == 0x88 -> 9 to 17
                f and 0xCE == 0x8A -> 8 to 21
                f and 0xCE == 0x8C -> 7 to 28
                f and 0xCE == 0x8E -> 0 to 0
                else -> return null
            }
            if (root == 10) {
                pos = 6
                if (f and 0x04 != 0) inSet[0] = true
                val w = IntArray(nW + 1); for (k in 1..nW) w[k] = get(root - lvl(k))
                for (k in 1..nW) if (w[k] != 0) inSet[(if (k == 1) w[1] else rangeValue(w, k, root)) % 1024] = true
            } else if (root == 0) {
                pos = 7
                val orig = get(10); inSet[orig] = true
                var i = 1; while (pos < 128) { if (get(1) == 1) inSet[(orig + i) % 1024] = true; i++ }
            } else {
                pos = 7
                val orig = get(10); inSet[orig] = true
                val w = IntArray(nW + 1); for (k in 1..nW) w[k] = get(root - lvl(k))
                for (k in 1..nW) if (w[k] != 0) inSet[(orig + (if (k == 1) w[1] else rangeValue(w, k, root))) % 1024] = true
            }
        }
        return (0 until 1024).filter { inSet[it] }
    }

    fun parse(m: ByteArray): Si? {
        if ((m[0].toInt() and 3) != 1 || m[1].toInt() != 0x06) return null
        val type = m[2].toInt() and 0xFF
        val barred = { at: Int -> (m[at].toInt() and 2) != 0 }
        return when (type) {
            SI1 -> Si(type, arfcns = decodeFreqList(m, 3), cellBarred = barred(19))
            SI2, SI2BIS -> Si(type, arfcns = decodeFreqList(m, 3))
            SI2TER -> { val cd = m.copyOfRange(3, 19); cd[0] = (cd[0].toInt() and 0x70.inv()).toByte(); Si(type, arfcns = decodeFreqList(cd, 0)) }
            SI3 -> Si(type, lai = getLai(m, 5) ?: return null, cellId = ((m[3].toInt() and 0xFF) shl 8) or (m[4].toInt() and 0xFF), cellBarred = barred(16))
            SI4 -> Si(type, lai = getLai(m, 3) ?: return null, cellBarred = barred(10))
            0x07, 0x00, 0x1F, 0x18, 0x04, 0x44, 0x46, 0x4F -> Si(type)
            else -> null
        }
    }

    fun siName(t: Int) = when (t) {
        SI1 -> "SI1"; SI2 -> "SI2"; SI2BIS -> "SI2bis"; SI2TER -> "SI2ter"; 0x07 -> "SI2quater"; SI3 -> "SI3"; SI4 -> "SI4"; 0x00 -> "SI13"
        0x1F -> "SI7"; 0x18 -> "SI8"; 0x04 -> "SI9"; 0x44 -> "SI13alt"; 0x46 -> "SI21"; 0x4F -> "SI23"; else -> "?"
    }

    // ---- test frames

    private fun base(pseudoLen: Int, type: Int) = ByteArray(23) { 0x2B }.also { it[0] = ((pseudoLen shl 2) or 1).toByte(); it[1] = 0x06; it[2] = type.toByte() }
    private fun putLai(f: ByteArray, at: Int, l: Lai) {
        val m1 = l.mcc / 100 % 10; val m2 = l.mcc / 10 % 10; val m3 = l.mcc % 10
        val n1 = l.mnc / 10 % 10; val n2 = l.mnc % 10
        f[at] = ((m2 shl 4) or m1).toByte(); f[at + 1] = ((0xF shl 4) or m3).toByte(); f[at + 2] = ((n2 shl 4) or n1).toByte()
        f[at + 3] = (l.lac shr 8).toByte(); f[at + 4] = l.lac.toByte()
    }
    fun encodeSi3(cellId: Int, lai: Lai): ByteArray = base(18, SI3).also { f ->
        f[3] = (cellId shr 8).toByte(); f[4] = cellId.toByte(); putLai(f, 5, lai)
        f[10] = 0x48; f[11] = 1; f[12] = 10; f[13] = 0x2B; f[14] = 0x85.toByte(); f[15] = 0x4C; f[16] = 0xE4.toByte(); f[17] = 0; f[18] = 0
    }
    /** SI2 with neighbours as the bit map (ARFCN 1–124) or, for the railway band, the variable bit map from the lowest. */
    fun encodeSi2(neighbours: List<Int>): ByteArray = base(22, SI2).also { f ->
        val t = neighbours.sorted()
        for (i in 0 until 16) f[3 + i] = 0
        if (t.all { it in 1..124 }) for (n in t) f[3 + 15 - ((n - 1) shr 3)] = (f[3 + 15 - ((n - 1) shr 3)].toInt() or (1 shl ((n - 1) and 7))).toByte()
        else {
            f[3] = 0x8E.toByte()
            val orig = t.first()
            var pos = 7
            fun put(v: Int, nb: Int) { for (b in nb - 1 downTo 0) { if ((v shr b) and 1 != 0) f[3 + (pos shr 3)] = (f[3 + (pos shr 3)].toInt() or (0x80 shr (pos and 7))).toByte(); pos++ } }
            put(orig, 10)
            for (i in 1 until 111) put(if (t.contains((orig + i) % 1024)) 1 else 0, 1)
        }
        f[19] = 0xFF.toByte(); f[20] = 0xE4.toByte(); f[21] = 0; f[22] = 0
    }

    // ---- channels

    fun arfcnHz(n: Int): Double = when (n) {
        in 0..124 -> (935.0 + 0.2 * n) * 1e6
        in 955..1023 -> (935.0 + 0.2 * (n - 1024)) * 1e6
        else -> 0.0
    }
    fun hzToArfcn(hz: Double): Int {
        val k = ((hz / 1e6 - 935.0) / 0.2).roundToInt()
        return if (k >= 0) k else 1024 + k
    }
    fun operatorName(mcc: Int, mnc: Int): String? = when (mcc to mnc) {
        262 to 10 -> "DB Netz"; 208 to 14 -> "SNCF Réseau"; 228 to 6 -> "SBB"; 232 to 91 -> "ÖBB"; 234 to 12 -> "Network Rail"; 222 to 30 -> "RFI"
        else -> null
    }
}

/** A GSM-R cell as one capture showed it. */
data class GsmrCell(
    val hz: Double,
    val arfcn: Int,
    val bsic: Int,
    val levelDb: Double,
    val snrDb: Double,
    val lai: Gsmr.Lai? = null,
    val cellId: Int? = null,
    val neighbours: List<Int> = emptyList(),
    val barred: Boolean? = null,
    val si: Set<String> = emptySet(),
)

/**
 * The receiver: 4.333 MS/s (16 samples a symbol) over the whole railway band. Every capture of 0.6 s is looked at on
 * its own thread: the carriers from its spectrum, then each one brought to 4 samples a symbol, its FCCH found (the
 * carrier error from it), the SCH read, and the BCCH blocks of the 51-frame multiframe decoded.
 */
class GsmrReceiver(private val centerHz: Long, private val onCells: (List<GsmrCell>) -> Unit, private val background: Boolean = true) {
    private val cap = ByteArray(CAPTURE * 2)
    private var fill = 0
    private val busy = AtomicBoolean(false)
    private val lp = kaiserLowPass(TAPS, 125_000.0 / SAMPLE_RATE)

    fun feed(buf: ByteArray, len: Int) {
        var o = 0
        while (o < len) {
            if (busy.get()) return
            val k = minOf(len - o, cap.size - fill)
            System.arraycopy(buf, o, cap, fill, k)
            fill += k; o += k
            if (fill == cap.size) {
                fill = 0
                busy.set(true)
                val copy = cap.copyOf()
                if (background) Thread({ try { onCells(process(copy)) } finally { busy.set(false) } }, "gsmr").start()
                else try { onCells(process(copy)) } finally { busy.set(false) }
            }
        }
    }

    /** One capture of 8-bit I/Q. */
    fun process(b: ByteArray): List<GsmrCell> {
        val out = ArrayList<GsmrCell>()
        for ((off, level) in carriers(b)) {
            val cell = decodeCarrier(b, off, level) ?: continue
            out += cell
        }
        return out
    }

    /** Carriers 200 kHz wide, 7 dB over the floor, strongest first (at most 8). */
    private fun carriers(b: ByteArray): List<Pair<Double, Double>> {
        val nfft = 512
        val fft = Fft(nfft)
        val win = FloatArray(nfft) { (0.5 - 0.5 * cos(2 * PI * it / nfft)).toFloat() }
        val p = DoubleArray(nfft)
        val segs = minOf(300, b.size / 2 / nfft)
        val step = (b.size / 2 - nfft) / segs
        val re = FloatArray(nfft); val im = FloatArray(nfft)
        for (s in 0 until segs) {
            val at = s * step
            for (k in 0 until nfft) { re[k] = b[2 * (at + k)] * win[k]; im[k] = b[2 * (at + k) + 1] * win[k] }
            fft.forward(re, im)
            for (k in 0 until nfft) { val j = (k + nfft / 2) % nfft; p[k] += (re[j] * re[j] + im[j] * im[j]).toDouble() }
        }
        val bin = SAMPLE_RATE.toDouble() / nfft
        val half = maxOf(1, (100e3 / bin).roundToInt())
        val w = DoubleArray(nfft)
        for (i in 0 until nfft) { var s = 0.0; for (k in -half..half) { val j = i + k; if (j in 0 until nfft) s += p[j] }; w[i] = s }
        val floorW = maxOf(1e-30, w.sorted()[nfft / 4])
        val edge = maxOf(half + 1, (nfft * 0.04).toInt())
        val cand = ArrayList<Pair<Double, Double>>()
        for (i in edge until nfft - edge) {
            val v = w[i]
            if (v < floorW * 5) continue
            var top = true
            for (k in -half..half) if (k != 0 && (w[i + k] > v || (k < 0 && w[i + k] == v))) { top = false; break }
            if (!top) continue
            val off = (i - nfft / 2.0) * bin
            if (abs(off) < 60_000) continue   // the DC spike
            cand += off to 10 * log10(v / floorW)
        }
        return cand.sortedByDescending { it.second }.take(8)
    }

    /** The capture mixed down by [off] Hz, filtered and every 4th sample kept: 1.0833 MS/s, 4 samples a symbol. */
    private fun channelize(b: ByteArray, off: Double): Pair<FloatArray, FloatArray> {
        val n = b.size / 2
        val m = (n - TAPS) / 4
        val xr = FloatArray(m); val xi = FloatArray(m)
        val w = -2 * PI * off / SAMPLE_RATE
        // the mixer as a rotating phasor, renormalised now and then
        val cr = FloatArray(n); val ci = FloatArray(n)
        var pr = 1.0; var pi = 0.0
        val sr = cos(w); val si = sin(w)
        for (i in 0 until n) {
            val a = b[2 * i].toFloat(); val c = b[2 * i + 1].toFloat()
            cr[i] = (a * pr - c * pi).toFloat(); ci[i] = (a * pi + c * pr).toFloat()
            val t = pr * sr - pi * si; pi = pr * si + pi * sr; pr = t
            if (i and 1023 == 0) { val g = 1 / hypot(pr, pi); pr *= g; pi *= g }
        }
        for (k in 0 until m) {
            var ar = 0f; var ai = 0f; val at = 4 * k
            for (t in 0 until TAPS) { ar += cr[at + t] * lp[t]; ai += ci[at + t] * lp[t] }
            xr[k] = ar; xi[k] = ai
        }
        return xr to xi
    }

    private fun shift(xr: FloatArray, xi: FloatArray, hz: Double) {
        val w = -2 * PI * hz / Gsmr.STREAM_RATE
        for (i in xr.indices) { val c = cos(w * i).toFloat(); val s = sin(w * i).toFloat(); val a = xr[i]; xr[i] = a * c - xi[i] * s; xi[i] = a * s + xi[i] * c }
    }

    /** The carrier error from the FCCH hits: the median of the most coherent ones (a modulated burst can pass for a weak one). */
    private fun carrierError(h: List<Gsmr.Fcch>): Double {
        val top = h.maxOf { it.coherence }
        val v = h.filter { it.coherence >= 0.9f * top }.map { it.freqErrHz }.sorted()
        return v[v.size / 2]
    }

    private fun decodeCarrier(b: ByteArray, off: Double, level: Double): GsmrCell? {
        val (xr, xi) = channelize(b, off)
        var h = Gsmr.findFcch(xr, xi, xr.size)
        if (h.isEmpty()) return null
        val err = carrierError(h)
        shift(xr, xi, err)
        h = Gsmr.findFcch(xr, xi, xr.size)
        if (h.isEmpty()) return null
        val err2 = carrierError(h)
        if (abs(err2) > 150) shift(xr, xi, err2)
        val trueOff = off + err + (if (abs(err2) > 150) err2 else 0.0)
        var bsic = -1; var fn = 0L; var schPos = 0.0; var snr = -99f
        for (f in h.sortedByDescending { it.coherence }) {
            val start = f.center - 74.0 * Gsmr.SPS
            val r = Gsmr.demodBurst(xr, xi, xr.size, start + Gsmr.FRAME_SAMPLES, 12, Gsmr.SYNC, 42)
            if (!r.ok) continue
            val l78 = FloatArray(78) { if (it < 39) r.llr[3 + it] else r.llr[106 + it - 39] }
            val (bs, n) = Gsmr.schDecode(l78) ?: continue
            bsic = bs; fn = n; schPos = r.pos; snr = r.snrDb
            break
        }
        if (bsic < 0) return null
        val hz = centerHz + trueOff
        var cell = GsmrCell(hz, Gsmr.hzToArfcn(hz), bsic, level, snr.toDouble())
        val tsc = bsic and 7
        var drift = 0.0
        val fnFirst = fn - floor(schPos / Gsmr.FRAME_SAMPLES).toLong() - 1
        val fnLast = fn + floor((xr.size - schPos) / Gsmr.FRAME_SAMPLES).toLong() + 1
        for (f0 in fnFirst..fnLast) {
            if (((f0 % 51) + 51) % 51 != 2L) continue
            val first = schPos + (f0 - fn) * Gsmr.FRAME_SAMPLES
            if (first < -200 || first + 3.0 * Gsmr.FRAME_SAMPLES + 700 > xr.size) continue
            val l456 = FloatArray(456)
            val bursts = Array(4) { FloatArray(114) }
            for (k in 0 until 4) {
                val pred = first + k * Gsmr.FRAME_SAMPLES + drift
                val r = Gsmr.demodBurst(xr, xi, xr.size, pred, if (k == 0) 10 else 6, Gsmr.TSC[tsc], 61)
                if (!r.ok) continue
                drift = r.pos - (first + k * Gsmr.FRAME_SAMPLES)
                for (i in 0 until 57) { bursts[k][i] = r.llr[3 + i]; bursts[k][57 + i] = r.llr[88 + i] }
            }
            for (k in 0 until 456) l456[k] = bursts[k % 4][Gsmr.interleavePos(k)]
            val m = Gsmr.xcchDecode(l456) ?: continue
            val si = Gsmr.parse(m) ?: continue
            cell = cell.copy(
                si = cell.si + Gsmr.siName(si.type),
                lai = si.lai ?: cell.lai, cellId = si.cellId ?: cell.cellId, barred = si.cellBarred ?: cell.barred,
                neighbours = if (si.type == Gsmr.SI2 || si.type == Gsmr.SI2BIS || si.type == Gsmr.SI2TER) (cell.neighbours + (si.arfcns ?: emptyList())).distinct().sorted() else cell.neighbours,
            )
        }
        return cell
    }

    companion object {
        /** 16 samples a GSM symbol: the channel stream is every 4th sample. */
        const val SAMPLE_RATE = 4_333_333
        const val CENTER_HZ = 923_000_000L
        const val CAPTURE = 2_600_000
        private const val TAPS = 48
    }
}
