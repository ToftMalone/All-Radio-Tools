package com.allnetworktools

import com.allnetworktools.data.sdr.Flex
import com.allnetworktools.data.sdr.FlexReader
import com.allnetworktools.data.sdr.PocsagMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class FlexTest {
    private val pages = listOf(
        Triple(1234567L, PocsagMessage.Kind.Alpha, "FEU DE BROUSSAILLES RN7"),
        Triple(200100L, PocsagMessage.Kind.Numeric, "0612345678"),
        Triple(99L, PocsagMessage.Kind.Tone, ""),
    )

    @Test
    fun phaseRoundTrip() {
        val got = Flex.decodePhase(Flex.phaseBits(pages))
        assertEquals(3, got.size)
        assertEquals(1234567L, got[0].capcode)
        assertEquals("FEU DE BROUSSAILLES RN7", got[0].text)
        assertEquals("0612345678", got[1].text)
        assertEquals(PocsagMessage.Kind.Tone, got[2].kind)
    }

    @Test
    fun readsFramesAtEverySpeed() {
        for (mode in Flex.MODES.take(4)) {
            val got = ArrayList<PocsagMessage>()
            val rate = 25_000.0
            val rx = FlexReader(rate, 931.0) { got += it }
            val phases = List(mode.phases) { if (it == 0) Flex.phaseBits(pages) else Flex.phaseBits(emptyList()) }
            val (a, d) = Flex.frameSymbols(mode, 3, 17, phases)
            val rnd = Random(mode.bitRate)
            val lead = 6000
            val unit = 1600.0
            fun push(sym: IntArray, baud: Int, t0: Double): Double {
                val sps = rate / baud
                var i = 0
                while (i < (sym.size * sps).toInt()) { val k = (i / sps).toInt(); rx.push((sym[k] * unit + 400 + (rnd.nextDouble() - 0.5) * 500).toFloat()); i++ }
                return t0 + sym.size * sps
            }
            repeat(lead) { rx.push((400 + (rnd.nextDouble() - 0.5) * 500).toFloat()) }
            push(a, 1600, 0.0)
            push(d, mode.baud, 0.0)
            repeat(lead) { rx.push((400 + (rnd.nextDouble() - 0.5) * 500).toFloat()) }
            assertEquals("${mode.bitRate}/${mode.levels}", 3, got.size)
            assertTrue(got.all { it.flex && it.baud == mode.bitRate })
            assertEquals("FEU DE BROUSSAILLES RN7", got[0].text)
        }
    }
}
