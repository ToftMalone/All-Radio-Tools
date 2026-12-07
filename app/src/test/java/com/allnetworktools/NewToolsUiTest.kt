package com.allnetworktools

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pinch
import androidx.compose.ui.test.doubleClick
import androidx.test.core.app.ApplicationProvider
import com.allnetworktools.data.sdr.HfMode
import com.allnetworktools.data.sdr.HuntEmitter
import com.allnetworktools.data.nfc.TransportCard
import com.allnetworktools.data.nfc.TransportContract
import com.allnetworktools.model.Network
import com.allnetworktools.model.Tool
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
import java.util.concurrent.TimeUnit

/** The new tools driven as a user would: taps on their controls, and what the screen and the tool do then. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "fr-w412dp-h915dp-xxhdpi", application = FakeApp::class)
class NewToolsUiTest {
    @get:Rule
    val compose = createComposeRule()

    private val app get() = ApplicationProvider.getApplicationContext<FakeApp>()

    @After
    fun reset() {
        Scenario.sdrDevice.value = com.allnetworktools.data.sdr.SdrDevice("HackRF One", null)
        Scenario.bleExtras = false
        Scenario.bleLeaks = false
    }

    private fun open(nav: NavState, setup: (MainViewModel) -> Unit = {}): MainViewModel {
        runBlocking { app.settings.setOnboardingDone(true) }
        val vm = MainViewModel(app)
        vm.navigate { nav }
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

    /**
     * A tap: a finger on the control when it is on screen; below the fold, its click action, as TalkBack would do it
     * (scrolling in this test runner runs out of memory with native graphics).
     */
    private fun tap(text: String) {
        val node = compose.onNodeWithText(text)
        if (node.fetchSemanticsNode().boundsInRoot.height > 0) node.performClick()
        else node.performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
        tick()
    }

    /** #8: the mobile map starts a walk with the step counter, and stops it. */
    @Test fun mobileCoverageWalkStartsAndStops() {
        val vm = open(NavState(Network.Cellular, Page.ToolPage(Tool.CellCoverage))) {
            it.tools.cellCoverage.support = com.allnetworktools.ui.pages.wifi.ArSupport(com.google.ar.core.ArCoreApk.Availability.UNSUPPORTED_DEVICE_NOT_CAPABLE, false)
        }
        val c = vm.tools.cellCoverage
        compose.onAllNodesWithText("RSRP", substring = true)[0].assertExists()
        tap("Commencer à marcher")
        assertTrue(c.running)
        assertEquals(com.allnetworktools.ui.pages.wifi.CoverageMode.Steps, c.mode)
        // Steps walked: measurements of the serving cell's RSRP, kept as measured.
        c.moved(0f, 0f); c.moved(1f, 0f); c.moved(2f, 0f)
        assertEquals(3, c.samples.size)
        assertTrue(c.samples.all { it.raw != null && it.raw!! < -60 })
        tap("Terminer")
        assertFalse(c.running)
        compose.onNodeWithText("Nouvelle carte").assertExists()
    }

    /** Settings ▸ Update: the arrow checks for a newer release again, on top of the check made at launch. */
    @Test fun settingsArrowChecksForUpdatesAgain() {
        open(NavState(page = com.allnetworktools.Page.Settings))
        val before = Scenario.updateChecks
        compose.onNodeWithContentDescription("Rechercher une mise à jour").performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
        tick()
        assertEquals(before + 1, Scenario.updateChecks)
        compose.onNodeWithText("Version installée", substring = true).assertExists()
    }

    /** The dock, from the dashboard to the tools: frame by frame, the closing tab's label slides away, never cut to "…". */
    @Test fun dockSwitchCutsNoLabel() {
        val vm = open(NavState(Network.Wifi, Page.Dashboard))
        vm.navigate { it.copy(page = Page.Tools) }
        var seen = 0
        repeat(15) {
            compose.mainClock.advanceTimeBy(16)
            org.robolectric.shadows.ShadowLooper.idleMainLooper(16, TimeUnit.MILLISECONDS)
            compose.onAllNodesWithText("Tableau de bord", useUnmergedTree = true).fetchSemanticsNodes().forEach { node ->
                val layouts = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
                node.config.getOrNull(androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult)?.action?.invoke(layouts)
                layouts.forEach { assertFalse("cut at ${it.size.width} px", it.isLineEllipsized(0)); seen++ }
            }
        }
        assertTrue("the label was there while the tab closed", seen > 0)
    }

    /** GNSS sky ▸ globe: two fingers zoom in, the button brings the whole globe back above you, a double tap zooms too. */
    @Test fun skyGlobeZooms() {
        open(NavState(Network.Gnss, Page.ToolPage(Tool.Sky))) { it.tools.skyView.value = com.allnetworktools.ui.pages.gnss.SkyView.Map }
        val back = compose.onNodeWithContentDescription("Ma position")
        back.assertDoesNotExist()
        val globe = compose.onNode(androidx.compose.ui.test.hasTestTag("globe"))
        val top = globe.fetchSemanticsNode().boundsInRoot.top
        globe.performTouchInput {
            val d = androidx.compose.ui.geometry.Offset(1f, 0f)
            pinch(center - d * 30f, center - d * 220f, center + d * 30f, center + d * 220f, 400)
        }
        tick(5)
        back.assertExists()
        assertEquals("the page did not scroll", top, globe.fetchSemanticsNode().boundsInRoot.top, 0.5f)
        back.performClick()
        tick(10)
        back.assertDoesNotExist()
        globe.performTouchInput { doubleClick(center) }
        tick(10)
        back.assertExists()
    }

    /** #8: a whole walk from the phone's sensors: accelerometer shakes are steps, steps draw the map with the cell's RSRP. */
    @Test fun mobileCoverageWalkFromTheSensors() {
        val sm = app.getSystemService(android.hardware.SensorManager::class.java)
        val shadow = org.robolectric.Shadows.shadowOf(sm)
        shadow.addSensor(org.robolectric.shadows.ShadowSensor.newInstance(android.hardware.Sensor.TYPE_ACCELEROMETER))
        val vm = open(NavState(Network.Cellular, Page.ToolPage(Tool.CellCoverage))) {
            it.tools.cellCoverage.support = com.allnetworktools.ui.pages.wifi.ArSupport(com.google.ar.core.ArCoreApk.Availability.UNSUPPORTED_DEVICE_NOT_CAPABLE, false)
        }
        val c = vm.tools.cellCoverage
        tap("Commencer à marcher")
        tick(5)
        assertTrue("listening to the accelerometer", shadow.listeners.isNotEmpty())
        // Six seconds of walking at 1.8 steps a second: the acceleration swings ±3 m/s² around gravity, 50 times a second.
        for (k in 0 until 300) {
            val t = k / 50.0
            val e = org.robolectric.shadows.ShadowSensorManager.createSensorEvent(3, android.hardware.Sensor.TYPE_ACCELEROMETER)
            e.timestamp = (t * 1e9).toLong()
            e.values[0] = 0f; e.values[1] = 0f; e.values[2] = (9.81 + 3 * Math.sin(2 * Math.PI * 1.8 * t)).toFloat()
            shadow.sendSensorEventToListeners(e)
        }
        tick(5)
        val walked = kotlin.math.hypot(c.x, c.z)
        assertTrue("walked $walked m", walked in 4f..12f)
        assertTrue("${c.samples.size} measurements", c.samples.size >= 8)
        assertTrue(c.samples.all { it.raw != null })
        tap("Terminer")
        assertFalse(c.running)
        // The map of the walk: its area and the cells crossed are shown.
        compose.onNodeWithText("Surface").assertExists()
        compose.onNodeWithText("Mesures").assertExists()
    }

    /** #13: the card's passes and ticket book are shown, and the holder's name is not. */
    @Test fun transportCardShowsContractsNotTheHolder() {
        val today = java.time.LocalDate.now()
        open(NavState(Network.Nfc, Page.ToolPage(Tool.NfcTransport))) {
            it.tools.nfc.setTransportForTest(
                TransportCard(
                    com.allnetworktools.data.nfc.Calypso.NAVIGO, "Navigo", "Île-de-France", true, "123", today.plusYears(1), true, 0,
                    listOf(
                        TransportContract(1, 0, "Navigo Mois", today.minusDays(3), today.plusDays(20), null, 8640, null, null, null, 1),
                        TransportContract(2, 0x200, null, null, today.plusYears(1), null, null, 4, 10, null, null),
                    ),
                    emptyList(),
                ),
            )
        }
        compose.onNodeWithText("2 forfaits valables").assertIsDisplayed()
        compose.onNodeWithText("Navigo Mois").assertIsDisplayed()
        compose.onNodeWithText("Carnet de tickets").assertIsDisplayed()
        compose.onNodeWithText("4 trajets restants sur 10", substring = true).assertIsDisplayed()
        assertTrue(compose.onAllNodesWithText("DUPONT", substring = true).fetchSemanticsNodes().isEmpty())
    }

    /** #17: switching to WSPR keeps the band, and a band chip retunes the tool. */
    @Test fun hfModeAndBandChips() {
        val vm = open(NavState(Network.Sdr, Page.ToolPage(Tool.Hf)))
        val c = vm.tools.hf
        assertEquals("20 m", c.band.name)
        tap("WSPR")
        assertEquals(HfMode.Wspr, c.mode)
        assertEquals(14_095_600L, c.band.dialHz)
        tap("6 m")
        assertEquals(50_293_000L, c.band.dialHz)
        compose.onNodeWithText("WSPR · 6 m").assertIsDisplayed()
    }

    /** #18: a range chip picks the range; a found carrier, tapped, opens Listen on its frequency. */
    @Test fun huntRangeAndListenHandOff() {
        val vm = open(NavState(Network.Sdr, Page.ToolPage(Tool.TxHunt)))
        val c = vm.tools.hunt
        tap("Micros 380–470 MHz")
        assertEquals(380_000_000L, c.range.startHz)
        val now = System.currentTimeMillis()
        compose.runOnIdle { c.setForTest(listOf(HuntEmitter(433_925_000L, -40f, -80f, now, now, 3, false)), 5, running = false, progress = 0f) }
        tick()
        compose.onNodeWithText("433,925 MHz").assertIsDisplayed()
        tap("433,925 MHz")
        assertEquals(433_925_000L, vm.tools.listen.frequencyHz)
        assertEquals(Page.ToolPage(Tool.Listen), vm.nav.value.page)
    }

    /** Broadcast FM's RDS: the station's name shows, another of its frequencies tunes with a tap, and mono can be forced. */
    @Test fun listenRdsAlternativeFrequency() {
        val vm = open(NavState(Network.Sdr, Page.ToolPage(Tool.Listen)))
        val c = vm.tools.listen
        compose.runOnIdle {
            c.setForTest(
                FloatArray(1024) { -90f }, -30f,
                com.allnetworktools.data.sdr.RdsInfo(pi = 0xF212, ps = "ONDES 42", radioText = "Bonjour", pty = 1, afMhz = listOf(95.1, 100.0), ecc = 0xE1, groups = 40, synced = true, okPct = 95f),
                inStereo = true,
            )
        }
        tick()
        compose.onAllNodesWithText("ONDES 42").onFirst().assertIsDisplayed()
        compose.onNodeWithText("Actualités · France · PI F212").assertExists()
        // The frequency listened to is not offered again.
        assertEquals(0, compose.onAllNodesWithText("100,0 MHz").fetchSemanticsNodes().size)
        tap("Forcer le mono")
        assertTrue(c.forceMono)
        tap("95,1 MHz")
        assertEquals(95_100_000L, c.frequencyHz)
        // Another station: what the last one sent is gone.
        assertEquals(null, c.rds)
    }

    /** The emission detector sweeps the bands of the country (no Americas bands in France); a band chip takes one out. */
    @Test fun uplinkBandsChosen() {
        val vm = open(NavState(Network.Sdr, Page.ToolPage(Tool.Uplink)))
        val c = vm.tools.uplink
        assertEquals(6, c.chosen.size)
        compose.onNodeWithText("/ 6 bandes actives").assertIsDisplayed()
        compose.onNodeWithText("GSM / LTE 900").assertIsDisplayed()
        tap("Réglages")
        tap("LTE 700 (B28)")
        assertEquals(5, c.chosen.size)
        tap("Réception")
        compose.onNodeWithText("/ 5 bandes actives").assertIsDisplayed()
        assertEquals(0, compose.onAllNodesWithText("LTE 700 (B28)").fetchSemanticsNodes().size)
    }

    /** Issue #29: the marker's arrows step coarse (1 % of the view), and a long press switches to a tenth of it. */
    @Test fun markerCoarseAndFineSteps() {
        val vm = open(NavState(Network.Sdr, Page.ToolPage(Tool.Spectrum))) {
            it.tools.spectrum.setForTest(FloatArray(1024) { -90f }, 98_000_000L)
            it.tools.spectrum.markerHz = 97_000_000L
        }
        val c = vm.tools.spectrum
        val up = compose.onNodeWithContentDescription("Marqueur vers le haut en fréquence")
        fun click() { up.performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick); tick() }
        // 10 MHz shown: coarse steps of 100 kHz.
        click()
        assertEquals(97_100_000L, c.markerHz)
        up.performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnLongClick)
        tick()
        assertTrue(c.fineMarker)
        click(); click()
        assertEquals(97_120_000L, c.markerHz)
        compose.onNodeWithContentDescription("Marqueur vers le bas en fréquence").performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnLongClick)
        tick()
        assertFalse(c.fineMarker)
        // Back to coarse steps: on the 100 kHz grid.
        click()
        assertEquals(97_200_000L, c.markerHz)
    }

    @Test fun auracastListsTheBroadcast() {
        Scenario.bleExtras = true
        open(NavState(Network.Bluetooth, Page.ToolPage(Tool.Auracast)))
        compose.onNodeWithText("Salle Pleyel").assertIsDisplayed()
        compose.onNodeWithText("français", substring = true).assertIsDisplayed()
    }
}
