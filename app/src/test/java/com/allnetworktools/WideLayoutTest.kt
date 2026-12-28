package com.allnetworktools

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.compose.ui.unit.dp
import com.allnetworktools.data.ThemeMode
import com.allnetworktools.model.Network
import com.allnetworktools.model.Tool
import com.allnetworktools.ui.AntApp
import com.allnetworktools.ui.components.isWide
import com.allnetworktools.ui.components.leftPane
import com.allnetworktools.ui.home.shortcutsIn
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** A tablet or a phone on its side: the commands on the left, the map on the right, both on screen at once. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "fr-w1280dp-h800dp-land-mdpi", application = FakeApp::class)
class WideLayoutTest {
    @get:Rule val compose = createComposeRule()
    private val app get() = RuntimeEnvironment.getApplication() as FakeApp

    private fun settle() = repeat(12) {
        compose.mainClock.advanceTimeBy(100)
        org.robolectric.shadows.ShadowLooper.idleMainLooper(100, java.util.concurrent.TimeUnit.MILLISECONDS)
    }

    private fun open(nav: NavState): MainViewModel {
        runBlocking { app.settings.setTheme(ThemeMode.Light); app.settings.setOnboardingDone(true) }
        val vm = MainViewModel(app)
        vm.navigate { nav }
        compose.mainClock.autoAdvance = false
        compose.setContent { AntApp(vm) }
        settle(); settle()
        return vm
    }

    private val adsb = NavState(Network.Sdr, Page.ToolPage(Tool.Adsb))

    @Test fun whichWindowsAreWide() {
        assertTrue("tablet on its side", isWide(1280, 800))
        assertTrue("phone on its side", isWide(915, 412))
        assertTrue("unfolded phone", isWide(840, 880))
        assertFalse("tablet upright", isWide(800, 1280))
        assertFalse("phone upright", isWide(412, 915))
        assertFalse("half of a split screen", isWide(400, 380))
    }

    @Test fun thePanesShareThePage() {
        assertEquals(400.dp, leftPane(1248.dp, even = false))
        assertEquals(616.dp, leftPane(1248.dp, even = true))
        assertTrue(leftPane(608.dp, even = false) < 260.dp)
    }

    @Test fun aLowCardHoldsFewerShortcuts() {
        assertEquals(3, shortcutsIn(330f))
        assertEquals(1, shortcutsIn(160f))
        assertEquals(0, shortcutsIn(120f))
    }

    /** The map was a square as wide as the tablet: it ran off the screen and kept the finger, so Stop was lost. */
    private fun theButtonStaysBesideTheMap() {
        open(adsb)
        val start = compose.onNodeWithText("Lancer la réception")
        start.assertIsDisplayed()
        // The map is there without a tab, wholly on screen and to the right of the button.
        val zoom = compose.onNodeWithContentDescription("Ajouter", useUnmergedTree = true)
        assertTrue(zoom.getUnclippedBoundsInRoot().left > start.getUnclippedBoundsInRoot().right)
        val credit = compose.onNodeWithText("OpenStreetMap", substring = true)
        credit.assertIsDisplayed()
        assertTrue(credit.getUnclippedBoundsInRoot().bottom <= compose.onRoot().getUnclippedBoundsInRoot().bottom)
        // Dragging the map moves the map, never the button.
        val before = start.getUnclippedBoundsInRoot()
        compose.onRoot().performTouchInput { swipe(Offset(width * 0.7f, height * 0.8f), Offset(width * 0.7f, height * 0.3f), 200) }
        settle()
        assertEquals(before, start.getUnclippedBoundsInRoot())
    }

    @Test fun adsbOnATablet() = theButtonStaysBesideTheMap()
    @Test @Config(qualifiers = "fr-w915dp-h412dp-land-mdpi") fun adsbOnAPhoneOnItsSide() = theButtonStaysBesideTheMap()

    @Test @Config(qualifiers = "fr-w800dp-h1280dp-port-mdpi") fun uprightKeepsTheMapTab() {
        open(adsb)
        compose.onNodeWithText("Carte").assertIsDisplayed()
    }

    @Test fun aShortcutOpensItsTool() {
        val vm = open(NavState())
        compose.onNodeWithText("ADS-B").performClick()
        settle()
        assertEquals(NavState(Network.Sdr, Page.ToolPage(Tool.Adsb)), vm.nav.value)
    }

    @Test fun theStandingDockChangesPage() {
        val vm = open(NavState(Network.Wifi, Page.Dashboard))
        val tools = compose.onNodeWithContentDescription("Outils")
        assertTrue("on the left edge", tools.getUnclippedBoundsInRoot().right < 100.dp)
        tools.performClick()
        settle()
        assertEquals(Page.Tools, vm.nav.value.page)
    }

    /** A chart starts as one line 1500 points wide: its shape once asked for a width Compose cannot hold. */
    @Test fun aWeatherFaxStartsWithOneLine() {
        val vm = open(NavState(Network.Sdr, Page.ToolPage(Tool.Wefax)))
        val w = com.allnetworktools.data.sdr.WefaxDecoder.WIDTH
        val line = com.allnetworktools.data.sdr.WefaxPicture(1, 0, w, 0, ByteArray(w), 1, false)
        vm.tools.wefax.setForTest(listOfNotNull(com.allnetworktools.ui.pages.sdr.wefaxChart(line)), receiving = true)
        settle()
        compose.onNodeWithText("Arrêter").assertIsDisplayed()
    }

    @Test @Config(qualifiers = "fr-w780dp-h360dp-land-xhdpi") fun aBlockedPageShowsItsButtonOnALowScreen() {
        Scenario.gnssDenied = true
        try {
            open(NavState(Network.Gnss, Page.Dashboard))
            compose.onNodeWithText("Autoriser").assertIsDisplayed()
        } finally { Scenario.gnssDenied = false }
    }
}
