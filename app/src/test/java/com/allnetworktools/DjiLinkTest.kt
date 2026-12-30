package com.allnetworktools

import com.allnetworktools.data.sdr.DjiLinkDetector
import com.allnetworktools.data.sdr.DjiLinkScan
import com.allnetworktools.data.sdr.DjiLinkTracker
import com.allnetworktools.data.sdr.LinkLook
import com.allnetworktools.data.sdr.LinkPass
import com.allnetworktools.data.sdr.LinkSighting
import java.util.Random
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** DJI's video link at 5.1 GHz, on signals made here: no real recording of one was at hand. */
class DjiLinkTest {
    private val fs = 20e6

    /** Adds continuous OFDM: subcarriers every [spacing] Hz over [bw] Hz, with a guard interval, of power [sigma]², from [offset] Hz. */
    private fun ofdm(re: FloatArray, im: FloatArray, spacing: Double, bw: Double, offset: Double, sigma: Double, guard: Double, seed: Long, on: (Int) -> Boolean = { true }) {
        val rnd = Random(seed)
        // A few dozen carriers, drawn again at each symbol, are enough to look like noise and cheap to make at any spacing.
        val count = 48
        val max = (bw / spacing / 2).toInt()
        val useful = fs / spacing
        val length = useful * (1 + guard)
        val amp = sigma / sqrt(count.toDouble())
        var sym = 0
        while (sym * length < re.size) {
            val from = Math.ceil(sym * length).toInt()
            val to = minOf(re.size, Math.ceil((sym + 1) * length).toInt())
            for (c in 0 until count) {
                val k = rnd.nextInt(2 * max + 1) - max
                val f = offset + k * spacing
                // The phase is counted from the end of the guard, a copy of the end of the symbol.
                val start = rnd.nextInt(4) * PI / 2 + 2 * PI * k * spacing / fs * (from - sym * length)
                val step = 2 * PI * f / fs
                var a = cos(start) * amp; var b = sin(start) * amp
                val cs = cos(step); val sn = sin(step)
                for (i in from until to) {
                    if (on(i)) { re[i] += a.toFloat(); im[i] += b.toFloat() }
                    val t = a * cs - b * sn; b = a * sn + b * cs; a = t
                }
            }
            sym++
        }
    }

    private fun look(seconds: Double = 0.12, noise: Double = 6.0, seed: Long = 1, add: (FloatArray, FloatArray) -> Unit = { _, _ -> }): LinkLook {
        val n = (seconds * fs).toInt()
        val rnd = Random(seed)
        val re = FloatArray(n) { (rnd.nextGaussian() * noise / sqrt(2.0)).toFloat() + 1.5f }
        val im = FloatArray(n) { (rnd.nextGaussian() * noise / sqrt(2.0)).toFloat() - 0.8f }
        add(re, im)
        val d = DjiLinkDetector(fs)
        val buf = ByteArray(131072)
        var i = 0
        while (i < n) {
            val m = minOf(65536, n - i)
            for (k in 0 until m) { buf[2 * k] = Math.round(re[i + k]).coerceIn(-128, 127).toByte(); buf[2 * k + 1] = Math.round(im[i + k]).coerceIn(-128, 127).toByte() }
            d.feed(buf, 2 * m)
            i += m
        }
        return d.look()
    }

    @Test fun hearsTheLinkUnderTheNoise() {
        for (khz in listOf(15, 30)) {
            // 10 MHz wide, 6 dB under the noise of the whole window.
            val weak = look { re, im -> ofdm(re, im, khz * 1e3, 9e6, 2.1e6, 3.0, 0.07, 3) }
            println("LINK $khz weak $weak")
            assertTrue("$khz: $weak", weak.isLink)
            assertEquals(khz, weak.spacingKHz)
            val strong = look { re, im -> ofdm(re, im, khz * 1e3, 18e6, 0.0, 25.0, 0.07, 4) }
            println("LINK $khz strong $strong")
            assertTrue("$khz: $strong", strong.isLink)
            assertEquals(khz, strong.spacingKHz)
        }
    }

    @Test fun hearsTheLinkBetweenLoudWifiPackets() {
        val l = look { re, im ->
            ofdm(re, im, 15e3, 9e6, -1e6, 4.0, 0.07, 5)
            // Packets of 1 ms every 2.5 ms, 14 dB over the drone.
            ofdm(re, im, 312.5e3, 16.5e6, 0.0, 20.0, 0.25, 6) { it % 50_000 < 20_000 }
        }
        println("LINK between Wi-Fi $l")
        assertTrue("$l", l.isLink)
    }

    /** A link that shares its time with the way back: the nearer it is, the better it must be seen. */
    @Test fun aLinkWithPausesIsHeardFarAndNear() {
        for (duty in listOf(90, 50)) {
            var last = 0.0
            for (sigma in listOf(6.0, 19.0, 60.0)) {
                val l = look { re, im -> ofdm(re, im, 30e3, 18e6, 0.0, sigma, 0.07, 8) { it % 100_000 < duty * 1_000 } }
                println("LINK duty $duty sigma $sigma $l")
                assertTrue("$duty $sigma: $l", l.isLink)
                assertTrue("$duty $sigma: ${l.power} after $last", l.power > 3 * last)
                last = l.power
            }
        }
    }

    @Test fun noiseWifiAndCarriersAreNotALink() {
        for (seed in 1L..12L) look(seed = seed).let { assertFalse("noise $seed: $it", it.isLink) }
        for ((spacing, guard) in listOf(312.5e3 to 0.25, 312.5e3 to 0.125, 78.125e3 to 1 / 16.0, 78.125e3 to 0.125, 78.125e3 to 0.25)) {
            val l = look { re, im -> ofdm(re, im, spacing, 17e6, 0.0, 25.0, guard, 7) }
            println("WIFI $spacing $guard $l")
            assertFalse("Wi-Fi $spacing $guard: $l", l.isLink)
        }
        val tone = look { re, im -> for (i in re.indices) { val p = 2 * PI * 0.0731 * i; re[i] += (15 * cos(p)).toFloat(); im[i] += (15 * sin(p)).toFloat() } }
        assertFalse("carrier: $tone", tone.isLink)
        assertFalse(DjiLinkDetector(fs).look().isLink)
    }

    private val quiet = LinkLook(1.4, 0.001, 15, 0.02)
    private val loud = LinkLook(40.0, 0.05, 15, 30.0)

    @Test fun theWindowsCoverTheBandWithNoHole() {
        // The lowest and highest centres of DJI's filings: half of a 10 MHz link falls in the 15 MHz the radio passes.
        for (c in 5157..5245) assertTrue("$c", DjiLinkScan.windows(51).any { abs(it - c) <= 8 })
        // The controls hear nothing of the band itself.
        assertTrue(DjiLinkScan.controls(51).all { it + 10 < 5150 || it - 10 > 5250 })
    }

    private fun found(listen: (Double) -> LinkLook?) = DjiLinkScan.pass(51, listen)?.sighting

    @Test fun aLinkMustComeBackAndStayInTheBand() {
        val s = found { if (abs(it - 5200) < 12) loud else quiet }
        assertNotNull(s)
        assertEquals(5200.0, s!!.centreMhz, 1.0)
        // A phone of band 7 leaking in is heard outside the band too.
        assertEquals(LinkPass(null, true), DjiLinkScan.pass(51) { loud })
        assertEquals(LinkPass(null, true), DjiLinkScan.pass(51) { if (it == 5280.0 || abs(it - 5200) < 12) loud else quiet })
        // Heard once, then gone.
        var n = 0
        assertEquals(LinkPass(null, false), DjiLinkScan.pass(51) { if (n++ == 2) loud else quiet })
        assertEquals(LinkPass(null, false), DjiLinkScan.pass(51) { quiet })
        // Stopped on the way.
        assertNull(DjiLinkScan.pass(51) { null })
        // A drone so close that a trace of it is heard outside is still one, clear as that trace may be.
        assertNotNull(found { if (abs(it - 5200) < 12) loud else LinkLook(12.0, 0.01, 15, 0.3) })
    }

    /** What a window of 18 MHz around [at] shows of a signal from [lo] to [hi]. */
    private fun view(at: Double, lo: Double, hi: Double): LinkLook {
        val a = maxOf(lo - at, -9.0); val b = minOf(hi - at, 9.0)
        return if (b - a < 2) quiet else loud.copy(span = a..b)
    }

    @Test fun at24GHzACellBesideDoesNotHideTheDrone() {
        // Bands 40 and 41, in the air right up to the edges of the 2.4 GHz band.
        fun air(lo: Double, hi: Double) = { at: Double -> listOf(view(at, 2380.0, 2400.0), view(at, 2496.0, 2516.0), view(at, lo, hi)).maxBy { it.width } }
        for ((lo, hi) in listOf(2445.0 to 2455.0, 2430.0 to 2450.0, 2420.0 to 2460.0, 2467.0 to 2477.0, 2402.0 to 2412.0)) {
            val s = DjiLinkScan.pass(24, air(lo, hi))?.sighting
            assertNotNull("$lo", s)
            assertEquals((lo + hi) / 2, s!!.centreMhz, 1.0)
            assertEquals(hi - lo, s.widthMHz, 1.0)
        }
        assertEquals(LinkPass(null, false), DjiLinkScan.pass(24, air(0.0, 0.0)))
        // A phone leaking in, at the same place of the window wherever it is tuned.
        for (span in listOf(-9.0..9.0, -5.0..4.0, -9.0..0.0, 2.0..9.0)) assertNull(DjiLinkScan.pass(24) { loud.copy(span = span) }?.sighting)
    }

    @Test fun burstsOfAPhoneRarelyPassForADrone() {
        // Each listen hears the phone with some chance, wherever the radio is tuned: ten hours of it.
        for (chance in listOf(0.2, 0.3, 0.5, 0.7, 0.9)) {
            val rnd = Random(9)
            val t = DjiLinkTracker()
            var now = 0L
            var shown = 0
            while (now < 36_000_000L) {
                val p = DjiLinkScan.pass(51) { now += 200; if (rnd.nextDouble() < chance) loud else quiet }!!
                t.add(p, now)
                if (t.state(now) != null) { shown++; t.clear() }
            }
            println("PHONE $chance shown $shown times")
            assertTrue("$chance: $shown", shown <= 1)
        }
    }

    @Test fun theLinkIsFollowedThenForgotten() {
        fun seen(mhz: Double, power: Double) = LinkPass(LinkSighting(mhz, power, 15), false)
        val t = DjiLinkTracker()
        t.add(seen(5200.0, 0.1), 1_000, 40)
        assertNull(t.state(1_000))
        assertTrue(t.pending)
        // The radio's gain went up by 8 dB, the signal too: no nearer.
        t.add(seen(5192.0, 0.631), 21_000, 48)
        val l = t.state(30_000)!!
        assertFalse(t.pending)
        assertEquals(1_000, l.firstSeenMs)
        assertEquals(5192.0, l.last.centreMhz, 0.0)
        assertEquals(l.levels[0], l.levels[1], 0.1)
        assertNull(t.state(90_000))
        // A phone leaking in: what is seen just after does not count, nor what was seen before.
        t.add(seen(5200.0, 0.1), 200_000)
        t.add(LinkPass(null, true), 201_000)
        t.add(seen(5200.0, 0.1), 203_000)
        t.add(seen(5200.0, 0.1), 232_000)
        assertNull(t.state(232_000))
        t.add(seen(5200.0, 0.1), 234_000)
        assertEquals(232_000, t.state(234_000)!!.firstSeenMs)
    }
}
