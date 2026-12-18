package com.allnetworktools

import com.allnetworktools.data.sdr.P25
import com.allnetworktools.data.sdr.P25Event
import com.allnetworktools.data.sdr.P25Reader
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** P25 phase 1 calls named from the link control of their LDU1s as the carrier weakens. */
class P25SensitivityTest {
    private var wrong = 0
    private var voice = 0
    private val steady = ImbeFrames.frame(ImbeFrames.params(60, 1, 30, kotlin.random.Random(1)))

    /** Of [n] calls of [ldus] LDUs at carrier amplitude [amp] over noise of rms 1 (see [FskAir]), how many are named. */
    private fun named(amp: Double, n: Int, ldus: Int = 8): Int {
        var named = 0
        for (t in 0 until n) {
            val lc = P25.Lc(P25.LC_GROUP, 0, 0x00, 100 + t, 7000 + t)
            val sym = ArrayList<Int>()
            for (k in 0 until ldus) sym += (if (k % 2 == 0) P25Air.ldu(0x293, P25.LDU1, P25Air.lcHex(lc), List(9) { steady }) else P25Air.ldu(0x293, P25.LDU2, P25Air.esHex(0x80, 0), List(9) { steady })).toList()
            sym += P25Air.tdu(0x293).toList()
            val calls = ArrayList<P25Event.Call>()
            val rx = P25Reader { if (it is P25Event.Call) calls += it else if (it is P25Event.Voice) voice++ }
            for (x in FskAir.hz(sym.toIntArray(), 4800.0, 600.0, amp, 500L + t, lead = 12_000)) rx.push(x)
            wrong += calls.count { it.lc != lc }
            if (calls.any { it.lc == lc }) named++
        }
        return named
    }

    /**
     * 30 calls of 8 LDUs (1.44 s, 72 voice frames each). Amplitude 1.1 (C/N about 3.8 dB in 12.5 kHz): 1413 voice
     * frames played before, about 1760 now; 0.95 (2.6 dB): 18 calls named and 333 frames before, 21 and about 670 now.
     * An LDU whose sync the search missed is read where it is due, its NID taken by soft decision against the call's
     * NAC, and an LDU1 too damaged alone is read with the soft bits of the ones before it.
     */
    @Test fun weakCallIsHeard() {
        wrong = 0; voice = 0
        val n11 = named(1.1, 30)
        val v11 = voice
        voice = 0
        val n095 = named(0.95, 30)
        val v095 = voice
        println("P25: amplitude 1.1 named $n11, voice $v11; 0.95 named $n095, voice $v095 of ${30 * 72}; wrong $wrong")
        assertEquals(30, n11)
        assertTrue("1.1 voice $v11", v11 >= 1650)
        assertTrue("0.95 named $n095", n095 >= 19)
        assertTrue("0.95 voice $v095", v095 >= 550)
        assertEquals(0, wrong)
    }

    /** Noise alone, and strong random 4FSK, name no call and play no voice. */
    @Test fun noiseGivesNothing() {
        var ev = 0
        val rx = P25Reader { ev++ }
        val rnd = java.util.Random(5)
        for (x in FskAir.hz(IntArray(4800 * 30) { 0 }, 4800.0, 600.0, 0.0, 77)) rx.push(x)
        val junk = IntArray(4800 * 30) { intArrayOf(-3, -1, 1, 3)[rnd.nextInt(4)] }
        for (x in FskAir.hz(junk, 4800.0, 600.0, 4.0, 78)) rx.push(x)
        assertEquals(0, ev)
    }
}
