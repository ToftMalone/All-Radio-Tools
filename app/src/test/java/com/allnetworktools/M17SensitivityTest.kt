package com.allnetworktools

import com.allnetworktools.data.sdr.M17
import com.allnetworktools.data.sdr.M17Event
import com.allnetworktools.data.sdr.M17Reader
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** An M17 stream joined late (its LSF frame missed), named from the LICH of its stream frames as the carrier weakens. */
class M17SensitivityTest {
    /** Of ten 1.44 s streams (36 frames) at carrier amplitude [amp] over noise of rms 1 (see [FskAir]), how many are named. */
    private fun named(amp: Double): Int {
        var named = 0
        for (t in 0 until 10) {
            val l = M17.Lsf("@ALL", "F4AB" + ('A' + t), M17.makeType(true, 2, 0, 0, 3))
            val calls = ArrayList<M17Event.Call>()
            val rx = M17Reader { if (it is M17Event.Call) calls += it }
            val sym = M17.streamSymbols(l, 36).let { it.copyOfRange(40 + 192, it.size) }
            for (x in FskAir.hz(sym, 4800.0, 800.0, amp, t.toLong())) rx.push(x)
            assertTrue("a wrong call: ${calls.map { it.lsf.src }}", calls.all { it.lsf == l })
            if (calls.isNotEmpty()) named++
        }
        return named
    }

    /**
     * Amplitude 1.1 (C/N about 3.8 dB in 12.5 kHz): 4 of 10 were named before, 10 now; 0.95 (2.6 dB): none before, 6
     * now. The sync found by chance in the payload no longer puts wrong parts in, a part read wrong no longer throws the
     * other five away, and each part's soft bits are added up over the cycles: about 1.6 dB.
     */
    @Test fun weakStreamIsNamed() {
        val at11 = named(1.1)
        val at095 = named(0.95)
        println("M17 named: amplitude 1.1 $at11 of 10, 0.95 $at095 of 10")
        assertTrue("1.1: $at11", at11 >= 9)
        assertTrue("0.95: $at095", at095 >= 4)
    }

    /**
     * Two streams back to back on the same frame timing (a repeater's), the second joined after its LSF: its LICH
     * numbering differs from the first one's clock, and once two of its frames follow each other the clock starts over
     * from them, so it is named too.
     */
    @Test fun backToBackStreamsOnTheSameClockAreBothNamed() {
        for (gap in intArrayOf(1, 2, 5)) {
            val a = M17.Lsf("@ALL", "F4AAA", M17.makeType(true, 2, 0, 0, 3))
            val b = M17.Lsf("@ALL", "F4BBB", M17.makeType(true, 2, 0, 0, 3))
            val sa = M17.streamSymbols(a, 36).let { it.copyOf(it.size - 8) }
            val sb = M17.streamSymbols(b, 36).let { it.copyOfRange(40 + 192, it.size) }
            val sym = sa + IntArray(gap * 192) + sb
            val calls = ArrayList<String>()
            val rx = M17Reader { if (it is M17Event.Call) calls += it.lsf.src }
            for (x in FskAir.hz(sym, 4800.0, 800.0, 3.0, gap.toLong())) rx.push(x)
            assertEquals("gap $gap", listOf("F4AAA", "F4BBB"), calls)
        }
    }

    /** Noise alone, and a stream's frames mixed with noise bursts, never name a call that was not sent. */
    @Test fun noiseNamesNothing() {
        var calls = 0
        val rx = M17Reader { if (it is M17Event.Call) calls++ }
        val sym = IntArray(4800 * 30) { 0 }
        for (x in FskAir.hz(sym, 4800.0, 800.0, 0.0, 77)) rx.push(x)
        assertEquals(0, calls)
        // Random symbols as strong 4FSK: the stream sync turns up by chance, the LICH passes its Golay words now and
        // then, never an LSF.
        val rnd = java.util.Random(5)
        val junk = IntArray(4800 * 30) { intArrayOf(-3, -1, 1, 3)[rnd.nextInt(4)] }
        for (x in FskAir.hz(junk, 4800.0, 800.0, 4.0, 78)) rx.push(x)
        assertEquals(0, calls)
    }
}
