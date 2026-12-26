package com.allnetworktools

import androidx.test.core.app.ApplicationProvider
import com.allnetworktools.data.sdr.ListenMode
import com.allnetworktools.data.sdr.ListenReceiver
import com.allnetworktools.data.sdr.OffCentre
import com.allnetworktools.data.sdr.SdrCaps
import com.allnetworktools.data.sdr.SdrDevice
import com.allnetworktools.data.sdr.SdrRadio
import com.allnetworktools.data.sdr.SdrRepository
import com.allnetworktools.ui.pages.sdr.ListenController
import com.allnetworktools.ui.pages.sdr.SpectrumController
import com.allnetworktools.ui.pages.sdr.soundTurn
import java.util.Collections
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper

/** Where the analyser and Listen really tune the radio when their sound is on, and the analyser's sound loop. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = FakeApp::class)
class SoundTuningTest {
    private class Radio : SdrRadio {
        override val caps = SdrCaps("fake", 0, 1, 1)
        val tuned: MutableList<Long> = Collections.synchronizedList(ArrayList())
        override fun setSampleRate(hz: Int, filterHz: Int) = true
        override fun setFrequency(hz: Long) = true.also { tuned += hz }
        override fun setLnaGain(db: Int) = true
        override fun setVgaGain(db: Int) = true
        override fun setAmp(on: Boolean) = true
        override fun setAntennaPower(on: Boolean) = true
        @Volatile var samples: ((ByteArray, Int) -> Unit)? = null
        override fun startRx(onSamples: (ByteArray, Int) -> Unit, onError: (String) -> Unit) { samples = onSamples }
        override fun close() {}
    }

    private class Repo(val radio: Radio) : SdrRepository(ApplicationProvider.getApplicationContext()) {
        override fun hasPermission(d: SdrDevice) = true
        override fun open(d: SdrDevice): SdrRadio = radio
    }

    private val scope get() = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private fun idle(ms: Long = 200) {
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) { ShadowLooper.idleMainLooper(10, TimeUnit.MILLISECONDS); Thread.sleep(10) }
    }

    private fun until(cond: () -> Boolean): Boolean {
        val end = System.currentTimeMillis() + 4_000
        while (!cond() && System.currentTimeMillis() < end) { ShadowLooper.idleMainLooper(10, TimeUnit.MILLISECONDS); Thread.sleep(10) }
        return cond()
    }

    @Test fun theAnalysersSoundMovesTheRadioAndNotTheView() {
        val radio = Radio()
        val c = SpectrumController(Repo(radio), scope)
        c.centerMhz = "145.500"
        c.spanMhz = 2
        c.start(SdrDevice("fake", null))
        assertTrue(until { c.running && !c.starting })
        val middle = 145_500_000L
        // No sound: the radio is on the middle, a marker there or not.
        c.markerHz = middle
        idle(500)
        assertEquals(listOf(middle), radio.tuned.toList())
        c.setDemod(true, middle)
        assertTrue(until { c.aside })
        assertEquals(listOf(middle, middle - 125_000), radio.tuned.toList())
        assertEquals(middle, c.tunedHz)
        assertEquals(middle, c.markerHz)
        // A marker dragged across a tenth of the view and back: nothing is retuned.
        for (k in 0..40) c.markerHz = middle + 5_000L * (20 - kotlin.math.abs(k - 20))
        idle(600)
        assertEquals(2, radio.tuned.size)
        // Another centre: the sound's marker is there, the radio beside it.
        c.markerHz = middle + 300_000
        c.retune(middle + 300_000)
        assertTrue(until { c.tunedHz == middle + 300_000 })
        assertEquals(middle + 300_000 - 125_000, radio.tuned.last())
        // Without sound, back on the middle.
        c.setDemod(false, middle)
        assertTrue(until { !c.aside })
        assertEquals(middle + 300_000, radio.tuned.last())
        assertEquals(middle + 300_000, c.tunedHz)
        c.stop()
    }

    /** The sound turned off while the analyser goes on: no more samples come to its thread, which gives the focus back. */
    @Test fun turningTheSoundOffGivesTheFocusBack() {
        val radio = Radio()
        val c = SpectrumController(Repo(radio), scope)
        c.centerMhz = "145.500"
        c.spanMhz = 2
        c.setDemod(true, 145_500_000L)
        c.start(SdrDevice("fake", null))
        assertTrue(until { c.running && !c.starting })
        val phone = org.robolectric.Shadows.shadowOf(ApplicationProvider.getApplicationContext<FakeApp>().getSystemService(android.media.AudioManager::class.java))
        val block = ByteArray(65536)
        assertTrue("asked", until { radio.samples!!(block, block.size); phone.lastAudioFocusRequest != null })
        assertEquals(null, phone.lastAbandonedAudioFocusRequest)
        c.setDemod(false, 145_500_000L)
        assertTrue("given back", until { phone.lastAbandonedAudioFocusRequest != null })
        assertTrue(c.running)
        c.stop()
    }

    @Test fun startedWithTheSoundOn() {
        val radio = Radio()
        val c = SpectrumController(Repo(radio), scope)
        c.centerMhz = "145.500"
        c.spanMhz = 2
        c.setDemod(true, 145_500_000L)
        c.start(SdrDevice("fake", null))
        assertTrue(until { c.running && !c.starting })
        assertEquals(listOf(145_375_000L), radio.tuned.toList())
        assertEquals(145_500_000L, c.tunedHz)
        c.stop()
    }

    private fun listen() = ListenController(SdrRepository(ApplicationProvider.getApplicationContext()), scope)

    private fun clear(c: ListenController) = OffCentre.clear(c.mode, c.frequencyHz - c.centerHz, ListenReceiver.SAMPLE_RATE)

    /** Started on 121.500 MHz, the radio is on 121.250: typing that frequency must not put the channel on its residue. */
    @Test fun listenCrossesTheMiddleOfItsWindow() {
        val c = listen()
        c.chooseMode(ListenMode.Am)
        c.tune(121_500_000L)
        c.markRunningForTest()
        assertEquals(121_250_000L, c.centerHz)
        c.tune(121_250_000L)
        assertEquals(121_250_000L, c.frequencyHz)
        assertEquals("under the radio, with room to go on down", 121_500_000L, c.centerHz)
        assertTrue(clear(c))
        // Step by step across the middle both ways: always clear, and the radio is moved now and then only.
        var moves = 0
        var centre = c.centerHz
        for (k in 1..80) { c.step(if (k <= 40) 1 else -1); assertTrue("$k", clear(c)); if (c.centerHz != centre) { moves++; centre = c.centerHz } }
        assertTrue("$moves", moves <= 4)
    }

    @Test fun aDragAcrossTheMiddleMovesTheRadioOnlyAtItsEnd() {
        val c = listen()
        c.chooseMode(ListenMode.Nfm)
        c.tune(145_500_000L)
        c.markRunningForTest()
        val centre = c.centerHz
        c.startDrag()
        c.dragFraction(0.55f, 0)
        c.dragFraction(0.5f, 10)
        assertEquals(centre, c.centerHz)
        assertFalse(clear(c))
        val hz = c.frequencyHz
        c.endDrag()
        assertTrue(clear(c))
        assertEquals("the frequency stays", hz, c.frequencyHz)
    }

    @Test fun aWiderModeNeedsMoreRoom() {
        val c = listen()
        c.chooseMode(ListenMode.Nfm)
        c.tune(100_000_000L)
        c.markRunningForTest()
        c.tune(99_800_000L)
        assertTrue(clear(c))
        assertEquals(99_750_000L, c.centerHz)
        c.chooseMode(ListenMode.Wfm)
        assertTrue(clear(c))
        assertEquals(99_800_000L, c.frequencyHz)
        assertEquals(99_550_000L, c.centerHz)
    }

    @Test fun aDecoderThatFailsLosesNeitherTheLoopNorItsBuffers() {
        val free = ArrayBlockingQueue<ByteArray>(4)
        val full = ArrayBlockingQueue<ByteArray>(4)
        repeat(4) { free.add(ByteArray(1)) }
        var heard = 0
        for (k in 0..100) {
            full.offer(free.poll()!!)
            soundTurn(full, { free.offer(it) }) { if (k < 100) error("crafted") else heard++ }
            assertEquals(4, free.size)
        }
        assertEquals(1, heard)
        // Nothing to hear: a turn just ends.
        soundTurn(full, { free.offer(it) }) { heard++ }
        assertEquals(1, heard)
    }
}
