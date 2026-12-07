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
    val vpnLeak by lazy { com.allnetworktools.ui.pages.wifi.VpnLeakController(app, scope) }
    val cellAudit by lazy { com.allnetworktools.ui.pages.cell.CellAuditController(scope) }
    val deviceAudit by lazy { com.allnetworktools.ui.pages.wifi.DeviceAuditController(scope, lanScanner) }
    val unknownTrackers by lazy { com.allnetworktools.ui.pages.bt.UnknownTrackersController(app, scope) }
    val bleAudit by lazy { com.allnetworktools.ui.pages.bt.BleAuditController(app, scope) }
    val bleLeaks by lazy { com.allnetworktools.ui.pages.bt.BleLeaksController(app.bluetooth) }
    // One HackRF, one tool at a time: starting one stops the other.
    val spectrum: com.allnetworktools.ui.pages.sdr.SpectrumController by lazy {
        com.allnetworktools.ui.pages.sdr.SpectrumController(app.sdr, scope) { com.allnetworktools.data.sdr.SdrHealth.owner = "Spectrum"; airband.stop(); listen.stop(); acars.stop(); adsb.stop(); ais.stop(); ant.stop(); aprs.stop(); cubesat.stop(); dect.stop(); dsc.stop(); flarm.stop(); fpv.stop(); ism.stop(); loraAprs.stop(); lpwan.stop(); meshcore.stop(); meshtastic.stop(); meteor.stop(); pmr.stop(); pocsag.stop(); sarsat.stop(); sonde.stop(); sstv.stop(); hunt.stop(); hf.stop(); tpms.stop(); vdl2.stop(); wmbus.stop(); zigbee.stop(); zwave.stop(); uplink.stop() }
    }
    val adsb: com.allnetworktools.ui.pages.sdr.AdsbController by lazy {
        com.allnetworktools.ui.pages.sdr.AdsbController(app.sdr, scope) { com.allnetworktools.data.sdr.SdrHealth.owner = "Adsb"; airband.stop(); listen.stop(); acars.stop(); ais.stop(); ant.stop(); aprs.stop(); cubesat.stop(); dect.stop(); dsc.stop(); flarm.stop(); fpv.stop(); ism.stop(); loraAprs.stop(); lpwan.stop(); meshcore.stop(); meshtastic.stop(); meteor.stop(); pmr.stop(); pocsag.stop(); sarsat.stop(); sonde.stop(); spectrum.stop(); sstv.stop(); hunt.stop(); hf.stop(); tpms.stop(); vdl2.stop(); wmbus.stop(); zigbee.stop(); zwave.stop(); uplink.stop() }
    }
    val sonde: com.allnetworktools.ui.pages.sdr.SondeController by lazy {
        com.allnetworktools.ui.pages.sdr.SondeController(app.sdr, scope) { com.allnetworktools.data.sdr.SdrHealth.owner = "Sonde"; airband.stop(); listen.stop(); acars.stop(); adsb.stop(); ais.stop(); ant.stop(); aprs.stop(); cubesat.stop(); dect.stop(); dsc.stop(); flarm.stop(); fpv.stop(); ism.stop(); loraAprs.stop(); lpwan.stop(); meshcore.stop(); meshtastic.stop(); meteor.stop(); pmr.stop(); pocsag.stop(); sarsat.stop(); spectrum.stop(); sstv.stop(); hunt.stop(); hf.stop(); tpms.stop(); vdl2.stop(); wmbus.stop(); zigbee.stop(); zwave.stop(); uplink.stop() }
    }
    val ais: com.allnetworktools.ui.pages.sdr.AisController by lazy {
        com.allnetworktools.ui.pages.sdr.AisController(app.sdr, scope) { com.allnetworktools.data.sdr.SdrHealth.owner = "Ais"; airband.stop(); listen.stop(); acars.stop(); adsb.stop(); ant.stop(); aprs.stop(); cubesat.stop(); dect.stop(); dsc.stop(); flarm.stop(); fpv.stop(); ism.stop(); loraAprs.stop(); lpwan.stop(); meshcore.stop(); meshtastic.stop(); meteor.stop(); pmr.stop(); pocsag.stop(); sarsat.stop(); sonde.stop(); spectrum.stop(); sstv.stop(); hunt.stop(); hf.stop(); tpms.stop(); vdl2.stop(); wmbus.stop(); zigbee.stop(); zwave.stop(); uplink.stop() }
    }
    val aprs: com.allnetworktools.ui.pages.sdr.AprsController by lazy {
        com.allnetworktools.ui.pages.sdr.AprsController(app.sdr, scope) { com.allnetworktools.data.sdr.SdrHealth.owner = "Aprs"; airband.stop(); listen.stop(); acars.stop(); adsb.stop(); ais.stop(); ant.stop(); cubesat.stop(); dect.stop(); dsc.stop(); flarm.stop(); fpv.stop(); ism.stop(); loraAprs.stop(); lpwan.stop(); meshcore.stop(); meshtastic.stop(); meteor.stop(); pmr.stop(); pocsag.stop(); sarsat.stop(); sonde.stop(); spectrum.stop(); sstv.stop(); hunt.stop(); hf.stop(); tpms.stop(); vdl2.stop(); wmbus.stop(); zigbee.stop(); zwave.stop(); uplink.stop() }
    }
    val fpv: com.allnetworktools.ui.pages.sdr.FpvController by lazy {
        com.allnetworktools.ui.pages.sdr.FpvController(app.sdr, scope) { com.allnetworktools.data.sdr.SdrHealth.owner = "Fpv"; airband.stop(); listen.stop(); acars.stop(); adsb.stop(); ais.stop(); ant.stop(); aprs.stop(); cubesat.stop(); dect.stop(); dsc.stop(); flarm.stop(); ism.stop(); loraAprs.stop(); lpwan.stop(); meshcore.stop(); meshtastic.stop(); meteor.stop(); pmr.stop(); pocsag.stop(); sarsat.stop(); sonde.stop(); spectrum.stop(); sstv.stop(); hunt.stop(); hf.stop(); tpms.stop(); vdl2.stop(); wmbus.stop(); zigbee.stop(); zwave.stop(); uplink.stop() }
    }
    val acars: com.allnetworktools.ui.pages.sdr.AcarsController by lazy {
        com.allnetworktools.ui.pages.sdr.AcarsController(app.sdr, scope) { com.allnetworktools.data.sdr.SdrHealth.owner = "Acars"; airband.stop(); listen.stop(); adsb.stop(); ais.stop(); ant.stop(); aprs.stop(); cubesat.stop(); dect.stop(); dsc.stop(); flarm.stop(); fpv.stop(); ism.stop(); loraAprs.stop(); lpwan.stop(); meshcore.stop(); meshtastic.stop(); meteor.stop(); pmr.stop(); pocsag.stop(); sarsat.stop(); sonde.stop(); spectrum.stop(); sstv.stop(); hunt.stop(); hf.stop(); tpms.stop(); vdl2.stop(); wmbus.stop(); zigbee.stop(); zwave.stop(); uplink.stop() }
    }
    val meteor: com.allnetworktools.ui.pages.sdr.MeteorController by lazy {
        com.allnetworktools.ui.pages.sdr.MeteorController(app.sdr, app.weatherTles, scope) { com.allnetworktools.data.sdr.SdrHealth.owner = "Meteor"; airband.stop(); listen.stop(); acars.stop(); adsb.stop(); ais.stop(); ant.stop(); aprs.stop(); cubesat.stop(); dect.stop(); dsc.stop(); flarm.stop(); fpv.stop(); ism.stop(); loraAprs.stop(); lpwan.stop(); meshcore.stop(); meshtastic.stop(); pmr.stop(); pocsag.stop(); sarsat.stop(); sonde.stop(); spectrum.stop(); sstv.stop(); hunt.stop(); hf.stop(); tpms.stop(); vdl2.stop(); wmbus.stop(); zigbee.stop(); zwave.stop(); uplink.stop() }
    }
    val tpms: com.allnetworktools.ui.pages.sdr.TpmsController by lazy {
        com.allnetworktools.ui.pages.sdr.TpmsController(app.sdr, scope) { com.allnetworktools.data.sdr.SdrHealth.owner = "Tpms"; airband.stop(); listen.stop(); acars.stop(); adsb.stop(); ais.stop(); ant.stop(); aprs.stop(); cubesat.stop(); dect.stop(); dsc.stop(); flarm.stop(); fpv.stop(); ism.stop(); loraAprs.stop(); lpwan.stop(); meshcore.stop(); meshtastic.stop(); meteor.stop(); pmr.stop(); pocsag.stop(); sarsat.stop(); sonde.stop(); spectrum.stop(); sstv.stop(); hunt.stop(); hf.stop(); vdl2.stop(); wmbus.stop(); zigbee.stop(); zwave.stop(); uplink.stop() }
    }
    val pocsag: com.allnetworktools.ui.pages.sdr.PocsagController by lazy {
        com.allnetworktools.ui.pages.sdr.PocsagController(app.sdr, scope) { com.allnetworktools.data.sdr.SdrHealth.owner = "Pocsag"; airband.stop(); listen.stop(); acars.stop(); adsb.stop(); ais.stop(); ant.stop(); aprs.stop(); cubesat.stop(); dect.stop(); dsc.stop(); flarm.stop(); fpv.stop(); ism.stop(); loraAprs.stop(); lpwan.stop(); meshcore.stop(); meshtastic.stop(); meteor.stop(); pmr.stop(); sarsat.stop(); sonde.stop(); spectrum.stop(); sstv.stop(); hunt.stop(); hf.stop(); tpms.stop(); vdl2.stop(); wmbus.stop(); zigbee.stop(); zwave.stop(); uplink.stop() }
    }
    val ism: com.allnetworktools.ui.pages.sdr.IsmController by lazy {
        com.allnetworktools.ui.pages.sdr.IsmController(app.sdr, scope) { com.allnetworktools.data.sdr.SdrHealth.owner = "Ism"; airband.stop(); listen.stop(); acars.stop(); adsb.stop(); ais.stop(); ant.stop(); aprs.stop(); cubesat.stop(); dect.stop(); dsc.stop(); flarm.stop(); fpv.stop(); loraAprs.stop(); lpwan.stop(); meshcore.stop(); meshtastic.stop(); meteor.stop(); pmr.stop(); pocsag.stop(); sarsat.stop(); sonde.stop(); spectrum.stop(); sstv.stop(); hunt.stop(); hf.stop(); tpms.stop(); vdl2.stop(); wmbus.stop(); zigbee.stop(); zwave.stop(); uplink.stop() }
    }
    val flarm: com.allnetworktools.ui.pages.sdr.FlarmController by lazy {
        com.allnetworktools.ui.pages.sdr.FlarmController(app.sdr, scope) { com.allnetworktools.data.sdr.SdrHealth.owner = "Flarm"; airband.stop(); listen.stop(); acars.stop(); adsb.stop(); ais.stop(); ant.stop(); aprs.stop(); cubesat.stop(); dect.stop(); dsc.stop(); fpv.stop(); ism.stop(); loraAprs.stop(); lpwan.stop(); meshcore.stop(); meshtastic.stop(); meteor.stop(); pmr.stop(); pocsag.stop(); sarsat.stop(); sonde.stop(); spectrum.stop(); sstv.stop(); hunt.stop(); hf.stop(); tpms.stop(); vdl2.stop(); wmbus.stop(); zigbee.stop(); zwave.stop(); uplink.stop() }
    }
    val wmbus: com.allnetworktools.ui.pages.sdr.WmbusController by lazy {
        com.allnetworktools.ui.pages.sdr.WmbusController(app.sdr, scope) { com.allnetworktools.data.sdr.SdrHealth.owner = "Wmbus"; airband.stop(); listen.stop(); acars.stop(); adsb.stop(); ais.stop(); ant.stop(); aprs.stop(); cubesat.stop(); dect.stop(); dsc.stop(); flarm.stop(); fpv.stop(); ism.stop(); loraAprs.stop(); lpwan.stop(); meshcore.stop(); meshtastic.stop(); meteor.stop(); pmr.stop(); pocsag.stop(); sarsat.stop(); sonde.stop(); spectrum.stop(); sstv.stop(); hunt.stop(); hf.stop(); tpms.stop(); vdl2.stop(); zigbee.stop(); zwave.stop(); uplink.stop() }
    }
    val dsc: com.allnetworktools.ui.pages.sdr.DscController by lazy {
        com.allnetworktools.ui.pages.sdr.DscController(app.sdr, scope) { com.allnetworktools.data.sdr.SdrHealth.owner = "Dsc"; airband.stop(); listen.stop(); acars.stop(); adsb.stop(); ais.stop(); ant.stop(); aprs.stop(); cubesat.stop(); dect.stop(); flarm.stop(); fpv.stop(); ism.stop(); loraAprs.stop(); lpwan.stop(); meshcore.stop(); meshtastic.stop(); meteor.stop(); pmr.stop(); pocsag.stop(); sarsat.stop(); sonde.stop(); spectrum.stop(); sstv.stop(); hunt.stop(); hf.stop(); tpms.stop(); vdl2.stop(); wmbus.stop(); zigbee.stop(); zwave.stop(); uplink.stop() }
    }
    val vdl2: com.allnetworktools.ui.pages.sdr.Vdl2Controller by lazy {
        com.allnetworktools.ui.pages.sdr.Vdl2Controller(app.sdr, scope) { com.allnetworktools.data.sdr.SdrHealth.owner = "Vdl2"; airband.stop(); listen.stop(); acars.stop(); adsb.stop(); ais.stop(); ant.stop(); aprs.stop(); cubesat.stop(); dect.stop(); dsc.stop(); flarm.stop(); fpv.stop(); ism.stop(); loraAprs.stop(); lpwan.stop(); meshcore.stop(); meshtastic.stop(); meteor.stop(); pmr.stop(); pocsag.stop(); sarsat.stop(); sonde.stop(); spectrum.stop(); sstv.stop(); hunt.stop(); hf.stop(); tpms.stop(); wmbus.stop(); zigbee.stop(); zwave.stop(); uplink.stop() }
    }
    val uplink: com.allnetworktools.ui.pages.sdr.UplinkController by lazy {
        com.allnetworktools.ui.pages.sdr.UplinkController(app.sdr, scope) { com.allnetworktools.data.sdr.SdrHealth.owner = "Uplink"; dect.stop(); airband.stop(); listen.stop(); acars.stop(); adsb.stop(); ais.stop(); ant.stop(); aprs.stop(); cubesat.stop(); dsc.stop(); flarm.stop(); fpv.stop(); ism.stop(); loraAprs.stop(); lpwan.stop(); meshcore.stop(); meshtastic.stop(); meteor.stop(); pmr.stop(); pocsag.stop(); sarsat.stop(); sonde.stop(); spectrum.stop(); sstv.stop(); hunt.stop(); hf.stop(); tpms.stop(); vdl2.stop(); wmbus.stop(); zigbee.stop(); zwave.stop() }
    }
    val dect: com.allnetworktools.ui.pages.sdr.DectController by lazy {
        com.allnetworktools.ui.pages.sdr.DectController(app.sdr, scope) { com.allnetworktools.data.sdr.SdrHealth.owner = "Dect"; airband.stop(); listen.stop(); acars.stop(); adsb.stop(); ais.stop(); ant.stop(); aprs.stop(); cubesat.stop(); dsc.stop(); flarm.stop(); fpv.stop(); ism.stop(); loraAprs.stop(); lpwan.stop(); meshcore.stop(); meshtastic.stop(); meteor.stop(); pmr.stop(); pocsag.stop(); sarsat.stop(); sonde.stop(); spectrum.stop(); sstv.stop(); hunt.stop(); hf.stop(); tpms.stop(); vdl2.stop(); wmbus.stop(); zigbee.stop(); zwave.stop(); uplink.stop() }
    }
    val pmr: com.allnetworktools.ui.pages.sdr.PmrController by lazy {
        com.allnetworktools.ui.pages.sdr.PmrController(app.sdr, scope) { com.allnetworktools.data.sdr.SdrHealth.owner = "Pmr"; airband.stop(); listen.stop(); acars.stop(); adsb.stop(); ais.stop(); ant.stop(); aprs.stop(); cubesat.stop(); dect.stop(); dsc.stop(); flarm.stop(); fpv.stop(); ism.stop(); loraAprs.stop(); lpwan.stop(); meshcore.stop(); meshtastic.stop(); meteor.stop(); pocsag.stop(); sarsat.stop(); sonde.stop(); spectrum.stop(); sstv.stop(); hunt.stop(); hf.stop(); tpms.stop(); vdl2.stop(); wmbus.stop(); zigbee.stop(); zwave.stop(); uplink.stop() }
    }
    val lpwan: com.allnetworktools.ui.pages.sdr.LpwanController by lazy {
        com.allnetworktools.ui.pages.sdr.LpwanController(app.sdr, scope) { com.allnetworktools.data.sdr.SdrHealth.owner = "Lpwan"; airband.stop(); listen.stop(); acars.stop(); adsb.stop(); ais.stop(); ant.stop(); aprs.stop(); cubesat.stop(); dect.stop(); dsc.stop(); flarm.stop(); fpv.stop(); ism.stop(); loraAprs.stop(); meshcore.stop(); meshtastic.stop(); meteor.stop(); pmr.stop(); pocsag.stop(); sarsat.stop(); sonde.stop(); spectrum.stop(); sstv.stop(); hunt.stop(); hf.stop(); tpms.stop(); vdl2.stop(); wmbus.stop(); zigbee.stop(); zwave.stop(); uplink.stop() }
    }
    val cubesat: com.allnetworktools.ui.pages.sdr.CubesatController by lazy {
        com.allnetworktools.ui.pages.sdr.CubesatController(app.sdr, app.amateurTles, scope) { com.allnetworktools.data.sdr.SdrHealth.owner = "Cubesat"; airband.stop(); listen.stop(); acars.stop(); adsb.stop(); ais.stop(); ant.stop(); aprs.stop(); dect.stop(); dsc.stop(); flarm.stop(); fpv.stop(); ism.stop(); loraAprs.stop(); lpwan.stop(); meshcore.stop(); meshtastic.stop(); meteor.stop(); pmr.stop(); pocsag.stop(); sarsat.stop(); sonde.stop(); spectrum.stop(); sstv.stop(); hunt.stop(); hf.stop(); tpms.stop(); vdl2.stop(); wmbus.stop(); zigbee.stop(); zwave.stop(); uplink.stop() }
    }
    val meshtastic: com.allnetworktools.ui.pages.sdr.MeshtasticController by lazy {
        com.allnetworktools.ui.pages.sdr.MeshtasticController(app.sdr, scope) { com.allnetworktools.data.sdr.SdrHealth.owner = "Meshtastic"; airband.stop(); listen.stop(); acars.stop(); adsb.stop(); ais.stop(); ant.stop(); aprs.stop(); cubesat.stop(); dect.stop(); dsc.stop(); flarm.stop(); fpv.stop(); ism.stop(); loraAprs.stop(); lpwan.stop(); meshcore.stop(); meteor.stop(); pmr.stop(); pocsag.stop(); sarsat.stop(); sonde.stop(); spectrum.stop(); sstv.stop(); hunt.stop(); hf.stop(); tpms.stop(); vdl2.stop(); wmbus.stop(); zigbee.stop(); zwave.stop(); uplink.stop() }
    }
    val meshcore: com.allnetworktools.ui.pages.sdr.MeshCoreController by lazy {
        com.allnetworktools.ui.pages.sdr.MeshCoreController(app.sdr, scope) { com.allnetworktools.data.sdr.SdrHealth.owner = "MeshCore"; airband.stop(); listen.stop(); acars.stop(); adsb.stop(); ais.stop(); ant.stop(); aprs.stop(); cubesat.stop(); dect.stop(); dsc.stop(); flarm.stop(); fpv.stop(); ism.stop(); loraAprs.stop(); lpwan.stop(); meshtastic.stop(); meteor.stop(); pmr.stop(); pocsag.stop(); sarsat.stop(); sonde.stop(); spectrum.stop(); sstv.stop(); hunt.stop(); hf.stop(); tpms.stop(); vdl2.stop(); wmbus.stop(); zigbee.stop(); zwave.stop(); uplink.stop() }
    }
    val loraAprs: com.allnetworktools.ui.pages.sdr.LoraAprsController by lazy {
        com.allnetworktools.ui.pages.sdr.LoraAprsController(app.sdr, scope) { com.allnetworktools.data.sdr.SdrHealth.owner = "LoraAprs"; airband.stop(); listen.stop(); acars.stop(); adsb.stop(); ais.stop(); ant.stop(); aprs.stop(); cubesat.stop(); dect.stop(); dsc.stop(); flarm.stop(); fpv.stop(); ism.stop(); lpwan.stop(); meshcore.stop(); meshtastic.stop(); meteor.stop(); pmr.stop(); pocsag.stop(); sarsat.stop(); sonde.stop(); spectrum.stop(); sstv.stop(); hunt.stop(); hf.stop(); tpms.stop(); vdl2.stop(); wmbus.stop(); zigbee.stop(); zwave.stop(); uplink.stop() }
    }
    val sarsat: com.allnetworktools.ui.pages.sdr.SarsatController by lazy {
        com.allnetworktools.ui.pages.sdr.SarsatController(app.sdr, scope) { com.allnetworktools.data.sdr.SdrHealth.owner = "Sarsat"; airband.stop(); listen.stop(); acars.stop(); adsb.stop(); ais.stop(); ant.stop(); aprs.stop(); cubesat.stop(); dect.stop(); dsc.stop(); flarm.stop(); fpv.stop(); ism.stop(); loraAprs.stop(); lpwan.stop(); meshcore.stop(); meshtastic.stop(); meteor.stop(); pmr.stop(); pocsag.stop(); sonde.stop(); spectrum.stop(); sstv.stop(); hunt.stop(); hf.stop(); tpms.stop(); vdl2.stop(); wmbus.stop(); zigbee.stop(); zwave.stop(); uplink.stop() }
    }
    val zwave: com.allnetworktools.ui.pages.sdr.ZwaveController by lazy {
        com.allnetworktools.ui.pages.sdr.ZwaveController(app.sdr, scope) { com.allnetworktools.data.sdr.SdrHealth.owner = "Zwave"; airband.stop(); listen.stop(); acars.stop(); adsb.stop(); ais.stop(); ant.stop(); aprs.stop(); cubesat.stop(); dect.stop(); dsc.stop(); flarm.stop(); fpv.stop(); ism.stop(); loraAprs.stop(); lpwan.stop(); meshcore.stop(); meshtastic.stop(); meteor.stop(); pmr.stop(); pocsag.stop(); sarsat.stop(); sonde.stop(); spectrum.stop(); sstv.stop(); hunt.stop(); hf.stop(); tpms.stop(); vdl2.stop(); wmbus.stop(); zigbee.stop(); uplink.stop() }
    }
    val hunt: com.allnetworktools.ui.pages.sdr.TxHuntController by lazy {
        com.allnetworktools.ui.pages.sdr.TxHuntController(app.sdr, scope) { com.allnetworktools.data.sdr.SdrHealth.owner = "Hunt"; hf.stop(); airband.stop(); listen.stop(); acars.stop(); adsb.stop(); ais.stop(); ant.stop(); aprs.stop(); cubesat.stop(); dect.stop(); dsc.stop(); flarm.stop(); fpv.stop(); ism.stop(); loraAprs.stop(); lpwan.stop(); meshcore.stop(); meshtastic.stop(); meteor.stop(); pmr.stop(); pocsag.stop(); sarsat.stop(); sonde.stop(); spectrum.stop(); sstv.stop(); tpms.stop(); vdl2.stop(); wmbus.stop(); zigbee.stop(); zwave.stop(); uplink.stop() }
    }
    val hf: com.allnetworktools.ui.pages.sdr.HfController by lazy {
        com.allnetworktools.ui.pages.sdr.HfController(app.sdr, scope) { com.allnetworktools.data.sdr.SdrHealth.owner = "Hf"; airband.stop(); listen.stop(); acars.stop(); adsb.stop(); ais.stop(); ant.stop(); aprs.stop(); cubesat.stop(); dect.stop(); dsc.stop(); flarm.stop(); fpv.stop(); ism.stop(); loraAprs.stop(); lpwan.stop(); meshcore.stop(); meshtastic.stop(); meteor.stop(); pmr.stop(); pocsag.stop(); sarsat.stop(); sonde.stop(); spectrum.stop(); sstv.stop(); hunt.stop(); tpms.stop(); vdl2.stop(); wmbus.stop(); zigbee.stop(); zwave.stop(); uplink.stop() }
    }
    val sstv: com.allnetworktools.ui.pages.sdr.SstvController by lazy {
        com.allnetworktools.ui.pages.sdr.SstvController(app.sdr, scope) { com.allnetworktools.data.sdr.SdrHealth.owner = "Sstv"; hunt.stop(); hf.stop(); airband.stop(); listen.stop(); acars.stop(); adsb.stop(); ais.stop(); ant.stop(); aprs.stop(); cubesat.stop(); dect.stop(); dsc.stop(); flarm.stop(); fpv.stop(); ism.stop(); loraAprs.stop(); lpwan.stop(); meshcore.stop(); meshtastic.stop(); meteor.stop(); pmr.stop(); pocsag.stop(); sarsat.stop(); sonde.stop(); spectrum.stop(); tpms.stop(); vdl2.stop(); wmbus.stop(); zigbee.stop(); zwave.stop(); uplink.stop() }
    }
    val zigbee: com.allnetworktools.ui.pages.sdr.ZigbeeController by lazy {
        com.allnetworktools.ui.pages.sdr.ZigbeeController(app.sdr, scope) { com.allnetworktools.data.sdr.SdrHealth.owner = "Zigbee"; airband.stop(); listen.stop(); acars.stop(); adsb.stop(); ais.stop(); ant.stop(); aprs.stop(); cubesat.stop(); dect.stop(); dsc.stop(); flarm.stop(); fpv.stop(); ism.stop(); loraAprs.stop(); lpwan.stop(); meshcore.stop(); meshtastic.stop(); meteor.stop(); pmr.stop(); pocsag.stop(); sarsat.stop(); sonde.stop(); spectrum.stop(); sstv.stop(); hunt.stop(); hf.stop(); tpms.stop(); vdl2.stop(); wmbus.stop(); zwave.stop(); uplink.stop() }
    }
    val ant: com.allnetworktools.ui.pages.sdr.AntController by lazy {
        com.allnetworktools.ui.pages.sdr.AntController(app.sdr, scope) { com.allnetworktools.data.sdr.SdrHealth.owner = "AntPlus"; airband.stop(); listen.stop(); acars.stop(); adsb.stop(); ais.stop(); aprs.stop(); cubesat.stop(); dect.stop(); dsc.stop(); flarm.stop(); fpv.stop(); ism.stop(); loraAprs.stop(); lpwan.stop(); meshcore.stop(); meshtastic.stop(); meteor.stop(); pmr.stop(); pocsag.stop(); sarsat.stop(); sonde.stop(); spectrum.stop(); sstv.stop(); hunt.stop(); hf.stop(); tpms.stop(); vdl2.stop(); wmbus.stop(); zigbee.stop(); zwave.stop(); uplink.stop() }
    }
    val airband: com.allnetworktools.ui.pages.sdr.AirbandController by lazy {
        com.allnetworktools.ui.pages.sdr.AirbandController(app.sdr, scope) { com.allnetworktools.data.sdr.SdrHealth.owner = "Airband"; listen.stop(); acars.stop(); adsb.stop(); ais.stop(); ant.stop(); aprs.stop(); cubesat.stop(); dect.stop(); dsc.stop(); flarm.stop(); fpv.stop(); ism.stop(); loraAprs.stop(); lpwan.stop(); meshcore.stop(); meshtastic.stop(); meteor.stop(); pmr.stop(); pocsag.stop(); sarsat.stop(); sonde.stop(); spectrum.stop(); sstv.stop(); hunt.stop(); hf.stop(); tpms.stop(); vdl2.stop(); wmbus.stop(); zigbee.stop(); zwave.stop(); uplink.stop() }
    }
    val listen: com.allnetworktools.ui.pages.sdr.ListenController by lazy {
        com.allnetworktools.ui.pages.sdr.ListenController(app.sdr, scope) { com.allnetworktools.data.sdr.SdrHealth.owner = "Listen"; airband.stop(); acars.stop(); adsb.stop(); ais.stop(); ant.stop(); aprs.stop(); cubesat.stop(); dect.stop(); dsc.stop(); flarm.stop(); fpv.stop(); ism.stop(); loraAprs.stop(); lpwan.stop(); meshcore.stop(); meshtastic.stop(); meteor.stop(); pmr.stop(); pocsag.stop(); sarsat.stop(); sonde.stop(); spectrum.stop(); sstv.stop(); hunt.stop(); hf.stop(); tpms.stop(); vdl2.stop(); wmbus.stop(); zigbee.stop(); zwave.stop(); uplink.stop() }
    }
    val skyView = androidx.compose.runtime.mutableStateOf(com.allnetworktools.ui.pages.gnss.SkyView.Sky)
}
