package com.allnetworktools

import com.allnetworktools.data.sdr.CarrierHunter
import com.allnetworktools.data.sdr.Fft
import com.allnetworktools.data.sdr.SweepPlan
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random

class TxHuntTest {
    private val rate = 20_000_000
    private val bins = 1024
    private val binHz = rate.toDouble() / bins

    /** A sweep of 30 MHz–1 GHz: noise at -80 dB, and carriers (Hz to dB). */
    private fun sweep(h: CarrierHunter, plan: SweepPlan, carriers: Map<Long, Float>, rnd: Random) {
        for (c in plan.centers) {
            val p = FloatArray(bins) { -80f + rnd.nextGaussian().toFloat() * 1.5f }
            for ((hz, db) in carriers) {
                val k = Math.round((hz - c) / binHz).toInt() + bins / 2
                if (k in 0 until bins) p[k] = db
            }
            h.step(c, binHz, p, plan.stepHz)
        }
    }

    @Test fun planCoversTheRange() {
        val p = SweepPlan(30_000_000, 1_000_000_000, rate)
        assertEquals(15_000_000, p.stepHz)
        assertTrue(p.centers.first() - p.stepHz / 2 <= 30_000_000)
        assertTrue(p.centers.last() + p.stepHz / 2 >= 1_000_000_000)
        p.centers.zipWithNext().forEach { (a, b) -> assertEquals(p.stepHz, b - a) }
    }

    @Test fun flagsANewContinuousCarrierOnly() {
        var now = 0L
        val plan = SweepPlan(30_000_000, 1_000_000_000, rate)
        val h = CarrierHunter(plan.startHz, plan.stopHz, clock = { now })
        val rnd = Random(1)
        // FM broadcast and a TV mux are there from the start: learnt.
        val known = mapOf(98_000_000L to -30f, 506_000_000L to -40f)
        repeat(3) { sweep(h, plan, known, rnd); assertTrue(h.endSweep().isEmpty()); now += 10_000 }
        assertFalse(h.learning)
        // A bug comes on at 433.92 MHz, a remote bursts once at 868.3 MHz.
        sweep(h, plan, known + mapOf(433_920_000L to -45f, 868_300_000L to -40f), rnd)
        assertTrue("one sweep is not enough", h.endSweep().isEmpty())
        now += 10_000
        sweep(h, plan, known + mapOf(433_920_000L to -45f), rnd)
        val e = h.endSweep()
        assertEquals(1, e.size)
        assertEquals(433_920_000.0, e[0].hz.toDouble(), 25_000.0)
        assertEquals(35f, e[0].riseDb, 3f)
        assertFalse(e[0].gone)
        val first = e[0].firstSeenMs
        // Still on: the same transmitter, first seen when it was.
        now += 10_000
        sweep(h, plan, known + mapOf(433_920_000L to -44f), rnd)
        h.endSweep().single().let { assertEquals(first, it.firstSeenMs); assertEquals(3, it.sweeps) }
        // Switched off: kept, marked gone.
        now += 10_000
        sweep(h, plan, known, rnd)
        assertTrue(h.endSweep().single().gone)
        // A known station getting louder (closer) is not new.
        now += 10_000
        repeat(2) { sweep(h, plan, mapOf(98_000_000L to -25f, 506_000_000L to -40f), rnd); h.endSweep() }
        assertEquals(1, h.emitters().size)
        // Relearn: everything on the air now is the reference.
        h.relearn()
        assertTrue(h.learning); assertTrue(h.emitters().isEmpty())
    }

    @Test fun spectrumFindsATone() {
        val n = 1024
        val buf = ByteArray(2 * n * 8)
        // A tone 100 bins above the centre.
        for (i in 0 until n * 8) {
            val ph = 2 * Math.PI * 100 * i / n
            buf[2 * i] = (100 * Math.cos(ph)).toInt().toByte(); buf[2 * i + 1] = (100 * Math.sin(ph)).toInt().toByte()
        }
        val out = FloatArray(n)
        assertEquals(8, CarrierHunter.spectrum(buf, buf.size, Fft(n), out))
        val peak = out.indices.maxBy { out[it] }
        assertEquals(n / 2 + 100, peak)
        assertTrue(out[peak] - out[n / 4] > 40)
    }
}
