package com.allnetworktools.data.sdr

import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.roundToInt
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
    const val BURST = 148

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

    /** The coder's two bits for bit [u] after the four in [s] (the latest lowest), the first one the heavier: 1 + D³ + D⁴, 1 + D + D³ + D⁴. */
    private fun convOut(s: Int, u: Int): Int { val a = u xor (s shr 2) xor (s shr 3); return ((a and 1) shl 1) or ((a xor s) and 1) }

    fun convEncode(u: IntArray): IntArray {
        val c = IntArray(u.size * 2); var s = 0
        for ((k, b) in u.withIndex()) { val o = convOut(s, b); c[2 * k] = o shr 1; c[2 * k + 1] = o and 1; s = ((s shl 1) or b) and 15 }
        return c
    }

    /** Soft Viterbi, llr positive = bit 0, the encoder ending in state 0. */
    fun convDecode(llr: FloatArray, nu: Int): IntArray {
        var pm = FloatArray(16) { if (it == 0) 0f else -1e30f }; var nx = FloatArray(16)
        val from = ByteArray(nu * 16)
        for (k in 0 until nu) {
            val l0 = llr[2 * k]; val l1 = llr[2 * k + 1]
            for (ns in 0 until 16) {
                // The state before had an oldest bit of 0 or of 1, which turns both coded bits over.
                val o = convOut(ns shr 1, ns and 1)
                val m = (if (o and 2 != 0) -l0 else l0) + (if (o and 1 != 0) -l1 else l1)
                val x = pm[ns shr 1] + m; val y = pm[(ns shr 1) or 8] - m
                if (x >= y) nx[ns] = x else { nx[ns] = y; from[k * 16 + ns] = 1 }
            }
            val t = pm; pm = nx; nx = t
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

    // ---- reception: one sample a symbol, each turned back a quarter more than the one before (what GMSK turns by on a zero)

    /** Symbols over which the channel is spread: the pulse, the receiver's filter and echoes up to some 10 µs late. */
    const val L = 5

    /** The known [bits] of a burst, from its bit [at] on, and the channel they give by least squares. */
    class Training(bits: IntArray, private val at: Int) {
        private val s = FloatArray(bits.size) { if (bits[it] != 0) -1f else 1f }
        private val rows = s.size - (L - 1)
        /** What each sample counts for in each of the channel's taps. */
        private val p: Array<FloatArray>

        init {
            val ata = Array(L) { DoubleArray(L) }
            for (m in L - 1 until s.size) for (i in 0 until L) for (j in 0 until L) ata[i][j] += s[m - i].toDouble() * s[m - j]
            val inv = invert(ata)
            p = Array(L) { i -> FloatArray(rows) { m -> var v = 0.0; for (j in 0 until L) v += inv[i][j] * s[m + L - 1 - j]; v.toFloat() } }
        }

        /** The channel of the burst [yr]/[yi] into [hr]/[hi]. */
        fun channel(yr: FloatArray, yi: FloatArray, hr: FloatArray, hi: FloatArray) {
            for (l in 0 until L) {
                var a = 0f; var b = 0f; val w = p[l]
                for (m in 0 until rows) { val k = at + L - 1 + m; a += w[m] * yr[k]; b += w[m] * yi[k] }
                hr[l] = a; hi[l] = b
            }
        }

        /**
         * The channel to read a burst with, into [hr]/[hi], and the noise left in a sample: the cell's own channel [ar]/[ai],
         * known from many bursts, turned and scaled to this one, or the burst's when it explains the known bits much better
         * (the channel has changed since).
         */
        fun fit(yr: FloatArray, yi: FloatArray, ar: FloatArray, ai: FloatArray, hr: FloatArray, hi: FloatArray): Float {
            var c = 0f; var d = 0f; var e = 1e-20f
            for (m in 0 until rows) {
                val k = at + L - 1 + m
                var x = 0f; var y = 0f
                for (l in 0 until L) { val b = s[m + L - 1 - l]; x += ar[l] * b; y += ai[l] * b }
                c += yr[k] * x + yi[k] * y; d += yi[k] * x - yr[k] * y; e += x * x + y * y
            }
            c /= e; d /= e
            channel(yr, yi, hr, hi)
            val own = left(yr, yi, hr, hi) / (rows - L)
            val br = FloatArray(L) { ar[it] * c - ai[it] * d }; val bi = FloatArray(L) { ar[it] * d + ai[it] * c }
            val shared = left(yr, yi, br, bi) / (rows - 1)
            if (own < 0.6f * shared) return own
            br.copyInto(hr); bi.copyInto(hi)
            return shared
        }

        private fun left(yr: FloatArray, yi: FloatArray, hr: FloatArray, hi: FloatArray): Float {
            var e = 1e-20f
            for (m in 0 until rows) {
                val k = at + L - 1 + m
                var x = yr[k]; var y = yi[k]
                for (l in 0 until L) { val b = s[m + L - 1 - l]; x -= hr[l] * b; y -= hi[l] * b }
                e += x * x + y * y
            }
            return e
        }
    }

    /** Max-log equaliser over the 16 states of the last four bits. */
    class Equaliser {
        private val before = FloatArray((BURST + 1) * 16); private val after = FloatArray(16); private val next = FloatArray(16)
        private val step = FloatArray(BURST * 32)
        private val pr = FloatArray(32); private val pi = FloatArray(32)

        /** The soft bits of the burst [yr]/[yi] (positive for a 0) into [out], through the channel [hr]/[hi] with [noise] in a sample; its three tail bits at each end are known. */
        fun read(yr: FloatArray, yi: FloatArray, hr: FloatArray, hi: FloatArray, noise: Float, out: FloatArray) {
            for (j in 0 until 32) {
                var x = 0f; var y = 0f
                for (l in 0 until L) if ((j shr l) and 1 != 0) { x -= hr[l]; y -= hi[l] } else { x += hr[l]; y += hi[l] }
                pr[j] = x; pi[j] = y
            }
            val w = -1 / noise
            before.fill(NEVER, 0, 16); before[0] = 0f
            for (k in 0 until BURST) {
                val tail = k < 3 || k >= BURST - 3
                for (j in 0 until 32) { val x = yr[k] - pr[j]; val y = yi[k] - pi[j]; step[32 * k + j] = if (tail && j and 1 != 0) NEVER else (x * x + y * y) * w }
                // State n is reached from the one without its last bit, its oldest bit 0 or 1.
                for (n in 0 until 16) before[16 * k + 16 + n] = maxOf(before[16 * k + (n shr 1)] + step[32 * k + n], before[16 * k + (n shr 1) + 8] + step[32 * k + n + 16])
            }
            after.fill(0f)
            for (k in BURST - 1 downTo 0) {
                var m0 = 2 * NEVER * BURST; var m1 = m0
                next.fill(m0)
                for (j in 0 until 32) {
                    val b = step[32 * k + j] + after[j and 15]
                    if (b > next[j shr 1]) next[j shr 1] = b
                    val v = before[16 * k + (j shr 1)] + b
                    if (j and 1 == 0) { if (v > m0) m0 = v } else if (v > m1) m1 = v
                }
                next.copyInto(after)
                out[k] = (m0 - m1).coerceIn(-30f, 30f)
            }
        }

        private companion object { const val NEVER = -1e30f }
    }

    private fun invert(m: Array<DoubleArray>): Array<DoubleArray> {
        val a = Array(L) { i -> DoubleArray(2 * L) { j -> if (j < L) m[i][j] else if (j - L == i) 1.0 else 0.0 } }
        for (c in 0 until L) {
            var p = c
            for (r in c + 1 until L) if (abs(a[r][c]) > abs(a[p][c])) p = r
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
 * The receiver: 4.333 MS/s (16 samples a symbol) over the whole railway band, looked at in captures of 0.6 s on a thread
 * of their own. A beacon shows far under the noise by its rhythm: its frequency bursts are 0.55 ms of pure tone, five in
 * every 51 frames at known places, so the spectrogram of each channel is added up at those places. The bursts wanted are
 * then taken out one by one, on the carrier their tones give. The synchronisation bursts differ only by the frame number:
 * they are read as one, and their common channel serves to read the System Information. The network repeats each of its
 * blocks every 1.9 s: what one capture is too weak for is added up with the next ones.
 */
class GsmrReceiver(private val centerHz: Long, private val onCells: (List<GsmrCell>) -> Unit, private val background: Boolean = true) {
    private val cap by lazy(LazyThreadSafetyMode.NONE) { ByteArray(2 * CAPTURE) }
    private var fill = 0
    private val busy = AtomicBoolean(false)

    fun feed(buf: ByteArray, len: Int) {
        var o = 0
        while (o < len) {
            // What comes while a capture is worked out is let go.
            if (busy.get()) return
            val k = minOf(len - o, cap.size - fill)
            System.arraycopy(buf, o, cap, fill, k)
            fill += k; o += k
            if (fill == cap.size) {
                fill = 0
                busy.set(true)
                val work = Runnable { try { onCells(process(cap)) } finally { busy.set(false) } }
                if (background) Thread(work, "gsmr").start() else work.run()
            }
        }
    }

    /** One capture of 8-bit I/Q, [CAPTURE] samples at most: its cells, the loudest first. */
    fun process(b: ByteArray): List<GsmrCell> {
        iq = b; size = minOf(b.size / 2, CAPTURE)
        val windows = (size - NFFT) / HOP + 1
        if (size < 12 * FRAME) return emptyList()
        spectrogram(windows)
        val floor = quiet() / (NFFT * window.sumOf { (it * it).toDouble() } * ((windows - 1) / QUIET + 1))
        val found = channels.indices.mapNotNull { beacon(it, windows) }.sortedByDescending { it.strength }
        val heard = found.mapNotNull { read(it, floor) }.sortedByDescending { it.cell.levelDb }
        return heard.filterIndexed { i, h -> heard.take(i).none { h.ghostOf(it) } }.map { it.cell }
    }

    private var iq = ByteArray(0)
    /** Samples of the capture looked at. */
    private var size = 0
    /** The radio's own offset, taken off: its line at 0 Hz would raise the bins around it. */
    private var dcRe = 0f
    private var dcIm = 0f

    // ---- the beacons, from a spectrogram of the whole band

    private val fft = Fft(NFFT)
    private val re = FloatArray(NFFT); private val im = FloatArray(NFFT)
    /** Flat, its ends rounded off: a strong carrier then does not spill over the channels around it. */
    private val window = FloatArray(NFFT) { val e = minOf(it, NFFT - 1 - it) + 0.5; if (e < EDGE) (0.5 - 0.5 * cos(PI * e / EDGE)).toFloat() else 1f }
    /** The 200 kHz raster within the radio's band: Hz from its own frequency. */
    private val channels = (ceil((centerHz - HALF_BAND) / RASTER).toInt()..floor((centerHz + HALF_BAND) / RASTER).toInt()).map { it * RASTER - centerHz }
    /** The first of the [BINS] bins around each channel's tone. */
    private val lowest = IntArray(channels.size) { ((channels[it] + TONE) / BIN).roundToInt() - REACH }
    private val power by lazy(LazyThreadSafetyMode.NONE) { Array(channels.size) { FloatArray(((CAPTURE - NFFT) / HOP + 1) * BINS) } }
    /** The whole band's power, one window in [QUIET]. */
    private val spectrum = FloatArray(NFFT)

    private fun spectrogram(windows: Int) {
        val b = iq
        var r = 0L; var q = 0L
        for (i in 0 until size) { r += b[2 * i]; q += b[2 * i + 1] }
        dcRe = r.toFloat() / size; dcIm = q.toFloat() / size
        spectrum.fill(0f)
        for (t in 0 until windows) {
            var at = 2 * t * HOP
            for (i in 0 until NFFT) { re[i] = (b[at] - dcRe) * window[i]; im[i] = (b[at + 1] - dcIm) * window[i]; at += 2 }
            fft.forward(re, im)
            for (c in channels.indices) {
                val p = power[c]; val o = t * BINS; val low = lowest[c]
                for (k in 0 until BINS) { val j = (low + k) and (NFFT - 1); p[o + k] = re[j] * re[j] + im[j] * im[j] }
            }
            if (t % QUIET == 0) for (j in 0 until NFFT) spectrum[j] += re[j] * re[j] + im[j] * im[j]
        }
    }

    /** What a channel without a carrier holds of [spectrum]: the quietest quarter of the band. */
    private fun quiet(): Double {
        val sum = DoubleArray(NFFT + 1)
        for (i in 0 until NFFT) sum[i + 1] = sum[i] + spectrum[(i + NFFT / 2) and (NFFT - 1)]
        val half = (RASTER / 2 / BIN).roundToInt()
        val w = DoubleArray(NFFT) { sum[minOf(NFFT, it + half + 1)] - sum[maxOf(0, it - half)] }
        w.sort()
        return maxOf(w[NFFT / 4], 1e-9)
    }

    /**
     * A beacon as its tones show it: its channel and its carrier (Hz from the radio's frequency), the sample in the middle of
     * the first burst of frame [MID], and the frame (0 to 50) that opens its 51-frame multiframe.
     */
    private class Beacon(val raster: Double, val off: Double, val middle: Double, val zero: Int, val strength: Float)

    private val usual = FloatArray(BINS)
    private val tones = FloatArray(((CAPTURE - NFFT) / HOP + 1) * PAIRS)
    private val folded = FloatArray(51 * PAIRS)
    private val count = IntArray(51)
    private val sum = FloatArray(PAIRS)
    /**
     * What [n] tones must add up to, when the bins of noise average 1: it happens to noise once in 10⁹ times (a gamma law, by
     * Wilson and Hilferty's approximation), and a capture offers some million places.
     */
    private val enough = FloatArray(CAPTURE / FRAME) { n -> if (n < 2) Float.MAX_VALUE else { val a = 1 - 1 / (18.0 * n) + RARE / (3 * sqrt(2.0 * n)); (n * a * a * a).toFloat() } }

    /** The beacon of channel [c], if there is one: the place in the frame, the carrier and the multiframe where its tones add up to most. */
    private fun beacon(c: Int, windows: Int): Beacon? {
        val p = power[c]
        usual.fill(1e-20f)
        for (t in 0 until windows) { val o = t * BINS; for (k in 0 until BINS) usual[k] += p[o + k] }
        for (k in 0 until BINS) usual[k] = windows / usual[k]
        // A tone falls in two bins. Each one against its own average, so that a steady line is nothing, and against the whole
        // window's when it is louder than usual, so that another burst is nothing; one of them alone never makes a beacon.
        for (t in 0 until windows) {
            val o = t * BINS; var s = 0f
            for (k in 0 until BINS) { val v = p[o + k] * usual[k]; p[o + k] = v; s += v }
            val g = 0.5f / maxOf(1f, s / BINS); val q = t * PAIRS
            for (k in 0 until PAIRS) tones[q + k] = minOf(LOUDEST, (p[o + k] + p[o + k + 1]) * g)
        }
        var best = 1f; var phase = 0; var pair = 0; var zero = 0
        for (h in 0 until PHASES) {
            folded.fill(0f); count.fill(0)
            var f = 0
            while (true) {
                val t = (h * 0.5f + f * FRAME / HOP.toFloat()).roundToInt()
                if (t >= windows) break
                val o = t * PAIRS; val q = f % 51 * PAIRS
                for (k in 0 until PAIRS) folded[q + k] += tones[o + k]
                count[f % 51]++; f++
            }
            for (a in 0 until 51) {
                sum.fill(0f); var n = 0
                for (i in 0 until 5) { val j = (a + 10 * i) % 51; n += count[j]; val q = j * PAIRS; for (k in 0 until PAIRS) sum[k] += folded[q + k] }
                val least = enough[n]
                for (k in 0 until PAIRS) if (sum[k] > best * least) { best = sum[k] / least; phase = h; pair = k; zero = a }
            }
        }
        if (best == 1f) return null
        return Beacon(channels[c], (lowest[c] + pair + 0.5) * BIN - TONE, phase * 0.5 * HOP + NFFT / 2 + MID * FRAME, zero, best)
    }

    // ---- the bursts of a beacon

    private val filter = kaiserLowPass(TAPS, 110_000.0 / SAMPLE_RATE)
    private val fr = FloatArray(TAPS); private val fi = FloatArray(TAPS)
    private var turn = 0.0

    /** Brings the carrier [off] Hz from the radio's frequency under [take]. */
    private fun tune(off: Double) {
        val w = -2 * PI * off / SAMPLE_RATE
        for (i in 0 until TAPS) { fr[i] = (filter[i] * cos(w * i)).toFloat(); fi[i] = (filter[i] * sin(w * i)).toFloat() }
        turn = w - PI / 2 / SYMBOL
    }

    /** [n] samples of the channel, [step] of the radio's apart, from its sample [at]: each symbol turned back a quarter more than the one before. */
    private fun take(at: Double, step: Int, n: Int, xr: FloatArray, xi: FloatArray) {
        val b = iq
        val dc = cos(turn * step); val ds = sin(turn * step); var c = 1.0; var s = 0.0
        var o = 2 * (at.roundToInt() - TAPS / 2)
        for (k in 0 until n) {
            var x = 0f; var y = 0f; var j = o
            for (i in 0 until TAPS) { val u = b[j] - dcRe; val v = b[j + 1] - dcIm; x += u * fr[i] - v * fi[i]; y += u * fi[i] + v * fr[i]; j += 2 }
            xr[k] = (x * c - y * s).toFloat(); xi[k] = (x * s + y * c).toFloat()
            val t = c * dc - s * ds; s = c * ds + s * dc; c = t
            o += 2 * step
        }
    }

    /** Whether [half] symbols either side of sample [at] are in the capture, the filter's reach included. */
    private fun inside(at: Double, half: Int) = at - half * SYMBOL - TAPS > 0 && at + half * SYMBOL + TAPS < size

    private val tr = Array(MOST) { FloatArray(TONE_LOOK) }; private val ti = Array(MOST) { FloatArray(TONE_LOOK) }
    private val ur = FloatArray(TONE_LOOK); private val ui = FloatArray(TONE_LOOK)
    private val energy = DoubleArray(2 * SLACK + 1)

    /** The [n] tones taken in [tr]/[ti], [hz] off: the sum of their energies over a burst, at the best place, which goes to [place]. */
    private fun tone(n: Int, hz: Double): Double {
        energy.fill(0.0)
        val w = -2 * PI * hz / Gsmr.SYMBOL_RATE; val dc = cos(w); val ds = sin(w)
        for (i in 0 until n) {
            val xr = tr[i]; val xi = ti[i]
            var c = 1.0; var s = 0.0; var a = 0.0; var b = 0.0
            for (k in 0 until TONE_LOOK) {
                ur[k] = (xr[k] * c - xi[k] * s).toFloat(); ui[k] = (xr[k] * s + xi[k] * c).toFloat()
                a += ur[k]; b += ui[k]
                if (k >= Gsmr.BURST) { a -= ur[k - Gsmr.BURST]; b -= ui[k - Gsmr.BURST] }
                if (k >= Gsmr.BURST - 1) energy[k - Gsmr.BURST + 1] += a * a + b * b
                val t = c * dc - s * ds; s = c * ds + s * dc; c = t
            }
        }
        place = energy.indices.maxBy { energy[it] }
        return energy[place]
    }
    private var place = 0

    private val places = FloatArray(8 * SEARCH + 4 * (Gsmr.L - 1) + 1)
    private val pr = FloatArray(places.size + 4 * 63); private val pi = FloatArray(places.size + 4 * 63)
    private val yr = Array(MOST) { FloatArray(Gsmr.BURST) }; private val yi = Array(MOST) { FloatArray(Gsmr.BURST) }
    private val hr = Array(MOST) { FloatArray(Gsmr.L) }; private val hi = Array(MOST) { FloatArray(Gsmr.L) }
    /** The channel all the bursts of the cell share, and the one a burst is read with. */
    private val ar = FloatArray(Gsmr.L); private val ai = FloatArray(Gsmr.L)
    private val cr = FloatArray(Gsmr.L); private val ci = FloatArray(Gsmr.L)
    private val equaliser = Gsmr.Equaliser()
    private val bits = FloatArray(Gsmr.BURST)
    private val sch = Array(MOST) { FloatArray(78) }
    private val block = Array(4) { FloatArray(114) }
    private val soft = FloatArray(456)

    /** A cell, how far (Hz) it is from its channel, and the sample, long before the capture, in the middle of the first burst of its frame 0. */
    private class Heard(val cell: GsmrCell, val stray: Double, val origin: Double) {
        /**
         * A cell so strong that it clips shows again some 25 dB lower on other channels, readable too: same BSIC, same frames (its
         * carrier is off the raster, which puts it some 5 symbols out). Another cell of the same site can share both, but is
         * as far from its own channel: that is the radio's crystal.
         */
        fun ghostOf(o: Heard) = cell.bsic == o.cell.bsic && abs(origin - o.origin) < 8 * SYMBOL &&
            (abs(stray - o.stray) > 2000 || o.cell.levelDb - cell.levelDb > 15)
    }

    /** What the beacon [t] says in this capture, its level over the channel power [floor]. */
    private fun read(t: Beacon, floor: Double): Heard? {
        val frames = 0..size / FRAME
        fun t3(f: Int) = Math.floorMod(f - t.zero, 51)
        var off = t.off; var middle = t.middle
        // One crystal gives the radio's frequency and its samples: the frames are longer or shorter by what the carrier is off.
        var frame = FRAME * (1 - (off - t.raster) / centerHz)
        fun at(f: Int) = middle + (f - MID) * frame

        // The exact carrier and place of the tones, all of them together.
        tune(off)
        val f0 = frames.filter { t3(it) % 10 == 0 && t3(it) < 50 && inside(at(it), Gsmr.BURST / 2 + SLACK) }
        if (f0.isEmpty()) return null
        for ((i, f) in f0.withIndex()) take(at(f) - (Gsmr.BURST / 2 + SLACK) * SYMBOL, SYMBOL, TONE_LOOK, tr[i], ti[i])
        var h = 0; var top = 0.0; var late = 0
        val e = DoubleArray(33) { k -> tone(f0.size, (k - 16) * 250.0).also { if (it > top) { top = it; h = k; late = place } } }
        off += (h - 16) * 250.0
        if (h in 1..31) off += 125 * (e[h + 1] - e[h - 1]) / (2 * e[h] - e[h - 1] - e[h + 1] + 1e-30)
        middle += (late - SLACK) * SYMBOL
        frame = FRAME * (1 - (off - t.raster) / centerHz)

        // The synchronisation bursts, one frame later: their place by their training sequence, all together again.
        tune(off)
        val f1 = frames.filter { t3(it) % 10 == 1 && inside(at(it), Gsmr.BURST / 2 + SEARCH) }
        if (f1.size < 2) return null
        places.fill(0f)
        for (f in f1) {
            take(at(f) - (Gsmr.BURST / 2 - 42 + SEARCH) * SYMBOL, SYMBOL / 4, pr.size, pr, pi)
            for (d in places.indices) {
                var x = 0f; var y = 0f
                for (m in 0 until 64) if (Gsmr.SYNC[m] != 0) { x -= pr[d + 4 * m]; y -= pi[d + 4 * m] } else { x += pr[d + 4 * m]; y += pi[d + 4 * m] }
                places[d] += x * x + y * y
            }
        }
        var d = 0; var most = -1f
        for (k in 0..8 * SEARCH) { var v = 0f; for (l in 0 until Gsmr.L) v += places[k + 4 * l]; if (v > most) { most = v; d = k } }
        middle += (d - 4 * SEARCH) * SYMBOL / 4
        fun start(f: Int) = at(f) - Gsmr.BURST / 2 * SYMBOL

        // Their common channel, then each one's soft bits through it.
        for ((i, f) in f1.withIndex()) { take(start(f), SYMBOL, Gsmr.BURST, yr[i], yi[i]); Sync.channel(yr[i], yi[i], hr[i], hi[i]) }
        average(f1.size)
        var carrier = 0.0; var noise = 0.0
        for (i in f1.indices) {
            val nv = Sync.fit(yr[i], yi[i], ar, ai, cr, ci)
            for (l in 0 until Gsmr.L) carrier += cr[l] * cr[l] + ci[l] * ci[l]
            noise += nv
            equaliser.read(yr[i], yi[i], cr, ci, nv, bits)
            for (k in 0 until 39) { sch[i][k] = bits[3 + k]; sch[i][39 + k] = bits[106 + k] }
        }
        val (bsic, first) = jointSch(f1) ?: return null
        carrier /= f1.size; noise /= f1.size

        val hz = centerHz + off
        var cell = GsmrCell(hz, Gsmr.hzToArfcn(hz), bsic, 10 * log10(1 + carrier / PASSED / floor), 10 * log10(carrier / noise))
        // The BCCH: frames 2 to 5 of each multiframe.
        for (f in frames) {
            val fn = first + f - f1[0]
            if (Math.floorMod(fn, 51L) != 2L || !inside(at(f), Gsmr.BURST / 2) || !inside(at(f + 3), Gsmr.BURST / 2)) continue
            for (k in 0 until 4) {
                take(start(f + k), SYMBOL, Gsmr.BURST, yr[0], yi[0])
                equaliser.read(yr[0], yi[0], cr, ci, Normal[bsic and 7].fit(yr[0], yi[0], ar, ai, cr, ci), bits)
                for (i in 0 until 57) { block[k][i] = bits[3 + i]; block[k][57 + i] = bits[88 + i] }
            }
            for (k in 0 until 456) soft[k] = block[k % 4][Gsmr.interleavePos(k)]
            val si = Gsmr.parse(system(cell, fn) ?: continue) ?: continue
            cell = cell.copy(
                si = cell.si + Gsmr.siName(si.type),
                lai = si.lai ?: cell.lai, cellId = si.cellId ?: cell.cellId, barred = si.cellBarred ?: cell.barred,
                neighbours = if (si.type == Gsmr.SI2 || si.type == Gsmr.SI2BIS || si.type == Gsmr.SI2TER) (cell.neighbours + (si.arfcns ?: emptyList())).distinct().sorted() else cell.neighbours,
            )
        }
        return Heard(cell, off - t.raster, middle - (first - f1[0] + MID) * FRAME.toDouble())
    }

    /**
     * The channels of the first [n] bursts ([hr]/[hi]) added up into [ar]/[ai], each turned to the phase of the sum and
     * counted for as much as it agrees with it: a sender starts every burst on a phase of its own.
     */
    private fun average(n: Int) {
        val b = (0 until n).maxBy { i -> var e = 0f; for (l in 0 until Gsmr.L) e += hr[i][l] * hr[i][l] + hi[i][l] * hi[i][l]; e }
        hr[b].copyInto(ar); hi[b].copyInto(ai)
        repeat(6) {
            cr.fill(0f); ci.fill(0f); var e = 1e-20f
            for (i in 0 until n) {
                var c = 0f; var s = 0f
                for (l in 0 until Gsmr.L) { c += hr[i][l] * ar[l] + hi[i][l] * ai[l]; s += hi[i][l] * ar[l] - hr[i][l] * ai[l] }
                for (l in 0 until Gsmr.L) { cr[l] += hr[i][l] * c + hi[i][l] * s; ci[l] += hi[i][l] * c - hr[i][l] * s }
            }
            for (l in 0 until Gsmr.L) e += cr[l] * cr[l] + ci[l] * ci[l]
            e = 1 / sqrt(e)
            for (l in 0 until Gsmr.L) { ar[l] = cr[l] * e; ai[l] = ci[l] * e }
        }
    }

    private val joint = FloatArray(78)

    /**
     * BSIC and frame number (under 0 when the count starts again within the capture) of the first of the frames [f1], from their synchronisation bursts ([sch]) read as one. They differ
     * only by the frame number: its place in the 26-frame multiframe (T2) is tried, as is the one in the 51-frame multiframe
     * (T3) where the capture is too short to settle it, and the coded bits that each burst then has unlike the first are turned
     * over. The word must come back with the T2 and T3 supposed and explain nearly all of the sum.
     */
    private fun jointSch(f1: List<Int>): Pair<Int, Long>? {
        var best: Pair<Int, Long>? = null; var most = 0f
        for (t3 in 1..41 step 10) {
            if (f1.any { (t3 + it - f1[0]) % 51 % 10 != 1 }) continue
            for (t2 in 0 until 26) {
                val n0 = Gsmr.frameFromSch(0, t2, t3).toInt()
                // T1 goes up at the end of the superframe, by bits that are not known: the larger side is kept.
                val before = f1.count { n0 + it - f1[0] < SUPERFRAME }; val side = 2 * before >= f1.size
                joint.fill(0f); var a = -1; var used = 0
                for ((i, f) in f1.withIndex()) {
                    val n = n0 + f - f1[0]
                    if (n < SUPERFRAME != side) continue
                    if (a < 0) a = i
                    val w = word(n); val v = word(n0 + f1[a] - f1[0])
                    for (k in 0 until 78) joint[k] += if (w[k] == v[k]) sch[i][k] else -sch[i][k]
                    used++
                }
                if (used < 2) continue
                val (bsic, fn) = Gsmr.schDecode(joint) ?: continue
                if (((fn - n0 - f1[a] + f1[0]) % SUPERFRAME).toInt() != 0) continue
                val w = Gsmr.schEncode(bsic, fn); var agrees = 0f; var all = 1e-20f
                for (k in 0 until 78) { agrees += if (w[k] == 0) joint[k] else -joint[k]; all += abs(joint[k]) }
                if (agrees > 0.9f * all && agrees > most) { most = agrees; best = bsic to fn - (f1[a] - f1[0]) }
            }
        }
        return best
    }

    private fun word(n: Int) = Words[n % 26 * 5 + n % 51 / 10]

    /** The soft bits of a System Information block added up since frame [since]. */
    private class Sum(val since: Long) { val soft = FloatArray(456) }
    private val sums = object : LinkedHashMap<Long, Sum>() { override fun removeEldestEntry(eldest: Map.Entry<Long, Sum>) = size > 100 }

    /**
     * The System Information block of frame [fn] ([soft]), read alone or added up with the same one of the captures before.
     * Which one it is goes by the multiframe's number (45.002 6.3.1.3): types 3 and 4 come twice in 8. A sum is dropped once
     * read, and begun again after 30 s: what a cell says can change.
     */
    private fun system(cell: GsmrCell, fn: Long): ByteArray? {
        val tc = Math.floorMod(Math.floorDiv(fn, 51L), 8L)
        val key = (cell.arfcn * 64L + cell.bsic) * 8 + if (tc >= 6) tc - 4 else tc
        val s = sums[key]?.takeIf { fn - it.since in 1..LASTS } ?: Sum(fn).also { sums[key] = it }
        for (k in 0 until 456) s.soft[k] += soft[k]
        return (Gsmr.xcchDecode(soft) ?: if (s.since == fn) null else Gsmr.xcchDecode(s.soft))?.also { sums.remove(key) }
    }

    companion object {
        /** 16 samples a GSM symbol. */
        const val SAMPLE_RATE = 4_333_333
        const val CENTER_HZ = 923_000_000L
        const val CAPTURE = 2_600_000
        private const val SYMBOL = 16
        private const val FRAME = 1250 * SYMBOL
        private const val MID = CAPTURE / FRAME / 2
        private const val SUPERFRAME = 26 * 51
        private const val RASTER = 200_000.0
        /** Carriers as far as this from the radio's frequency are looked for: their 200 kHz still are in its band. */
        private const val HALF_BAND = 1_985_000.0

        // The spectrogram: a window is 128 symbols of the tone's 148. Side by side, the windows find as many cells as when they
        // overlap by half (22 of 40 at -11 dB either way), for half the work.
        private const val NFFT = 2048
        private const val HOP = 2048
        /** Samples rounded off at each end of a window. */
        private const val EDGE = 128
        private const val BIN = SAMPLE_RATE.toDouble() / NFFT
        /** Where a frequency burst's tone is, from its carrier. */
        private const val TONE = Gsmr.SYMBOL_RATE / 4
        /** Bins either side of the tone: 59 kHz, a crystal 64 ppm off at 923 MHz, 30 at 1.9 GHz. */
        private const val REACH = 28
        private const val BINS = 2 * REACH + 2
        private const val PAIRS = BINS - 1
        /** Places of the tones in a frame that are tried, half a window apart. */
        private const val PHASES = (2 * FRAME + HOP - 1) / HOP
        /** Standard deviations that the sum of a beacon's tones must be out by. */
        private const val RARE = 6.0
        /** What a tone counts for at most, in averages: enough for two, or for three among ten, to make a beacon, never for one. */
        private const val LOUDEST = 12f
        /** One window in so many serves to measure the floor. */
        private const val QUIET = 8

        /** Filter of a burst's channel. */
        private const val TAPS = 48
        /** The part of a carrier's power it lets through. */
        private const val PASSED = 0.94
        /** Frequency or synchronisation bursts in a capture, at most. */
        private const val MOST = 15
        /** Symbols looked at either side of where the tones, then the synchronisation bursts are supposed to be. */
        private const val SLACK = 96
        private const val SEARCH = 32
        private const val TONE_LOOK = Gsmr.BURST + 2 * SLACK
        /** 30 s, in frames. */
        private const val LASTS = 6500L

        private val Sync = Gsmr.Training(Gsmr.SYNC, 42)
        private val Normal = Array(8) { Gsmr.Training(Gsmr.TSC[it], 61) }
        /** The synchronisation burst's coded bits for each T2 and T3, all the rest 0. */
        private val Words = Array(26 * 5) { Gsmr.schEncode(0, Gsmr.frameFromSch(0, it / 5, it % 5 * 10 + 1)) }
    }
}
