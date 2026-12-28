package com.allnetworktools

import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import com.allnetworktools.data.Gamepads
import com.allnetworktools.data.PadFamily
import com.allnetworktools.data.PadModels
import com.allnetworktools.data.PhonePad
import com.allnetworktools.data.sdr.PadButton
import com.allnetworktools.data.sdr.PadState
import com.allnetworktools.data.sdr.SdrDevice
import com.allnetworktools.data.sdr.SdrKind
import com.allnetworktools.model.Network
import com.allnetworktools.model.Tool
import com.allnetworktools.ui.pages.sdr.PadRadio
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

/** The controllers' tool: what the page says, and the presses of a controller connected to the phone. */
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
        Gamepads.forTest = null
        Gamepads.watch(false)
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

    private fun key(code: Int, down: Boolean, source: Int = InputDevice.SOURCE_GAMEPAD, id: Int = 7) =
        KeyEvent(0, 0, if (down) KeyEvent.ACTION_DOWN else KeyEvent.ACTION_UP, code, 0, 0, id, 0, 0, source)

    @Test
    fun pressesShowLive() {
        Gamepads.forTest = listOf(PhonePad(7, "Wireless Controller", "DualShock 4 (PS4)", PadFamily.PlayStation, 60))
        open()
        assertFalse("another page's keys are its own", Gamepads.key(key(KeyEvent.KEYCODE_BUTTON_A, true)))
        compose.onNodeWithText("Touches").performClick(); tick()
        compose.onNodeWithText("DualShock 4 (PS4)").performScrollTo().assertIsDisplayed()
        assertTrue(Gamepads.key(key(KeyEvent.KEYCODE_BUTTON_A, true)))
        assertTrue(Gamepads.key(key(KeyEvent.KEYCODE_BUTTON_L1, true)))
        tick()
        compose.onNodeWithContentDescription("✕  L1").assertExists()
        assertTrue(Gamepads.key(key(KeyEvent.KEYCODE_BUTTON_A, false)))
        tick()
        compose.onNodeWithContentDescription("L1").assertExists()
        // The phone's own back and volume are left to it; the controller's back is one of its buttons.
        assertFalse(Gamepads.key(key(KeyEvent.KEYCODE_BACK, true, InputDevice.SOURCE_KEYBOARD, -1)))
        assertFalse(Gamepads.key(key(KeyEvent.KEYCODE_VOLUME_UP, true, InputDevice.SOURCE_KEYBOARD, 2)))
        assertTrue(Gamepads.key(key(KeyEvent.KEYCODE_BACK, true)))
        compose.onNodeWithText("Alentour").performClick(); tick()
        assertFalse(Gamepads.watching)
        assertFalse(Gamepads.key(key(KeyEvent.KEYCODE_BUTTON_A, true)))
    }

    /** No radio is needed for the buttons, and the page says what each way of listening needs. */
    @Test
    fun withoutARadio() {
        Scenario.sdrDevice.value = null
        val vm = open()
        compose.onNodeWithText("Lancer la réception").assertIsNotEnabled()
        compose.onNodeWithText("Les manettes Xbox demandent un HackRF", substring = true).assertIsDisplayed()
        compose.onNodeWithText("Touches").performClick(); tick()
        compose.onAllNodesWithText("Aucune manette sur le téléphone").onFirst().assertIsDisplayed()
        val pluto = SdrDevice("PlutoSDR", null, SdrKind.Pluto)
        assertFalse(vm.tools.gamepads.canHear(pluto))
        vm.tools.gamepads.radio = PadRadio.Bluetooth
        assertTrue(vm.tools.gamepads.canHear(pluto))
        assertFalse(vm.tools.gamepads.canHear(SdrDevice("RTL-SDR", null, SdrKind.RtlSdr)))
    }

    @Test
    fun bluetoothNamesOnlyWhatIsProven() {
        open { it.tools.gamepads.setForTest(gamepadDemo(System.currentTimeMillis(), PadRadio.Bluetooth)) }
        compose.onNodeWithText("Manette PlayStation").performScrollTo().assertIsDisplayed()
        // The controller's own link is told with it; the other has no name.
        compose.onAllNodesWithText("··:··:··:81:ab:cd").assertCountIs(0)
        compose.onNodeWithText("··:··:··:14:d3:e0").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Chercher avec le téléphone").performScrollTo().assertIsEnabled()
    }

    @Test
    fun sticksTriggersAndCross() {
        val axes = mapOf(MotionEvent.AXIS_X to 0.02f, MotionEvent.AXIS_Y to -1f, MotionEvent.AXIS_Z to 0.5f, MotionEvent.AXIS_HAT_X to -1f, MotionEvent.AXIS_GAS to 0.8f)
        val s = Gamepads.moved(PadState(setOf(PadButton.South)), { axes[it] ?: 0f }, { 0.05f }, left = true, right = true)
        assertEquals(setOf(PadButton.South, PadButton.Left, PadButton.R2), s.buttons)
        assertEquals(0f, s.leftX, 0f); assertEquals(-1f, s.leftY, 0f); assertEquals(0.5f, s.rightX, 0f); assertEquals(0.8f, s.rightTrigger, 0f)
        val rest = Gamepads.moved(s, { 0f }, { 0.05f }, left = true, right = true)
        assertEquals(setOf(PadButton.South), rest.buttons)
        // A cross sent as keys is not let go by the sticks moving.
        assertEquals(setOf(PadButton.Up), Gamepads.moved(PadState(setOf(PadButton.Up)), { 0f }, { 0f }, left = false, right = false).buttons)
    }

    @Test
    fun familiesAndSigns() {
        assertEquals(PadFamily.PlayStation, PadModels.family(0x054C, null)); assertEquals("DualSense (PS5)", PadModels.model(0x054C, 0x0CE6))
        assertEquals(PadFamily.Xbox, PadModels.family(0x045E, "x")); assertEquals("Xbox 360", PadModels.model(0x045E, 0x0719))
        assertEquals(PadFamily.Nintendo, PadModels.family(0, "Pro Controller")); assertEquals(PadFamily.Other, PadModels.family(0x2DC8, "8BitDo"))
        assertNull(PadModels.named("MX Keys")); assertNull(PadModels.named("Xbox")); assertNull(PadModels.named(null))
        assertEquals(PadFamily.PlayStation, PadModels.ofMaker("Sony Interactive Entertainment Inc."))
        val s = PadState(setOf(PadButton.South, PadButton.R2))
        assertEquals(listOf("✕  R2", "A  RT", "B  ZR", "A  R2"), PadFamily.entries.map { it.held(s) })
    }
}

private fun androidx.compose.ui.test.SemanticsNodeInteractionCollection.assertCountIs(n: Int) = assertEquals(n, fetchSemanticsNodes().size)
