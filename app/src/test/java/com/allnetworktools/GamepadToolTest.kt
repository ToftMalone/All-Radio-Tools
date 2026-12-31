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
import com.allnetworktools.data.sdr.AmpHealth
import com.allnetworktools.data.sdr.BtLink
import com.allnetworktools.data.sdr.ManagedRadio
import com.allnetworktools.data.sdr.PadButton
import com.allnetworktools.data.sdr.PadState
import com.allnetworktools.data.sdr.SdrCaps
import com.allnetworktools.data.sdr.SdrDevice
import com.allnetworktools.data.sdr.SdrKind
import com.allnetworktools.data.sdr.SdrRadio
import com.allnetworktools.data.sdr.SdrRepository
import com.allnetworktools.data.sdr.SdrSettings
import com.allnetworktools.data.sdr.XboxRadio
import com.allnetworktools.model.Network
import com.allnetworktools.model.Tool
import com.allnetworktools.ui.pages.sdr.gamepadDemo
import com.allnetworktools.ui.pages.sdr.held
import java.util.Collections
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
        open { it.tools.gamepads.setForTest(com.allnetworktools.ui.pages.sdr.PadDemo(emptyList(), emptyList(), emptyMap(), d.consoles)) }
        compose.onNodeWithText("Console Xbox · canal 40").assertIsDisplayed()
    }

    /**
     * A HackRF in real time, its amplifier dead: an Xbox's controller on channel 157, another one that answers a search at
     * the top of the Bluetooth band, noise elsewhere.
     */
    private class Hopped(private val padHz: Long, wifi: PadAir, bluetooth: Pair<FloatArray, FloatArray>) : SdrRadio {
        override val caps = SdrCaps("HackRF", 1_000_000, 6_000_000_000, 20_000_000)
        val asked: MutableList<Long> = Collections.synchronizedList(ArrayList())
        val rates: MutableList<Int> = Collections.synchronizedList(ArrayList())
        @Volatile var amp = false
        private val moves = java.util.concurrent.ConcurrentLinkedDeque<Pair<Long, Long>>()
        @Volatile private var stream: Thread? = null
        private val rnd = java.util.Random(6)
        private fun bytes(pairs: Int, value: (Int) -> Float) = ByteArray(2 * pairs) { Math.round(value(it)).coerceIn(-128, 127).toByte() }
        private fun noise() = (2.9 * rnd.nextGaussian()).toFloat()
        private val quiet = bytes(1 shl 20) { noise() }
        private val deaf = bytes(1 shl 20) { 0.94f * noise() }
        private val xbox = bytes(PadAir.PERIOD) { noise() + 4.1f * (if (it % 2 == 0) wifi.r else wifi.q)[it / 2] }
        private val blue = bytes(bluetooth.first.size) { 180 * (if (it % 2 == 0) bluetooth.first else bluetooth.second)[it / 2] }

        override fun setSampleRate(hz: Int, filterHz: Int) = true.also { rates += hz }
        override fun setFrequency(hz: Long): Boolean { Thread.sleep(0, 700_000); asked += hz; moves.addLast(System.nanoTime() to hz); return true }
        override fun setLnaGain(db: Int) = true
        override fun setVgaGain(db: Int) = true
        override fun setAmp(on: Boolean) = true.also { amp = on }
        override fun setAntennaPower(on: Boolean) = true
        override fun stopStreaming() { stream?.interrupt(); stream?.join(); stream = null }
        override fun close() = stopStreaming()

        override fun startRx(onSamples: (ByteArray, Int) -> Unit, onError: (String) -> Unit) {
            stream = kotlin.concurrent.thread(isDaemon = true) {
                val b = ByteArray(131_072)
                val start = System.nanoTime()
                var at = 0L
                while (!Thread.currentThread().isInterrupted) {
                    val end = start + (at + b.size / 2) * 50
                    while (System.nanoTime() < end + 500_000 && !Thread.currentThread().isInterrupted) java.util.concurrent.locks.LockSupport.parkNanos(end + 500_000 - System.nanoTime())
                    var n = 0
                    while (n < b.size) {
                        val ns = start + (at + n / 2) * 50
                        while (moves.size > 1 && moves.elementAt(1).first <= ns) moves.pollFirst()
                        val next = moves.elementAtOrNull(1)?.first ?: Long.MAX_VALUE
                        val hz = moves.first().second
                        val from = if (amp) deaf else if (hz == padHz) xbox else if (hz in 2_470_000_000..2_471_000_000) blue else quiet
                        val o = (2 * (at + n / 2) % from.size).toInt()
                        val m = minOf(b.size - n, from.size - o, (2 * ((minOf(next, ns + 1_000_000_000) - ns + 49) / 50)).toInt())
                        System.arraycopy(from, o, b, n, m)
                        n += m
                    }
                    at += b.size / 2
                    onSamples(b, b.size)
                }
            }
        }
    }

    /** Nothing to choose, and nothing to wait for: the radio goes round everything in a moment, finds both controllers and does not lose them. */
    @Test
    fun theRadioFindsThemAndKeepsThem() {
        val pad = 0x7EED8A112233L
        val sony = 0xA05A5C123456L
        val rnd = java.util.Random(8)
        val calls = List(16) { BtAir.Burst(2_500 * it + 100, 59 + rnd.nextInt(20), BtAir.fhs(sony, 0x2508, BtLink.GIAC, 0, 5 + it)) }
        val radio = Hopped(XboxRadio.channelHz(157), PadAir(pad, 0x62455A998877L, 12.0, 20.0), BtAir.air(calls, 20, 59, 40_000, 20.0, 20_000.0, 5.0))
        val repo = object : SdrRepository(app) {
            override fun hasPermission(d: SdrDevice) = true
            override fun open(d: SdrDevice): SdrRadio = ManagedRadio(radio, SdrKind.HackRf).also { SdrSettings.active = it }
        }
        AmpHealth.reset()
        val c = com.allnetworktools.ui.pages.sdr.GamepadController(app, repo, kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default))
        val start = System.currentTimeMillis()
        fun wait(ms: Long, until: () -> Boolean): Long {
            val from = System.currentTimeMillis()
            while (!until() && System.currentTimeMillis() - from < ms) { org.robolectric.shadows.ShadowLooper.idleMainLooper(); Thread.sleep(5) }
            return System.currentTimeMillis() - start
        }
        try {
            c.start(SdrDevice("HackRF One", null))
            val xbox = wait(10_000) { c.xboxPads.isNotEmpty() }
            val both = wait(10_000) { c.btPads.isNotEmpty() }
            println("Xbox controller after $xbox ms, the other after $both ms; amplifier ${if (radio.amp) "on" else "off"}, ${if (AmpHealth.dead) "found dead" else "not found dead"}")
            assertEquals(listOf(pad to 157), c.xboxPads.map { it.address to it.channel })
            assertEquals(listOf(sony), c.btPads.map { it.address })
            assertFalse("a dead amplifier left on", radio.amp)
            // Kept: heard over and over.
            var longest = 0L
            wait(3_000) { longest = maxOf(longest, System.currentTimeMillis() - c.xboxPads.single().lastMs); false }
            println("then $longest ms at most without it; a round ${c.roundMs} ms, ${radio.asked.size} moves in ${System.currentTimeMillis() - start} ms")
            assertTrue("$longest ms without it", longest < 1_500)
            assertEquals("the amplifier's test first, where it is quiet", 2_490_000_000L, radio.asked.first())
            assertEquals((XboxRadio.CHANNELS.map(XboxRadio::channelHz) + 2_470_500_000L).toSet(), radio.asked.drop(1).toSet())
            assertEquals("one rate, so the samples never stop", listOf(20_000_000), radio.rates)
            assertNull(c.error)
        } finally {
            c.stop()
            wait(200) { false }
            val moves = radio.asked.size
            wait(200) { false }
            assertEquals("still moving once stopped", moves, radio.asked.size)
            SdrSettings.active = null
            AmpHealth.reset()
        }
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
