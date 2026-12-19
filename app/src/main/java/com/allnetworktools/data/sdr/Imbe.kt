package com.allnetworktools.data.sdr

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.pow

/**
 * IMBE at 7200 bit/s (4400 of speech, 2800 of error correction), the vocoder of P25 phase 1: a 144-bit frame every
 * 20 ms gives 160 samples at 8 kHz, nine frames to a 180 ms LDU (issue #40). Ported from mbelib 1.3.0
 * (imbe7200x4400.c, imbe7200x4400_const.h; Copyright (C) 2010 mbelib Author, ISC licence): the frame de-interleaved into
 * eight code words, Golay (23,12) on the first four and Hamming (15,11) on the next three, the pseudo-random
 * demodulation of code words 1 to 6 seeded from the first one's data, then the fundamental, voicing, gains and the
 * DCT-coded spectral amplitudes. The synthesis is AMBE+2's ([MbeSynth]), as in mbelib. The interleave is dsd's
 * (p25p1_const.h, Copyright (C) 2010 DSD Author, ISC licence).
 */
class ImbeDecoder(uvQuality: Int = 3) {
    private val mbe = MbeSynth(uvQuality, 0x7200)
    private val cur = mbe.cur
    private val prev = mbe.prev
    private val fr = Array(8) { IntArray(23) }
    private val d = IntArray(88)
    private val gout = IntArray(23)
    private val bb = Array(58) { IntArray(12) }

    /** Bits the codes put right in the last frame. */
    var lastErrors = 0
        private set

    /** The fundamental (radians per sample at 8 kHz) and harmonics of the last frame decoded, for the tests. */
    internal val w0: Float get() = cur.w0
    internal val harmonics: Int get() = cur.l
    internal fun voiced(l: Int) = cur.vl[l] == 1

    /** One 144-bit frame in the order it is sent (each dibit's high bit first) → 160 samples at 8 kHz, about ±1. */
    fun decode(bits: IntArray, from: Int, out: FloatArray, outAt: Int = 0) {
        load(bits, from)
        // Some radios send this first code word instead of a voice frame (dsd issue 24): it decodes as a wild frame, so
        // it is taken as one that did not come.
        if (fr[0].indices.all { fr[0][it] == (if (it in 15..17) 1 else 0) }) { conceal(out, outAt); return }
        val errs = correct()
        lastErrors = errs
        val bad = decodeParms()
        if (bad || errs > 5) mbe.repeatLast() else cur.repeat = 0
        if (cur.repeat <= 3) mbe.play(out, outAt) else mbe.mute(out, outAt)
    }

    /**
     * The bits the codes would put right in this frame, nothing decoded nor played: whether bits taken for a voice frame
     * are one (a few) or something else (noise, data: some ten), for a frame read without its own header.
     */
    fun errors(bits: IntArray, from: Int): Int { load(bits, from); return correct() }

    private fun load(bits: IntArray, from: Int) {
        for (j in 0 until 72) {
            fr[IW[j]][IX[j]] = bits[from + 2 * j] and 1
            fr[IY[j]][IZ[j]] = bits[from + 2 * j + 1] and 1
        }
    }

    private fun correct(): Int {
        var errs = MbeEcc.golay2312(fr[0], gout)
        gout.copyInto(fr[0])
        demodulate()
        errs += eccData()
        return errs
    }

    /** A frame that never came (an LDU the sync search missed): see [MbeSynth.conceal]. */
    fun conceal(out: FloatArray, outAt: Int = 0) {
        lastErrors = 0
        mbe.conceal(out, outAt)
    }

    // ---- error correction (mbe_demodulateImbe7200x4400Data, mbe_eccImbe7200x4400Data)

    private val pr = IntArray(115)

    private fun demodulate() {
        var foo = 0
        for (i in 22 downTo 11) foo = (foo shl 1) or fr[0][i]
        pr[0] = 16 * foo
        for (i in 1 until 115) pr[i] = (173 * pr[i - 1] + 13849) % 65536
        for (i in 1 until 115) pr[i] = pr[i] / 32768
        var k = 1
        for (i in 1 until 4) for (j in 22 downTo 0) fr[i][j] = fr[i][j] xor pr[k++]
        for (i in 4 until 7) for (j in 14 downTo 0) fr[i][j] = fr[i][j] xor pr[k++]
    }

    private fun eccData(): Int {
        var errs = 0
        var p = 0
        for (j in 22 downTo 11) d[p++] = fr[0][j]
        for (i in 1 until 4) {
            errs += MbeEcc.golay2312(fr[i], gout)
            for (j in 22 downTo 11) d[p++] = gout[j]
        }
        for (i in 4 until 7) {
            errs += MbeEcc.hamming1511(fr[i], gout)
            for (j in 14 downTo 4) d[p++] = gout[j]
        }
        for (j in 6 downTo 0) d[p++] = fr[7][j]
        return errs
    }

    // ---- parameters (mbe_decodeImbe4400Parms)

    /** The [n] bits of b[m] from its highest, as mbelib's strings read them. */
    private fun bits(m: Int, n: Int): Int { var v = 0; for (b in n - 1 downTo 0) v = (v shl 1) or bb[m][b]; return v }

    /** False when the frame holds speech; true for silence, an invalid pitch or a harmonic count out of range. */
    private fun decodeParms(): Boolean {
        val t = ImbeTables
        cur.repeat = prev.repeat
        val b0 = (d[0] shl 7) or (d[1] shl 6) or (d[2] shl 5) or (d[3] shl 4) or (d[4] shl 3) or (d[5] shl 2) or (d[85] shl 1) or d[86]
        // 208 to 255: 216 to 219 silence, the rest invalid; mbelib repeats the last frame for both.
        if (b0 > 207) return true
        cur.w0 = (4 * PI).toFloat() / (b0 + 39.5).toFloat()
        val l = (0.9254 * (PI / cur.w0 + 0.25).toInt()).toInt()
        if (l > 56 || l < 9) return true
        cur.l = l
        val l9 = l - 9
        val k = if (l < 37) (l + 2) / 3 else 12
        for (r in bb) r.fill(0)
        // The other 79 bits, by priority order on air, to their parameter and bit (bo).
        val bo = l9 * 79 * 2
        for (i in 6 until 85) bb[t.bo[bo + 2 * (i - 6)]][t.bo[bo + 2 * (i - 6) + 1]] = d[i]
        // Voicing: one decision for every three harmonics, the lowest band in the highest bit.
        var j = 1
        var kk = k - 1
        for (i in 1..l) {
            cur.vl[i] = bb[1][kk]
            if (j == 3) { j = 1; if (kk > 0) kk-- } else j++
        }
        val gm = FloatArray(7)
        gm[1] = t.b2Gain[bits(2, 6)]
        for (i in 2..6) {
            val nb = t.ba[(l9 * 5 + i - 2) * 2].toInt()
            val step = t.ba[(l9 * 5 + i - 2) * 2 + 1]
            gm[i] = step * (bits(i + 1, nb).toFloat() - 2f.pow(nb - 1) + 0.5f)
        }
        val cik = Array(7) { FloatArray(11) }
        for (i in 1..6) {
            var sum = 0f
            for (m in 1..6) sum += (if (m == 1) 1 else 2) * gm[m] * cos(PI * (m - 1) * (i - 0.5) / 6).toFloat()
            cik[i][1] = sum
        }
        var m = 8
        for (i in 1..6) {
            for (kc in 2..t.ji[l9 * 6 + i - 1]) {
                val nb = t.hoba[l9 * 50 + m - 8]
                cik[i][kc] = if (nb == 0) 0f else t.quantStep[nb - 1] * t.standDev[kc - 2] * (bits(m, nb).toFloat() - 2f.pow(nb - 1) + 0.5f)
                m++
            }
        }
        val tl = FloatArray(57)
        var li = 1
        for (i in 1..6) {
            val ji = t.ji[l9 * 6 + i - 1]
            for (jj in 1..ji) {
                var sum = 0f
                for (kc in 1..ji) sum += (if (kc == 1) 1 else 2) * cik[i][kc] * cos(PI * (kc - 1) * (jj - 0.5) / ji).toFloat()
                tl[li++] = sum
            }
        }
        // The log amplitudes are coded as the difference from the previous frame's, resampled to this frame's harmonics.
        val rho = when {
            l <= 15 -> 0.4f
            l <= 24 -> 0.03f * l - 0.05f
            else -> 0.7f
        }
        if (cur.l > prev.l) for (i in prev.l + 1..cur.l) { prev.ml[i] = prev.ml[prev.l]; prev.log2Ml[i] = prev.log2Ml[prev.l] }
        val intkl = IntArray(57)
        val deltal = FloatArray(57)
        var sum77 = 0f
        for (i in 1..l) {
            val flokl = prev.l.toFloat() / l * i
            intkl[i] = flokl.toInt()
            deltal[i] = flokl - intkl[i]
            // With the previous frame at 56 harmonics, the last one reads one past mbelib's arrays (issue #26 in
            // AMBE+2): kept inside, its weight is zero there.
            sum77 += (1 - deltal[i]) * prev.log2Ml[intkl[i]] + deltal[i] * prev.log2Ml[minOf(intkl[i] + 1, 56)]
        }
        sum77 *= rho / l
        for (i in 1..l) {
            val c1 = rho * (1 - deltal[i]) * prev.log2Ml[intkl[i]]
            val c2 = rho * deltal[i] * prev.log2Ml[minOf(intkl[i] + 1, 56)]
            cur.log2Ml[i] = tl[i] + c1 + c2 - sum77
            cur.ml[i] = 2f.pow(cur.log2Ml[i])
        }
        return false
    }

    companion object {
        // Where each dibit of a 144-bit frame goes in the eight code words: bit 1 to [IW][IX], bit 0 to [IY][IZ].
        private val IW = intArrayOf(0, 2, 4, 1, 3, 5, 0, 2, 4, 1, 3, 6, 0, 2, 4, 1, 3, 6, 0, 2, 4, 1, 3, 6, 0, 2, 4, 1, 3, 6, 0, 2, 4, 1, 3, 6, 0, 2, 5, 1, 3, 6, 0, 2, 5, 1, 3, 6, 0, 2, 5, 1, 3, 7, 0, 2, 5, 1, 3, 7, 0, 2, 5, 1, 4, 7, 0, 3, 5, 2, 4, 7)
        private val IX = intArrayOf(22, 20, 10, 20, 18, 0, 20, 18, 8, 18, 16, 13, 18, 16, 6, 16, 14, 11, 16, 14, 4, 14, 12, 9, 14, 12, 2, 12, 10, 7, 12, 10, 0, 10, 8, 5, 10, 8, 13, 8, 6, 3, 8, 6, 11, 6, 4, 1, 6, 4, 9, 4, 2, 6, 4, 2, 7, 2, 0, 4, 2, 0, 5, 0, 13, 2, 0, 21, 3, 21, 11, 0)
        private val IY = intArrayOf(1, 3, 5, 0, 2, 4, 1, 3, 6, 0, 2, 4, 1, 3, 6, 0, 2, 4, 1, 3, 6, 0, 2, 4, 1, 3, 6, 0, 2, 4, 1, 3, 6, 0, 2, 5, 1, 3, 6, 0, 2, 5, 1, 3, 6, 0, 2, 5, 1, 3, 6, 0, 2, 5, 1, 3, 7, 0, 2, 5, 1, 4, 7, 0, 3, 5, 2, 4, 7, 1, 3, 5)
        private val IZ = intArrayOf(21, 19, 1, 21, 19, 9, 19, 17, 14, 19, 17, 7, 17, 15, 12, 17, 15, 5, 15, 13, 10, 15, 13, 3, 13, 11, 8, 13, 11, 1, 11, 9, 6, 11, 9, 14, 9, 7, 4, 9, 7, 12, 7, 5, 2, 7, 5, 10, 5, 3, 0, 5, 3, 8, 3, 1, 5, 3, 1, 6, 1, 14, 3, 1, 22, 4, 22, 12, 1, 22, 20, 2)
    }
}
