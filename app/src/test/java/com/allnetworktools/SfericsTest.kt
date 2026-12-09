package com.allnetworktools

import com.allnetworktools.data.sdr.SfericsDetector
import com.allnetworktools.data.sdr.StormPhase
import com.allnetworktools.data.sdr.StormTrend
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class SfericsTest {
    private fun run(seconds: Double, strikesAt: List<Double>, mainsHz: Double?): SfericsDetector {
        val rate = 100_000
        val det = SfericsDetector(rate.toDouble(), nowMs = { 0L })
        val rnd = Random(1)
        val n = (seconds * rate).toInt()
        val chunk = 10_000
        val re = FloatArray(chunk); val im = FloatArray(chunk)
        val strikeSamples = strikesAt.map { (it * rate).toInt() }.toSet()
        var burst = 0
        var i = 0
        while (i < n) {
            for (k in 0 until chunk) {
                val s = i + k
                if (s in strikeSamples) burst = 30 // 300 µs crash
                var a = 0.0
                if (burst > 0) { a = 20.0; burst-- }
                if (mainsHz != null && s > rate && (s % (rate / (2 * mainsHz)).toInt()) < 5) a = 15.0
                re[k] = (rnd.nextDouble() - 0.5 + a * (rnd.nextDouble() - 0.5)).toFloat()
                im[k] = (rnd.nextDouble() - 0.5 + a * (rnd.nextDouble() - 0.5)).toFloat()
            }
            det.feed(re, im, chunk)
            i += chunk
        }
        return det
    }

    @Test
    fun countsStrikesAndFlashes() {
        // three flashes: two of them with two strokes 80 ms apart
        val det = run(8.0, listOf(2.0, 2.08, 4.0, 5.5, 5.58), null)
        assertEquals(5, det.strikes.toInt())
        assertEquals(3, det.flashes.toInt())
        assertTrue(det.recent.all { it.peakDb > 10 })
    }

    @Test
    fun ignoresMains() {
        val det = run(6.0, listOf(4.0123), 50.0)
        assertTrue("mains ${det.mains}", det.mains > 100)
        assertTrue(det.mainsActive)
        assertTrue("strikes ${det.strikes}", det.strikes <= 3)
    }

    @Test
    fun stormTrend() {
        val s = StormTrend()
        var t = 0.0
        while (t < 300) { s.add(t, 15f); t += 30 }
        while (t < 600) { s.add(t, 22f); t += 10 }
        assertEquals(StormPhase.Approaching, s.update(600.0))
    }
}
