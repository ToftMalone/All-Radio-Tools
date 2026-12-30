package com.allnetworktools

import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import com.allnetworktools.data.net.Verdict as CensorVerdict
import androidx.compose.ui.graphics.asImageBitmap
import android.graphics.Bitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.performSemanticsAction
import androidx.test.core.app.ApplicationProvider
import com.allnetworktools.data.ThemeMode
import com.allnetworktools.model.Network
import com.allnetworktools.model.Tool
import com.allnetworktools.ui.AntApp
import com.allnetworktools.ui.tools.Phase
import com.allnetworktools.data.net.DnsAnswer
import com.allnetworktools.data.net.DnsRecord
import com.allnetworktools.data.net.DnsType
import com.allnetworktools.data.BleDevice
import com.allnetworktools.data.BleKind
import com.allnetworktools.data.GattNames
import com.allnetworktools.ui.pages.bt.GattCharUi
import com.allnetworktools.ui.pages.bt.GattConn
import com.allnetworktools.ui.pages.bt.GattServiceUi
import com.allnetworktools.ui.pages.bt.NotifyLine
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.doubleClick
import androidx.compose.ui.test.performClick
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Renders the main screens with fake data into build/screenshots for visual review.
 * Run with: ./gradlew :app:testDebugUnitTest --tests '*ScreenshotTest*'
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "fr-w412dp-h915dp-xxhdpi", application = FakeApp::class)
class ScreenshotTest {
    @get:Rule
    val compose = createComposeRule()

    private val app get() = ApplicationProvider.getApplicationContext<FakeApp>()

    @After
    fun reset() {
        Scenario.airplane = false
        Scenario.sdrDevice.value = com.allnetworktools.data.sdr.SdrDevice("HackRF One", null)
        Scenario.gnssDenied = false
        Scenario.throttled = false
        Scenario.bleEmpty = false
        Scenario.bleExtras = false
        Scenario.bleLeaks = false
        Scenario.sharing = false
        Scenario.evilTwin = false
        Scenario.wifiTips = false
        Scenario.dualRadio = false
        Scenario.onWifi = true
        Scenario.wifiStarted = false
        Scenario.bleStarted = false
        Scenario.cellStarted = false
        Scenario.gnssStarted = false
    }

    private fun shot(name: String, dark: Boolean = false, onboarding: Boolean = false, nav: NavState = NavState(), scrollTo: Int = 0, content: (@androidx.compose.runtime.Composable (MainViewModel) -> Unit)? = null, setup: (MainViewModel) -> Unit = {}) {
        runBlocking {
            app.settings.setTheme(if (dark) ThemeMode.Dark else ThemeMode.Light)
            app.settings.setOnboardingDone(!onboarding)
        }
        val vm = MainViewModel(app)
        vm.navigate { nav }
        setup(vm)
        compose.mainClock.autoAdvance = false
        compose.setContent {
            if (content == null) AntApp(vm)
            else com.allnetworktools.ui.theme.AntTheme(com.allnetworktools.data.AppSettings(theme = if (dark) ThemeMode.Dark else ThemeMode.Light)) {
                androidx.compose.material3.Surface(androidx.compose.ui.Modifier.fillMaxSize()) { content(vm) }
            }
        }
        repeat(30) {
            compose.mainClock.advanceTimeBy(100)
            org.robolectric.shadows.ShadowLooper.idleMainLooper(100, java.util.concurrent.TimeUnit.MILLISECONDS)
        }
        if (scrollTo > 0) {
            compose.onAllNodes(androidx.compose.ui.test.SemanticsMatcher.keyIsDefined(androidx.compose.ui.semantics.SemanticsProperties.VerticalScrollAxisRange)).onFirst()
                .performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.ScrollBy) { it(0f, scrollTo.toFloat()) }
            repeat(10) {
                compose.mainClock.advanceTimeBy(100)
                org.robolectric.shadows.ShadowLooper.idleMainLooper(100, java.util.concurrent.TimeUnit.MILLISECONDS)
            }
        }
        val bitmap = compose.onRoot().captureToImage().asAndroidBitmap()
        val dir = File(System.getProperty("screenshots.dir") ?: "build/screenshots").apply { mkdirs() }
        File(dir, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    @Test fun onboarding() = shot("01_onboarding", onboarding = true)
    @Test fun home() = shot("02_home")
    /** Neither the home screen nor picking a card may start a measurement: only a network's own pages do. */
    @Test fun homeStartsNoMeasurement() {
        shot("02b_home_idle")
        assertFalse("Wi-Fi", Scenario.wifiStarted)
        assertFalse("BLE", Scenario.bleStarted)
        assertFalse("Cellulaire", Scenario.cellStarted)
        assertFalse("GNSS", Scenario.gnssStarted)
    }
    @Test fun bluetoothDashboardStartsOnlyBluetooth() {
        shot("20b_bt_dashboard_alone", nav = NavState(Network.Bluetooth, Page.Dashboard))
        assertTrue("BLE", Scenario.bleStarted)
        assertFalse("Wi-Fi", Scenario.wifiStarted)
        assertFalse("Cellulaire", Scenario.cellStarted)
        assertFalse("GNSS", Scenario.gnssStarted)
    }
    @Test fun toolsPageStartsOnlyItsNetwork() {
        shot("11b_wifi_tools_alone", nav = NavState(Network.Wifi, Page.Tools))
        assertFalse("BLE", Scenario.bleStarted)
        assertFalse("Cellulaire", Scenario.cellStarted)
        assertFalse("GNSS", Scenario.gnssStarted)
    }
    @Test fun homeSelected() = shot("03_home_wifi_selected", nav = NavState(Network.Wifi))
    @Test fun homePair() = shot("03c_home_wifi_bt_pair", nav = NavState(Network.WifiBt))
    /** Selecting Wi-Fi puts a "+" on Bluetooth; tapping the "+" (and only it) assembles the pair. */
    @Test fun homePairing() {
        var vm: MainViewModel? = null
        shot("03d_home_pairing") { vm = it }
        compose.onNodeWithText("Wi-Fi").performClick()
        repeat(10) { compose.mainClock.advanceTimeBy(100); org.robolectric.shadows.ShadowLooper.idleMainLooper(100, java.util.concurrent.TimeUnit.MILLISECONDS) }
        val bitmap = compose.onRoot().captureToImage().asAndroidBitmap()
        val dir = File(System.getProperty("screenshots.dir") ?: "build/screenshots")
        File(dir, "03e_home_pairing_plus.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        // The rest of the Bluetooth card only selects it...
        compose.onNodeWithText("Bluetooth").performClick()
        repeat(10) { compose.mainClock.advanceTimeBy(100); org.robolectric.shadows.ShadowLooper.idleMainLooper(100, java.util.concurrent.TimeUnit.MILLISECONDS) }
        assertEquals(Network.Bluetooth, vm!!.nav.value.network)
        // ...and the "+" of Wi-Fi's card shows up on it once Bluetooth is selected: tapping it assembles the pair.
        compose.onNodeWithTag("pair_plus").performClick()
        repeat(10) { compose.mainClock.advanceTimeBy(100); org.robolectric.shadows.ShadowLooper.idleMainLooper(100, java.util.concurrent.TimeUnit.MILLISECONDS) }
        assertEquals(Network.WifiBt, vm.nav.value.network)
    }
    @Test fun listenTool() = listenShot("L1_listen")
    /** The spectrum, the tuning line and some settings must all fit on a small phone, and on its side. */
    @Test @Config(qualifiers = "fr-w360dp-h640dp-xhdpi") fun listenSmallPhone() = listenShot("L1d_listen_small")
    @Test @Config(qualifiers = "fr-w640dp-h360dp-land-xhdpi") fun listenLandscape() = listenShot("L1e_listen_landscape")
    @Test fun listenStopped() = shot("L1f_listen_stopped", nav = NavState(Network.Sdr, Page.ToolPage(Tool.Listen)))
    @Test @Config(qualifiers = "fr-w412dp-h1100dp-xxhdpi") fun listenRecording() = shot("L1g_listen_recording", dark = true, nav = NavState(Network.Sdr, Page.ToolPage(Tool.Listen))) { vm ->
        val r = com.allnetworktools.data.sdr.SoundRecorder(FolderRecordings(java.nio.file.Files.createTempDirectory("rec").toFile()))
        vm.tools.listen.recorder = r
        vm.tools.listen.setForTest(FloatArray(1024) { i -> -88f + 50f * kotlin.math.exp(-((i - 512) / 30f) * ((i - 512) / 30f)) }, -28f)
        vm.tools.listen.startRecording()
        repeat(3) { r.write(FloatArray(100_000), 50_000) }
        Thread.sleep(500)
    }
    private fun listenShot(name: String) = shot(name, dark = true, nav = NavState(Network.Sdr, Page.ToolPage(Tool.Listen))) { vm ->
        // A few stations over a noise floor, the channel at 250 kHz above the centre.
        val db = FloatArray(1024) { i ->
            val x = i - 512
            val peaks = listOf(-300 to -35f, -90 to -45f, 128 to -28f, 330 to -50f).maxOf { (c, p) -> if (kotlin.math.abs(x - c) < 6) p - kotlin.math.abs(x - c) * 3f else -95f }
            peaks + (if (i % 7 == 0) 3f else 0f) - 3f * kotlin.math.sin(i / 11f)
        }
        vm.tools.listen.setForTest(db, -28f)
    }
    @Test fun listenRds() = shot("L1b_listen_rds", nav = NavState(Network.Sdr, Page.ToolPage(Tool.Listen))) { vm ->
        val db = FloatArray(1024) { i -> val x = kotlin.math.abs(i - 640); (if (x < 40) -38f - x * 0.6f else -96f) + (if (i % 7 == 0) 3f else 0f) }
        vm.tools.listen.setForTest(
            db, -31f,
            com.allnetworktools.data.sdr.RdsInfo(
                pi = 0xF212, ps = "ONDES 42", psPartial = "ONDES 42", radioText = "Miles Davis - So What (1959)", radioTextComplete = true,
                pty = 24, tp = true, afMhz = listOf(88.6, 95.1, 101.4), clockUtcSec = 1_677_332_220L, clockOffsetMin = 60,
                clockAtMs = System.currentTimeMillis(), ecc = 0xE1, groups = 812, synced = true, okPct = 97f,
            ),
            inStereo = true,
        )
    }
    @Test fun spectrumRtl() {
        com.allnetworktools.data.sdr.SdrSettings.kind = com.allnetworktools.data.sdr.SdrKind.RtlSdr
        Scenario.sdrDevice.value = com.allnetworktools.data.sdr.SdrDevice("Blog V4", null, com.allnetworktools.data.sdr.SdrKind.RtlSdr)
        try {
            shot("S9_spectrum_rtl", nav = NavState(Network.Sdr, Page.ToolPage(Tool.Spectrum)))
        }
        finally { com.allnetworktools.data.sdr.SdrSettings.kind = null }
    }
    @Test fun aprsTransmitSettings() {
        com.allnetworktools.data.sdr.TxSettings.setForTest("F4ABC", true)
        com.allnetworktools.ui.pages.sdr.RxTxMemory.chosen["AprsTool"] = com.allnetworktools.ui.pages.sdr.RxTx.Tx
        try { shot("T1_aprs_beacon", nav = NavState(Network.Sdr, Page.ToolPage(Tool.Aprs))) }
        finally { com.allnetworktools.ui.pages.sdr.RxTxMemory.chosen.remove("AprsTool"); com.allnetworktools.data.sdr.TxSettings.setForTest("", false) }
    }
    @Test fun smartGlasses() = shot("B10_glasses", nav = NavState(Network.Bluetooth, Page.ToolPage(Tool.Glasses))) {
        val now = System.currentTimeMillis()
        fun d(raw: String, name: String?, rssi: Int, a: String) = com.allnetworktools.data.BleDevice(a, name, rssi, null, com.allnetworktools.data.BleKind.Unknown, null, true, now, raw = raw)
        com.allnetworktools.data.GlassesGuard.watch.clear()
        com.allnetworktools.data.GlassesGuard.watch.update(listOf(
            d("02010607FF530D0102030405", null, -58, "C4:7C:8D:1E:2B:3F"),
            d("02010607FF8E050102030405", null, -81, "7A:11:42:90:0C:D1"),
            d("02010607FFF9100102030405", "Even G1_42_L", -70, "E0:3A:1C:55:02:9B"),
        ), now)
    }
    @Test fun sdrToolsRtl() {
        Scenario.sdrDevice.value = com.allnetworktools.data.sdr.SdrDevice("Blog V4", null, com.allnetworktools.data.sdr.SdrKind.RtlSdr)
        shot("S9c_sdr_tools_rtl", nav = NavState(Network.Sdr, Page.Tools))
    }
    @Test fun wardriving() = shot("W1_wardriving", dark = true, nav = NavState(Network.WifiBt, Page.ToolPage(Tool.Wardriving))) { wardriveDemo() }
    @Test fun wardrivingLight() = shot("W2_wardriving_light", nav = NavState(Network.WifiBt, Page.ToolPage(Tool.Wardriving))) { wardriveDemo(fix = false) }
    @Test fun wardrivingSettings() = shot("W3_wardriving_settings", nav = NavState(Network.WifiBt, Page.ToolPage(Tool.WardrivingSettings)))
    @Test fun wifiBtDashboard() {
        Scenario.wifiTips = true
        Scenario.dualRadio = true
        shot("W0_wifi_bt_dashboard", nav = NavState(Network.WifiBt, Page.Dashboard))
    }
    @Test fun wifiBtDashboardLong() {
        Scenario.wifiTips = true
        Scenario.dualRadio = true
        shot("W0b_wifi_bt_dashboard_dark", dark = true, nav = NavState(Network.WifiBt, Page.Dashboard), scrollTo = 4000)
    }
    @Test fun wardrivingTools() = shot("W4_wardriving_tools", nav = NavState(Network.WifiBt, Page.Tools))
    @Test fun hiddenCam() {
        runBlocking { app.settings.setTheme(ThemeMode.Light) }
        fun s(src: com.allnetworktools.data.CamSource, addr: String, name: String, vendor: String?, rssi: Int?) = com.allnetworktools.data.HiddenCam.assess(src, addr, name, vendor, rssi)!!
        val air = com.allnetworktools.data.HiddenCam.sort(listOf(
            s(com.allnetworktools.data.CamSource.Wifi, "a0:11:22:33:44:55", "HDWiFiCam-8F3A", null, -47),
            s(com.allnetworktools.data.CamSource.Wifi, "44:19:b6:12:34:56", "", "Hangzhou Hikvision Digital Technology Co.,Ltd.", -68),
            s(com.allnetworktools.data.CamSource.Ble, "dc:23:50:75:9c:27", "TY", null, -61),
            s(com.allnetworktools.data.CamSource.Wifi, "24:0a:c4:00:00:03", "ESP_1A2B3C", "Espressif Inc.", -79),
        ))
        val lan = com.allnetworktools.ui.pages.wardrive.HiddenCamController.LanState.Done(
            "Airbnb-Guest", listOf(com.allnetworktools.data.HiddenCam.assessLan(com.allnetworktools.data.net.LanDevice("192.168.1.37", hostname = "IPC-salon"), setOf(80, 554, 8899))!!), 9,
        )
        val conn = com.allnetworktools.data.WifiConnection(
            ssid = "Airbnb-Guest", bssid = null, rssi = -50, frequency = 2437, linkTx = null, linkRx = null, standard = 4, security = null,
            ipv4 = "192.168.1.12", prefix = 24, gateway = "192.168.1.1", dns = emptyList(), ipv6 = null, connectedAtElapsed = null,
        )
        compose.mainClock.autoAdvance = false
        compose.setContent {
            com.allnetworktools.ui.theme.AntTheme(com.allnetworktools.data.AppSettings()) {
                com.allnetworktools.ui.theme.ProvideAccent(Network.WifiBt) {
                    androidx.compose.foundation.layout.Box(androidx.compose.ui.Modifier.background(com.allnetworktools.ui.theme.cs.surface)) {
                        com.allnetworktools.ui.pages.wardrive.HiddenCamScreen(air, lan, conn, air.first().key, {}, {})
                    }
                }
            }
        }
        repeat(20) { compose.mainClock.advanceTimeBy(100); org.robolectric.shadows.ShadowLooper.idleMainLooper(100, java.util.concurrent.TimeUnit.MILLISECONDS) }
        val bitmap = compose.onRoot().captureToImage().asAndroidBitmap()
        val dir = File(System.getProperty("screenshots.dir") ?: "build/screenshots").apply { mkdirs() }
        File(dir, "W7_hidden_cam.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
    @Test fun remoteId() = shot("W5_remote_id", nav = NavState(Network.WifiBt, Page.ToolPage(Tool.RemoteId))) {
        val now = System.currentTimeMillis()
        val d = com.allnetworktools.data.remoteid.Drone(
            key = "AA", id = "1581F5FKD229001234", idType = com.allnetworktools.data.remoteid.IdType.Serial,
            uaType = com.allnetworktools.data.remoteid.UaType.Multirotor, status = com.allnetworktools.data.remoteid.Status.Airborne,
            lat = 48.8584, lon = 2.2945, altGeoM = 152.0, heightM = 87.0, speedMs = 8.5, directionDeg = 45,
            operatorLat = 48.8570, operatorLon = 2.2925, operatorId = "FRAoPeRaToR0001", euClass = 1, euCategory = 1,
            rssi = -71, firstSeen = now - 60_000, lastSeen = now - 2_000,
        )
        com.allnetworktools.data.remoteid.RemoteIdHub.publish(com.allnetworktools.data.remoteid.RemoteIdState(running = true, drones = listOf(d), longRange = true))
    }

    private fun wardriveDemo(fix: Boolean = true) {
        val now = System.currentTimeMillis()
        fun w(name: String, mac: String, lvl: Int, f: Int, caps: String, vendor: String? = null) =
            com.allnetworktools.data.WardriveRow(mac, name, com.allnetworktools.data.NetType.Wifi, lvl, f, com.allnetworktools.data.Wardrive.shortCaps(caps), vendor, com.allnetworktools.data.Wardrive.guardOf(caps), now)
        fun b(name: String, mac: String, lvl: Int) =
            com.allnetworktools.data.WardriveRow(mac, name, com.allnetworktools.data.NetType.Ble, lvl, 0, "BLE | Inconnu", null, com.allnetworktools.data.Guard.Ble, now)
        val rows = listOf(
            w("egym-guest", "ee:55:a8:a5:f6:5b", -39, 2412, "[WPA2-PSK-CCMP][RSN-PSK-CCMP][ESS][MFPC]"),
            w("egym-client", "e2:55:a8:a5:f6:5b", -40, 2412, "[WPA2-PSK-CCMP][RSN-PSK-CCMP][ESS][MFPC]"),
            w("", "da:55:88:a5:f6:5b", -47, 5700, "[WPA2-PSK-CCMP][RSN-PSK-CCMP][ESS]"),
            b("TY", "dc:23:50:75:9c:27", -48),
            w("Livebox-7A2C", "34:27:92:10:eb:55", -58, 5180, "[RSN-SAE-CCMP][ESS]", "Sagemcom Broadband SAS"),
            b("DAVID-DELL", "54:c6:7c:54:ce:45", -56),
            w("Freebox-10EB54", "e4:9e:12:12:eb:55", -66, 2437, "[WPA2-PSK-CCMP][RSN-PSK-CCMP][ESS][WPS]", "Freebox Sas"),
            w("FreeWifi_secure", "e6:9e:12:12:eb:56", -67, 2437, "[ESS]"),
            w("SFR_7111", "00:1d:6a:20:71:11", -78, 2462, "[WEP][ESS]", "Shenzhen SDMC Technology CO.,Ltd."),
        ).sortedByDescending { it.level }
        com.allnetworktools.data.Wardrive.update {
            it.copy(
                running = true, rows = rows, newWifi = 37, newBle = 12, db = com.allnetworktools.data.DbCounts(1_284, 316),
                fix = if (fix) com.allnetworktools.data.WardriveFix(48.85341, 2.3488, 41.0, 4f, true) else null,
                lastScanCount = 52, lastScanMs = 2600, queue = 0,
            )
        }
    }
    @Test fun dockOnTools() = shot("06_dock_tools", nav = NavState(Network.Wifi, Page.Tools))
    @Test fun homeDark() = shot("04_home_gnss_dark", dark = true, nav = NavState(Network.Gnss))
    @Test fun homeAirplane() {
        Scenario.airplane = true
        shot("05_home_airplane")
    }
    @Test fun wifiDashboard() = shot("10_wifi_dashboard", nav = NavState(Network.Wifi, Page.Dashboard))
    @Test fun wifiTools() = shot("11_wifi_tools", nav = NavState(Network.Wifi, Page.Tools))
    @Test fun wifiScanner() = shot("12_wifi_scanner", nav = NavState(Network.Wifi, Page.ToolPage(Tool.WifiScan)))
    @Test fun wifiThrottled() {
        Scenario.throttled = true
        shot("13_wifi_scanner_throttled", nav = NavState(Network.Wifi, Page.ToolPage(Tool.WifiScan)))
    }
    @Test fun wifiDashboardAdvice() {
        Scenario.wifiTips = true
        shot("10b_wifi_dashboard_advice", nav = NavState(Network.Wifi, Page.Dashboard))
    }
    @Test fun btDashboardCoexistence() {
        Scenario.wifiTips = true
        shot("20b_bt_dashboard_coexistence", nav = NavState(Network.Bluetooth, Page.Dashboard))
    }
    @Test fun btDashboard() = shot("20_bt_dashboard", nav = NavState(Network.Bluetooth, Page.Dashboard))
    @Test fun bleScanner() = shot("21_ble_scanner", nav = NavState(Network.Bluetooth, Page.ToolPage(Tool.BleScan)))
    @Test fun bleEmpty() {
        Scenario.bleEmpty = true
        shot("22_ble_empty", nav = NavState(Network.Bluetooth, Page.ToolPage(Tool.BleScan)))
    }
    @Test fun cellDashboard() = shot("30_cell_dashboard", nav = NavState(Network.Cellular, Page.Dashboard))
    @Test fun neighbors() = shot("31_cell_neighbors", nav = NavState(Network.Cellular, Page.ToolPage(Tool.Neighbors)))
    @Test fun gnssDashboard() = shot("40_gnss_dashboard", nav = NavState(Network.Gnss, Page.Dashboard))
    @Test fun gnssTools() = shot("43_gnss_tools", nav = NavState(Network.Gnss, Page.Tools))
    @Test fun gnssDenied() {
        Scenario.gnssDenied = true
        shot("42_gnss_denied", nav = NavState(Network.Gnss, Page.Dashboard))
    }
    @Test fun settings() = shot("50_settings", nav = NavState(page = Page.Settings))
    /** The bottom of the settings: the update row and its arrow that checks again. */
    @Test fun settingsUpdate() = shot("50b_settings_update", nav = NavState(page = Page.Settings), scrollTo = 6000)
    @Test fun changelog() = shot("52_changelog", nav = NavState(page = Page.Changelog))
    @Test fun settingsDark() = shot("51_settings_dark", dark = true, nav = NavState(page = Page.Settings))
    @Test fun cellDashboardDark() = shot("32_cell_dashboard_dark", dark = true, nav = NavState(Network.Cellular, Page.Dashboard))
    @Test fun cellDashboardTiles() = shot("33a_cell_dashboard_tiles", nav = NavState(Network.Cellular, Page.Dashboard), scrollTo = 1300)
    @Test fun cellDashboardIp() = shot("33_cell_dashboard_ip", nav = NavState(Network.Cellular, Page.Dashboard), scrollTo = 3000)
    @Test fun cellDashboardIpDark() = shot("34_cell_dashboard_ip_dark", dark = true, nav = NavState(Network.Cellular, Page.Dashboard), scrollTo = 3000)

    private fun tool(t: Tool, arg: String? = null) = NavState(Network.Wifi, Page.ToolPage(t, arg))

    /** The window to type the LAN scan's network (double NAT): a valid one, one too large, a public one. */
    @Test fun lanTargetForm() {
        compose.mainClock.autoAdvance = false
        compose.setContent {
            com.allnetworktools.ui.theme.AntTheme(com.allnetworktools.data.AppSettings()) {
                com.allnetworktools.ui.theme.ProvideAccent(Network.Wifi) {
                    androidx.compose.foundation.layout.Column(
                        androidx.compose.ui.Modifier.background(com.allnetworktools.ui.theme.cs.surface).then(androidx.compose.foundation.layout.PaddingValues(16.dp).let { androidx.compose.ui.Modifier.padding(it) }),
                        verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(24.dp),
                    ) {
                        com.allnetworktools.ui.pages.wifi.LanTargetForm("192.168.0.0/23", {}, "192.168.1.0/24", {}, {})
                        com.allnetworktools.ui.pages.wifi.LanTargetForm("10.0.0.0/16", {}, null, {}, {})
                        com.allnetworktools.ui.pages.wifi.LanTargetForm("8.8.8.0/24", {}, null, {}, {})
                    }
                }
            }
        }
        repeat(10) { compose.mainClock.advanceTimeBy(100); org.robolectric.shadows.ShadowLooper.idleMainLooper(100, java.util.concurrent.TimeUnit.MILLISECONDS) }
        compose.onNodeWithText("510 adresses à analyser").assertExists()
        compose.onNodeWithText("Revenir au réseau du Wi-Fi (192.168.1.0/24)").assertExists()
        compose.onNodeWithText("Trop grand : /20 au maximum (4 094 adresses)").assertExists()
        compose.onNodeWithText("Uniquement des réseaux privés", substring = true).assertExists()
        val bitmap = compose.onRoot().captureToImage().asAndroidBitmap()
        val dir = File(System.getProperty("screenshots.dir") ?: "build/screenshots").apply { mkdirs() }
        File(dir, "62b_lan_target.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
    @Test fun lanIdle() = shot("62_lan_idle", nav = tool(Tool.Lan))
    @Test fun lanResults() = shot("63_lan_results", nav = tool(Tool.Lan)) { vm ->
        vm.tools.lan.devices.addAll(FakeData.lan)
        vm.tools.lan.subnet = "192.168.1.0/24"
        vm.tools.lan.durationMs = 4800
        vm.tools.lan.phase = Phase.Results
    }
    @Test fun lanDevice() = shot("64_lan_device", nav = tool(Tool.LanDevice, "192.168.1.23")) { vm ->
        vm.tools.lan.devices.addAll(FakeData.lan)
        vm.tools.lanDevice.ip = "192.168.1.23"
        vm.tools.lanDevice.latency = 5f
        vm.tools.lanDevice.services.addAll(listOf(8008 to "HTTP 200 OK", 8009 to null, 8443 to "HTTP 404 Not Found"))
        vm.tools.lanDevice.phase = Phase.Results
    }
    /** Results arriving while the list shows, a new suite after another (the crash of 1.13.1's debug build). */
    @Test fun censorResultsArriveWhileShown() {
        Scenario.onWifi = true
        runBlocking { app.settings.setOnboardingDone(true) }
        val vm = MainViewModel(app)
        vm.navigate { tool(Tool.Censor) }
        compose.mainClock.autoAdvance = false
        compose.setContent { AntApp(vm) }
        fun frames() = repeat(5) {
            compose.mainClock.advanceTimeBy(100)
            org.robolectric.shadows.ShadowLooper.idleMainLooper(100, java.util.concurrent.TimeUnit.MILLISECONDS)
        }
        frames()
        val c = vm.tools.censor
        val suites = listOf(
            com.allnetworktools.data.net.Suite.Messaging, com.allnetworktools.data.net.Suite.Web, com.allnetworktools.data.net.Suite.Middlebox,
            com.allnetworktools.data.net.Suite.Web,
            com.allnetworktools.data.net.Suite.Circumvention, com.allnetworktools.data.net.Suite.Messaging,
        )
        suites.forEachIndexed { i, s ->
            val v = if (i % 2 == 0) CensorVerdict.Ok else CensorVerdict.DnsBlocked
            compose.runOnUiThread { c.results += com.allnetworktools.data.net.CensorResult(s, "site$i", "t$i", null, v, emptyList()) }
            frames()
        }
        compose.runOnUiThread { c.results.clear() }
        frames()
    }

    @Test fun censorResults() {
        Scenario.onWifi = true
        censorShot()
    }
    private fun censorShot() = shot("74_censor_results", nav = tool(Tool.Censor)) { vm ->
        val c = vm.tools.censor
        fun r(s: com.allnetworktools.data.net.Suite, n: String, v: com.allnetworktools.data.net.Verdict, cat: String? = null, doh: Boolean = false) =
            com.allnetworktools.data.net.CensorResult(s, n, n, cat, v, listOf(com.allnetworktools.data.net.Step("DNS", v != com.allnetworktools.data.net.Verdict.DnsBlocked, "x")), doh, 420)
        val W = com.allnetworktools.data.net.Suite.Web
        c.results.addAll(listOf(
            r(W, "www.rt.com", CensorVerdict.DnsBlocked, "StateMedia", doh = true), r(W, "very-long-subdomain.of-a-news-site.example-press.co.uk", CensorVerdict.SniBlocked, "News"), r(W, "thepiratebay.org", CensorVerdict.DnsTampered, "FileSharing", doh = true),
            r(W, "www.pornhub.com", CensorVerdict.SniBlocked, "Adult"), r(W, "fr.wikipedia.org", CensorVerdict.Ok, "Search"), r(W, "www.lemonde.fr", CensorVerdict.Ok, "News"),
            r(com.allnetworktools.data.net.Suite.Messaging, "Signal", CensorVerdict.Ok), r(com.allnetworktools.data.net.Suite.Messaging, "WhatsApp", CensorVerdict.Partial),
            r(com.allnetworktools.data.net.Suite.Circumvention, "Tor", CensorVerdict.Ok), r(com.allnetworktools.data.net.Suite.Circumvention, "Tor obfs4", CensorVerdict.TcpBlocked),
            r(com.allnetworktools.data.net.Suite.Middlebox, "HTTP", CensorVerdict.Ok),
        ))
    }
    @Test fun pingIdle() = shot("65_ping_idle", nav = tool(Tool.Ping))
    @Test fun pingResults() = shot("66_ping_results", nav = tool(Tool.Ping)) { vm ->
        val c = vm.tools.ping
        c.resolved = "one.one.one.one"
        c.results.addAll(listOf(13.2f, 12.8f, 15.1f, 14.0f, null, 13.6f, 29.4f, 12.9f, 13.3f, 14.2f))
        c.phase = Phase.Results
    }
    @Test fun traceResults() = shot("67_trace_results", nav = tool(Tool.Trace)) { vm ->
        val c = vm.tools.trace
        c.target = "1.1.1.1"
        c.hops.addAll(FakeData.hops)
        c.phase = Phase.Results
    }
    @Test fun traceAdvice() = shot("67b_trace_advice", nav = tool(Tool.Trace)) { vm ->
        val c = vm.tools.trace
        c.setForTest(
            FakeData.hops,
            listOf(
                com.allnetworktools.data.net.PathTip.DoubleNat("192.168.1.1", "192.168.0.254"),
                com.allnetworktools.data.net.PathTip.NoIpv6,
                com.allnetworktools.data.net.PathTip.SmallMtu(1400),
            ),
        )
    }
    @Test fun sdrPowerAdvice() = withSdrAdvice(com.allnetworktools.data.sdr.SdrAdvice.UsbPower) {
        shot("H6d_power_advice", nav = NavState(Network.Sdr, Page.ToolPage(Tool.Pocsag)))
    }
    private fun nearbyDemo(vm: MainViewModel) {
        fun ap(ssid: String, bssid: String, rssi: Int, caps: String, std: Int = 6, wps: com.allnetworktools.data.WpsInfo? = null, hidden: Boolean = false) =
            com.allnetworktools.data.WifiAp(ssid, bssid, rssi, 2437, 20, "", std, 2437, caps, null, wps, hidden)
        val wps = com.allnetworktools.data.WpsInfo(false, 2, false, "TP-Link", "TL-WR841N", "v14", "TL-WR841N", "2214A8C00412", 0x0088)
        val aps = listOf(
            ap("TP-Link_3A7F", "50:c7:bf:3a:7f:01", -58, "[WPA-PSK-TKIP+CCMP][WPA2-PSK-TKIP+CCMP][WPS][ESS]", 4, wps),
            ap("Freebox-7A2C", "a4:3e:51:7c:2a:9e", -51, "[RSN-PSK+SAE-CCMP][MFPC][ESS]"),
            ap("Livebox-91F0", "70:fc:8f:11:22:34", -63, "[RSN-PSK-CCMP][WPS][ESS]"),
            ap("ESP_3A1B2C", "24:6f:28:3a:1b:2c", -70, "[ESS]", 4),
            ap("iPhone de Léa", "6a:12:9c:44:01:aa", -66, "[RSN-PSK-CCMP][MFPC][ESS]"),
            ap("FreeWifi_secure", "a4:3e:51:7c:2a:a0", -58, "[RSN-EAP/SHA1-CCMP][MFPC][ESS]"),
            ap("FreeWifi", "a6:3e:51:7c:2a:a1", -59, "[ESS]"),
            ap("Famille Martin", "00:1f:9f:44:55:67", -74, "[RSN-PSK-CCMP][ESS]"),
            ap("", "e8:ad:a6:77:88:9a", -79, "[RSN-SAE-CCMP][MFPR][ESS]", hidden = true),
            ap("Bbox-5G-4410", "e8:ad:a6:77:88:99", -80, "[RSN-SAE-CCMP][MFPR][ESS]"),
        )
        val p = com.allnetworktools.data.net.FirmwareCpe.from("TP-Link", "TL-WR841N")!!
        val v = com.allnetworktools.data.net.ProductVulns(
            p,
            listOf(
                com.allnetworktools.data.net.Cve("CVE-2023-33538", 8.8, com.allnetworktools.data.net.Severity.High, true, "Command injection in /userRpm/WlanNetworkRpm", null),
                com.allnetworktools.data.net.Cve("CVE-2022-46912", 7.5, com.allnetworktools.data.net.Severity.High, false, "Buffer overflow", null),
            ),
        )
        vm.tools.nearbyAudit.setForTest(aps, mapOf(p.key to v), listOf("ssid:TP-Link_3A7F"))
    }
    @Test fun nearbyAudit() = shot("16_nearby_audit", nav = NavState(Network.Wifi, Page.ToolPage(Tool.NearbyAudit))) { nearbyDemo(it) }
    @Test fun nearbyAuditOpen() = shot("16b_nearby_audit_open", dark = true, nav = NavState(Network.Wifi, Page.ToolPage(Tool.NearbyAudit)), scrollTo = 1400) { nearbyDemo(it) }
    @Test fun portsIdle() = shot("68_ports_idle", nav = tool(Tool.Ports))
    @Test fun portsResults() = shot("69_ports_results", nav = tool(Tool.Ports)) { vm ->
        val c = vm.tools.ports
        c.host = "192.168.1.254"; c.total = 100; c.scanned = 100; c.closed = 93; c.filtered = 2
        c.startedAt = 1000; c.endedAt = 1300
        c.open.addAll(FakeData.ports)
        c.phase = Phase.Results
    }
    @Test fun dnsResults() = shot("70_dns_results", nav = tool(Tool.Dns)) { vm ->
        val c = vm.tools.dns
        c.type = DnsType.NS; c.host = "google.com"
        c.answer = DnsAnswer(0, (1..4).map { DnsRecord("NS", "ns$it.google.com", 21600) }, 9f)
        listOf("Système" to 18f, "Cloudflare" to 9f, "Google" to 14f, "Quad9" to 21f).forEach { (k, v) -> c.compare[k] = v }
        c.phase = Phase.Results
    }
    private fun bt(t: Tool) = NavState(Network.Bluetooth, Page.ToolPage(t))
    @Test fun auracast() { Scenario.bleExtras = true; shot("X3_auracast", dark = true, nav = bt(Tool.Auracast)) }
    @Test fun dnsSlowAdvice() = shot("70b_dns_slow_advice", nav = tool(Tool.Dns)) { vm ->
        val c = vm.tools.dns
        c.host = "wikipedia.org"
        c.answer = DnsAnswer(0, listOf(DnsRecord("A", "185.15.58.224", 300)), 180f)
        listOf("Système" to 182f, "Cloudflare" to 11f, "Google" to 16f, "Quad9" to 23f).forEach { (k, v) -> c.compare[k] = v }
        c.phase = Phase.Results
    }
    private fun withSdrAdvice(a: com.allnetworktools.data.sdr.SdrAdvice, block: () -> Unit) {
        com.allnetworktools.ui.pages.sdr.SdrAdviceForTest.forced = a
        try { block() } finally { com.allnetworktools.ui.pages.sdr.SdrAdviceForTest.forced = null }
    }
    @Test fun sdrAdsbAdvice() = withSdrAdvice(com.allnetworktools.data.sdr.SdrAdvice.NoAircraft) {
        shot("H6b_adsb_advice", nav = NavState(Network.Sdr, Page.ToolPage(Tool.Adsb)))
    }
    @Test fun sdrUsbAdvice() = withSdrAdvice(com.allnetworktools.data.sdr.SdrAdvice.SamplesLostUsb) {
        shot("H6c_usb_advice", dark = true, nav = NavState(Network.Sdr, Page.ToolPage(Tool.Pocsag)))
    }
    @Test fun coverageWalk() = shot("74_coverage_walk", nav = tool(Tool.Coverage)) { vm ->
        val c = vm.tools.coverage
        c.support = com.allnetworktools.ui.pages.wifi.ArSupport(com.google.ar.core.ArCoreApk.Availability.SUPPORTED_INSTALLED, tofCamera = true)
        // An L-shaped walk through a flat: along a corridor, then into a room further from the box.
        val walk = (0..14).map { com.allnetworktools.data.CoverageSample(it * 0.4f, 0f, -42 - it * 2, "aa", it * 1000L) } +
            (1..10).map { com.allnetworktools.data.CoverageSample(5.6f, -it * 0.4f, -70 - it * 2, "aa", 20_000L + it * 1000L) }
        c.samples.addAll(walk)
        walk.forEach { s -> (0..3).forEach { k -> c.floor.paint(s.x + if (s.z == 0f) k * 0.1f else 0f, s.z - if (s.z != 0f) k * 0.1f else 0f, 0f, s.rssi) } }
        c.floorVersion++
        c.x = 5.6f; c.z = -4f
    }
    @Test fun txHunt() = shot("X7_tx_hunt", nav = NavState(Network.Sdr, Page.ToolPage(Tool.TxHunt))) { vm ->
        val now = System.currentTimeMillis()
        vm.tools.hunt.setForTest(listOf(
            com.allnetworktools.data.sdr.HuntEmitter(433_925_000L, -42f, -79f, now - 120_000, now - 20_000, 0, true, bursty = true, bursts = 4),
            com.allnetworktools.data.sdr.HuntEmitter(1_204_000_000L, -55f, -81f, now - 600_000, now - 60_000, 3, true),
        ), sweeps = 9, running = true, progress = 0.4f, kinds = mapOf(1_204_000_000L to com.allnetworktools.data.sdr.HuntKind.Tetra))
    }
    @Test fun tetra() = shot("Z1_tetra", nav = NavState(Network.Sdr, Page.ToolPage(Tool.Tetra))) { vm ->
        vm.tools.tetra.setForTest(com.allnetworktools.ui.pages.sdr.TetraCell(208, 16383, 13, 1042, true), 412, 9, 3, 1, 27, -58.0, listOf(
            com.allnetworktools.data.sdr.TetraCall(com.allnetworktools.data.sdr.TetraCall.Kind.GROUP, true, com.allnetworktools.data.sdr.TetraCall.Cipher.CLEAR, false, 5, listOf(2), 3600, 390_000_000L, true, 0L, 83_000L, true),
            com.allnetworktools.data.sdr.TetraCall(com.allnetworktools.data.sdr.TetraCall.Kind.INDIVIDUAL, true, com.allnetworktools.data.sdr.TetraCall.Cipher.END_TO_END, true, null, listOf(3), 3612, 390_300_000L, false, 0L, 12_000L, false),
        ), traffic = 640)
    }
    @Test fun tetrapol() = shot("Z1_tetrapol", nav = NavState(Network.Sdr, Page.ToolPage(Tool.Tetrapol))) { vm ->
        vm.tools.tetrapol.setForTest(listOf(
            com.allnetworktools.data.sdr.TetrapolEvent.Locked(com.allnetworktools.data.sdr.Tetrapol.UHF, 73, true),
            com.allnetworktools.data.sdr.TetrapolEvent.Cell(com.allnetworktools.data.sdr.Tetrapol.SysInfo(country = 33, systemId = 2, locArea = 14, bnId = 3, bsId = 21, rswId = 2), 73),
            com.allnetworktools.data.sdr.TetrapolEvent.Group(1203, 418, 61, 0x21),
            com.allnetworktools.data.sdr.TetrapolEvent.Group(870, 402, 12, 0x00),
            com.allnetworktools.data.sdr.TetrapolEvent.Message(0x94, "D_NEIGHBOURING_CELL"),
            com.allnetworktools.data.sdr.TetrapolEvent.Message(0x58, "D_GROUP_IDLE"),
        ))
    }
    @Test fun iridium() = shot("Z1_iridium", nav = NavState(Network.Sdr, Page.ToolPage(Tool.Iridium))) { vm ->
        val I = com.allnetworktools.data.sdr.Iridium
        fun h(f: com.allnetworktools.data.sdr.Iridium.Frame, m: com.allnetworktools.data.sdr.Iridium.PagerMessage? = null) = com.allnetworktools.data.sdr.IridiumHeard(1_626_270_000L, 18.0, f, m)
        vm.tools.iridium.setForTest(listOf(
            h(I.decode(I.buildIra(57, 12, 48.5, 2.3, 781.0))), h(I.decode(I.buildIra(21, 40, 41.2, -5.8, 779.0))),
            h(I.decode(I.buildIbc(57, 3, 1_781_000_000.0), 1_781_000_000.0)), h(I.decode(I.buildIra(57, 13, 47.9, 2.5, 781.0))),
            h(I.decode(I.buildMsg(4242, 3, "CHECK IN AT 1800")), com.allnetworktools.data.sdr.Iridium.PagerMessage(4242, 3, "CHECK IN AT 1800")),
            h(com.allnetworktools.data.sdr.Iridium.Frame("LCW", ok = true)),
        ))
    }
    @Test fun gsmr() = shot("Z1_gsmr", nav = NavState(Network.Sdr, Page.ToolPage(Tool.Gsmr))) { vm ->
        val l = com.allnetworktools.data.sdr.Gsmr.Lai(208, 14, 2, 4660)
        vm.tools.gsmr.setForTest(listOf(
            com.allnetworktools.data.sdr.GsmrCell(923.8e6, 968, 21, 31.0, 18.0, l, 4321, listOf(961, 966, 972), false, setOf("SI1", "SI2", "SI3", "SI4")),
            com.allnetworktools.data.sdr.GsmrCell(922.4e6, 961, 13, 19.0, 11.0, l, 4318, listOf(968), false, setOf("SI2", "SI3")),
        ))
    }
    @Test fun propagation() = shot("Z1_propagation", nav = NavState(Network.Sdr, Page.ToolPage(Tool.Propagation))) { vm ->
        val now = System.currentTimeMillis()
        fun st(code: String, name: String, lat: Double, lon: Double, fo: Double, muf: Double, h: Double) = com.allnetworktools.data.net.Ionosonde(code, name, lat, lon, now - 9 * 60_000L, fo, muf, h, 90.0)
        vm.tools.propagation.setForTest(com.allnetworktools.data.net.PropagationReport(
            listOf(st("DB049", "Dourbes, Belgium", 50.1, 4.6, 6.4, 22.3, 241.0), st("EB040", "Roquetes, Spain", 40.8, 0.5, 7.55, 26.5, 224.0), st("JR055", "Juliusruh, Germany", 54.6, 13.4, 5.9, 20.1, 256.0)),
            2.33, now - 40 * 60_000L, 151.0, now,
        ))
    }
    @Test fun wefax() = shot("Z2_wefax", nav = NavState(Network.Sdr, Page.ToolPage(Tool.Wefax))) { vm ->
        val w = com.allnetworktools.data.sdr.WefaxDecoder.WIDTH
        val lines = 300
        val px = ByteArray(w * lines) { i -> val x = i % w; val y = i / w
            val iso = ((x / 37 + y / 23) % 9 == 0) || (kotlin.math.abs((x - 700) * (x - 700) / 900 + (y - 150) * (y - 150) / 40 - 300) < 6)
            (if (iso) 20 else 235).toByte() }
        val pic = com.allnetworktools.data.sdr.WefaxPicture(1, System.currentTimeMillis() - 600_000, w, 0, px, lines, false)
        vm.tools.wefax.setForTest(listOfNotNull(com.allnetworktools.ui.pages.sdr.wefaxChart(pic)), receiving = true)
    }
    @Test fun rtty() = shot("Z3_rtty", nav = NavState(Network.Sdr, Page.ToolPage(Tool.Rtty))) { vm ->
        vm.tools.rtty.setForTest("ZCZC ML67\nFQEW71 EDZW 090600\nWETTERBERICHT FUER DIE DEUTSCHE BUCHT\nDEUTSCHE BUCHT: SUEDWEST 5 BIS 6, SPAETER WEST 7, SEE 2 METER.\nAUSSICHTEN BIS MORGEN 18 UHR UTC: WEST 6 BIS 7.\nNNNN\n", 1480.0)
    }
    @Test fun apt() = shot("Z4_apt", nav = NavState(Network.Sdr, Page.ToolPage(Tool.Apt))) { vm ->
        val w = com.allnetworktools.data.sdr.AptImage.WIDTH
        val lines = 400
        val sm = ShortArray(w * lines) { i -> val x = i % w; val y = i / w
            val cloud = ((kotlin.math.sin(x / 60.0 + y / 40.0) + kotlin.math.cos(y / 25.0 - x / 90.0)) * 6000 + 14000).toInt()
            (if (x < 86 || x in 1040 until 1126) (if ((x / 2) % 2 == 0) 30000 else 2000) else if (x >= 1126) 28000 - cloud / 2 else cloud).coerceIn(0, 32767).toShort() }
        vm.tools.apt.setForTest(com.allnetworktools.ui.pages.sdr.aptPicture(com.allnetworktools.data.sdr.AptImage(1, 0, lines, sm, lines - 3)))
    }
    @Test fun protoView() = shot("Z5_protoview", nav = NavState(Network.Sdr, Page.ToolPage(Tool.ProtoView))) { vm ->
        val code = "101100111000111100001010"
        val p = ArrayList<Int>()
        repeat(4) { r -> code.forEach { if (it == '1') { p += 1050; p += 350 } else { p += 350; p += 1050 } }; p += 350; if (r < 3) p += 10_850 }
        val arr = p.toIntArray()
        val (coding, unit, bits) = com.allnetworktools.data.sdr.PulseAnalysis.analyse(arr)
        val now = System.currentTimeMillis()
        val b = com.allnetworktools.data.sdr.PulseBurst(now, 433_920_000L, arr, 31.0, coding, unit, bits, 4)
        vm.tools.protoView.setForTest(listOf(b, b.copy(timeMs = now - 40_000)), b)
    }
    @Test fun nrf24() = shot("Z6_nrf24", nav = NavState(Network.Sdr, Page.ToolPage(Tool.Nrf24))) { vm ->
        val now = System.currentTimeMillis()
        vm.tools.nrf24.setForTest(listOf(
            com.allnetworktools.ui.pages.sdr.Nrf24Device("7B:1A:5C:33:07", com.allnetworktools.data.sdr.Nrf24Kind.LogitechMouse, setOf(5, 32, 62), 214, now - 2_000, -41f),
            com.allnetworktools.ui.pages.sdr.Nrf24Device("7B:1A:5C:33:08", com.allnetworktools.data.sdr.Nrf24Kind.LogitechKeyboard, setOf(32), 38, now - 15_000, -47f),
            com.allnetworktools.ui.pages.sdr.Nrf24Device("A4:22:91:0C", com.allnetworktools.data.sdr.Nrf24Kind.Other, setOf(76), 6, now - 70_000, -63f),
        ))
    }
    @Test fun glass() = shot("Z7_glass", dark = true, nav = NavState(Network.Sdr, Page.ToolPage(Tool.Glass))) { vm ->
        val r = java.util.Random(3)
        val db = FloatArray(76_800) { i -> val mhz = i * 0.078125
            -92f + r.nextFloat() * 4 + when { mhz in 88.0..108.0 && (i % 26 < 3) -> 45f; mhz in 470.0..790.0 && (mhz.toInt() % 8 < 7) -> 22f; mhz in 925.0..960.0 -> 28f; mhz in 1805.0..1880.0 -> 24f; mhz in 2400.0..2483.0 && (mhz.toInt() % 25 < 20) -> 18f; mhz in 433.85..433.98 -> 40f; else -> 0f } }
        val peaks = listOf(
            com.allnetworktools.data.sdr.SweepPeak(98_200_000L, -44f), com.allnetworktools.data.sdr.SweepPeak(433_920_000L, -50f),
            com.allnetworktools.data.sdr.SweepPeak(947_600_000L, -62f), com.allnetworktools.data.sdr.SweepPeak(1_842_400_000L, -66f),
        )
        vm.tools.glass.setForTest(db, peaks, 37, 0 to 6000)
    }
    @Test fun dab() = shot("X9_dab", nav = NavState(Network.Sdr, Page.ToolPage(Tool.Dab))) { vm ->
        val st = listOf(
            com.allnetworktools.ui.pages.sdr.DabStation("6A", "Paris Multi 1", 0xF201, "Radio Essai", 96, true),
            com.allnetworktools.ui.pages.sdr.DabStation("6A", "Paris Multi 1", 0xF202, "Jazz Nuit", 72, true),
            com.allnetworktools.ui.pages.sdr.DabStation("6A", "Paris Multi 1", 0xF203, "Info Continue", 64, true),
            com.allnetworktools.ui.pages.sdr.DabStation("9B", "Local Mux", 0xF301, "Rock Vallée", 88, true),
            com.allnetworktools.ui.pages.sdr.DabStation("9B", "Local Mux", 0xF302, "Old Classic", 128, false),
        )
        val stats = com.allnetworktools.data.sdr.DabStats(true, 0.91f, 1240.0, 3.1, 1f, 120, 2, 0, 360, 0, com.allnetworktools.data.sdr.DabAacFormat(48_000, true, true, false))
        vm.tools.dab.setForTest(st, st[0], null, stats, "Now playing: Miles Davis, So What", running = true)
    }
    @Test fun locate() = shot("X10_locate", nav = NavState(Network.Sdr, Page.ToolPage(Tool.Locate))) { vm ->
        val lat0 = 45.1885; val lon0 = 5.7245
        fun at(x: Double, y: Double) = com.allnetworktools.data.sdr.Locate.lat(lat0, y) to com.allnetworktools.data.sdr.Locate.lon(lat0, lon0, x)
        val tx = 40.0 to 35.0
        val pts = (0..40).map { (-60.0 + 3 * it) to -30.0 } + (0..30).map { 60.0 to (-30.0 + 3 * it) }
        val samples = pts.mapIndexed { i, (x, y) ->
            val d = Math.sqrt((x - tx.first) * (x - tx.first) + (y - tx.second) * (y - tx.second) + 4.0)
            val (la, lo) = at(x, y)
            com.allnetworktools.data.sdr.LocateSample(i * 1000L, la, lo, 4f, (-20 - 26 * Math.log10(d) + 3 * Math.sin(i * 1.7)).toFloat(), -92f)
        }
        val e = com.allnetworktools.data.sdr.Locate.fit(samples)
        val here = android.location.Location("gps").apply { val (la, lo) = at(60.0, 60.0); latitude = la; longitude = lo; accuracy = 4f; time = 1L }
        vm.tools.locate.setForTest(samples, emptyList(), e, com.allnetworktools.data.sdr.LocateLevel(-58f, -61f, -92f, false), here)
        com.allnetworktools.ui.pages.sdr.ToolTabMemory.chosen["Locate"] = com.allnetworktools.ui.pages.sdr.ToolTab.List
    }
    @Test fun wifiAttack() = shot("X11_wifi_attack", nav = NavState(Network.Sdr, Page.ToolPage(Tool.WifiAttack))) { vm ->
        val (alerts, nets) = com.allnetworktools.ui.pages.sdr.wifiAttackDemo(System.currentTimeMillis())
        vm.tools.wifiAttack.setForTest(alerts, nets, 3_418, 6)
    }
    @Test fun wifiAttackNetworks() = shot("X11b_wifi_attack_networks", dark = true, nav = NavState(Network.Sdr, Page.ToolPage(Tool.WifiAttack))) { vm ->
        val (alerts, nets) = com.allnetworktools.ui.pages.sdr.wifiAttackDemo(System.currentTimeMillis())
        vm.tools.wifiAttack.setForTest(alerts, nets, 3_418, 6)
        vm.tools.wifiAttack.showNetworks = true
    }
    @Test fun bleSniff() = shot("X12_ble_sniff", nav = NavState(Network.Sdr, Page.ToolPage(Tool.BleSniff))) { vm ->
        val d = com.allnetworktools.ui.pages.sdr.bleSniffDemo(System.currentTimeMillis())
        vm.tools.bleSniff.setForTest(d.devices, d.scanners, d.connections, d.alerts, 2_418, 37)
    }
    private fun gamepads(vm: MainViewModel) {
        vm.tools.gamepads.setForTest(com.allnetworktools.ui.pages.sdr.gamepadDemo(System.currentTimeMillis()))
    }
    private val padPage = NavState(Network.Sdr, Page.ToolPage(Tool.Gamepads))
    @Test fun gamepads() = shot("X13_gamepads", nav = padPage) { gamepads(it) }
    @Test fun gamepadsDark() = shot("X13b_gamepads_dark", dark = true, nav = padPage, scrollTo = 700) { gamepads(it) }
    @Test fun gamepadsNone() = shot("X13c_gamepads_none", nav = padPage)
    @Test @Config(qualifiers = "fr-w915dp-h412dp-land-xxhdpi") fun gamepadsLandscape() = shot("X13e_gamepads_landscape", nav = padPage) { gamepads(it) }
    @Test fun bleSniffActivity() = shot("X12b_ble_sniff_activity", dark = true, nav = NavState(Network.Sdr, Page.ToolPage(Tool.BleSniff))) { vm ->
        val d = com.allnetworktools.ui.pages.sdr.bleSniffDemo(System.currentTimeMillis())
        vm.tools.bleSniff.setForTest(d.devices, d.scanners, d.connections, emptyList(), 2_418, 37)
        vm.tools.bleSniff.showActivity = true
    }
    @Test fun txHuntIdle() = shot("X7b_tx_hunt_idle", dark = true, nav = NavState(Network.Sdr, Page.ToolPage(Tool.TxHunt)))
    @Test fun uplink() = shot("X8_uplink", nav = NavState(Network.Sdr, Page.ToolPage(Tool.Uplink))) { vm ->
        val bands = com.allnetworktools.data.sdr.Uplink.bands.associateBy { it.name }
        fun st(name: String, rate: Double, duty: Double, over: Float?, hz: Long?, history: List<Float>) =
            com.allnetworktools.data.sdr.UplinkBandStat(bands.getValue(name), rate, duty, over, hz, history, history.size)
        val quiet = List(14) { 0f }
        vm.tools.uplink.setForTest(listOf(
            st("LTE 700 (B28)", 0.0, 0.0, null, null, quiet),
            st("LTE 800 (B20)", 38.0, 4.0, 19f, 847_200_000L, List(14) { if (it % 3 == 0) 4f else 0f }),
            st("GSM / LTE 900", 217.0, 12.0, 34f, 897_400_000L, List(14) { if (it < 6) 0f else 12f }),
            st("GSM / LTE 1800", 6.0, 1.0, 9f, 1_747_600_000L, List(14) { if (it == 4 || it == 11) 1f else 0f }),
            st("3G / LTE 2100 (B1)", 0.0, 0.0, null, null, quiet),
            st("LTE 2600 (B7)", 0.0, 0.0, null, null, quiet),
        ), "GSM / LTE 900", 897_400_000L)
    }
    @Test fun hfFt8() = shot("X6_hf_ft8", nav = NavState(Network.Sdr, Page.ToolPage(Tool.Hf))) { vm ->
        val slot = System.currentTimeMillis() / 15_000 * 15_000 - 15_000
        fun l(t: String, snr: Int, f: Float, dt: Float, back: Int = 0) =
            com.allnetworktools.ui.pages.sdr.HfLine(slot - back * 15_000L, ft8 = com.allnetworktools.data.sdr.Ft8Decode(t, f, dt, snr))
        vm.tools.hf.addForTest(listOf(
            l("CQ F4ABC JN18", -7, 955f, 0.1f), l("K1ABC F4XYZ -12", -16, 1338f, 0.3f), l("CQ DX 9A1A JN75", 4, 1708f, 0.2f),
            l("EA9ACD HA5LGO R-13", -5, 1292f, 0.5f), l("JA1FWS OK2BV JN89", -3, 1771f, 1.4f), l("LY2EW DL1KDA RR73", -1, 1824f, 0.4f),
            l("CQ HB9CUZ JN47", 12, 2124f, 0.3f, 1), l("SA5QED IQ5PJ 73", 9, 892f, 0.3f, 1),
        ))
    }
    @Test fun hfWsprIdle() = shot("X6b_hf_wspr_idle", dark = true, nav = NavState(Network.Sdr, Page.ToolPage(Tool.Hf))) { vm ->
        Scenario.sdrDevice.value = com.allnetworktools.data.sdr.SdrDevice("Blog V4", null, com.allnetworktools.data.sdr.SdrKind.RtlSdr)
        val w = com.allnetworktools.data.sdr.HfBands.WSPR.first { it.name == "2 m" }
        vm.tools.hf.choose(com.allnetworktools.data.sdr.HfMode.Wspr, w, null)
    }
    @Test fun nfcTransport() = shot("X5_nfc_transport", nav = NavState(Network.Nfc, Page.ToolPage(Tool.NfcTransport))) { vm ->
        val d = java.time.LocalDate.now()
        vm.tools.nfc.setTransportForTest(
            com.allnetworktools.data.nfc.TransportCard(
                com.allnetworktools.data.nfc.Calypso.NAVIGO, "Navigo", "Île-de-France", true, "123456789", d.plusYears(4), true, 0,
                listOf(
                    com.allnetworktools.data.nfc.TransportContract(1, 0, "Navigo Mois", d.withDayOfMonth(1), d.withDayOfMonth(d.lengthOfMonth()), null, 8640, null, null, "1–5", 1),
                    com.allnetworktools.data.nfc.TransportContract(2, 0x200, null, null, d.plusYears(1), null, null, 7, 10, null, null),
                ),
                listOf(
                    com.allnetworktools.data.nfc.TransportEvent(d.atTime(18, 5).minusDays(1), com.allnetworktools.data.nfc.TransportMode.Bus, com.allnetworktools.data.nfc.TransportEventKind.TransferEntry, 91, "4321", null, 2),
                    com.allnetworktools.data.nfc.TransportEvent(d.atTime(8, 41).minusDays(1), com.allnetworktools.data.nfc.TransportMode.Metro, com.allnetworktools.data.nfc.TransportEventKind.Entry, 14, "6/3", null, 1),
                    com.allnetworktools.data.nfc.TransportEvent(d.atTime(8, 12).minusDays(2), com.allnetworktools.data.nfc.TransportMode.Train, com.allnetworktools.data.nfc.TransportEventKind.Exit, null, "21/9", null, 1, special = true),
                ),
            ),
        )
    }
    @Test fun nfcShare() = shot("X7_nfc_share", nav = NavState(Network.Nfc, Page.ToolPage(Tool.NfcShare)))
    @Test fun nfcSharing() = shot("X7b_nfc_sharing", dark = true, nav = NavState(Network.Nfc, Page.ToolPage(Tool.NfcShare))) { vm ->
        vm.tools.nfc.share(com.allnetworktools.data.nfc.Ndef.build(com.allnetworktools.data.nfc.NdefContent.Wifi("Maison", "motdepasse", com.allnetworktools.data.nfc.WifiAuth.Wpa2)))
    }
    @Test fun nfcTransportIdle() = shot("X5b_nfc_transport_idle", dark = true, nav = NavState(Network.Nfc, Page.ToolPage(Tool.NfcTransport)))
    @Test fun cellCoverageIdle() = shot("X4b_cell_coverage_idle", nav = NavState(Network.Cellular, Page.ToolPage(Tool.CellCoverage))) { vm ->
        vm.tools.cellCoverage.support = com.allnetworktools.ui.pages.wifi.ArSupport(com.google.ar.core.ArCoreApk.Availability.UNSUPPORTED_DEVICE_NOT_CAPABLE, tofCamera = false)
    }
    @Test fun cellCoverageWalk() = shot("X4_cell_coverage", dark = true, nav = NavState(Network.Cellular, Page.ToolPage(Tool.CellCoverage))) { vm ->
        val c = vm.tools.cellCoverage
        c.support = com.allnetworktools.ui.pages.wifi.ArSupport(com.google.ar.core.ArCoreApk.Availability.SUPPORTED_INSTALLED, tofCamera = false)
        val k = com.allnetworktools.data.CellScale
        // Near the window, then deeper into the flat where the walls eat the 4G.
        val walk = (0..14).map { com.allnetworktools.data.CoverageSample(it * 0.4f, 0f, k.toWifi(-84 - it), "LTE", it * 1000L, raw = -84 - it) } +
            (1..10).map { com.allnetworktools.data.CoverageSample(5.6f, -it * 0.4f, k.toWifi(-100 - it * 2), "LTE", 20_000L + it * 1000L, raw = -100 - it * 2) }
        c.samples.addAll(walk)
    }
    @Test fun gnssIntegrity() = shot("75_gnss_integrity", nav = NavState(Network.Gnss, Page.ToolPage(Tool.GnssIntegrity)))
    @Test fun gnssCompass() = shot("77_gnss_compass", nav = NavState(Network.Gnss, Page.ToolPage(Tool.CompassCheck)))
    @Test fun gnssClock() = shot("78_gnss_clock", nav = NavState(Network.Gnss, Page.ToolPage(Tool.GnssClock)))
    @Test fun gnssSkyMask() = shot("79_gnss_sky_mask", nav = NavState(Network.Gnss, Page.ToolPage(Tool.SkyMask))) { vm ->
        val fake = (0 until 40).map { k ->
            (0 until 24).map { i ->
                val az = (i * 15f + k) % 360
                val el = 12f + (i * 7 % 70)
                // A building to the north-east: everything low between 20° and 110° is weak or lost.
                val cn0 = if (az in 20f..110f && el < 45f) (if (i % 3 == 0) 18f else 0f) else 30f + el / 5
                com.allnetworktools.data.Satellite(com.allnetworktools.data.Constellation.GPS, i + 1, cn0, el, az, cn0 > 25, null)
            }
        }
        fake.forEach { vm.tools.skyMask.mask.feed(it) }
        vm.tools.skyMask.version++
    }
    /** Ten minutes up a hill: GNSS altitude wanders around the barometer pinned to it. */
    @Test fun gnssAltitude() = shot("79b_gnss_altitude", nav = NavState(Network.Gnss, Page.ToolPage(Tool.Altitude))) { vm -> altitudeWalk(vm) }
    @Test fun gnssAltitudeDark() = shot("79c_gnss_altitude_dark", dark = true, nav = NavState(Network.Gnss, Page.ToolPage(Tool.Altitude))) { vm -> altitudeWalk(vm) }
    private fun altitudeWalk(vm: MainViewModel) {
        org.robolectric.Shadows.shadowOf(app.getSystemService(android.hardware.SensorManager::class.java))
            .addSensor(org.robolectric.shadows.ShadowSensor.newInstance(android.hardware.Sensor.TYPE_PRESSURE))
        val c = vm.tools.altitude
        val rnd = java.util.Random(3)
        var gnss = 0.0
        for (i in 0..600) {
            val t = 1_000_000L + i * 1000L
            val h = 148.0 + 22.0 * (1 - kotlin.math.cos(Math.PI * i / 600)) / 2
            c.check.pressure(t, 1016.4 * Math.pow(1 - h / 44_330.0, 5.255) + rnd.nextGaussian() * 0.01)
            gnss = h + 3.5 * rnd.nextGaussian() + 3 * kotlin.math.sin(i / 45.0)
            c.check.fix(t, gnss, 6.0)
        }
        c.seaLevelM = gnss
        c.ellipsoidM = gnss + 47.6
        c.source = com.allnetworktools.ui.pages.gnss.SeaLevelSource.Android
        c.verticalAccuracyM = 6.0
        c.version++
    }

    /** Galileo OSNMA after a few minutes outdoors: every link of the chain checked, satellites vouched for. */
    @Test fun gnssOsnma() = shot("79d_gnss_osnma", nav = NavState(Network.Gnss, Page.ToolPage(Tool.GalileoAuth))) { vm -> vm.tools.osnma.report = osnmaReport(false) }
    /** The same with a spoofer moving E11: its tags fail. */
    @Test fun gnssOsnmaSpoofed() = shot("79e_gnss_osnma_spoofed", dark = true, nav = NavState(Network.Gnss, Page.ToolPage(Tool.GalileoAuth))) { vm -> vm.tools.osnma.report = osnmaReport(true) }
    private fun osnmaReport(spoofed: Boolean): com.allnetworktools.data.osnma.OsnmaReport {
        val gst = com.allnetworktools.data.osnma.Gst(1395, 4 * 86_400 + 10 * 3600 + 23 * 60 + 30)
        fun sat(id: Int, osnma: Boolean, nav: Int, time: Int, fails: Int, by: Set<Int>) =
            com.allnetworktools.data.osnma.OsnmaSat(id, osnma, nav, time, fails, if (nav + time > 0) gst else null, by)
        return com.allnetworktools.data.osnma.OsnmaReport(
            pages = 1843, gst = gst + 11, clockOffsetS = 0.4, clockChecked = true, nmaStatus = com.allnetworktools.data.osnma.NmaStatus.Operational, chainId = 1,
            chainStatus = com.allnetworktools.data.osnma.ChainStatus.Nominal, publicKeyId = 2, krootBlocks = 8, krootTotal = 8, krootVerified = true,
            keySize = 128, tagSize = 40, maclt = 34, keysOk = 214, lastKey = gst, tagsOk = 1032, tagsFailed = if (spoofed) 17 else 0,
            satellites = listOf(
                sat(2, true, 41, 6, 0, setOf(2, 7, 30)), sat(7, true, 38, 5, 0, setOf(7, 2)),
                if (spoofed) sat(11, true, 0, 4, 17, emptySet()) else sat(11, true, 36, 5, 0, setOf(11, 30)),
                sat(19, false, 12, 0, 0, setOf(2, 30)), sat(30, true, 40, 6, 0, setOf(30, 7, 11)), sat(36, true, 0, 0, 0, emptySet()),
            ),
        )
    }

    @Test fun speedEmpty() = shot("71_speed_empty", nav = tool(Tool.Speed)) { vm ->
        vm.tools.speed.client = SpeedFake.client
    }
    /** Mid-download: the live speed, the server picked, the progress. */
    @Test fun speedRunning() = shot("71b_speed_running", nav = tool(Tool.Speed)) { vm ->
        val c = vm.tools.speed
        c.client = SpeedFake.client
        val f = SpeedFake.finished()
        c.snap = f.copy(
            stage = com.allnetworktools.data.net.SpeedStage.Download, progress = 0.38f, scores = null,
            downSamples = f.downSamples.take(60), download = 812e6, upload = null, upSamples = emptyList(), upLoadedPoints = emptyList(),
        )
        c.phase = Phase.Running
    }
    @Test fun speedResults() = shot("72_speed_results", nav = tool(Tool.Speed)) { vm ->
        val c = vm.tools.speed
        c.client = SpeedFake.client
        c.snap = SpeedFake.finished()
        c.measuredAt = 1_792_485_000_000
        c.phase = Phase.Results
    }
    @Test fun pingDark() = shot("73_ping_dark", dark = true, nav = tool(Tool.Ping)) { vm ->
        vm.tools.ping.resolved = "one.one.one.one"
        vm.tools.ping.results.addAll(listOf(13.2f, 12.8f, 15.1f, null, 13.6f))
        vm.tools.ping.phase = Phase.Running
    }

    private fun bt(t: Tool, arg: String? = null) = NavState(Network.Bluetooth, Page.ToolPage(t, arg))

    private fun fakeGatt(vm: MainViewModel) {
        val c = vm.tools.gatt
        c.address = "F4:0E:11:A2:3C:9B"
        fun ch(svc: Int, n: Int, props: Int) = GattCharUi("$svc/$n", GattNames.uuid(n), props)
        c.services.addAll(
            listOf(
                GattServiceUi(GattNames.uuid(0x1800), listOf(ch(0x1800, 0x2A00, 2), ch(0x1800, 0x2A01, 2))),
                GattServiceUi(GattNames.uuid(0x180F), listOf(ch(0x180F, 0x2A19, 2 or 16))),
                GattServiceUi(GattNames.uuid(0x180D), listOf(ch(0x180D, 0x2A37, 16), ch(0x180D, 0x2A38, 2))),
                GattServiceUi(GattNames.uuid(0x180A), listOf(ch(0x180A, 0x2A29, 2), ch(0x180A, 0x2A26, 2))),
            ),
        )
        c.values["${0x180F}/${0x2A19}"] = byteArrayOf(80)
        c.values["${0x180D}/${0x2A37}"] = byteArrayOf(0, 72)
        c.values["${0x180D}/${0x2A38}"] = byteArrayOf(2)
        c.notifying["${0x180D}/${0x2A37}"] = true
        c.expanded[GattNames.uuid(0x180F)] = true
        c.expanded[GattNames.uuid(0x180D)] = true
        c.log.add(NotifyLine(1_700_000_000_000, GattNames.uuid(0x2A37), byteArrayOf(0, 72)))
        c.log.add(NotifyLine(1_700_000_000_000, GattNames.uuid(0x2A37), byteArrayOf(0, 71)))
        c.mtu = 247; c.phy = 2; c.elapsedS = 1.8f
        c.conn = GattConn.Connected
        c.phase = Phase.Results
    }

    @Test fun gattIdle() = shot("80_gatt_idle", nav = bt(Tool.Gatt, "F4:0E:11:A2:3C:9B")) { it.tools.gatt.address = "F4:0E:11:A2:3C:9B" }
    @Test fun gattRunning() = shot("81_gatt_running", nav = bt(Tool.Gatt, "F4:0E:11:A2:3C:9B")) { vm ->
        vm.tools.gatt.address = "F4:0E:11:A2:3C:9B"
        vm.tools.gatt.mtu = 247; vm.tools.gatt.step = 2
        vm.tools.gatt.conn = GattConn.Connecting; vm.tools.gatt.phase = Phase.Running
    }
    @Test fun gattResults() = shot("82_gatt_results", nav = bt(Tool.Gatt, "F4:0E:11:A2:3C:9B"), setup = ::fakeGatt)
    @Test fun gattError() = shot("83_gatt_error", nav = bt(Tool.Gatt, "F4:0E:11:A2:3C:9B")) { vm ->
        vm.tools.gatt.address = "F4:0E:11:A2:3C:9B"
        vm.tools.gatt.error = GattNames.status(133)
        vm.tools.gatt.conn = GattConn.Lost; vm.tools.gatt.phase = Phase.Error
    }
    @Test fun paired() = shot("84_paired", nav = bt(Tool.Paired, "F4:0E:11:A2:3C:9B"))
    @Test fun pairedOff() = shot("85_paired_off", nav = bt(Tool.Paired, "aa"))
    @Test fun trackerIdle() = shot("86_tracker_idle", nav = bt(Tool.Tracker))
    @Test fun trackerRunning() = shot("87_tracker_running", nav = bt(Tool.Tracker)) { vm ->
        val c = vm.tools.tracker
        c.follow(BleDevice("70:99:1C:5B:E2:40", "JBL Flip 6", -61, null, BleKind.Audio, "Harman", true, 0))
        c.history.addAll(listOf(-82f, -80f, -79f, -77f, -76f, -74f, -73f, -72f, -70f, -68f, -66f, -65f, -63f, -62f, -61f))
        c.rssi = -61f; c.trend = 1
    }
    @Test fun trackerHotDark() = shot("88_tracker_found_dark", dark = true, nav = bt(Tool.Tracker)) { vm ->
        val c = vm.tools.tracker
        c.follow(BleDevice("E6:43:9A:0C:71:D8", "Tile Mate", -48, null, BleKind.Tag, "Tile", false, 0))
        c.history.addAll(listOf(-70f, -66f, -62f, -58f, -55f, -52f, -49f, -48f))
        c.rssi = -48f
    }

    private fun cellTool(t: Tool, arg: String? = null) = NavState(Network.Cellular, Page.ToolPage(t, arg))
    private fun gnssTool(t: Tool) = NavState(Network.Gnss, Page.ToolPage(t))

    @Test fun cellDetail() = shot("96_cell_detail", nav = cellTool(Tool.CellDetail, "serving"))

    /** A carrier that adds the phone number to web requests, goes through a proxy and rewrites unknown names. */
    private val nosyCarrier = com.allnetworktools.data.net.CarrierResult(
        true, listOf("X-MSISDN" to "33612345678", "Via" to "1.1 wap.orange.fr"), proxy = listOf("Via: 1.1 wap.orange.fr"),
        contentChanged = false, dns = com.allnetworktools.data.DnsVerdict("92.242.132.24", emptyList()), tls = com.allnetworktools.data.TlsVerdict(null),
        privateDns = false, localIp = "10.164.22.7", exitIp = "92.184.105.31",
    )

    @Test fun cellAudit() = shot("M1_cell_audit", nav = cellTool(Tool.CellAudit)) { vm -> vm.tools.cellAudit.setForTest(nosyCarrier) }
    @Test fun cellAuditCarrier() = shot("M2_cell_audit_carrier", nav = cellTool(Tool.CellAudit), scrollTo = 1500) { vm -> vm.tools.cellAudit.setForTest(nosyCarrier) }
    @Test fun fakeCellsSimSwap() {
        val hub = com.allnetworktools.data.CellWatchHub
        try {
            shot("M3_fake_cells_sim_swap", nav = cellTool(Tool.FakeCells)) {
                val now = System.currentTimeMillis()
                val cell = "LTE · 208-01 · TAC 36104 · ID 2351872017"
                hub.clear()
                hub.update(
                    null,
                    listOf(
                        com.allnetworktools.data.CellAnomaly(com.allnetworktools.data.CellAnomalyKind.Femtocell, now - 3_600_000, "LTE · 208-01 · TAC 36104 · ID 81920", "CSG 4242"),
                        com.allnetworktools.data.CellAnomaly(com.allnetworktools.data.CellAnomalyKind.Jamming, now - 1_200_000, cell, "RSRQ -10 → -19 dB · SINR 14 → -3 dB · GNSS"),
                        com.allnetworktools.data.CellAnomaly(com.allnetworktools.data.CellAnomalyKind.LineCut, now - 60_000, cell, "-92 dBm · 3 min"),
                    ),
                )
            }
        } finally {
            hub.clear()
            hub.setRunning(false)
        }
    }
    @Test fun positionCompare() = shot("97_position_compare", nav = gnssTool(Tool.PositionCompare))
    @Test fun positionCompareDark() = shot("98_position_compare_dark", dark = true, nav = gnssTool(Tool.PositionCompare))
    @Test fun sky() = shot("A0_gnss_sky", nav = gnssTool(Tool.Sky))
    @Test fun skyMap() = shot("A1_gnss_sky_map", nav = gnssTool(Tool.Sky)) { it.tools.skyView.value = com.allnetworktools.ui.pages.gnss.SkyView.Map }
    @Test fun skyMapDark() = shot("A2_gnss_sky_map_dark", dark = true, nav = gnssTool(Tool.Sky)) { it.tools.skyView.value = com.allnetworktools.ui.pages.gnss.SkyView.Map }
    /** The globe after two double taps: four times closer, the button to bring the whole globe back in the corner. */
    @Test fun skyMapZoomed() {
        shot("A3_gnss_sky_map_zoom", nav = gnssTool(Tool.Sky)) { it.tools.skyView.value = com.allnetworktools.ui.pages.gnss.SkyView.Map }
        repeat(2) {
            compose.onNode(androidx.compose.ui.test.hasTestTag("globe")).performTouchInput { doubleClick(center) }
            repeat(10) {
                compose.mainClock.advanceTimeBy(100)
                org.robolectric.shadows.ShadowLooper.idleMainLooper(100, java.util.concurrent.TimeUnit.MILLISECONDS)
            }
        }
        val bitmap = compose.onRoot().captureToImage().asAndroidBitmap()
        val dir = File(System.getProperty("screenshots.dir") ?: "build/screenshots").apply { mkdirs() }
        File(dir, "A3_gnss_sky_map_zoom.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    @Test fun bleFiltered() = shot("B0_ble_filtered", nav = bt(Tool.BleScan)) { vm ->
        vm.tools.bleFilter.exclude = setOf(com.allnetworktools.data.BleVendor.Apple)
        vm.tools.bleFilter.minRssi = -80
        vm.tools.bleFilter.nameMode = com.allnetworktools.ui.pages.bt.NameMode.Named
    }
    @Test fun bleFilterSheet() = shot("B1_ble_filter_sheet", nav = bt(Tool.BleScan)) { vm ->
        vm.tools.bleFilter.raw = "0xFF4C00"
        vm.tools.bleFilter.include = setOf(com.allnetworktools.data.BleVendor.Google)
        vm.tools.bleFilter.sheetOpen = true
    }
    @Test fun whois() = shot("B4_whois", nav = tool(Tool.Whois)) { vm ->
        val c = vm.tools.whois
        c.query = "google.com"
        c.result = com.allnetworktools.data.net.WhoisResult(
            "google.com", false,
            listOf(
                com.allnetworktools.data.net.WhoisHop("whois.iana.org", "refer: whois.verisign-grs.com"),
                com.allnetworktools.data.net.WhoisHop(
                    "whois.markmonitor.com",
                    "Domain Name: google.com\nRegistrar: MarkMonitor, Inc.\nCreation Date: 1997-09-15T07:00:00+0000\nRegistrar Registration Expiration Date: 2028-09-13T07:00:00+0000\nUpdated Date: 2024-08-02T02:17:33+0000\nRegistrant Organization: Google LLC\nRegistrant Country: US\nName Server: ns1.google.com\nName Server: ns2.google.com\nDomain Status: clientUpdateProhibited (https://www.icann.org/epp#clientUpdateProhibited)\nDNSSEC: unsigned",
                ),
            ),
        )
        c.phase = com.allnetworktools.ui.tools.Phase.Results
    }

    @Test fun bleIdentifiedUnnamed() = shot("B7_ble_identity_airpods", nav = bt(Tool.Gatt, "D3:11:6C:0A:52:9E"))
    @Test fun bleIdentifiedUnknown() = shot("B8_ble_identity_unknown", nav = bt(Tool.Gatt, "7E:03:5B:99:AC:40"))
    @Test fun bleIdentifyRunning() = shot("B9_ble_identify_running", nav = bt(Tool.BleScan)) { vm ->
        val c = vm.tools.bleIdentify
        c.running = true; c.total = 6; c.done = 2; c.current = "Appareil inconnu"
    }

    @Test fun wifiRoaming() = shot("C0_wifi_roaming", nav = NavState(Network.Wifi, Page.Dashboard)) { vm ->
        val now = System.currentTimeMillis()
        vm.setRoamsForTest(
            listOf(
                com.allnetworktools.RoamEvent(now - 40_000, "Freebox-7A2C", "a4:3e:51:7c:2a:9f", "a4:3e:51:7c:30:11", 5180, 5500, -71, -52, 1_820_000),
                com.allnetworktools.RoamEvent(now - 1_900_000, "Freebox-7A2C", "a4:3e:51:7c:30:11", "a4:3e:51:7c:2a:9e", 2437, 5180, -78, -55, 640_000),
            ),
        )
    }

    @Test fun btTools() = shot("D0_bt_tools", nav = NavState(Network.Bluetooth, Page.Tools))
    @Test fun cellTools() = shot("D1_cell_tools", nav = NavState(Network.Cellular, Page.Tools))

    /** A tag heard [secondsAgo] seconds ago, its signal over the last [readings] seconds around [rssi]. */
    private fun tag(address: String, hex: String, rssi: Int, readings: Int = 60, secondsAgo: Int = 0): com.allnetworktools.ui.pages.bt.TrackerCandidate {
        val ads = com.allnetworktools.data.Ad.parseHex(hex)
        val sig = com.allnetworktools.data.TrackerDetect.classify(ads)!!
        val now = System.currentTimeMillis() - secondsAgo * 1000L
        return com.allnetworktools.ui.pages.bt.TrackerCandidate(address, sig).apply {
            device = BleDevice.from(address, null, rssi, null, false, now, ads)
            lastHeardMs = now
            firstHeardMs = now - readings * 1000L
            repeat(readings) { i -> sightings += com.allnetworktools.data.Sighting(firstHeardMs + i * 1000L, rssi - 14 + (i * 14 / readings) + (i % 3)) }
        }
    }

    @Test fun unknownTrackers() = shot("D4_unknown_trackers", nav = bt(Tool.UnknownTrackers)) { vm ->
        vm.tools.unknownTrackers.setForTest(
            listOf(
                tag("F2:6B:91:0C:3A:58", "1EFF4C00121910" + "5A".repeat(22) + "0201", -61, 90),
                tag("C4:07:3B:E2:19:A0", "02010403025AFD17165AFD12C24A037F21348D05197CC6BE000000ED90DFA7", -79, 70),
                tag("E8:12:77:40:BC:03", "07FF4C0012022400", -70, 50),
                tag("D1:5E:02:9A:44:7C", "07FF4C0012020000", -88, 30),
                tag("CF:33:10:8B:21:E6", "0303EDFE", -93, 10),
                // Gone for a minute: not listed any more.
                tag("DA:00:11:22:33:44", "07FF4C0012020000", -80, 10, secondsAgo = 60),
            ),
        )
    }
    @Test fun trackerDetail() = shot("D4b_tracker_detail", nav = NavState(Network.Bluetooth, Page.ToolPage(Tool.TrackerDetail, "F2:6B:91:0C:3A:58"))) { vm ->
        vm.tools.unknownTrackers.setForTest(listOf(tag("F2:6B:91:0C:3A:58", "1EFF4C00121910" + "5A".repeat(22) + "0201", -61, 90)))
    }
    /** Every tag drawing, large on light and dark tiles and at list size, to check them by eye. */
    @Test fun trackerArtGallery() {
        compose.setContent {
            androidx.compose.foundation.layout.Column(androidx.compose.ui.Modifier.background(androidx.compose.ui.graphics.Color.White)) {
                listOf(androidx.compose.ui.graphics.Color(0xFFDAE2FF), androidx.compose.ui.graphics.Color(0xFFB3261E), androidx.compose.ui.graphics.Color(0xFF1B1B1F)).forEach { bg ->
                    androidx.compose.foundation.layout.Row {
                        com.allnetworktools.data.TrackerKind.entries.forEach { k ->
                            com.allnetworktools.ui.pages.bt.TrackerBadge(k, bg, 68.dp, androidx.compose.foundation.shape.RoundedCornerShape(20.dp), 56.dp)
                        }
                    }
                }
                com.allnetworktools.ui.pages.bt.TrackerArt(com.allnetworktools.data.TrackerKind.AirTag, androidx.compose.ui.Modifier.size(300.dp))
                androidx.compose.foundation.layout.Row {
                    com.allnetworktools.data.TrackerKind.entries.forEach { k ->
                        com.allnetworktools.ui.pages.bt.TrackerBadge(k, androidx.compose.ui.graphics.Color(0xFFDAE2FF), 44.dp, androidx.compose.foundation.shape.RoundedCornerShape(14.dp), 36.dp)
                    }
                }
            }
        }
        val bitmap = compose.onRoot().captureToImage().asAndroidBitmap()
        val dir = File(System.getProperty("screenshots.dir") ?: "build/screenshots").apply { mkdirs() }
        File(dir, "D6_tracker_art.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
    private fun bleAuditSample(): List<com.allnetworktools.data.BleAuditReport> {
        val R_ = android.bluetooth.BluetoothGattCharacteristic.PROPERTY_READ
        val W = android.bluetooth.BluetoothGattCharacteristic.PROPERTY_WRITE
        val N = android.bluetooth.BluetoothGattCharacteristic.PROPERTY_NOTIFY
        val u = { s: String -> java.util.UUID.fromString(s) }
        val g = com.allnetworktools.data.GattNames::uuid
        val lampService = u("0000ffe5-0000-1000-8000-00805f9b34fb")
        val lamp = com.allnetworktools.data.BleAuditReport(
            "C3:7A:19:E1:C2:05", "LED Strip", -58, com.allnetworktools.data.BleAddrKind.Static, null, 0x0211, connected = true,
            services = listOf(g(0x1800), g(0x180A), lampService, u("00010203-0405-0607-0809-0a0b0c0d1912")),
            chars = listOf(
                com.allnetworktools.data.GattChar(g(0x1800), g(0x2A00), R_ or W, com.allnetworktools.data.GattAccess.Open, "LED Strip".toByteArray(), com.allnetworktools.data.GattAccess.Open),
                com.allnetworktools.data.GattChar(g(0x180A), g(0x2A29), R_, com.allnetworktools.data.GattAccess.Open, "Telink".toByteArray()),
                com.allnetworktools.data.GattChar(g(0x180A), g(0x2A26), R_, com.allnetworktools.data.GattAccess.Open, "V1.0.3".toByteArray()),
                com.allnetworktools.data.GattChar(lampService, u("0000ffe9-0000-1000-8000-00805f9b34fb"), R_ or W, com.allnetworktools.data.GattAccess.Open, byteArrayOf(0x56, 0xFF.toByte(), 0x40, 0x10, 0x00, 0xF0.toByte(), 0xAA.toByte()), com.allnetworktools.data.GattAccess.Open),
                com.allnetworktools.data.GattChar(u("00010203-0405-0607-0809-0a0b0c0d1912"), u("00010203-0405-0607-0809-0a0b0c0d2b12"), R_ or W, com.allnetworktools.data.GattAccess.Open, byteArrayOf(0)),
            ),
            info = com.allnetworktools.data.GattDeviceInfo(name = "LED Strip", manufacturer = "Telink", firmware = "V1.0.3"),
        )
        val band = com.allnetworktools.data.BleAuditReport(
            "D2:5F:88:31:AA:06", "Mi Smart Band 8", -79, com.allnetworktools.data.BleAddrKind.Static, null, null, connected = true,
            services = listOf(g(0x180D), g(0x180A), g(0xFEE0)),
            chars = listOf(
                com.allnetworktools.data.GattChar(g(0x180D), g(0x2A38), R_, com.allnetworktools.data.GattAccess.Open, byteArrayOf(2)),
                com.allnetworktools.data.GattChar(g(0x180D), g(0x2A37), N),
                com.allnetworktools.data.GattChar(g(0x180A), g(0x2A25), R_, com.allnetworktools.data.GattAccess.Open, "38412/00283771".toByteArray()),
                com.allnetworktools.data.GattChar(g(0xFEE0), g(0xFF0F), R_, com.allnetworktools.data.GattAccess.Protected),
            ),
            info = com.allnetworktools.data.GattDeviceInfo(manufacturer = "Xiaomi", model = "M2239B1", serial = "38412/00283771", firmware = "2.1.0.18"),
        )
        val buds = com.allnetworktools.data.BleAuditReport(
            "F4:0E:11:A2:3C:9B", "Pixel Buds Pro 2", -48, com.allnetworktools.data.BleAddrKind.Resolvable, null, null, connected = true, bonded = true,
            services = listOf(g(0x1800), g(0xFE2C)),
            chars = listOf(
                com.allnetworktools.data.GattChar(g(0x1800), g(0x2A00), R_, com.allnetworktools.data.GattAccess.Open, "Pixel Buds Pro 2".toByteArray()),
                com.allnetworktools.data.GattChar(g(0xFE2C), u("fe2c1234-8366-4814-8eb0-01de32100bea"), R_ or W, com.allnetworktools.data.GattAccess.Protected),
            ),
        )
        val speaker = com.allnetworktools.data.BleAuditReport("70:99:1C:5B:E2:40", "JBL Flip 6", -71, com.allnetworktools.data.BleAddrKind.Public, "Harman International", null, connected = false, error = "Erreur GATT 133")
        return listOf(lamp, band, buds, speaker)
    }

    @Test fun bleAudit() = shot("B10_ble_audit", nav = bt(Tool.BleAudit)) { vm ->
        vm.tools.bleAudit.setForTest(bleAuditSample())
        vm.tools.bleAudit.selected.add("E4:2B:34:7A:11:C0")
    }
    @Test fun bleAuditDetail() = shot("B11_ble_audit_detail", nav = bt(Tool.BleAuditDetail, "C3:7A:19:E1:C2:05")) { vm -> vm.tools.bleAudit.setForTest(bleAuditSample()) }
    @Test fun bleAuditDetailBand() = shot("B12_ble_audit_band", dark = true, nav = bt(Tool.BleAuditDetail, "D2:5F:88:31:AA:06")) { vm -> vm.tools.bleAudit.setForTest(bleAuditSample()) }
    @Test fun nearbyShare() { Scenario.sharing = true; shot("B18_nearby_share", nav = bt(Tool.NearbyShare)) }
    @Test fun nearbyShareNone() = shot("B19_nearby_share_none", dark = true, nav = bt(Tool.NearbyShare))
    @Test fun bleLeaks() { Scenario.bleLeaks = true; shot("B13_ble_leaks", nav = bt(Tool.BleLeaks)) }
    @Test fun bleLeakDetail() { Scenario.bleLeaks = true; shot("B14_ble_leak_detail", nav = bt(Tool.BleLeakDetail, "6C:5D:0E:91:42:A8")) }
    @Test fun bleLeakClassic() { Scenario.bleLeaks = true; shot("B15_ble_leak_classic", nav = bt(Tool.BleLeakDetail, "00:1E:AE:4D:21:9C")) }
    @Test fun pairedAccessCar() = shot("B17_paired_access_car", nav = bt(Tool.Paired, "cc"), scrollTo = 500)
    @Test fun bleAuditPdf() {
        val dir = java.io.File("build/screenshots").apply { mkdirs() }
        com.allnetworktools.data.AuditReport.pages(com.allnetworktools.data.AuditReport.bluetooth(bleAuditSample(), emptyMap(), 1_764_000_000_000)).forEachIndexed { i, bmp ->
            java.io.File(dir, "R3_bluetooth_report_${i + 1}.png").outputStream().use { bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
        }
    }
    @Test fun unknownTrackersEmpty() = shot("D5_unknown_trackers_empty", dark = true, nav = bt(Tool.UnknownTrackers)) { vm ->
        Scenario.bleEmpty = true
        vm.tools.unknownTrackers.setForTest(emptyList())
    }
    private val auditConn = com.allnetworktools.data.WifiConnection("Freebox-7A2C", "a4:3e:51:7c:2a:9f", -54, 5180, null, null, 6, "WPA3-Personnel (SAE)", "192.168.1.42", 24, "192.168.1.254", emptyList(), null, null, com.allnetworktools.data.NearbyProtection.Wpa3)

    private fun wifiAuditGroups(): List<com.allnetworktools.data.AuditGroup> {
        val link = com.allnetworktools.data.LinkSnapshot(true, "192.168.1.254", listOf("fe80::1", "fe80::8e97:eaff:fe12:3456"), listOf("192.168.1.254"), "192.168.1.254", false, null, true, false)
        val scan = listOf(
            com.allnetworktools.data.WifiAp("Freebox-7A2C", "a4:3e:51:7c:2a:9f", -54, 5180, 80, "WPA2/3", 6, 5210, "[RSN-SAE+PSK-CCMP][MFPC][WPS][ESS]"),
            com.allnetworktools.data.WifiAp("Freebox-7A2C", "02:1a:11:f0:33:01", -41, 2437, 20, "Ouvert", 4, 2437, "[ESS]"),
        )
        return com.allnetworktools.data.WifiAudit.groups(
            com.allnetworktools.data.WifiAuditInput(
                auditConn, scan, link, setOf(80, 443), "192.168.1.254",
                com.allnetworktools.data.DnsVerdict(null, emptyList()), com.allnetworktools.data.TlsVerdict(null), true,
            ),
        )
    }

    @Test fun wifiAudit() = shot("E0_wifi_audit", nav = tool(Tool.WifiAudit)) { vm ->
        vm.tools.wifiAudit.setForTest(wifiAuditGroups(), "Freebox-7A2C")
    }
    @Test fun wifiAuditDark() = shot("E1_wifi_audit_dark", dark = true, nav = tool(Tool.WifiAudit), scrollTo = 1400) { vm ->
        vm.tools.wifiAudit.setForTest(
            wifiAuditGroups(), "Freebox-7A2C",
            listOf(com.allnetworktools.data.MitmEvent(System.currentTimeMillis() - 95_000, com.allnetworktools.data.CheckLevel.Bad, "Le premier routeur a changé : 192.168.1.254 → 192.168.1.37")),
        )
    }

    private fun deviceAuditSample(): Pair<List<com.allnetworktools.data.net.DeviceReport>, Map<String, com.allnetworktools.data.net.ProductVulns>> {
        val box = com.allnetworktools.data.net.LanDevice("192.168.1.254", hostname = "freebox.lan", isGateway = true, openPorts = setOf(53, 80, 443))
        val nas = com.allnetworktools.data.net.LanDevice("192.168.1.20", mdnsName = "NAS-Salon", services = setOf("_smb._tcp"), openPorts = setOf(22, 445, 5000))
        val cam = com.allnetworktools.data.net.LanDevice("192.168.1.31", hostname = "ipcam-entree", openPorts = setOf(80, 554))
        val pi = com.allnetworktools.data.net.LanDevice("192.168.1.40", mdnsName = "raspberrypi", openPorts = setOf(22, 1883))
        val ssh = com.allnetworktools.data.net.Fingerprint.ssh("SSH-2.0-OpenSSH_8.2p1 Ubuntu-4ubuntu0.5")!!
        val dnsmasq = com.allnetworktools.data.net.Fingerprint.dns("dnsmasq-2.80")!!
        val boa = com.allnetworktools.data.net.Fingerprint.web("Boa/0.94.14rc21").first()
        val bad = com.allnetworktools.data.CheckLevel.Bad
        fun f(level: com.allnetworktools.data.CheckLevel, t: Int, d: Int, fix: Int) = com.allnetworktools.data.SecCheck(level, com.allnetworktools.util.S(t), com.allnetworktools.util.S(d), com.allnetworktools.util.S(fix))
        val reports = listOf(
            com.allnetworktools.data.net.DeviceReport(
                box, listOf(
                    com.allnetworktools.data.net.ServiceResult(53, "domain", "dnsmasq-2.80", listOf(dnsmasq)),
                    com.allnetworktools.data.net.ServiceResult(80, "http", "HTTP 200 OK", title = "Freebox OS"),
                    com.allnetworktools.data.net.ServiceResult(443, "https", "HTTP 200 OK", title = "Freebox OS"),
                ),
                com.allnetworktools.data.net.UpnpInfo("Freebox Server", "Free", "Freebox Server", "v7"), done = true,
            ),
            com.allnetworktools.data.net.DeviceReport(
                cam, listOf(
                    com.allnetworktools.data.net.ServiceResult(80, "http", "Boa/0.94.14rc21 · HTTP 401 Unauthorized", listOf(boa), title = "IPCAM"),
                    com.allnetworktools.data.net.ServiceResult(
                        554, "rtsp", "Hipcam RealServer/V1.0",
                        findings = listOf(com.allnetworktools.data.SecCheck(bad, com.allnetworktools.util.S(R.string.da_rtsp_open_title), com.allnetworktools.util.S(R.string.da_rtsp_open_detail, "rtsp://192.168.1.31:554/11"), com.allnetworktools.util.S(R.string.da_rtsp_open_fix))),
                    ),
                ),
                com.allnetworktools.data.net.UpnpInfo("IPCAM", "TP-Link", "Tapo C200", "2.0"),
                done = true,
                forwards = listOf(com.allnetworktools.data.net.PortMapping("TCP", 8554, "192.168.1.31", 554, "IPCam RTSP", true, 0)),
            ),
            com.allnetworktools.data.net.DeviceReport(
                nas, listOf(
                    com.allnetworktools.data.net.ServiceResult(22, "ssh", "SSH-2.0-OpenSSH_8.2p1 Ubuntu-4ubuntu0.5", listOf(ssh), system = "Ubuntu"),
                    com.allnetworktools.data.net.ServiceResult(445, "smb", "SMB 1, 2, 3", findings = listOf(f(bad, R.string.da_smb1_title, R.string.da_smb1_detail, R.string.da_smb1_fix))),
                    com.allnetworktools.data.net.ServiceResult(5000, "http", "nginx · HTTP 200 OK", title = "Synology DiskStation"),
                ),
                done = true,
            ),
            com.allnetworktools.data.net.DeviceReport(
                pi, listOf(
                    com.allnetworktools.data.net.ServiceResult(
                        22, "ssh", "SSH-2.0-OpenSSH_8.2p1 Raspbian-10+deb11u1", listOf(ssh),
                        listOf(f(com.allnetworktools.data.CheckLevel.Warn, R.string.da_terrapin_title, R.string.da_terrapin_detail, R.string.da_terrapin_fix)),
                        system = "Raspberry Pi OS",
                        ssh = com.allnetworktools.data.net.SshAlgos(listOf("curve25519-sha256"), listOf("ssh-ed25519"), listOf("chacha20-poly1305@openssh.com", "aes128-ctr"), listOf("hmac-sha2-256-etm@openssh.com")),
                    ),
                    com.allnetworktools.data.net.ServiceResult(1883, "mqtt", findings = listOf(f(bad, R.string.da_mqtt_open_title, R.string.da_mqtt_open_detail, R.string.da_mqtt_open_fix))),
                ),
                done = true,
            ),
        )
        fun cve(id: String, score: Double, sev: com.allnetworktools.data.net.Severity, kev: Boolean, fixed: String?, text: String) =
            com.allnetworktools.data.net.Cve(id, score, sev, kev, text, fixed)
        val vulns = mapOf(
            ssh.key to com.allnetworktools.data.net.ProductVulns(ssh, listOf(
                cve("CVE-2026-123158", 8.1, com.allnetworktools.data.net.Severity.High, true, "10.6p2", "sshd in OpenSSH before 10.6p2 on Linux, when musl libc is used, allows remote code execution through a race in the signal handler."),
                cve("CVE-2023-48795", 5.9, com.allnetworktools.data.net.Severity.Medium, false, "9.6", "The SSH transport protocol with certain OpenSSH extensions, found in OpenSSH before 9.6, allows remote attackers to bypass integrity checks such that some packets are omitted from the extension negotiation message (Terrapin)."),
                cve("CVE-2023-38408", 9.8, com.allnetworktools.data.net.Severity.Critical, false, "9.3p2", "The PKCS#11 feature in ssh-agent in OpenSSH before 9.3p2 has an insufficiently trustworthy search path, leading to remote code execution if an agent is forwarded to an attacker-controlled system."),
                cve("CVE-2021-41617", 7.0, com.allnetworktools.data.net.Severity.High, false, "8.8", "sshd in OpenSSH 6.2 through 8.x before 8.8, when certain non-default configurations are used, allows privilege escalation."),
                cve("CVE-2021-36368", 3.7, com.allnetworktools.data.net.Severity.Low, false, "8.9", "An issue was discovered in OpenSSH before 8.9. If a client is using public-key authentication with agent forwarding but without -oLogLevel=verbose…"),
            )),
            dnsmasq.key to com.allnetworktools.data.net.ProductVulns(dnsmasq, listOf(
                cve("CVE-2020-25681", 8.1, com.allnetworktools.data.net.Severity.High, false, "2.83", "A flaw was found in dnsmasq before version 2.83. A heap-based buffer overflow was discovered in the way RRSets are sorted before validating with DNSSEC data (DNSpooq)."),
                cve("CVE-2020-25686", 3.7, com.allnetworktools.data.net.Severity.Low, false, "2.83", "A flaw was found in dnsmasq before version 2.83. When receiving a query, dnsmasq does not check for an existing pending request for the same name (DNSpooq)."),
            )),
            boa.key to com.allnetworktools.data.net.ProductVulns(boa, listOf(
                cve("CVE-2017-9833", 7.5, com.allnetworktools.data.net.Severity.High, true, null, "/cgi-bin/wapopen in Boa 0.94.14rc21 allows the injection of \"../..\" using the FILECAMERA variable, allowing reading of arbitrary files."),
            )),
        )
        return reports to vulns
    }

    @Test fun vpnLeak() = shot("E6_vpn_leak", nav = tool(Tool.VpnLeak)) { vm ->
        vm.tools.vpnLeak.setForTest(
            com.allnetworktools.data.net.VpnLeakResult(
                true, "tun0", "185.65.134.10", "SE", "Mullvad VPN AB", "212.27.40.240", "Free SAS",
                "2a01:e0a:1f2:3b40::99", listOf("2a01:e0a:1f2:3b40::5"), null, null,
            ),
        )
    }

    @Test fun deviceAuditPick() = shot("E2_device_audit_pick", nav = tool(Tool.DeviceAudit)) { vm ->
        val (r, _) = deviceAuditSample()
        vm.tools.deviceAudit.setPickingForTest(r.map { com.allnetworktools.data.net.DeviceReport(it.device) }, "192.168.1.0/24")
    }
    @Test fun deviceAudit() = shot("E2_device_audit", nav = tool(Tool.DeviceAudit)) { vm ->
        val (r, v) = deviceAuditSample()
        vm.tools.deviceAudit.setForTest(r, v, "192.168.1.0/24")
    }
    /** The exported reports' pages, as the PDF lays them out: build/screenshots/R*_report_N.png. */
    @Test fun pdfReports() {
        val (r, v) = deviceAuditSample()
        val dir = java.io.File("build/screenshots").apply { mkdirs() }
        val reports = mapOf(
            "R1_devices_report" to com.allnetworktools.data.AuditReport.devices(r, v, "192.168.1.0/24", 1_764_000_000_000),
            "R2_wifi_report" to com.allnetworktools.data.AuditReport.wifi(wifiAuditGroups(), "Freebox-7A2C", emptyList(), 1_764_000_000_000),
        )
        reports.forEach { (name, blocks) ->
            com.allnetworktools.data.AuditReport.pages(blocks).forEachIndexed { i, bmp ->
                java.io.File(dir, "${name}_${i + 1}.png").outputStream().use { bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
            }
        }
    }
    @Test fun deviceAuditIntro() = shot("E3_device_audit_intro", dark = true, nav = tool(Tool.DeviceAudit))
    @Test fun deviceAuditDetail() = shot("E4_device_audit_detail", nav = NavState(Network.Wifi, Page.ToolPage(Tool.DeviceAuditDetail, "192.168.1.40"))) { vm ->
        val (r, v) = deviceAuditSample()
        vm.tools.deviceAudit.setForTest(r, v, "192.168.1.0/24")
    }
    @Test fun deviceAuditDetailCves() = shot("E5_device_audit_cves", dark = true, nav = NavState(Network.Wifi, Page.ToolPage(Tool.DeviceAuditDetail, "192.168.1.40")), scrollTo = 1500) { vm ->
        val (r, v) = deviceAuditSample()
        vm.tools.deviceAudit.setForTest(r, v, "192.168.1.0/24")
    }


    /** The search of the home screen: accents and case aside, on name, description and radio, names first. */
    @Test fun toolSearch() {
        val all = com.allnetworktools.ui.pages.allToolHits()
        assertTrue("every radio has tools", Network.entries.all { n -> all.any { it.network == n } })
        fun find(q: String) = com.allnetworktools.ui.pages.searchTools(all, q)
        assertTrue(find("   ").isEmpty())
        val censor = find("censure")
        assertTrue("Wi-Fi and mobile copies", censor.any { it.tool == Tool.Censor } && censor.any { it.tool == Tool.CellCensor })
        assertTrue("accents aside", find("METEO").isNotEmpty())
        assertEquals("names first", Tool.Spectrum, find("spectre").first().tool)
        assertTrue(find("zzzzqx").isEmpty())
        shot("02c_home_search") { }
        compose.onNodeWithContentDescription("Chercher un outil").performClick()
        compose.mainClock.advanceTimeBy(600)
        compose.onAllNodesWithContentDescription("Chercher un outil").onLast().performTextInput("ping")
    }
    /** The search window's content, drawn on its own: the test capture does not draw full-screen dialog windows. */
    @Test fun toolSearchScreen() {
        compose.mainClock.autoAdvance = false
        compose.setContent {
            com.allnetworktools.ui.theme.AntTheme(com.allnetworktools.data.AppSettings()) {
                com.allnetworktools.ui.home.ToolSearchContent({ _, _ -> }, {}, initialQuery = "sdr av")
            }
        }
        repeat(10) { compose.mainClock.advanceTimeBy(100); org.robolectric.shadows.ShadowLooper.idleMainLooper(100, java.util.concurrent.TimeUnit.MILLISECONDS) }
        val bitmap = compose.onRoot().captureToImage().asAndroidBitmap()
        val dir = File(System.getProperty("screenshots.dir") ?: "build/screenshots").apply { mkdirs() }
        File(dir, "02d_tool_search.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
    @Test fun airband() = shot("H22_airband", nav = NavState(Network.Sdr, Page.ToolPage(Tool.Airband))) { vm ->
        val now = System.currentTimeMillis()
        vm.tools.airband.setForTest(listOf(
            com.allnetworktools.data.sdr.AirChannel(120_350_000L, true, now - 60_000, now, 14_000, -38f, true),
            com.allnetworktools.data.sdr.AirChannel(121_008_333L, false, now - 50_000, now - 12_000, 6_000, -52f, false),
            com.allnetworktools.data.sdr.AirChannel(119_250_000L, false, now - 20_000, now - 3_000, 3_000, -61f, false),
        ))
    }
    @Test fun pmrAnalogueSignalling() = shot("H23_pmr_signalling", nav = NavState(Network.Sdr, Page.ToolPage(Tool.Pmr))) { vm ->
        val now = System.currentTimeMillis()
        vm.tools.pmr.setForTest(
            listOf(com.allnetworktools.ui.pages.sdr.PmrChannelState(3, 446_031_250L, 24.0, now, "MDC-1200", 88.5)),
            listOf(
                com.allnetworktools.ui.pages.sdr.PmrCall(now, 446_031_250L, false, null, false, 0x1777, null, 0, false, false, true, mdc = com.allnetworktools.data.sdr.Mdc1200.Message(0x01, 0x00, 0x1777)),
                com.allnetworktools.ui.pages.sdr.PmrCall(now - 8_000, 446_056_250L, false, null, false, null, null, 0, false, false, false, tones = "ZVEI1" to "12345"),
                com.allnetworktools.ui.pages.sdr.PmrCall(now - 20_000, 446_081_250L, false, null, false, null, null, 0, false, false, false, tones = "DTMF" to "1550#"),
                com.allnetworktools.ui.pages.sdr.PmrCall(now - 40_000, 446_031_250L, false, null, false, 0x4321, null, 0, true, false, false, mdc = com.allnetworktools.data.sdr.Mdc1200.Message(0x00, 0x80, 0x4321)),
            ),
        )
    }
    @Test fun spectrum() = shot("H5_spectrum", dark = true, nav = NavState(Network.Sdr, Page.ToolPage(Tool.Spectrum))) { vm ->
        // FM band: a few stations over a −95 dBFS floor.
        val stations = mapOf(120 to -38f, 260 to -52f, 410 to -30f, 590 to -61f, 700 to -44f, 905 to -49f)
        val db = FloatArray(1024) { i ->
            var v = -95f + ((i * 37) % 7) * 0.8f
            stations.forEach { (k, p) -> val d = (i - k) / 6f; v = maxOf(v, p - 12 * d * d) }
            v
        }
        vm.tools.spectrum.setForTest(db, 98_000_000L)
        // The marker on the strongest station: its bar under the spectrum, the analysis button lit.
        vm.tools.spectrum.markerHz = 97_005_000L
    }
    @Test fun signalConfirmed() = signalWindow("H5_signal_confirmed", false, com.allnetworktools.data.sdr.SignalProof.Proof("dmr", "CC 1 · TG 2081"))
    @Test fun signalGuessed() = signalWindow("H5_signal_guessed", true, null)
    private fun signalWindow(name: String, dark: Boolean, proof: com.allnetworktools.data.sdr.SignalProof.Proof?) =
        shot(name, dark = dark, nav = NavState(Network.Sdr, Page.ToolPage(Tool.Spectrum)), content = { vm ->
            val c = vm.tools.spectrum
            androidx.compose.foundation.layout.Box(androidx.compose.ui.Modifier.padding(20.dp)) {
                com.allnetworktools.ui.pages.sdr.SignalGuess(vm, c, c.spectrum, 0.5f, 439_500_000L, 439.5e6, 2e6)
            }
        }) { vm ->
            val c = vm.tools.spectrum
            c.setForTest(FloatArray(1024) { i -> val d = (i - 512) / 3f; maxOf(-96f + ((i * 37) % 7) * 0.8f, -52f - 6 * d * d) }, 439_500_000L)
            c.probe.setForTest(
                com.allnetworktools.ui.pages.sdr.SignalProbe.Found(
                    com.allnetworktools.data.sdr.SignalId.Measure(439_500_000L, 40f, 8_400.0, 1953.0, false),
                    com.allnetworktools.data.sdr.SignalTraits(true, 439.5e6, 8_400.0, 24.0, com.allnetworktools.data.sdr.SignalMod.Fsk, baud = 4800.0, levels = 4, deviationHz = 1944.0, burstMs = 27.5, everyMs = 60.0),
                    proof,
                ), 439_500_000L,
            )
        }
    @Test fun spectrumManualScale() = shot("H5_spectrum_scale", dark = true, nav = NavState(Network.Sdr, Page.ToolPage(Tool.Spectrum))) { vm ->
        // issue 33: a weak signal filling the view, the scale set by hand to the signal
        val db = FloatArray(1024) { i -> val d = (i - 512) / 20f; maxOf(-96f + ((i * 37) % 7) * 0.8f, -78f - 6 * d * d) }
        vm.tools.spectrum.setForTest(db, 145_500_000L)
        vm.tools.spectrum.fitScaleToSignal()
    }
    @Test fun spectrumSound() = shot("H5_spectrum_sound", dark = true, nav = NavState(Network.Sdr, Page.ToolPage(Tool.Spectrum))) { vm ->
        // issue 31: a 2 m station listened to in the analyser, its channel shaded, "NFM 16" on the spectrum
        val db = FloatArray(1024) { i -> val d = (i - 600) / 4f; maxOf(-96f + ((i * 37) % 7) * 0.8f, -52f - 6 * d * d) }
        val c = vm.tools.spectrum
        c.setForTest(db, 145_500_000L)
        c.markerHz = 145_500_000L + (600 - 512) * 10_000_000L / 1024
        c.chooseDemodMode(com.allnetworktools.data.sdr.ListenMode.Nfm, 145_500_000L)
    }
    @Test fun spectrumCw() = shot("H5_spectrum_cw", dark = true, nav = NavState(Network.Sdr, Page.ToolPage(Tool.Spectrum))) { vm ->
        // issue 42: a CW signal on 20 m listened to in the analyser, the Morse decoded in place of the peak
        val db = FloatArray(1024) { i -> val d = (i - 540) / 1.5f; maxOf(-96f + ((i * 37) % 7) * 0.8f, -48f - 8 * d * d) }
        val c = vm.tools.spectrum
        c.setForTest(db, 14_050_000L)
        c.markerHz = 14_050_000L + (540 - 512) * 10_000_000L / 1024
        c.chooseDemodMode(com.allnetworktools.data.sdr.ListenMode.Cw, 14_050_000L)
        c.setCwForTest("CQ CQ DE F4XYZ F4XYZ PSE K")
    }
    @Test fun listenCw() = shot("L1c_listen_cw", dark = true, nav = NavState(Network.Sdr, Page.ToolPage(Tool.Listen))) { vm ->
        // issue 42: Listen in CW, the Morse decoded at the foot of the spectrum
        val db = FloatArray(1024) { i -> val x = kotlin.math.abs(i - 640); (if (x < 2) -40f - x * 6f else -96f) + (if (i % 7 == 0) 3f else 0f) }
        vm.tools.listen.chooseMode(com.allnetworktools.data.sdr.ListenMode.Cw)
        vm.tools.listen.markRunningForTest()
        vm.tools.listen.tune(7_030_000L)
        vm.tools.listen.setForTest(db, -41f, morse = "CQ CQ DE F4XYZ F4XYZ PSE K", morseWpm = 18.0)
    }
    @Test fun adsb() = adsbShot("H6_adsb")
    private fun adsbShot(name: String) = shot(name, nav = NavState(Network.Sdr, Page.ToolPage(Tool.Adsb))) { vm ->
        vm.tools.adsb.setForTest(
            listOf(
                com.allnetworktools.ui.pages.sdr.Plane(0x3944EF, "3944EF", "AFR1234", 36000, 452.0, 128.0, 0, 48.95, 2.70, 0, 412, -18.0),
                // Selected: what the crew set and what it answers the radars.
                com.allnetworktools.ui.pages.sdr.Plane(
                    0x4CA2B1, "4CA2B1", "RYR8KZ", 11250, 296.0, 265.0, -1408, 48.71, 2.12, 1, 233, -24.0,
                    selectedAltFt = 7008, qnhHpa = 1018.4, selectedHeadingDeg = 270.0, autopilot = setOf("AP", "LNAV", "VNAV"),
                    rollDeg = -14.4, tasKt = 312, iasKt = 268, mach = 0.47, magHeadingDeg = 262.0, windKt = 38, windFromDeg = 245.0, satC = -7.25,
                ),
                com.allnetworktools.ui.pages.sdr.Plane(0x3C6586, "3C6586", "DLH4AX", 38000, 471.0, 52.0, 64, 49.30, 2.41, 2, 168, -29.0),
                com.allnetworktools.ui.pages.sdr.Plane(0x39CE80, "39CE80", null, 4500, null, null, null, null, null, 6, 12, -35.0),
            ),
            rate = 87,
        )
        vm.tools.adsb.selected = 0x4CA2B1
    }
    /** The list with the tapped aircraft open: what the crew set, and its answers to the radars. */
    @Test fun adsbList() {
        com.allnetworktools.ui.pages.sdr.ToolTabMemory.chosen["AdsbTool0"] = com.allnetworktools.ui.pages.sdr.ToolTab.List
        try { adsbShot("H6b_adsb_list") } finally { com.allnetworktools.ui.pages.sdr.ToolTabMemory.chosen.remove("AdsbTool0") }
    }
    @Test fun sonde() = shot("H7_sonde", nav = NavState(Network.Sdr, Page.ToolPage(Tool.Sonde))) { vm ->
        val track = (0 until 40).map { 48.77 + it * 0.004 to 2.01 + it * 0.009 + (it % 7) * 0.001 }
        vm.tools.sonde.setForTest(
            listOf(
                com.allnetworktools.ui.pages.sdr.SondeInfo("V3420117", "RS41-SGP", track.last().first, track.last().second, 18_432.0, 18_432.0, 5.2, 14.0, 62.0, 2.9, 9, 3051, 3012, 0, track, tempC = -58.4, humidity = 12.0, pressureHpa = 74.3),
                com.allnetworktools.ui.pages.sdr.SondeInfo("805-2-31234", "M10", 49.21, 1.62, 6_210.0, 33_870.0, -12.4, 9.0, 80.0, 2.6, 8, 7120, 640, 4, listOf(49.30 to 1.40, 49.25 to 1.50, 49.21 to 1.62), com.allnetworktools.data.sdr.Landing(49.17, 1.71, 640.0)),
                com.allnetworktools.ui.pages.sdr.SondeInfo("U1234567", "RS41-SGM", null, null, null, null, null, null, null, 2.8, null, 840, 835, 1, emptyList(), encrypted = true),
            ),
            403_000_000L,
        )
    }
    /** The list, where the weather and an encrypted sonde are said. */
    @Test fun sondeList() {
        com.allnetworktools.ui.pages.sdr.ToolTabMemory.chosen["SondeTool0"] = com.allnetworktools.ui.pages.sdr.ToolTab.List
        try { sonde() } finally { com.allnetworktools.ui.pages.sdr.ToolTabMemory.chosen.remove("SondeTool0") }
    }
    @Test fun ais() = shot("H9_ais", nav = NavState(Network.Sdr, Page.ToolPage(Tool.Ais))) { vm ->
        vm.tools.ais.setForTest(
            listOf(
                com.allnetworktools.ui.pages.sdr.Ship(227123456, "BRETAGNE III", "FABC", 60, "BREST", 0, 48.38, -4.49, 12.3, 87.5, 90, 1, 214, false, false),
                com.allnetworktools.ui.pages.sdr.Ship(244660001, "ROTTERDAM", "PD1234", 70, "BREST", 0, 48.31, -4.62, 9.8, 255.0, 254, 3, 96, false, false),
                com.allnetworktools.ui.pages.sdr.Ship(227998877, "LA MOUETTE", null, 37, null, 5, 48.36, -4.52, 0.0, null, null, 20, 31, false, false),
                com.allnetworktools.ui.pages.sdr.Ship(992271001, "BOUEE ROCHE", null, null, null, null, 48.34, -4.58, null, null, null, 45, 12, true, false),
                com.allnetworktools.ui.pages.sdr.Ship(227555123, null, null, null, null, null, null, null, null, null, null, 6, 3, false, false),
            ),
            total = 356,
        )
    }
    @Test fun aprs() = shot("H11_aprs", nav = NavState(Network.Sdr, Page.ToolPage(Tool.Aprs))) { vm ->
        vm.tools.aprs.setForTest(
            listOf(
                com.allnetworktools.ui.pages.sdr.AprsInfo("F4ABC-9", "F4ABC-9", false, 48.86, 2.35, 57.0, 251, 120.0, "/>", "En route vers le sud", null, null, "WIDE1-1", 14, 0, 12),
                com.allnetworktools.ui.pages.sdr.AprsInfo("F5XYZ-13", "F5XYZ-13", false, 48.79, 2.12, null, null, null, "/_", null, null,
                    com.allnetworktools.data.sdr.AprsWeather(220, 4, 5, 68, 52, 1013.2), "F1DIG", 9, 0, 140),
                com.allnetworktools.ui.pages.sdr.AprsInfo("F1DIG", "F1DIG", false, 48.95, 2.28, null, null, null, "/#", "Digipeater Île-de-France", null, null, null, 31, 2, 35),
                com.allnetworktools.ui.pages.sdr.AprsInfo("Object:BALISE", "BALISE", true, 48.70, 2.50, null, null, null, "/-", "Relais de rassemblement", null, null, "F1DIG", 3, 0, 300),
                com.allnetworktools.ui.pages.sdr.AprsInfo("F6QRP", "F6QRP", false, null, null, null, null, null, null, null, "QRV 144,800", null, null, 2, 0, 410),
            ),
            total = 59,
        )
    }
    @Test fun meteor() = shot("H13_meteor", nav = NavState(Network.Sdr, Page.ToolPage(Tool.Meteor))) { vm ->
        // A made-up picture of clouds over a coast: a few strips of smooth noise.
        fun px(x: Int, y: Int): Int {
            val cloud = 0.5 + 0.25 * Math.sin(x / 38.0 + Math.sin(y / 27.0) * 1.6) + 0.18 * Math.sin(y / 15.0 - x / 71.0) + 0.1 * Math.sin((x + y) / 9.0)
            val coast = if (x < 250 + 70 * Math.sin(y / 60.0)) 0.18 else 0.0
            return ((cloud * 0.8 + coast) * 255).toInt().coerceIn(0, 255)
        }
        val strips = (0 until 70).map { s -> ByteArray(784 * 4) { i -> px(i % 784, s * 4 + i / 784).toByte() } }
        val now = System.currentTimeMillis()
        val m3 = com.allnetworktools.data.orbit.MeteorSats.all[0]
        val m4 = com.allnetworktools.data.orbit.MeteorSats.all[1]
        vm.tools.meteor.setForTest(
            com.allnetworktools.data.sdr.LrptStatus(
                carrier = true, snrDb = 9.4, cfoHz = 2310.0, locked = true, hypothesis = "180°", frames = 214, rsOk = 211, rsFail = 3, corrected = 1840,
                basis = "base duale", zoneStart = 10, packets = 2990, segmentsOk = 2954, segmentsBad = 0, layout = 12,
                apids = mapOf(64 to 996, 65 to 996, 66 to 998), strips = mapOf(64 to 70, 65 to 70, 66 to 70),
            ),
            137_900_000L,
            listOf(
                com.allnetworktools.data.orbit.MeteorPass(m3, now - 4 * 60_000L, now + 8 * 60_000L, now + 2 * 60_000L, 63.0, 12.0, 188.0),
                com.allnetworktools.data.orbit.MeteorPass(m4, now + 71 * 60_000L, now + 83 * 60_000L, now + 77 * 60_000L, 31.0, 340.0, 205.0),
                com.allnetworktools.data.orbit.MeteorPass(m3, now + 4 * 3_600_000L, now + 4 * 3_600_000L + 11 * 60_000L, now + 4 * 3_600_000L + 5 * 60_000L, 19.0, 20.0, 160.0),
            ),
            mapOf(64 to strips, 65 to strips.map { s -> ByteArray(s.size) { (255 - (s[it].toInt() and 0xFF)).toByte() } }),
        )
    }
    @Test fun sdrTools() = shot("H14_sdr_tools", nav = NavState(Network.Sdr, Page.Tools))
    @Test fun sdrDashboard() = shot("H0_sdr_dashboard", nav = NavState(Network.Sdr, Page.Dashboard))
    @Test fun sdrMissing() = shot("H3_sdr_missing", nav = NavState(Network.Sdr, Page.Dashboard)) { Scenario.sdrDevice.value = null }
    @Test fun homeWithSdr() = shot("H4_home_sdr_missing") { Scenario.sdrDevice.value = null }
    @Test fun wifiDirect() = shot("G6_wifi_direct", nav = NavState(Network.Wifi, Page.ToolPage(Tool.WifiDirect)))

    /** The drones tool as after a few sweeps; [which] is the filter, by its name. */
    private fun fpvDemo(vm: MainViewModel, which: String = "All", watching: Boolean = false, named: Boolean = false) {
        val ch = com.allnetworktools.data.sdr.FpvChannels
        val now = System.currentTimeMillis()
        val img = if (watching) {
            val w = com.allnetworktools.ui.pages.sdr.FpvController.PIC_W; val h = com.allnetworktools.ui.pages.sdr.FpvController.PIC_H
            val px = IntArray(w * h) { i -> val x = i % w; val y = i / w; val g = (255 * (0.15 + 0.7 * x / w) * (if ((y / 72 + x / 52) % 2 == 0) 1.0 else 0.8)).toInt().coerceIn(0, 255); (0xFF shl 24) or (g shl 16) or (g shl 8) or g }
            android.graphics.Bitmap.createBitmap(px, w, h, android.graphics.Bitmap.Config.ARGB_8888).asImageBitmap()
        } else null
        val levels = List(12) { -52.0 + it * 1.2 }
        val link = com.allnetworktools.data.sdr.DjiLink(
            com.allnetworktools.data.sdr.LinkSighting(5198.0, 0.5, 30, 20.0, 17.0), listOf(-14.0, -13.0, -11.0, -8.0, -6.0, -3.0), now - 74_000, now - 4_000,
        )
        val flight = com.allnetworktools.data.sdr.DjiFlight(
            "SecureStorage?",
            com.allnetworktools.data.sdr.DroneIdPacket.Flight(
                "SecureStorage?", 63, 48.8570, 2.3490, 129.0, 41.8, 6.2, 3.1, 0.4, 27.0, 48.8561, 2.3522, 48.8562, 2.3520, true, true,
            ),
            2444.5, listOf(12.0, 14.0, 17.0, 19.0, 22.0), 14, now - 190_000, now - 1_000, List(12) { 48.8562 + it * 7e-5 to 2.3520 - it * 27e-5 },
        )
        val filter = com.allnetworktools.ui.pages.sdr.DroneFilter.valueOf(which)
        vm.tools.fpv.setForTest(
            running = true, watching = if (watching) ch.byName("F4") else null, image = img, sweeps = 3, filter = filter,
            analog = if (named) emptyList() else listOf(
                com.allnetworktools.data.sdr.AnalogDrone(ch.byName("F4")!!, "PAL", 0.97, -38.0, levels, now - 95_000, now - 1_000, 0),
                com.allnetworktools.data.sdr.AnalogDrone(ch.byName("R2")!!, "NTSC", 0.82, -61.0, levels.reversed(), now - 300_000, now - 40_000, 2),
            ),
            dji = if (named) listOf(com.allnetworktools.data.sdr.DjiDrone(flight, emptyList(), null)) else com.allnetworktools.data.sdr.djiDrones(
                emptyList(), listOf(link), com.allnetworktools.data.sdr.DjiDetection(7, true, 2444.5, 22.0, listOf(14.0, 16.0, 19.0, 22.0), listOf(2414.5, 2429.5, 2444.5), now - 60_000, now - 2_000, encrypted = true),
            ),
            controls = if (named) emptyList() else listOf(com.allnetworktools.data.sdr.DjiRc(30, 4.4, listOf(24, 58), 5784.0, 11, 63, 19.0, listOf(-20.0, -20.5, -20.0, -21.0), now - 66_000, now - 3_000)),
            rc = if (named) emptyList() else listOf(
                com.allnetworktools.data.sdr.RcLink(
                    "24-1113-0", "ExpressLRS 2,4 GHz", "250 Hz", 24, com.allnetworktools.data.sdr.RcModulation.Chirp,
                    250.0, 890.0, 1113.0, 18, 31.0, listOf(22.0, 24.0, 27.0, 29.0, 31.0), 412, now - 80_000, now - 1_000,
                    listOf("Modulation LoRa (chirps)", "Largeur 890 kHz", "Cadence 250 paquets/s, 97 % des écarts conformes", "Paquet de 1113 µs, dans son créneau", "Sauts sur 18 fréquences", "Grille de canaux de 1000 kHz"),
                ),
            ),
        )
    }
    @Test fun fpvAll() = shot("H18_fpv_all", nav = NavState(Network.Sdr, Page.ToolPage(Tool.Fpv))) { fpvDemo(it) }
    @Test fun fpvVideo() = shot("H19_fpv_video", nav = NavState(Network.Sdr, Page.ToolPage(Tool.Fpv))) { fpvDemo(it, "Fpv", watching = true) }
    @Test fun fpvDji() = shot("H20_fpv_dji", dark = true, nav = NavState(Network.Sdr, Page.ToolPage(Tool.Fpv))) { fpvDemo(it, "Dji") }
    @Test @Config(qualifiers = "fr-w412dp-h2000dp-xhdpi") fun fpvNamed() = shot("H20_fpv_named", nav = NavState(Network.Sdr, Page.ToolPage(Tool.Fpv))) { fpvDemo(it, "Dji", named = true) }
    @Test @Config(qualifiers = "fr-w1280dp-h800dp-land-mdpi") fun fpvWide() = shot("H20_fpv_wide", nav = NavState(Network.Sdr, Page.ToolPage(Tool.Fpv))) { fpvDemo(it, "Dji", named = true) }
    @Test fun fpvEmpty() = shot("H21_fpv_empty", nav = NavState(Network.Sdr, Page.ToolPage(Tool.Fpv)))
    @Test fun updateDialog() = shot("Z9_update_dialog") { vm ->
        vm.updater.offerForTest(
            com.allnetworktools.update.UpdateInfo(
                "0.9", "v0.9",
                "- Nouvel outil « Drones FPV » dans l'onglet SDR\n- Meshtastic : correction de la réception des vrais nœuds\n- Le raccourci principal du dock devient le spectre",
                "https://github.com/ToftMalone/All-Radio-Tools/releases/download/v0.9/AllRadioTools-v0.9.apk", 4_590_146, null,
            ),
        )
    }

    @Test fun sdrTpms() = shot("S20_tpms", nav = NavState(Network.Sdr, Page.ToolPage(Tool.Tpms))) { vm ->
        val now = System.currentTimeMillis()
        fun r(p: String, id: String, kpa: Double, c: Double, battery: Boolean? = null) =
            com.allnetworktools.data.sdr.TpmsReading(p, id, kpa, c, battery, timeMs = now)
        vm.tools.tpms.setForTest(
            listOf(
                com.allnetworktools.ui.pages.sdr.TpmsInfo("Renault / Dacia", "4f21a8", r("Renault / Dacia", "4f21a8", 231.0, 18.0), 6, now - 3_000),
                com.allnetworktools.ui.pages.sdr.TpmsInfo("Citroën / Peugeot", "8a3c55e1", r("Citroën / Peugeot", "8a3c55e1", 245.5, 21.0), 3, now - 41_000),
                com.allnetworktools.ui.pages.sdr.TpmsInfo("Toyota", "0a0b0c0d", r("Toyota", "0a0b0c0d", 220.6, 16.0, false), 2, now - 95_000),
            ),
            11,
        )
    }
    @Test fun sdrPocsag() = shot("S21_pocsag", dark = true, nav = NavState(Network.Sdr, Page.ToolPage(Tool.Pocsag))) { vm ->
        val now = System.currentTimeMillis()
        vm.tools.pocsag.setForTest(
            listOf(
                com.allnetworktools.data.sdr.PocsagMessage(1234567, 3, com.allnetworktools.data.sdr.PocsagMessage.Kind.Alpha, "TEST SYSTEME - ignorer ce message", 1200, 466.025, 0, now - 20_000),
                com.allnetworktools.data.sdr.PocsagMessage(204808, 0, com.allnetworktools.data.sdr.PocsagMessage.Kind.Numeric, "0612345678", 1200, 466.075, 1, now - 65_000),
                com.allnetworktools.data.sdr.PocsagMessage(999999, 1, com.allnetworktools.data.sdr.PocsagMessage.Kind.Tone, "", 512, 466.2063, 0, now - 130_000),
            ),
        )
    }
    @Test fun sdrToolsList() = shot("S22_sdr_tools", nav = NavState(Network.Sdr, Page.Tools))
    @Test fun homeFiveNetworks() = shot("H9_home_five", nav = NavState())
}
