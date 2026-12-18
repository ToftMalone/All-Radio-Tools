package com.allnetworktools

import com.allnetworktools.data.sdr.Horus
import com.allnetworktools.data.sdr.HorusDemodulator
import com.allnetworktools.data.sdr.HorusPacket
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HorusSensitivityTest {
    /** [frames] v2 frames with their preamble, 4FSK at 10 kS/s, Gaussian noise of [sigma] per component (tone amplitude 1). */
    private fun run(frames: Int, sigma: Double, seed: Long): List<HorusPacket> {
        val fs = 10_000.0
        val bits = ArrayList<Int>()
        fun bytes(b: ByteArray) { for (x in b) for (k in 7 downTo 0) bits += (x.toInt() shr k) and 1 }
        for (s in 1..frames) {
            repeat(8) { bytes(byteArrayOf(0x1B)) }
            bytes(Horus.encodeFrame(Horus.build(256, s, 48.1, -1.7, 12_000 + s, 30, 9, -20, 3.0, true)))
        }
        repeat(8) { bytes(byteArrayOf(0x1B)) }
        val syms = bits.chunked(2).map { (it[0] shl 1) or it[1] }
        val rnd = java.util.Random(seed)
        val spb = (fs / 100).toInt()
        val lead = 40_000
        val n = lead + syms.size * spb
        val re = FloatArray(n); val im = FloatArray(n)
        var ph = 0.0
        for (i in 0 until n) {
            val j = i - lead
            val s = if (j < 0) (j / spb) and 3 else syms[j / spb]
            ph += 2 * PI * (-400.0 + s * 270.0) / fs
            re[i] = (cos(ph) + sigma * rnd.nextGaussian()).toFloat(); im[i] = (sin(ph) + sigma * rnd.nextGaussian()).toFloat()
        }
        val got = ArrayList<HorusPacket>()
        val d = HorusDemodulator(fs) { got += it }
        var i = 0
        while (i < n) { val k = minOf(2000, n - i); d.feed(re.copyOfRange(i, i + k), im.copyOfRange(i, i + k), k); i += k }
        return got
    }

    /**
     * At 3.2 (Es/N0 about 6.9 dB) hard Golay decoding read 11 of these 60 frames, at 2.8 47; the soft (Chase) decoding
     * reads 34 and 59: about 1 dB further.
     */
    @Test fun softGolayReadsWeakerFrames() {
        var ok = 0; var bad = 0
        for (seed in 1L..3L) { val g = run(20, 3.2, seed); ok += g.count { it.lat in 48.09..48.11 }; bad += g.count { it.lat !in 48.09..48.11 } }
        assertEquals(0, bad)
        assertTrue("$ok of 60", ok >= 28)
    }

    /** Errors on the bits marked weak: a few are mended either way, forty only by the soft decoding. */
    @Test fun softDecodeMendsFiveErrorsOnWeakBits() {
        val p = Horus.build(7, 1234, 48.8566, 2.3522, 23_456, 42, 9, -31, 3.1, true)
        val f = Horus.encodeFrame(p)
        val body = f.copyOfRange(2, f.size)
        val rel = FloatArray(body.size * 8) { 1f }
        // Bits flipped at MSB-first positions of the body, and marked weak.
        val rnd = java.util.Random(5)
        val flips = (0 until 9).map { rnd.nextInt(body.size * 8) }.distinct().take(5)
        for (i in flips) { body[i / 8] = (body[i / 8].toInt() xor (0x80 ushr (i % 8))).toByte(); rel[i] = 0.1f }
        assertNotNull(Horus.parse(Horus.decodeFrameSoft(body, rel, p.size).first))
        // Forty weak errors: hard decoding fails (some words take four or more), soft still reads it.
        val body2 = f.copyOfRange(2, f.size)
        val rel2 = FloatArray(body2.size * 8) { 1f }
        val many = (0 until 200).map { rnd.nextInt(body2.size * 8) }.distinct().take(40)
        for (i in many) { body2[i / 8] = (body2[i / 8].toInt() xor (0x80 ushr (i % 8))).toByte(); rel2[i] = 0.1f }
        assertNull(Horus.parse(Horus.decodeFrame(body2, p.size).first))
        val soft = Horus.parse(Horus.decodeFrameSoft(body2, rel2, p.size).first)
        assertNotNull(soft)
        assertEquals(48.8566, soft!!.lat, 1e-4)
    }

    /** Two minutes of noise alone: no packet. */
    @Test fun noiseGivesNothing() {
        val fs = 10_000.0
        val rnd = java.util.Random(77)
        val got = ArrayList<HorusPacket>()
        val d = HorusDemodulator(fs) { got += it }
        val re = FloatArray(2000); val im = FloatArray(2000)
        repeat(600) {
            for (i in 0 until 2000) { re[i] = rnd.nextGaussian().toFloat(); im[i] = rnd.nextGaussian().toFloat() }
            d.feed(re, im, 2000)
        }
        assertEquals(emptyList<HorusPacket>(), got)
    }
}
