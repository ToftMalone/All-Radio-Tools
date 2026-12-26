package com.allnetworktools

import com.allnetworktools.data.sdr.ListenMode
import com.allnetworktools.data.sdr.ListenReceiver
import com.allnetworktools.data.sdr.OffCentre
import com.allnetworktools.data.sdr.SpectrumPeak
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** The radio tuned beside the channel listened to, off its own DC residue, while the view stays where it is. */
class OffCentreTest {
    private val view = 145_500_000L
    /** The widths of all the radios: RTL-SDR, Airspy, PlutoSDR, HackRF. */
    private val rates = listOf(1, 2, 3, 4, 5, 6, 10, 20).map { it * 1_000_000 }

    @Test fun aChannelInTheMiddleMovesTheRadioAside() {
        for (rate in rates) for (mode in ListenMode.entries) {
            val radio = OffCentre.place(view, view, mode, rate)
            assertTrue("$rate $mode", OffCentre.clear(mode, view - radio, rate))
            // The channel stays well inside what is sampled, and little of the width is lost.
            assertTrue("$rate $mode", abs(view - radio) + mode.bandwidthHz / 2 < rate * 0.46)
            assertTrue("$rate $mode", abs(view - radio) <= rate / 4)
        }
    }

    @Test fun aChannelAwayFromTheMiddleLeavesTheRadioThere() {
        assertEquals(view, OffCentre.place(view, view + 700_000, ListenMode.Nfm, 2_000_000))
        assertEquals(view, OffCentre.place(view, view - 700_000, ListenMode.Wfm, 2_000_000))
        // At 20 MS/s the first filter is loose: 250 kHz away, the residue folds onto the channel.
        assertTrue(OffCentre.place(view, view + 250_000, ListenMode.Nfm, 20_000_000) != view)
    }

    /** Wherever the narrow channel is in the view, it is clear of the residue and inside the band. */
    @Test fun everyPlaceOfTheMarker() {
        for (rate in rates) for (off in -rate / 2 + 20_000..rate / 2 - 20_000 step 1_000) {
            val radio = OffCentre.place(view, view + off, ListenMode.Nfm, rate)
            assertTrue("$rate $off", OffCentre.clear(ListenMode.Nfm, view + off - radio, rate))
            assertTrue("$rate $off", abs(view + off - radio) < rate / 2)
        }
    }

    @Test fun smallMovesRetuneNothing() {
        val rate = 2_000_000
        var radio = OffCentre.place(view, view, ListenMode.Nfm, rate)
        val aside = radio
        for (off in -30_000L..30_000L step 1_000L) {
            radio = OffCentre.place(view, view + off, ListenMode.Nfm, rate, radio)
            assertEquals("$off", aside, radio)
        }
        // Far enough, the radio goes back to the middle and the whole width shows again.
        assertEquals(view, OffCentre.place(view, view + 60_000, ListenMode.Nfm, rate, radio))
    }

    @Test fun theLimitsOfTheRadio() {
        val rtl = 24_000_000L..1_766_000_000L
        assertEquals(24_125_000L, OffCentre.place(24_000_000L, 24_000_000L, ListenMode.Am, 2_000_000, range = rtl))
        assertEquals(1_765_875_000L, OffCentre.place(1_766_000_000L, 1_765_999_000L, ListenMode.Nfm, 2_000_000, range = rtl))
        // Nowhere to go: the view's own centre.
        assertEquals(view, OffCentre.place(view, view, ListenMode.Nfm, 2_000_000, range = view..view))
        assertEquals(24_350_000L, OffCentre.listenCentre(24_100_000L, below = true, range = rtl))
        assertEquals(23_850_000L, OffCentre.listenCentre(24_100_000L, below = true))
        assertEquals(24_350_000L, OffCentre.listenCentre(24_100_000L, below = false, range = rtl))
    }

    /** A carrier in the band shows at the same point of the view wherever the radio itself is tuned. */
    @Test fun theViewDoesNotMove() {
        for (rate in rates) for (zoom in listOf(1, 2, 16)) for (mode in listOf(ListenMode.Nfm, ListenMode.Wfm)) {
            val size = 1024 * zoom
            val radio = OffCentre.place(view, view, mode, rate)
            fun spectrumAt(centre: Long, carrier: Long) = FloatArray(size) { -100f }.also { it[size / 2 + Math.round((carrier - centre).toDouble() * size / rate).toInt()] = -20f }
            // Ten points right of the middle of the view.
            val carrier = view + Math.round(10.0 * rate / size)
            val before = OffCentre.cut(spectrumAt(view, carrier), 1024, 0, rate)
            val after = OffCentre.cut(spectrumAt(radio, carrier), 1024, view - radio, rate)
            assertEquals(1024, after.size)
            assertEquals("$rate $zoom $mode", 522, before.indices.maxBy { before[it] })
            assertEquals("$rate $zoom $mode", 522, after.indices.maxBy { after[it] })
        }
    }

    @Test fun theStripNotReceivedIsAFlatLineAtTheNoise() {
        val raw = FloatArray(1024) { if (it % 2 == 0) -90f else -92f }
        assertSame(raw, OffCentre.cut(raw, 1024, 0, 2_000_000))
        // The radio 125 kHz under the view: 64 points are missing on the left... of the band above it.
        val up = OffCentre.cut(raw, 1024, 125_000, 2_000_000)
        assertEquals(raw[64], up[0], 0f)
        assertEquals(raw[1023], up[959], 0f)
        for (i in 960 until 1024) assertEquals(-90f, up[i], 0f)
        val down = OffCentre.cut(raw, 1024, -125_000, 2_000_000)
        assertEquals(raw[0], down[64], 0f)
        for (i in 0 until 64) assertEquals(-90f, down[i], 0f)
        // Zoomed in twice, nothing is missing.
        val zoomed = FloatArray(2048) { it.toFloat() }
        assertEquals(512f + 128f, OffCentre.cut(zoomed, 1024, 125_000, 2_000_000)[0], 0f)
    }

    @Test fun thePeakLeavesOutTheResidueWhereItIs() {
        val db = FloatArray(1024) { -90f }
        db[448] = -30f
        db[700] = -50f
        assertEquals(448, SpectrumPeak.index(db))
        assertEquals(700, SpectrumPeak.index(db, 448))
        assertEquals(448, SpectrumPeak.index(db, -200))
        assertEquals(448, SpectrumPeak.index(db, 5_000))
    }

    /** The receiver on a radio that gives nothing but its residue. */
    private fun levelOfResidue(mode: ListenMode, rate: Int, offsetHz: Long): Double {
        val rx = ListenReceiver(rate) { _, _ -> }
        rx.mode = mode
        rx.offsetHz = offsetHz.toDouble()
        val buf = ByteArray(131_072) { 4 }
        var fed = 0L
        while (fed < rate * 2L / 5) { rx.feed(buf, buf.size); fed += buf.size }
        return rx.levelDb
    }

    @Test fun theResidueIsHeardInTheMiddleAndNotBesideIt() {
        for (rate in listOf(1_000_000, 2_000_000, 3_000_000, 10_000_000, 20_000_000)) for (mode in listOf(ListenMode.Nfm, ListenMode.Am, ListenMode.Cw, ListenMode.Wfm)) {
            val middle = levelOfResidue(mode, rate, 0L)
            assertTrue("$rate $mode $middle", middle > -35)
            val aside = levelOfResidue(mode, rate, view - OffCentre.place(view, view, mode, rate))
            assertTrue("$rate $mode: $middle then $aside", aside < middle - 40)
        }
    }

    @Test fun listenKeepsClearInEachMode() {
        val rate = ListenReceiver.SAMPLE_RATE
        for (mode in ListenMode.entries) {
            assertTrue("$mode", OffCentre.clear(mode, OffCentre.LISTEN_HZ, rate))
            assertTrue("$mode", OffCentre.clear(mode, -OffCentre.LISTEN_HZ, rate))
            assertFalse("$mode", OffCentre.clear(mode, 0L, rate))
        }
        assertFalse(OffCentre.clear(ListenMode.Wfm, 100_000L, rate))
        assertTrue(OffCentre.clear(ListenMode.Nfm, 100_000L, rate))
    }
}
