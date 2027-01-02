package com.allnetworktools

import com.allnetworktools.data.sdr.Ax25Frame
import com.allnetworktools.data.sdr.Cubesat
import com.allnetworktools.data.sdr.CubesatReceiver
import java.util.Random
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CubesatSensitivityTest {
    private fun addr(call: String, ssid: Int, last: Boolean): ByteArray {
        val c = call.padEnd(6, ' ')
        return ByteArray(7) { if (it < 6) (c[it].code shl 1).toByte() else (0x60 or (ssid shl 1) or (if (last) 1 else 0)).toByte() }
    }

    private val frame = addr("CQ", 0, false) + addr("RS0ISS", 0, true) + byteArrayOf(0x03, 0xF0.toByte()) + ("T#" + "0123456789ABCDEF".repeat(6)).toByteArray()

    /** [silence]: nothing is sent before and after the frame, instead of a bare carrier. */
    private fun fm(dev: DoubleArray, doppler: Double, noise: Double, seed: Long, silence: Boolean = false): Pair<FloatArray, FloatArray> {
        val rnd = Random(seed)
        val lead = if (silence) 50_000 else 20_000
        val n = dev.size + 2 * lead
        val re = FloatArray(n); val im = FloatArray(n)
        var ph = 0.0
        for (i in 0 until n) {
            val on = i in lead until lead + dev.size
            ph += 2 * PI * (doppler + (if (on) dev[i - lead] else 0.0)) / 500_000.0
            val a = if (on || !silence) 1 else 0
            re[i] = (a * cos(ph) + noise * rnd.nextGaussian()).toFloat(); im[i] = (a * sin(ph) + noise * rnd.nextGaussian()).toFloat()
        }
        return re to im
    }

    private fun receive(sig: Pair<FloatArray, FloatArray>): List<Ax25Frame> {
        val got = ArrayList<Ax25Frame>()
        val rx = CubesatReceiver(Cubesat.Mode.G3ruh9600) { got += it }
        rx.dopplerHz = 8_000.0
        val (re, im) = sig
        var o = 0
        while (o < re.size) { val k = minOf(32768, re.size - o); rx.feedFloat(re.copyOfRange(o, o + k), im.copyOfRange(o, o + k), k); o += k }
        return got
    }

    private fun g3ruh(f: ByteArray, ppm: Double, shape: Double = 0.5): DoubleArray {
        val air = Cubesat.nrzi(Cubesat.scramble(Cubesat.hdlcBits(listOf(f))))
        val spb = 500_000.0 / (9600 * (1 + ppm * 1e-6))
        val n = (air.size * spb).toInt()
        val raw = DoubleArray(n) { if (air[(it / spb).toInt()] == 1) 3000.0 else -3000.0 }
        val w = (spb * shape).toInt()
        var acc = 0.0
        return DoubleArray(n) { i -> acc += raw[i] - (if (i >= w) raw[i - w] else 0.0); acc / minOf(i + 1, w) }
    }

    private fun heard(noise: Double, ppm: Double, trials: Int, shape: Double = 0.5): Pair<Int, Int> {
        var ok = 0; var bad = 0
        for (seed in 1L..trials) {
            val got = receive(fm(g3ruh(frame, ppm, shape), 8_000.0, noise, seed))
            bad += got.count { !(it.src == "RS0ISS" && String(it.info).startsWith("T#0123")) }
            if (got.any { it.src == "RS0ISS" }) ok++
        }
        return ok to bad
    }

    /**
     * The level averaged over a whole bit (5 samples at 50 kS/s) instead of 0.6 of one: the discriminator's noise, strong
     * at high frequencies, is cut further. 30 frames, sender 100 ppm off: at noise 1.1, 14 read before, 29 now; at 1.2,
     * 4 before, 22 now; with pulses shaped over a whole bit (more overlap between bits) at 1.0, 4 before, 30 now.
     */
    @Test fun wholeBitAverageReadsWeakerFrames() {
        val (a, badA) = heard(1.2, 100.0, 30)
        assertEquals(0, badA)
        assertTrue("$a of 30", a >= 15)
        val (b, badB) = heard(1.0, 100.0, 30, shape = 1.0)
        assertEquals(0, badB)
        assertTrue("$b of 30", b >= 25)
    }

    @Test fun noiseGivesNothing() {
        val rnd = Random(11)
        val got = ArrayList<Ax25Frame>()
        val rx = CubesatReceiver(Cubesat.Mode.G3ruh9600) { got += it }
        val re = FloatArray(32768); val im = FloatArray(32768)
        repeat(150) {
            for (i in re.indices) { re[i] = rnd.nextGaussian().toFloat(); im[i] = rnd.nextGaussian().toFloat() }
            rx.feedFloat(re, im, re.size)
        }
        assertEquals(0, got.size)
    }

    /**
     * Frames read by following the signal's phase, each burst by itself, on tune and with the radio 20 ppm off (8.7 kHz at 437 MHz). The
     * noise, 2.2, is 7.3 dB per bit in this model: the discriminator read none of 30 in any of the three.
     */
    @Test fun burstsByTheirPhase() {
        for (off in doubleArrayOf(0.0, 8_700.0, -8_700.0)) {
            var ok = 0
            for (seed in 1L..30) {
                val got = receive(fm(g3ruh(frame, 50.0), 8_000.0 + off, 2.2, seed, silence = true))
                assertTrue("a wrong frame", got.all { it.src == "RS0ISS" && it.info.contentEquals(frame.copyOfRange(16, frame.size)) })
                assertTrue("a frame handed over twice", got.size <= 1)
                ok += got.size
            }
            assertTrue("$off Hz off: $ok of 30", ok >= 22)
        }
    }

    /** Two minutes of noise that rises by 3 dB now and then, which the burst reader takes for signals: nothing comes out. */
    @Test fun noiseBurstsGiveNothing() {
        val rnd = Random(12)
        var frames = 0
        val rx = com.allnetworktools.data.sdr.G3ruhBurstReader { _, _ -> frames++ }
        val re = FloatArray(5_000); val im = FloatArray(5_000)
        repeat(1_200) { k ->
            val loud = if (k % 8 < 5) 1.41f else 1f
            for (i in re.indices) { re[i] = loud * rnd.nextGaussian().toFloat(); im[i] = loud * rnd.nextGaussian().toFloat() }
            rx.feed(re, im, re.size)
        }
        assertEquals(0, frames)
    }
}
