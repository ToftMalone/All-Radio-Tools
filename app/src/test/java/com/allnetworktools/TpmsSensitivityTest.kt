package com.allnetworktools

import com.allnetworktools.data.sdr.TpmsBits
import com.allnetworktools.data.sdr.TpmsDemodulator
import com.allnetworktools.data.sdr.TpmsReading
import java.util.Random
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TpmsSensitivityTest {
    private fun bitsOf(hex: String, n: Int = hex.length * 4) = TpmsBits.pattern(hex, n).toList()
    private fun bitsOf(b: IntArray, n: Int = b.size * 8) = (0 until n).map { ((b[it / 8] shr (7 - it % 8)) and 1).toByte() }
    private fun manchester(bits: List<Byte>) = bits.flatMap { listOf((1 - it).toByte(), it) }

    private fun renaultRaw(): List<Byte> {
        val b = intArrayOf(0xd1, 0x2c, 0x44, 0x56, 0x34, 0x12, 0xff, 0xff, 0)
        b[8] = TpmsBits.crc8(b, 8, 0x07, 0x00)
        return bitsOf("aaaaaaaa") + bitsOf("aaa9") + manchester(bitsOf(b)) + bitsOf("7e00")
    }

    /** FSK ±[devHz] at 250 kS/s, [offHz] off centre, amplitude 1, Gaussian noise [sigma] a component. */
    private fun fsk(raw: List<Byte>, bitUs: Double, sigma: Double, seed: Long, offHz: Double = 10_000.0, devHz: Double = 40_000.0): Pair<FloatArray, FloatArray> {
        val rate = 250_000.0
        val rnd = Random(seed)
        val spb = rate * bitUs / 1e6
        val gap = 6000
        val n = gap * 2 + (raw.size * spb).roundToInt()
        val re = FloatArray(n)
        val im = FloatArray(n)
        var ph = rnd.nextDouble() * 6.28
        for (i in 0 until n) {
            val k = i - gap
            if (k >= 0 && k < raw.size * spb) {
                val bit = raw[(k / spb).toInt().coerceAtMost(raw.size - 1)].toInt()
                ph += 2 * PI * (offHz + if (bit == 1) devHz else -devHz) / rate
                re[i] = cos(ph).toFloat(); im[i] = sin(ph).toFloat()
            }
            re[i] += (rnd.nextGaussian() * sigma).toFloat()
            im[i] += (rnd.nextGaussian() * sigma).toFloat()
        }
        return re to im
    }

    private fun run(re: FloatArray, im: FloatArray): List<TpmsReading> {
        val out = ArrayList<TpmsReading>()
        val demod = TpmsDemodulator { out += it }
        var i = 0
        while (i < re.size) { val k = minOf(4096, re.size - i); demod.feed(re.copyOfRange(i, i + k), im.copyOfRange(i, i + k), k); i += k }
        return out
    }

    private fun rate(sigma: Double, trials: Int = 20): Int = (0 until trials).count { t ->
        val (re, im) = fsk(renaultRaw(), 52.0, sigma, 300L + t)
        run(re, im).any { it.id == "123456" }
    }

    /*
     * Gaussian noise of [sigma] a component on a carrier of 1, at 250 kS/s. Before the slower, lower squelch, the
     * smoothed discriminator and the tone filters, half the packets were lost at 0.24 (9.4 dB a sample) and none came
     * in at 0.3; now 17 of 20 come in at 0.55 and half at 0.6, some 8 dB weaker.
     */
    @Test fun weakFskSensorIsHeard() {
        val n = rate(0.5)
        assertTrue("$n of 20 at 0.5", n >= 16)
    }

    @Test fun strongSensorStillHeard() {
        assertEquals(20, rate(0.05))
    }

    /** 20 s of noise as loud as the weak sensor: the squelch stays shut and nothing is read. */
    @Test fun noiseAloneGivesNothing() {
        val rnd = Random(1)
        val got = ArrayList<TpmsReading>()
        val demod = TpmsDemodulator { got += it }
        val re = FloatArray(4096); val im = FloatArray(4096)
        repeat(250_000 * 20 / 4096) {
            for (k in 0 until 4096) { re[k] = (rnd.nextGaussian() * 0.5).toFloat(); im[k] = (rnd.nextGaussian() * 0.5).toFloat() }
            demod.feed(re, im, 4096)
        }
        assertTrue(got.toString(), got.isEmpty())
        assertTrue("${demod.bursts} bursts", demod.bursts <= 2)
    }

    /** Random FSK bits, as weak as the weak sensor, read through every pass: no reading. */
    @Test fun randomBitsGiveNothing() {
        val rnd = Random(4)
        for (t in 0 until 20) {
            val raw = List(600) { rnd.nextInt(2).toByte() }
            val (re, im) = fsk(raw, 52.0, 0.5, 700L + t)
            assertTrue(run(re, im).isEmpty())
        }
    }
}
