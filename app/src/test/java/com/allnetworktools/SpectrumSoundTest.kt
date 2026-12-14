package com.allnetworktools

import com.allnetworktools.data.sdr.ListenMode
import com.allnetworktools.ui.pages.sdr.demodBand
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SpectrumSoundTest {
    @Test
    fun theChannelShadedPerMode() {
        // a 10 MHz view around 145.5 MHz: 1 MHz is a tenth of it
        val c = 145_500_000.0; val span = 10e6
        val fm = demodBand(ListenMode.Nfm, 145_500_000L, c, span)!!
        assertEquals(0.5f - 0.0008f, fm.start, 1e-4f); assertEquals(0.5f + 0.0008f, fm.endInclusive, 1e-4f)
        val usb = demodBand(ListenMode.Usb, 145_500_000L, c, span)!!
        assertEquals(0.5f, usb.start, 1e-5f); assertEquals(0.5f + 0.00024f, usb.endInclusive, 1e-5f)
        val lsb = demodBand(ListenMode.Lsb, 145_500_000L, c, span)!!
        assertEquals(0.5f, lsb.endInclusive, 1e-5f)
        // out of view: nothing; at the edge: clipped to the view
        assertNull(demodBand(ListenMode.Nfm, 160_000_000L, c, span))
        assertEquals(1f, demodBand(ListenMode.Wfm, 150_500_000L, c, span)!!.endInclusive, 0f)
    }
}
