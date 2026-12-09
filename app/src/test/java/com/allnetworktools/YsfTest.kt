package com.allnetworktools

import com.allnetworktools.data.sdr.Ysf
import com.allnetworktools.data.sdr.YsfEvent
import com.allnetworktools.data.sdr.YsfReader
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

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
}
