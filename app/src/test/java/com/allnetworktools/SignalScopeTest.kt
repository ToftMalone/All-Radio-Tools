package com.allnetworktools

import com.allnetworktools.data.sdr.IqCapture
import com.allnetworktools.data.sdr.SignalId
import com.allnetworktools.data.sdr.SignalMod
import com.allnetworktools.data.sdr.SignalScope
import com.allnetworktools.data.sdr.SignalTraits
import kotlin.math.PI
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** What the magnifier reads in the samples of made-up signals, with noise. */
class SignalScopeTest {
    private val c = 145e6
    private val off = 230e3

    /** As the analyser does: the width from the spectrum shown, then the samples. */
    private fun look(cap: IqCapture, hz: Double = cap.centreHz + off): SignalTraits {
        val m = SignalId.measure(SignalLab.view(cap), ((hz - (cap.centreHz - cap.rate / 2)) / cap.rate).toFloat(), cap.centreHz, cap.rate)
        val t = SignalScope.examine(cap, m.hz.toDouble(), m.bwHz, 3 * m.resolutionHz)
        return t
    }

    private fun air(w: SignalLab.Wave, width: Double, snr: Double = 14.0, s: Double = 1.2, rate: Double = 2e6, centre: Double = c) = SignalLab.air(w, rate, s, off, snr, width, centre)

    @Test fun fourToneRadio() {
        val t = look(air(SignalLab.fsk(4800.0, 1944.0, 4, 1.3), 9e3))
        assertEquals(SignalMod.Fsk, t.mod); assertEquals(4, t.levels); assertEquals(4800.0, t.baud!!, 1.0)
        assertEquals(1944.0, t.deviationHz!!, 350.0)
    }

    @Test fun dmrTerminalBursts() {
        val t = look(air(SignalLab.bursts(SignalLab.fsk(4800.0, 1944.0, 4, 1.3), 0.0275, 0.060, 0.01), 9e3, 16.0))
        assertEquals(4800.0, t.baud!!, 1.0); assertEquals(60.0, t.everyMs!!, 1.0); assertEquals(27.5, t.burstMs!!, 2.0)
    }

    @Test fun twoToneBursts() {
        val t = look(air(SignalLab.bursts(SignalLab.fsk(9600.0, 2400.0, 2, 1.3, 0.8), 0.0267, 0.19, 0.03), 12e3, 16.0))
        assertEquals(SignalMod.Fsk, t.mod); assertEquals(2, t.levels); assertEquals(9600.0, t.baud!!, 1.0)
    }

    @Test fun pager() {
        val t = look(air(SignalLab.fsk(1200.0, 4500.0, 2, 1.3, 0.1), 12e3))
        assertEquals(SignalMod.Fsk, t.mod); assertEquals(2, t.levels); assertEquals(1200.0, t.baud!!, 1.0)
    }

    @Test fun tetraCarrier() {
        val t = look(air(SignalLab.psk(18000.0, 0.35, 1.3), 25e3))
        assertEquals(SignalMod.Psk, t.mod); assertEquals(18000.0, t.baud!!, 5.0)
    }

    @Test fun gsmCarrier() {
        val t = look(air(SignalLab.fsk(270833.333, 67708.0, 2, 0.6, 1.0), 200e3, s = 0.5))
        assertEquals(270833.333, t.baud!!, 30.0)
    }

    @Test fun narrowFmVoice() {
        val t = look(air(SignalLab.fm(3500.0, 1.3) { SignalLab.voice(it) }, 11e3))
        assertEquals(SignalMod.Fm, t.mod); assertNull(t.baud)
    }

    @Test fun fmStation() {
        val t = look(air(SignalLab.fm(75000.0, 1.3) { t -> 0.75 * SignalLab.voice(t) + 0.09 * sin(2 * PI * 19000 * t) + 0.1 * SignalLab.voice(t + 3) * sin(2 * PI * 38000 * t) }, 180e3, 20.0))
        assertEquals(SignalMod.Fm, t.mod); assertTrue("pilot" in t.marks)
    }

    @Test fun amVoice() {
        val t = look(air(SignalLab.am { 0.8 * SignalLab.voice(it) }, 8e3))
        assertEquals(SignalMod.Am, t.mod); assertTrue(t.marks.isEmpty())
    }

    @Test fun bareCarrier() {
        val t = look(air(SignalLab.am { 0.0 }, 5e3))
        assertEquals(SignalMod.Carrier, t.mod)
    }

    @Test fun morse() {
        val t = look(air({ t -> val on = ((t / 0.06).toInt() * 7919 % 5) > 1; (if (on) 1.0 else 0.0) to 0.0 }, 5e3, 18.0))
        assertEquals(SignalMod.Keyed, t.mod)
    }

    @Test fun vorBeacon() {
        val t = look(air(SignalLab.am { t -> 0.3 * sin(2 * PI * 30 * t) + 0.3 * sin(2 * PI * 9960 * t + 16 * sin(2 * PI * 30 * t)) }, 25e3))
        assertTrue("vor" in t.marks)
    }

    @Test fun landingAid() {
        val t = look(air(SignalLab.am { t -> 0.2 * sin(2 * PI * 90 * t) + 0.2 * sin(2 * PI * 150 * t) }, 8e3))
        assertTrue("ils" in t.marks)
    }

    @Test fun lora() {
        for ((sf, bw) in listOf(7 to 125e3, 9 to 125e3, 11 to 250e3)) {
            val sym = LoraTx.symbols(ByteArray(40) { (it * 37).toByte() }, sf, 1)
            val (re, im) = LoraTx.waveform(sym, sf, bw, 2e6, mixHz = off)
            val g = java.util.Random(4)
            val pad = 300_000
            val b = ByteArray(2 * (re.size + 2 * pad)) { i -> val k = i / 2 - pad; val v = if (k in re.indices) (if (i and 1 == 0) re[k] else im[k]) else 0.0; (30 * v + 20 * g.nextGaussian()).toInt().toByte() }
            val t = look(IqCapture(b, b.size, 2e6, c))
            assertEquals(SignalMod.Chirp, t.mod); assertEquals(sf, t.sf); assertEquals(bw, t.loraBwHz, 1.0)
        }
    }

    @Test fun dabBlock() {
        val t = look(air(SignalLab.ofdm(1536, 1e-3, 246e-6, 2e6, 0.1), 1.54e6, 10.0, 0.1, 5e6, 220e6))
        assertEquals("DAB", t.ofdm)
    }

    @Test fun lteCell() {
        val t = look(air(SignalLab.ofdm(300, 1 / 15e3, 4.7e-6, 10e6, 0.06), 4.5e6, 8.0, 0.06, 10e6, 806e6))
        assertEquals("LTE", t.ofdm)
    }

    @Test fun wifiBursts() {
        val t = look(SignalLab.air(SignalLab.bursts(SignalLab.ofdm(52, 3.2e-6, 0.8e-6, 20e6, 0.02), 0.0012, 0.0031, 0.001), 20e6, 0.02, 0.0, 14.0, 16.6e6, 2437e6), 2437e6)
        assertEquals("Wi-Fi", t.ofdm); assertNotNull(t.burstMs)
    }

    @Test fun aircraftTransponder() {
        val t = look(air({ t ->
            val x = (t - 0.003) % 0.0071; val us = x * 1e6
            val pre = us < 0.5 || us in 1.0..1.5 || us in 3.5..4.0 || us in 4.5..5.0
            val bit = us >= 8 && us < 120 && ((((us - 8).toInt() * 7919 + ((t - 0.003) / 0.0071).toInt() * 104729) % 101 % 2 == 0) == (((us - 8) % 1.0) < 0.5))
            (if (t > 0.003 && (pre || bit)) 1.0 else 0.0) to 0.0
        }, 2e6, 14.0, 0.3, 5e6))
        assertNotNull(t.burstMs); assertEquals(0.12, t.burstMs!!, 0.05)
        assertEquals(SignalMod.Pulses, t.mod)
    }

    /** Noise shaped to a channel has neither clock, nor guard interval, nor chirp; nothing at all is nothing. */
    @Test fun noiseIsNotTakenForASignal() {
        for (seed in 1L..4L) for (w in listOf(9e3, 25e3, 130e3, 1.5e6)) {
            val t = look(air(SignalLab.hiss(w, 0.35, seed), w, 14.0, 0.3))
            assertNull(t.ofdm); assertTrue(t.mod != SignalMod.Chirp); assertNull("$seed $w", t.baud)
        }
        assertTrue(!look(air({ 0.0 to 0.0 }, 10e3)).present)
    }
}
