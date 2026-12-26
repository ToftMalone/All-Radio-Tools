package com.allnetworktools

import com.allnetworktools.data.sdr.Fc0012
import com.allnetworktools.data.sdr.SdrCaps
import com.allnetworktools.data.sdr.SdrDevice
import com.allnetworktools.data.sdr.SdrFailure
import com.allnetworktools.data.sdr.SdrKind
import com.allnetworktools.data.sdr.SdrSettings
import com.allnetworktools.data.sdr.sdrFailureText
import com.allnetworktools.model.Tool
import com.allnetworktools.ui.pages.sdr.sdrCompatible
import com.allnetworktools.util.S
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The range of the radio plugged in: its make's until it is opened, then its own (an RTL-SDR's FC0012 stops at 948 MHz). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "fr")
class SdrKnownRangeTest {
    private val stick = SdrDevice("RTL-SDR", null, SdrKind.RtlSdr)
    private val fc0012 = SdrCaps("RTL-SDR (FC0012)", Fc0012.MIN_HZ, Fc0012.MAX_HZ, 3_200_000)

    @Before
    @After
    fun forget() {
        SdrSettings.forgetRange()
        SdrSettings.converterHz = 0L
    }

    @Test fun theToolListFollowsTheTunerOnceOpened() {
        assertTrue(sdrCompatible(Tool.Adsb, stick))
        assertTrue(sdrCompatible(Tool.Iridium, stick))
        SdrSettings.opened(SdrKind.RtlSdr, fc0012)
        assertFalse(sdrCompatible(Tool.Adsb, stick))
        assertFalse(sdrCompatible(Tool.Iridium, stick))
        assertTrue(sdrCompatible(Tool.Sonde, stick))
        // Another make keeps its own range.
        assertTrue(sdrCompatible(Tool.Adsb, SdrDevice("Airspy", null, SdrKind.Airspy)))
        // Unplugged: the next stick may have another tuner.
        SdrSettings.forgetRange()
        assertTrue(sdrCompatible(Tool.Adsb, stick))
    }

    @Test fun theConverterStillCounts() {
        SdrSettings.opened(SdrKind.RtlSdr, fc0012)
        SdrSettings.converterHz = 125_000_000L
        assertEquals(0L..823_000_000L, SdrSettings.tunable(SdrKind.RtlSdr, null))
        assertEquals(0L..823_000_000L, SdrSettings.knownRange)
    }

    @Test fun outOfRangeGivesTheRealLimits() {
        assertNull(SdrSettings.knownRange)
        assertEquals(S(R.string.sdr_settings_refused), sdrFailureText(SdrFailure.OutOfRange))
        SdrSettings.opened(SdrKind.RtlSdr, fc0012)
        assertEquals(S(R.string.sdr_out_of_range_known, "22 MHz", "948 MHz"), sdrFailureText(SdrFailure.OutOfRange))
        SdrSettings.opened(SdrKind.Pluto, SdrCaps("PlutoSDR", 70_000_000L, 6_000_000_000L, 5_000_000))
        assertEquals(S(R.string.sdr_out_of_range_known, "70 MHz", "6 GHz"), sdrFailureText(SdrFailure.OutOfRange))
        // Only a range problem reads as one.
        assertEquals(S(R.string.sdr_no_answer), sdrFailureText(SdrFailure.NoAnswer))
        assertEquals(S(R.string.sdr_radio_refused), sdrFailureText(SdrFailure.Refused))
    }
}
