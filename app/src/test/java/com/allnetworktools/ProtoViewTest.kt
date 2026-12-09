package com.allnetworktools

import com.allnetworktools.data.sdr.PulseAnalysis
import com.allnetworktools.data.sdr.PulseBurst
import com.allnetworktools.data.sdr.PulseCoding
import com.allnetworktools.data.sdr.PulseReceiver
import com.allnetworktools.data.sdr.WefaxSignal
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ProtoViewTest {
    private val code = "101100111000111100001010"

    /** An EV1527-style remote: 1 = 1050 µs high + 350 low, 0 = 350 + 1050, frames cut by a 350 µs pulse and an 11 ms gap. */
    private fun pwm(reps: Int): IntArray {
        val p = ArrayList<Int>()
        repeat(reps) { r ->
            for (c in code) { if (c == '1') { p += 1050; p += 350 } else { p += 350; p += 1050 } }
            p += 350
            if (r < reps - 1) p += 10_850
        }
        return p.toIntArray()
    }

    @Test fun pwmIsRecognised() {
        val (coding, unit, bits) = PulseAnalysis.analyse(pwm(5))
        assertEquals(PulseCoding.Pwm, coding)
        assertEquals(350.0, unit.toDouble(), 30.0)
        assertTrue(bits, bits.startsWith(code))
        assertEquals(5, PulseAnalysis.repeats(pwm(5)))
    }

    @Test fun manchesterIsRecognised() {
        // 1 = high then low (500 µs each), 0 = low then high: the levels merged into pulses.
        val bits = "1100101001110001"
        val levels = StringBuilder("1")
        bits.forEach { levels.append(if (it == '1') "10" else "01") }
        val p = ArrayList<Int>()
        var i = 1
        // Start from the first high after the leading 1 (a preamble half-bit).
        var run = 1
        while (i < levels.length) { if (levels[i] == levels[i - 1]) run++ else { p += run * 500; run = 1 }; i++ }
        p += run * 500
        val arr = p.toIntArray().let { if (levels[0] == '1') it else it.copyOfRange(1, it.size) }
        val (coding, unit, out) = PulseAnalysis.analyse(arr)
        assertEquals(PulseCoding.Manchester, coding)
        assertEquals(1000, unit)
        assertTrue(out, out.contains(bits.substring(2)))
    }

    @Test fun receiverCutsABurstOutOfNoise() {
        val (re, im) = PulseReceiver.burst(pwm(3), 0.5f)
        WefaxSignal.noisy(re, im, 0.03f)
        val got = ArrayList<PulseBurst>()
        val rx = PulseReceiver(433_920_000L, clock = { 0L }) { got += it }
        rx.samples(re, im, re.size)
        assertEquals(1, got.size)
        val b = got[0]
        assertEquals(PulseCoding.Pwm, b.coding)
        assertTrue(b.bits, b.bits.startsWith(code))
        assertEquals(3, b.repeats)
    }
}
