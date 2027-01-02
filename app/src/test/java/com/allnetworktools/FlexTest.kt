package com.allnetworktools

import com.allnetworktools.data.sdr.Flex
import com.allnetworktools.data.sdr.PagerReader
import com.allnetworktools.data.sdr.PocsagMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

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
            val rate = PagerReader.RATE
            val rx = PagerReader(931.0) { got += it }
            val phases = List(mode.phases) { if (it == 0) Flex.phaseBits(pages) else Flex.phaseBits(emptyList()) }
            val (a, d) = Flex.frameSymbols(mode, 3, 17, phases)
            val rnd = java.util.Random(mode.bitRate.toLong())
            val lead = 15_000
            var ph = 0.0
            val re = FloatArray(1)
            val im = FloatArray(1)
            // 400 Hz off, the noise 16 dB under the signal; the carrier stays up before and after.
            fun push(hz: Double) {
                ph += 2 * PI * (hz + 400) / rate
                re[0] = (cos(ph) + rnd.nextGaussian() * 0.11).toFloat(); im[0] = (sin(ph) + rnd.nextGaussian() * 0.11).toFloat()
                rx.feed(re, im, 1)
            }
            fun send(sym: IntArray, baud: Int) {
                val sps = rate / baud
                for (i in 0 until (sym.size * sps).toInt()) push(sym[(i / sps).toInt()] * 1600.0)
            }
            repeat(lead) { push(0.0) }
            send(a, 1600)
            send(d, mode.baud)
            repeat(lead) { push(0.0) }
            assertEquals("${mode.bitRate}/${mode.levels}", 3, got.size)
            assertTrue(got.all { it.flex && it.baud == mode.bitRate })
            assertEquals("FEU DE BROUSSAILLES RN7", got[0].text)
        }
    }
}
