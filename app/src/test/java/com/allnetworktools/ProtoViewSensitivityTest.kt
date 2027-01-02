package com.allnetworktools

import com.allnetworktools.data.sdr.PulseBurst
import com.allnetworktools.data.sdr.PulseCoding
import com.allnetworktools.data.sdr.PulseReceiver
import java.util.Random
import java.util.concurrent.Executor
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

    /** What is shown of the remote sent [reps] times at [dbHz] of C/N0, from the radio's bytes, its crystal 20 ppm off. */
    private fun shown(dbHz: Double, seed: Long, reps: Int = 4, weak: Boolean = true): List<PulseBurst> {
        val got = ArrayList<PulseBurst>()
        val rx = PulseReceiver(433_920_000L, clock = { 0L }, weak = if (weak) Executor { it.run() } else null) { got += it }
        val air = SensorAir(dbHz, 508_700.0, seed) { b, n -> rx.feed(b, n) }
        air.silence(60_000.0)
        pwm(reps).forEachIndexed { i, us -> air.send(us.toDouble(), i % 2 == 0) }
        air.silence(400_000.0); air.flush()
        return got
    }

    private fun right(b: List<PulseBurst>) = b.size == 1 && b[0].coding == PulseCoding.Pwm && b[0].bits.startsWith(code)

    /*
     * Half the bursts shown whole at 58.5 dB-Hz before, under which pieces of them came and then nothing; found as a narrow line
     * and its rows added up, half at 45. In between, where the threshold sees a pulse here and there, one burst and no pieces.
     */
    @Test fun weakRowsAreAddedUp() {
        for (dbHz in doubleArrayOf(47.0, 50.0, 55.0, 57.0)) {
            val n = (0 until 20).count { right(shown(dbHz, 70L + it)) }
            assertTrue("$n of 20 at $dbHz", n >= 17)
        }
        assertEquals(0, (0 until 20).count { right(shown(50.0, 70L + it, weak = false)) })
    }

    @Test fun strongBurstsAreShownOnce() {
        for (dbHz in doubleArrayOf(64.0, 75.0)) for (t in 0 until 5) {
            val got = shown(dbHz, 90L + t)
            assertTrue("$dbHz: $got", right(got))
            assertEquals(shown(dbHz, 90L + t, weak = false), got)
        }
    }

    /** Carriers that are not keyed at all, and FSK packets, as weak as what the weak reader is for: nothing to show. */
    @Test fun carriersAndFskMakeNoBurst() {
        val rnd = Random(13)
        for (dbHz in doubleArrayOf(46.0, 50.0)) for (t in 0 until 30) {
            val got = ArrayList<PulseBurst>()
            val rx = PulseReceiver(433_920_000L, clock = { 0L }, weak = Executor { it.run() }) { got += it }
            val air = SensorAir(dbHz, 508_700.0, 1300L + t) { b, n -> rx.feed(b, n) }
            air.silence(60_000.0)
            if (t % 3 < 2) air.send(10_000.0 + 300_000 * rnd.nextDouble(), true) else repeat(300) { air.send(52.0, true, if (rnd.nextBoolean()) 30_000.0 else -30_000.0) }
            air.silence(400_000.0); air.flush()
            assertTrue("$dbHz: $got", got.isEmpty())
        }
    }

    /** 30 s of the radio's noise: nothing to show. */
    @Test fun noiseMakesNoBurst() {
        val got = ArrayList<PulseBurst>()
        val rx = PulseReceiver(433_920_000L, clock = { 0L }, weak = Executor { it.run() }) { got += it }
        SensorAir(null, 0.0, 12) { b, n -> rx.feed(b, n) }.silence(30e6)
        assertTrue(got.toString(), got.isEmpty())
    }
}
