package com.allnetworktools

import androidx.test.core.app.ApplicationProvider
import com.allnetworktools.data.sdr.SdrCaps
import com.allnetworktools.data.sdr.SdrDevice
import com.allnetworktools.data.sdr.SdrRadio
import com.allnetworktools.data.sdr.SdrRepository
import com.allnetworktools.ui.pages.sdr.DscController
import com.allnetworktools.ui.pages.sdr.SpectrumController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * A tool stopped while its radio is still opening (Stop pressed during "Starting", or another tool taking over) must not
 * start receiving afterwards: two tools would then share the radio.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = FakeApp::class)
class SdrStartStopTest {
    private class SlowRadio : SdrRadio {
        override val caps = SdrCaps("slow", 0, 1, 1)
        @Volatile var receiving = false
        @Volatile var closed = false
        override fun setSampleRate(hz: Int, filterHz: Int) = true
        override fun setFrequency(hz: Long) = true
        override fun setLnaGain(db: Int) = true
        override fun setVgaGain(db: Int) = true
        override fun setAmp(on: Boolean) = true
        override fun setAntennaPower(on: Boolean) = true
        override fun startRx(onSamples: (ByteArray, Int) -> Unit, onError: (String) -> Unit) { receiving = true }
        override fun close() { receiving = false; closed = true }
    }

    private class SlowRepo(val radio: SlowRadio) : SdrRepository(ApplicationProvider.getApplicationContext()) {
        override fun hasPermission(d: SdrDevice) = true
        override fun open(d: SdrDevice): SdrRadio { Thread.sleep(300); return radio }
    }

    private fun waitWhile(cond: () -> Boolean) {
        val until = System.currentTimeMillis() + 3_000
        while (cond() && System.currentTimeMillis() < until) Thread.sleep(20)
    }

    @Test fun aReceiverStoppedWhileOpeningNeverStarts() {
        val radio = SlowRadio()
        val c = DscController(SlowRepo(radio), CoroutineScope(Dispatchers.Default))
        c.start(SdrDevice("slow", null))
        Thread.sleep(50)
        assertTrue(c.starting)
        c.stop()
        waitWhile { c.starting }
        Thread.sleep(100)
        assertFalse(c.running)
        assertFalse(radio.receiving)
        assertTrue(radio.closed)
    }

    @Test fun theSpectrumStoppedWhileOpeningNeverStarts() {
        val radio = SlowRadio()
        val c = SpectrumController(SlowRepo(radio), CoroutineScope(Dispatchers.Default))
        c.start(SdrDevice("slow", null))
        Thread.sleep(50)
        c.stop()
        waitWhile { c.starting }
        Thread.sleep(100)
        assertFalse(c.running)
        assertFalse(radio.receiving)
        assertTrue(radio.closed)
    }

    @Test fun aReceiverLeftAloneStarts() {
        val radio = SlowRadio()
        val c = DscController(SlowRepo(radio), CoroutineScope(Dispatchers.Default))
        c.start(SdrDevice("slow", null))
        waitWhile { c.starting }
        assertTrue(c.running)
        assertTrue(radio.receiving)
        c.stop()
        waitWhile { !radio.closed }
        assertTrue(radio.closed)
    }

    /** A radio slow to close, which remembers its rate; the repository refuses to open while one is still open. */
    private class Rates {
        val opened = java.util.concurrent.atomic.AtomicInteger(0)
        @Volatile var openNow = false
        @Volatile var clash = false
        val rates = java.util.Collections.synchronizedList(ArrayList<Int>())
    }
    private class SlowCloseRadio(val r: Rates) : SdrRadio {
        override val caps = SdrCaps("slowclose", 0, 1, 1)
        override fun setSampleRate(hz: Int, filterHz: Int) = true.also { r.rates += hz }
        override fun setFrequency(hz: Long) = true
        override fun setLnaGain(db: Int) = true
        override fun setVgaGain(db: Int) = true
        override fun setAmp(on: Boolean) = true
        override fun setAntennaPower(on: Boolean) = true
        override fun startRx(onSamples: (ByteArray, Int) -> Unit, onError: (String) -> Unit) {}
        override fun close() { Thread.sleep(300); r.openNow = false }
    }
    private class SlowCloseRepo(val r: Rates) : SdrRepository(ApplicationProvider.getApplicationContext()) {
        override fun hasPermission(d: SdrDevice) = true
        override fun open(d: SdrDevice): SdrRadio { if (r.openNow) r.clash = true; r.openNow = true; r.opened.incrementAndGet(); return SlowCloseRadio(r) }
    }

    @Test fun aWidthChangedWhileReceivingStartsAgainAtTheNewRate() {
        val r = Rates()
        val c = SpectrumController(SlowCloseRepo(r), CoroutineScope(Dispatchers.Default))
        val dev = SdrDevice("slowclose", null)
        c.spanMhz = 10
        c.start(dev)
        waitWhile { !c.running }
        assertTrue(c.running)
        // issue 32: a new width while receiving restarts by itself, after the radio is really closed
        c.restartWith(dev) { c.spanMhz = 5 }
        waitWhile { c.starting || !c.running }
        Thread.sleep(100)
        assertTrue(c.running)
        assertFalse("opened again before the close was over", r.clash)
        assertTrue(r.opened.get() == 2)
        assertTrue(r.rates.last() == 5_000_000)
        c.stop()
    }

    @Test fun aSettingChangedWhileStoppedDoesNotStart() {
        val r = Rates()
        val c = DscController(SlowCloseRepo(r), CoroutineScope(Dispatchers.Default))
        var changed = false
        c.restartWith(SdrDevice("slowclose", null)) { changed = true }
        Thread.sleep(100)
        assertTrue(changed)
        assertFalse(c.running || c.starting)
        assertTrue(r.opened.get() == 0)
    }

    /** DJI alone: the picture of an FPV drone being watched ends, and nothing of FPV's is listened to. */
    @Test fun djiAloneLeavesFpvAlone() {
        val c = com.allnetworktools.ui.pages.sdr.FpvController(com.allnetworktools.data.sdr.SdrRepository(ApplicationProvider.getApplicationContext()), kotlinx.coroutines.MainScope())
        c.setForTest(running = true, watching = com.allnetworktools.data.sdr.FpvChannels.byName("F4"))
        c.show(com.allnetworktools.ui.pages.sdr.DroneFilter.Dji)
        org.junit.Assert.assertNull(c.watching)
    }
}
