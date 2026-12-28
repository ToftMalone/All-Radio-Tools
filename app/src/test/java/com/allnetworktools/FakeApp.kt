package com.allnetworktools

import android.content.Context
import android.location.Location
import android.location.LocationManager
import android.net.wifi.ScanResult
import android.os.SystemClock
import com.allnetworktools.data.AdapterInfo
import com.allnetworktools.data.BleDevice
import com.allnetworktools.data.Ad
import com.allnetworktools.data.BluetoothRepository
import com.allnetworktools.data.BluetoothSnapshot
import com.allnetworktools.data.BondedDevice
import com.allnetworktools.data.CellMeasure
import com.allnetworktools.data.CellRepository
import com.allnetworktools.data.CellState
import com.allnetworktools.data.Constellation
import com.allnetworktools.data.FixType
import com.allnetworktools.data.GnssRepository
import com.allnetworktools.data.GnssState
import com.allnetworktools.data.NearbyProtection
import com.allnetworktools.data.PermGroup
import com.allnetworktools.data.PermissionSnapshot
import com.allnetworktools.data.PermissionsRepository
import com.allnetworktools.data.RadioTech
import com.allnetworktools.data.RadiosRepository
import com.allnetworktools.data.Satellite
import com.allnetworktools.data.SimInfo
import com.allnetworktools.data.WifiAp
import com.allnetworktools.data.WifiConnection
import com.allnetworktools.data.WifiRepository
import com.allnetworktools.ui.theme.Sym
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart

/** Scenario switches read by the fakes; set before the ViewModel is created. */
object Scenario {
    val sdrDevice = kotlinx.coroutines.flow.MutableStateFlow<com.allnetworktools.data.sdr.SdrDevice?>(com.allnetworktools.data.sdr.SdrDevice("HackRF One", null))
    var airplane = false
    var gnssDenied = false
    var throttled = false
    var bleEmpty = false
    /** Adds BLE sensors, a serial module and an Auracast source to the BLE devices (for those tools' screenshots). */
    var bleExtras = false
    /** Adds devices that give their owner away (names, Apple frames, fixed addresses), for the identity leaks tool. */
    var bleLeaks = false
    /** Adds devices sharing with AirDrop and Quick Share, or ready to receive. */
    var sharing = false
    var evilTwin = false
    /** Connected on 2.4 GHz channel 3 to a box with old WPA and WPS, its 5 GHz heard well: the dashboard's advice. */
    var wifiTips = false
    /** A TV and a car heard on Wi-Fi and Bluetooth, from neighbouring addresses: the Wi-Fi + Bluetooth dashboard. */
    var dualRadio = false
    /** Connected to Wi-Fi: the Internet tools of the Wi-Fi network are usable. */
    var onWifi = true
    /** How many times the app asked GitHub for a newer release. */
    var updateChecks = 0

    /** Set when a measurement flow starts being collected: the home screen must not start any. */
    var wifiStarted = false
    var bleStarted = false
    var cellStarted = false
    var gnssStarted = false
}

private fun Context.fakePermissions() = object : PermissionsRepository(this@fakePermissions) {
    override val state: StateFlow<PermissionSnapshot> = MutableStateFlow(
        PermissionSnapshot(
            PermGroup.entries.toSet() -
                (if (Scenario.gnssDenied) setOf(PermGroup.Location) else emptySet()),
        ),
    )

    override fun refresh() = Unit
}

private fun Context.fakeRadios() = object : RadiosRepository(this@fakeRadios) {
    override val hasWifi = true
    override val hasBluetooth = true
    override val wifiEnabled: Flow<Boolean> = flowOf(!Scenario.airplane)
    override val bluetoothEnabled: Flow<Boolean> = flowOf(!Scenario.airplane)
    override val airplaneMode: Flow<Boolean> = flowOf(Scenario.airplane)
    override val locationEnabled: Flow<Boolean> = flowOf(true)
    override val onWifi: Flow<Boolean> = flowOf(Scenario.onWifi)
}

internal val scan = listOf(
    WifiAp("Freebox-7A2C", "a4:3e:51:7c:2a:9f", -54, 5180, 80, "WPA3", ScanResult.WIFI_STANDARD_11AX, 5210, "[RSN-SAE-CCMP][MFPR][ESS]"),
    WifiAp("FreeWifi_secure", "a4:3e:51:7c:2a:a0", -58, 5180, 80, "WPA2-EAP", ScanResult.WIFI_STANDARD_11AX, 5210, "[RSN-EAP/SHA1-CCMP][MFPC][ESS]"),
    WifiAp("Livebox-91F0", "70:fc:8f:11:22:33", -67, 5220, 80, "WPA2", ScanResult.WIFI_STANDARD_11AC, 5210, "[WPA2-PSK-CCMP][RSN-PSK-CCMP][MFPC][ESS]"),
    WifiAp("SFR_5G_B2E1", "00:1f:9f:44:55:66", -73, 5500, 80, "WPA2", ScanResult.WIFI_STANDARD_11AC, 5530, "[WPA2-PSK-CCMP][RSN-PSK-CCMP][MFPC][ESS]"),
    WifiAp("Bbox-5G-4410", "e8:ad:a6:77:88:99", -79, 5260, 80, "WPA2/3", ScanResult.WIFI_STANDARD_11AX, 5290, "[RSN-PSK+SAE-CCMP][MFPC][ESS]"),
    WifiAp("DIRECT-HP-Print", "fa:da:0c:01:02:03", -82, 5745, 20, "WPA2", ScanResult.WIFI_STANDARD_11N, 5745, "[WPA2-PSK-CCMP][RSN-PSK-CCMP][MFPC][ESS]"),
    WifiAp("Café Lumière", "b0:be:76:04:05:06", -86, 5580, 40, "Ouvert", ScanResult.WIFI_STANDARD_11AC, 5590, "[ESS]"),
    WifiAp("Freebox-7A2C", "a4:3e:51:7c:2a:9e", -51, 2437, 20, "WPA3", ScanResult.WIFI_STANDARD_11AX, 2437, "[RSN-SAE-CCMP][MFPR][ESS]"),
    WifiAp("Livebox-91F0", "70:fc:8f:11:22:34", -63, 2412, 20, "WPA2", ScanResult.WIFI_STANDARD_11N, 2412, "[WPA2-PSK-CCMP][RSN-PSK-CCMP][MFPC][ESS]"),
    WifiAp("SFR_B2E1", "00:1f:9f:44:55:67", -70, 2462, 20, "WPA2", ScanResult.WIFI_STANDARD_11N, 2462, "[WPA2-PSK-CCMP][RSN-PSK-CCMP][MFPC][ESS]"),
)

/** A copy of the Freebox network, open and stronger, from a software-generated address; a Livebox copy from another maker. */
internal val twins = listOf(
    WifiAp("Freebox-7A2C", "02:4a:91:c3:5e:10", -41, 5180, 80, "Ouvert", ScanResult.WIFI_STANDARD_11N, 5180, "[ESS]"),
    WifiAp("Livebox-91F0", "b8:27:eb:6a:0d:44", -58, 2412, 20, "WPA2", ScanResult.WIFI_STANDARD_11N, 2412, "[WPA2-PSK-CCMP][RSN-PSK-CCMP][MFPC][ESS]"),
    WifiAp("Bbox-5G-4410", "e8:ad:a6:77:88:9a", -81, 5260, 80, "WPA2/3", ScanResult.WIFI_STANDARD_11AX, 5290, "[RSN-PSK+SAE-CCMP][MFPC][ESS]"),
)

private fun Context.fakeWifi() = object : WifiRepository(this@fakeWifi) {
    private var rssi = -54
    private val wifiConn = WifiConnection(
        ssid = "Freebox-7A2C", bssid = "a4:3e:51:7c:2a:9f", rssi = -54, frequency = 5180, linkTx = 1201, linkRx = 960,
        standard = ScanResult.WIFI_STANDARD_11AX, security = "WPA3-Personnel (SAE)", ipv4 = "192.168.1.42", prefix = 24,
        gateway = "192.168.1.254", dns = listOf("192.168.1.254", "1.1.1.1"), ipv6 = "2a01:e0a:3c1:5e70::7f2e",
        connectedAtElapsed = SystemClock.elapsedRealtime() - 8_040_000, protection = NearbyProtection.Wpa3,
    )
    private val tipsConn = wifiConn.copy(bssid = "a4:3e:51:7c:2a:9e", frequency = 2422, rssi = -51, linkTx = 144, linkRx = 130, standard = ScanResult.WIFI_STANDARD_11N, security = "WPA/WPA2", protection = NearbyProtection.Wpa2)
    override val connection: Flow<WifiConnection?> = flowOf(if (Scenario.wifiTips) tipsConn else wifiConn).onStart { Scenario.wifiStarted = true }

    override fun pollRssi(): com.allnetworktools.data.WifiPoll {
        rssi = (rssi + listOf(-3, -1, 0, 2, 3).random()).coerceIn(-64, -46)
        if (Scenario.wifiTips) return com.allnetworktools.data.WifiPoll(-51, 144, 130, tipsConn.bssid, tipsConn.frequency)
        return com.allnetworktools.data.WifiPoll(rssi, 1201, 960, "a4:3e:51:7c:2a:9f", 5180)
    }

    override val throttledUntil: StateFlow<Long> =
        MutableStateFlow(if (Scenario.throttled) SystemClock.elapsedRealtime() + 72_000 else 0L)

    override fun startScan() = !Scenario.throttled
    override val scanResults: Flow<List<WifiAp>> = flowOf(
        when {
            Scenario.evilTwin -> scan + twins
            Scenario.wifiTips -> scan.map {
                if (it.bssid == tipsConn.bssid) it.copy(frequency = 2422, centerFrequency = 2422, caps = "[WPA-PSK-TKIP+CCMP][WPA2-PSK-TKIP+CCMP][WPS][ESS]") else it
            }
            else -> scan
        } + if (Scenario.dualRadio) listOf(
            WifiAp("DIRECT-40-[TV] Samsung Q80", "66:1c:ae:52:9d:41", -61, 2462, 20, "WPA2", ScanResult.WIFI_STANDARD_11N, 2462, "[WPA2-PSK-CCMP][RSN-PSK-CCMP][MFPC][ESS]"),
            WifiAp("Peugeot 208 Wi-Fi", "02:1e:ae:31:7a:12", -77, 2412, 20, "WPA2", ScanResult.WIFI_STANDARD_11N, 2412, "[WPA2-PSK-CCMP][RSN-PSK-CCMP][MFPC][ESS]"),
        ) else emptyList(),
    )
}

private fun fakeBle(addr: String, name: String?, rssi: Int, hex: String, connectable: Boolean = true) =
    BleDevice.from(addr, name, rssi, null, connectable, 0, Ad.parseHex(hex))

private val auracastName = "Salle Pleyel".toByteArray().joinToString("") { "%02X".format(it) }
private val auracastProgram = "Concert".toByteArray().joinToString("") { "%02X".format(it) }
private val bleExtraDevices = listOf(
    fakeBle("CB:B8:33:4C:88:4F", "Ruuvi 884F", -58, "1BFF9904" + "0512FC5394C37C0004FFFC040CAC364200CDCBB8334C884F", connectable = false),
    fakeBle("A4:C1:38:33:22:11", "ATC_332211", -63, "1216" + "1A18" + "112233C138A4" + "6608" + "D412" + "860B" + "55" + "07" + "04", connectable = false),
    fakeBle("A4:C1:38:9E:4F:02", "GVH5075_4F02", -70, "08FF" + "88EC" + "0003365F64", connectable = false),
    fakeBle("E2:10:5D:7A:0C:31", null, -74, "0916" + "3DFD" + "540064" + "05" + "96" + "2D", connectable = false),
    fakeBle("98:D3:31:F5:2A:10", "HMSoft", -61, "020106"),
    fakeBle("5C:22:A1:00:19:7E", null, -66, "0616" + "5218" + "563412" + "%02X".format(1 + auracastName.length / 2) + "30" + auracastName +
        "%02X".format(5 + 2 + auracastProgram.length / 2 + 5) + "16" + "5618" + "06" + "%02X".format(2 + auracastProgram.length / 2 + 5) +
        "%02X".format(1 + auracastProgram.length / 2) + "03" + auracastProgram + "0404667261", connectable = false),
)
private val sharingDevices = listOf(
    fakeBle("6A:14:0B:91:22:C7", null, -47, "17FF4C000512" + "00".repeat(8) + "01" + "A1B2C3D4E5F60718" + "00"),
    fakeBle("5D:33:7E:08:4B:12", null, -62, "1B162CFEFC128E0142" + "00".repeat(9) + "11223344556677889900"),
    fakeBle("71:9C:44:D0:15:AE", null, -58, "0AFF4C001005471C8E3D21"),
    fakeBle("4B:07:E2:6F:90:33", null, -69, NearbyShareTest.receiver("Pixel de Léa", 1)),
    fakeBle("62:F1:58:3C:0E:7D", null, -81, NearbyShareTest.hiddenReceiver(2)),
)
private val bleLeakDevices = listOf(
    fakeBle("4F:21:8A:33:C0:17", "AirPods de Thomas", -51, "1EFF4C000719010E202B8F" + "00".repeat(20)),
    fakeBle("6C:5D:0E:91:42:A8", "iPhone de Marie", -60, "0CFF4C000F0740081122334455"),
    fakeBle("55:3A:91:0C:7E:24", null, -64, "0AFF4C0010051D1C8E3D21", connectable = false),
    fakeBle("C3:7A:19:E1:C2:05", "Mi Band [E1C2]", -68, "020106"),
    fakeBle("49:88:0B:7C:D1:3F", "Galaxy Buds2 (Julie)", -73, "020106"),
    fakeBle("70:99:1C:3A:7F:12", "JBL Flip 5 3A7F", -80, "020106"),
)
private val bleDevices = listOf(
    fakeBle("F4:0E:11:A2:3C:9B", "Pixel Buds Pro 2", -48, "02010606162CFECD8256"),
    fakeBle("D3:11:6C:0A:52:9E", null, -52, "1EFF4C000719010E202B8F" + "00".repeat(20)),
    fakeBle("C8:2A:DD:14:07:E1", "Pixel Watch 3", -55, "020106"),
    fakeBle("54:8C:A0:5E:7B:11", null, -66, "0FFF0600010F2002A1B2C3D4E5F60718"),
    fakeBle("E4:2B:34:7A:11:C0", "Polar H10 7A3B2C", -69, "0303" + "0D18"),
    fakeBle("70:99:1C:5B:E2:40", "JBL Flip 6", -71, "020106"),
    fakeBle("E6:43:9A:0C:71:D8", "Tile Mate", -74, "0303EDFE", connectable = false),
    fakeBle("F0:12:88:43:9D:02", null, -77, "1AFF4C000215B9407F30F5F8466EAFF925556B57FE6D00010002C5", connectable = false),
    fakeBle("D2:5F:88:31:AA:06", "Mi Smart Band 8", -79, "020106"),
    fakeBle("C1:07:E8:55:20:19", null, -82, "0303AAFE0E16AAFE10E7036578616D706C6507", connectable = false),
    fakeBle("5A:1B:C7:9E:22:F3", null, -84, "0AFF4C0010050B1C8E3D21", connectable = false),
    fakeBle("48:AA:10:6F:31:C7", null, -85, "06FF7500420401"),
    fakeBle("2C:41:A1:6D:90:3B", "LE-Bose QC45", -88, "020106"),
    fakeBle("7E:03:5B:99:AC:40", null, -89, "020106020AF4"),
    fakeBle("6B:20:91:C4:0F:E7", null, -90, "020106", connectable = false),
)

private fun Context.fakeBluetooth() = object : BluetoothRepository(this@fakeBluetooth) {
    override val snapshot: Flow<BluetoothSnapshot> = flowOf(
        BluetoothSnapshot(
            AdapterInfo("Pixel 9 Pro", listOf("Bluetooth 5", "LE Audio", "Auracast")),
            listOf(
                BondedDevice("F4:0E:11:A2:3C:9B", "Pixel Buds Pro 2", Sym.Headphones, "Audio", true, listOf("LE Audio", "A2DP", "HFP"), "Double mode", 80, deviceClass = 0x0404, uuids = listOf(0x110B, 0x110E, 0x111E, 0x184E)),
                BondedDevice("C8:2A:DD:14:07:E1", "Pixel Watch 3", Sym.Watch, "Montre", true, listOf("GATT"), deviceClass = 0x0704),
                BondedDevice("aa", "MX Keys", Sym.Keyboard, "Clavier", false, emptyList(), deviceClass = 0x0540, uuids = listOf(0x1812)),
                BondedDevice("bb", "JBL Flip 6", Sym.Speaker, "Enceinte", false, emptyList(), deviceClass = 0x0414, uuids = listOf(0x110B, 0x110E)),
                BondedDevice(if (Scenario.dualRadio) "00:1E:AE:31:7A:10" else "cc", "Peugeot 208", Sym.DirectionsCar, "Voiture", false, emptyList(), deviceClass = 0x0420, uuids = listOf(0x110B, 0x111E, 0x112E, 0x1133)),
                BondedDevice("dd", "MX Master 3S", Sym.Mouse, "Souris", false, emptyList(), deviceClass = 0x0580, uuids = listOf(0x1812)),
            ) + if (Scenario.dualRadio) listOf(BondedDevice("64:1C:AE:52:9D:40", "[TV] Samsung Q80", Sym.Tv, "TV", false, emptyList(), deviceClass = 0x043C)) else emptyList(),
        ),
    )

    override fun classicScan(): Flow<List<com.allnetworktools.data.ClassicDevice>> = flowOf(
        if (!Scenario.bleLeaks) emptyList() else android.os.SystemClock.elapsedRealtime().let { now ->
            listOf(
                com.allnetworktools.data.ClassicDevice("00:1E:AE:4D:21:9C", "Clio de Marc", -71, 0x0420, now, now),
                com.allnetworktools.data.ClassicDevice("A8:9C:ED:12:5F:30", "Galaxy A54 de Chloé", -63, 0x020C, now, now),
                com.allnetworktools.data.ClassicDevice("F8:DF:15:7A:0B:44", "JBL Charge 5", -77, 0x0414, now, now),
            )
        },
    )

    override fun bleScan(lowPower: Boolean, staleMs: Long, filters: List<android.bluetooth.le.ScanFilter>?): Flow<List<BleDevice>> =
        flowOf(if (Scenario.bleEmpty) emptyList() else (if (Scenario.sharing) sharingDevices else emptyList()) + (if (Scenario.bleLeaks) bleLeakDevices else emptyList()) + if (Scenario.bleExtras) bleExtraDevices + bleDevices else bleDevices).onStart { Scenario.bleStarted = true }
}

private fun cell(tech: RadioTech, band: String, pci: Int, label: String, arfcn: Int, level: Int, registered: Boolean = false) = CellMeasure(
    tech = tech, registered = registered, band = band, arfcnLabel = label, arfcn = arfcn, pci = pci, tac = 36104,
    cellId = if (registered) 2351872017L else null, nodeId = if (registered) 574187L else null, sector = 17,
    mcc = "208", mnc = "01", rsrp = level, rsrq = -11, sinr = 14, rssi = when (tech) { RadioTech.LTE -> -67; RadioTech.NR -> level + 24; else -> null }, rssiEstimated = tech == RadioTech.NR,
    cqi = 12, timingAdvance = 3, bandwidthKhz = if (registered) 90_000 else null, downlinkMhz = if (tech == RadioTech.NR) 3549.99 else null,
)

private fun Context.fakeCell() = object : CellRepository(this@fakeCell) {
    override val hasTelephony = true
    override fun simReady() = true
    override fun cells(refreshMs: Long): Flow<CellState> = flowOf(Unit).onStart { Scenario.cellStarted = true }.map {
        CellState(
            operator = "Orange F", simSlot = 1, techLabel = "5G SA", techLong = "STANDALONE", techBig = "5G",
            roaming = false, voiceAndData = true,
            serving = cell(RadioTech.NR, "n78", 412, "NR-ARFCN", 636666, -92, registered = true),
            neighbors = listOf(
                cell(RadioTech.LTE, "B20", 97, "EARFCN", 6300, -89),
                cell(RadioTech.LTE, "B3", 322, "EARFCN", 1850, -95),
                cell(RadioTech.NR, "n78", 187, "NR-ARFCN", 636666, -99),
                cell(RadioTech.LTE, "B7", 322, "EARFCN", 3100, -101),
                cell(RadioTech.NR, "n78", 58, "NR-ARFCN", 636666, -106),
                cell(RadioTech.LTE, "B1", 445, "EARFCN", 300, -112),
            ),
            servingBandwidthsKhz = listOf(90_000), signalLevel = 3, hasService = true,
        )
    }

    override fun dataLink(): Flow<com.allnetworktools.data.CellLink?> = flowOf(
        com.allnetworktools.data.CellLink(
            upKbps = 38_400, downKbps = 412_000, ipv4 = "10.164.82.37", prefix = 30, gateway = "10.164.82.38",
            dns = listOf("80.10.246.2", "80.10.246.129"), ipv6 = "2a01:cb1c:812:4f00:1c3a:9e2f:5b10:7d4",
        ),
    ).onStart { Scenario.cellStarted = true }

    override fun sims() = listOf(
        SimInfo(1, 1, "Orange F", listOf("Données mobiles", "Appels", "SMS"), false, "5G", 3, true),
        SimInfo(2, 2, "Free Mobile", emptyList(), true, "4G+", 2, false),
    )
}

private val satRandom = java.util.Random(7)

private val sats = listOf(
    Constellation.GPS to 5, Constellation.GPS to 12, Constellation.GPS to 13, Constellation.GPS to 15, Constellation.GPS to 18,
    Constellation.GPS to 20, Constellation.GPS to 25, Constellation.GPS to 29, Constellation.Galileo to 3, Constellation.Galileo to 7,
    Constellation.Galileo to 11, Constellation.Galileo to 24, Constellation.Galileo to 26, Constellation.Galileo to 33,
    Constellation.Glonass to 2, Constellation.Glonass to 8, Constellation.Glonass to 17, Constellation.Glonass to 23,
    Constellation.BeiDou to 6, Constellation.BeiDou to 14, Constellation.BeiDou to 21, Constellation.BeiDou to 26,
    Constellation.BeiDou to 33, Constellation.BeiDou to 42, Constellation.QZSS to 194,
).mapIndexed { i, (c, svid) ->
    val r = satRandom
    val el = 8 + r.nextFloat() * 78
    val cn = 16 + r.nextFloat() * 30
    Satellite(c, svid, cn, el, (i * 137.5f + r.nextFloat() * 40) % 360, cn >= 26 && el >= 12, null)
}

private fun Context.fakeGnss() = object : GnssRepository(this@fakeGnss) {
    val loc = Location(LocationManager.GPS_PROVIDER).apply {
        latitude = 48.85661; longitude = 2.35222; altitude = 42.0; accuracy = 3.2f; speed = 0f; bearing = 184f
    }

    override fun lastKnownLocation() = loc
    override fun status(refreshMs: Long): Flow<GnssState> =
        flowOf(GnssState(sats, loc, FixType.Fix3D, 0.8f, 4100)).onStart { Scenario.gnssStarted = true }

    private fun at(provider: String, dLat: Double, dLon: Double, acc: Float) = Location(provider).apply {
        latitude = loc.latitude + dLat; longitude = loc.longitude + dLon; altitude = 47.0; accuracy = acc
        elapsedRealtimeNanos = android.os.SystemClock.elapsedRealtimeNanos() - 3_000_000_000L
        extras = android.os.Bundle().apply { putInt("satellites", 13) }
    }

    override fun raw(): Flow<com.allnetworktools.data.RawEpoch> = flowOf(GnssFake.epoch(sats))
    override fun navigationMessages(): Flow<com.allnetworktools.data.NavPage> = kotlinx.coroutines.flow.emptyFlow()
    override fun capabilities() = com.allnetworktools.data.GnssCaps(true, true, false, true, true, true, true, false, true)

    override fun positions(refreshMs: Long): Flow<com.allnetworktools.data.PositionSet> = flowOf(
        com.allnetworktools.data.PositionSet(
            gnss = at(LocationManager.GPS_PROVIDER, 0.0, 0.0, 3.2f),
            network = at(LocationManager.NETWORK_PROVIDER, 0.00028, 0.00035, 28f),
            fused = at(LocationManager.FUSED_PROVIDER, 0.00004, 0.00005, 6f),
        ),
    )
}

class FakeApp : AntApplication() {
    override val permissions by lazy { fakePermissions() }
    override val radios by lazy { fakeRadios() }
    override val wifi by lazy { fakeWifi() }
    override val bluetooth by lazy { fakeBluetooth() }
    override val cell by lazy { fakeCell() }
    /** A phone with NFC on (Robolectric has no adapter); no tag ever comes. */
    override val nfc by lazy {
        object : com.allnetworktools.data.nfc.NfcRepository(this) {
            override val hasNfc = true
            override val enabled: kotlinx.coroutines.flow.Flow<Boolean> = kotlinx.coroutines.flow.flowOf(true)
            override fun caps() = super.caps().copy(hce = true)
        }
    }
    override val gnss by lazy { fakeGnss() }
    override val tles by lazy {
        object : com.allnetworktools.data.orbit.TleRepository(null) {
            override suspend fun load(forceRefresh: Boolean) =
                parse(FakeApp::class.java.classLoader!!.getResource("gnss.tle")!!.readText(), System.currentTimeMillis() - 2 * 3_600_000L, false)
        }
    }
    override val towers by lazy {
        object : com.allnetworktools.data.TowerRepository() {
            override suspend fun fetch(q: com.allnetworktools.data.TowerQuery) =
                parse(q, FakeApp::class.java.classLoader!!.getResource("anfr_orange_paris.json")!!.readText(), System.currentTimeMillis())
        }
    }
    override val updater by lazy {
        object : com.allnetworktools.update.AppUpdater(this@FakeApp, "0.1") {
            override suspend fun check(autoInstall: Boolean, force: Boolean) { Scenario.updateChecks++ }
            override suspend fun releases() = listOf(
                com.allnetworktools.update.ReleaseNote("v0.9.3", "2026-10-04T11:43:26Z", "- GNSS : la Manche, la mer du Nord et la Baltique sont nommées sous les satellites\n- Bluetooth : une page complète par traqueur, avec Chaud/Froid et Faire sonner"),
                com.allnetworktools.update.ReleaseNote("v0.9.2", "2026-10-04T10:54:03Z", "- Wi-Fi : jauge de signal redessinée\n- Bluetooth : radar selon la distance estimée\n- Réseau mobile : carte des antennes retirée"),
                com.allnetworktools.update.ReleaseNote("v0.1", "2026-09-01T09:00:00Z", "- Première version"),
            )
        }
    }
    override val sdr by lazy {
        object : com.allnetworktools.data.sdr.SdrRepository(this@FakeApp) {
            override val device: Flow<com.allnetworktools.data.sdr.SdrDevice?> = Scenario.sdrDevice
        }
    }
    override val wifiDirect by lazy {
        object : com.allnetworktools.data.WifiDirectRepository(this@FakeApp) {
            override val supported = true
            override fun peers(): Flow<List<com.allnetworktools.data.P2pPeer>> = flowOf(
                listOf(
                    com.allnetworktools.data.P2pPeer("[TV] Samsung Q80 Series", "7a:bd:3c:11:4e:02", "7-0050F204-1", com.allnetworktools.data.P2pStatus.Available, false, true),
                    com.allnetworktools.data.P2pPeer("DIRECT-6B-HP OfficeJet 8020", "fa:da:0c:51:9a:6b", "3-0050F204-1", com.allnetworktools.data.P2pStatus.Available, true, true),
                    com.allnetworktools.data.P2pPeer("Pixel 9", "3e:11:aa:90:c2:7f", "10-0050F204-5", com.allnetworktools.data.P2pStatus.Unavailable, false, false),
                ),
            )
        }
    }
}

object FakeData {
    val scan get() = com.allnetworktools.scan

    val lan = listOf(
        com.allnetworktools.data.net.LanDevice("192.168.1.254", hostname = "freebox.lan", ms = 1f, isGateway = true, openPorts = setOf(80, 443)),
        com.allnetworktools.data.net.LanDevice("192.168.1.42", isSelf = true),
        com.allnetworktools.data.net.LanDevice("192.168.1.12", hostname = "macbook-air-de-lea.lan", ms = 4f, services = setOf("_companion-link._tcp")),
        com.allnetworktools.data.net.LanDevice("192.168.1.20", hostname = "lgwebostv.lan", ms = 6f, services = setOf("_airplay._tcp")),
        com.allnetworktools.data.net.LanDevice("192.168.1.23", mdnsName = "Chromecast Salon", ms = 5f, services = setOf("_googlecast._tcp")),
        com.allnetworktools.data.net.LanDevice("192.168.1.31", hostname = "hp-laserjet.lan", ms = 9f, openPorts = setOf(9100, 631)),
        com.allnetworktools.data.net.LanDevice("192.168.1.35", mdnsName = "Philips Hue", ms = 3f, services = setOf("_hue._tcp")),
        com.allnetworktools.data.net.LanDevice("192.168.1.102", hostname = "esp32-18f36d.lan", ms = 14f),
    )

    val hops = listOf(
        com.allnetworktools.ui.pages.wifi.Hop(1, "192.168.1.254", "freebox.lan", listOf(1.1f, 0.9f, 1.3f), "Passerelle · réseau local", false),
        com.allnetworktools.ui.pages.wifi.Hop(2, "78.254.1.62", null, listOf(4.6f, 4.2f, 5.1f), "Routeur opérateur", false),
        com.allnetworktools.ui.pages.wifi.Hop(3, null, null, listOf(null, null, null), "ICMP filtré par ce routeur", false),
        com.allnetworktools.ui.pages.wifi.Hop(4, "37.49.237.10", "th2.franceix.net", listOf(6.1f, 6.0f, 6.6f), "Point d'échange Internet", false),
        com.allnetworktools.ui.pages.wifi.Hop(5, "1.1.1.1", "one.one.one.one", listOf(6.4f, 6.2f, 6.5f), "Destination", true),
    )

    val ports = listOf(
        com.allnetworktools.ui.pages.wifi.OpenPort(53, "domain", null, null),
        com.allnetworktools.ui.pages.wifi.OpenPort(80, "http", "nginx · HTTP 200 OK", null),
        com.allnetworktools.ui.pages.wifi.OpenPort(443, "https", "nginx · HTTP 403 Forbidden", null),
        com.allnetworktools.ui.pages.wifi.OpenPort(445, "microsoft-ds", null, "Partage de fichiers exposé sur le réseau"),
    )
}
