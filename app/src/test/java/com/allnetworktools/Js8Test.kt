package com.allnetworktools

import com.allnetworktools.data.sdr.Js8
import com.allnetworktools.data.sdr.Osd
import com.allnetworktools.data.sdr.WefaxSignal
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class Js8Test {
    @Test fun codeRoundTrip() {
        val b = Js8.frameBits(Js8.packHeartbeat("F4ABC", "JN18"), 3)
        assertTrue(Js8.checkCrc(b))
        val cw = Js8.encode174(b)
        val llr = FloatArray(174) { if (cw[it] == 1) 4f else -4f }
        for (i in 0 until 174 step 13) llr[i] = -llr[i] * 0.3f
        for (c in Js8.CODE.checks) assertEquals(0, c.sumOf { cw[it] } % 2)
        val dec = IntArray(174)
        Osd(174, Js8.CODE.words).decode(llr, dec)
        assertTrue(dec.copyOfRange(87, 174).contentEquals(b))
    }

    @Test fun messagesUnpack() {
        assertEquals("F4ABC: @HB HEARTBEAT JN18", Js8.unpack(Js8.packHeartbeat("F4ABC", "JN18"), 0)!!.text)
        assertEquals("F4ABC: @ALLCALL CQ CQ CQ JN18", Js8.unpack(Js8.packHeartbeat("F4ABC", "JN18", 0), 0)!!.text)
        assertEquals("F4ABC: KN4CRD SNR -12", Js8.unpack(Js8.packDirected("F4ABC", "KN4CRD", 25, -12), 0)!!.text)
        assertEquals("HELLO PARIS", Js8.unpack(Js8.packData("HELLO PARIS"), 0)!!.text)
    }

    @Test fun slotDecodes() {
        val a = Js8.frameBits(Js8.packHeartbeat("F4ABC", "JN18", 0), 3)
        val b = Js8.frameBits(Js8.packDirected("DL1XYZ", "F4ABC", 25, 5), 3)
        val (r1, i1) = Js8.modulate(a, 1_200.0)
        val (r2, i2) = Js8.modulate(b, 1_650.0, startS = 0.9)
        val re = FloatArray(r1.size) { r1[it] * 0.3f + r2[it] * 0.2f }
        val im = FloatArray(r1.size) { i1[it] * 0.3f + i2[it] * 0.2f }
        WefaxSignal.noisy(re, im, 0.5f)
        val got = Js8.decode(re, im, re.size)
        val texts = got.map { it.text }
        assertTrue(texts.toString(), "F4ABC: @ALLCALL CQ CQ CQ JN18" in texts)
        assertTrue(texts.toString(), "DL1XYZ: F4ABC SNR +05" in texts)
        assertEquals(1_200f, got.first { it.from == "F4ABC" }.freqHz, 7f)
    }

    /** A heartbeat at [snrDb] in 2.5 kHz, random frequency and start. */
    private fun weak(snrDb: Double, t: Int, r: java.util.Random): Pair<FloatArray, FloatArray> {
        val (re, im) = Js8.modulate(Js8.frameBits(Js8.packHeartbeat("F4ABC", "JN18"), 0), 400.0 + r.nextDouble() * 2000.0, 0.2 + r.nextDouble() * 1.2)
        val rnd = java.util.Random(5000L + t)
        val amp = Math.sqrt((2500.0 / 12000.0) * Math.pow(10.0, snrDb / 10.0)).toFloat()
        for (i in re.indices) { re[i] = re[i] * amp + (rnd.nextGaussian() * Math.sqrt(0.5)).toFloat(); im[i] = im[i] * amp + (rnd.nextGaussian() * Math.sqrt(0.5)).toFloat() }
        return re to im
    }

    /** −21.5 dB: 11 of these 12 heartbeats are read, where belief propagation on the tones' sizes reads 2. */
    @Test fun decodesWeakFrames() {
        val r = java.util.Random(44)
        var ok = 0
        repeat(12) { t ->
            val (re, im) = weak(-21.5, t, r)
            val got = Js8.decode(re, im, re.size)
            assertTrue("false ${got.map { it.text }}", got.all { it.from == "F4ABC" })
            if (got.isNotEmpty()) ok++
        }
        println("JS8 at -21.5 dB: $ok of 12")
        assertTrue("$ok of 12", ok >= 9)
    }

    @Test fun noiseDecodesNothing() {
        for (seed in 300L..315L) {
            val rnd = java.util.Random(seed)
            val re = FloatArray(15 * 12_000) { (rnd.nextGaussian() * Math.sqrt(0.5)).toFloat() }
            val im = FloatArray(re.size) { (rnd.nextGaussian() * Math.sqrt(0.5)).toFloat() }
            assertTrue(Js8.decode(re, im, re.size).isEmpty())
        }
    }
}
