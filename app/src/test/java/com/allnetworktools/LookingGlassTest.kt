package com.allnetworktools

import com.allnetworktools.data.sdr.SweepSpectrum
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LookingGlassTest {
    @Test fun planRoundsToTheFirmwareSteps() {
        assertEquals(400 to 440, SweepSpectrum.plan(400, 425))
        assertEquals(0 to 6000, SweepSpectrum.plan(0, 6000))
        assertEquals(2400 to 2500, SweepSpectrum.plan(2400, 2500))
    }

    @Test fun sweepPutsEachToneWhereItIs() {
        val (lo, hi) = SweepSpectrum.plan(400, 440)
        val tones = mapOf(433_920_000L to 30.0, 406_100_000L to 20.0, 418_000_000L to 25.0)
        val data = SweepSpectrum.blocks(lo, hi, tones, sweeps = 2)
        val s = SweepSpectrum(lo, hi)
        val got = ArrayList<FloatArray>()
        s.feed(data, data.size) { got += it }
        assertEquals(2, got.size)
        val db = got.last()
        // Every bin of the range was measured.
        assertTrue(db.count { it.isNaN() } < 4)
        val peaks = SweepSpectrum.peaks(db, s::hzOf)
        for (t in tones.keys) assertTrue("$t in ${peaks.map { it.hz }}", peaks.any { kotlin.math.abs(it.hz - t) < 2 * s.binHz })
        assertEquals(3, peaks.size)
        // Shrunk for the screen, the carriers stay as strong.
        val small = SweepSpectrum.shrink(db, 100)
        assertTrue(small.max() >= db.filter { !it.isNaN() }.max() - 0.01f)
    }

    /** The analyser's peak: not the radio's DC spike in the middle of a quiet span, but a wide signal there is kept. */
    @Test fun peakLeavesTheDcSpikeOut() {
        val db = FloatArray(1024) { -100f + (it % 3) }
        db[512] = -40f; db[511] = -55f
        db[200] = -70f
        assertEquals(200, com.allnetworktools.data.sdr.SpectrumPeak.index(db))
        for (i in 480..540) db[i] = -45f
        db[512] = -40f
        assertEquals(512, com.allnetworktools.data.sdr.SpectrumPeak.index(db))
    }
}
