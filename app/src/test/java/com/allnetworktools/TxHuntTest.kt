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

    /**
     * A sweep with the peak of each bin too: noise peaks some 8 to 10 dB over its mean, a carrier holds its level, and a
     * burst (a few milliseconds of the 40 ms step) shows at its level in the peak, 20 dB lower in the mean.
     */
    private fun sweepWithPeaks(h: CarrierHunter, plan: SweepPlan, carriers: Map<Long, Float>, bursts: Map<Long, Float>, rnd: Random) {
        for (c in plan.centers) {
            val p = FloatArray(bins) { -80f + rnd.nextGaussian().toFloat() * 1.5f }
            val pk = FloatArray(bins) { p[it] + 8f + rnd.nextFloat() * 2f }
            fun bin(hz: Long) = Math.round((hz - c) / binHz).toInt() + bins / 2
            for ((hz, db) in carriers) { val k = bin(hz); if (k in 0 until bins) { p[k] = db; pk[k] = db + 1f } }
            for ((hz, db) in bursts) { val k = bin(hz); if (k in 0 until bins) { p[k] = maxOf(p[k], db - 20f); pk[k] = db } }
            h.step(c, binHz, p, plan.stepHz, pk)
        }
    }

    @Test fun flagsABurstAtOnceAndCountsItsReturns() {
        var now = 0L
        val plan = SweepPlan(30_000_000, 1_000_000_000, rate)
        val h = CarrierHunter(plan.startHz, plan.stopHz, clock = { now })
        val rnd = Random(2)
        val known = mapOf(98_000_000L to -30f, 506_000_000L to -40f)
        repeat(3) { sweepWithPeaks(h, plan, known, emptyMap(), rnd); assertTrue(h.endSweep().isEmpty()); now += 5_000 }
        // Noise alone, many sweeps: nothing.
        repeat(6) { sweepWithPeaks(h, plan, known, emptyMap(), rnd); assertTrue("noise flagged", h.endSweep().isEmpty()); now += 5_000 }
        // A remote pressed once at 433.92 MHz: flagged in that very sweep, as bursts.
        sweepWithPeaks(h, plan, known, mapOf(433_920_000L to -45f), rnd)
        val e = h.endSweep().single()
        assertTrue(e.bursty)
        assertEquals(1, e.bursts)
        assertEquals(433_920_000.0, e.hz.toDouble(), 25_000.0)
        assertTrue("rise ${e.riseDb}", e.riseDb > 20f)
        val first = e.firstSeenMs
        // Not pressed: kept, off the air.
        now += 5_000
        sweepWithPeaks(h, plan, known, emptyMap(), rnd)
        assertTrue(h.endSweep().single().gone)
        // Pressed again: the same transmitter, counted twice.
        now += 5_000
        sweepWithPeaks(h, plan, known, mapOf(433_925_000L to -47f), rnd)
        h.endSweep().single().let { assertEquals(2, it.bursts); assertEquals(first, it.firstSeenMs); assertFalse(it.gone) }
        // A walkie-talkie held keyed at 446.1 MHz: a burst first, then, on the second sweep, a carrier.
        now += 5_000
        sweepWithPeaks(h, plan, known + mapOf(446_100_000L to -50f), emptyMap(), rnd)
        assertTrue(h.endSweep().first { it.hz in 446_000_000L..446_200_000L }.bursty)
        now += 5_000
        sweepWithPeaks(h, plan, known + mapOf(446_100_000L to -50f), emptyMap(), rnd)
        h.endSweep().first { it.hz in 446_000_000L..446_200_000L }.let { assertFalse(it.bursty); assertFalse(it.gone) }
    }

    /** A burst of a tenth of the buffer: the peak holds it, the mean dilutes it. */
    @Test fun spectraPeakHoldsAShortBurst() {
        val n = 1024
        val frames = 40
        val buf = ByteArray(2 * n * frames)
        val rnd = Random(3)
        for (i in 0 until n * frames) {
            val on = i in n * 20 until n * 24
            val ph = 2 * Math.PI * 200 * i / n
            val a = if (on) 100.0 else 0.0
            buf[2 * i] = (a * Math.cos(ph) + rnd.nextGaussian() * 3).toInt().coerceIn(-127, 127).toByte()
            buf[2 * i + 1] = (a * Math.sin(ph) + rnd.nextGaussian() * 3).toInt().coerceIn(-127, 127).toByte()
        }
        val mean = FloatArray(n)
        val peak = FloatArray(n)
        assertEquals(frames, CarrierHunter.spectra(buf, buf.size, Fft(n), mean, peak, 2 * n))
        val k = n / 2 + 200
        assertTrue("peak over mean ${peak[k] - mean[k]}", peak[k] - mean[k] > 8f)
        assertTrue(peak[k] - peak[n / 4] > 40f)
    }

    /** A wide steady signal over most of a step (LTE) is not the noise floor: a weak carrier beside it is still found. */
    @Test fun aWideSteadySignalIsNotTheFloor() {
        val plan = SweepPlan(800_000_000, 830_000_000, rate)
        val h = CarrierHunter(plan.startHz, plan.stopHz, clock = { 0L })
        val rnd = Random(2)
        val wide = 816_000_000L..828_500_000L
        fun step(extra: Long?) {
            for (c in plan.centers) {
                val p = FloatArray(bins) { k ->
                    val hz = c + ((k - bins / 2) * binHz).toLong()
                    (if (hz in wide) -55f else -85f) + rnd.nextGaussian().toFloat()
                }
                extra?.let { val k = Math.round((it - c) / binHz).toInt() + bins / 2; if (k in 0 until bins) p[k] = -65f }
                h.step(c, binHz, p, plan.stepHz)
            }
        }
        repeat(3) { step(null); h.endSweep() }
        step(829_300_000L); h.endSweep()
        step(829_300_000L)
        val e = h.endSweep()
        assertEquals(1, e.size)
        assertEquals(829_300_000.0, e[0].hz.toDouble(), 25_000.0)
    }

    /**
     * 40 ms steps at 2 MS/s of 8-bit I/Q, noise of 4 per component, with an 8 ms burst at 433.92 MHz of [amp] (0: none),
     * through spectra and the hunter, as the tool does.
     */
    private class IqHunt(seed: Long) {
        val rate = 2_000_000
        val plan = SweepPlan(433_500_000, 434_500_000, rate)
        val c = plan.centers.single()
        val fft = Fft(1024)
        val mean = FloatArray(1024); val peak = FloatArray(1024); val burst = FloatArray(1024)
        val n = rate / 25
        val stride = maxOf(2048, 2 * n / 128 / 2 * 2)
        val buf = ByteArray(2 * n)
        val rnd = Random(seed)

        fun step(h: CarrierHunter, amp: Double, withBurstLevel: Boolean, len: Int = 16_000): List<com.allnetworktools.data.sdr.HuntEmitter> {
            val from = if (len >= n) 0 else rnd.nextInt(n - len)
            for (i in 0 until n) {
                val a = if (i in from until from + len) amp else 0.0
                val p = 2 * Math.PI * (433_920_000.0 - c) * i / rate
                buf[2 * i] = Math.round(a * Math.cos(p) + 4 * rnd.nextGaussian()).toInt().coerceIn(-127, 127).toByte()
                buf[2 * i + 1] = Math.round(a * Math.sin(p) + 4 * rnd.nextGaussian()).toInt().coerceIn(-127, 127).toByte()
            }
            CarrierHunter.spectra(buf, buf.size, fft, mean, peak, stride, burst)
            h.step(c, rate / 1024.0, mean, plan.stepHz, peak, if (withBurstLevel) burst else null)
            return h.endSweep()
        }

        fun learnt(withBurstLevel: Boolean) = CarrierHunter(plan.startHz, plan.stopHz).also { h -> repeat(3) { step(h, 0.0, withBurstLevel) } }
    }

    @Test fun burstLevelCatchesWeakerBursts() {
        val t = IqHunt(11)
        // A burst some 16 dB over the noise of its bin: the peaks alone (as before) never caught it, the burst level
        // does nearly every time. Measured: half caught at an amplitude of 1.68 before, 1.15 now (3.3 dB).
        var before = 0
        var now = 0
        repeat(20) {
            if (t.step(t.learnt(false), 1.4, false).any { it.bursty && !it.gone }) before++
            if (t.step(t.learnt(true), 1.4, true).any { it.bursty && !it.gone }) now++
        }
        assertEquals(0, before)
        assertTrue("caught $now of 20", now >= 18)
        // A burst under 1 ms (one FFT and a half) is still caught by its peak.
        assertTrue(t.step(t.learnt(true), 6.0, true, len = 1_500).single().bursty)
    }

    @Test fun burstLevelFlagsNoNoise() {
        val t = IqHunt(12)
        val h = t.learnt(true)
        repeat(150) { assertTrue("noise flagged at sweep $it", t.step(h, 0.0, true).isEmpty()) }
    }

    @Test fun aWeakNewCarrierIsNotFirstABurst() {
        // A steady carrier 15 to 18 dB over the noise (the whole step): its burst level rises with its mean, so it is
        // not flagged as a burst in the first sweep it is on, then reported as a carrier seen in 2 sweeps.
        // (Some 20 dB over and up, its single-FFT peak flags it at once, as it always did.)
        for (amp in listOf(1.4, 1.8)) {
            val t = IqHunt(13)
            val h = t.learnt(true)
            val first = t.step(h, amp, true, len = t.n)
            assertTrue("amp $amp first sweep $first", first.none { it.bursty })
            val e = t.step(h, amp, true, len = t.n).single()
            assertTrue("amp $amp", !e.bursty)
            assertEquals(2, e.sweeps)
        }
    }
}
