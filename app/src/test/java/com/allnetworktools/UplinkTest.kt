package com.allnetworktools

import com.allnetworktools.data.sdr.Uplink
import com.allnetworktools.data.sdr.UplinkSweep
import java.util.Random
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The GSM / 4G emission detector, on generated signals: noise, and a GSM phone in a call. */
class UplinkTest {
    @Test fun burstsAgainstTheFloor() {
        // 1 s of 50 µs slots at -40 dB, with a 600 µs burst at -20 dB every 4.6 ms (a GSM call), and one 100 µs blip.
        val n = 20_000
        val db = FloatArray(n) { -40f }
        var t = 100
        var calls = 0
        while (t + 12 < n) { for (k in t until t + 12) db[k] = -20f; calls++; t += 92 }
        db[5] = -10f; db[6] = -10f // too short for a burst
        val s = Uplink.analyse(db, n, 50.0, -40f)
        assertEquals(calls, s.bursts)
        assertEquals(100.0 * calls * 12 / n, s.dutyPct, 1e-9)
        assertEquals(-20f, s.peakDb!!, 1e-6f)
        // Gaps shorter than 100 µs are bridged: two halves of a burst count once.
        val split = FloatArray(40) { -40f }
        for (k in 10..15) split[k] = -20f
        for (k in 17..22) split[k] = -20f
        assertEquals(1, Uplink.analyse(split, split.size, 50.0, -40f).bursts)
        assertNull(Uplink.analyse(FloatArray(100) { -40f }, 100, 50.0, -40f).peakDb)
    }

    /** I/Q bytes at [rate] for the window around [centerHz]: noise, and a GSM burst train at [phoneHz] when it is in the window. */
    private class Air(val rate: Int, val phoneHz: Long?, val phoneAmp: Double, seed: Long) {
        private val rnd = Random(seed)
        private var n = 0L
        fun bytes(centerHz: Long, samples: Int): ByteArray {
            val out = ByteArray(samples * 2)
            val inside = phoneHz != null && abs(phoneHz - centerHz) < rate * 0.45
            val w = if (phoneHz != null) 2 * PI * (phoneHz - centerHz) / rate else 0.0
            for (k in 0 until samples) {
                // A GSM frame is 4.615 ms; the phone sends one 577 µs burst in it.
                val tUs = n * 1e6 / rate % 4615.0
                val on = inside && tUs < 577.0
                var i = rnd.nextGaussian() * 3 + 5 // noise and a DC offset
                var q = rnd.nextGaussian() * 3 - 4
                if (on) { i += phoneAmp * cos(w * n); q += phoneAmp * sin(w * n) }
                out[2 * k] = i.roundToInt().coerceIn(-128, 127).toByte()
                out[2 * k + 1] = q.roundToInt().coerceIn(-128, 127).toByte()
                n++
            }
            return out
        }
    }

    /** Runs the sweep for [seconds] of samples against [air], retuning when it asks. */
    private fun run(sweep: UplinkSweep, air: Air, seconds: Double) {
        var hz = sweep.firstHz!!
        val chunk = 65_536
        var left = (seconds * 2_400_000).toLong()
        while (left > 0) {
            val b = air.bytes(hz, chunk)
            sweep.feed(b, b.size)?.let { hz = it }
            left -= chunk
        }
    }

    @Test fun aPhoneInACallStandsOutOnItsStep() {
        val rate = 2_400_000
        val bands = Uplink.bands.filter { it.name == "GSM / LTE 900" }
        // An RTL-SDR: 2.4 MS/s, 1.92 MHz a step: 35 MHz in 19 steps.
        val sweep = UplinkSweep(rate, bands, 24_000_000, 1_766_000_000)
        assertEquals(19, sweep.steps.size)
        assertTrue(sweep.steps.all { it.centerHz - rate * 0.4 >= 880e6 - 1 && it.centerHz + rate * 0.4 <= 915e6 + 1 })
        val phone = 897_400_000L
        run(sweep, Air(rate, phone, 60.0, 1), seconds = 12.0)
        val st = sweep.snapshot().single()
        assertTrue("passes ${st.passes}", st.passes >= 2)
        // 1 burst every 4.615 ms: 217 a second, 12.5 % of the time, at the step that holds the phone.
        assertEquals(216.7, st.burstsPerSec, 15.0)
        assertEquals(12.5, st.dutyPct, 2.0)
        assertTrue("${st.peakOverFloorDb} dB over the floor", st.peakOverFloorDb!! > 20)
        assertTrue("found at ${st.peakHz}", abs(st.peakHz!! - phone) < rate * 0.45)
        assertEquals(st.passes, st.history.size)
    }

    @Test fun noiseAloneIsQuiet() {
        val rate = 2_400_000
        val sweep = UplinkSweep(rate, Uplink.bands, 24_000_000, 1_766_000_000)
        // What an RTL-SDR reaches: 700, 800, 850, 900 and the bottom of 1800 MHz; not 1900, 2100 or 2600.
        assertEquals(listOf("LTE 700 (B28)", "LTE 800 (B20)", "LTE 850 (B5)", "GSM / LTE 900", "GSM / LTE 1800"), sweep.bands.map { it.name })
        run(sweep, Air(rate, null, 0.0, 2), seconds = 3.0)
        sweep.snapshot().forEach { st ->
            assertEquals(st.band.name, 0.0, st.burstsPerSec, 0.0)
            assertNull(st.band.name, st.peakOverFloorDb)
        }
        // A HackRF reaches them all.
        assertEquals(8, UplinkSweep(10_000_000, Uplink.bands, 1_000_000, 6_000_000_000).bands.size)
    }
}
