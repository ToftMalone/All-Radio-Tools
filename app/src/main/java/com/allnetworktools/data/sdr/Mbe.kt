package com.allnetworktools.data.sdr

import kotlin.math.E
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.sqrt
import kotlin.random.Random

/**
 * What the AMBE+2 and IMBE decoders share: the model parameters of a 20 ms frame, the spectral amplitude enhancement
 * and the multiband excitation synthesis, the repeat and mute rules, and the Golay (23,12) and Hamming (15,11) codes.
 * Ported from mbelib 1.3.0 (mbelib.c, ecc.c; Copyright (C) 2010 mbelib Author, ISC licence), where both vocoders call
 * the same functions too. Moved out of [AmbeDecoder] unchanged when P25 voice came (issue #40), so DMR, dPMR, NXDN
 * and YSF sound exactly as before.
 */
internal class MbeParms {
    var w0 = 0f
    var l = 0
    var vl = IntArray(57)
    var ml = FloatArray(57)
    var log2Ml = FloatArray(57)
    var phil = FloatArray(57)
    var psil = FloatArray(57)
    var gamma = 0f
    var repeat = 0

    fun copyTo(o: MbeParms) {
        o.w0 = w0; o.l = l; o.gamma = gamma; o.repeat = repeat
        vl.copyInto(o.vl); ml.copyInto(o.ml); log2Ml.copyInto(o.log2Ml); phil.copyInto(o.phil); psil.copyInto(o.psil)
        o.ml[0] = ml[0]
    }
}

/** The current, previous and previous enhanced parameters of one voice stream, and the speech made from them. */
internal class MbeSynth(private val uvQuality: Int, seed: Int) {
    val cur = MbeParms()
    val prev = MbeParms()
    val prevEnh = MbeParms()
    private val rnd = Random(seed)

    init { initParms() }

    fun initParms() {
        prev.w0 = 0.09378f; prev.l = 30; prev.gamma = 0f; prev.repeat = 0
        for (l in 0..56) { prev.ml[l] = 0f; prev.vl[l] = 0; prev.log2Ml[l] = 0f; prev.phil[l] = 0f; prev.psil[l] = (PI / 2).toFloat() }
        prev.copyTo(cur)
        prev.copyTo(prevEnh)
    }

    /** mbe_useLastMbeParms and one more repeat: a frame too damaged to use, played as the last good one. */
    fun repeatLast() { prev.copyTo(cur); cur.ml[0] = 0f; cur.repeat++ }

    /** The current parameters played: 160 samples at 8 kHz, about ±1, and kept as the previous frame's. */
    fun play(out: FloatArray, at: Int) {
        cur.copyTo(prev)
        enhance()
        synthesize(out, at)
        cur.copyTo(prevEnh)
    }

    /** 160 samples of silence, and the decoder back to where it started (mbe_synthesizeSilencef, mbe_initMbeParms). */
    fun mute(out: FloatArray, at: Int) {
        for (n in 0 until 160) out[at + n] = 0f
        initParms()
    }

    /**
     * A frame that never came (stolen by signalling, or missed): the last one played again, as mbelib does for a frame
     * with too many errors, three times, then once more fading out, then silence. Unlike a corrupt frame, the decoder
     * is not started over: the next frame is coded against the gain heard before the gap, and started from nothing it
     * took 180 ms to come back up, the pulse of issue #40 again after every gap longer than three frames.
     */
    fun conceal(out: FloatArray, outAt: Int) {
        if (prev.repeat >= 4) {
            for (n in 0 until 160) out[outAt + n] = 0f
            prev.repeat++
            return
        }
        prev.copyTo(cur)
        cur.ml[0] = 0f
        cur.repeat++
        cur.copyTo(prev)
        enhance()
        synthesize(out, outAt)
        cur.copyTo(prevEnh)
        if (cur.repeat == 4) for (n in 0 until 160) out[outAt + n] *= 1f - n / 160f
    }

    private fun enhance() {
        var rm0 = 0f
        var rm1 = 0f
        for (l in 1..cur.l) { val m2 = cur.ml[l] * cur.ml[l]; rm0 += m2; rm1 += m2 * cos(cur.w0 * l) }
        val r2m0 = rm0 * rm0
        val r2m1 = rm1 * rm1
        for (l in 1..cur.l) {
            if (cur.ml[l] == 0f) continue
            val wl = sqrt(cur.ml[l]) * ((0.96f * PI.toFloat() * ((r2m0 + r2m1) - 2 * rm0 * rm1 * cos(cur.w0 * l))) / (cur.w0 * rm0 * (r2m0 - r2m1))).pow(0.25f)
            when {
                8 * l <= cur.l -> {}
                wl > 1.2f -> cur.ml[l] *= 1.2f
                wl < 0.5f -> cur.ml[l] *= 0.5f
                else -> cur.ml[l] *= wl
            }
        }
        var sum = 0f
        for (l in 1..cur.l) sum += cur.ml[l] * cur.ml[l]
        val g = if (sum == 0f) 1f else sqrt(rm0 / sum)
        for (l in 1..cur.l) cur.ml[l] *= g
    }

    private fun randPhase() = rnd.nextFloat() * (2 * PI).toFloat() - PI.toFloat()

    private fun synthesize(out: FloatArray, at: Int) {
        val ws = AmbeTables.ws
        val p = prevEnh
        val n0 = 160
        val uvThreshold = (2700 * PI / 4000).toFloat()
        val uvSine = (1.3591409 * E).toFloat()
        val uvRand = 2f
        val q = uvQuality
        val logq = if (q == 1) (1 / E).toFloat() else (ln(q.toDouble()) / q).toFloat()
        val uvStep = 1f / q
        val uvOffset = uvStep * (q - 1) / 2
        var numUv = 0
        for (l in 1..cur.l) if (cur.vl[l] == 0) numUv++
        val cw0 = cur.w0
        val pw0 = p.w0
        val s = FloatArray(n0)
        val maxl: Int
        if (cur.l > p.l) { maxl = cur.l; for (l in p.l + 1..maxl) { p.ml[l] = 0f; p.vl[l] = 1 } }
        else { maxl = p.l; for (l in cur.l + 1..maxl) { cur.ml[l] = 0f; cur.vl[l] = 1 } }
        for (l in 1..56) {
            cur.psil[l] = p.psil[l] + (pw0 + cw0) * (l * n0) / 2f
            cur.phil[l] = if (l <= cur.l / 4) cur.psil[l] else cur.psil[l] + numUv * randPhase() / cur.l
        }
        val rphase = FloatArray(64)
        val rphase2 = FloatArray(64)
        // The unvoiced multisine mix, with noise above 2.7 kHz.
        fun mix(w0: Float, wl: Float, n: Int, ph: FloatArray): Float {
            var c = 0f
            val w0l = w0 * wl
            for (i in 0 until q) {
                c += cos(w0 * n * (wl + i * uvStep - uvOffset) + ph[i])
                if (w0l > uvThreshold) c += (w0l - uvThreshold) * uvRand * rnd.nextFloat()
            }
            return c
        }
        for (l in 1..maxl) {
            val cw0l = cw0 * l
            val pw0l = pw0 * l
            val lf = l.toFloat()
            when {
                cur.vl[l] == 0 && p.vl[l] == 1 -> {
                    for (i in 0 until q) rphase[i] = randPhase()
                    for (n in 0 until n0) {
                        val c1 = ws[n + n0] * p.ml[l] * cos(pw0l * n + p.phil[l])
                        val c3 = mix(cw0, lf, n, rphase)
                        s[n] += c1 + c3 * uvSine * ws[n] * cur.ml[l] * logq
                    }
                }
                cur.vl[l] == 1 && p.vl[l] == 0 -> {
                    for (i in 0 until q) rphase[i] = randPhase()
                    for (n in 0 until n0) {
                        val c1 = ws[n] * cur.ml[l] * cos(cw0l * (n - n0) + cur.phil[l])
                        val c3 = mix(pw0, lf, n, rphase)
                        s[n] += c1 + c3 * uvSine * ws[n + n0] * p.ml[l] * logq
                    }
                }
                cur.vl[l] == 1 || p.vl[l] == 1 -> {
                    for (n in 0 until n0) {
                        s[n] += ws[n + n0] * p.ml[l] * cos(pw0l * n + p.phil[l]) + ws[n] * cur.ml[l] * cos(cw0l * (n - n0) + cur.phil[l])
                    }
                }
                else -> {
                    for (i in 0 until q) { rphase[i] = randPhase(); rphase2[i] = randPhase() }
                    for (n in 0 until n0) {
                        val c3 = mix(pw0, lf, n, rphase)
                        val c4 = mix(cw0, lf, n, rphase2)
                        s[n] += c3 * uvSine * ws[n + n0] * p.ml[l] * logq + c4 * uvSine * ws[n] * cur.ml[l] * logq
                    }
                }
            }
        }
        // mbelib scales by 7 into 16 bits; here to about ±1.
        for (n in 0 until n0) out[at + n] = (s[n] * 7f / 32768f).coerceIn(-1f, 1f)
    }
}

/** The block codes of mbelib's ecc.c, bit 22 (or 14) first as there: data in the high bits, parity in the low. */
internal object MbeEcc {
    /** Golay (23,12): up to three errors put right in the 12 data bits, [out]'s parity bits copied; errors corrected. */
    fun golay2312(inp: IntArray, out: IntArray): Int {
        var block = 0L
        for (i in 22 downTo 0) block = (block shl 1) + inp[i]
        var mask = 0x400000L
        var expected = 0
        for (i in 0 until 12) { if (block and mask != 0L) expected = expected xor AmbeTables.golayGenerator[i]; mask = mask shr 1 }
        val syndrome = expected xor (block and 0x7ff).toInt()
        var data = ((block shr 11).toInt()) xor AmbeTables.golayMatrix[syndrome]
        for (i in 22 downTo 11) { out[i] = (data and 2048) shr 11; data = data shl 1 }
        for (i in 10 downTo 0) out[i] = inp[i]
        var e = 0
        for (i in 22 downTo 11) if (out[i] != inp[i]) e++
        return e
    }

    /**
     * How many bits a Golay (23,12) word (as [golay2312] takes it) lies from the nearest code word, parity included: 0
     * or 1 for a word sent and received fairly well, 3 for most words of noise (the code is perfect: every word lies
     * within three of one).
     */
    fun golayWeight(inp: IntArray): Int {
        val out = IntArray(23)
        val e = golay2312(inp, out)
        var mask = 0x400000
        var expected = 0
        var block = 0
        for (i in 22 downTo 0) block = (block shl 1) or out[i]
        for (i in 0 until 12) { if (block and mask != 0) expected = expected xor AmbeTables.golayGenerator[i]; mask = mask shr 1 }
        return e + Integer.bitCount((expected xor block) and 0x7ff)
    }

    private val HAMMING_GEN = intArrayOf(0x7f08, 0x78e4, 0x66d2, 0x55b1)
    private fun hammingSyndrome(block: Int): Int {
        var s = 0
        for (g in HAMMING_GEN) s = (s shl 1) or (Integer.bitCount(block and g) and 1)
        return s
    }
    /**
     * The bit an error leaves each syndrome for, from the generator itself. mbelib's hammingMatrix flips bit s - 1 for
     * syndrome s, right for 9 of the 15 bits: a single error in bits 2 to 7 became two (checked on mbelib, issue #40).
     */
    private val HAMMING_FIX = IntArray(16).also { t -> for (b in 0 until 15) t[hammingSyndrome(1 shl b)] = 1 shl b }

    /** Hamming (15,11) of IMBE 7200x4400: one error put right; 1 when the syndrome was not zero, else 0. */
    fun hamming1511(inp: IntArray, out: IntArray): Int {
        var block = 0
        for (i in 14 downTo 0) block = (block shl 1) or inp[i]
        val syndrome = hammingSyndrome(block)
        var e = 0
        if (syndrome > 0) { e = 1; block = block xor HAMMING_FIX[syndrome] }
        for (i in 14 downTo 0) { out[i] = (block and 0x4000) shr 14; block = block shl 1 }
        return e
    }
}
