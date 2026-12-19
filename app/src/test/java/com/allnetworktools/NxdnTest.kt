package com.allnetworktools

import com.allnetworktools.data.sdr.AmbeDecoder
import com.allnetworktools.data.sdr.ListenMode
import com.allnetworktools.data.sdr.ListenReceiver
import com.allnetworktools.data.sdr.Nxdn
import com.allnetworktools.data.sdr.NxdnEvent
import com.allnetworktools.data.sdr.NxdnReader
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

class NxdnTest {
    @Test
    fun channelsRoundTrip() {
        val rnd = Random(3)
        for (c in Nxdn.Ch.entries) {
            val info = IntArray(c.info) { rnd.nextInt(2) }
            val air = Nxdn.encode(c, info)
            assertEquals(c.air, air.size)
            val soft = FloatArray(air.size) { if (air[it] == 1) 1f else -1f }
            for (k in 0 until 4) soft[rnd.nextInt(soft.size)] *= -1f
            assertTrue(c.name, Nxdn.decode(c, soft, 0)!!.contentEquals(info))
        }
        val m = Nxdn.Msg(Nxdn.VCALL, callType = 1, src = 1001, dst = 200, option = 0x80)
        assertEquals(m, Nxdn.parse(Nxdn.build(m, 80), 0, 80))
        val l = Nxdn.Lich(1, 2, 3, 1)
        assertEquals(l, Nxdn.lichDecode(Nxdn.lichEncode(l)))
    }

    private fun fm(sym: IntArray, symRate: Int, rnd: Random): FloatArray {
        val sps = 50_000.0 / symRate
        val lead = 5000
        val n = lead + (sym.size * sps).toInt() + 5000
        val unit = NxdnReader.outerHz(symRate) / 3
        return FloatArray(n) { i ->
            val k = ((i - lead) / sps).toInt()
            val v = if (i >= lead && k < sym.size) sym[k] * unit else 0.0
            (v + 300 + rnd.nextGaussian() * 0.15 * unit).toFloat()
        }
    }

    private fun Random.nextGaussian(): Double {
        val u = nextDouble().coerceAtLeast(1e-12); val v = nextDouble()
        return kotlin.math.sqrt(-2 * kotlin.math.ln(u)) * kotlin.math.cos(2 * Math.PI * v)
    }

    @Test
    fun decodesCallsAtBothRates() {
        for (rate in intArrayOf(2400, 4800)) {
            val msgs = ArrayList<Nxdn.Msg>()
            var voice = 0
            val rx = NxdnReader { e -> when (e) { is NxdnEvent.Message -> msgs += e.msg; is NxdnEvent.Voice -> voice++ } }
            val call = Nxdn.Msg(Nxdn.VCALL, callType = 1, src = 1001, dst = 200)
            val rnd = Random(rate)
            val sym = Nxdn.callSymbols(call, 5, 3) { f -> IntArray(72) { (f * 7 + it * 13) % 2 } }
            for (x in fm(sym, rate, rnd)) rx.push(x)
            val vc = msgs.filter { it.type == Nxdn.VCALL }
            assertTrue("rate $rate: ${msgs.size}", vc.size >= 2)
            assertEquals(1001, vc.first().src)
            assertEquals(200, vc.first().dst)
            assertNotNull(msgs.firstOrNull { it.type == Nxdn.TX_REL })
            assertEquals(3 * 4 * 4, voice)
        }
    }

    // ---- issue #40: the sound pulsing ("vibrato") in NXDN calls

    /**
     * Builds a traffic channel frame by frame: a preamble, then FACCH1 headers and voice frames as asked. At [rate] 4800
     * (NXDN96) a frame lasts 40 ms but its four voice frames 80 ms, so each voice frame is followed by one without voice
     * (a SACCH-only frame), as dsd-fme sees voice and data frames mixed in NXDN96.
     */
    private class Air(val rate: Int = 2400, val ran: Int = 5) {
        val sym = ArrayList<Int>().apply { repeat(24) { add(if (it % 2 == 1) -3 else 3) } }
        private var sfPart = 0

        fun facch(m: Nxdn.Msg) {
            val p = Nxdn.encode(Nxdn.Ch.Sacch, Nxdn.sacchInfo(0, ran, null)) + Nxdn.encode(Nxdn.Ch.Facch1, Nxdn.build(m, 80)) + Nxdn.encode(Nxdn.Ch.Facch1, Nxdn.build(m, 80))
            sym += Nxdn.frame(Nxdn.Lich(Nxdn.RTCH, 0, 0, 1), p).toList()
            sfPart = 0
        }

        /** One superframe frame of [call] with four voice frames, or with its first half stolen by a FACCH1 VCALL. */
        fun voice(call: Nxdn.Msg, v: IntArray, steal: Boolean = false) {
            val f = sfPart++ % 4
            var p = Nxdn.encode(Nxdn.Ch.Sacch, Nxdn.sacchInfo(3 - f, ran, Nxdn.build(call, 72), 18 * f))
            if (steal) { p += Nxdn.encode(Nxdn.Ch.Facch1, Nxdn.build(call, 80)); p += v; p += v } else repeat(4) { p += v }
            sym += Nxdn.frame(Nxdn.Lich(Nxdn.RTCH, Nxdn.FCT_SACCH_SF, if (steal) 1 else 3, 1), p).toList()
            pad()
        }

        /** A frame's worth of nothing: a voice frame the receiver misses. */
        fun gap() { repeat(Nxdn.FRAME) { sym += 0 }; sfPart++; pad() }

        /** A frame of user data (UDCH, LICH function 1) in place of a voice frame: no SACCH, no voice. */
        fun udch(rnd: Random) {
            sym += Nxdn.frame(Nxdn.Lich(Nxdn.RTCH, 1, 3, 1), IntArray(348) { rnd.nextInt(2) }).toList()
            sfPart++; pad()
        }

        private val fill = Random(11)

        private fun pad() {
            if (rate != 4800) return
            val p = Nxdn.encode(Nxdn.Ch.Sacch, Nxdn.sacchInfo(0, ran, null)) + IntArray(288) { fill.nextInt(2) }
            sym += Nxdn.frame(Nxdn.Lich(Nxdn.RTCH, 3, 0, 1), p).toList()
        }
    }

    private fun decodeAir(sym: List<Int>, rate: Int, offset: (Double) -> Unit = {}): FloatArray {
        val out = ArrayList<Float>()
        val rx = NxdnReader(onCarrierOffset = offset) { e -> if (e is NxdnEvent.Voice) e.pcm.forEach { out += it } }
        for (x in fm(sym.toIntArray(), rate, Random(rate))) rx.push(x)
        return out.toFloatArray()
    }

    private fun rms20(a: FloatArray) = DoubleArray(a.size / 160) { w -> sqrt((0 until 160).sumOf { (a[w * 160 + it] * a[w * 160 + it]).toDouble() } / 160) }

    private val steady = AmbeFrames.frame(AmbeFrames.params(40, 0, 20, Random(1)))

    /**
     * A FACCH1 VCALL steals half a frame once a superframe, as radios do during a call: the decoder used to be made anew
     * on it, its gain back to nothing and climbing for 160 ms, and the voice pulsed at 3 Hz (NXDN48) or 6 Hz (NXDN96).
     * Now the 20 ms loudness stays level through the call, the stolen frames filled in.
     */
    @Test
    fun voiceStaysLevelThroughFacchSteals() {
        for (rate in intArrayOf(2400, 4800)) {
            val call = Nxdn.Msg(Nxdn.VCALL, callType = 1, src = 1001, dst = 200)
            val air = Air(rate)
            air.facch(call)
            repeat(40) { f -> air.voice(call, steady, steal = f % 4 == 0 && f > 0) }
            air.facch(call.copy(type = Nxdn.TX_REL))
            val e = rms20(decodeAir(air.sym, rate))
            val body = e.drop(10)
            val median = body.sorted()[body.size / 2]
            val min = body.minOrNull()!!
            assertTrue("rate $rate: min %.3f median %.3f".format(min, median), median > 0.01 && min / median > 0.5)
            // Every voice slot comes out, stolen ones included: 40 frames of four, 3.2 s of sound for 3.2 s of air. Not
            // more at 4800: four voice frames to an NXDN96 frame of 40 ms used to come out at twice the speed.
            assertEquals("rate $rate", 160, e.size)
        }
    }

    /**
     * Frames the sync search misses during a call: their voice frames are filled in, so the sound stays in step. The
     * first three repeat the last frame heard, then the sound fades and mutes; the voice after the gap comes back at its
     * level at once, the decoder not started over (it took 180 ms to climb back, the pulse of issue #40).
     */
    @Test
    fun missedFrameIsFilledIn() {
        for (rate in intArrayOf(2400, 4800)) for (missed in 1..3) {
            val call = Nxdn.Msg(Nxdn.VCALL, callType = 1, src = 1001, dst = 200)
            val air = Air(rate)
            air.facch(call)
            repeat(12 + missed - 1) { f -> if (f in 6 until 6 + missed) air.gap() else air.voice(call, steady) }
            air.facch(call.copy(type = Nxdn.TX_REL))
            val e = rms20(decodeAir(air.sym, rate))
            val what = "rate $rate missed $missed"
            assertEquals(what, 4 * (12 + missed - 1), e.size)
            for (k in 24 until 27) assertTrue("$what frame $k: ${e[k]}", e[k] > 0.5 * e[23])
            val after = 24 + 4 * missed
            for (k in after until e.size) assertTrue("$what frame $k: ${e[k]}", e[k] > 0.5 * e[23])
        }
    }

    /** A data frame (UDCH) inside a call is not played as voice: it is filled in as a frame missed would be. */
    @Test
    fun dataFrameIsNotVoice() {
        for (rate in intArrayOf(2400, 4800)) {
            val call = Nxdn.Msg(Nxdn.VCALL, callType = 1, src = 1001, dst = 200)
            fun air(data: Boolean) = Air(rate).apply {
                facch(call)
                repeat(10) { f -> if (f == 5) { if (data) udch(Random(7)) else gap() } else voice(call, steady) }
                facch(call.copy(type = Nxdn.TX_REL))
            }.sym
            val got = decodeAir(air(true), rate)
            val want = decodeAir(air(false), rate)
            assertEquals("rate $rate", want.size, got.size)
            for (i in want.indices) assertEquals("rate $rate sample $i", want[i], got[i], 1e-6f)
        }
    }

    /** Voice of a call as a decoder made for it alone would give it, for [n] frames of [v]. */
    private fun fresh(v: IntArray, n: Int): FloatArray {
        val d = AmbeDecoder()
        val out = FloatArray(160 * n)
        repeat(n) { d.decode(v, 0, out, 160 * it) }
        return out
    }

    /** A new call does start from a decoder of its own: another source without a release between, or after one. */
    @Test
    fun newCallStartsFreshDecoder() {
        val loud = AmbeFrames.frame(AmbeFrames.params(40, 0, 30, Random(2)))
        val quiet = AmbeFrames.frame(AmbeFrames.params(60, 0, 4, Random(3)))
        val a = Nxdn.Msg(Nxdn.VCALL, callType = 1, src = 1001, dst = 200)
        val b = Nxdn.Msg(Nxdn.VCALL, callType = 1, src = 1002, dst = 200)
        for (released in listOf(false, true)) for (rate in intArrayOf(2400, 4800)) {
            val air = Air(rate)
            air.facch(a)
            repeat(4) { air.voice(a, loud) }
            if (released) air.facch(a.copy(type = Nxdn.TX_REL))
            val second = if (released) a else b
            air.facch(second)
            repeat(4) { air.voice(second, quiet) }
            air.facch(second.copy(type = Nxdn.TX_REL))
            val got = decodeAir(air.sym, rate)
            assertEquals("released $released rate $rate", 32 * 160, got.size)
            val want = fresh(quiet, 16)
            for (i in want.indices) assertEquals("released $released rate $rate sample $i", want[i], got[16 * 160 + i], 1e-6f)
        }
    }

    /** Each NXDN frame read tells the carrier's offset, for the receiver's AFC (issue #40): [fm] puts it at +300 Hz. */
    @Test
    fun syncsGiveCarrierOffset() {
        for (rate in intArrayOf(2400, 4800)) {
            val got = ArrayList<Double>()
            val call = Nxdn.Msg(Nxdn.VCALL, callType = 1, src = 1001, dst = 200)
            decodeAir(Nxdn.callSymbols(call, 5, 2) { steady }.toList(), rate) { got += it }
            assertEquals("rate $rate", 2 * 4 + 2, got.size)
            for (hz in got) assertEquals("rate $rate", 300.0, hz, 60.0)
        }
    }

    private class Heard(val audio: FloatArray, val rx: ListenReceiver, val locked: Boolean)

    /** An NXDN call heard through the Listen tool, [errHz] off the tuned frequency, and whether the AFC locked. */
    private fun listen(rate: Int, errHz: Double, steals: Boolean): Heard {
        val got = ArrayList<Float>()
        val rx = ListenReceiver { b, k -> for (i in 0 until k) got += b[i] }
        rx.mode = ListenMode.Dv
        rx.offsetHz = 0.0
        val call = Nxdn.Msg(Nxdn.VCALL, callType = 1, src = 1001, dst = 200)
        val air = Air(rate)
        air.facch(call)
        repeat(24) { f -> air.voice(call, steady, steal = steals && f % 4 == 0 && f > 0) }
        air.facch(call.copy(type = Nxdn.TX_REL))
        val sym = air.sym
        val fs = 2_000_000.0
        val sps = fs / rate
        val unit = NxdnReader.outerHz(rate) / 3
        val lead = 200_000
        val tot = lead + (sym.size * sps).toInt() + 400_000
        val buf = ByteArray(2 * 65536)
        var ph = 0.0
        var fsm = 0.0
        var i = 0
        var locked = false
        while (i < tot) {
            val c = minOf(65536, tot - i)
            for (k in 0 until c) {
                val j = i + k
                val s = ((j - lead) / sps).toInt()
                val f = if (j >= lead && s < sym.size) sym[s] * unit else 0.0
                fsm += (f - fsm) * 0.01
                ph += 2 * PI * (fsm + errHz) / fs
                buf[2 * k] = (100 * cos(ph)).toInt().toByte(); buf[2 * k + 1] = (100 * sin(ph)).toInt().toByte()
            }
            rx.feed(buf, 2 * c)
            i += c
            if (i > lead && i < lead + sym.size * sps) locked = locked || rx.dvLocked
        }
        return Heard(got.toFloatArray(), rx, locked)
    }

    /** NXDN's syncs now feed the Listen tool's AFC: a radio 1.5 kHz off is followed and the narrow filter used. */
    @Test
    fun listenAfcFollowsNxdn() {
        for (rate in intArrayOf(2400, 4800)) {
            val h = listen(rate, 1_500.0, steals = false)
            assertEquals("rate $rate", 1_500.0, h.rx.dvAfcHz, 150.0)
            assertTrue("rate $rate: never locked", h.locked)
        }
    }

    /**
     * Through the Listen tool, voice that comes a frame at a time is held [ListenReceiver.DV_PREBUF] samples before it
     * is played: no gap in the sound from the first voice sample to the last, steals included.
     */
    @Test
    fun listenVoiceHasNoGaps() {
        for (rate in intArrayOf(2400, 4800)) {
            val a = listen(rate, 0.0, steals = true).audio
            val first = a.indexOfFirst { it != 0f }
            val last = a.indexOfLast { it != 0f }
            assertTrue("rate $rate: no voice", first >= 0)
            var run = 0
            var longest = 0
            for (k in first..last) { if (a[k] == 0f) { run++; longest = maxOf(longest, run) } else run = 0 }
            assertTrue("rate $rate: $longest samples of silence in the call", longest < 20)
        }
    }

    /**
     * A call joined late whose SACCHs never came two on one frame clock (each followed by a frame with a SACCH of another
     * RAN), so that the SACCH opening a call that may be was also the last part of the call's message: the call named
     * then was made anew, its voice lost and the next SACCH left to open it again. It is confirmed and played at once.
     */
    @Test
    fun lateCallNamedByItsOpeningSacchPlays() {
        val call = Nxdn.Msg(Nxdn.VCALL, callType = 1, src = 1001, dst = 200)
        val sf = Nxdn.build(call, 72)
        val sym = ArrayList<Int>().apply { repeat(24) { add(if (it % 2 == 1) -3 else 3) } }
        fun frame(part: Int, ran: Int) {
            var p = Nxdn.encode(Nxdn.Ch.Sacch, Nxdn.sacchInfo(3 - part, ran, sf, 18 * part))
            repeat(4) { p += steady }
            sym += Nxdn.frame(Nxdn.Lich(Nxdn.RTCH, Nxdn.FCT_SACCH_SF, 3, 1), p).toList()
        }
        frame(0, 5)
        for (part in 1..3) { frame(part, 9); frame(part, 5) }
        for (f in 0 until 4) frame(f, 5)
        val p = Nxdn.encode(Nxdn.Ch.Sacch, Nxdn.sacchInfo(0, 5, null)) + Nxdn.encode(Nxdn.Ch.Facch1, Nxdn.build(call.copy(type = Nxdn.TX_REL), 80)).let { it + it }
        sym += Nxdn.frame(Nxdn.Lich(Nxdn.RTCH, 0, 0, 1), p).toList()
        var named = 0
        var voice = 0
        val rx = NxdnReader { e -> when (e) { is NxdnEvent.Message -> if (e.msg.type == Nxdn.VCALL) named++; is NxdnEvent.Voice -> voice++ } }
        for (x in fm(sym.toIntArray(), 2400, Random(7))) rx.push(x)
        assertTrue("$named", named >= 1)
        // The frame that named it and the four after it: 20 voice frames (16 before).
        assertEquals(20, voice)
    }
}
