package com.allnetworktools.model

import com.allnetworktools.ui.theme.Sym
import com.allnetworktools.R
import com.allnetworktools.util.S

enum class Network(
    private val labelOf: () -> String,
    val icon: String,
) {
    Wifi({ "Wi-Fi" }, Sym.Wifi),
    Bluetooth({ "Bluetooth" }, Sym.Bluetooth),
    Cellular({ S(R.string.mobile_network) }, Sym.CellBars3),
    Gnss({ "GNSS" }, Sym.SatelliteAlt),
    Nfc({ "NFC" }, Sym.Nfc),
    Sdr({ "SDR" }, Sym.Antenna),
    /** Wi-Fi and Bluetooth together, picked by holding both cards at once: no card of its own on the home grid. */
    WifiBt({ "Wi-Fi + Bluetooth" }, Sym.DirectionsCar),
    ;

    /** In the language the app shows now (read each time: the language can change while the app runs). */
    val label: String get() = labelOf()

    /** Has its own card on the home grid. */
    val inGrid: Boolean get() = this != WifiBt

    // Getters rather than constructor arguments: Tool's entries reference Network, so eager
    // initialisation in both directions would leave one side null.

    /** Tool highlighted at the top of the network's Tools page. */
    val featured: Tool
        get() = when (this) {
            Wifi -> Tool.WifiScan
            Bluetooth -> Tool.BleScan
            Cellular -> Tool.CellDetail
            Gnss -> Tool.Sky
            Sdr -> Tool.Spectrum
            Nfc -> Tool.NfcRead
            WifiBt -> Tool.Wardriving
        }
}

/** Where the back arrow of a tool leads. */
sealed interface ToolParent {
    data object Tools : ToolParent
    data object Dashboard : ToolParent
    data class Other(val tool: Tool) : ToolParent
}

enum class Tool(
    val network: Network,
    private val titleOf: () -> String,
    val icon: String,
    val topAction: String? = null,
    val parent: ToolParent = ToolParent.Tools,
    val implemented: Boolean = false,
) {
    WifiScan(Network.Wifi, { S(R.string.wi_fi_scanner) }, Sym.WifiFind, implemented = true),
    Lan(Network.Wifi, { S(R.string.lan_devices) }, Sym.Devices, Sym.Refresh),
    LanDevice(Network.Wifi, { S(R.string.lan_device) }, Sym.Devices, Sym.MoreVert, ToolParent.Other(Lan)),
    Ping(Network.Wifi, { "Ping" }, Sym.NetworkPing, Sym.IosShare),
    Trace(Network.Wifi, { "Traceroute" }, Sym.Route, Sym.IosShare),
    Ports(Network.Wifi, { S(R.string.port_scan) }, Sym.Lan, Sym.IosShare),
    Dns(Network.Wifi, { "DNS Lookup" }, Sym.Dns, Sym.History),
    Speed(Network.Wifi, { S(R.string.speed_test) }, Sym.Speed, Sym.History),
    Whois(Network.Wifi, { "Whois" }, Sym.TravelExplore, Sym.IosShare),
    WifiAudit(Network.Wifi, { S(R.string.wa_title) }, Sym.Shield, Sym.Refresh),
    NearbyAudit(Network.Wifi, { S(R.string.na_title) }, Sym.Radar, Sym.Refresh),
    DeviceAudit(Network.Wifi, { S(R.string.da_short) }, Sym.GppMaybe),
    VpnLeak(Network.Wifi, { S(R.string.vpn_title) }, Sym.Lock, Sym.Refresh),
    DeviceAuditDetail(Network.Wifi, { S(R.string.da_device) }, Sym.DevicesOther, parent = ToolParent.Other(DeviceAudit)),
    WifiDirect(Network.Wifi, { "Wi-Fi Direct" }, Sym.WifiTethering),
    WifiAware(Network.Wifi, { "Wi-Fi Aware" }, Sym.Smartphone),
    Coverage(Network.Wifi, { S(R.string.coverage_map) }, Sym.GridOn),
    WifiRtt(Network.Wifi, { S(R.string.rtt_title) }, Sym.Straighten),
    Censor(Network.Wifi, { S(R.string.cen_title) }, Sym.Public),

    BleScan(Network.Bluetooth, { S(R.string.ble_scanner) }, Sym.BluetoothSearching, implemented = true),
    Gatt(Network.Bluetooth, { S(R.string.ble_device) }, Sym.AccountTree, Sym.MoreVert),
    Paired(Network.Bluetooth, { S(R.string.paired_device) }, Sym.Headphones, Sym.MoreVert, ToolParent.Dashboard),
    Tracker(Network.Bluetooth, { S(R.string.hot_cold) }, Sym.MyLocation),
    UnknownTrackers(Network.Bluetooth, { S(R.string.trackers_title) }, Sym.GppMaybe),
    Glasses(Network.Bluetooth, { S(R.string.glasses_title) }, Sym.Eyeglasses),
    BleAudit(Network.Bluetooth, { S(R.string.bta_title) }, Sym.Shield),
    BleAuditDetail(Network.Bluetooth, { S(R.string.bta_device) }, Sym.Bluetooth, parent = ToolParent.Other(BleAudit)),
    BleLeaks(Network.Bluetooth, { S(R.string.leak_title) }, Sym.PersonSearch),
    BleLeakDetail(Network.Bluetooth, { S(R.string.leak_device) }, Sym.PersonPin, parent = ToolParent.Other(BleLeaks)),
    PairedAccess(Network.Bluetooth, { S(R.string.pa_title) }, Sym.Key),
    TrackerDetail(Network.Bluetooth, { S(R.string.tracker_2) }, Sym.Sell, parent = ToolParent.Other(UnknownTrackers)),
    Beacons(Network.Bluetooth, { S(R.string.beacons) }, Sym.Sensors),
    Earbuds(Network.Bluetooth, { S(R.string.earbuds_battery) }, Sym.Headphones),
    Auracast(Network.Bluetooth, { "Auracast" }, Sym.Podcasts),

    CellDetail(Network.Cellular, { S(R.string.serving_cell) }, Sym.CellTower, Sym.ContentCopy, implemented = true),
    Neighbors(Network.Cellular, { S(R.string.neighbour_cells) }, Sym.CellTower, implemented = true),
    Handover(Network.Cellular, { S(R.string.handover_log) }, Sym.SwapCalls),
    DriveTest(Network.Cellular, { S(R.string.drive_title) }, Sym.Route),
    CellCoverage(Network.Cellular, { S(R.string.cell_coverage_title) }, Sym.GridOn),
    FakeCells(Network.Cellular, { S(R.string.fake_cell_detector) }, Sym.Shield),
    CellAudit(Network.Cellular, { S(R.string.ca_title) }, Sym.VerifiedUser),
    // The Wi-Fi Internet tools again, for mobile data.
    CellSpeed(Network.Cellular, { S(R.string.speed_test) }, Sym.Speed, Sym.History),
    CellPing(Network.Cellular, { "Ping" }, Sym.NetworkPing, Sym.IosShare),
    CellTrace(Network.Cellular, { "Traceroute" }, Sym.Route, Sym.IosShare),
    CellDns(Network.Cellular, { "DNS Lookup" }, Sym.Dns, Sym.History),
    CellWhois(Network.Cellular, { "Whois" }, Sym.TravelExplore, Sym.IosShare),
    CellCensor(Network.Cellular, { S(R.string.cen_title) }, Sym.Public),

    Sky(Network.Gnss, { S(R.string.gnss_sky) }, Sym.SatelliteAlt, implemented = true),
    PositionCompare(Network.Gnss, { S(R.string.compare_positions) }, Sym.ShareLocation, Sym.Refresh),
    GnssIntegrity(Network.Gnss, { S(R.string.jamming_and_spoofing) }, Sym.Shield, Sym.RestartAlt),
    CompassCheck(Network.Gnss, { S(R.string.compass_and_gnss_course) }, Sym.Explore, Sym.RestartAlt),
    GnssClock(Network.Gnss, { S(R.string.atomic_clock) }, Sym.Schedule),
    SkyMask(Network.Gnss, { S(R.string.sky_mask) }, Sym.Radar, Sym.RestartAlt),
    Altitude(Network.Gnss, { S(R.string.altitude) }, Sym.Height, Sym.RestartAlt),
    GalileoAuth(Network.Gnss, { S(R.string.osnma_title) }, Sym.Verified, Sym.RestartAlt),

    NfcRead(Network.Nfc, { S(R.string.nfc_reader) }, Sym.Nfc, implemented = true),
    NfcWrite(Network.Nfc, { S(R.string.nfc_write) }, Sym.Edit),
    NfcCopy(Network.Nfc, { S(R.string.nfc_copy) }, Sym.ContentCopy),
    NfcShare(Network.Nfc, { S(R.string.nfc_share) }, Sym.Smartphone),
    NfcErase(Network.Nfc, { S(R.string.nfc_erase_lock) }, Sym.Delete),
    NfcBank(Network.Nfc, { S(R.string.nfc_bank) }, Sym.CreditCard),
    NfcTransport(Network.Nfc, { S(R.string.transport_title) }, Sym.Train),
    NfcDump(Network.Nfc, { S(R.string.nfc_memory) }, Sym.Memory),
    NfcAntenna(Network.Nfc, { S(R.string.nfc_antenna) }, Sym.Sensors),

    Spectrum(Network.Sdr, { S(R.string.spectrum_analyser) }, Sym.BarChart),
    Adsb(Network.Sdr, { "ADS-B" }, Sym.Flight),
    Sonde(Network.Sdr, { S(R.string.radiosondes) }, Sym.Cloud),
    Ais(Network.Sdr, { "AIS" }, Sym.Boat),
    Aprs(Network.Sdr, { "APRS" }, Sym.Radio),
    Acars(Network.Sdr, { "ACARS" }, Sym.Flight),
    Airband(Network.Sdr, { S(R.string.airband_title) }, Sym.Headphones),
    Meteor(Network.Sdr, { "Meteor-M" }, Sym.SatelliteAlt),
    Fpv(Network.Sdr, { "Drones" }, Sym.Videocam),
    Tpms(Network.Sdr, { "TPMS" }, Sym.TireRepair),
    Pocsag(Network.Sdr, { "POCSAG / FLEX" }, Sym.Sms),
    Cubesat(Network.Sdr, { "CubeSat" }, Sym.SatelliteAlt),
    Lpwan(Network.Sdr, { "LoRaWAN / Sigfox" }, Sym.Hub),
    Meshtastic(Network.Sdr, { "Meshtastic" }, Sym.Hub),
    MeshCore(Network.Sdr, { "MeshCore" }, Sym.Hub),
    AntPlus(Network.Sdr, { "ANT+" }, Sym.Favorite),
    Zigbee(Network.Sdr, { S(R.string.zigbee_title) }, Sym.Hub),
    Sstv(Network.Sdr, { "SSTV" }, Sym.PhotoCamera),
    Hf(Network.Sdr, { "FT8 / WSPR" }, Sym.Podcasts),
    TxHunt(Network.Sdr, { S(R.string.hunt_title) }, Sym.Sensors),
    Uplink(Network.Sdr, { S(R.string.uplink_title) }, Sym.CellTower),
    Zwave(Network.Sdr, { "Z-Wave" }, Sym.Lightbulb),
    Sarsat(Network.Sdr, { S(R.string.sarsat_title) }, Sym.Campaign),
    LoraAprs(Network.Sdr, { "LoRa APRS" }, Sym.Radio),
    Pmr(Network.Sdr, { "PMR446" }, Sym.SettingsInputAntenna),
    Listen(Network.Sdr, { S(R.string.listen_title) }, Sym.Headphones),
    Dect(Network.Sdr, { "DECT" }, Sym.Deskphone),
    Tetra(Network.Sdr, { "TETRA" }, Sym.CellTower),
    Wefax(Network.Sdr, { S(R.string.wefax_title) }, Sym.Cloud),
    Rtty(Network.Sdr, { "RTTY" }, Sym.Description),
    Apt(Network.Sdr, { "NOAA APT" }, Sym.SatelliteAlt),
    ProtoView(Network.Sdr, { "ProtoView" }, Sym.Bolt),
    Nrf24(Network.Sdr, { S(R.string.nrf_title) }, Sym.Mouse),
    Glass(Network.Sdr, { "Looking Glass" }, Sym.BarChart),
    Navtex(Network.Sdr, { "NAVTEX" }, Sym.Boat),
    Hfdl(Network.Sdr, { "HFDL" }, Sym.Flight),
    Ssdv(Network.Sdr, { "SSDV" }, Sym.PhotoCamera),
    Sferics(Network.Sdr, { "Sferics" }, Sym.Bolt),
    Wisun(Network.Sdr, { "Wi-SUN" }, Sym.Hub),
    Tetrapol(Network.Sdr, { "TETRAPOL" }, Sym.CellTower),
    Iridium(Network.Sdr, { "Iridium" }, Sym.SatelliteAlt),
    Gsmr(Network.Sdr, { "GSM-R" }, Sym.CellTower),
    Propagation(Network.Sdr, { S(R.string.prop_title) }, Sym.Public),
    HfText(Network.Sdr, { "CW / PSK31 / MT63" }, Sym.Description),
    Vdl2(Network.Sdr, { "VDL Mode 2" }, Sym.ConnectingAirports),
    Dsc(Network.Sdr, { "DSC" }, Sym.Sailing),
    Wmbus(Network.Sdr, { "Wireless M-Bus" }, Sym.WaterDrop),
    Flarm(Network.Sdr, { "FLARM" }, Sym.Flight),
    Ism(Network.Sdr, { "ISM" }, Sym.Thermostat),
    Dab(Network.Sdr, { "DAB+" }, Sym.MusicNote),
    Locate(Network.Sdr, { S(R.string.locate_title) }, Sym.LocationSearching),
    WifiAttack(Network.Sdr, { S(R.string.ws_title) }, Sym.WifiTetheringError),
    BleSniff(Network.Sdr, { S(R.string.bs_title) }, Sym.BluetoothSearching),
    Gamepads(Network.Sdr, { S(R.string.gp_title) }, Sym.Gamepad),

    Wardriving(Network.WifiBt, { "Wardriving" }, Sym.DirectionsCar, Sym.Settings, implemented = true),
    RemoteId(Network.WifiBt, { S(R.string.drone_detector) }, Sym.Drone),
    HiddenCam(Network.WifiBt, { S(R.string.cam_title) }, Sym.Videocam),
    WardrivingSettings(Network.WifiBt, { S(R.string.wardriving_settings) }, Sym.Settings, parent = ToolParent.Other(Wardriving)),
    ;

    /** In the language the app shows now (read each time: the language can change while the app runs). */
    val title: String get() = titleOf()

    /**
     * Listens with the SDR radio plugged in over USB. HF propagation only reads the Internet, and the controllers' buttons
     * come from the phone: these open without one.
     */
    val needsSdrRadio: Boolean get() = network == Network.Sdr && this != Propagation && this != Gamepads
}
