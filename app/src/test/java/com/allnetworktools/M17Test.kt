package com.allnetworktools

import com.allnetworktools.data.sdr.M17
import com.allnetworktools.data.sdr.M17Event
import com.allnetworktools.data.sdr.M17Reader
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class M17Test {
    @Test
    fun callsignsAndGolay() {
        for (c in listOf("F4ABC", "W1AW/P", "@ALL", "M17-RLY")) assertEquals(c, M17.decodeCallsign(M17.encodeCallsign(c)))
        val cw = M17.golayEncode(0xA5C)
        assertEquals(0xA5C, M17.golayDecode(cw xor 0x100401))
    }

    @Test
    fun decodesStream() {
        val meta = IntArray(14).also { it[0] = 0x11; "HI FROM NICE ".forEachIndexed { i, c -> it[1 + i] = c.code } }
        val l = M17.Lsf("@ALL", "F4ABC", M17.makeType(true, 2, 0, 0, 3), meta)
        val ev = ArrayList<M17Event>()
        val rx = M17Reader { ev += it }
        val sym = M17.streamSymbols(l, 14)
        val rnd = Random(2)
        val sps = 50_000.0 / 4800
        val lead = 5000
        for (i in 0 until lead + (sym.size * sps).toInt() + 5000) {
            val k = ((i - lead) / sps).toInt()
            val v = if (i >= lead && k < sym.size) sym[k] * 800.0 else 0.0
            rx.push((v + 100 + (rnd.nextDouble() - 0.5) * 300).toFloat())
        }
        val calls = ev.filterIsInstance<M17Event.Call>()
        assertEquals(1, calls.size)
        assertEquals("F4ABC", calls[0].lsf.src)
        assertEquals("@ALL", calls[0].lsf.dst)
        assertEquals(3, calls[0].lsf.can)
        assertTrue(ev.any { it is M17Event.Text && it.text == "HI FROM NICE" })
    }
}
