package com.allnetworktools.ui.tools

import com.allnetworktools.AntApplication
import com.allnetworktools.data.net.LanScanner
import com.allnetworktools.ui.pages.bt.GattController
import com.allnetworktools.ui.pages.bt.TrackerController
import com.allnetworktools.ui.pages.wifi.DnsController
import com.allnetworktools.ui.pages.wifi.LanController
import com.allnetworktools.ui.pages.wifi.LanDeviceController
import com.allnetworktools.ui.pages.wifi.PingController
import com.allnetworktools.ui.pages.wifi.PortsController
import com.allnetworktools.ui.pages.wifi.SpeedController
import com.allnetworktools.ui.pages.wifi.TraceController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** One controller per tool, owned by the ViewModel so a scan survives navigating away and back. */
class ToolsHub(private val app: AntApplication, private val scope: CoroutineScope) {
    private val lanScanner by lazy { LanScanner(app) }

    val lan by lazy { LanController(scope, lanScanner) }
    val lanDevice by lazy { LanDeviceController(scope, lanScanner) }
    val nfc by lazy { com.allnetworktools.ui.pages.nfc.NfcController(app, app.nfc, scope) }
    val hiddenCam by lazy { com.allnetworktools.ui.pages.wardrive.HiddenCamController(scope, lanScanner) }
    val ping by lazy { PingController(scope) }
    val trace by lazy { TraceController(scope) }
    val ports by lazy { PortsController(scope) }
    val dns by lazy { DnsController(scope) }
    val speed by lazy { SpeedController(scope) }
    // The same tools for mobile data: their own state, as they run in turns, never together.
    val cellPing by lazy { PingController(scope) }
    val cellTrace by lazy { TraceController(scope) }
    val cellDns by lazy { DnsController(scope).also { it.systemDns = "" } }
    val cellSpeed by lazy { SpeedController(scope) }
    val cellWhois by lazy { com.allnetworktools.ui.pages.wifi.WhoisController(scope) }
    val censor by lazy { com.allnetworktools.ui.pages.wifi.CensorController(scope) }
    val cellCensor by lazy { com.allnetworktools.ui.pages.wifi.CensorController(scope) }
    val coverage = com.allnetworktools.ui.pages.wifi.CoverageController()
    val cellCoverage = com.allnetworktools.ui.pages.wifi.CoverageController()
    val whois by lazy { com.allnetworktools.ui.pages.wifi.WhoisController(scope) }
    val bleFilter = com.allnetworktools.ui.pages.bt.BleFilterState()
    val gatt by lazy { GattController(app, scope, app.bluetooth.identities) }
    val bleIdentify by lazy { com.allnetworktools.ui.pages.bt.BleIdentifyController(scope, app.bluetooth) }
    val tracker by lazy { TrackerController(app, scope) }
    val positionCompare = com.allnetworktools.ui.pages.gnss.PositionCompareController()
    val integrity = com.allnetworktools.ui.pages.gnss.IntegrityController()
    val compassCheck = com.allnetworktools.ui.pages.gnss.CompassController()
    val skyMask = com.allnetworktools.ui.pages.gnss.SkyMaskController()
    val altitude = com.allnetworktools.ui.pages.gnss.AltitudeController()
    val osnma = com.allnetworktools.ui.pages.gnss.OsnmaController()
    private val probes by lazy { com.allnetworktools.data.RealProbes() }
    private val links by lazy { com.allnetworktools.data.LinkReader(app) }
    val wifiAudit by lazy { com.allnetworktools.ui.pages.wifi.WifiAuditController(probes, links, scope) }
    val nearbyAudit by lazy { com.allnetworktools.ui.pages.wifi.NearbyAuditController(scope) }
    val vpnLeak by lazy { com.allnetworktools.ui.pages.wifi.VpnLeakController(app, scope) }
    val cellAudit by lazy { com.allnetworktools.ui.pages.cell.CellAuditController(scope) }
    val deviceAudit by lazy { com.allnetworktools.ui.pages.wifi.DeviceAuditController(scope, lanScanner) }
    val unknownTrackers by lazy { com.allnetworktools.ui.pages.bt.UnknownTrackersController(app, scope) }
    val bleAudit by lazy { com.allnetworktools.ui.pages.bt.BleAuditController(app, scope) }
    val bleLeaks by lazy { com.allnetworktools.ui.pages.bt.BleLeaksController(app.bluetooth) }
    // One radio, one tool at a time: starting one stops the others (those created so far; the rest are not running).
    private val sdrStops = LinkedHashMap<String, () -> Unit>()

    private fun takeSdr(owner: String) {
        com.allnetworktools.data.sdr.SdrHealth.owner = owner
        for ((name, stop) in sdrStops.entries.toList()) if (name != owner) stop()
    }

    /** An SDR tool's controller, made on first use and given [takeSdr] to call when it takes the radio. */
    private fun <T> sdrTool(owner: String, stop: (T) -> Unit, make: (() -> Unit) -> T): Lazy<T> = lazy {
        make { takeSdr(owner) }.also { c -> sdrStops[owner] = { stop(c) }; sdrActive[owner] = activeOf(c as Any) }
    }

    /** Whether each tool created so far is receiving (its running or starting state, read as Compose state). */
    private val sdrActive = androidx.compose.runtime.mutableStateMapOf<String, () -> Boolean>()

    private fun activeOf(c: Any): () -> Boolean {
        val getters = c.javaClass.methods.filter { it.parameterCount == 0 && it.returnType == Boolean::class.javaPrimitiveType && it.name in setOf("getRunning", "getStarting") }
        return { getters.any { runCatching { it.invoke(c) as Boolean }.getOrDefault(false) } }
    }

    /** The tool receiving now, by name, for the notification; null when none. */
    private fun receivingTool(): String? = sdrActive.entries.firstOrNull { it.value() }?.key?.let { owner ->
        val name = if (owner == "Hunt") "TxHunt" else owner
        com.allnetworktools.model.Tool.entries.firstOrNull { it.name == name }?.let { t -> runCatching { t.title }.getOrNull() } ?: owner
    }

    init {
        // A notification while an SDR tool receives, with the app out of sight too; its Stop button stops every tool.
        com.allnetworktools.data.sdr.SdrSession.stopAll = { scope.launch { sdrStops.values.toList().forEach { it() } } }
        scope.launch {
            androidx.compose.runtime.snapshotFlow { receivingTool() }.collect { name -> com.allnetworktools.data.sdr.SdrSession.update(app, name) }
        }
    }

    val spectrum: com.allnetworktools.ui.pages.sdr.SpectrumController by sdrTool("Spectrum", { it.stop() }) { com.allnetworktools.ui.pages.sdr.SpectrumController(app.sdr, scope, it) }
    val adsb: com.allnetworktools.ui.pages.sdr.AdsbController by sdrTool("Adsb", { it.stop() }) { com.allnetworktools.ui.pages.sdr.AdsbController(app.sdr, scope, it) }
    val sonde: com.allnetworktools.ui.pages.sdr.SondeController by sdrTool("Sonde", { it.stop() }) { com.allnetworktools.ui.pages.sdr.SondeController(app.sdr, scope, it) }
    val ais: com.allnetworktools.ui.pages.sdr.AisController by sdrTool("Ais", { it.stop() }) { com.allnetworktools.ui.pages.sdr.AisController(app.sdr, scope, it) }
    val aprs: com.allnetworktools.ui.pages.sdr.AprsController by sdrTool("Aprs", { it.stop() }) { com.allnetworktools.ui.pages.sdr.AprsController(app.sdr, scope, it) }
    val fpv: com.allnetworktools.ui.pages.sdr.FpvController by sdrTool("Fpv", { it.stop() }) { com.allnetworktools.ui.pages.sdr.FpvController(app.sdr, scope, it) }
    val acars: com.allnetworktools.ui.pages.sdr.AcarsController by sdrTool("Acars", { it.stop() }) { com.allnetworktools.ui.pages.sdr.AcarsController(app.sdr, scope, it) }
    val meteor: com.allnetworktools.ui.pages.sdr.MeteorController by sdrTool("Meteor", { it.stop() }) { com.allnetworktools.ui.pages.sdr.MeteorController(app.sdr, app.weatherTles, scope, it) }
    val tpms: com.allnetworktools.ui.pages.sdr.TpmsController by sdrTool("Tpms", { it.stop() }) { com.allnetworktools.ui.pages.sdr.TpmsController(app.sdr, scope, it) }
    val pocsag: com.allnetworktools.ui.pages.sdr.PocsagController by sdrTool("Pocsag", { it.stop() }) { com.allnetworktools.ui.pages.sdr.PocsagController(app.sdr, scope, it) }
    val ism: com.allnetworktools.ui.pages.sdr.IsmController by sdrTool("Ism", { it.stop() }) { com.allnetworktools.ui.pages.sdr.IsmController(app.sdr, scope, it) }
    val flarm: com.allnetworktools.ui.pages.sdr.FlarmController by sdrTool("Flarm", { it.stop() }) { com.allnetworktools.ui.pages.sdr.FlarmController(app.sdr, scope, it) }
    val wmbus: com.allnetworktools.ui.pages.sdr.WmbusController by sdrTool("Wmbus", { it.stop() }) { com.allnetworktools.ui.pages.sdr.WmbusController(app.sdr, scope, it) }
    val dsc: com.allnetworktools.ui.pages.sdr.DscController by sdrTool("Dsc", { it.stop() }) { com.allnetworktools.ui.pages.sdr.DscController(app.sdr, scope, it) }
    val vdl2: com.allnetworktools.ui.pages.sdr.Vdl2Controller by sdrTool("Vdl2", { it.stop() }) { com.allnetworktools.ui.pages.sdr.Vdl2Controller(app.sdr, scope, it) }
    val uplink: com.allnetworktools.ui.pages.sdr.UplinkController by sdrTool("Uplink", { it.stop() }) { com.allnetworktools.ui.pages.sdr.UplinkController(app.sdr, scope, it) }
    val dect: com.allnetworktools.ui.pages.sdr.DectController by sdrTool("Dect", { it.stop() }) { com.allnetworktools.ui.pages.sdr.DectController(app.sdr, scope, it) }
    val tetra: com.allnetworktools.ui.pages.sdr.TetraController by sdrTool("Tetra", { it.stop() }) { com.allnetworktools.ui.pages.sdr.TetraController(app.sdr, scope, it) }
    val wefax: com.allnetworktools.ui.pages.sdr.WefaxController by sdrTool("Wefax", { it.stop() }) { com.allnetworktools.ui.pages.sdr.WefaxController(app.sdr, scope, it) }
    val rtty: com.allnetworktools.ui.pages.sdr.RttyController by sdrTool("Rtty", { it.stop() }) { com.allnetworktools.ui.pages.sdr.RttyController(app.sdr, scope, it) }
    val apt: com.allnetworktools.ui.pages.sdr.AptController by sdrTool("Apt", { it.stop() }) { com.allnetworktools.ui.pages.sdr.AptController(app.sdr, scope, it) }
    val protoView: com.allnetworktools.ui.pages.sdr.ProtoViewController by sdrTool("ProtoView", { it.stop() }) { com.allnetworktools.ui.pages.sdr.ProtoViewController(app.sdr, scope, it) }
    val nrf24: com.allnetworktools.ui.pages.sdr.Nrf24Controller by sdrTool("Nrf24", { it.stop() }) { com.allnetworktools.ui.pages.sdr.Nrf24Controller(app.sdr, scope, it) }
    val hfText: com.allnetworktools.ui.pages.sdr.HfTextController by sdrTool("HfText", { it.stop() }) { com.allnetworktools.ui.pages.sdr.HfTextController(app.sdr, scope, it) }
    val navtex: com.allnetworktools.ui.pages.sdr.NavtexController by sdrTool("Navtex", { it.stop() }) { com.allnetworktools.ui.pages.sdr.NavtexController(app.sdr, scope, it) }
    val hfdl: com.allnetworktools.ui.pages.sdr.HfdlController by sdrTool("Hfdl", { it.stop() }) { com.allnetworktools.ui.pages.sdr.HfdlController(app.sdr, scope, it) }
    val ssdv: com.allnetworktools.ui.pages.sdr.SsdvController by sdrTool("Ssdv", { it.stop() }) { com.allnetworktools.ui.pages.sdr.SsdvController(app.sdr, scope, it) }
    val sferics: com.allnetworktools.ui.pages.sdr.SfericsController by sdrTool("Sferics", { it.stop() }) { com.allnetworktools.ui.pages.sdr.SfericsController(app.sdr, scope, it) }
    val wisun: com.allnetworktools.ui.pages.sdr.WisunController by sdrTool("Wisun", { it.stop() }) { com.allnetworktools.ui.pages.sdr.WisunController(app.sdr, scope, it) }
    val tetrapol: com.allnetworktools.ui.pages.sdr.TetrapolController by sdrTool("Tetrapol", { it.stop() }) { com.allnetworktools.ui.pages.sdr.TetrapolController(app.sdr, scope, it) }
    val iridium: com.allnetworktools.ui.pages.sdr.IridiumController by sdrTool("Iridium", { it.stop() }) { com.allnetworktools.ui.pages.sdr.IridiumController(app.sdr, scope, it) }
    val gsmr: com.allnetworktools.ui.pages.sdr.GsmrController by sdrTool("Gsmr", { it.stop() }) { com.allnetworktools.ui.pages.sdr.GsmrController(app.sdr, scope, it) }
    val propagation by lazy { com.allnetworktools.ui.pages.sdr.PropagationController(scope) }
    val glass: com.allnetworktools.ui.pages.sdr.GlassController by sdrTool("Glass", { it.stop() }) { com.allnetworktools.ui.pages.sdr.GlassController(app.sdr, scope, it) }
    val pmr: com.allnetworktools.ui.pages.sdr.PmrController by sdrTool("Pmr", { it.stop() }) { com.allnetworktools.ui.pages.sdr.PmrController(app.sdr, scope, it) }
    val lpwan: com.allnetworktools.ui.pages.sdr.LpwanController by sdrTool("Lpwan", { it.stop() }) { com.allnetworktools.ui.pages.sdr.LpwanController(app.sdr, scope, it) }
    val cubesat: com.allnetworktools.ui.pages.sdr.CubesatController by sdrTool("Cubesat", { it.stop() }) { com.allnetworktools.ui.pages.sdr.CubesatController(app.sdr, app.amateurTles, scope, it) }
    val meshtastic: com.allnetworktools.ui.pages.sdr.MeshtasticController by sdrTool("Meshtastic", { it.stop() }) { com.allnetworktools.ui.pages.sdr.MeshtasticController(app.sdr, scope, it) }
    val meshcore: com.allnetworktools.ui.pages.sdr.MeshCoreController by sdrTool("MeshCore", { it.stop() }) { com.allnetworktools.ui.pages.sdr.MeshCoreController(app.sdr, scope, it) }
    val loraAprs: com.allnetworktools.ui.pages.sdr.LoraAprsController by sdrTool("LoraAprs", { it.stop() }) { com.allnetworktools.ui.pages.sdr.LoraAprsController(app.sdr, scope, it) }
    val sarsat: com.allnetworktools.ui.pages.sdr.SarsatController by sdrTool("Sarsat", { it.stop() }) { com.allnetworktools.ui.pages.sdr.SarsatController(app.sdr, scope, it) }
    val zwave: com.allnetworktools.ui.pages.sdr.ZwaveController by sdrTool("Zwave", { it.stop() }) { com.allnetworktools.ui.pages.sdr.ZwaveController(app.sdr, scope, it) }
    val hunt: com.allnetworktools.ui.pages.sdr.TxHuntController by sdrTool("Hunt", { it.stop() }) { com.allnetworktools.ui.pages.sdr.TxHuntController(app.sdr, scope, it) }
    val hf: com.allnetworktools.ui.pages.sdr.HfController by sdrTool("Hf", { it.stop() }) { com.allnetworktools.ui.pages.sdr.HfController(app.sdr, scope, it) }
    val sstv: com.allnetworktools.ui.pages.sdr.SstvController by sdrTool("Sstv", { it.stop() }) { com.allnetworktools.ui.pages.sdr.SstvController(app.sdr, scope, it) }
    val zigbee: com.allnetworktools.ui.pages.sdr.ZigbeeController by sdrTool("Zigbee", { it.stop() }) { com.allnetworktools.ui.pages.sdr.ZigbeeController(app.sdr, scope, it) }
    val ant: com.allnetworktools.ui.pages.sdr.AntController by sdrTool("AntPlus", { it.stop() }) { com.allnetworktools.ui.pages.sdr.AntController(app.sdr, scope, it) }
    val airband: com.allnetworktools.ui.pages.sdr.AirbandController by sdrTool("Airband", { it.stop() }) { com.allnetworktools.ui.pages.sdr.AirbandController(app.sdr, scope, it) }
    val dab: com.allnetworktools.ui.pages.sdr.DabController by sdrTool("Dab", { it.stop() }) { com.allnetworktools.ui.pages.sdr.DabController(app, app.sdr, scope, it) }
    val locate: com.allnetworktools.ui.pages.sdr.LocateController by sdrTool("Locate", { it.end() }) { com.allnetworktools.ui.pages.sdr.LocateController(app, app.gnss, app.sdr, scope, it) }
    val bleSniff: com.allnetworktools.ui.pages.sdr.BleSniffController by sdrTool("BleSniff", { it.stop() }) { com.allnetworktools.ui.pages.sdr.BleSniffController(app.sdr, scope, it) }
    val wifiAttack: com.allnetworktools.ui.pages.sdr.WifiAttackController by sdrTool("WifiAttack", { it.stop() }) { com.allnetworktools.ui.pages.sdr.WifiAttackController(app, app.sdr, scope, it) }
    val listen: com.allnetworktools.ui.pages.sdr.ListenController by sdrTool("Listen", { it.stop() }) { com.allnetworktools.ui.pages.sdr.ListenController(app.sdr, scope, it) }
    val skyView = androidx.compose.runtime.mutableStateOf(com.allnetworktools.ui.pages.gnss.SkyView.Sky)
}
