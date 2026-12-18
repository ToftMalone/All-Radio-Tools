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
     * were named before, 33 and 34 now, as the parts of two superframes are put together; none named wrong.
     */
    @Test fun lateCallIsNamed() {
        wrong = 0
        val n48 = named(2400, 1.1, n = 40)
        val n96 = named(4800, 1.1, n = 40)
        println("NXDN named at 1.1: NXDN48 $n48, NXDN96 $n96 of 40, wrong $wrong")
        assertTrue("$n48 + $n96", n48 + n96 >= 60)
        assertEquals(0, wrong)
    }

    /**
     * A call ending with its release lost, and from 320 ms later another on the same channel joined at the last part of
     * its first superframe: the first call's parts 0-2 are not put together with the second's part 3. (A break shorter
     * than the frames the search may miss within a call is not told from a fade.)
     */
    @Test fun twoCallsAreNotMixed() {
        for (gap in intArrayOf(4, 5, 6)) {
            val a = Nxdn.Msg(Nxdn.VCALL, callType = 1, src = 1001, dst = 100)
            val b = Nxdn.Msg(Nxdn.VCALL, callType = 1, src = 2002, dst = 200)
            val voice = { f: Int -> IntArray(72) { (f * 7 + it * 13) % 2 } }
            val sa = Nxdn.callSymbols(a, 5, 4, voice).let { it.copyOfRange(0, 24 + Nxdn.FRAME * (1 + 4 * 3 + 3)) }
            val sb = Nxdn.callSymbols(b, 5, 4, voice).let { it.copyOfRange(24 + Nxdn.FRAME * 4, it.size - Nxdn.FRAME) }
            val sym = sa + IntArray(gap * Nxdn.FRAME) + sb
            val msgs = ArrayList<Nxdn.Msg>()
            val rx = NxdnReader { e -> if (e is NxdnEvent.Message) msgs += e.msg }
            for (x in FskAir.hz(sym, 2400.0, NxdnReader.outerHz(2400) / 3, 3.0, gap.toLong())) rx.push(x)
            val calls = msgs.filter { it.type == Nxdn.VCALL }.map { it.src to it.dst }.distinct()
            assertTrue("gap $gap: $calls", calls.all { it == 1001 to 100 || it == 2002 to 200 })
            // The first call's header (twice) and its three whole superframes; a mixed message reads as the first call.
            assertTrue("gap $gap: $calls", msgs.count { it.type == Nxdn.VCALL && it.src == 1001 } <= 5)
            assertTrue("gap $gap: $calls", (2002 to 200) in calls)
        }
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
