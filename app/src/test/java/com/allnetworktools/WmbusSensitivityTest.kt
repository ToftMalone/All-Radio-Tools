package com.allnetworktools

import com.allnetworktools.data.sdr.Wmbus
import com.allnetworktools.data.sdr.WmbusReceiver
import com.allnetworktools.data.sdr.WmbusTelegram
import java.util.Random
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WmbusSensitivityTest {
    private fun body(mfr: String, id: String, type: Int, config: Int, records: IntArray): IntArray {
        val a = IntArray(4) { i -> id.substring(6 - 2 * i, 8 - 2 * i).toInt(16) }
        val m = Wmbus.mfrOf(mfr)
        return intArrayOf(0x44, m and 0xFF, m shr 8) + a + intArrayOf(0x1B, type, 0x7A, 0x2A, 0x00, config and 0xFF, config shr 8) + records
    }

    private val water = body("KAM", "12345678", 0x16, 0, intArrayOf(0x0C, 0x13, 0x56, 0x34, 0x12, 0x00, 0x02, 0x5A, 0xEB, 0x00, 0x42, 0x6C, 0x3F, 0x3C, 0x02, 0xFD, 0x74, 0x10, 0x0E))

    /** HackRF bytes at 2 MS/s, 868.95 MHz at +fs/4 + 8 kHz, amplitude 50, Gaussian noise [sigma] a component. */
    private fun air(count: Int, mode: Wmbus.Mode, sigma: Double, seed: Long): ByteArray {
        val rate = 2_000_000.0
        val spc = 20.0
        val gap = 60_000
        val rnd = Random(seed)
        val chips = Wmbus.chips(Wmbus.buildFrame(water, mode == Wmbus.Mode.C1B), mode, preamble = 19)
        val n = gap + count * ((chips.size * spc).toInt() + gap)
        val out = ByteArray(2 * n)
        var ph = 0.0
        var i = 0
        fun put(re: Double, im: Double) {
            out[2 * i] = (re * 20 + rnd.nextGaussian() * sigma).roundToInt().coerceIn(-127, 127).toByte()
            out[2 * i + 1] = (im * 20 + rnd.nextGaussian() * sigma).roundToInt().coerceIn(-127, 127).toByte()
            i++
        }
        repeat(gap) { put(0.0, 0.0) }
        repeat(count) {
            val len = (chips.size * spc).toInt()
            for (s in 0 until len) {
                val c = chips[(s / spc).toInt().coerceAtMost(chips.size - 1)]
                ph += 2 * PI * (508_000.0 + if (c == 1) 50_000.0 else -50_000.0) / rate
                put(cos(ph), sin(ph))
            }
            repeat(gap) { put(0.0, 0.0) }
        }
        return out
    }

    private fun heard(mode: Wmbus.Mode, sigma: Double, count: Int = 30, seed: Long = 3): Int {
        val got = ArrayList<WmbusTelegram>()
        val rx = WmbusReceiver { got += it }
        val b = air(count, mode, sigma, seed)
        var o = 0
        while (o < b.size) { val k = minOf(131072, b.size - o); rx.feed(b.copyOfRange(o, o + k), k); o += k }
        got.forEach { assertTrue("a wrong telegram", it.frame.id == "12345678") }
        return got.size
    }

    /*
     * Gaussian noise of 24 LSB a component on an amplitude of 20 (2 MS/s). Before T1 blocks were mended, and with C1's
     * mending gated as for an unsynced frame, 16 of 30 T1 frames and 1 of 30 C1 frames came in; now 20 and 7.
     */
    @Test fun t1BlocksAreMended() {
        val (without, with) = SoftGain.measure("M-Bus T1", 3) { heard(Wmbus.Mode.T1, 24.0) }
        assertEquals(16, without)
        assertTrue(with >= 19)
    }

    @Test fun c1BlocksAreMended() {
        val n = heard(Wmbus.Mode.C1A, 24.0)
        assertTrue("$n of 30", n >= 5)
    }

    /** Noise alone, and frames far too weak to read, give no telegram (heard() fails on any wrong one). */
    @Test fun noiseGivesNothing() {
        assertEquals(0, heard(Wmbus.Mode.T1, 40.0, count = 20))
        assertEquals(0, heard(Wmbus.Mode.C1A, 40.0, count = 20))
        val got = ArrayList<WmbusTelegram>()
        val rx = WmbusReceiver { got += it }
        val rnd = Random(12)
        val b = ByteArray(131072)
        repeat(60) {
            for (k in b.indices) b[k] = (rnd.nextGaussian() * 20).roundToInt().coerceIn(-127, 127).toByte()
            rx.feed(b, b.size)
        }
        assertTrue(got.isEmpty())
    }
}
