package com.allnetworktools

import com.allnetworktools.data.sdr.Dmr
import com.allnetworktools.data.sdr.PmrChannel
import com.allnetworktools.data.sdr.PmrEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/** DMR calls joined in the middle: whether they are encrypted is read from the voice bursts themselves. */
class DmrLateEntryTest {
    private val clear = Dmr.Lc(0, 0, 0x00, 2081, 2_080_123)
    private val secret = Dmr.Lc(0, 0x10, 0x40, 99, 1234)

    private fun bitsOf(v: Long, n: Int) = IntArray(n) { ((v shr (n - 1 - it)) and 1).toInt() }

    @Test fun embeddedLinkControl() {
        for (lc in listOf(clear, secret, Dmr.Lc(3, 0, 0x80, 0xFFFFFF, 1))) {
            val tx = Dmr.embLcEncode(lc)
            assertEquals(lc, Dmr.embLcDecode(tx))
            // One wrong bit in every row is mended.
            for (r in 0 until 7) tx[8 * ((5 * r) % 16) + r] = tx[8 * ((5 * r) % 16) + r] xor 1
            assertEquals(lc, Dmr.embLcDecode(tx))
        }
        val centre = Dmr.embCentre(7, 3, IntArray(32) { it and 1 })
        val burst = IntArray(108) + centre + IntArray(108)
        burst[110] = burst[110] xor 1; burst[150] = burst[150] xor 1
        assertEquals(7 to 3, Dmr.embField(burst))
        // Noise is hardly ever taken for one.
        val rnd = Random(3)
        assertTrue((0 until 100_000).count { Dmr.embLcDecode(IntArray(128) { rnd.nextInt(2) }) != null } < 5)
    }

    /** [superframes] of voice on one slot of a simplex channel, their bursts B to E carrying [lc] (null: noise), maybe a header and a terminator. */
    private fun call(superframes: Int, lc: Dmr.Lc?, rnd: Random, header: Dmr.Lc? = null, end: Dmr.Lc? = null): List<Int> {
        val out = ArrayList<Int>()
        fun burst(bits: IntArray) {
            for (i in 0 until 132) out += Dmr.dibitToSymbol((bits[2 * i] shl 1) or bits[2 * i + 1])
            repeat(156) { out += 0 }
        }
        if (header != null) repeat(2) { burst(Dmr.dataBurst(1, 1, Dmr.bptcEncode(Dmr.lcInfo(header, false)), 3)) }
        val emb = lc?.let(Dmr::embLcEncode)
        repeat(superframes) {
            for (k in 0 until 6) {
                val vs = (0 until 3).flatMap { AmbeFrames.frame(AmbeFrames.params(40 + rnd.nextInt(40), rnd.nextInt(8), 15 + rnd.nextInt(25), rnd)).toList() }.toIntArray()
                val centre = when {
                    k == 0 -> bitsOf(Dmr.SYNC[2], 48)
                    k == 5 -> Dmr.embCentre(1, 0, IntArray(32))
                    emb == null -> IntArray(48) { rnd.nextInt(2) }
                    else -> Dmr.embCentre(1, intArrayOf(1, 3, 3, 2)[k - 1], emb.copyOfRange(32 * (k - 1), 32 * k))
                }
                burst(vs.copyOfRange(0, 108) + centre + vs.copyOfRange(108, 216))
            }
        }
        if (end != null) burst(Dmr.dataBurst(1, 2, Dmr.bptcEncode(Dmr.lcInfo(end, true)), 3))
        return out
    }

    private class Heard(val voice: Int, val calls: List<Dmr.Lc>)

    /** After a moment of silence, which the sync search needs to fill its window. */
    private fun hear(call: List<Int>): Heard {
        val symbols = List(300) { 0 } + call
        var voice = 0
        val calls = ArrayList<Dmr.Lc>()
        val ch = PmrChannel(0L, 0.0, false) { e ->
            if (e is PmrEvent.Voice) voice++
            if (e is PmrEvent.Dmr) (e.burst as? Dmr.Burst.Header)?.let { calls += it.lc }
        }
        val rnd = Random(9)
        val sps = 50_000 / 4800.0
        var smooth = 0f
        for (n in 0 until ((symbols.size + 200) * sps).toInt()) {
            smooth += (symbols.getOrElse((n / sps).toInt()) { 0 } * 648f - smooth) * 0.35f
            ch.pushFm(smooth + 80 * (rnd.nextFloat() - 0.5f))
        }
        return Heard(voice, calls)
    }

    @Test fun encryptedCallJoinedInTheMiddleStaysSilent() {
        val h = hear(call(6, secret, Random(1)))
        assertEquals(0, h.voice)
        // And the screen says whose call it is, and that it is encrypted.
        assertTrue(h.calls.isNotEmpty() && h.calls.all { it == secret && it.privacy })
    }

    @Test fun clearCallJoinedInTheMiddleIsPlayedWhole() {
        val h = hear(call(6, clear, Random(2)))
        assertEquals(6 * 18, h.voice)
        assertEquals(listOf(clear), h.calls)
    }

    @Test fun callThatSaysNothingIsPlayed() {
        assertEquals(4 * 18, hear(call(4, null, Random(3))).voice)
    }

    @Test fun headersStillDecide() {
        assertEquals(0, hear(call(3, null, Random(4), header = secret)).voice)
        assertEquals(3 * 18, hear(call(3, clear, Random(5), header = clear)).voice)
        // An encrypted call whose end was heard, then a clear one joined late: each as it is.
        val two = hear(call(3, secret, Random(6), header = secret, end = secret) + List(3000) { 0 } + call(3, clear, Random(7)))
        assertEquals(3 * 18, two.voice)
        // A clear call, then an encrypted one whose header was missed.
        val other = hear(call(3, clear, Random(8), header = clear, end = clear) + List(3000) { 0 } + call(3, secret, Random(9)))
        assertEquals(3 * 18, other.voice)
    }

    @Test fun privacyHeader() {
        val b = IntArray(12) { if (it < 10) 3 * it + 1 else 0 }
        val crc = Dmr.crcCcitt(b, 10) xor 0x6969
        b[10] = crc shr 8; b[11] = crc and 0xFF
        val info = IntArray(96) { (b[it / 8] shr (7 - it % 8)) and 1 }
        assertTrue(Dmr.readData(Dmr.dataBurst(1, 0, Dmr.bptcEncode(info), 3)) is Dmr.Burst.Privacy)
        info[5] = info[5] xor 1
        assertTrue(Dmr.readData(Dmr.dataBurst(1, 0, Dmr.bptcEncode(info), 3)) is Dmr.Burst.Other)
        assertNull(Dmr.embLcDecode(IntArray(128) { 1 }))
    }

    /** Two conversations of a repeater, their bursts one after the other every 30 ms (12 symbols of CACH before each). */
    private fun repeater(a: Dmr.Lc, b: Dmr.Lc, endB: Boolean): List<Int> {
        // The bursts of [call], 132 symbols each, of 288 a burst; the base station's sync.
        fun bursts(lc: Dmr.Lc, seed: Int, end: Dmr.Lc?) = call(6, lc, Random(seed), end = end).chunked(288).map { it.take(132) }
        val x = bursts(a, 11, null)
        val y = if (endB) List(36) { bursts(b, 12, b).last() } else bursts(b, 12, null)
        return x.indices.flatMap { List(12) { 0 } + x[it] + List(12) { 0 } + (y.getOrNull(it) ?: List(132) { 0 }) }
    }

    @Test fun repeaterWithTwoConversations() {
        // Terminators of a clear call between the bursts of an encrypted one: it stays silent; and the other way round it is heard whole.
        assertEquals(0, hear(repeater(secret, clear, endB = true)).voice)
        assertEquals(6 * 18, hear(repeater(clear, secret, endB = true)).voice)
        // Two clear conversations: the first is followed. An encrypted one beside a clear one: only the clear one, once it is known.
        assertEquals(6 * 18, hear(repeater(clear, clear, endB = false)).voice)
        assertEquals(6 * 18, hear(repeater(clear, secret, endB = false)).voice)
        val h = hear(repeater(secret, clear, endB = false))
        assertTrue("${h.voice}", h.voice in 4 * 18..6 * 18)
    }

    @Test fun shortWeakCallIsNotLost() {
        assertEquals(18, hear(call(1, null, Random(13)) + List(2500) { 0 }).voice)
    }
}
