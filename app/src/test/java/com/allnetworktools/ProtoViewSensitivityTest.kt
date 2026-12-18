package com.allnetworktools

import com.allnetworktools.data.sdr.PulseBurst
import com.allnetworktools.data.sdr.PulseCoding
import com.allnetworktools.data.sdr.PulseReceiver
import java.util.Random
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ProtoViewSensitivityTest {
    private val code = "101100111000111100001010"

    /** An EV1527-style remote: 1 = 3 units high + 1 low, 0 = 1 + 3, frames cut by a 1-unit pulse and a long gap. */
    private fun pwm(reps: Int, unit: Int = 350): IntArray {
        val p = ArrayList<Int>()
        repeat(reps) { r ->
            for (c in code) { if (c == '1') { p += 3 * unit; p += unit } else { p += unit; p += 3 * unit } }
            p += unit
            if (r < reps - 1) p += 31 * unit
        }
        return p.toIntArray()
    }

    private fun bursts(sigma: Float, seed: Long, unit: Int = 350): List<PulseBurst> {
        val (re, im) = PulseReceiver.burst(pwm(3, unit), 0.5f)
        val r = Random(seed)
        for (k in re.indices) { re[k] += sigma * r.nextGaussian().toFloat(); im[k] += sigma * r.nextGaussian().toFloat() }
        val got = ArrayList<PulseBurst>()
        PulseReceiver(433_920_000L, clock = { 0L }) { got += it }.samples(re, im, re.size)
        return got
    }

    private fun good(sigma: Float, trials: Int = 20): Int = (0 until trials).count { t ->
        val got = bursts(sigma, 50L + t)
        got.size == 1 && got[0].coding == PulseCoding.Pwm && got[0].bits.startsWith(code)
    }

    /*
     * A carrier of 0.5 in Gaussian noise of sigma a component, at 250 kS/s. With the power over 20 µs held 9 dB over the
     * floor, 6 of 20 bursts were read whole at 0.12 and none at 0.14; over 64 µs and 4.8 dB, all of them up to 0.18.
     */
    @Test fun weakRemoteIsRead() {
        val n = good(0.18f)
        assertTrue("$n of 20 at 0.18", n >= 18)
    }

    /** The longer average stretches no pulse: the ramp it adds at each edge is taken back. */
    @Test fun pulseLengthsStayTrue() {
        for (unit in listOf(350, 120)) {
            val b = bursts(0.01f, 5, unit).single()
            assertEquals(PulseCoding.Pwm, b.coding)
            assertTrue(b.bits, b.bits.startsWith(code))
            val want = pwm(1, unit)
            for (k in 0 until 40) assertTrue("unit $unit, pulse $k: ${b.pulses[k]} for ${want[k]}", abs(b.pulses[k] - want[k]) <= 12)
        }
    }

    /** 20 s of noise: no burst. */
    @Test fun noiseAloneGivesNothing() {
        val got = ArrayList<PulseBurst>()
        val rx = PulseReceiver(433_920_000L, clock = { 0L }) { got += it }
        val r = Random(9)
        val re = FloatArray(25_000); val im = FloatArray(25_000)
        repeat(200) {
            for (k in re.indices) { re[k] = 0.2f * r.nextGaussian().toFloat(); im[k] = 0.2f * r.nextGaussian().toFloat() }
            rx.samples(re, im, re.size)
        }
        assertTrue(got.toString(), got.isEmpty())
    }
}
