package com.allnetworktools

import com.allnetworktools.data.sdr.Wisun
import com.allnetworktools.data.sdr.WisunHeard
import com.allnetworktools.data.sdr.WisunReceiver
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

class WisunTest {
    @Test
    fun frameRoundTrip() {
        val m = Wisun.panAdvert(0x0011223344556677L, 0xBEEF, "Lumieres-Nice", 42, 128)
        assertTrue(Wisun.fcsOk(m, false))
        val f = Wisun.parse(m.copyOf(m.size - 4))!!
        assertEquals("PAN Advertisement", f.kind)
        assertEquals("Lumieres-Nice", f.netName)
        assertEquals(42, f.panSize)
        assertEquals(0xBEEF, f.panId)
        assertEquals(0x0011223344556677L, f.src)
    }

    @Test
    fun receivesOverTheAir() {
        for (bitRate in intArrayOf(50_000, 100_000)) {
            val got = ArrayList<WisunHeard>()
            val rx = WisunReceiver(868_000_000L) { got += it }
            val bits = Wisun.ppduBits(Wisun.panAdvert(0x0011223344556677L, 0xBEEF, "Lumieres-Nice", 42, 128))
            val rate = 2_000_000.0
            val sps = rate / bitRate
            val dev = bitRate * 0.25 // modulation index 0.5
            val off = 300_000.0
            val lead = 200_000
            val n = lead + (bits.size * sps).toInt() + 100_000
            val re = FloatArray(n); val im = FloatArray(n)
            val rnd = Random(bitRate)
            var ph = 0.0
            for (i in 0 until n) {
                val k = ((i - lead) / sps).toInt()
                val on = i >= lead && k < bits.size
                val f = off + if (on) (if (bits[k] == 1) dev else -dev) else 0.0
                ph += 2 * PI * f / rate
                val a = if (on) 0.5 else 0.0
                re[i] = (a * cos(ph) + 0.02 * (rnd.nextDouble() - 0.5)).toFloat(); im[i] = (a * sin(ph) + 0.02 * (rnd.nextDouble() - 0.5)).toFloat()
            }
            rx.feedComplex(re, im, n)
            assertEquals("$bitRate", 1, got.size)
            assertEquals(868_300_000L, got[0].hz)
            assertEquals(bitRate, got[0].bitRate)
            assertEquals("Lumieres-Nice", got[0].frame.netName)
        }
    }
}
