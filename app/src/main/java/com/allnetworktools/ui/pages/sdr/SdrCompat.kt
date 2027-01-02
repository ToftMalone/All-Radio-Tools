package com.allnetworktools.ui.pages.sdr

import com.allnetworktools.data.sdr.SdrDevice
import com.allnetworktools.model.Tool

/** What an SDR tool asks of the radio: a sample rate, and the bands it listens on (any one of them is enough). */
private class SdrNeed(val rate: Int, vararg mhz: Pair<Double, Double>) {
    val bands = mhz.map { (a, b) -> (a * 1e6).toLong()..(b * 1e6).toLong() }
}

private val NEEDS: Map<Tool, SdrNeed> = mapOf(
    Tool.Adsb to SdrNeed(2_400_000, 1089.0 to 1091.0),
    Tool.Sonde to SdrNeed(2_000_000, 400.0 to 406.0),
    Tool.Ais to SdrNeed(2_304_000, 161.9 to 162.1),
    Tool.Meteor to SdrNeed(2_304_000, 137.0 to 138.0),
    Tool.Aprs to SdrNeed(2_000_000, 144.7 to 144.9),
    Tool.Acars to SdrNeed(2_400_000, 130.0 to 132.0),
    Tool.Fpv to SdrNeed(20_000_000, 5650.0 to 5950.0),
    Tool.Tpms to SdrNeed(2_000_000, 314.0 to 316.0, 433.0 to 435.0),
    Tool.Pocsag to SdrNeed(2_000_000, 169.0 to 170.0, 439.0 to 467.0),
    Tool.Cubesat to SdrNeed(2_000_000, 144.0 to 146.0, 435.0 to 438.0),
    Tool.Lpwan to SdrNeed(2_000_000, 867.0 to 869.0),
    Tool.Meshtastic to SdrNeed(2_000_000, 433.0 to 435.0, 868.0 to 870.0),
    Tool.MeshCore to SdrNeed(2_000_000, 868.0 to 870.0),
    Tool.AntPlus to SdrNeed(4_000_000, 2455.0 to 2459.0),
    Tool.Zigbee to SdrNeed(4_000_000, 2405.0 to 2480.0),
    Tool.Sstv to SdrNeed(2_000_000, 144.0 to 146.0),
    Tool.Hf to SdrNeed(2_400_000, 7.0 to 7.1, 14.0 to 14.1, 28.0 to 28.2, 50.2 to 50.4, 144.1 to 144.5),
    Tool.Zwave to SdrNeed(2_000_000, 868.0 to 870.0),
    Tool.Sarsat to SdrNeed(2_000_000, 406.0 to 406.1),
    Tool.LoraAprs to SdrNeed(2_000_000, 433.0 to 435.0),
    Tool.Pmr to SdrNeed(2_000_000, 446.0 to 446.2),
    Tool.Dect to SdrNeed(4_608_000, 1880.0 to 1900.0),
    Tool.Tetra to SdrNeed(2_304_000, 380.0 to 470.0),
    Tool.Wefax to SdrNeed(2_400_000, 3.8 to 13.9),
    Tool.Rtty to SdrNeed(2_400_000, 4.5 to 14.1),
    Tool.Uplink to SdrNeed(2_400_000, 703.0 to 748.0, 824.0 to 915.0, 1710.0 to 1785.0, 1850.0 to 1980.0, 2500.0 to 2570.0),
    Tool.Vdl2 to SdrNeed(2_000_000, 136.0 to 137.0),
    Tool.Airband to SdrNeed(2_000_000, 118.0 to 137.0),
    Tool.Dsc to SdrNeed(2_000_000, 156.0 to 157.0),
    Tool.Wmbus to SdrNeed(2_000_000, 868.0 to 869.5),
    Tool.Flarm to SdrNeed(2_000_000, 868.0 to 869.0),
    Tool.Ism to SdrNeed(2_000_000, 314.0 to 316.0, 433.0 to 435.0, 867.0 to 869.0),
    Tool.Listen to SdrNeed(2_000_000),
    Tool.Dab to SdrNeed(2_048_000, 174.0 to 240.0),
    Tool.Locate to SdrNeed(2_000_000),
    Tool.WifiAttack to SdrNeed(5_000_000, 2400.0 to 2500.0),
    Tool.BleSniff to SdrNeed(4_000_000, 2400.0 to 2484.0),
    Tool.Spectrum to SdrNeed(2_000_000),
    Tool.Apt to SdrNeed(2_400_000, 137.0 to 138.0),
    Tool.ProtoView to SdrNeed(2_000_000),
    Tool.Nrf24 to SdrNeed(8_000_000, 2400.0 to 2484.0),
    Tool.Glass to SdrNeed(20_000_000, 1.0 to 6000.0),
    Tool.Navtex to SdrNeed(2_400_000, 0.49 to 0.52),
    Tool.Hfdl to SdrNeed(2_400_000, 8.8 to 9.0, 10.0 to 10.1, 11.3 to 11.4),
    Tool.Ssdv to SdrNeed(2_400_000, 434.0 to 434.8),
    Tool.Sferics to SdrNeed(2_400_000, 1.9 to 2.1),
    Tool.Wisun to SdrNeed(2_000_000, 863.0 to 870.0),
    Tool.Tetrapol to SdrNeed(2_048_000, 60.0 to 520.0),
    Tool.Iridium to SdrNeed(2_000_000, 1616.0 to 1627.0),
    Tool.Gsmr to SdrNeed(4_333_333, 921.0 to 925.0),
    Tool.HfText to SdrNeed(2_400_000, 7.0 to 7.1, 14.0 to 14.1),
    Tool.Gamepads to SdrNeed(4_000_000, 2402.0 to 2480.0),
)

/** Whether [tool] runs on the radio plugged in; with no radio, every tool is shown. */
fun sdrCompatible(tool: Tool, device: SdrDevice?): Boolean {
    val d = device ?: return true
    val need = NEEDS[tool] ?: return true
    return d.kind.canRun(need.rate, need.bands, d.usb?.productName)
}

/**
 * Why the radio did not open, for the tools: an RTL-SDR stick with a tuner this driver does not run says which,
 * anything else the general message.
 */
internal fun sdrOpenError(): String = com.allnetworktools.data.sdr.RtlSdr.unsupportedTuner?.let {
    com.allnetworktools.util.S(com.allnetworktools.R.string.sdr_tuner_unsupported, it)
} ?: com.allnetworktools.util.S(com.allnetworktools.R.string.could_not_open_the_hackrf)
