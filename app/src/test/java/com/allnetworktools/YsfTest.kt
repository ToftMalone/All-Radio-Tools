package com.allnetworktools

import com.allnetworktools.data.sdr.ImbeDecoder
import com.allnetworktools.data.sdr.Ysf
import com.allnetworktools.data.sdr.YsfEvent
import com.allnetworktools.data.sdr.YsfReader
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.sqrt
import kotlin.random.Random
import com.allnetworktools.data.sdr.Dmr

class YsfTest {
    @Test
    fun layersRoundTrip() {
        val f = Ysf.Fich(fi = 1, cm = 3, fn = 4, ft = 6, dt = 2, sqlCode = 77)
        val air = Ysf.fichEncode(f)
        assertEquals(200, air.size)
        assertEquals(f, Ysf.fichDecode(FloatArray(200) { if (air[it] == 1) 1f else -1f }, 0))
        val bytes = "F4ABC     EVERYONE  ".toByteArray()
        val u = Ysf.dchEncode(bytes)
        assertTrue(bytes.contentEquals(Ysf.dchDecode(FloatArray(u.size) { if (u[it] == 1) 1f else -1f })))
        val v = IntArray(49) { (it * 5 + 1) % 3 % 2 }
        val e = Ysf.vd2Encode(v)
        e[5] = 1 - e[5]
        assertTrue(v.contentEquals(Ysf.vd2Decode(e)))
    }

    @Test
    fun decodesTransmission() {
        val ev = ArrayList<YsfEvent>()
        val rx = YsfReader { ev += it }
        val sym = ArrayList<Int>()
        sym += Ysf.headerFrame(0, "ALL", "F4ABC").toList()
        for (fn in 0 until 6) sym += Ysf.vd2Frame(fn, "F4ABC     ".toByteArray()) { i -> IntArray(49) { (it + i + fn) % 2 } }.toList()
        sym += Ysf.headerFrame(2, "ALL", "F4ABC").toList()
        val rnd = Random(9)
        val sps = 50_000.0 / 4800
        val unit = 900.0
        val lead = 5000
        val n = lead + (sym.size * sps).toInt() + 5000
        for (i in 0 until n) {
            val k = ((i - lead) / sps).toInt()
            val v = if (i >= lead && k < sym.size) sym[k] * unit else 0.0
            rx.push((v - 200 + (rnd.nextDouble() - 0.5) * 300).toFloat())
        }
        val hdr = ev.filterIsInstance<YsfEvent.Header>()
        assertEquals(2, hdr.size)
        assertEquals("F4ABC", hdr[0].src)
        assertEquals("ALL", hdr[0].dst)
        assertTrue(hdr[1].end)
        assertEquals(30, ev.count { it is YsfEvent.Voice })
    }

    // ---- Voice FR mode ("VW", issue #40): IMBE frames

    /** 32 distinct IMBE frames (88 parameter bits each, on air as P25 sends them), a pitch glide. */
    private val vw = List(32) { ImbeFrames.frame(ImbeFrames.params(40 + 3 * it, it % 2, 30 + it % 5, Random(it))) }

    /** Header, the CSD3 frame (two voice frames), six whole frames (thirty), terminator: [hit] may damage each frame. */
    private fun vwTransmission(hit: (IntArray) -> IntArray = { it }): List<Int> {
        val sym = ArrayList<Int>()
        sym += Ysf.headerFrame(0, "ALL", "F4ABC", dt = 3).toList()
        sym += Ysf.vwSubFrame("**12345678ABCDEFGHIJ".toByteArray()) { i -> hit(vw[i - 3]) }.toList()
        for (f in 0 until 6) sym += Ysf.vwFrame((f + 1) % 7, 6) { i -> hit(vw[2 + 5 * f + i]) }.toList()
        sym += Ysf.headerFrame(2, "ALL", "F4ABC", dt = 3).toList()
        return sym
    }

    private fun hear(sym: List<Int>, amp: Double = 4.0, seed: Long = 3): Pair<List<YsfEvent.Header>, List<FloatArray>> {
        val ev = ArrayList<YsfEvent>()
        val rx = YsfReader { ev += it }
        for (x in FskAir.hz(sym.toIntArray(), 4800.0, 900.0, amp, seed)) rx.push(x)
        return ev.filterIsInstance<YsfEvent.Header>() to ev.filterIsInstance<YsfEvent.Voice>().map { it.pcm }
    }

    /** The sound of the 32 frames decoded straight from their bits, in order. */
    private fun reference(): List<FloatArray> {
        val dec = ImbeDecoder()
        return vw.map { f -> FloatArray(160).also { dec.decode(f, 0, it) } }
    }

    @Test
    fun voiceFullRateIsPlayed() {
        val (hdr, voice) = hear(vwTransmission())
        assertEquals(2, hdr.size)
        assertEquals("F4ABC", hdr[0].src)
        assertEquals("ALL", hdr[0].dst)
        assertEquals(3, hdr[0].dt)
        assertTrue(hdr[1].end)
        assertEquals(32, voice.size)
        reference().forEachIndexed { i, want -> assertArrayEquals("frame $i", want, voice[i], 0f) }
        assertTrue(voice.drop(4).all { p -> sqrt(p.map { it * it }.average()) > 0.01 })
    }

    /** A few bit errors in every IMBE frame (one in each Golay word and in the first Hamming word): the same sound. */
    @Test
    fun voiceFullRateBitErrorsAreCorrected() {
        val rnd = Random(4)
        val (_, voice) = hear(vwTransmission { f -> f.copyOf().also { g -> for (cw in 0 until 5) { val j = ImbeFrames.positions(cw).random(rnd); g[j] = g[j] xor 1 } } })
        assertEquals(32, voice.size)
        reference().forEachIndexed { i, want -> assertArrayEquals("frame $i", want, voice[i], 0f) }
    }

    /** The IMBE parameters come out of the air: pitch and harmonics of the last frame. */
    @Test
    fun voiceFullRateParameters() {
        val got = ImbeDecoder()
        val pcm = FloatArray(160)
        val sym = Ysf.vwFrame(1, 6) { vw[it] }
        // Straight from the frame's soft bits as the reader takes them (symbols 120 on, past sync and FICH).
        val bits = IntArray(720) { k -> val d = Dmr.symbolToDibit(sym[120 + k / 2]); if (k % 2 == 0) d shr 1 else d and 1 }
        for (i in 0 until 5) got.decode(bits, 144 * i, pcm)
        assertEquals(0, got.lastErrors)
        assertEquals(ImbeFrames.w0(40 + 12), got.w0.toDouble(), 1e-6)
        assertEquals(ImbeFrames.harmonics(40 + 12), got.harmonics)
    }

    /**
     * Weak (amplitude 1.1, C/N about 3.8 dB in 12.5 kHz): 320 of the 320 frames played, none named wrong. A terminator
     * whose FICH failed was played as five more frames of noise (330 before): it is now read as the end.
     */
    @Test
    fun voiceFullRateWeak() {
        var n = 0
        for (t in 0 until 10) {
            val (hdr, voice) = hear(vwTransmission(), 1.1, 100L + t)
            assertTrue(hdr.all { it.src == "F4ABC" })
            n += voice.size
        }
        println("YSF VW voice frames at amplitude 1.1: $n of 320")
        assertTrue("$n", n in 280..320)
    }

    // ---- reviews of issue #40: frames taken on the last FICH

    /** The FICH of a frame's symbols made unreadable (its 100 symbols turned over), its sync and payload kept. */
    private fun lostFich(sym: IntArray) = sym.copyOf().also { for (k in 20 until 120) it[k] = -it[k] }

    /**
     * V/D mode 1 carries a DCH in each voice frame where a terminator has its CSD1: a frame whose FICH failed was taken
     * as the end of the call, its voice dropped. It is played, and the call ends on its terminator only.
     */
    @Test
    fun voiceMode1LostFichIsNotTheEnd() {
        val amb = List(30) { AmbeFrames.frame(AmbeFrames.params(40 + it, 0, 20, Random(it))) }
        val sym = ArrayList<Int>()
        sym += Ysf.headerFrame(0, "ALL", "F4ABC", dt = 0).toList()
        for (f in 0 until 6) {
            val fr = Ysf.vd1Frame(f, 5, "ALL       F4ABC     ".toByteArray()) { i -> amb[5 * f + i] }
            sym += (if (f == 2 || f == 3) lostFich(fr) else fr).toList()
        }
        sym += Ysf.headerFrame(2, "ALL", "F4ABC", dt = 0).toList()
        val (hdr, voice) = hear(sym)
        assertEquals(2, hdr.size)
        assertTrue(!hdr[0].end && hdr[1].end)
        assertEquals(30, voice.size)
    }

    /**
     * The two frames after the CSD3 frame with their FICH lost: guessed from the CSD3 frame (frame 0 of 1), the second
     * came out as frame 0 of 1 again and lost its first three voice frames. All 32 are played.
     */
    @Test
    fun voiceFullRateGuessIsNeverTheCsd3Frame() {
        val sym = ArrayList<Int>()
        sym += Ysf.headerFrame(0, "ALL", "F4ABC", dt = 3).toList()
        sym += Ysf.vwSubFrame("**12345678ABCDEFGHIJ".toByteArray()) { i -> vw[i - 3] }.toList()
        for (f in 0 until 6) {
            val fr = Ysf.vwFrame((f + 1) % 7, 6) { i -> vw[2 + 5 * f + i] }
            sym += (if (f < 2) lostFich(fr) else fr).toList()
        }
        sym += Ysf.headerFrame(2, "ALL", "F4ABC", dt = 3).toList()
        val (_, voice) = hear(sym)
        assertEquals(32, voice.size)
        reference().forEachIndexed { i, want -> assertArrayEquals("frame $i", want, voice[i], 0f) }
    }

    /** The CSD3 frame missed after the header: the next frame, numbered 0 of 6, still plays its five voice frames. */
    @Test
    fun voiceFullRateFrame0AfterHeaderIsVoice() {
        val sym = ArrayList<Int>()
        sym += Ysf.headerFrame(0, "ALL", "F4ABC", dt = 3).toList()
        for (f in 0 until 6) sym += Ysf.vwFrame(f % 7, 6) { i -> vw[2 + 5 * f + i] }.toList()
        sym += Ysf.headerFrame(2, "ALL", "F4ABC", dt = 3).toList()
        val (_, voice) = hear(sym)
        assertEquals(30, voice.size)
        val dec = ImbeDecoder()
        val got = vw.drop(2).map { f -> FloatArray(160).also { dec.decode(f, 0, it) } }
        for (i in 0 until 30) assertArrayEquals("frame $i", got[i], voice[i], 0f)
    }

    /**
     * A frame on the clock whose FICH failed and whose bits are not voice is dropped, but the clock still reads the next
     * one where it is due: there its sync is too damaged for the search, and its voice used to be lost with it.
     */
    @Test
    fun rejectedGuessKeepsTheClock() {
        val rnd = Random(5)
        val sym = ArrayList<Int>()
        sym += Ysf.headerFrame(0, "ALL", "F4ABC", dt = 3).toList()
        sym += Ysf.vwSubFrame("**12345678ABCDEFGHIJ".toByteArray()) { i -> vw[i - 3] }.toList()
        for (f in 0 until 6) {
            var fr = Ysf.vwFrame((f + 1) % 7, 6) { i -> vw[2 + 5 * f + i] }
            if (f == 2) fr = lostFich(fr).also { for (k in 120 until it.size) it[k] = intArrayOf(-3, -1, 1, 3)[rnd.nextInt(4)] }
            if (f == 3) fr = fr.copyOf().also { for (k in intArrayOf(1, 9, 17)) it[k] = -it[k] }
            sym += fr.toList()
        }
        sym += Ysf.headerFrame(2, "ALL", "F4ABC", dt = 3).toList()
        val (_, voice) = hear(sym)
        assertEquals(27, voice.size)
    }
}
