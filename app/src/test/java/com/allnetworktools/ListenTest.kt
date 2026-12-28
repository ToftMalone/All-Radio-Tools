package com.allnetworktools

import com.allnetworktools.data.sdr.ListenMode
import com.allnetworktools.data.sdr.ListenReceiver
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Synthetic signals at 2 MS/s through the listening chain: the tone that goes in must be the tone that comes out. */
class ListenTest {
    private val fs = 2_000_000.0

    /** [amp] is the I/Q amplitude out of 127; [iq] gives the instantaneous phase and envelope for sample n. */
    private fun run(mode: ListenMode, offsetHz: Double, seconds: Double = 0.5, make: (Int) -> Pair<Double, Double>): FloatArray {
        val got = ArrayList<Float>()
        val rx = ListenReceiver { b, n -> for (i in 0 until n) got += b[i] }
        rx.mode = mode
        rx.offsetHz = offsetHz
        val n = (fs * seconds).toInt()
        val buf = ByteArray(2 * 65536)
        var i = 0
        while (i < n) {
            val c = minOf(65536, n - i)
            for (k in 0 until c) {
                val (phase, env) = make(i + k)
                buf[2 * k] = (env * 100 * cos(phase)).toInt().toByte()
                buf[2 * k + 1] = (env * 100 * sin(phase)).toInt().toByte()
            }
            rx.feed(buf, 2 * c)
            i += c
        }
        return got.toFloatArray()
    }

    /** Energy at [f] over the energy of the whole signal (Goertzel-style correlation), audio at 50 kS/s. */
    private fun share(a: FloatArray, f: Double, skip: Int = 5000): Double {
        var cr = 0.0; var ci = 0.0; var tot = 0.0
        for (k in skip until a.size) {
            val w = 2 * PI * f * k / 50_000
            cr += a[k] * cos(w); ci += a[k] * sin(w); tot += a[k] * a[k]
        }
        val n = (a.size - skip).toDouble()
        return 2 * (cr * cr + ci * ci) / (n * n) / (tot / n).coerceAtLeast(1e-12)
    }

    @Test fun amToneComesOut() {
        val off = 300_000.0
        val a = run(ListenMode.Am, off) { n -> 2 * PI * off * n / fs to 0.5 * (1 + 0.6 * sin(2 * PI * 1000 * n / fs)) }
        assertTrue("AM share ${share(a, 1000.0)}", share(a, 1000.0) > 0.8)
    }

    @Test fun narrowFmToneComesOut() {
        val off = -250_000.0
        var ph = 0.0
        val a = run(ListenMode.Nfm, off) { n ->
            ph += 2 * PI * (off + 3000 * sin(2 * PI * 1000 * n / fs)) / fs
            ph to 1.0
        }
        assertTrue("NFM share ${share(a, 1000.0)}", share(a, 1000.0) > 0.8)
    }

    @Test fun broadcastFmToneComesOut() {
        val off = 400_000.0
        var ph = 0.0
        val a = run(ListenMode.Wfm, off) { n ->
            ph += 2 * PI * (off + 50_000 * sin(2 * PI * 1000 * n / fs)) / fs
            ph to 1.0
        }
        assertTrue("WFM share ${share(a, 1000.0)}", share(a, 1000.0) > 0.8)
    }

    @Test fun upperSidebandKeepsItsPitchAndRejectsTheOtherSide() {
        val off = 200_000.0
        val usb = run(ListenMode.Usb, off) { n -> 2 * PI * (off + 1500) * n / fs to 1.0 }
        assertTrue("USB share ${share(usb, 1500.0)}", share(usb, 1500.0) > 0.8)
        // The same signal heard as lower sideband is nearly silent compared with the right one.
        val wrong = run(ListenMode.Lsb, off) { n -> 2 * PI * (off + 1500) * n / fs to 1.0 }
        val rightRms = usb.drop(20000).map { it * it }.average()
        val wrongRms = wrong.drop(20000).map { it * it }.average()
        assertTrue("rejection ${rightRms / wrongRms.coerceAtLeast(1e-12)}", rightRms > 100 * wrongRms)
    }

    @Test fun lowerSideband() {
        val off = -150_000.0
        val a = run(ListenMode.Lsb, off) { n -> 2 * PI * (off - 1500) * n / fs to 1.0 }
        assertTrue("LSB share ${share(a, 1500.0)}", share(a, 1500.0) > 0.8)
    }

    @Test fun squelchMutesWeakSignalsAndLetsStrongOnesThrough() {
        val off = 100_000.0
        fun peak(env: Double, squelch: Double?): Float {
            val got = ArrayList<Float>()
            val rx = ListenReceiver { b, n -> for (i in 0 until n) got += b[i] }
            rx.mode = ListenMode.Am; rx.offsetHz = off; rx.squelchDb = squelch
            val buf = ByteArray(2 * 65536)
            repeat(20) { blk ->
                for (k in 0 until 65536) {
                    val n = blk * 65536 + k
                    val e = env * (1 + 0.6 * sin(2 * PI * 1000 * n / fs))
                    buf[2 * k] = (e * 100 * cos(2 * PI * off * n / fs)).toInt().toByte()
                    buf[2 * k + 1] = (e * 100 * sin(2 * PI * off * n / fs)).toInt().toByte()
                }
                rx.feed(buf, buf.size)
            }
            return got.drop(10000).maxOfOrNull { kotlin.math.abs(it) } ?: 0f
        }
        val open = peak(0.5, null)
        val shut = peak(0.5, -3.0)
        val low = peak(0.5, -40.0)
        assertTrue("open $open", open > 0.1f)
        assertTrue("shut $shut", shut == 0f)      // this signal sits around -8 dB: muted by a -3 dB squelch
        assertTrue("low $low", low > 0.1f)        // and let through by a -40 dB one
    }

    @Test fun levelFollowsTheSignal() {
        val off = 100_000.0
        val a = ListenReceiver { _, _ -> }
        a.mode = ListenMode.Am; a.offsetHz = off
        val buf = ByteArray(2 * 65536)
        repeat(6) { blk ->
            for (k in 0 until 65536) { val n = blk * 65536 + k; buf[2 * k] = (100 * cos(2 * PI * off * n / fs)).toInt().toByte(); buf[2 * k + 1] = (100 * sin(2 * PI * off * n / fs)).toInt().toByte() }
            a.feed(buf, buf.size)
        }
        // 100/128 of full scale is -2.1 dB.
        assertEquals(-2.1, a.levelDb, 1.0)
    }

    /** Zoomed in, the frame is the 1024 points of a longer FFT around the view, kept inside the window. */
    @Test fun zoomCutsTheViewOutOfALongerFft() {
        val z = 8
        val frame = FloatArray(1024 * z) { it.toFloat() }
        val mid = com.allnetworktools.ui.pages.sdr.ListenController.cutView(frame, z, 0)
        assertEquals(1024, mid.size)
        assertEquals((frame.size / 2 - 512).toFloat(), mid[0])
        // 250 kHz to the right of the centre is 1024 points further on in a 2 MHz FFT of 8192 points.
        val right = com.allnetworktools.ui.pages.sdr.ListenController.cutView(frame, z, 250_000)
        assertEquals((frame.size / 2 - 512 + 1024).toFloat(), right[0])
        // Past the edge, the view stops at the last points.
        val edge = com.allnetworktools.ui.pages.sdr.ListenController.cutView(frame, z, 2_000_000)
        assertEquals((frame.size - 1024).toFloat(), edge[0])
        assertTrue(com.allnetworktools.ui.pages.sdr.ListenController.cutView(frame, 1, 0) === frame)
    }

    /** The frequency is written down to 100 Hz, for radio amateurs tuning SSB. */
    @Test fun frequencyShowsHundredsOfHertz() {
        assertEquals("14.2001", com.allnetworktools.ui.pages.sdr.ListenController.mhz(14_200_100L))
        assertEquals("446.0063", com.allnetworktools.ui.pages.sdr.ListenController.mhz(446_006_250L))
    }

    /** "Auto" steps by the broadcast channel spacing in AM: 9 kHz on long and medium wave, 5 kHz on shortwave. */
    @Test fun autoStepFollowsTheBroadcastBands() {
        val c = com.allnetworktools.ui.pages.sdr.ListenController
        assertEquals(9_000L, c.autoStep(ListenMode.Am, 1_215_000))
        assertEquals(9_000L, c.autoStep(ListenMode.Am, 198_000))
        assertEquals(5_000L, c.autoStep(ListenMode.Am, 6_000_000))
        assertEquals(25_000L, c.autoStep(ListenMode.Am, 121_500_000))
        assertEquals(12_500L, c.autoStep(ListenMode.Nfm, 6_000_000))
    }

    /** The marker on the spectrum opens Listen in the mode its band usually uses. */
    @Test fun modeGuessedFromTheFrequency() {
        assertEquals(ListenMode.Lsb, ListenMode.guess(7_100_000))
        assertEquals(ListenMode.Usb, ListenMode.guess(14_200_000))
        assertEquals(ListenMode.Am, ListenMode.guess(9_650_000))
        assertEquals(ListenMode.Wfm, ListenMode.guess(100_000_000))
        assertEquals(ListenMode.Am, ListenMode.guess(121_500_000))
        assertEquals(ListenMode.Nfm, ListenMode.guess(145_500_000))
    }

    @Test fun frequencyLabelsAndMarkerLevel() {
        java.util.Locale.setDefault(java.util.Locale.US)
        assertEquals("24 MHz", com.allnetworktools.ui.pages.sdr.hzLabel(24_000_000))
        assertEquals("1.766 GHz", com.allnetworktools.ui.pages.sdr.hzLabel(1_766_000_000))
        assertEquals("500 kHz", com.allnetworktools.ui.pages.sdr.hzLabel(500_000))
        val db = FloatArray(101) { -90f }.also { it[50] = -30f }
        // A narrow peak next to the marker still counts.
        assertEquals(-30f, com.allnetworktools.ui.pages.sdr.markerLevel(db, 0.51f), 0f)
    }

    /** At the analyser's wide spans too, a strong station hundreds of kHz away stays out of the channel. */
    @Test fun strongNeighboursStayOutAtEveryRate() {
        for (rate in listOf(2_000_000, 5_000_000, 8_000_000, 10_000_000, 20_000_000)) {
            fun level(mode: ListenMode, hz: Double): Double {
                val rx = ListenReceiver(rate) { _, _ -> }
                rx.mode = mode; rx.offsetHz = 300_000.0
                val buf = ByteArray(2 * (rate / 20))
                val rnd = java.util.Random(4)
                for (k in 0 until rate / 20) {
                    val p = 2 * PI * ((300_000.0 + hz) / rate * k % 1.0)
                    buf[2 * k] = Math.round(100 * cos(p) + rnd.nextDouble() - 0.5).toInt().toByte()
                    buf[2 * k + 1] = Math.round(100 * sin(p) + rnd.nextDouble() - 0.5).toInt().toByte()
                }
                rx.feed(buf, buf.size)
                return rx.levelDb
            }
            for (mode in listOf(ListenMode.Nfm, ListenMode.Wfm)) {
                val own = level(mode, 0.0)
                assertEquals("$rate $mode", -2.1, own, 0.5)
                for (away in listOf(250_000.0, 400_000.0, 500_000.0, 700_000.0, -250_000.0, -600_000.0, 1_000_000.0)) {
                    if (kotlin.math.abs(300_000 + away) > rate / 2) continue
                    val l = own - level(mode, away)
                    assertTrue("$rate $mode, a neighbour $away Hz away is only $l dB down", l > 55)
                }
            }
        }
    }

    /** A signal hovering around the threshold is heard without a cut; one that goes away shuts the squelch, soon. */
    @Test fun squelchDoesNotChop() {
        val off = 100_000.0
        /** The sound of an AM tone whose level (dB) follows [db], as the share of 5 ms slots that are silent. */
        fun silent(mode: ListenMode, seconds: Double, from: Double, db: (Double) -> Double): Double {
            val got = ArrayList<Float>()
            val rx = ListenReceiver { b, n -> for (i in 0 until n) got += b[i] }
            rx.mode = mode; rx.offsetHz = off; rx.squelchDb = -20.0
            val total = (seconds * fs).toInt()
            val buf = ByteArray(2 * 20_000)
            var n = 0
            // In SSB the carrier itself is the tone, 1 kHz up.
            val at = if (mode == ListenMode.Usb) off + 1000 else off
            while (n < total) {
                for (k in 0 until 20_000) {
                    val t = (n + k) / fs
                    val e = 128 * Math.pow(10.0, db(t) / 20) * (1 + 0.3 * sin(2 * PI * 1000 * t))
                    buf[2 * k] = Math.round(e * cos(2 * PI * at * t)).toInt().toByte(); buf[2 * k + 1] = Math.round(e * sin(2 * PI * at * t)).toInt().toByte()
                }
                rx.feed(buf, buf.size); n += 20_000
            }
            val slots = got.drop((from * 50_000).toInt()).chunked(250)
            return slots.count { s -> s.all { it == 0f } }.toDouble() / slots.size
        }
        // 1.5 dB over then under the threshold, 6 times a second.
        assertEquals(0.0, silent(ListenMode.Am, 1.5, 0.2) { t -> -20 + 1.5 * sin(2 * PI * 6 * t) }, 0.0)
        // Gone after half a second: shut within 0.2 s.
        assertEquals(1.0, silent(ListenMode.Am, 1.5, 0.75) { t -> if (t < 0.5) -14.0 else -45.0 }, 0.0)
        // In FM, where the noise is loud once the carrier has gone, at once.
        assertEquals(1.0, silent(ListenMode.Nfm, 0.8, 0.57) { t -> if (t < 0.5) -14.0 else -45.0 }, 0.0)
        // Never over it: shut, even just under.
        assertEquals(1.0, silent(ListenMode.Am, 0.5, 0.0) { -21.0 }, 0.0)
        // SSB, silent for 0.4 s between two words: not shut.
        assertEquals(0.0, silent(ListenMode.Usb, 1.5, 0.2) { t -> if (t % 0.9 < 0.5) -10.0 else -45.0 }, 0.02)
    }
}
