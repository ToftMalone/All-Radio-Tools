package com.allnetworktools

import com.allnetworktools.data.sdr.Nxdn
import com.allnetworktools.data.sdr.NxdnEvent
import com.allnetworktools.data.sdr.NxdnReader
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** An NXDN call joined late (its FACCH1 header missed), named from the SACCH of its superframes as the carrier weakens. */
class NxdnSensitivityTest {
    /** Of [n] calls of [superframes] superframes at carrier amplitude [amp] over noise of rms 1 (see [FskAir]), how many are named. */
    private var wrong = 0
    private fun named(rate: Int, amp: Double, superframes: Int = 6, n: Int = 10): Int {
        var named = 0
        for (t in 0 until n) {
            val call = Nxdn.Msg(Nxdn.VCALL, callType = 1, src = 1000 + t, dst = 200)
            val msgs = ArrayList<Nxdn.Msg>()
            val rx = NxdnReader { e -> if (e is NxdnEvent.Message) msgs += e.msg }
            val all = Nxdn.callSymbols(call, 5, superframes) { f -> IntArray(72) { (f * 7 + it * 13 + t) % 2 } }
            // No header: from the first superframe, and no release either.
            val sym = all.copyOfRange(24 + Nxdn.FRAME, all.size - Nxdn.FRAME)
            for (x in FskAir.hz(sym, rate.toDouble(), NxdnReader.outerHz(rate) / 3, amp, 100L * rate + t)) rx.push(x)
            val calls = msgs.filter { it.type == Nxdn.VCALL }
            wrong += calls.count { !(it.src == 1000 + t && it.dst == 200) }
            if (calls.any { it.src == 1000 + t && it.dst == 200 }) named++
        }
        return named
    }

    /**
     * Amplitude 1.1 (C/N about 3.8 dB in 12.5 kHz), 40 calls of 6 superframes at each rate: 29 (NXDN48) and 20 (NXDN96)
     * were named before, 34 and 34 now, as the parts of two superframes are put together; none named wrong.
     */
    @Test fun lateCallIsNamed() {
        wrong = 0
        val n48 = named(2400, 1.1, n = 40)
        val n96 = named(4800, 1.1, n = 40)
        println("NXDN named at 1.1: NXDN48 $n48, NXDN96 $n96 of 40, wrong $wrong")
        assertTrue("$n48 + $n96", n48 + n96 >= 60)
        assertEquals(0, wrong)
    }

    @Test fun noiseNamesNothing() {
        var msgs = 0
        val rx = NxdnReader { e -> if (e is NxdnEvent.Message) msgs++ }
        val rnd = java.util.Random(5)
        for (x in FskAir.hz(IntArray(2400 * 30) { 0 }, 2400.0, 350.0, 0.0, 77)) rx.push(x)
        val junk = IntArray(4800 * 30) { intArrayOf(-3, -1, 1, 3)[rnd.nextInt(4)] }
        for (x in FskAir.hz(junk, 4800.0, 800.0, 4.0, 78)) rx.push(x)
        assertEquals(0, msgs)
    }
}
