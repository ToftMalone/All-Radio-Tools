package com.allnetworktools

import com.allnetworktools.data.sdr.Fft
import com.allnetworktools.data.sdr.ImbeDecoder
import com.allnetworktools.data.sdr.ImbeTables
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.sqrt
import kotlin.random.Random

/** IMBE frames built field by field (Golay, Hamming, the pseudo-random modulation, the interleave), then decoded. */
class ImbeTest {
    private fun decodeAll(frames: List<IntArray>, dec: ImbeDecoder = ImbeDecoder()): FloatArray {
        val pcm = FloatArray(160 * frames.size)
        frames.forEachIndexed { i, f -> dec.decode(f, 0, pcm, 160 * i) }
        return pcm
    }

    /** (a) The pitch index gives the fundamental and harmonic count of the standard, and the voicing bits their bands. */
    @Test
    fun parametersRoundTrip() {
        for (b0 in intArrayOf(0, 17, 60, 120, 207)) for (vuv in 0..1) {
            val dec = ImbeDecoder()
            dec.decode(ImbeFrames.frame(ImbeFrames.params(b0, vuv, 30, Random(b0))), 0, FloatArray(160))
            assertEquals("b0 $b0", 0, dec.lastErrors)
            assertEquals("b0 $b0", ImbeFrames.w0(b0), dec.w0.toDouble(), 1e-6)
            assertEquals("b0 $b0", ImbeFrames.harmonics(b0), dec.harmonics)
            for (l in 1..dec.harmonics) assertEquals("b0 $b0 harmonic $l", vuv == 1, dec.voiced(l))
        }
        // Pitch indices above 207 (silence, invalid) are not speech: the frame before is repeated.
        val dec = ImbeDecoder()
        dec.decode(ImbeFrames.frame(ImbeFrames.params(60, 1, 30, Random(1))), 0, FloatArray(160))
        val w = dec.w0
        dec.decode(ImbeFrames.frame(ImbeFrames.params(60, 1, 30, Random(1)).also { ImbeFrames.setB0(it, 217) }), 0, FloatArray(160))
        assertEquals(w, dec.w0, 0f)
    }

    /** (b) Voiced frames sound at their fundamental. */
    @Test
    fun voicedFramesHaveTheirPitch() {
        for (b0 in intArrayOf(40, 110)) {
            val fixed = ImbeFrames.frame(ImbeFrames.params(b0, 1, 40, Random(3)))
            val pcm = decodeAll(List(40) { fixed })
            assertTrue(pcm.all { it.isFinite() })
            val tail = pcm.copyOfRange(160 * 8, 160 * 8 + 4096)
            val rms = sqrt(tail.map { it * it }.average())
            assertTrue("rms $rms", rms > 1e-3)
            val f = Fft(4096)
            val re = tail.copyOf()
            val im = FloatArray(4096)
            f.forward(re, im)
            val mag = FloatArray(2049) { re[it] * re[it] + im[it] * im[it] }
            // The spectral amplitudes put most of the energy in the upper harmonics here: every strong line (a local
            // peak among the twelve strongest) is a whole multiple of the fundamental, and they are not all one.
            val want = ImbeFrames.w0(b0) / (2 * PI) * 8000
            val lines = (2..2047).filter { mag[it] >= mag[it - 1] && mag[it] >= mag[it + 1] }.sortedByDescending { mag[it] }.take(12)
            val harm = lines.map { it * 8000.0 / 4096 / want }
            for (h in harm) assertTrue("b0 $b0: line at ${h * want} Hz, pitch $want Hz", abs(h - Math.round(h)) < 0.06)
            assertTrue(harm.map { Math.round(it) }.toSet().size >= 4)
        }
    }

    /** (c) Up to three errors in a Golay code word, or one in a Hamming code word, are put right. */
    @Test
    fun correctsBitErrors() {
        val frames = List(6) { ImbeFrames.frame(ImbeFrames.params(70, it % 2, 30 + it, Random(it))) }
        val clean = decodeAll(frames)
        val rnd = Random(9)
        for (cw in 0 until 7) {
            // Three random errors in a Golay word, eight times; one in each of the 15 places of a Hamming word (mbelib
            // put 9 of them right).
            val tries = if (cw < 4) List(8) { ImbeFrames.positions(cw).shuffled(rnd).take(3) } else ImbeFrames.positions(cw).map { listOf(it) }
            for (errs in tries) {
                val hit = frames.map { f ->
                    val g = f.copyOf()
                    for (j in errs) g[j] = g[j] xor 1
                    g
                }
                val dec = ImbeDecoder()
                val got = decodeAll(hit, dec)
                assertArrayEquals("code word $cw", clean, got, 0f)
            }
        }
        // c7 carries no protection: one error there changes the sound but is not counted.
        val dec = ImbeDecoder()
        dec.decode(frames[0].copyOf().also { val j = ImbeFrames.positions(7)[2]; it[j] = it[j] xor 1 }, 0, FloatArray(160))
        assertEquals(0, dec.lastErrors)
    }

    /** (c) A frame with more than five errors corrected is the last good one again, three times, then silence. */
    @Test
    fun tooManyErrorsRepeatThenMute() {
        val good = ImbeFrames.frame(ImbeFrames.params(50, 1, 40, Random(5)))
        val bad = good.copyOf()
        for (cw in 1..3) for (j in ImbeFrames.positions(cw).take(2)) bad[j] = bad[j] xor 1
        val dec = ImbeDecoder()
        val pcm = decodeAll(List(6) { good } + List(5) { bad }, dec)
        assertEquals(6, dec.lastErrors)
        fun rms(f: Int) = sqrt((0 until 160).sumOf { (pcm[160 * f + it] * pcm[160 * f + it]).toDouble() } / 160)
        for (f in 6..8) assertTrue("frame $f repeated: ${rms(f)}", rms(f) > 0.3 * rms(5))
        for (f in 9..10) assertEquals("frame $f muted", 0.0, rms(f), 0.0)
    }

    /**
     * Known answer from mbelib 1.3.0 itself (built with gcc outside the project, its IMBE 7200x4400 decoder run on these
     * frames, dsd's interleave): voiced frames, so its rand() plays no part, one pitch change and two frames with six
     * Golay errors (repeated). Every 16th sample of mbelib's float output, scaled as here (x 7 / 32768).
     */
    @Test
    fun matchesMbelib() {
        val pcm = decodeAll(ImbeFrames.knownAnswerFrames())
        val want = MBELIB
        assertEquals(want.size, pcm.size / 16)
        var worst = 0.0
        for (i in want.indices) worst = maxOf(worst, abs(pcm[16 * i] - want[i]).toDouble())
        assertTrue("worst difference $worst", worst < 2e-4)
    }

    private val MBELIB = floatArrayOf(
        0.000000f, 0.000000f, 0.000000f, 0.000000f, -0.003481f, -0.014309f, 0.001739f, -0.008510f, 0.010136f, -0.000570f,
        0.027807f, 0.023917f, -0.009933f, -0.017231f, -0.042264f, 0.005187f, 0.063468f, 0.124143f, 0.014374f, -0.073352f,
        -0.220146f, -0.041239f, 0.039577f, 0.220785f, 0.085725f, -0.016671f, -0.220421f, -0.151498f, -0.022999f, 0.168251f,
        0.150512f, 0.052294f, -0.088208f, -0.151684f, -0.051063f, -0.069077f, 0.103303f, 0.064613f, 0.203883f, 0.059497f,
        -0.036976f, -0.213716f, -0.155320f, -0.020920f, 0.228100f, 0.315382f, 0.101289f, -0.236767f, -0.565260f, -0.195085f,
        0.109217f, 0.580492f, 0.271419f, 0.012401f, -0.447321f, -0.308358f, -0.116938f, 0.387286f, 0.330683f, 0.174753f,
        -0.207190f, -0.306853f, -0.149620f, -0.062416f, 0.167190f, 0.094304f, 0.230960f, 0.009601f, -0.009520f, -0.254751f,
        -0.108656f, -0.100131f, 0.254286f, 0.258735f, 0.187512f, -0.195449f, -0.498014f, -0.274506f, 0.039892f, 0.524950f,
        0.316635f, 0.103086f, -0.413791f, -0.286745f, -0.158338f, 0.162747f, 0.028720f, -0.008160f, 0.005481f, -0.005763f,
        0.009325f, -0.021832f, -0.012739f, 0.030035f, 0.102789f, 0.044288f, -0.019383f, -0.039907f, -0.002452f, 0.031371f,
        0.032861f, 0.004038f, -0.049608f, -0.064797f, 0.035071f, 0.071588f, 0.023665f, -0.136169f, -0.075534f, 0.039548f,
        0.096132f, 0.061020f, -0.105628f, -0.072890f, 0.003073f, 0.154343f, 0.125227f, -0.147623f, -0.156672f, -0.073445f,
        0.259272f, 0.123959f, -0.110779f, -0.166196f, -0.093956f, 0.273191f, 0.164524f, -0.013135f, -0.344149f, -0.198490f,
        0.303503f, 0.209391f, 0.070951f, -0.373016f, -0.179758f, 0.201059f, 0.366123f, 0.195700f, -0.581186f, -0.202040f,
        0.103478f, 0.446954f, 0.221492f, -0.421133f, -0.289742f, -0.077043f, 0.582881f, 0.167084f, -0.316182f, -0.328188f,
        -0.127157f, 0.551620f, 0.192565f, -0.122202f, -0.483459f, -0.162354f, 0.481061f, 0.219607f, 0.024616f, -0.518705f,
        -0.164450f, 0.321915f, 0.363321f, 0.081427f, -0.659828f, -0.142873f, 0.213074f, 0.550582f, 0.193106f, -0.620401f,
        -0.291717f, 0.035859f, 0.726448f, 0.080212f, -0.485834f, -0.398988f, -0.080890f, 0.916796f, 0.193720f, -0.322810f,
        -0.685213f, -0.098289f, 0.767648f, 0.212971f, -0.058232f, -0.410304f, -0.035289f, -0.008331f, -0.032901f, -0.015518f,
        -0.037501f, -0.003571f, -0.039071f, -0.016374f, -0.026235f, 0.009750f, 0.008366f, -0.030778f, -0.005301f, 0.025388f,
        0.014113f, -0.012926f, -0.019666f, 0.013400f, 0.030798f, -0.015266f, 0.014062f, 0.026043f, 0.007791f, 0.047731f,
        0.009064f, 0.013145f, 0.011756f, 0.005646f, 0.024478f, 0.016804f, 0.044593f, 0.022099f, 0.088596f, 0.034267f,
        0.094082f, 0.023526f, 0.045726f, 0.005890f, -0.004665f, 0.031243f, -0.025911f, 0.058315f, -0.043712f, 0.052934f,
        -0.028514f, 0.029743f, 0.001676f, 0.012568f, 0.024926f, -0.016500f, 0.016938f, -0.004816f, -0.021616f, 0.022707f,
        0.005406f, -0.010066f, 0.004009f, 0.008417f, -0.030862f, -0.013983f, -0.029010f, -0.015673f, -0.010481f, 0.023231f,
        0.029342f, 0.036224f, 0.030453f, 0.001069f, -0.008152f, -0.050711f, -0.028555f, -0.018462f, 0.017065f, 0.057468f,
    )
}

/** IMBE 7200x4400 frames as an encoder would put them on air, for the decoder tests. */
internal object ImbeFrames {
    // dsd p25p1_const.h (ISC): where each dibit's high (W, X) and low (Y, Z) bit sit in the eight code words.
    private val iw = intArrayOf(0, 2, 4, 1, 3, 5, 0, 2, 4, 1, 3, 6, 0, 2, 4, 1, 3, 6, 0, 2, 4, 1, 3, 6, 0, 2, 4, 1, 3, 6, 0, 2, 4, 1, 3, 6, 0, 2, 5, 1, 3, 6, 0, 2, 5, 1, 3, 6, 0, 2, 5, 1, 3, 7, 0, 2, 5, 1, 3, 7, 0, 2, 5, 1, 4, 7, 0, 3, 5, 2, 4, 7)
    private val ix = intArrayOf(22, 20, 10, 20, 18, 0, 20, 18, 8, 18, 16, 13, 18, 16, 6, 16, 14, 11, 16, 14, 4, 14, 12, 9, 14, 12, 2, 12, 10, 7, 12, 10, 0, 10, 8, 5, 10, 8, 13, 8, 6, 3, 8, 6, 11, 6, 4, 1, 6, 4, 9, 4, 2, 6, 4, 2, 7, 2, 0, 4, 2, 0, 5, 0, 13, 2, 0, 21, 3, 21, 11, 0)
    private val iy = intArrayOf(1, 3, 5, 0, 2, 4, 1, 3, 6, 0, 2, 4, 1, 3, 6, 0, 2, 4, 1, 3, 6, 0, 2, 4, 1, 3, 6, 0, 2, 4, 1, 3, 6, 0, 2, 5, 1, 3, 6, 0, 2, 5, 1, 3, 6, 0, 2, 5, 1, 3, 6, 0, 2, 5, 1, 3, 7, 0, 2, 5, 1, 4, 7, 0, 3, 5, 2, 4, 7, 1, 3, 5)
    private val iz = intArrayOf(21, 19, 1, 21, 19, 9, 19, 17, 14, 19, 17, 7, 17, 15, 12, 17, 15, 5, 15, 13, 10, 15, 13, 3, 13, 11, 8, 13, 11, 1, 11, 9, 6, 11, 9, 14, 9, 7, 4, 9, 7, 12, 7, 5, 2, 7, 5, 10, 5, 3, 0, 5, 3, 8, 3, 1, 5, 3, 1, 6, 1, 14, 3, 1, 22, 4, 22, 12, 1, 22, 20, 2)
    // mbelib ecc_const.h: the parity checks of Hamming (15,11).
    private val hammingGen = intArrayOf(0x7f08, 0x78e4, 0x66d2, 0x55b1)

    /** The fundamental (radians per sample) and harmonic count of pitch index [b0], as the standard defines them. */
    fun w0(b0: Int) = 4 * PI / (b0 + 39.5)
    fun harmonics(b0: Int) = floor(0.9254 * floor(PI / w0(b0).toFloat() + 0.25)).toInt()

    fun setB0(d: IntArray, b0: Int) {
        for (i in 0 until 6) d[i] = (b0 shr (7 - i)) and 1
        d[85] = (b0 shr 1) and 1; d[86] = b0 and 1
    }

    /**
     * 88 parameter bits with the pitch index [b0], every voicing decision [vuv], the gain index [b2], the rest [rest].
     * The bits after b0's six highest are spread by priority over b1 to bL+1: mbelib's table (bo) says where.
     */
    fun params(b0: Int, vuv: Int, b2: Int, rest: Random): IntArray {
        val d = IntArray(88) { rest.nextInt(2) }
        setB0(d, b0)
        d[87] = 0
        val l9 = harmonics(b0) - 9
        for (i in 6 until 85) {
            val m = ImbeTables.bo[(l9 * 79 + i - 6) * 2]
            val bit = ImbeTables.bo[(l9 * 79 + i - 6) * 2 + 1]
            if (m == 1) d[i] = vuv
            if (m == 2) d[i] = (b2 shr bit) and 1
        }
        return d
    }

    private fun hamming(data11: Int): Int {
        for (p in 0 until 16) {
            val cw = (data11 shl 4) or p
            if (hammingGen.all { Integer.bitCount(cw and it) % 2 == 0 }) return cw
        }
        error("no parity")
    }

    /** The 144 bits on air (each dibit's high bit first) for the 88 parameter bits [d]. */
    fun frame(d: IntArray): IntArray {
        val fr = Array(8) { IntArray(23) }
        fun word(from: Int, n: Int): Int { var v = 0; for (i in from until from + n) v = (v shl 1) or d[i]; return v }
        val u0 = word(0, 12)
        for (c in 0 until 4) { val cw = AmbeFrames.golay(word(12 * c, 12)); for (k in 0 until 23) fr[c][k] = (cw shr k) and 1 }
        for (c in 0 until 3) { val cw = hamming(word(48 + 11 * c, 11)); for (k in 0 until 15) fr[4 + c][k] = (cw shr k) and 1 }
        val u7 = word(81, 7)
        for (k in 0 until 7) fr[7][k] = (u7 shr k) and 1
        // Code words 1 to 6 are sent modulated by a sequence seeded from the first one's data.
        val pr = IntArray(115)
        pr[0] = 16 * u0
        for (i in 1 until 115) pr[i] = (173 * pr[i - 1] + 13849) % 65536
        for (i in 1 until 115) pr[i] = pr[i] / 32768
        var k = 1
        for (c in 1 until 4) for (j in 22 downTo 0) fr[c][j] = fr[c][j] xor pr[k++]
        for (c in 4 until 7) for (j in 14 downTo 0) fr[c][j] = fr[c][j] xor pr[k++]
        val bits = IntArray(144)
        for (j in 0 until 72) { bits[2 * j] = fr[iw[j]][ix[j]]; bits[2 * j + 1] = fr[iy[j]][iz[j]] }
        return bits
    }

    /** Where code word [cw]'s bits are on air, its data bits first (the highest), then its parity. */
    fun positions(cw: Int): List<Int> {
        val at = HashMap<Int, Int>()
        for (j in 0 until 72) {
            if (iw[j] == cw) at[ix[j]] = 2 * j
            if (iy[j] == cw) at[iz[j]] = 2 * j + 1
        }
        return at.keys.sortedDescending().map { at.getValue(it) }
    }

    /** The frames of the mbelib known answer. */
    fun knownAnswerFrames(): List<IntArray> {
        val a = frame(params(60, 1, 40, Random(11)))
        val b = frame(params(100, 1, 28, Random(12)))
        val bad = b.copyOf()
        for (cw in 1..3) for (j in positions(cw).take(2)) bad[j] = bad[j] xor 1
        val varied = List(8) { frame(params(30, 1, 35 + it % 3, Random(20 + it))) }
        return List(8) { a } + List(6) { b } + List(2) { bad } + List(2) { b } + varied
    }
}
