package com.allnetworktools

import android.media.AudioManager
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import com.allnetworktools.model.Network
import com.allnetworktools.model.Tool
import com.allnetworktools.util.S
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The muted sound is said on a small phone's Listen page, and one tap brings it back without tuning anything. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "fr-w360dp-h640dp-xhdpi", application = FakeApp::class)
class SoundMutedUiTest {
    @get:Rule
    val compose = createComposeRule()

    private fun tick(n: Int = 10) = repeat(n) {
        compose.mainClock.advanceTimeBy(100)
        org.robolectric.shadows.ShadowLooper.idleMainLooper(100, TimeUnit.MILLISECONDS)
    }

    @Test fun mutedOnTheListenPage() {
        val app = ApplicationProvider.getApplicationContext<FakeApp>()
        runBlocking { app.settings.setOnboardingDone(true) }
        val am = shadowOf(app.getSystemService(AudioManager::class.java))
        val vm = MainViewModel(app)
        vm.navigate { NavState(Network.Sdr, Page.ToolPage(Tool.Listen)) }
        val c = vm.tools.listen
        c.setForTest(FloatArray(1024) { -90f }, -30f)
        am.setNextFocusRequestResponse(AudioManager.AUDIOFOCUS_REQUEST_FAILED)
        val voice = c.sound.open()
        compose.mainClock.autoAdvance = false
        compose.setContent { com.allnetworktools.ui.AntApp(vm) }
        tick(20)
        compose.onNodeWithText(S(R.string.sound_muted_refused)).assertIsDisplayed().assertHasClickAction()
        compose.onNodeWithText("100,0000 MHz").assertIsDisplayed()
        compose.onNodeWithContentDescription("Arrêter").assertIsDisplayed()
        am.setNextFocusRequestResponse(AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
        compose.onNodeWithText(S(R.string.sound_turn_on)).performClick()
        tick()
        assertNull(c.sound.muted)
        assertEquals(0, compose.onAllNodesWithText(S(R.string.sound_turn_on)).fetchSemanticsNodes().size)
        assertEquals("the tap tuned nothing", 100_000_000L, c.frequencyHz)
        voice.close()
    }
}
