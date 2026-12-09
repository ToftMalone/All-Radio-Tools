package com.allnetworktools

import com.allnetworktools.data.sdr.DStar
import com.allnetworktools.data.sdr.DStarEvent
import com.allnetworktools.data.sdr.DStarReader
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class DStarTest {
    private val hdr = DStar.Header(intArrayOf(0x40, 0, 0), "F1ZXX  G", "F1ZXX  B", "CQCQCQ", "F4ABC", "ID51")

    @Test
    fun headerRoundTrip() {
        val air = DStar.headerEncode(hdr)
        val soft = FloatArray(air.size) { if (air[it] == 1) 1f else -1f }
        for (k in 0 until 20) soft[k * 31] *= -1f
        val got = DStar.headerDecode(soft, 0)
        assertEquals(hdr, got)
        assertTrue(got!!.viaRepeater)
    }

    @Test
    fun decodesTransmission() {
        for (inverted in listOf(false, true)) {
            val ev = ArrayList<DStarEvent>()
            val rx = DStarReader { ev += it }
            val bits = DStar.transmission(hdr, "Hello from Nice", 45)
            val rnd = Random(4)
            val sps = 50_000.0 / 4800
            val lead = 5000
            var y = 0.0
            for (i in 0 until lead + (bits.size * sps).toInt() + 5000) {
                val k = ((i - lead) / sps).toInt()
                val target = if (i >= lead && k < bits.size) (if (bits[k] == 1) 1200.0 else -1200.0) * (if (inverted) -1 else 1) else 0.0
                y += (target - y) * 0.35
                rx.push((y + 150 + (rnd.nextDouble() - 0.5) * 400).toFloat())
            }
            val calls = ev.filterIsInstance<DStarEvent.Call>()
            assertEquals("inverted $inverted", 1, calls.size)
            assertEquals("F4ABC", calls[0].header.my)
            assertEquals("CQCQCQ", calls[0].header.ur)
            assertEquals("Hello from Nice", ev.filterIsInstance<DStarEvent.Message>().firstOrNull()?.text)
        }
    }
}
