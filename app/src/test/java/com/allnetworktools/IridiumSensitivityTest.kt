package com.allnetworktools

import com.allnetworktools.data.sdr.Iridium
import com.allnetworktools.data.sdr.IridiumHeard
import com.allnetworktools.data.sdr.IridiumReceiver
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class IridiumSensitivityTest {
    /** [count] ring alerts at 2 MS/s, amplitude [amp] against Gaussian noise of 0.03 per component: those read. */
    private fun run(count: Int, amp: Float, seed: Long): List<IridiumHeard> {
        val rate = IridiumReceiver.SAMPLE_RATE.toDouble()
        val gap = 120_000
        val total = gap * (count + 2)
        val re = FloatArray(total); val im = FloatArray(total)
        val rnd = java.util.Random(seed)
        for (i in 0 until total) { re[i] = (0.03 * rnd.nextGaussian()).toFloat(); im[i] = (0.03 * rnd.nextGaussian()).toFloat() }
        for (b in 0 until count) {
            val (r, q) = IridiumReceiver.modulate(Iridium.buildIra(10 + b, 12, 48.5, 2.3, 780.0), 80)
            val off = 520_833.0 + (rnd.nextDouble() - 0.5) * 60_000
            val at = 150_000 + gap * b
            val ph0 = rnd.nextDouble() * 2 * PI
            for (k in r.indices) {
                val ph = ph0 + 2 * PI * off * k / rate
                val c = cos(ph).toFloat(); val s = sin(ph).toFloat()
                re[at + k] += amp * (r[k] * c - q[k] * s); im[at + k] += amp * (r[k] * s + q[k] * c)
            }
        }
        val got = ArrayList<IridiumHeard>()
        val rx = IridiumReceiver(IridiumReceiver.CENTER_HZ) { got += it }
        var o = 0
        while (o < total) { val k = minOf(131_072, total - o); rx.feedComplex(re.copyOfRange(o, o + k), im.copyOfRange(o, o + k), k); o += k }
        return got
    }

    private fun read(amp: Float): Pair<Int, Int> {
        var ok = 0; var bad = 0
        for (seed in 1L..2L) {
            val g = run(20, amp, seed)
            ok += g.filter { it.frame.type == "IRA" && it.frame.satId in 10..29 && it.frame.beamId == 12 }.map { it.frame.satId }.distinct().size
            bad += g.count { !(it.frame.type == "IRA" && it.frame.beamId == 12) }
        }
        return ok to bad
    }

    /**
     * Es/N0 about 6.5 dB (amplitude 0.09): differential detection read 10 of these 40 ring alerts, the coherent decisions
     * (phase averaged over 32 symbols, the turn per symbol measured twice, the timing between the four phases) read 29;
     * at 0.1 it was 21, now 36 (about 1.3 dB).
     */
    @Test fun coherentDecisionsReadWeakerBursts() {
        val (ok, bad) = read(0.09f)
        assertEquals(0, bad)
        assertTrue("$ok of 40", ok >= 20)
    }

    @Test fun noiseGivesNothing() {
        assertEquals(0, run(20, 0f, 3).size)
    }
}
