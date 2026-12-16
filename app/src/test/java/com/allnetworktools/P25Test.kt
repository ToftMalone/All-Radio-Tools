package com.allnetworktools

import com.allnetworktools.data.sdr.ListenMode
import com.allnetworktools.data.sdr.ListenReceiver
import com.allnetworktools.data.sdr.P25
import com.allnetworktools.data.sdr.P25Event
import com.allnetworktools.data.sdr.P25Reader
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

class P25Test {
    @Test
    fun codes() {
        val nid = P25.nidEncode(0x293, P25.LDU1)
        for (i in intArrayOf(3, 17, 40)) nid[i] = 1 - nid[i]
        assertEquals(0x293 to P25.LDU1, P25.nidDecode(nid))
        val lc = P25.Lc(P25.LC_GROUP, 0, 0x80, 1234, 567890)
        val hex = IntArray(24); P25.lcHex(lc).copyInto(hex); P25.rsEncode(hex, 24, 12)
        hex[2] = hex[2] xor 0x15; hex[9] = hex[9] xor 0x3F; hex[20] = hex[20] xor 1
        assertTrue(P25.rsDecode(hex, 24, 12))
        assertEquals(lc, P25.lcParse(hex.copyOf(12)))
        assertTrue(lc.emergency)
    }

    @Test
    fun decodesLdu1() {
        val ev = ArrayList<P25Event>()
        val rx = P25Reader { ev += it }
        val lc = P25.Lc(P25.LC_UNIT, 0, 0x40, 4001, 4002)
        val sym = P25.ldu1Symbols(0x293, lc).toList() + P25.ldu1Symbols(0x293, lc).toList()
        val rnd = Random(8)
        val sps = 50_000.0 / 4800
        val lead = 5000
        for (i in 0 until lead + (sym.size * sps).toInt() + 5000) {
            val k = ((i - lead) / sps).toInt()
            val v = if (i >= lead && k < sym.size) sym[k] * 600.0 else 0.0
            rx.push((v - 250 + (rnd.nextDouble() - 0.5) * 250).toFloat())
        }
        val calls = ev.filterIsInstance<P25Event.Call>()
        assertEquals(1, calls.size)
        assertEquals(0x293, calls[0].nac)
        assertEquals(lc, calls[0].lc)
        assertTrue(calls[0].lc.encrypted)
    }

    // ---- voice (issue #40)

    private val steady = ImbeFrames.frame(ImbeFrames.params(60, 1, 30, Random(1)))
    private val clearLc = P25.Lc(P25.LC_GROUP, 0, 0x00, 101, 7001)

    /** A call of [ldus] LDUs, LDU1 and LDU2 in turn, then a TDU; [skip] LDUs sent as silence instead. */
    private fun call(ldus: Int, lc: P25.Lc = clearLc, algId: Int = 0x80, skip: Set<Int> = emptySet()): List<Int> {
        val sym = ArrayList<Int>()
        for (k in 0 until ldus) {
            val f = if (k % 2 == 0) P25Air.ldu(0x293, P25.LDU1, P25Air.lcHex(lc), List(9) { steady })
            else P25Air.ldu(0x293, P25.LDU2, P25Air.esHex(algId, if (algId == 0x80) 0 else 0x1234), List(9) { steady })
            if (k in skip) repeat(f.size) { sym += 0 } else sym += f.toList()
        }
        sym += P25Air.tdu(0x293).toList()
        return sym
    }

    private fun fm(sym: List<Int>, offsetHz: Double, rnd: Random): FloatArray {
        val sps = 50_000.0 / 4800
        val lead = 5000
        // The reader waits for an LDU's length after each sync, a terminator's too: noise goes on after the call.
        return FloatArray(lead + (sym.size * sps).toInt() + 12_000) { i ->
            val k = ((i - lead) / sps).toInt()
            val v = if (i >= lead && k < sym.size) sym[k] * 600.0 else 0.0
            (v + offsetHz + (rnd.nextDouble() - 0.5) * 250).toFloat()
        }
    }

    private class Heard(val ev: List<P25Event>, val offsets: List<Double>) {
        val voice get() = ev.filterIsInstance<P25Event.Voice>()
        val calls get() = ev.filterIsInstance<P25Event.Call>()
    }

    private fun hear(sym: List<Int>, offsetHz: Double = 300.0): Heard {
        val ev = ArrayList<P25Event>()
        val off = ArrayList<Double>()
        val rx = P25Reader(onCarrierOffset = { off += it }) { ev += it }
        for (x in fm(sym, offsetHz, Random(4))) rx.push(x)
        return Heard(ev, off)
    }

    private fun rms(pcm: FloatArray) = sqrt(pcm.sumOf { (it * it).toDouble() } / pcm.size)

    /** (d) Two superframes (720 ms): nine IMBE frames per LDU, 18 per 360 ms, speech after the first few. */
    @Test
    fun superframeGivesVoice() {
        val h = hear(call(4))
        assertEquals(36, h.voice.size)
        assertEquals(1, h.calls.size)
        assertFalse(h.calls[0].encrypted)
        assertEquals(1, h.ev.count { it is P25Event.End })
        // The call is named before its voice is played.
        assertTrue(h.ev.indexOfFirst { it is P25Event.Call } < h.ev.indexOfFirst { it is P25Event.Voice })
        for (v in h.voice.drop(6)) assertTrue("rms ${rms(v.pcm)}", rms(v.pcm) > 0.02)
        // Each NID tells where the carrier is: 300 Hz up here.
        assertEquals(5, h.offsets.size)
        for (hz in h.offsets) assertEquals(300.0, hz, 60.0)
    }

    /** An LDU the sync search missed in a call: its 180 ms filled, so the sound keeps its time. */
    @Test
    fun missedLduIsFilledIn() {
        val h = hear(call(6, skip = setOf(2)))
        assertEquals(54, h.voice.size)
    }

    /** (e) An encrypted call, by its link control or by its LDU2 alone, gives no sound and is shown encrypted. */
    @Test
    fun encryptedCallsAreMuted() {
        val byLc = hear(call(4, lc = clearLc.copy(svcOpts = 0x40)))
        assertEquals(0, byLc.voice.size)
        assertTrue(byLc.calls.all { it.encrypted })
        // AES (0x84) said only in the encryption sync: the first LDU1's voice was held for it, then dropped.
        val byEs = hear(call(4, algId = 0x84))
        assertEquals(0, byEs.voice.size)
        assertTrue(byEs.calls.last().encrypted)
        // Algorithm 0x80 is clear voice.
        assertEquals(36, hear(call(4, algId = 0x80)).voice.size)
    }

    /**
     * A call whose TDU was lost, then seconds later the same radio on the same talkgroup: a new call, with its own
     * encryption check, not the old one carried on.
     */
    @Test
    fun lostTerminatorEndsCallAfterGap() {
        val gap = List(4800 * 3) { 0 }
        fun noTdu(sym: List<Int>) = sym.dropLast(P25Air.tdu(0x293).size)
        // Clear, then encrypted in its LDU2 alone: the second call's first LDU1 is held back and dropped, not played.
        val h = hear(noTdu(call(4)) + gap + call(4, algId = 0x84))
        assertEquals(36, h.voice.size)
        // The new call is shown by its LDU1, then shown encrypted by its LDU2.
        assertEquals(3, h.calls.size)
        assertTrue(h.calls.last().encrypted)
        assertEquals(2, h.ev.count { it is P25Event.End })
        // Encrypted, then clear: the second call is heard whole.
        val back = hear(noTdu(call(4, algId = 0x84)) + gap + call(4))
        assertEquals(36, back.voice.size)
        assertFalse(back.calls.last().encrypted)
    }

    /** (d) Through the Listen tool in DV mode, [errHz] off: voice from start to end of the call, with no gap. */
    @Test
    fun listenPlaysP25Voice() {
        for (errHz in doubleArrayOf(0.0, 1_000.0)) listenAt(errHz)
    }

    private fun listenAt(errHz: Double) {
        val got = ArrayList<Float>()
        val rx = ListenReceiver { b, k -> for (i in 0 until k) got += b[i] }
        rx.mode = ListenMode.Dv
        rx.offsetHz = 0.0
        val sym = call(8)
        val fs = 2_000_000.0
        val sps = fs / 4800
        val lead = 200_000
        // Sound comes some 420 ms after the air: an LDU is decoded whole (180 ms), a call's first one is held for its
        // encryption sync (180 ms more), then the 60 ms cushion.
        val tot = lead + (sym.size * sps).toInt() + 1_200_000
        val buf = ByteArray(2 * 65536)
        var ph = 0.0
        var fsm = 0.0
        var i = 0
        while (i < tot) {
            val c = minOf(65536, tot - i)
            for (k in 0 until c) {
                val j = i + k
                val s = ((j - lead) / sps).toInt()
                val f = if (j >= lead && s < sym.size) sym[s] * 600.0 else 0.0
                fsm += (f - fsm) * 0.01
                ph += 2 * PI * (fsm + errHz) / fs
                buf[2 * k] = (100 * cos(ph)).toInt().toByte(); buf[2 * k + 1] = (100 * sin(ph)).toInt().toByte()
            }
            rx.feed(buf, 2 * c)
            i += c
        }
        assertEquals(errHz, rx.dvAfcHz, 150.0)
        val a = got.toFloatArray()
        val first = a.indexOfFirst { it != 0f }
        val last = a.indexOfLast { it != 0f }
        assertTrue("no voice", first >= 0)
        // Eight LDUs: 1.44 s of voice at 50 kS/s.
        val span = last - first + 1
        assertTrue("$errHz Hz off: voice lasted $span samples", span in 68_000..74_000)
        var run = 0
        var longest = 0
        for (k in first..last) { if (a[k] == 0f) { run++; longest = maxOf(longest, run) } else run = 0 }
        assertTrue("$longest samples of silence in the call", longest < 20)
        assertTrue(rms(a.copyOfRange(first + 10_000, last)) > 0.02)
    }
}

/** P25 phase 1 frames as a radio sends them, laid out after dsd's reading (p25p1_ldu1.c, p25p1_ldu2.c, p25p1_tdu.c). */
internal object P25Air {
    /** C4FM levels of the dibits (TIA-102.BAAA): 01 +3, 00 +1, 10 -1, 11 -3. */
    private fun level(d: Int) = when (d) { 1 -> 3; 0 -> 1; 2 -> -1; else -> -3 }

    /** Sync, NID, then [body] dibits, with a status symbol (here 2) after every 35 symbols. */
    private fun frame(nac: Int, duid: Int, body: List<Int>): IntArray {
        val nid = P25.nidEncode(nac, duid)
        val dib = List(32) { (nid[2 * it] shl 1) or nid[2 * it + 1] } + body
        val out = ArrayList<Int>(P25.SYNC.toList())
        var i = 0
        while (i < dib.size) { out += if (out.size % 36 == 35) level(2) else level(dib[i++]) }
        while (out.size % 36 != 0) out += level(2)
        return out.toIntArray()
    }

    /** 24 hexbits, each Hamming (10,6,3) coded, as six pieces of 20 dibits. */
    private fun pieces(hex: IntArray): List<List<Int>> {
        val bits = hex.flatMap { h -> val cw = P25.hamming10(h); List(10) { (cw shr (9 - it)) and 1 } }
        return List(6) { p -> List(20) { (bits[40 * p + 2 * it] shl 1) or bits[40 * p + 2 * it + 1] } }
    }

    private fun dibits(v: IntArray) = List(72) { (v[2 * it] shl 1) or v[2 * it + 1] }

    /** An LDU: V1 V2, then a piece of link control or encryption sync after each of V2 to V7, low speed data, V9. */
    fun ldu(nac: Int, duid: Int, hex: IntArray, voice: List<IntArray>): IntArray {
        val p = pieces(hex)
        val body = ArrayList<Int>()
        body += dibits(voice[0]); body += dibits(voice[1])
        for (k in 0 until 6) { body += p[k]; body += dibits(voice[2 + k]) }
        repeat(16) { body += 0 }
        body += dibits(voice[8])
        return frame(nac, duid, body).also { check(it.size == P25.LDU_LEN) }
    }

    fun lcHex(lc: P25.Lc) = IntArray(24).also { P25.lcHex(lc).copyInto(it); P25.rsEncode(it, 24, 12) }

    /** Message indicator (here a counter), algorithm, key: 96 bits in 16 hexbits, then RS(24,16,9). */
    fun esHex(algId: Int, keyId: Int): IntArray {
        val bits = IntArray(96)
        for (i in 0 until 72) bits[i] = (i / 7) and 1
        for (i in 0 until 8) bits[72 + i] = (algId shr (7 - i)) and 1
        for (i in 0 until 16) bits[80 + i] = (keyId shr (15 - i)) and 1
        val hex = IntArray(24)
        for (h in 0 until 16) { var v = 0; for (k in 0 until 6) v = (v shl 1) or bits[6 * h + k]; hex[h] = v }
        P25.rsEncode(hex, 24, 16)
        return hex
    }

    /** A terminator without link control: sync, NID, 28 dibits of nothing. */
    fun tdu(nac: Int) = frame(nac, P25.TDU, List(28) { 0 })
}
