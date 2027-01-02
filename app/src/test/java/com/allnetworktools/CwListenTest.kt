package com.allnetworktools

import com.allnetworktools.data.sdr.ListenMode
import com.allnetworktools.data.sdr.ListenReceiver
import com.allnetworktools.data.sdr.Morse
import com.allnetworktools.data.sdr.OpenWith
import com.allnetworktools.model.Tool
import com.allnetworktools.ui.pages.sdr.HfTextMode
import com.allnetworktools.ui.pages.sdr.hfTextDialOnSwitch
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Morse in Listen's CW mode, and the decoders the spectrum offers by hand (issue #42). */
class CwListenTest {
    /**
     * A keyed carrier [offHz] + [carrierHz] off the middle of 8-bit I/Q at Listen's rate, sending [text] at [wpm], with a
     * little noise; fed to a receiver in CW mode tuned on [offHz]. Returns the receiver and its sound.
     */
    private fun listen(text: String, wpm: Double, offHz: Double, carrierHz: Double): Pair<ListenReceiver, FloatArray> {
        val fs = ListenReceiver.SAMPLE_RATE.toDouble()
        val got = ArrayList<Float>()
        val rx = ListenReceiver { b, n -> for (i in 0 until n) got += b[i] }
        rx.mode = ListenMode.Cw
        rx.offsetHz = offHz
        val keying = listOf(false to 300.0) + Morse.timing(text, wpm) + listOf(false to 600.0)
        val rnd = java.util.Random(42)
        val buf = ByteArray(2 * 65536)
        var k = 0
        var n = 0L
        var env = 0.0
        for ((on, ms) in keying) {
            repeat((ms * fs / 1000).toInt()) {
                // 5 ms rise and fall, as a real keyer shapes them (no clicks).
                env += ((if (on) 1.0 else 0.0) - env) * (1.0 / (0.005 * fs))
                val p = 2 * PI * (offHz + carrierHz) * n / fs
                buf[2 * k] = (60 * env * cos(p) + 3 * rnd.nextGaussian()).toInt().coerceIn(-127, 127).toByte()
                buf[2 * k + 1] = (60 * env * sin(p) + 3 * rnd.nextGaussian()).toInt().coerceIn(-127, 127).toByte()
                n++
                if (++k == 65536) { rx.feed(buf, 2 * k); k = 0 }
            }
        }
        if (k > 0) rx.feed(buf, 2 * k)
        return rx to got.toFloatArray()
    }

    @Test fun cwModeDecodesAKeyedCarrierOffTheMarker() {
        // The carrier 120 Hz above where Listen is tuned, as a marker set by eye on the spectrum leaves it.
        val (rx, audio) = listen("VVV CQ TEST", 20.0, 300_000.0, 120.0)
        assertTrue("decoded: '${rx.cwText}'", rx.cwText.contains("CQ TEST"))
        assertEquals(20.0, rx.cwWpm!!, 4.0)
        // And it is heard as a tone: the beat oscillator's 700 Hz plus the 120 Hz.
        var best = 0.0; var bestF = 0.0
        for (f in 400..1_300 step 10) {
            var cr = 0.0; var ci = 0.0
            for (i in audio.indices step 2) { val w = 2 * PI * f * i / ListenReceiver.AUDIO_RATE; cr += audio[i] * cos(w); ci += audio[i] * sin(w) }
            val p = cr * cr + ci * ci
            if (p > best) { best = p; bestF = f.toDouble() }
        }
        assertEquals(ListenMode.CW_TONE_HZ + 120, bestF, 20.0)
    }

    @Test fun cwModeDecodesACarrierOutsideTheChannelHeard() {
        // On the analyser the marker lands on a spectrum bin, often kHz from the carrier: the decoder still finds it,
        // above or below, though the 500 Hz heard does not hold it.
        for (off in listOf(1_400.0, -1_600.0)) {
            val (rx, _) = listen("VVV CQ TEST", 20.0, 300_000.0, off)
            assertTrue("$off Hz: decoded '${rx.cwText}'", rx.cwText.contains("CQ TEST"))
        }
    }

    /**
     * Carriers, each at so many hertz from the marker with an amplitude at any second, with noise for [cnrDb] in 500 Hz over an
     * amplitude of 1: the sound of CW mode.
     */
    private fun carriers(seconds: Double, cnrDb: Double, vararg stations: Pair<Double, (Double) -> Double>): FloatArray {
        val fs = ListenReceiver.SAMPLE_RATE.toDouble()
        val got = ArrayList<Float>()
        val rx = ListenReceiver { b, n -> for (i in 0 until n) got += b[i] }
        rx.mode = ListenMode.Cw
        rx.offsetHz = 300_000.0
        val rnd = java.util.Random(7)
        // The noise is 15 steps of the bytes, far over their own.
        val amp = 15 * sqrt(2 * 500 / fs * 10.0.pow(cnrDb / 10))
        val buf = ByteArray(2 * 65536)
        val levels = DoubleArray(stations.size)
        for (n in 0 until (seconds * fs).toInt()) {
            val t = n / fs
            var re = 15 * rnd.nextGaussian()
            var im = 15 * rnd.nextGaussian()
            for ((k, st) in stations.withIndex()) {
                // 5 ms rise and fall, as a real keyer shapes them.
                levels[k] += (st.second(t) - levels[k]) * (1 / (0.005 * fs))
                val p = 2 * PI * (300_000.0 + st.first) * n / fs
                re += amp * levels[k] * cos(p); im += amp * levels[k] * sin(p)
            }
            val k = n % 65536
            buf[2 * k] = re.roundToInt().coerceIn(-127, 127).toByte(); buf[2 * k + 1] = im.roundToInt().coerceIn(-127, 127).toByte()
            if (k == 65535) rx.feed(buf, buf.size)
        }
        return got.toFloatArray()
    }

    /** The tone at [hz] against all the rest of the last [seconds] of the sound, dB. */
    private fun sinad(a: FloatArray, hz: Double, seconds: Double): Double {
        var cr = 0.0; var ci = 0.0; var tot = 0.0
        val from = a.size - (seconds * ListenReceiver.AUDIO_RATE).toInt()
        for (i in from until a.size) { val w = 2 * PI * hz * i / ListenReceiver.AUDIO_RATE; cr += a[i] * cos(w); ci += a[i] * sin(w); tot += a[i].toDouble() * a[i] }
        val n = (a.size - from).toDouble()
        val tone = 2 * (cr * cr + ci * ci) / (n * n)
        return 10 * log10(tone / (tot / n - tone))
    }

    /**
     * 20 ppm are 280 Hz at 14 MHz and 560 Hz at 28: the decoder writes the text, and the sound now goes to the carrier it found.
     * At 12 dB of carrier to noise in 500 Hz the 700 Hz tone stands over 10 dB out of the noise; it was 19 dB under it.
     */
    @Test fun cwSoundGoesToTheCarrierTheDecoderFound() {
        for (off in listOf(-280.0, 560.0)) {
            val a = carriers(6.0, 12.0, off to { _ -> 1.0 })
            var best = -99.0
            // The decoder places the carrier within a few hertz.
            for (q in -20..20) best = maxOf(best, sinad(a, 700 + q * 0.25, 0.5))
            assertTrue("$off Hz off: $best dB", best > 8)
        }
    }

    /** A station on tune silent for 7 s, and another 800 Hz away, 20 dB stronger, all the time: the sound stays where it is tuned. */
    @Test fun cwSoundNeverLeavesAStationBetweenItsOvers() {
        val a = carriers(14.0, 14.0, 30.0 to { t -> if (t < 4 || t > 11) 1.0 else 0.0 }, 800.0 to { _ -> 10.0 })
        val s = sinad(a, 730.0, 1.0)
        assertTrue("the station on tune: $s dB", s > 8)
    }

    @Test fun hfTextModeSwitchKeepsTheSignalHandedOver() {
        // A CW signal at 7.030 MHz opened in PSK31: the dial 1000 Hz below it; switching to CW keeps the signal.
        assertEquals(7_029_300L, hfTextDialOnSwitch(HfTextMode.Psk31, HfTextMode.Cw, 7_029_000L, true))
        // From a preset, the new mode's own first preset, as before.
        assertEquals(3_559_000L, hfTextDialOnSwitch(HfTextMode.Psk31, HfTextMode.Cw, 7_040_000L, true))
        assertEquals(3_559_000L, hfTextDialOnSwitch(HfTextMode.Mt63, HfTextMode.Cw, 14_049_000L, false))
    }

    @Test fun cwTextIsClearedInAnotherMode() {
        val (rx, _) = listen("CQ", 20.0, 200_000.0, 0.0)
        rx.mode = ListenMode.Usb
        rx.feed(ByteArray(20_000), 20_000)
        assertEquals("", rx.cwText)
    }

    /** CW keeps the usual default modes of the band plan: it is picked by hand. */
    @Test fun cwIsNeverTheGuessedMode() {
        for (hz in listOf(3_560_000L, 7_030_000L, 10_120_000L, 14_050_000L, 145_500_000L)) assertFalse(ListenMode.guess(hz) == ListenMode.Cw)
    }

    @Test fun openWithOffersTheHfDecodersOnHf() {
        for (hz in listOf(7_030_000L, 14_074_000L)) {
            val tools = OpenWith.tools(hz)
            assertTrue("$hz: $tools", Tool.HfText in tools)
            assertTrue("$hz: $tools", Tool.Hf in tools)
            assertTrue("$hz: $tools", Tool.Rtty in tools)
            assertEquals(Tool.Listen, tools.last())
        }
        // The FT8 tool opens on the band's dial.
        assertEquals(7_074_000L, OpenWith.nearestDial(com.allnetworktools.data.sdr.HfMode.Ft8, 7_030_000L).dialHz)
    }

    /** Issue #44: the LoRa mesh tools on 433, 868 and 915 MHz and around them, never on other bands. */
    @Test fun openWithOffersTheLoraToolsOnTheirBands() {
        val lora = listOf(Tool.Meshtastic, Tool.MeshCore, Tool.LoraAprs)
        for (hz in listOf(433_775_000L, 433_875_000L, 434_500_000L, 866_000_000L, 869_525_000L, 869_618_000L, 862_000_000L, 906_875_000L, 915_000_000L)) {
            val tools = OpenWith.tools(hz)
            assertTrue("$hz: $tools", tools.containsAll(lora))
            assertEquals(Tool.Listen, tools.last())
        }
        for (hz in listOf(7_030_000L, 145_500_000L, 446_006_250L, 1_090_000_000L)) {
            val tools = OpenWith.tools(hz)
            assertTrue("$hz: $tools", lora.none { it in tools })
        }
    }

    @Test fun theDigitalModesToolStaysOnTheBand() {
        // Its own mode when the band has a dial for it.
        assertEquals(7_038_600L, OpenWith.dialFor(com.allnetworktools.data.sdr.HfMode.Wspr, 7_030_000L).dialHz)
        // 60 m has FT8 only: WSPR or JS8 switch to FT8 there rather than jump to 40 m.
        for (m in listOf(com.allnetworktools.data.sdr.HfMode.Wspr, com.allnetworktools.data.sdr.HfMode.Js8)) {
            val b = OpenWith.dialFor(m, 5_357_000L)
            assertEquals(com.allnetworktools.data.sdr.HfMode.Ft8, b.mode)
            assertEquals(5_357_000L, b.dialHz)
        }
        // 2 m is offered too, on its own dials.
        assertTrue(Tool.Hf in OpenWith.tools(144_174_000L))
        assertEquals(144_489_000L, OpenWith.dialFor(com.allnetworktools.data.sdr.HfMode.Wspr, 144_489_000L).dialHz)
    }

    @Test fun openWithKeepsHfDecodersOffUhf() {
        val tools = OpenWith.tools(433_920_000L)
        assertFalse(tools.toString(), Tool.HfText in tools)
        assertFalse(tools.toString(), Tool.Hf in tools)
        assertFalse(tools.toString(), Tool.Rtty in tools)
        assertTrue(tools.toString(), Tool.Ism in tools)
        assertTrue(tools.toString(), Tool.Tpms in tools)
        assertTrue(tools.toString(), Tool.ProtoView in tools)
        assertTrue(tools.toString(), Tool.Listen in tools)
        // A tool with its own fixed band is offered only in it.
        assertFalse(Tool.Adsb in OpenWith.tools(433_920_000L))
        assertTrue(Tool.Adsb in OpenWith.tools(1_090_000_000L))
    }
}
