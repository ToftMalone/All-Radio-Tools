package com.allnetworktools

import com.allnetworktools.data.sdr.DjiHeard
import com.allnetworktools.data.sdr.DjiListener
import com.allnetworktools.data.sdr.DjiRcTracker
import java.util.Random
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The DJI remote control and drone told apart, on signals made here after published figures: no recording was at hand. */
class DjiBurstsTest {
    private val fs = 20e6
    private val seconds = 0.16

    /** The air for one capture. */
    private inner class Air(val seed: Long, noise: Double = 6.0) {
        val n = (seconds * fs).toInt()
        val rnd = Random(seed)
        val re = FloatArray(n) { (rnd.nextGaussian() * noise / sqrt(2.0)).toFloat() + 1.5f }
        val im = FloatArray(n) { (rnd.nextGaussian() * noise / sqrt(2.0)).toFloat() - 0.8f }

        /** [symbols] OFDM symbols from [startS], of power [sigma]² over [bw] Hz around [centre]. */
        fun ofdm(startS: Double, symbols: Int, spacing: Double, bw: Double, centre: Double, sigma: Double, guard: Double = 0.0703) {
            val max = (bw / spacing / 2).toInt()
            val all = (-max..max).toMutableList()
            val count = minOf(all.size, 150)
            val length = fs / spacing * (1 + guard)
            val amp = sigma / sqrt(count.toDouble())
            for (s in 0 until symbols) {
                val begin = startS * fs + s * length
                val from = Math.ceil(begin).toInt()
                val to = minOf(n, Math.ceil(begin + length).toInt())
                for (c in 0 until count) {
                    // Every carrier, or as many as is quick, drawn again at each symbol.
                    if (count < all.size) java.util.Collections.swap(all, c, c + rnd.nextInt(all.size - c))
                    val k = all[c]
                    val start = rnd.nextInt(4) * PI / 2 + 2 * PI * k * spacing / fs * (from - begin)
                    val step = 2 * PI * (centre + k * spacing) / fs
                    var a = cos(start) * amp; var b = sin(start) * amp
                    val cs = cos(step); val sn = sin(step)
                    for (i in maxOf(0, from) until to) { re[i] += a.toFloat(); im[i] += b.toFloat(); val t = a * cs - b * sn; b = a * sn + b * cs; a = t }
                }
            }
        }

        /** An O4 control: 0.4 ms each 2.5 ms on 5 MHz steps over 80 MHz, of which the window sees 20. */
        fun rcO4(sigma: Double) {
            val p = rnd.nextDouble() * 2.5e-3
            var t = p
            while (t < seconds) { val f = (rnd.nextInt(16) - 8) * 5e6 + 1.5e6; if (kotlin.math.abs(f) < 7.2e6) ofdm(t, 11, 30e3, 4.35e6, f, sigma); t += 2.5e-3 }
        }

        /** An O3 control: 0.5 ms, 4 then 6 ms apart, sweeping some 66 MHz in 2 MHz steps. */
        fun rcO3(sigma: Double, bw: Double = 1.1e6) {
            var k = rnd.nextInt(33)
            var t = rnd.nextDouble() * 10e-3
            var i = 0
            while (t < seconds) { val f = -33e6 + 2e6 * kotlin.math.abs((k++ % 66) - 33); if (kotlin.math.abs(f) < 8e6) ofdm(t, 7, 15e3, bw, f, sigma); t += if (i++ % 2 == 0) 4e-3 else 6e-3 }
        }

        /** O4 video: 0.9 to 1.7 ms each 2.5 ms. */
        fun videoO4(sigma: Double, bw: Double = 9e6, centre: Double = 1e6) {
            var t = 0.0
            while (t < seconds) { ofdm(t, 12 * (2 + rnd.nextInt(3)), 30e3, bw, centre, sigma); t += 2.5e-3 }
        }

        fun videoO3(sigma: Double, bw: Double = 9e6, centre: Double = -2e6) {
            var t = 0.0
            while (t < seconds) { ofdm(t, 28, 15e3, bw, centre, sigma); ofdm(t + 3e-3, 14, 15e3, bw, centre, sigma); ofdm(t + 7e-3, 14, 15e3, bw, centre, sigma); t += 10e-3 }
        }

        /** Wi-Fi packets of any length. */
        fun wifi(sigma: Double, centre: Double = -3e6) {
            var t = rnd.nextDouble() * 1e-3
            while (t < seconds) { val s = 20 + rnd.nextInt(250); ofdm(t, s, 312.5e3, 16.5e6, centre, sigma, 0.25); t += s * 4e-6 + 50e-6 + rnd.nextDouble() * 1.5e-3 }
        }

        /** Bluetooth: packets of 1 and 2 MHz on its 625 µs slots, their lengths those of its packets. */
        fun bluetooth(sigma: Double) {
            var t = rnd.nextDouble() * 625e-6
            while (t < seconds) {
                val len = listOf(126e-6, 366e-6, 450e-6, 540e-6, 1250e-6).random(kotlin.random.Random(rnd.nextLong()))
                val f = (rnd.nextInt(79) - 39) * 1e6
                if (kotlin.math.abs(f) < 9e6) {
                    var ph = 0.0
                    val from = (t * fs).toInt()
                    var bit = 1
                    for (i in from until minOf(n, from + (len * fs).toInt())) { if ((i - from) % 20 == 0) bit = if (rnd.nextBoolean()) 1 else -1; ph += 2 * PI * (f + bit * 160e3) / fs; re[i] += (sigma * cos(ph)).toFloat(); im[i] += (sigma * sin(ph)).toFloat() }
                }
                t += 625e-6 * 2 * Math.ceil((len + 1e-6) / 625e-6)
            }
        }

        fun bytes() = ByteArray(2 * n) { Math.round(if (it % 2 == 0) re[it / 2] else im[it / 2]).coerceIn(-128, 127).toByte() }
    }

    private val listener = DjiListener(fs)
    private fun hear(seed: Long, noise: Double = 6.0, add: Air.() -> Unit): DjiHeard = Air(seed, noise).apply(add).bytes().let { listener.hear(it, it.size) }

    /** Six captures, half a second apart. */
    private fun track(name: String, noise: Double = 6.0, captures: Int = 6, add: Air.() -> Unit): Pair<DjiRcTracker, List<DjiHeard>> {
        val t = DjiRcTracker()
        val all = (0 until captures).map { i -> hear(100L + i, noise, add).also { t.add(24, 2440.0, it.rc, i * 500L) } }
        println("DJI $name rc=${t.state(3_000).map { "${it.spacingKHz}k %.1f MHz ch=${it.channels} n=${it.bursts} snr=%.0f".format(it.widthMHz, it.snrDb) }} " +
            "catches=${all.map { h -> h.rc.map { "${it.spacingKHz}:${it.bursts.size}:%.1f".format(DjiRcTracker.sureness(it.spacingKHz, it.bursts)) } }} link=${all.map { "%.0f/${it.link.spacingKHz}/${it.link.span}/%.0f".format(it.link.score, it.link.snrDb) }}")
        return t to all
    }

    @Test fun anO4ControlAlone() {
        for (sigma in listOf(6.0, 40.0)) {
            val (t, all) = track("O4 control $sigma") { rcO4(sigma) }
            assertEquals(listOf(30), t.state(3_000).map { it.spacingKHz })
            assertEquals(4.35, t.state(3_000)[0].widthMHz, 0.6)
            assertTrue("not a drone", all.none { it.link.isLink })
        }
    }

    @Test fun anO3ControlAlone() {
        for (bw in listOf(1.1e6, 2.2e6)) for (sigma in listOf(4.0, 30.0)) {
            val (t, all) = track("O3 control $bw $sigma") { rcO3(sigma, bw) }
            assertEquals(listOf(15), t.state(3_000).map { it.spacingKHz })
            assertEquals(bw / 1e6, t.state(3_000)[0].widthMHz, 0.35)
            assertTrue("not a drone", all.none { it.link.isLink })
        }
    }

    @Test fun aDroneAlone() {
        val (t, all) = track("O4 video") { videoO4(12.0) }
        assertTrue(t.state(3_000).isEmpty())
        assertTrue(all.all { it.link.isLink && it.link.spacingKHz == 30 && it.link.width in 8.0..12.0 })
        val (t2, wide) = track("O3 video 20 MHz") { videoO3(25.0, 18e6, 0.0) }
        assertTrue(t2.state(3_000).isEmpty())
        assertTrue(wide.all { it.link.isLink && it.link.spacingKHz == 15 && it.link.width >= 16 })
        val (_, weak) = track("O4 video under the noise") { videoO4(4.0) }
        assertTrue(weak.all { it.link.isLink })
    }

    @Test fun bothAtOnceWithWifiAndBluetooth() {
        val (t, all) = track("O4 both", captures = 8) { videoO4(10.0, centre = 4e6); rcO4(20.0); bluetooth(15.0) }
        assertEquals(listOf(30), t.state(4_000).map { it.spacingKHz })
        assertTrue(all.count { it.link.isLink } >= 6)
        val (t2, all2) = track("O3 both", captures = 8) { videoO3(10.0); rcO3(25.0); bluetooth(15.0) }
        assertEquals(listOf(15), t2.state(4_000).map { it.spacingKHz })
        assertTrue(all2.count { it.link.isLink } >= 6)
    }

    @Test fun nothingInOrdinaryTraffic() {
        for ((name, add) in listOf<Pair<String, Air.() -> Unit>>(
            "noise" to {}, "Wi-Fi" to { wifi(25.0) }, "Bluetooth" to { bluetooth(30.0) }, "both" to { wifi(20.0); bluetooth(30.0); bluetooth(12.0) },
        )) {
            val (t, all) = track(name, captures = 12) { add() }
            assertTrue(name, t.state(6_000).isEmpty())
            assertFalse(name, all.any { it.link.isLink })
        }
    }
}
