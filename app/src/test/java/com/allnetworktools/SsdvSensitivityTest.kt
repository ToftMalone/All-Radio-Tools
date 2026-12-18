package com.allnetworktools

import com.allnetworktools.data.sdr.Ssdv
import com.allnetworktools.data.sdr.SsdvReceiver
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SsdvSensitivityTest {
    private val w = 128
    private val h = 96
    private val picture = IntArray(w * h) { i -> val x = i % w; val y = i / w; (0xFF shl 24) or (((x * 37) xor (y * 11)) and 255 shl 16) or ((y * 2) shl 8) or ((x * y) and 255) }

    /** The packets of one picture at [baud], each burst with Gaussian noise [sigma] (tones 0.3): how many are read. */
    private fun run(baud: Int, sigma: Double, seed: Long, noiseFirst: Double = 0.0, shift: Double = 800.0, centre: Double = 1500.0, carrier: Double = 0.0, carrierHz: Double = 0.0): Pair<Int, Int> {
        val pk = Ssdv.encode("F4ABC", 3, w, h, picture, quality = 4)
        val rnd = java.util.Random(seed)
        var ok = 0
        val rx = SsdvReceiver { p, i -> if (i.callsign == "F4ABC") ok++ }
        var t = 0L
        fun spur(re: FloatArray, im: FloatArray) {
            for (k in re.indices) {
                val ph = 2 * Math.PI * carrierHz * t++ / 12_000
                re[k] += (carrier * Math.cos(ph)).toFloat(); im[k] += (carrier * Math.sin(ph)).toFloat()
            }
        }
        if (noiseFirst > 0) {
            val n = (noiseFirst * 12_000).toInt()
            rx.feed(FloatArray(n) { (sigma * rnd.nextGaussian()).toFloat() }, FloatArray(n) { (sigma * rnd.nextGaussian()).toFloat() }, n)
        }
        for (p in pk) {
            val (re, im) = SsdvReceiver.modulate(p, baud, shift, centre)
            for (k in re.indices) { re[k] += (sigma * rnd.nextGaussian()).toFloat(); im[k] += (sigma * rnd.nextGaussian()).toFloat() }
            spur(re, im)
            rx.feed(re, im, re.size)
        }
        return ok to pk.size
    }

    /**
     * 17 packets per picture, tones 0.3 against Gaussian noise. The discriminator alone, its trackers thrown by every
     * click, read none of them at sigma 0.02 already (it read them only noise-free); the tone filters read all 17 at 0.2
     * at 300 and 600 baud, and 15 and 13 at 0.3 at 300 baud.
     */
    @Test fun toneFiltersReadWeakPackets() {
        for (baud in listOf(300, 600)) for (seed in 1L..2L) assertTrue("$baud", run(baud, 0.2, seed).first >= 15)
        assertTrue(run(300, 0.3, 1).first >= 10)
        // Other shifts and places, and after noise alone.
        assertEquals(17, run(300, 0.15, 3, shift = 450.0, centre = -700.0).first)
        assertTrue(run(600, 0.15, 4, shift = 1000.0, centre = 3000.0).first >= 15)
        assertTrue(run(600, 0.15, 5, noiseFirst = 3.0).first >= 15)
    }

    /**
     * A steady carrier in the passband (a spur, another station's carrier) is a narrower line than either FSK tone,
     * even a weaker one: the tones are the two lines that alternate, not the strongest one.
     */
    @Test fun steadyCarrierIsNotATone() {
        assertTrue(run(300, 0.1, 6, carrier = 0.15, carrierHz = -200.0).first >= 15)
        assertTrue(run(300, 0.1, 7, carrier = 0.3, carrierHz = 2_500.0).first >= 15)
        assertTrue(run(600, 0.1, 8, carrier = 0.3, carrierHz = 500.0).first >= 15)
    }

    /**
     * A second, stronger FSK signal for a second in the middle of some packets: the tones followed are not given up
     * for it while a packet is being read, which would lose that packet.
     */
    @Test fun aPassingBurstDoesNotEndThePacket() {
        val pk = Ssdv.encode("F4ABC", 3, w, h, picture, quality = 4)
        val rnd = java.util.Random(9)
        var ok = 0
        val rx = SsdvReceiver { _, i -> if (i.callsign == "F4ABC") ok++ }
        val other = SsdvReceiver.modulate(ByteArray(80) { rnd.nextInt(256).toByte() }, 300, 600.0, -2_200.0, lead = 0.0)
        for ((n, p) in pk.withIndex()) {
            val (re, im) = SsdvReceiver.modulate(p, 300)
            for (k in re.indices) { re[k] += (0.05 * rnd.nextGaussian()).toFloat(); im[k] += (0.05 * rnd.nextGaussian()).toFloat() }
            if (n % 3 == 1) for (k in 0 until 12_000) {
                val at = re.size / 2 + k
                re[at] += 2 * other.first[k]; im[at] += 2 * other.second[k]
            }
            rx.feed(re, im, re.size)
        }
        assertTrue("$ok", ok >= 16)
    }

    /** A strong signal is read as before, whatever its shift: 1200 baud with an 800 Hz shift shows no two lines. */
    @Test fun strongSignalsOfAnyShift() {
        assertTrue(run(1200, 0.0, 1).first >= 16)
        assertEquals(17, run(600, 0.0, 1).first)
    }

    @Test fun noiseGivesNothing() {
        val rnd = java.util.Random(8)
        var got = 0
        val rx = SsdvReceiver { _, _ -> got++ }
        val re = FloatArray(12_000); val im = FloatArray(12_000)
        repeat(120) {
            for (i in re.indices) { re[i] = (0.3 * rnd.nextGaussian()).toFloat(); im[i] = (0.3 * rnd.nextGaussian()).toFloat() }
            rx.feed(re, im, re.size)
        }
        assertEquals(0, got)
    }
}
