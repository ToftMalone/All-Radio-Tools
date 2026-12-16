package com.allnetworktools

import com.allnetworktools.data.sdr.ListenMode
import com.allnetworktools.data.sdr.ListenReceiver
import com.allnetworktools.data.sdr.SdrCaps
import com.allnetworktools.data.sdr.SdrRadio
import com.allnetworktools.ui.pages.sdr.demodBand
import com.allnetworktools.ui.pages.sdr.silenceFrames
import com.allnetworktools.ui.pages.sdr.soundRate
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

    private class Radio(override val actualRate: Double) : SdrRadio {
        override val caps = SdrCaps("fake", 0, 1, 1)
        override fun setSampleRate(hz: Int, filterHz: Int) = true
        override fun setFrequency(hz: Long) = true
        override fun setLnaGain(db: Int) = true
        override fun setVgaGain(db: Int) = true
        override fun setAmp(on: Boolean) = true
        override fun setAntennaPower(on: Boolean) = true
        override fun startRx(onSamples: (ByteArray, Int) -> Unit, onError: (String) -> Unit) {}
        override fun close() {}
    }

    @Test
    fun theSoundUsesTheRateTheRadioReallyRuns() {
        // Issue #38: the RTL2832U's resampler makes 2 000 000.053 S/s when asked for 2 MS/s.
        assertEquals(2_000_000, soundRate(Radio(2_000_000.053), 2_000_000))
        assertEquals(2_999_999, soundRate(Radio(2_999_999.4), 3_000_000))
        // A driver that does not tell: the rate asked.
        assertEquals(10_000_000, soundRate(Radio(0.0), 10_000_000))
    }

    @Test
    fun aRateJustUnderAMultipleKeepsThePitch() {
        // 3 MS/s of samples must make one second of sound, even when the rate is a hair under 3 000 000 (issue #38: a
        // truncated decimation played it 9 % fast).
        for (rate in listOf(2_999_999, 2_000_000, 1_000_001)) {
            var frames = 0
            val rx = ListenReceiver(rate) { _, _ -> }
            rx.mode = ListenMode.Nfm
            rx.stereoOut = { _, n -> frames += n }
            val buf = ByteArray(131_072) { if (it % 2 == 0) 20 else -20 }
            var fed = 0L
            while (fed < 2L * rate) { rx.feed(buf, buf.size); fed += buf.size }
            val seconds = fed / 2.0 / rate
            assertEquals("rate $rate", ListenReceiver.AUDIO_RATE * seconds, frames.toDouble(), ListenReceiver.AUDIO_RATE * 0.01)
        }
    }

    @Test
    fun aDroppedTransferBecomesSilenceOfTheSameLength() {
        // 128 KiB at 2 MS/s is 65 536 samples, 32.8 ms: 1 638 frames of sound at 50 kHz.
        assertEquals(1638, silenceFrames(131_072, 2_000_000))
        assertEquals(0, silenceFrames(0, 2_000_000))
        assertEquals(ListenReceiver.AUDIO_RATE, silenceFrames(6_000_000, 3_000_000))
    }
}
