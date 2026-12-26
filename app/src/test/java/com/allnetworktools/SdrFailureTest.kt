package com.allnetworktools

import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import androidx.test.core.app.ApplicationProvider
import com.allnetworktools.data.sdr.Airspy
import com.allnetworktools.data.sdr.HackRf
import com.allnetworktools.data.sdr.PlutoSdr
import com.allnetworktools.data.sdr.R82xx
import com.allnetworktools.data.sdr.Rtl2832
import com.allnetworktools.data.sdr.RtlBus
import com.allnetworktools.data.sdr.RtlSdr
import com.allnetworktools.data.sdr.RtlTuner
import com.allnetworktools.data.sdr.SdrCaps
import com.allnetworktools.data.sdr.SdrDevice
import com.allnetworktools.data.sdr.SdrFailure
import com.allnetworktools.data.sdr.SdrRadio
import com.allnetworktools.data.sdr.SdrRepository
import com.allnetworktools.data.sdr.sdrFailureText
import com.allnetworktools.ui.pages.sdr.DscController
import com.allnetworktools.ui.pages.sdr.SpectrumController
import com.allnetworktools.util.S
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowLooper

/** A radio that does not start says what really failed: no answer over USB, a refusal, or a real range problem. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = FakeApp::class)
class SdrFailureTest {
    private val conn: UsbDeviceConnection get() = Shadow.newInstanceOf(UsbDeviceConnection::class.java)
    private val iface: UsbInterface get() = Shadow.newInstanceOf(UsbInterface::class.java)
    private val ep: UsbEndpoint get() = Shadow.newInstanceOf(UsbEndpoint::class.java)

    /** A HackRF whose answer to each request is [reply]: the length, or -1 as Android gives for any failure. */
    private fun hackRf(reply: (request: Int, data: ByteArray?, length: Int) -> Int) =
        HackRf(conn, iface, ep, null) { _, request, _, _, data, length -> reply(request, data, length) }

    @Test fun aHackRfThatDoesNotAnswerIsNotOutOfRange() {
        val r = hackRf { _, _, _ -> -1 }
        assertNull(r.lastFailure)
        assertFalse(r.setSampleRate(2_000_000, 1_750_000))
        assertEquals(SdrFailure.NoAnswer, r.lastFailure)
    }

    @Test fun aHackRfThatAnswersButFailsHasRefused() {
        // Only the version (15) is answered.
        val r = hackRf { request, _, length -> if (request == 15) length else -1 }
        assertFalse(r.setFrequency(100_000_000L))
        assertEquals(SdrFailure.Refused, r.lastFailure)
        assertFalse(r.setFrequency(7_000_000_000L))
        assertEquals(SdrFailure.OutOfRange, r.lastFailure)
    }

    @Test fun aHackRfGainWithoutAnswerIsAFailureAfterASecondTry() {
        var tries = 0
        val dead = hackRf { request, _, _ -> if (request == 19) tries++; -1 }
        assertFalse(dead.setLnaGain(16))
        assertEquals(2, tries)
        assertEquals(SdrFailure.NoAnswer, dead.lastFailure)
        assertFalse(dead.setVgaGain(20))
        assertFalse(dead.setTxGain(20))
        // One transfer lost on a weak cable: the second try takes.
        var n = 0
        val shaky = hackRf { _, data, length -> if (n++ == 0) -1 else { data!![0] = 1; length } }
        assertTrue(shaky.setLnaGain(16))
        assertNull(shaky.lastFailure)
        // The board answers 0: refused.
        val refusing = hackRf { _, _, length -> length }
        assertFalse(refusing.setVgaGain(20))
        assertEquals(SdrFailure.Refused, refusing.lastFailure)
    }

    private class Bus(var alive: Boolean) : RtlBus {
        override fun controlIn(value: Int, index: Int, length: Int): ByteArray? = if (alive) ByteArray(length) else null
        override fun controlOut(value: Int, index: Int, data: ByteArray): Int = if (alive) data.size else -1
    }

    /** A tuner that never locks. */
    private object Unlocked : RtlTuner {
        override val locked = false
        override val gains = intArrayOf(0, 100, 496)
        override fun init() = 0
        override fun setBandwidth(bwIn: Int) = 3_570_000
        override fun setFreq(freq: Long) = -1
        override fun setGain(gainTenthDb: Int) = 0
    }

    @Test fun anRtlSdrTellsItsFailuresApart() {
        val bus = Bus(alive = true)
        val r = RtlSdr(conn, iface, null, Rtl2832(bus), Unlocked, R82xx.Model.Generic, "R820T")
        assertTrue(r.setSampleRate(2_000_000, 0))
        assertFalse(r.setFrequency(100_000_000L))
        assertEquals("the PLL did not lock", SdrFailure.Refused, r.lastFailure)
        assertFalse(r.setFrequency(5_000_000_000L))
        assertEquals(SdrFailure.OutOfRange, r.lastFailure)
        assertFalse(r.setSampleRate(500_000, 0))
        assertEquals(SdrFailure.OutOfRange, r.lastFailure)
        bus.alive = false
        assertFalse(r.setSampleRate(2_000_000, 0))
        assertEquals(SdrFailure.NoAnswer, r.lastFailure)
    }

    @Test fun anAirspyTellsItsFailuresApart() {
        var alive = true
        // The list of rates (25) is read; every setting fails.
        val r = Airspy(conn, iface, ep, intArrayOf(10_000_000, 2_500_000)) { _, request, _, _, _, length -> if (alive && request == 25) length else -1 }
        assertFalse(r.setSampleRate(20_000_000, 0))
        assertEquals(SdrFailure.OutOfRange, r.lastFailure)
        assertFalse(r.setFrequency(100_000_000L))
        assertEquals(SdrFailure.Refused, r.lastFailure)
        alive = false
        assertFalse(r.setLnaGain(16))
        assertEquals(SdrFailure.NoAnswer, r.lastFailure)
    }

    @Test fun thePlutosAnswerSaysWhy() {
        assertNull(PlutoSdr.failureOf(7))
        assertEquals(SdrFailure.Refused, PlutoSdr.failureOf(-22))
        assertEquals(SdrFailure.NoAnswer, PlutoSdr.failureOf(null))
    }

    @Test fun onlyARealRangeProblemReadsAsOne() {
        val range = S(R.string.sdr_settings_refused)
        assertEquals(range, sdrFailureText(SdrFailure.OutOfRange))
        assertEquals(S(R.string.sdr_no_answer), sdrFailureText(SdrFailure.NoAnswer))
        assertNotEquals(range, sdrFailureText(SdrFailure.Refused))
        assertNotEquals("a failure nobody identified", range, sdrFailureText(null))
    }

    private class Failing(override val lastFailure: SdrFailure?, val setsFail: Boolean = true) : SdrRadio {
        override val caps = SdrCaps("failing", 0, 1, 1)
        @Volatile var closed = false
        override fun setSampleRate(hz: Int, filterHz: Int) = true
        override fun setFrequency(hz: Long) = !setsFail
        override fun setLnaGain(db: Int) = true
        override fun setVgaGain(db: Int) = true
        override fun setAmp(on: Boolean) = true
        override fun setAntennaPower(on: Boolean) = true
        override fun startRx(onSamples: (ByteArray, Int) -> Unit, onError: (String) -> Unit) = onError("refused")
        override fun close() { closed = true }
    }

    private class Repo(val radio: SdrRadio) : SdrRepository(ApplicationProvider.getApplicationContext()) {
        override fun hasPermission(d: SdrDevice) = true
        override fun open(d: SdrDevice): SdrRadio = radio
    }

    private fun until(cond: () -> Boolean): Boolean {
        val end = System.currentTimeMillis() + 4_000
        while (!cond() && System.currentTimeMillis() < end) { ShadowLooper.idleMainLooper(); Thread.sleep(10) }
        return cond()
    }

    private val scope get() = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    @Test fun theToolsShowWhatFailed() {
        val silent = Failing(SdrFailure.NoAnswer)
        val dsc = DscController(Repo(silent), scope)
        dsc.start(SdrDevice("failing", null))
        assertTrue(until { !dsc.starting })
        assertEquals(S(R.string.sdr_no_answer), dsc.error)
        assertTrue(silent.closed)
        // A radio that does not say: never the range message.
        val spectrum = SpectrumController(Repo(Failing(null)), scope)
        spectrum.start(SdrDevice("failing", null))
        assertTrue(until { !spectrum.starting })
        assertEquals(S(R.string.sdr_radio_refused), spectrum.error)
    }

    @Test fun aRadioThatRefusesToReceiveDoesNotLeaveTheToolRunning() {
        val radio = Failing(null, setsFail = false)
        val dsc = DscController(Repo(radio), scope)
        dsc.start(SdrDevice("failing", null))
        assertTrue(until { !dsc.starting && radio.closed })
        assertFalse(dsc.running)
        assertEquals("refused", dsc.error)
    }
}
