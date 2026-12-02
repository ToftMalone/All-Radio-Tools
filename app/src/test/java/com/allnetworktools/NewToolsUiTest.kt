package com.allnetworktools

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.performSemanticsAction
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

    /** #25: the Wi-Fi report shows only Wi-Fi; turning a part off takes it out. */
    @Test fun wifiReportIsWifiOnly() {
        open(NavState(Network.Wifi, Page.ToolPage(Tool.Report)))
        compose.onAllNodesWithText("Rapport de diagnostic Wi-Fi")[0].assertExists()
        compose.onNodeWithText("Synthèse").assertExists()
        compose.onAllNodesWithText("Point d'accès")[0].assertExists()
        listOf("Opérateur", "RSRP", "Cellule de service", "Cartes SIM").forEach { assertTrue("$it shown", compose.onAllNodesWithText(it, substring = true).fetchSemanticsNodes().isEmpty()) }
        tap("Connexion, point d'accès et adressage")
        assertTrue(compose.onAllNodesWithText("Point d'accès").fetchSemanticsNodes().isEmpty())
        compose.onNodeWithText("Enregistrer").assertExists()
    }

    /** #25: the mobile report shows only the mobile network; turning a part off takes it out. */
    @Test fun mobileReportIsMobileOnly() {
        open(NavState(Network.Cellular, Page.ToolPage(Tool.CellReport)))
        compose.onAllNodesWithText("Rapport de diagnostic mobile")[0].assertExists()
        compose.onNodeWithText("Cellule de service").assertExists()
        compose.onNodeWithText("Opérateur").assertExists()
        listOf("SSID", "Point d'accès", "Wi-Fi", "Réseaux alentour", "Audit de sécurité").forEach { assertTrue("$it shown", compose.onAllNodesWithText(it, substring = true).fetchSemanticsNodes().isEmpty()) }
        tap("SIM, cellule de service et signal")
        assertTrue(compose.onAllNodesWithText("Opérateur").fetchSemanticsNodes().isEmpty())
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

    /** #5, #6, #7: the Bluetooth tools list what the scan hears. */
    @Test fun bluetoothToolsListWhatIsHeard() {
        Scenario.bleExtras = true
        open(NavState(Network.Bluetooth, Page.ToolPage(Tool.BleSensors)))
        compose.onNodeWithText("Govee H5075").assertIsDisplayed()
    }

    @Test fun auracastListsTheBroadcast() {
        Scenario.bleExtras = true
        open(NavState(Network.Bluetooth, Page.ToolPage(Tool.Auracast)))
        compose.onNodeWithText("Salle Pleyel").assertIsDisplayed()
        compose.onNodeWithText("français", substring = true).assertIsDisplayed()
    }

    /** #6: Classic discovery starts with the tool, a module Android finds shows up flagged, and leaving stops it. */
    @Test fun skimmerClassicDiscoveryEndToEnd() {
        val vm = open(NavState(Network.Bluetooth, Page.ToolPage(Tool.Skimmers)))
        val adapter = (app.getSystemService(android.content.Context.BLUETOOTH_SERVICE) as android.bluetooth.BluetoothManager).adapter
        assertTrue("discovery started", adapter.isDiscovering)
        val dev = adapter.getRemoteDevice("98:D3:32:11:22:33")
        org.robolectric.Shadows.shadowOf(dev).setName("HC-05")
        org.robolectric.Shadows.shadowOf(dev).setType(android.bluetooth.BluetoothDevice.DEVICE_TYPE_CLASSIC)
        app.sendBroadcast(
            android.content.Intent(android.bluetooth.BluetoothDevice.ACTION_FOUND)
                .putExtra(android.bluetooth.BluetoothDevice.EXTRA_DEVICE, dev)
                .putExtra(android.bluetooth.BluetoothDevice.EXTRA_RSSI, (-58).toShort())
                .putExtra(android.bluetooth.BluetoothDevice.EXTRA_NAME, "HC-05"),
        )
        tick(10)
        assertEquals(listOf("98:D3:32:11:22:33"), vm.tools.skimmers.devices.map { it.address })
        compose.onNodeWithText("HC-05").assertIsDisplayed()
        compose.onNodeWithText("Élevé").assertExists()
        // Back to the tools list: the discovery is cancelled.
        compose.runOnIdle { vm.navigate { it.copy(page = Page.Tools) } }
        tick(10)
        assertFalse("discovery stopped", adapter.isDiscovering)
    }

    @Test fun skimmerFlagsTheModule() {
        Scenario.bleExtras = true
        open(NavState(Network.Bluetooth, Page.ToolPage(Tool.Skimmers)))
        compose.onNodeWithText("HMSoft").assertIsDisplayed()
    }
}
