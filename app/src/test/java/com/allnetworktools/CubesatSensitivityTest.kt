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

    private fun fm(dev: DoubleArray, doppler: Double, noise: Double, seed: Long): Pair<FloatArray, FloatArray> {
        val rnd = Random(seed)
        val n = dev.size + 40_000
        val re = FloatArray(n); val im = FloatArray(n)
        var ph = 0.0
        for (i in 0 until n) {
            ph += 2 * PI * (doppler + (if (i in 20_000 until 20_000 + dev.size) dev[i - 20_000] else 0.0)) / 500_000.0
            re[i] = (cos(ph) + noise * rnd.nextGaussian()).toFloat(); im[i] = (sin(ph) + noise * rnd.nextGaussian()).toFloat()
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
}
