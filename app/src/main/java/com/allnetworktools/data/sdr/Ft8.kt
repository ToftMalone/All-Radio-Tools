package com.allnetworktools.data.sdr

import java.math.BigInteger
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Complex FFT of any size made of the factors 2, 3 and 5 (FT8 needs 3840 points: two symbols at 12 kS/s).
 * Recursive decimation in time with one table of twiddles.
 */
class MixedFft(val n: Int) {
    private val factors: IntArray
    private val cosT = FloatArray(n) { cos(2 * PI * it / n).toFloat() }
    private val sinT = FloatArray(n) { -sin(2 * PI * it / n).toFloat() }
    private val outRe = FloatArray(n)
    private val outIm = FloatArray(n)
    private val tr = FloatArray(5)
    private val ti = FloatArray(5)

    init {
        val f = ArrayList<Int>()
        var m = n
        for (p in intArrayOf(4, 2, 3, 5)) while (m % p == 0 && (p != 4 || m % 4 == 0)) { if (p == 4) { f += 2; f += 2 } else f += p; m /= p }
        require(m == 1 && n > 1) { "FFT size must be made of 2, 3 and 5" }
        factors = f.toIntArray()
    }

    /** In place, forward (e^-j). */
    fun forward(re: FloatArray, im: FloatArray) {
        rec(re, im, 0, 1, n, 0, 0)
        outRe.copyInto(re); outIm.copyInto(im)
    }

    private fun rec(re: FloatArray, im: FloatArray, xo: Int, stride: Int, len: Int, oo: Int, fi: Int) {
        if (len == 1) { outRe[oo] = re[xo]; outIm[oo] = im[xo]; return }
        val p = factors[fi]
        val m = len / p
        for (q in 0 until p) rec(re, im, xo + q * stride, stride * p, m, oo + q * m, fi + 1)
        val step = n / len
        for (k in 0 until m) {
            for (q in 0 until p) {
                val a = outRe[oo + q * m + k]
                val b = outIm[oo + q * m + k]
                val w = (q * k * step) % n
                tr[q] = a * cosT[w] - b * sinT[w]
                ti[q] = a * sinT[w] + b * cosT[w]
            }
            for (s in 0 until p) {
                var sr = 0f
                var si = 0f
                for (q in 0 until p) {
                    val w = (q * s * m * step) % n
                    sr += tr[q] * cosT[w] - ti[q] * sinT[w]
                    si += tr[q] * sinT[w] + ti[q] * cosT[w]
                }
                outRe[oo + k + s * m] = sr
                outIm[oo + k + s * m] = si
            }
        }
    }
}

/**
 * The second look at an FT8 or JS8 candidate, after WSJT-X (ft8_downsample, sync8d, ft8b): the slot's spectrum taken
 * once, each candidate's 60 Hz cut out of it and brought to 200 S/s (32 samples a symbol), the Costas arrays sought
 * again to 5 ms and 0.5 Hz, then each symbol's eight tones correlated over exactly its 0.16 s (the waterfall's
 * window spans two symbols and its grid is 80 ms and 3.1 Hz). Soft bits four ways, as WSJT-X tries them: from one
 * symbol, from two and three symbols taken together coherently (the tones are continuous in phase), and one symbol
 * scaled by the larger tone.
 */
internal class Ft8Fine(re: FloatArray, im: FloatArray, n: Int, private val costas: IntArray, private val gray: IntArray) {
    /** The buffers of one slot's second look: the full-slot FFT alone is 180000 points, so they are kept between slots. */
    private class Work(val n1: Int) {
        val m = n1 / 60
        val fft = MixedFft(n1)
        val specR = FloatArray(n1)
        val specI = FloatArray(n1)
        val fftM = MixedFft(m)
        val cdR = FloatArray(m)
        val cdI = FloatArray(m)
        val csR = Array(8) { FloatArray(Ft8.NN) }
        val csI = Array(8) { FloatArray(Ft8.NN) }
    }

    private val work = POOL.getAndSet(null)?.takeIf { it.n1 == size(n) } ?: Work(size(n))
    private val n1 = work.n1
    private val m = work.m
    private val specR = work.specR
    private val specI = work.specI
    private val fftM = work.fftM
    private val cdR = work.cdR
    private val cdI = work.cdI
    private val tw = TW
    private val csR = work.csR
    private val csI = work.csI

    init {
        for (i in 0 until n) { specR[i] = re[i]; specI[i] = im[i] }
        specR.fill(0f, n, n1); specI.fill(0f, n, n1)
        work.fft.forward(specR, specI)
    }

    /** Hands the buffers back for the next slot; this look must not be used after. */
    fun release() { POOL.set(work) }

    class Result(val llrs: List<FloatArray>, val freqHz: Float, val startS: Float)

    /** The candidate with tone 0 near [f0] Hz and its first symbol near sample [start] (12 kS/s). */
    fun demod(f0: Float, start: Int): Result? {
        // The band from 1.5 tones below tone 0 to 1.5 above tone 7, tapered at its edges, tone 0 at 0 Hz.
        val df1 = Ft8.SAMPLE_RATE.toDouble() / n1
        val i0 = Math.round(f0 / df1).toInt()
        val lo = -Math.round(1.5 * Ft8.TONE_HZ / df1).toInt()
        val hi = Math.round(8.5 * Ft8.TONE_HZ / df1).toInt()
        val taper = minOf(100, (hi - lo) / 4)
        cdR.fill(0f); cdI.fill(0f)
        for (j in lo..hi) {
            val b = i0 + j
            if (b < 0 || b >= n1 / 2) continue
            val w = when {
                j - lo < taper -> 0.5f - 0.5f * cos(PI.toFloat() * (j - lo) / taper)
                hi - j < taper -> 0.5f - 0.5f * cos(PI.toFloat() * (hi - j) / taper)
                else -> 1f
            }
            val o = ((j % m) + m) % m
            // Inverse transform by conjugation: conj(FFT(conj(x))).
            cdR[o] = specR[b] * w; cdI[o] = -specI[b] * w
        }
        fftM.forward(cdR, cdI)
        for (k in 0 until m) cdI[k] = -cdI[k]
        // Fine sync: ±50 ms and ±2 Hz (the waterfall's grid is 80 ms and 3.1 Hz), first in 10 ms steps, then to 5 ms
        // and 0.5 Hz around the best.
        val s0 = start / 60
        var best = -1.0; var bs = s0; var bd = 0
        fun trySync(d: Int, s: Int) {
            var sync = 0.0
            for (arr in 0 until 3) for (k in 0 until 7) {
                val p = s + 32 * (36 * arr + k)
                if (p < 0 || p + 32 > m) continue
                sync += power(p, tw[d][costas[k]])
            }
            if (sync > best) { best = sync; bs = s; bd = d }
        }
        for (d in DF.indices) for (s in s0 - 10..s0 + 10 step 2) trySync(d, s)
        val cs = bs; val cd = bd
        for (d in maxOf(0, cd - 1)..minOf(DF.size - 1, cd + 1)) for (s in cs - 1..cs + 1) if (d != cd || s != cs) trySync(d, s)
        if (best <= 0) return null
        // The sync's quality: how many times their share of the eight tones' power the Costas tones carry. Noise
        // gives about 2 (the best of the trials), a signal that decodes 2.7 and more.
        var all = 0.0
        for (arr in 0 until 3) for (k in 0 until 7) {
            val p = bs + 32 * (36 * arr + k)
            if (p < 0 || p + 32 > m) continue
            for (tone in 0 until 8) all += power(p, tw[bd][tone])
        }
        if (all <= 0 || best * 8 / all < MIN_SYNC) return null
        // Every symbol's tones; the frequency offset taken out over the whole frame, so successive symbols cohere.
        val t = tw[bd]
        for (k in 0 until Ft8.NN) {
            val p = bs + 32 * k
            val a = -2 * PI * DF[bd] * p / RATE
            val rr = cos(a).toFloat(); val ri = sin(a).toFloat()
            for (tone in 0 until 8) {
                var ar = 0f; var ai = 0f
                if (p >= 0 && p + 32 <= m) {
                    val w = t[tone]
                    for (q in 0 until 32) {
                        val xr = cdR[p + q]; val xi = cdI[p + q]; val c = w[2 * q]; val sn = w[2 * q + 1]
                        ar += xr * c - xi * sn; ai += xr * sn + xi * c
                    }
                }
                csR[tone][k] = ar * rr - ai * ri; csI[tone][k] = ar * ri + ai * rr
            }
        }
        val a = FloatArray(174); val b = FloatArray(174); val c = FloatArray(174); val dd = FloatArray(174)
        for (nsym in 1..3) {
            val nt = 1 shl (3 * nsym)
            val s2 = FloatArray(nt)
            for (half in 0 until 2) {
                var k = 0
                while (k < 29) {
                    val ks = (if (half == 0) 7 else 43) + k
                    for (i in 0 until nt) {
                        var zr = 0f; var zi = 0f
                        for (j in 0 until nsym) {
                            val sym = ks + j
                            if (sym >= Ft8.NN) continue
                            val tone = gray[(i shr (3 * (nsym - 1 - j))) and 7]
                            zr += csR[tone][sym]; zi += csI[tone][sym]
                        }
                        s2[i] = sqrt(zr * zr + zi * zi)
                    }
                    for (ib in 0 until 3 * nsym) {
                        val pos = 3 * (29 * half + k) + ib
                        if (pos >= 87 * (half + 1)) break
                        var m1 = 0f; var m0 = 0f
                        val sh = 3 * nsym - 1 - ib
                        for (i in 0 until nt) { val v = s2[i]; if ((i shr sh) and 1 == 1) { if (v > m1) m1 = v } else if (v > m0) m0 = v }
                        val bm = m1 - m0
                        when (nsym) {
                            1 -> { a[pos] = bm; dd[pos] = if (maxOf(m1, m0) > 0f) bm / maxOf(m1, m0) else 0f }
                            2 -> b[pos] = bm
                            else -> c[pos] = bm
                        }
                    }
                    k += nsym
                }
            }
        }
        val out = listOf(a, b, c, dd).mapNotNull { normalise(it) }
        if (out.isEmpty()) return null
        return Result(out, f0 + DF[bd].toFloat(), bs / RATE.toFloat())
    }

    private fun power(p: Int, w: FloatArray): Double {
        var ar = 0f; var ai = 0f
        for (q in 0 until 32) {
            val xr = cdR[p + q]; val xi = cdI[p + q]; val c = w[2 * q]; val sn = w[2 * q + 1]
            ar += xr * c - xi * sn; ai += xr * sn + xi * c
        }
        return (ar * ar + ai * ai).toDouble()
    }

    /** To unit spread and WSJT-X's scale; null when there is nothing in it. */
    private fun normalise(x: FloatArray): FloatArray? {
        var s = 0.0; var s2 = 0.0
        for (v in x) { s += v; s2 += v.toDouble() * v }
        val variance = s2 / x.size - (s / x.size) * (s / x.size)
        if (variance <= 0) return null
        val k = (2.83 / sqrt(variance)).toFloat()
        return FloatArray(x.size) { x[it] * k }
    }

    companion object {
        const val RATE = 200
        private const val MIN_SYNC = 2.5
        private val DF = DoubleArray(9) { -2.0 + 0.5 * it }
        // Twiddles of the eight tones at each trial frequency offset, over one symbol.
        private val TW = Array(DF.size) { d -> Array(8) { t -> FloatArray(64) { k -> val a = -2 * PI * (t * Ft8.TONE_HZ + DF[d]) * (k / 2) / RATE; (if (k % 2 == 0) cos(a) else sin(a)).toFloat() } } }
        // One set of buffers kept between slots (FT8 and JS8 share it); a decode running alongside makes its own.
        private val POOL = java.util.concurrent.atomic.AtomicReference<Work?>(null)

        /** The FFT length: at least [n], a multiple of 60 whose 60th part has only the factors 2, 3 and 5. */
        fun size(n: Int): Int {
            var m = (n + 59) / 60
            while (true) {
                var x = m
                for (p in intArrayOf(2, 3, 5)) while (x % p == 0) x /= p
                if (x == 1) return m * 60
                m++
            }
        }
    }
}

/** One FT8 message heard: when (seconds from the nominal start), where (audio Hz above the dial) and how strong. */
data class Ft8Decode(val text: String, val freqHz: Float, val dtS: Float, val snrDb: Int)

/** Callsigns heard in full, so that the hashed forms of later messages can be shown by name. */
class CallHashes {
    private val calls = LinkedHashMap<Int, String>()

    @Synchronized fun save(call: String) {
        val h = Ft8.hash22(call) ?: return
        calls[h] = call
        if (calls.size > 2000) calls.remove(calls.keys.first())
    }

    /** [bits] 22, 12 or 10. */
    @Synchronized fun lookup(hash: Int, bits: Int): String? = calls.entries.firstOrNull { (it.key shr (22 - bits)) == hash }?.value
}

/**
 * FT8 (WSJT-X, K1JT and K9AN): 79 symbols of 8-FSK, 6.25 Hz apart, 0.16 s each, in 15-second slots. Three 7x7
 * Costas arrays for sync, 174 bits of LDPC (174, 91) carrying 77 bits of message and a 14-bit CRC. The receiving
 * side follows ft8_lib (Kārlis Goba, MIT): a waterfall with two steps per symbol and two bins per tone, sync scored
 * on the Costas tones against their neighbours, soft bits from the tone magnitudes, belief propagation.
 */
object Ft8 {
    val COSTAS = intArrayOf(3, 1, 4, 0, 6, 5, 2)
    val GRAY = intArrayOf(0, 1, 3, 2, 5, 6, 4, 7)
    const val NN = 79
    const val ND = 58
    const val TONE_HZ = 6.25f
    const val SYMBOL_S = 0.16f
    const val SAMPLE_RATE = 12_000
    const val SLOT_S = 15

    // ---- bits ----

    private fun bit(b: ByteArray, i: Int) = (b[i shr 3].toInt() shr (7 - (i and 7))) and 1
    private fun setBit(b: ByteArray, i: Int) { b[i shr 3] = (b[i shr 3].toInt() or (0x80 shr (i and 7))).toByte() }

    fun crc14(msg: ByteArray, numBits: Int): Int {
        var r = 0
        var byte = 0
        for (i in 0 until numBits) {
            if (i % 8 == 0) { r = r xor ((msg[byte].toInt() and 0xFF) shl 6); byte++ }
            r = if (r and 0x2000 != 0) (r shl 1) xor 0x2757 else r shl 1
        }
        return r and 0x3FFF
    }

    /** The 77-bit payload (10 bytes, MSB first) with its CRC: 91 bits in 12 bytes. */
    fun withCrc(payload: ByteArray): ByteArray {
        val a = ByteArray(12)
        payload.copyInto(a, 0, 0, 10)
        a[9] = (a[9].toInt() and 0xF8).toByte()
        val c = crc14(a, 82)
        a[9] = (a[9].toInt() or (c shr 11)).toByte()
        a[10] = (c shr 3).toByte()
        a[11] = (c shl 5).toByte()
        return a
    }

    /** 91 bits to the 174-bit codeword (22 bytes). */
    fun ldpcEncode(a91: ByteArray): ByteArray {
        val cw = ByteArray(22)
        a91.copyInto(cw, 0, 0, 12)
        for (i in 0 until 83) {
            var p = 0
            for (j in 0 until 12) p = p xor Integer.bitCount(a91[j].toInt() and 0xFF and Ft8Tables.GENERATOR[i * 12 + j])
            if (p and 1 == 1) setBit(cw, 91 + i)
        }
        return cw
    }

    /** The 79 tones (0…7) of a payload. */
    fun tones(payload: ByteArray): IntArray {
        val cw = ldpcEncode(withCrc(payload))
        val out = IntArray(NN)
        var b = 0
        for (t in 0 until NN) {
            out[t] = when (t) {
                in 0..6 -> COSTAS[t]
                in 36..42 -> COSTAS[t - 36]
                in 72..78 -> COSTAS[t - 72]
                else -> { val v = (bit(cw, b) shl 2) or (bit(cw, b + 1) shl 1) or bit(cw, b + 2); b += 3; GRAY[v] }
            }
        }
        return out
    }

    private fun checkErrors(plain: IntArray): Int {
        var errors = 0
        for (m in 0 until 83) {
            var x = 0
            for (i in 0 until Ft8Tables.ROWS[m]) x = x xor plain[Ft8Tables.NM[m * 7 + i] - 1]
            if (x != 0) errors++
        }
        return errors
    }

    private fun fastTanh(x: Float): Float {
        if (x < -4.97f) return -1f
        if (x > 4.97f) return 1f
        val x2 = x * x
        return x * (945f + x2 * (105f + x2)) / (945f + x2 * (420f + x2 * 15f))
    }

    private fun fastAtanh(x: Float): Float {
        val x2 = x * x
        return x * (945f + x2 * (-735f + x2 * 64f)) / (945f + x2 * (-1050f + x2 * 225f))
    }

    /** Belief propagation on log-likelihoods (positive: a 1). The bits and the number of checks still failing. */
    fun bpDecode(llr: FloatArray, maxIter: Int = 40): Pair<IntArray, Int> {
        val tov = Array(174) { FloatArray(3) }
        val toc = Array(83) { FloatArray(7) }
        val plain = IntArray(174)
        var best = plain.copyOf()
        var minErrors = 83
        for (iter in 0 until maxIter) {
            for (n in 0 until 174) plain[n] = if (llr[n] + tov[n][0] + tov[n][1] + tov[n][2] > 0) 1 else 0
            val e = checkErrors(plain)
            if (e < minErrors) { minErrors = e; best = plain.copyOf(); if (e == 0) break }
            for (m in 0 until 83) for (ni in 0 until Ft8Tables.ROWS[m]) {
                val n = Ft8Tables.NM[m * 7 + ni] - 1
                var t = llr[n]
                for (mi in 0 until 3) if (Ft8Tables.MN[n * 3 + mi] - 1 != m) t += tov[n][mi]
                toc[m][ni] = fastTanh(-t / 2)
            }
            for (n in 0 until 174) for (mi in 0 until 3) {
                val m = Ft8Tables.MN[n * 3 + mi] - 1
                var t = 1f
                for (ni in 0 until Ft8Tables.ROWS[m]) if (Ft8Tables.NM[m * 7 + ni] - 1 != n) t *= toc[m][ni]
                tov[n][mi] = -2 * fastAtanh(t)
            }
        }
        return best to minErrors
    }

    /** The payload when the decoded bits pass the CRC. */
    fun payloadIfValid(plain: IntArray): ByteArray? {
        if (plain.all { it == 0 }) return null
        val a = ByteArray(12)
        for (i in 0 until 91) if (plain[i] == 1) setBit(a, i)
        val got = ((a[9].toInt() and 0x07) shl 11) or ((a[10].toInt() and 0xFF) shl 3) or ((a[11].toInt() and 0xFF) shr 5)
        a[9] = (a[9].toInt() and 0xF8).toByte(); a[10] = 0; a[11] = 0
        if (crc14(a, 82) != got) return null
        return a.copyOf(10)
    }

    // ---- messages ----

    private const val NTOKENS = 2063592L
    private const val MAX22 = 4194304L
    private const val MAXGRID4 = 32400
    private const val ALNUM_SP = " 0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ"
    private const val ALNUM = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ"
    private const val LETTERS_SP = " ABCDEFGHIJKLMNOPQRSTUVWXYZ"
    private const val ALNUM_SP_SLASH = " 0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ/"
    private const val FULL = " 0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ+-./?"

    fun hash22(call: String): Int? {
        var n = 0L
        val c = call.uppercase().take(11)
        for (ch in c) { val j = ALNUM_SP_SLASH.indexOf(ch); if (j < 0) return null; n = n * 38 + j }
        repeat(11 - c.length) { n *= 38 }
        // The top 22 bits of the product kept to 64 bits, as WSJT-X computes it.
        return ((47055833459L * n) ushr 42).toInt() and 0x3FFFFF
    }

    private fun bitsOf(p: ByteArray, from: Int, len: Int): Long {
        var v = 0L
        for (i in from until from + len) v = (v shl 1) or bit(p, i).toLong()
        return v
    }

    private fun unpack28(n28: Long, ip: Int, i3: Int, hashes: CallHashes?): String? {
        if (n28 < NTOKENS) {
            return when {
                n28 == 0L -> "DE"
                n28 == 1L -> "QRZ"
                n28 == 2L -> "CQ"
                n28 <= 1002 -> "CQ %03d".format(n28 - 3)
                n28 <= 532443 -> {
                    var n = n28 - 1003
                    val s = CharArray(4)
                    for (i in 3 downTo 0) { s[i] = LETTERS_SP[(n % 27).toInt()]; n /= 27 }
                    "CQ " + String(s).trim()
                }
                else -> null
            }
        }
        val m = n28 - NTOKENS
        if (m < MAX22) return hashes?.lookup(m.toInt(), 22)?.let { "<$it>" } ?: "<…>"
        var n = m - MAX22
        val c = CharArray(6)
        c[5] = LETTERS_SP[(n % 27).toInt()]; n /= 27
        c[4] = LETTERS_SP[(n % 27).toInt()]; n /= 27
        c[3] = LETTERS_SP[(n % 27).toInt()]; n /= 27
        c[2] = ALNUM[(n % 10).toInt()]; n /= 10
        c[1] = ALNUM[(n % 36).toInt()]; n /= 36
        if (n >= 37) return null
        c[0] = ALNUM_SP[n.toInt()]
        var call = String(c).trim()
        if (call.startsWith("3D0") && call.length > 3) call = "3DA0" + call.substring(3)
        else if (call.length > 1 && call[0] == 'Q' && call[1].isLetter()) call = "3X" + call.substring(1)
        if (call.length < 3 || call.contains(' ')) return null
        if (ip != 0) call += when (i3) { 1 -> "/R"; 2 -> "/P"; else -> return null }
        hashes?.save(call.removeSuffix("/R").removeSuffix("/P"))
        hashes?.save(call)
        return call
    }

    private fun unpackGrid(g: Int, ir: Int): String? {
        if (g <= MAXGRID4) {
            var n = g
            val d3 = '0' + n % 10; n /= 10
            val d2 = '0' + n % 10; n /= 10
            val l1 = 'A' + n % 18; n /= 18
            val l0 = 'A' + n % 18
            return (if (ir > 0) "R " else "") + "$l0$l1$d2$d3"
        }
        return when (val r = g - MAXGRID4) {
            1 -> ""
            2 -> "RRR"
            3 -> "RR73"
            4 -> "73"
            else -> (if (ir > 0) "R" else "") + "%+03d".format(r - 35)
        }
    }

    /** The text of a 77-bit payload, as WSJT-X shows it; null for a kind not decoded (contest exchanges…). */
    fun unpack(p: ByteArray, hashes: CallHashes? = null): String? {
        val i3 = bitsOf(p, 74, 3).toInt()
        val n3 = bitsOf(p, 71, 3).toInt()
        return when {
            i3 == 1 || i3 == 2 -> {
                val a = unpack28(bitsOf(p, 0, 28), bit(p, 28), i3, hashes) ?: return null
                val b = unpack28(bitsOf(p, 29, 28), bit(p, 57), i3, hashes) ?: return null
                val g = unpackGrid(bitsOf(p, 59, 15).toInt(), bit(p, 58)) ?: return null
                listOf(a, b, g).filter { it.isNotEmpty() }.joinToString(" ")
            }
            i3 == 4 -> {
                val n12 = bitsOf(p, 0, 12).toInt()
                var n58 = bitsOf(p, 12, 58)
                val flip = bit(p, 70)
                val rpt = bitsOf(p, 71, 2).toInt()
                val cq = bit(p, 73)
                val c = CharArray(11)
                for (i in 10 downTo 0) { c[i] = ALNUM_SP_SLASH[(n58 % 38).toInt()]; n58 /= 38 }
                val plain = String(c).trim()
                if (plain.length < 3) return null
                hashes?.save(plain)
                val hashed = hashes?.lookup(n12, 12)?.let { "<$it>" } ?: "<…>"
                if (cq == 1) "CQ $plain" else {
                    val (to, de) = if (flip == 1) plain to hashed else hashed to plain
                    listOf(to, de, when (rpt) { 1 -> "RRR"; 2 -> "RR73"; 3 -> "73"; else -> "" }).filter { it.isNotEmpty() }.joinToString(" ")
                }
            }
            i3 == 0 && n3 == 0 -> {
                // Free text: 71 bits, 13 characters in base 42.
                var v = BigInteger.valueOf(0)
                for (i in 0 until 71) v = v.shiftLeft(1).or(BigInteger.valueOf(bit(p, i).toLong()))
                val c = CharArray(13)
                val b42 = BigInteger.valueOf(42)
                for (i in 12 downTo 0) { val qr = v.divideAndRemainder(b42); c[i] = FULL[qr[1].toInt()]; v = qr[0] }
                String(c).trim().takeIf { it.isNotEmpty() }
            }
            i3 == 0 && n3 == 5 -> "Telemetry " + (0 until 71 step 4).joinToString("") { k -> "%X".format(bitsOf(p, k, minOf(4, 71 - k)).toInt()) }
            else -> null
        }
    }

    // ---- packing (the encoder side, for tests and to check a message fits) ----

    private fun putBits(p: ByteArray, from: Int, len: Int, v: Long) {
        for (k in 0 until len) if ((v shr (len - 1 - k)) and 1L == 1L) setBit(p, from + k)
    }

    private fun pack28(call: String): Pair<Long, Int>? {
        when (call) { "DE" -> return 0L to 0; "QRZ" -> return 1L to 0; "CQ" -> return 2L to 0 }
        var ip = 0
        var base = call
        if (call.endsWith("/P") || call.endsWith("/R")) { ip = 1; base = call.dropLast(2) }
        val c6 = CharArray(6) { ' ' }
        when {
            base.length in 3..6 && base[2].isDigit() -> base.forEachIndexed { i, ch -> c6[i] = ch }
            base.length in 2..5 && base[1].isDigit() -> base.forEachIndexed { i, ch -> c6[i + 1] = ch }
            else -> return null
        }
        val i0 = ALNUM_SP.indexOf(c6[0]); val i1 = ALNUM.indexOf(c6[1]); val i2 = "0123456789".indexOf(c6[2])
        val i3 = LETTERS_SP.indexOf(c6[3]); val i4 = LETTERS_SP.indexOf(c6[4]); val i5 = LETTERS_SP.indexOf(c6[5])
        if (listOf(i0, i1, i2, i3, i4, i5).any { it < 0 }) return null
        val n = ((((i0.toLong() * 36 + i1) * 10 + i2) * 27 + i3) * 27 + i4) * 27 + i5
        return NTOKENS + MAX22 + n to ip
    }

    private fun packGrid(g: String): Int? = when {
        g.isEmpty() -> MAXGRID4 + 1
        g == "RRR" -> MAXGRID4 + 2
        g == "RR73" -> MAXGRID4 + 3
        g == "73" -> MAXGRID4 + 4
        g.length == 4 && g[0] in 'A'..'R' && g[1] in 'A'..'R' && g[2].isDigit() && g[3].isDigit() -> (((g[0] - 'A') * 18 + (g[1] - 'A')) * 10 + (g[2] - '0')) * 10 + (g[3] - '0')
        g.startsWith("R") && g.length > 1 && (g[1] == '+' || g[1] == '-') -> g.substring(1).toIntOrNull()?.let { (MAXGRID4 + 35 + it) or 0x8000 }
        g.startsWith("+") || g.startsWith("-") -> g.toIntOrNull()?.let { MAXGRID4 + 35 + it }
        else -> null
    }

    /** A standard message ("CQ F4ABC JN18", "F4ABC K1ABC -12") or free text, packed in 77 bits; null when it fits neither. */
    fun pack(text: String): ByteArray? {
        val w = text.trim().uppercase().split(Regex("\\s+"))
        if (w.size in 2..4) {
            val words = w
            val a = pack28(words[0]); val b = pack28(words[1])
            val g = when {
                w.size == 2 -> MAXGRID4 + 1
                w.size == 3 -> packGrid(w[2])
                w[2] == "R" -> packGrid(w[3])?.takeIf { it <= MAXGRID4 }?.let { it or 0x8000 }
                else -> null
            }
            if (a != null && b != null && g != null) {
                val p = ByteArray(10)
                putBits(p, 0, 28, a.first); putBits(p, 28, 1, a.second.toLong())
                putBits(p, 29, 28, b.first); putBits(p, 57, 1, b.second.toLong())
                putBits(p, 58, 1, ((g shr 15) and 1).toLong()); putBits(p, 59, 15, (g and 0x7FFF).toLong())
                putBits(p, 74, 3, if (words[0].endsWith("/P") || words[1].endsWith("/P")) 2L else 1L)
                return p
            }
        }
        val t = text.trim().uppercase()
        if (t.length > 13 || t.any { FULL.indexOf(it) < 0 }) return null
        var v = BigInteger.ZERO
        for (ch in t.padEnd(13)) v = v.multiply(BigInteger.valueOf(42)).add(BigInteger.valueOf(FULL.indexOf(ch).toLong()))
        val p = ByteArray(10)
        for (i in 0 until 71) if (v.testBit(70 - i)) setBit(p, i)
        return p
    }

    // ---- receiving ----

    /**
     * Decodes one 15-second slot of complex samples at 12 kS/s (USB: the audio tones at positive frequencies), from
     * the start of the slot. [minHz]…[maxHz] the audio range searched.
     */
    fun decode(re: FloatArray, im: FloatArray, n: Int, hashes: CallHashes? = null, minHz: Float = 100f, maxHz: Float = 3_000f, maxCandidates: Int = 300): List<Ft8Decode> {
        val block = 1920
        val step = block / 2
        val nfft = 2 * block
        val frames = if (n >= nfft) (n - nfft) / step + 1 else 0
        if (frames < 2 * 20) return emptyList()
        val blocks = frames / 2
        val bin0 = (minHz / TONE_HZ).toInt()
        val bins = ((maxHz - minHz) / TONE_HZ).toInt()
        // mag[block][timeSub][freqSub][bin], in dB.
        val stride = 2 * 2 * bins
        val mag = FloatArray(blocks * stride)
        val fft = MixedFft(nfft)
        val window = FloatArray(nfft) { (0.5 - 0.5 * cos(2 * PI * it / nfft)).toFloat() }
        val fr = FloatArray(nfft)
        val fi = FloatArray(nfft)
        for (f in 0 until blocks * 2) {
            val off = f * step
            for (k in 0 until nfft) { fr[k] = re[off + k] * window[k]; fi[k] = im[off + k] * window[k] }
            fft.forward(fr, fi)
            val b = f shr 1
            val ts = f and 1
            for (fs in 0 until 2) for (k in 0 until bins) {
                val idx = 2 * (bin0 + k) + fs
                val p = fr[idx] * fr[idx] + fi[idx] * fi[idx]
                mag[b * stride + (ts * 2 + fs) * bins + k] = (10 * log10(p + 1e-12)).toFloat()
            }
        }
        fun m(b: Int, ts: Int, fs: Int, k: Int) = mag[b * stride + (ts * 2 + fs) * bins + k]

        class Cand(val t: Int, val ts: Int, val fs: Int, val f: Int, val score: Float)
        // The noise floor for the SNR: the median magnitude.
        val noise = mag.copyOf().also { it.sort() }[mag.size / 2]
        val out = LinkedHashMap<String, Ft8Decode>()
        val llr = FloatArray(174)
        var finer: Ft8Fine? = null
        val fineTried = ArrayList<Pair<Int, Int>>()
        // A few passes: each takes the signals it decoded off the waterfall, so weaker ones under them come out.
        for (pass in 0 until 3) {
        val decoded = ArrayList<Pair<Cand, IntArray>>()
        val cands = ArrayList<Cand>()
        for (ts in 0 until 2) for (fs in 0 until 2) for (t in -10 until 20) for (f in 0 until bins - 7) {
            var score = 0f
            var count = 0
            for (s in 0 until 3) for (k in 0 until 7) {
                val b = t + 36 * s + k
                if (b < 0) continue
                if (b >= blocks) break
                val sm = COSTAS[k]
                val v = m(b, ts, fs, f + sm)
                if (sm > 0) { score += v - m(b, ts, fs, f + sm - 1); count++ }
                if (sm < 7) { score += v - m(b, ts, fs, f + sm + 1); count++ }
                if (k > 0 && b > 0) { score += v - m(b - 1, ts, fs, f + sm); count++ }
                if (k + 1 < 7 && b + 1 < blocks) { score += v - m(b + 1, ts, fs, f + sm); count++ }
            }
            if (count > 0 && score / count >= 2.0f) cands += Cand(t, ts, fs, f, score / count)
        }
        cands.sortByDescending { it.score }
        for (c in cands.take(maxCandidates)) {
            var sig = 0f
            var sigN = 0
            for (k in 0 until ND) {
                val sym = k + if (k < 29) 7 else 14
                val b = c.t + sym
                if (b < 0 || b >= blocks) { llr[3 * k] = 0f; llr[3 * k + 1] = 0f; llr[3 * k + 2] = 0f; continue }
                val s2 = FloatArray(8) { j -> m(b, c.ts, c.fs, c.f + GRAY[j]) }
                llr[3 * k] = maxOf(s2[4], s2[5], s2[6], s2[7]) - maxOf(s2[0], s2[1], s2[2], s2[3])
                llr[3 * k + 1] = maxOf(s2[2], s2[3], s2[6], s2[7]) - maxOf(s2[0], s2[1], s2[4], s2[5])
                llr[3 * k + 2] = maxOf(s2[1], s2[3], s2[5], s2[7]) - maxOf(s2[0], s2[2], s2[4], s2[6])
                sig += s2.max(); sigN++
            }
            var sum = 0f
            var sum2 = 0f
            for (v in llr) { sum += v; sum2 += v * v }
            val variance = (sum2 - sum * sum / 174) / 174
            var freq = (bin0 + c.f + c.fs / 2f) * TONE_HZ
            var start = ((2 * c.t + c.ts) * step + block / 2) / SAMPLE_RATE.toFloat()
            var payload: ByteArray? = null
            if (variance > 0f) {
                val norm = sqrt(24f / variance)
                for (i in llr.indices) llr[i] *= norm
                val (plain, errors) = bpDecode(llr)
                if (errors == 0) payload = payloadIfValid(plain)
            }
            if (payload == null) {
                // Not from the waterfall: a second, finer look (once per spot of the grid, over all the passes).
                val tt = 2 * c.t + c.ts; val ff = 2 * c.f + c.fs
                if (fineTried.any { abs(it.first - tt) <= 1 && abs(it.second - ff) <= 1 }) continue
                fineTried += tt to ff
                val fine = (finer ?: Ft8Fine(re, im, n, COSTAS, GRAY).also { finer = it }).demod(freq, tt * step + block / 2)
                    ?: continue
                for (l in fine.llrs) {
                    val (plain, errors) = bpDecode(l)
                    if (errors > 0) continue
                    payload = payloadIfValid(plain) ?: continue
                    freq = fine.freqHz; start = fine.startS
                    break
                }
            }
            if (payload == null) continue
            val text = unpack(payload, hashes) ?: continue
            if (text in out) continue
            // Signal over noise in 2.5 kHz, as WSJT-X reports it.
            val snr = (if (sigN > 0) sig / sigN - noise else 0f) - 26f
            out[text] = Ft8Decode(text, freq, start - 0.5f, Math.round(snr).coerceIn(-30, 40))
            decoded += c to tones(payload)
        }
        if (decoded.isEmpty()) break
        for ((c, tn) in decoded) for (k in 0 until NN) {
            val b = c.t + k
            if (b < 0 || b >= blocks) continue
            val h = 2 * (c.f + tn[k]) + c.fs
            for (hh in h - 1..h + 1) {
                val bin = hh shr 1
                if (bin < 0 || bin >= bins) continue
                for (ts in 0 until 2) mag[b * stride + (ts * 2 + (hh and 1)) * bins + bin] = noise
            }
        }
        }
        finer?.release()
        return out.values.toList()
    }
}
