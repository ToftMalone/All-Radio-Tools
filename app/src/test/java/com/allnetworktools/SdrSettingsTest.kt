package com.allnetworktools.data.sdr

import com.allnetworktools.ui.pages.sdr.fitSpan
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SdrSettingsTest {
    private class Fake : SdrRadio {
        override val caps = SdrCaps("fake", 0, 1, 1)
        val calls = ArrayList<String>()
        override fun setSampleRate(hz: Int, filterHz: Int) = true
        override fun setFrequency(hz: Long) = true
        override fun setLnaGain(db: Int) = true.also { calls += "lna $db" }
        override fun setVgaGain(db: Int) = true.also { calls += "vga $db" }
        override fun setAmp(on: Boolean) = true.also { calls += "amp $on" }
        override fun setAntennaPower(on: Boolean) = true.also { calls += "bias $on" }
        override fun setNativeGain(value: Int) = true.also { calls += "native $value" }
        override fun startRx(onSamples: (ByteArray, Int) -> Unit, onError: (String) -> Unit) {}
        override fun close() {}
    }

    @Test fun spectrumWidthsFollowTheRadio() {
        // Issue #38: an RTL-SDR loses samples at 3 MS/s, so the analyser stops at 2 MHz on it.
        assertEquals(listOf(1, 2), SdrKind.RtlSdr.spectrumSpans("Blog V4"))
        assertEquals(listOf(1, 2), SdrKind.RtlSdr.spectrumSpans(null))
        assertEquals(listOf(2, 10), SdrKind.Airspy.spectrumSpans("AIRSPY"))
        assertEquals(listOf(2, 3, 6), SdrKind.Airspy.spectrumSpans("AIRSPY MINI"))
        // 20 MHz asked of an RTL-SDR: its widest, 2 MHz; a 3 MHz picked before falls back to 2 as well. 5 asked of an
        // Airspy R2: 2 (10 is wider than asked).
        assertEquals(2, fitSpan(20, SdrKind.RtlSdr.spectrumSpans(null)))
        assertEquals(2, fitSpan(3, SdrKind.RtlSdr.spectrumSpans("Blog V4")))
        assertEquals(2, fitSpan(10, SdrKind.RtlSdr.spectrumSpans("Blog V4")))
        assertEquals(2, fitSpan(5, SdrKind.Airspy.spectrumSpans(null)))
        assertEquals(10, fitSpan(20, SdrKind.Airspy.spectrumSpans(null)))
        assertEquals(1, fitSpan(0, SdrKind.RtlSdr.spectrumSpans(null)))
    }

    @Test fun theManagedRadioPassesTheRealRateOn() {
        val f = object : SdrRadio by Fake() { override val actualRate = 2_000_000.053 }
        assertEquals(2_000_000.053, ManagedRadio(f, SdrKind.RtlSdr).actualRate, 0.0)
        assertEquals(0.0, ManagedRadio(Fake(), SdrKind.HackRf).actualRate, 0.0)
    }

    @Test fun aPickedNativeGainReplacesTheHackRfScale() {
        val f = Fake()
        val r = ManagedRadio(f, SdrKind.RtlSdr)
        SdrSettings.nativeAuto = false
        SdrSettings.nativeGain = 29
        r.setLnaGain(32); r.setVgaGain(20); r.setAmp(true)
        assertEquals(listOf("native 29", "native 29", "native 29"), f.calls)
        // Automatic: the tools' HackRF-scale values go through, the driver maps them.
        f.calls.clear()
        SdrSettings.nativeAuto = true
        r.setLnaGain(32)
        assertEquals(listOf("lna 32"), f.calls)
    }

    /** The radio's word for a gain setting comes with the amplifier, the last of the three a tool sends. */
    @Test fun gainAcknowledgedOnceTheAmplifierIsIn() {
        val r = ManagedRadio(Fake(), SdrKind.HackRf)
        assertEquals(0L, r.gainAppliedNs)
        r.setLnaGain(40); r.setVgaGain(30)
        assertEquals(0L, r.gainAppliedNs)
        val before = System.nanoTime()
        r.setAmp(true)
        assertTrue(r.gainAppliedNs >= before)
        assertTrue(r.setFrequency(433_920_000L))
        assertEquals(433_920_000L + SdrSettings.converterHz, r.tunedHz)
    }

    @Test fun theHackRfKeepsItsOwnGains() {
        val f = Fake()
        val r = ManagedRadio(f, SdrKind.HackRf)
        SdrSettings.nativeAuto = false
        r.setVgaGain(20)
        assertEquals(listOf("vga 20"), f.calls)
        SdrSettings.nativeAuto = true
    }

    /** While it transmits, the radio stays on the frequency the transmission was checked for, with its settings. */
    @Test fun nothingMovesTheRadioWhileItTransmits() {
        val tuned = ArrayList<Long>()
        val f = object : SdrRadio {
            override val caps = SdrCaps("fake", 0, 1, 1)
            val amps = ArrayList<Boolean>()
            override fun setSampleRate(hz: Int, filterHz: Int) = true
            override fun setFrequency(hz: Long) = true.also { tuned += hz }
            override fun setLnaGain(db: Int) = true
            override fun setVgaGain(db: Int) = true
            override fun setAmp(on: Boolean) = true.also { amps += on }
            override fun setAntennaPower(on: Boolean) = true
            override fun startRx(onSamples: (ByteArray, Int) -> Unit, onError: (String) -> Unit) {}
            override fun startTx(fill: (ByteArray) -> Unit, onError: (String) -> Unit) = true
            override fun close() {}
        }
        val r = ManagedRadio(f, SdrKind.HackRf)
        TxSettings.setForTest("F4ABC", true)
        val e = Emission.around(145_000_000L, 6_000, 6_000, TxUse.Amateur)
        TxPolicy.declared = e
        assertTrue(r.setFrequency(144_700_000L))
        assertTrue(r.startTx({}, {}))
        // A preset touched while talking would have sent the carrier to the air band.
        assertTrue(!r.setFrequency(121_500_000L))
        assertTrue(!r.setAmp(true))
        assertTrue(!r.setSampleRate(20_000_000, 15_000_000))
        assertEquals(listOf(144_700_000L), tuned)
        assertTrue(f.amps.isEmpty())
        r.stopStreaming()
        assertTrue(r.setFrequency(121_500_000L))
        TxPolicy.declared = null
        TxSettings.setForTest("", false)
    }

    @Test fun biasTeeAppliesToTheRadioInUse() {
        val f = Fake()
        SdrSettings.active = ManagedRadio(f, SdrKind.RtlSdr)
        SdrSettings.biasTee = true
        SdrSettings.applyBiasTee()
        SdrSettings.biasTee = false
        SdrSettings.applyBiasTee()
        assertEquals(listOf("bias true", "bias false"), f.calls)
        SdrSettings.active = null
        assertTrue(SdrKind.Pluto.biasTee.not())
    }

    /**
     * Issue #18: switching tools, the old tool closes its radio in the background while the new one opens it. The
     * new one must wait for that close (its last command, receive off) to end, or the radio falls silent.
     */
    @Test fun aNewRadioWaitsForThePreviousToClose() {
        val events = java.util.Collections.synchronizedList(ArrayList<String>())
        val slow = object : SdrRadio {
            override val caps = SdrCaps("old", 0, 1, 1)
            override fun setSampleRate(hz: Int, filterHz: Int) = true
            override fun setFrequency(hz: Long) = true
            override fun setLnaGain(db: Int) = true
            override fun setVgaGain(db: Int) = true
            override fun setAmp(on: Boolean) = true
            override fun setAntennaPower(on: Boolean) = true
            override fun startRx(onSamples: (ByteArray, Int) -> Unit, onError: (String) -> Unit) {}
            override fun close() { Thread.sleep(300); events += "old closed" }
        }
        val old = ManagedRadio(slow, SdrKind.HackRf)
        SdrSettings.active = old
        val closer = Thread { Thread.sleep(50); old.close() }.apply { start() }
        ManagedRadio.Gate.awaitFree()
        events += "new opens"
        closer.join()
        assertEquals(listOf("old closed", "new opens"), events.toList())
        assertEquals(null, SdrSettings.active)
        // Closing twice is harmless.
        old.close()
        assertEquals(1, events.count { it == "old closed" })
    }

    /** A radio its tool never closes is closed after the wait, so the new tool still starts. */
    @Test fun aStaleRadioIsClosedAfterTheWait() {
        var closed = false
        val stuck = object : SdrRadio {
            override val caps = SdrCaps("stuck", 0, 1, 1)
            override fun setSampleRate(hz: Int, filterHz: Int) = true
            override fun setFrequency(hz: Long) = true
            override fun setLnaGain(db: Int) = true
            override fun setVgaGain(db: Int) = true
            override fun setAmp(on: Boolean) = true
            override fun setAntennaPower(on: Boolean) = true
            override fun startRx(onSamples: (ByteArray, Int) -> Unit, onError: (String) -> Unit) {}
            override fun close() { closed = true }
        }
        SdrSettings.active = ManagedRadio(stuck, SdrKind.HackRf)
        val t0 = System.currentTimeMillis()
        ManagedRadio.Gate.awaitFree()
        assertTrue(closed)
        assertTrue(System.currentTimeMillis() - t0 >= 4_900)
        assertEquals(null, SdrSettings.active)
    }
}

class SdrChunksTest {
    @Test fun aBigTransferIsHandedOverInPiecesThatFitTheToolsBuffers() {
        // 262144 bytes, as an RTL-SDR reads them: the log of the V4 that would not start.
        val big = ByteArray(262_144) { (it % 251).toByte() }
        val got = ArrayList<ByteArray>()
        deliverInChunks(big, big.size) { b, n -> assertTrue(n <= SDR_MAX_CHUNK); got += b.copyOf(n) }
        assertEquals(2, got.size)
        assertTrue(got.all { it.size % 2 == 0 })
        assertEquals(big.toList(), got.flatMap { it.toList() })
    }

    @Test fun aSmallTransferIsPassedAsIs() {
        val b = ByteArray(1000)
        var calls = 0
        deliverInChunks(b, 1000) { x, n -> calls++; assertTrue(x === b); assertEquals(1000, n) }
        assertEquals(1, calls)
    }

    @Test fun anOddLengthNeverSplitsAnIqPair() {
        val b = ByteArray(SDR_MAX_CHUNK + 5)
        val sizes = ArrayList<Int>()
        deliverInChunks(b, b.size) { _, n -> sizes += n }
        assertTrue(sizes.all { it % 2 == 0 })
        assertTrue(sizes.sum() >= b.size - 1)
    }
}
