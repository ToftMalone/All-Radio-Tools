package com.allnetworktools

import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ApplicationProvider
import com.allnetworktools.data.sdr.ListenMode
import com.allnetworktools.model.Network
import com.allnetworktools.model.Tool
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The Listen tool's reception page: what stays on screen, on any phone, and the frequency typed in its window. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "fr-w412dp-h915dp-xxhdpi", application = FakeApp::class)
class ListenPageUiTest {
    @get:Rule
    val compose = createComposeRule()

    private val app get() = ApplicationProvider.getApplicationContext<FakeApp>()

    @After
    fun reset() {
        Scenario.sdrDevice.value = com.allnetworktools.data.sdr.SdrDevice("HackRF One", null)
    }

    private fun open(setup: (MainViewModel) -> Unit = {}): MainViewModel {
        runBlocking { app.settings.setOnboardingDone(true) }
        val vm = MainViewModel(app)
        vm.navigate { NavState(Network.Sdr, Page.ToolPage(Tool.Listen)) }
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

    private fun receiving(vm: MainViewModel) = vm.tools.listen.setForTest(FloatArray(1024) { -90f }, -30f)

    private fun everythingNeededShows() {
        compose.onNodeWithText("100,0000 MHz").assertIsDisplayed().assertHasClickAction()
        compose.onNodeWithText("WFM · Mono · -30 dB").assertIsDisplayed()
        compose.onNodeWithContentDescription("Arrêter").assertIsDisplayed().assertHasClickAction()
        // The settings start on screen too.
        compose.onAllNodesWithText("Réglages").onFirst().assertIsDisplayed()
    }

    @Test @Config(qualifiers = "fr-w360dp-h640dp-xhdpi")
    fun smallPhone() { open(::receiving); everythingNeededShows() }

    @Test @Config(qualifiers = "fr-w640dp-h360dp-land-xhdpi")
    fun landscape() { open(::receiving); everythingNeededShows() }

    /** Typed in a window: the radio goes there only once it is confirmed. */
    /** The window alone, at the default size: at the size of the other tests, no dialog with a text field ever settles in Robolectric. */
    @Test @Config(qualifiers = "fr-w320dp-h470dp-mdpi")
    fun frequencyTypedInAWindow() {
        val c = MainViewModel(app).tools.listen
        var closed = false
        compose.setContent {
            com.allnetworktools.ui.theme.AntTheme(com.allnetworktools.data.AppSettings()) { com.allnetworktools.ui.pages.sdr.FrequencyDialog(c) { closed = true } }
        }
        compose.onNode(hasSetTextAction()).performTextReplacement("rien")
        compose.onNodeWithText("Accorder").assertIsNotEnabled()
        compose.onNode(hasSetTextAction()).performTextReplacement("145,5")
        assertEquals(100_000_000L, c.frequencyHz)
        compose.onNodeWithText("Accorder").performClick()
        compose.waitForIdle()
        assertEquals(145_500_000L, c.frequencyHz)
        assertTrue(closed)
    }

    @Test fun stopStaysInReach() {
        val vm = open(::receiving)
        compose.onNodeWithContentDescription("Arrêter").performClick()
        tick()
        assertFalse(vm.tools.listen.running)
        compose.onNodeWithContentDescription("Démarrer l'écoute").assertIsDisplayed()
    }

    /** A digital call and the Morse show on the spectrum, where they are not scrolled away. */
    @Test fun callAndMorseShowOnTheSpectrum() {
        val vm = open { it.tools.listen.chooseMode(ListenMode.Dv); receiving(it); it.tools.listen.dvCall = "DMR · TG 208 ← 2080123 · TS1" to false }
        compose.onAllNodesWithText("DMR · TG 208 ← 2080123 · TS1").onFirst().assertIsDisplayed()
        compose.runOnIdle {
            vm.tools.listen.chooseMode(ListenMode.Cw)
            vm.tools.listen.setForTest(FloatArray(1024) { -90f }, -41f, morse = "CQ CQ DE F4XYZ", morseWpm = 18.0)
        }
        tick()
        compose.onNodeWithText("CQ CQ DE F4XYZ").assertIsDisplayed()
    }

    /** Recording from the button to the finished file, its time on the spectrum meanwhile. */
    @Test @Config(qualifiers = "fr-w412dp-h1800dp-xhdpi")
    fun recordAndStop() {
        val dir = java.nio.file.Files.createTempDirectory("rec").toFile()
        val vm = open { it.tools.listen.recorder = com.allnetworktools.data.sdr.SoundRecorder(FolderRecordings(dir)); receiving(it) }
        val r = vm.tools.listen.recorder
        compose.onNodeWithText("Enregistrer le son").performClick()
        assertTrue(r.active)
        repeat(3) { r.write(FloatArray(100_000) { 0.1f }, 50_000) }
        settle { r.seconds == 3 }
        compose.onNodeWithText("0:03").assertIsDisplayed()
        compose.onNodeWithText("Arrêter l'enregistrement · 0:03").performClick()
        settle { !r.active }
        compose.onNodeWithContentDescription("Partager l'enregistrement").assertIsDisplayed().assertHasClickAction()
        assertTrue(r.last!!.name.startsWith("100.0000MHz_WFM_"))
        assertEquals(1, dir.list()!!.size)
    }

    private fun settle(what: () -> Boolean) {
        val end = System.currentTimeMillis() + 5_000
        while (!what() && System.currentTimeMillis() < end) Thread.sleep(10)
        assertTrue(what())
        tick()
    }
}
