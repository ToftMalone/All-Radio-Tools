package com.allnetworktools

import com.allnetworktools.data.sdr.AirbandScanner
import com.allnetworktools.ui.pages.sdr.AirbandController
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

class AirbandTest {
    @Test fun rasterAndNames() {
        val ch = AirbandScanner.channelsAround(120_700_000L)
        assertTrue(ch.all { it in 119_800_000L..121_600_000L })
        // 121.5 MHz (distress) and the 8.33 kHz channels around 120.000 are on it.
        assertTrue(ch.contains(121_500_000L))
        assertTrue(ch.contains(120_008_333L))
        assertEquals("120.010", AirbandController.channelName(120_008_333L))
        assertEquals("120.015", AirbandController.channelName(120_016_666L))
        assertEquals("121.500", AirbandController.channelName(121_500_000L))
        // Nothing outside the aviation band.
        assertTrue(AirbandScanner.channelsAround(118_200_000L).all { it >= AirbandScanner.LOW_HZ })
    }

    /** I/Q bytes at [rate] with an AM carrier on each keyed channel (a 1 kHz tone) and noise. */
    private fun chunk(centre: Long, keyed: Map<Long, Double>, t0: Int, n: Int, rnd: java.util.Random, rate: Int = 2_000_000): ByteArray {
        val out = ByteArray(2 * n)
        for (i in 0 until n) {
            val t = (t0 + i) / rate.toDouble()
            var re = rnd.nextGaussian() * 2.0
            var im = rnd.nextGaussian() * 2.0
            for ((hz, a) in keyed) {
                val env = a * (1 + 0.6 * sin(2 * PI * 1000 * t))
                val ph = 2 * PI * (hz - centre) * t
                re += env * cos(ph); im += env * sin(ph)
            }
            out[2 * i] = re.roundToInt().coerceIn(-127, 127).toByte()
            out[2 * i + 1] = im.roundToInt().coerceIn(-127, 127).toByte()
        }
        return out
    }

    /** What is left of a signal [offsetHz] from the tuning behind the HackRF's filter [nominalHz] wide (5th order, 4 dB down at 1 MHz for 1.75 MHz). */
    private fun filtered(offsetHz: Double, nominalHz: Double) = 1 / Math.sqrt(1 + Math.pow(offsetHz / (1.097 * nominalHz / 2), 10.0))

    /**
     * A strong station 1.1 to 1.5 MHz from the middle, out of the window: at 2 MS/s it folds over and is shown 2 MHz from where it is, at
     * the 4 MS/s the tool now asks of the radio nothing is shown. A station in the window is still shown on its own channel alone, be it strong
     * or weak.
     */
    @Test fun stationsOutsideTheWindowAreNotShown() {
        val centre = 120_700_000L
        fun shown(hz: Long, amplitude: Double, rate: Int, filterHz: Double): List<Long> {
            var now = 1_000L
            val sc = AirbandScanner(centre, rate, onAudio = { _, _ -> }, clock = { now })
            val rnd = java.util.Random(hz)
            val n = 65_536
            for (k in 0 until rate / n / 2) {
                sc.feed(chunk(centre, mapOf(hz to amplitude * filtered((hz - centre).toDouble(), filterHz)), k * n, n, rnd, rate), 2 * n)
                now = 1_000L + (k + 1) * n * 1000L / rate
            }
            return sc.snapshot().map { it.hz }
        }
        for (hz in listOf(121_800_000L, 122_000_000L, 122_200_000L)) {
            assertEquals(listOf(hz - 2_000_000), shown(hz, 60.0, 2_000_000, 1.75e6))
            assertEquals(emptyList<Long>(), shown(hz, 60.0, 4_000_000, 2.5e6))
        }
        // 42 dB over the noise of a channel, and 15.
        for (a in listOf(25.0, 0.5)) assertEquals(listOf(121_500_000L), shown(121_500_000L, a, 4_000_000, 2.5e6))
    }

    @Test fun channelsOpenPlayAndClose() {
        val centre = 120_700_000L
        val tower = 120_350_000L // 25 kHz channel
        val approach = 121_008_333L // 8.33 kHz channel ("121.010")
        var now = 1_000L
        var audio = 0
        val opened = ArrayList<Long>()
        val sc = AirbandScanner(centre, onAudio = { _, n -> audio += n }, clock = { now })
        sc.onOpen = { opened += it }
        val rnd = java.util.Random(2)
        var t = 0
        fun run(ms: Int, keyed: Map<Long, Double>) {
            repeat(ms / 33) {
                val n = 65_536
                sc.feed(chunk(centre, keyed, t, n, rnd), 2 * n)
                t += n
                now += 33
            }
        }
        // The tower talks, then the approach, louder.
        run(1_000, mapOf(tower to 12.0))
        var snap = sc.snapshot()
        assertEquals(listOf(tower), snap.map { it.hz })
        assertTrue(snap.single().keyed && snap.single().playing)
        assertTrue("sound played", audio > 0)
        run(1_000, mapOf(tower to 12.0, approach to 25.0))
        snap = sc.snapshot()
        assertEquals(setOf(tower, approach), snap.map { it.hz }.toSet())
        // The tower was playing and is still keyed: it is kept, a reply does not cut it.
        assertEquals(tower, snap.single { it.playing }.hz)
        // The tower stops: after the hang time, the approach is played.
        run(3_000, mapOf(approach to 25.0))
        assertEquals(approach, sc.snapshot().single { it.playing }.hz)
        // Pinned: only the tower, silent now, so nothing plays.
        sc.pinned = tower
        run(500, mapOf(approach to 25.0))
        assertNull(sc.snapshot().firstOrNull { it.playing })
        sc.pinned = null
        assertEquals(listOf(tower, approach), opened)
        // Quiet for more than 30 s: both close.
        run(31_000, emptyMap())
        assertTrue(sc.snapshot().toString(), sc.snapshot().isEmpty())
    }
}
