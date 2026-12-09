package com.allnetworktools

import com.allnetworktools.data.sdr.P25
import com.allnetworktools.data.sdr.P25Event
import com.allnetworktools.data.sdr.P25Reader
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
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
}
