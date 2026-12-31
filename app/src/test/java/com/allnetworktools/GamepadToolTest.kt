package com.allnetworktools

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import com.allnetworktools.data.PadFamily
import com.allnetworktools.data.sdr.PadButton
import com.allnetworktools.data.sdr.PadState
import com.allnetworktools.data.sdr.SdrDevice
import com.allnetworktools.data.sdr.SdrKind
import com.allnetworktools.model.Network
import com.allnetworktools.model.Tool
import com.allnetworktools.ui.pages.sdr.gamepadDemo
import com.allnetworktools.ui.pages.sdr.held
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The controllers' tool: what the page says, and how the radio goes round what it listens to. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "fr-w412dp-h915dp-xxhdpi", application = FakeApp::class)
class GamepadToolTest {
    @get:Rule
    val compose = createComposeRule()

    private val app get() = ApplicationProvider.getApplicationContext<FakeApp>()

    @After
    fun reset() {
        Scenario.sdrDevice.value = SdrDevice("HackRF One", null)
    }

    private fun open(setup: (MainViewModel) -> Unit = {}): MainViewModel {
        runBlocking { app.settings.setOnboardingDone(true) }
        val vm = MainViewModel(app)
        vm.navigate { NavState(Network.Sdr, Page.ToolPage(Tool.Gamepads)) }
        setup(vm)
        compose.mainClock.autoAdvance = false
        compose.setContent { com.allnetworktools.ui.AntApp(vm) }
        tick(20)
        return vm
    }

    private fun tick(n: Int = 10) = repeat(n) {
        compose.mainClock.advanceTimeBy(100)
        org.robolectric.shadows.ShadowLooper.idleMainLooper(100, TimeUnit.MILLISECONDS)
    }

    /** Only the radio counts: without one nothing starts, and the page says what is needed. */
    @Test
    fun withoutARadio() {
        Scenario.sdrDevice.value = null
        val vm = open()
        compose.onAllNodesWithText("Chercher avec le téléphone").assertCountIs(0)
        assertTrue(Tool.Gamepads.needsSdrRadio)
        assertFalse(vm.tools.gamepads.canHear(null))
        assertTrue(vm.tools.gamepads.canHear(SdrDevice("PlutoSDR", null, SdrKind.Pluto)))
        assertTrue(vm.tools.gamepads.canHear(SdrDevice("HackRF One", null)))
        assertFalse(vm.tools.gamepads.canHear(SdrDevice("RTL-SDR", null, SdrKind.RtlSdr)))
    }

    /** One list, whatever each controller was heard on, and only what is proven gets a name. */
    @Test
    fun everyControllerOnItsLine() {
        open { it.tools.gamepads.setForTest(gamepadDemo(System.currentTimeMillis())) }
        compose.onAllNodesWithText("Manette Xbox").assertCountIs(2)
        compose.onNodeWithText("Manette PlayStation").performScrollTo().assertIsDisplayed()
        compose.onAllNodesWithText("Chiffrée : ses touches ne sont pas lisibles").assertCountIs(2)
        // Reports in the clear: the buttons are on the line, and a tap on it draws the whole controller.
        compose.onNodeWithContentDescription("A  ↑").assertExists()
        compose.onNodeWithText("LS +0,60", substring = true).assertDoesNotExist()
        compose.onNodeWithContentDescription("A  ↑").performScrollTo().performClick(); tick()
        compose.onNodeWithText("+0,60", substring = true).assertExists()
        // Controllers only: neither the consoles nor what else is on Bluetooth.
        compose.onAllNodesWithText("liaisons", substring = true).assertCountIs(0)
        compose.onAllNodesWithText("Console Xbox", substring = true).assertCountIs(0)
    }

    /** No controller yet, but its console: said, so that one knows the radio hears. */
    @Test
    fun aConsoleAloneIsSaid() {
        val d = gamepadDemo(System.currentTimeMillis())
        open { it.tools.gamepads.setForTest(com.allnetworktools.ui.pages.sdr.PadDemo(d.radio, emptyList(), emptyList(), emptyMap(), d.consoles)) }
        compose.onNodeWithText("Console Xbox · canal 40").assertIsDisplayed()
    }

    /** Nothing to choose: the radio goes round the twelve Xbox channels, then Bluetooth at its own rate, and again. */
    @Test
    fun theRadioListensToBothInTurn() {
        val sets = java.util.Collections.synchronizedList(ArrayList<Pair<Int, Long>>())
        val clash = java.util.concurrent.atomic.AtomicBoolean()
        val radio = object : com.allnetworktools.data.sdr.SdrRadio {
            override val caps = com.allnetworktools.data.sdr.SdrCaps("fake", 0, 1, 1)
            @Volatile var rate = 0
            @Volatile var stream: Thread? = null
            override fun setSampleRate(hz: Int, filterHz: Int): Boolean { if (stream != null) clash.set(true); rate = hz; return true }
            override fun setFrequency(hz: Long) = true.also { sets += rate to hz }
            override fun setLnaGain(db: Int) = true
            override fun setVgaGain(db: Int) = true
            override fun setAmp(on: Boolean) = true
            override fun setAntennaPower(on: Boolean) = true
            override fun startRx(onSamples: (ByteArray, Int) -> Unit, onError: (String) -> Unit) {
                val b = ByteArray(16_384)
                stream = kotlin.concurrent.thread(isDaemon = true) { val me = Thread.currentThread(); while (!me.isInterrupted) { onSamples(b, b.size); try { Thread.sleep(5) } catch (_: InterruptedException) { break } } }
            }
            override fun stopStreaming() { stream?.interrupt(); stream?.join(); stream = null }
            override fun close() = stopStreaming()
        }
        val repo = object : com.allnetworktools.data.sdr.SdrRepository(app) {
            override fun hasPermission(d: SdrDevice) = true
            override fun open(d: SdrDevice) = radio
        }
        val c = com.allnetworktools.ui.pages.sdr.GamepadController(app, repo, kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default))
        c.start(SdrDevice("HackRF One", null))
        val until = System.currentTimeMillis() + 25_000
        fun turns() = synchronized(sets) { sets.toList() }.let { l -> l.indexOfFirst { it.first == 10_000_000 }.let { b -> b > 0 && b < l.size - 1 } }
        while (!turns() && System.currentTimeMillis() < until) Thread.sleep(50)
        c.stop()
        val l = synchronized(sets) { sets.toList() }
        val b = l.indexOfFirst { it.first == 10_000_000 }
        assertEquals("$l", com.allnetworktools.data.sdr.XboxRadio.CHANNELS.map { 20_000_000 to com.allnetworktools.data.sdr.XboxRadio.channelHz(it) }, l.take(b))
        assertTrue(l[b].second in 2_470_000_000L..2_480_000_000L)
        assertEquals(20_000_000, l[b + 1].first)
        assertFalse("a rate changed while samples flowed", clash.get())
        assertNull(c.error)
    }

    @Test
    fun familiesAndSigns() {
        assertEquals(PadFamily.PlayStation, PadFamily.ofMaker("Sony Interactive Entertainment Inc."))
        assertEquals(PadFamily.Nintendo, PadFamily.ofMaker("Nintendo Co.,Ltd")); assertEquals(PadFamily.Xbox, PadFamily.ofMaker("Microsoft Corporation"))
        assertEquals(PadFamily.Other, PadFamily.ofMaker(null))
        val s = PadState(setOf(PadButton.South, PadButton.R2))
        assertEquals(listOf("✕  R2", "A  RT", "B  ZR", "A  R2"), PadFamily.entries.map { it.held(s) })
    }
}

private fun androidx.compose.ui.test.SemanticsNodeInteractionCollection.assertCountIs(n: Int) = assertEquals(n, fetchSemanticsNodes().size)
