package com.allnetworktools.data.sdr

import com.allnetworktools.model.Tool
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * What a signal seen on the spectrum probably is: its frequency against the band plans (European first, the common
 * worldwide ones too), and its measured width against the width each kind of transmission takes. A guess with a
 * confidence, never a certainty: anyone may transmit anything anywhere. When the samples themselves were looked at
 * ([SignalScope]), how the signal is made weighs far more than where it is, and one the app could read
 * ([SignalProof]) is certain.
 */
object SignalId {
    /** A known use of a piece of spectrum. [key] names its description; [tool] is the app's decoder for it, if any. */
    class Kind(
        val key: String,
        val name: String,
        val ranges: List<LongRange>,
        val bwMin: Double,
        val bwMax: Double,
        /** How specific the entry is: a single channel weighs more than a whole band. */
        val weight: Double,
        val tool: Tool? = null,
        /** How its transmissions are made, when that is always so. */
        val look: Look? = null,
        /** The family whose words describe it, for a kind that has none of its own. */
        val family: Family? = null,
    )

    /** Families of uses: each has one description, in every language. */
    enum class Family { Pro, Analog, HamVoice, HamData, Broadcast, AirNav, Radar, Gnss, Satellite, Time, Hf, Srd, Home, Rc, Cell, Wlan, Sea, Rfid, Pager, Noise }

    /**
     * What the samples of a kind show. [mods]: how it is modulated; [bauds]: its symbol rates; [levels]: FSK tones;
     * [ofdm]: the systems of [SignalScope.OfdmSystems]; [marks]: its tell-tale tones; [bursts]: sent in short bursts (true),
     * without a break (false).
     */
    class Look(
        val mods: Set<SignalMod>,
        val bauds: List<Double> = emptyList(),
        val levels: Int = 0,
        val ofdm: Set<String> = emptySet(),
        val marks: Set<String> = emptySet(),
        val bursts: Boolean? = null,
    )

    private fun fsk(vararg baud: Double, levels: Int = 2, bursts: Boolean? = null) = Look(setOf(SignalMod.Fsk), baud.toList(), levels, bursts = bursts)
    private fun psk(vararg baud: Double, bursts: Boolean? = null) = Look(setOf(SignalMod.Psk), baud.toList(), bursts = bursts)
    private fun ofdm(vararg names: String, bursts: Boolean? = null) = Look(setOf(SignalMod.Ofdm), ofdm = names.toSet(), bursts = bursts)
    private fun made(vararg mods: SignalMod, marks: Set<String> = emptySet(), bursts: Boolean? = null) = Look(mods.toSet(), marks = marks, bursts = bursts)
    private val chirp = made(SignalMod.Chirp)
    private val fm = made(SignalMod.Fm)
    private val am = made(SignalMod.Am, SignalMod.Carrier)
    private val pulses = made(SignalMod.Pulses, bursts = true)
    private val remote = Look(setOf(SignalMod.Keyed, SignalMod.Fsk, SignalMod.Pulses), bursts = true)

    private const val k = 1_000L
    private const val M = 1_000_000L
    private fun band(lo: Double, hi: Double) = listOf((lo * M).toLong()..(hi * M).toLong())
    private fun spots(halfHz: Long, vararg mhz: Double) = mhz.map { val c = (it * M).toLong(); (c - halfHz)..(c + halfHz) }

    val Kinds: List<Kind> = listOf(
        // Broadcast
        Kind("fm", "FM broadcast", band(87.5, 108.0), 80e3, 300e3, 1.5, Tool.Listen, look = made(SignalMod.Fm, marks = setOf("pilot"), bursts = false)),
        Kind("dab", "DAB+", band(174.0, 240.0), 1.3e6, 1.7e6, 1.5, Tool.Dab, look = ofdm("DAB")),
        Kind("dvbt", "DVB-T (TNT)", band(470.0, 694.0), 6.5e6, 8.5e6, 1.5, look = ofdm("DVB-T", "DVB-T 2K", "DVB-T2", "DVB-T2 16K", bursts = false)),
        Kind("sw", "Shortwave broadcast", band(5.9, 6.2) + band(7.2, 7.45) + band(9.4, 9.9) + band(11.6, 12.1) + band(13.57, 13.87) + band(15.1, 15.8) + band(17.48, 17.9) + band(21.45, 21.85), 4e3, 12e3, 1.5, Tool.Listen, look = am),
        // Aviation
        Kind("air", "Airband (AM voice)", band(118.0, 137.0), 3e3, 12e3, 1.0, Tool.Listen, look = am),
        Kind("acars", "ACARS", spots(10 * k, 129.125, 130.025, 130.425, 130.45, 131.125, 131.475, 131.525, 131.55, 131.725, 131.825, 131.85), 2e3, 10e3, 3.0, Tool.Acars, look = made(SignalMod.Am, bursts = true)),
        Kind("vdl2", "VDL Mode 2", spots(12 * k, 136.725, 136.775, 136.825, 136.875, 136.975), 6e3, 20e3, 3.0, Tool.Vdl2, look = psk(10500.0, bursts = true)),
        Kind("adsb", "ADS-B / Mode S", spots(1_200 * k, 1090.0), 0.8e6, 3e6, 3.0, Tool.Adsb, look = pulses),
        Kind("modes_up", "Mode S interrogation", spots(1_200 * k, 1030.0), 0.8e6, 3e6, 2.0, look = pulses),
        Kind("milair", "Military airband (UHF)", band(225.0, 400.0), 3e3, 25e3, 0.6, Tool.Listen, look = am),
        Kind("flarm", "FLARM", spots(40 * k, 868.2, 868.4), 40e3, 160e3, 2.5, Tool.Flarm, look = fsk(50000.0, 100000.0, bursts = true)),
        // Sea
        Kind("marine", "Marine VHF", band(156.0, 162.05), 8e3, 20e3, 1.0, Tool.Listen, look = fm),
        Kind("dsc", "Marine DSC", spots(8 * k, 156.525), 4e3, 20e3, 3.0, Tool.Dsc, look = fsk(1200.0, bursts = true)),
        Kind("ais", "AIS", spots(13 * k, 161.975, 162.025), 8e3, 30e3, 3.0, Tool.Ais, look = fsk(9600.0, bursts = true)),
        Kind("sarsat", "COSPAS-SARSAT beacon", band(406.0, 406.1), 1e3, 6e3, 3.0, Tool.Sarsat, look = made(SignalMod.Psk, SignalMod.Carrier, SignalMod.Keyed, bursts = true)),
        // Satellites and weather
        Kind("meteor", "Meteor-M LRPT", spots(80 * k, 137.1, 137.9), 90e3, 180e3, 2.5, Tool.Meteor, look = psk(72000.0, 80000.0, bursts = false)),
        Kind("wxsat", "Weather satellite", band(137.0, 138.0), 20e3, 60e3, 1.5, look = made(SignalMod.Fm, marks = setOf("apt"), bursts = false)),
        Kind("sonde", "Radiosonde", band(400.15, 406.0), 3e3, 20e3, 2.0, Tool.Sonde, look = fsk(4800.0, 9600.0, 5000.0, bursts = false)),
        Kind("gnss", "GPS / Galileo L1", spots(2_000 * k, 1575.42), 1e6, 25e6, 2.0),
        Kind("iridium", "Iridium", band(1616.0, 1626.5), 20e3, 50e3, 2.0, look = psk(25000.0, bursts = true)),
        Kind("inmarsat", "Inmarsat", band(1525.0, 1559.0), 1e3, 100e3, 1.0),
        Kind("amsat", "Amateur satellite / ISS", spots(15 * k, 145.8, 145.825, 437.8), 2e3, 20e3, 2.0, Tool.Listen),
        // Amateur radio
        Kind("ham_hf", "Amateur HF", band(1.81, 2.0) + band(3.5, 3.8) + band(7.0, 7.2) + band(10.1, 10.15) + band(14.0, 14.35) + band(18.068, 18.168) + band(21.0, 21.45) + band(24.89, 24.99) + band(28.0, 29.7) + band(50.0, 52.0), 50.0, 3.2e3, 1.2, Tool.Listen),
        Kind("ft8", "FT8 / FT4", spots(3 * k, 3.573, 7.074, 10.136, 14.074, 18.1, 21.074, 24.915, 28.074, 50.313), 50.0, 3.2e3, 3.0, Tool.Listen, look = made(SignalMod.Fsk, SignalMod.Unknown)),
        Kind("cb", "CB (27 MHz)", band(26.965, 27.405), 4e3, 12e3, 2.0, Tool.Listen, look = made(SignalMod.Fm, SignalMod.Am)),
        Kind("ham2m", "Amateur 2 m", band(144.0, 146.0), 2e3, 16e3, 1.0, Tool.Listen, look = made(SignalMod.Fm, SignalMod.Fsk)),
        Kind("aprs", "APRS", spots(9 * k, 144.8, 144.39), 8e3, 20e3, 3.0, Tool.Aprs, look = made(SignalMod.Fm, bursts = true)),
        Kind("ham70", "Amateur 70 cm", band(430.0, 440.0), 2e3, 20e3, 1.0, Tool.Listen, look = made(SignalMod.Fm, SignalMod.Fsk)),
        Kind("lora_aprs", "LoRa APRS", spots(130 * k, 433.775), 100e3, 150e3, 3.0, Tool.LoraAprs, look = chirp),
        Kind("ham23", "Amateur 23 cm", band(1240.0, 1300.0), 2e3, 20e6, 0.8),
        // Short range, licence free
        Kind("pmr446", "PMR446 walkie-talkie", band(446.0, 446.2), 4e3, 16e3, 2.0, Tool.Pmr, look = made(SignalMod.Fm, SignalMod.Fsk)),
        Kind("ism433", "433 MHz devices (remotes, sensors)", band(433.05, 434.79), 1e3, 300e3, 1.5, Tool.Ism, look = remote),
        Kind("tpms", "Tyre pressure sensor", spots(100 * k, 433.92, 315.0), 20e3, 120e3, 1.2, Tool.Tpms, look = remote),
        Kind("srd868", "868 MHz devices", band(863.0, 870.0), 1e3, 600e3, 1.0, Tool.Ism, look = remote),
        Kind("audio863", "Wireless audio (863–865 MHz)", band(863.0, 865.0), 100e3, 300e3, 1.5, look = fm),
        Kind("lorawan", "LoRaWAN", spots(70 * k, 867.1, 867.3, 867.5, 867.7, 867.9, 868.1, 868.3, 868.5, 869.525), 100e3, 150e3, 2.5, Tool.Lpwan, look = chirp),
        Kind("sigfox", "Sigfox", band(868.034, 868.226), 50.0, 1e3, 2.5, Tool.Lpwan, look = psk(100.0, 600.0, bursts = true)),
        Kind("meshtastic", "Meshtastic", spots(130 * k, 869.525, 433.875) + spots(130 * k, 906.875), 200e3, 270e3, 3.0, Tool.Meshtastic, look = chirp),
        Kind("meshcore", "MeshCore", spots(40 * k, 869.618), 50e3, 75e3, 3.0, Tool.MeshCore, look = chirp),
        Kind("zwave", "Z-Wave", spots(50 * k, 868.42, 869.85, 908.42), 20e3, 120e3, 3.0, Tool.Zwave, look = fsk(9600.0, 19200.0, 40000.0, 100000.0, bursts = true)),
        Kind("wmbus", "Wireless M-Bus (meters)", spots(100 * k, 868.95, 868.3) + band(169.4, 169.475), 2e3, 300e3, 2.5, Tool.Wmbus, look = fsk(4800.0, 32768.0, 100000.0, 50000.0, bursts = true)),
        Kind("pocsag", "Pagers (POCSAG)", band(466.025, 466.23) + band(169.6, 169.8125), 4e3, 25e3, 2.0, Tool.Pocsag, look = fsk(512.0, 1200.0, 2400.0)),
        Kind("ism915", "915 MHz devices (Americas)", band(902.0, 928.0), 1e3, 600e3, 1.0, Tool.Ism),
        Kind("dect", "DECT cordless phone", band(1880.0, 1900.0), 1e6, 2e6, 2.0, Tool.Dect, look = fsk(1.152e6, bursts = true)),
        Kind("wifi24", "Wi-Fi 2.4 GHz", band(2400.0, 2483.5), 15e6, 45e6, 1.5, look = ofdm("Wi-Fi", "Wi-Fi 6", bursts = true)),
        Kind("ble", "Bluetooth LE advertising", spots(1_200 * k, 2402.0, 2426.0, 2480.0), 0.8e6, 2.5e6, 2.0, look = fsk(1e6, 2e6, bursts = true)),
        Kind("zigbee", "Zigbee / Thread", (11..26).flatMap { spots(1_200 * k, 2405.0 + 5 * (it - 11)) }, 1.5e6, 3e6, 1.5, Tool.Zigbee, look = Look(setOf(SignalMod.Fsk, SignalMod.Psk), listOf(2e6, 1e6), bursts = true)),
        Kind("ant", "ANT+ (sport sensors)", spots(1_100 * k, 2457.0), 0.5e6, 2e6, 2.5, Tool.AntPlus, look = fsk(1e6, bursts = true)),
        Kind("wifi5", "Wi-Fi 5 GHz", band(5150.0, 5850.0), 15e6, 170e6, 1.0, look = ofdm("Wi-Fi", "Wi-Fi 6", bursts = true)),
        Kind("fpv", "Drone FPV video", band(5645.0, 5945.0), 8e6, 30e6, 2.0, Tool.Fpv, look = made(SignalMod.Fm, marks = setOf("video"), bursts = false)),
        // Mobile networks (base stations, then phones)
        Kind("gsmr", "GSM-R (railways)", band(921.0, 925.0), 150e3, 250e3, 2.0, look = fsk(270833.333)),
        Kind("dl900", "Mobile base stations 900 MHz (2G/3G/4G)", band(925.0, 960.0), 150e3, 11e6, 1.5),
        Kind("dl800", "Mobile base stations 800 MHz (4G/5G)", band(791.0, 821.0), 4e6, 11e6, 1.5, look = ofdm("LTE", "5G NR", bursts = false)),
        Kind("dl700", "Mobile base stations 700 MHz (4G/5G)", band(758.0, 788.0), 4e6, 11e6, 1.5, look = ofdm("LTE", "5G NR", bursts = false)),
        Kind("dl1800", "Mobile base stations 1800 MHz (2G/4G)", band(1805.0, 1880.0), 150e3, 21e6, 1.5),
        Kind("dl2100", "Mobile base stations 2100 MHz (3G/4G/5G)", band(2110.0, 2170.0), 4e6, 21e6, 1.5),
        Kind("dl2600", "Mobile base stations 2600 MHz (4G)", band(2620.0, 2690.0), 4e6, 21e6, 1.5, look = ofdm("LTE", "5G NR", bursts = false)),
        Kind("nr3500", "5G 3.5 GHz", band(3400.0, 3800.0), 20e6, 100e6, 1.5, look = ofdm("5G NR", "LTE")),
        Kind("ul", "Phones transmitting (uplink)", band(832.0, 862.0) + band(703.0, 733.0) + band(880.0, 915.0) + band(1710.0, 1785.0) + band(1920.0, 1980.0) + band(2500.0, 2570.0), 150e3, 21e6, 1.0),
        Kind("tetra", "TETRA (emergency services)", band(380.0, 400.0) + band(410.0, 430.0) + band(450.0, 470.0), 18e3, 30e3, 1.5, Tool.Tetra, look = psk(18000.0)),
        Kind("pmse", "Wireless microphones", band(470.0, 694.0), 100e3, 250e3, 1.0, look = fm),
        // Broadcast, more
        Kind("mw", "MW (AM)", band(1.0, 1.71), 4e3, 12e3, 2.0, Tool.Listen, am, Family.Broadcast),
        Kind("drm", "DRM", band(3.2, 27.0), 9e3, 20e3, 0.4, null, ofdm("DRM A", "DRM B", bursts = false), Family.Broadcast),
        Kind("atsc", "ATSC", band(54.0, 88.0) + band(174.0, 216.0) + band(470.0, 608.0), 5e6, 6.2e6, 0.7, null, psk(10.762238e6), Family.Broadcast),
        Kind("isdbt", "ISDB-T", band(177.0, 213.0) + band(470.0, 710.0), 5e6, 6.2e6, 0.6, null, ofdm("ISDB-T"), Family.Broadcast),
        // Two-way radio, whatever the band
        Kind("nfm", "NFM", band(30.0, 87.5) + band(138.0, 144.0) + band(146.0, 156.0) + band(162.05, 174.0) + band(406.1, 430.0) + band(440.0, 446.0) + band(446.2, 470.0) + band(806.0, 869.0), 5e3, 18e3, 0.8, Tool.Listen, fm, Family.Analog),
        Kind("dmr", "DMR", band(66.0, 87.5) + band(136.0, 174.0) + band(400.0, 480.0) + band(806.0, 869.0), 4e3, 12.5e3, 0.9, Tool.Listen, fsk(4800.0, levels = 4), Family.Pro),
        Kind("p25", "P25", band(136.0, 174.0) + band(380.0, 520.0) + band(764.0, 869.0), 4e3, 12.5e3, 0.6, Tool.Listen, fsk(4800.0, levels = 4, bursts = false), Family.Pro),
        Kind("nxdn", "NXDN", band(136.0, 174.0) + band(400.0, 512.0), 3e3, 12.5e3, 0.5, Tool.Listen, fsk(2400.0, 4800.0, levels = 4, bursts = false), Family.Pro),
        Kind("dpmr", "dPMR", band(136.0, 174.0) + band(400.0, 480.0), 3e3, 6.25e3, 0.6, Tool.Listen, fsk(2400.0, levels = 4, bursts = false), Family.Pro),
        Kind("tetrapol", "TETRAPOL", band(68.0, 87.5) + band(150.0, 174.0) + band(380.0, 400.0) + band(410.0, 430.0) + band(440.0, 470.0), 5e3, 12.5e3, 0.7, Tool.Tetrapol, fsk(8000.0, bursts = false), Family.Pro),
        Kind("ysf", "System Fusion (C4FM)", band(144.0, 148.0) + band(430.0, 440.0), 5e3, 12.5e3, 0.6, Tool.Listen, fsk(4800.0, levels = 4, bursts = false), Family.HamVoice),
        Kind("dstar", "D-STAR", band(144.0, 148.0) + band(430.0, 440.0) + band(1240.0, 1300.0), 3e3, 7e3, 0.6, Tool.Listen, fsk(4800.0, bursts = false), Family.HamVoice),
        Kind("m17", "M17", band(144.0, 148.0) + band(430.0, 440.0), 5e3, 10e3, 0.4, Tool.Listen, fsk(4800.0, levels = 4, bursts = false), Family.HamVoice),
        Kind("marine_uhf", "UHF 457 MHz (IMO)", spots(7 * k, 457.525, 457.55, 457.575, 467.525, 467.55, 467.575), 5e3, 16e3, 2.0, Tool.Listen, made(SignalMod.Fm, SignalMod.Fsk), Family.Sea),
        Kind("frs", "FRS / GMRS", band(462.55, 462.73) + band(467.55, 467.73), 5e3, 16e3, 1.2, Tool.Listen, fm, Family.Analog),
        Kind("weatherradio", "NOAA Weather Radio", spots(12 * k, 162.4, 162.425, 162.45, 162.475, 162.5, 162.525, 162.55), 5e3, 16e3, 1.2, Tool.Listen, made(SignalMod.Fm, bursts = false), Family.Broadcast),
        // Aviation, more
        Kind("vor", "VOR", band(108.0, 117.975), 15e3, 30e3, 1.5, null, made(SignalMod.Am, marks = setOf("vor"), bursts = false), Family.AirNav),
        Kind("ils", "ILS (LOC)", band(108.1, 111.975), 50.0, 25e3, 1.5, null, made(SignalMod.Am, marks = setOf("ils"), bursts = false), Family.AirNav),
        Kind("glide", "ILS (GS)", band(328.6, 335.4), 50.0, 25e3, 3.0, null, made(SignalMod.Am, marks = setOf("ils"), bursts = false), Family.AirNav),
        Kind("marker", "ILS (marker)", spots(20 * k, 75.0), 50.0, 8e3, 3.0, null, am, Family.AirNav),
        Kind("elt121", "ELT / EPIRB 121.5 MHz", spots(12 * k, 121.5, 243.0), 50.0, 25e3, 1.5, Tool.Listen, am, Family.AirNav),
        Kind("dme", "DME / TACAN", band(960.0, 1215.0), 0.2e6, 1.5e6, 0.8, null, pulses, Family.AirNav),
        Kind("uat", "UAT 978 MHz", spots(1_000 * k, 978.0), 0.8e6, 2e6, 2.0, null, fsk(1.041667e6, bursts = true), Family.AirNav),
        Kind("hfdl", "HFDL", spots(3 * k, 5.508, 5.547, 5.72, 6.559, 6.661, 8.834, 8.927, 8.936, 8.942, 8.977, 10.027, 10.066, 10.075, 10.081, 10.087, 11.184, 11.306, 11.312, 11.384, 13.276, 13.303, 13.312, 13.321, 13.351, 17.919, 17.928, 17.967, 21.928, 21.931, 21.934, 21.949, 21.955, 21.982), 1.5e3, 3.2e3, 2.0, Tool.Hfdl, psk(1800.0, bursts = true), Family.AirNav),
        Kind("ogn", "ADS-L / OGN", spots(130 * k, 868.2, 868.4), 40e3, 300e3, 1.2, null, fsk(38400.0, 50000.0, 100000.0, bursts = true), Family.AirNav),
        Kind("fanet", "FANET", spots(130 * k, 868.2), 200e3, 280e3, 1.5, null, chirp, Family.AirNav),
        // Radar
        Kind("radar_l", "Radar 1.3 GHz", band(1215.0, 1400.0), 0.3e6, 10e6, 0.7, null, pulses, Family.Radar),
        Kind("radar_s", "Radar 3 GHz", band(2700.0, 3400.0), 0.3e6, 20e6, 1.2, null, pulses, Family.Radar),
        Kind("radar_c", "Radar 5.6 GHz", band(5250.0, 5725.0), 0.3e6, 10e6, 0.5, null, pulses, Family.Radar),
        // Sea, more
        Kind("navtex", "NAVTEX", spots(1 * k, 4.2095), 100.0, 600.0, 3.0, Tool.Navtex, fsk(100.0), Family.Sea),
        Kind("hfdsc", "HF DSC", spots(1 * k, 2.1875, 4.2075, 6.312, 8.4145, 12.577, 16.8045), 100.0, 600.0, 3.0, null, fsk(100.0, bursts = true), Family.Sea),
        Kind("vdes", "VDES / ASM", spots(13 * k, 161.95, 162.0), 15e3, 30e3, 2.0, null, psk(19200.0, bursts = true), Family.Sea),
        // Shortwave, more
        Kind("timesig", "WWV / RWM / BPM / CHU", spots(1 * k, 2.5, 3.33, 4.996, 5.0, 7.85, 9.996, 10.0, 14.67, 14.996, 15.0, 20.0, 25.0), 50.0, 10e3, 3.0, Tool.Listen, made(SignalMod.Am, SignalMod.Carrier, SignalMod.Keyed), Family.Time),
        Kind("wefax", "Wefax", spots(3 * k, 2.6185, 3.855, 4.61, 7.88, 8.04, 11.0865, 13.8825, 18.261), 500.0, 2.5e3, 2.5, Tool.Wefax, made(SignalMod.Fm, SignalMod.Fsk, bursts = false), Family.Sea),
        Kind("rtty_dwd", "RTTY (DWD)", spots(1 * k, 4.583, 7.646, 10.1008, 11.039, 14.4673), 200.0, 1.2e3, 2.5, Tool.Rtty, fsk(50.0), Family.Sea),
        Kind("airhf", "HF SSB 3–22 MHz (aero)", band(2.85, 3.155) + band(4.65, 4.75) + band(5.45, 5.73) + band(6.525, 6.765) + band(8.815, 9.04) + band(10.005, 10.1) + band(11.175, 11.4) + band(13.2, 13.36) + band(17.9, 18.03) + band(21.924, 22.0), 1e3, 3.2e3, 1.5, Tool.Listen, null, Family.Hf),
        Kind("seahf", "HF SSB 4–25 MHz (maritime)", band(4.063, 4.438) + band(6.2, 6.525) + band(8.195, 8.815) + band(12.23, 13.2) + band(16.36, 17.41) + band(18.78, 18.9) + band(19.68, 19.8) + band(22.0, 22.855) + band(25.07, 25.21), 100.0, 3.2e3, 1.2, Tool.Listen, null, Family.Hf),
        Kind("hfmodem", "STANAG 4285 / MIL-188-110 / ALE", band(1.6, 30.0), 2e3, 3.4e3, 0.35, null, psk(2400.0), Family.Hf),
        Kind("othr", "OTH-B / OTHR", band(5.0, 30.0), 10e3, 200e3, 0.4, null, made(SignalMod.Pulses, SignalMod.Unknown, SignalMod.Chirp), Family.Radar),
        // Radio amateurs, more
        Kind("wspr", "WSPR", spots(2 * k, 1.8366, 3.5686, 5.2872, 7.0386, 10.1387, 14.0956, 18.1046, 21.0946, 24.9246, 28.1246, 50.293, 144.489), 5.0, 400.0, 2.6, Tool.Hf, null, Family.HamData),
        Kind("js8", "JS8", spots(2 * k, 3.578, 7.078, 10.13, 14.078, 18.104, 21.078, 24.922, 28.078), 50.0, 3e3, 2.4, Tool.Hf, null, Family.HamData),
        Kind("ham_cw", "CW", band(1.81, 1.838) + band(3.5, 3.57) + band(7.0, 7.04) + band(10.1, 10.13) + band(14.0, 14.07) + band(18.068, 18.095) + band(21.0, 21.07) + band(24.89, 24.915) + band(28.0, 28.07) + band(50.0, 50.1) + band(144.0, 144.15), 5.0, 400.0, 1.6, Tool.Listen, made(SignalMod.Keyed), Family.HamData),
        Kind("sstv", "SSTV", spots(3 * k, 3.73, 7.165, 14.23, 21.34, 28.68, 144.5) + spots(12 * k, 145.8), 1e3, 16e3, 1.8, Tool.Sstv, made(SignalMod.Fm, SignalMod.Fsk, bursts = false), Family.HamData),
        Kind("ham4m", "4 m / 70 MHz", band(70.0, 70.5), 2e3, 16e3, 1.5, Tool.Listen, null, Family.Analog),
        Kind("ham13", "13 cm / 2.3 GHz", band(2300.0, 2320.0), 2e3, 10e6, 0.6, null, null, Family.HamData),
        Kind("dvb_ham", "DATV (DVB-S/S2)", band(1240.0, 1300.0) + band(436.0, 438.0), 200e3, 6e6, 0.5, null, Look(setOf(SignalMod.Psk), listOf(250000.0, 333000.0, 1e6, 2e6)), Family.HamData),
        // Satellites, more
        Kind("orbcomm", "Orbcomm", band(137.2, 137.8), 3e3, 8e3, 1.6, null, psk(4800.0, bursts = false), Family.Satellite),
        Kind("satcom_uhf", "UHF SATCOM", band(240.0, 270.0), 4e3, 40e3, 1.0, Tool.Listen, made(SignalMod.Psk, SignalMod.Fsk, SignalMod.Fm), Family.Satellite),
        Kind("argos", "Argos", band(401.58, 401.69), 1e3, 6e3, 2.0, null, psk(400.0, 4800.0, bursts = true), Family.Satellite),
        Kind("dcp", "Meteosat / GOES DCP", band(401.7, 402.45), 500.0, 3e3, 1.2, null, psk(100.0, 300.0, 1200.0), Family.Satellite),
        Kind("cubesat", "CubeSat", band(145.8, 146.0) + band(435.0, 438.0), 2e3, 30e3, 1.0, Tool.Cubesat, Look(setOf(SignalMod.Fsk, SignalMod.Psk), listOf(1200.0, 2400.0, 4800.0, 9600.0)), Family.Satellite),
        Kind("gps_l2", "GPS L2", spots(2_000 * k, 1227.6), 1e6, 22e6, 2.0, null, null, Family.Gnss),
        Kind("gps_l5", "GPS L5 / Galileo E5a", spots(10_000 * k, 1176.45), 1e6, 22e6, 1.5, null, null, Family.Gnss),
        Kind("gal_e5b", "Galileo E5b / BeiDou B2", spots(10_000 * k, 1207.14), 1e6, 22e6, 1.5, null, null, Family.Gnss),
        Kind("gal_e6", "Galileo E6 / BeiDou B3", spots(5_000 * k, 1278.75, 1268.52), 1e6, 22e6, 0.8, null, null, Family.Gnss),
        Kind("bds_b1", "BeiDou B1I", spots(2_000 * k, 1561.098), 1e6, 5e6, 2.0, null, null, Family.Gnss),
        Kind("glonass", "GLONASS L1", band(1597.5, 1606.0), 0.4e6, 9e6, 2.0, null, null, Family.Gnss),
        Kind("std_c", "Inmarsat-C / EGC", spots(5 * k, 1537.7, 1539.55, 1541.45), 1e3, 4e3, 3.0, null, psk(1200.0, bursts = false), Family.Satellite),
        Kind("aero", "Inmarsat Aero", band(1545.0, 1546.3), 600.0, 14e3, 2.0, null, psk(600.0, 1200.0, 8400.0, 10500.0, bursts = false), Family.Satellite),
        Kind("hrpt", "HRPT / AHRPT", spots(1_500 * k, 1698.0, 1701.3, 1704.5, 1707.0), 1.5e6, 4e6, 2.5, null, psk(665400.0, bursts = false), Family.Satellite),
        Kind("goes", "GOES / Meteosat / GK-2A", spots(1_000 * k, 1691.0, 1692.14, 1694.1, 1695.15), 60e3, 6e6, 2.5, null, Look(setOf(SignalMod.Psk), listOf(128000.0, 293883.0, 927000.0), bursts = false), Family.Satellite),
        Kind("globalstar", "Globalstar", band(2483.5, 2500.0), 1e6, 16e6, 1.5, null, null, Family.Satellite),
        // Short range, more
        Kind("keyfob", "SRD 315 MHz", band(314.0, 316.0), 1e3, 300e3, 1.5, Tool.Ism, remote, Family.Srd),
        Kind("somfy", "Somfy RTS", spots(40 * k, 433.42), 1e3, 100e3, 1.6, Tool.ProtoView, made(SignalMod.Keyed, bursts = true), Family.Home),
        Kind("iohc", "io-homecontrol", spots(50 * k, 868.25, 868.95, 869.85), 30e3, 120e3, 1.4, null, fsk(38400.0, bursts = true), Family.Home),
        Kind("enocean", "EnOcean", spots(120 * k, 868.3), 80e3, 400e3, 1.2, null, made(SignalMod.Keyed, bursts = true), Family.Home),
        Kind("homematic", "HomeMatic", spots(40 * k, 868.3), 20e3, 70e3, 1.2, null, fsk(10000.0, bursts = true), Family.Home),
        Kind("socialalarm", "SRD 869.2 MHz", band(869.2, 869.25), 2e3, 25e3, 2.0, null, fsk(bursts = true), Family.Srd),
        Kind("wisun", "Wi-SUN", band(863.0, 870.0) + band(902.0, 928.0) + band(920.0, 928.0), 50e3, 300e3, 0.7, Tool.Wisun, fsk(50000.0, 100000.0, 150000.0, bursts = true), Family.Srd),
        Kind("halow", "Wi-Fi HaLow", band(863.0, 868.0) + band(902.0, 928.0), 0.8e6, 16e6, 0.8, null, ofdm("Wi-Fi HaLow", bursts = true), Family.Wlan),
        Kind("lora", "LoRa", band(137.0, 175.0) + band(410.0, 525.0) + band(862.0, 1020.0), 7e3, 550e3, 0.8, null, chirp, Family.Srd),
        Kind("lora24", "LoRa 2.4 GHz / ELRS", band(2400.0, 2483.5), 180e3, 1.7e6, 0.8, null, chirp, Family.Rc),
        Kind("elrs", "ExpressLRS / Crossfire", band(863.0, 870.0) + band(902.0, 928.0), 200e3, 600e3, 0.9, null, Look(setOf(SignalMod.Chirp, SignalMod.Fsk), listOf(85000.0, 150000.0), bursts = true), Family.Rc),
        Kind("rfid_uhf", "UHF RFID (EPC Gen2)", spots(100 * k, 865.7, 866.3, 866.9, 867.5) + band(902.0, 928.0), 100.0, 250e3, 0.8, null, made(SignalMod.Carrier, SignalMod.Keyed, SignalMod.Am), Family.Rfid),
        Kind("nfc", "NFC / RFID 13.56 MHz", spots(20 * k, 13.56), 50.0, 1e6, 3.0, null, made(SignalMod.Carrier, SignalMod.Keyed, SignalMod.Am), Family.Rfid),
        Kind("rc27", "RC 27 / 40 MHz", band(26.99, 27.26) + band(40.66, 40.7), 500.0, 12e3, 0.8, null, made(SignalMod.Keyed, SignalMod.Fsk), Family.Rc),
        Kind("flex", "FLEX / POCSAG", band(152.0, 159.0) + band(454.0, 455.0) + band(929.0, 932.0), 8e3, 25e3, 0.9, Tool.Pocsag, Look(setOf(SignalMod.Fsk), listOf(1600.0, 3200.0, 512.0, 1200.0, 2400.0)), Family.Pager),
        // 2.4 and 5 GHz, more
        Kind("bt", "Bluetooth", band(2402.0, 2480.0), 0.7e6, 1.6e6, 1.0, null, Look(setOf(SignalMod.Fsk, SignalMod.Psk), listOf(1e6), bursts = true), Family.Wlan),
        Kind("nrf24", "nRF24", band(2400.0, 2483.5), 0.7e6, 2.4e6, 0.5, Tool.Nrf24, fsk(1e6, 2e6, 250000.0, bursts = true), Family.Wlan),
        Kind("rc24", "2.4 GHz RC (FHSS / DSSS)", band(2400.0, 2483.5), 0.2e6, 3e6, 0.4, null, fsk(250000.0, 1e6, bursts = true), Family.Rc),
        Kind("dji", "DJI OcuSync / Lightbridge", band(2400.0, 2483.5) + band(5725.0, 5850.0), 8.5e6, 21e6, 0.6, Tool.Fpv, ofdm("LTE", bursts = true), Family.Rc),
        Kind("oven", "ISM 2.45 GHz", band(2430.0, 2475.0), 1e6, 40e6, 0.3, null, made(SignalMod.Unknown, SignalMod.Pulses), Family.Noise),
        Kind("its", "802.11p / C-V2X", band(5855.0, 5925.0), 7e6, 21e6, 1.2, null, ofdm("802.11p", "LTE", bursts = true), Family.Wlan),
        Kind("wifi6e", "Wi-Fi 6 GHz", band(5925.0, 6425.0), 15e6, 170e6, 1.5, null, ofdm("Wi-Fi", "Wi-Fi 6", bursts = true), Family.Wlan),
        // Mobile networks, by technology
        Kind("gsm", "GSM (2G)", band(869.0, 894.0) + band(925.0, 960.0) + band(1805.0, 1880.0) + band(1930.0, 1990.0), 150e3, 280e3, 1.4, null, fsk(270833.333), Family.Cell),
        Kind("umts", "UMTS (3G)", band(869.0, 894.0) + band(925.0, 960.0) + band(1930.0, 1990.0) + band(2110.0, 2170.0), 3.6e6, 4.8e6, 0.9, null, psk(3.84e6, bursts = false), Family.Cell),
        Kind("lte", "LTE (4G)", band(460.0, 470.0) + band(617.0, 652.0) + band(717.0, 821.0) + band(869.0, 894.0) + band(925.0, 960.0) + band(1452.0, 1517.0) + band(1805.0, 1880.0) + band(1930.0, 1995.0) + band(2110.0, 2200.0) + band(2300.0, 2400.0) + band(2570.0, 2690.0), 1.0e6, 20e6, 0.8, null, ofdm("LTE", bursts = false), Family.Cell),
        Kind("nr", "5G NR", band(617.0, 652.0) + band(717.0, 821.0) + band(1805.0, 1880.0) + band(2110.0, 2200.0) + band(2496.0, 2690.0) + band(3300.0, 4200.0), 3.6e6, 100e6, 0.5, null, ofdm("5G NR"), Family.Cell),
        Kind("nbiot", "NB-IoT", band(717.0, 821.0) + band(869.0, 894.0) + band(925.0, 960.0) + band(1805.0, 1880.0), 150e3, 220e3, 0.6, null, ofdm("LTE", bursts = false), Family.Cell),
        // Nothing sent on purpose
        Kind("carrier", "CW (carrier)", band(1.0, 6000.0), 1.0, 1.5e3, 0.12, null, made(SignalMod.Carrier, bursts = false), Family.Noise),
    )

    /** What the spectrum says about the signal under the marker. */
    data class Measure(
        /** Centre of the signal found near the marker, Hz; the marker itself when no signal stands out. */
        val hz: Long,
        val snrDb: Float,
        /** Occupied width at 10 dB under the signal's top, Hz; null when no signal stands out or it is too narrow to measure. */
        val bwHz: Double?,
        /** One point of the spectrum, Hz: nothing narrower than a few of them can be measured. */
        val resolutionHz: Double,
        /** The signal runs past the edge of the view: its width is at least [bwHz]. */
        val truncated: Boolean,
    ) {
        val present get() = snrDb >= MIN_SNR_DB
        /** Too narrow for this view: zooming in measures it. */
        val tooNarrow get() = present && bwHz == null
    }

    const val MIN_SNR_DB = 6f
    /** Bins the spectrum is smoothed over before measuring a width (odd). */
    private const val SMOOTH_MIN = 5

    /** The signal at [at] (0 to 1 along [db]) on a view of [spanHz] centred on [centerHz]. */
    fun measure(db: FloatArray, at: Float, centerHz: Double, spanHz: Double): Measure {
        val n = db.size
        val res = spanHz / n
        fun hzOf(i: Double) = (centerHz - spanHz / 2 + (i + 0.5) * res).toLong()
        val markerIdx = (at * (n - 1)).roundToInt().coerceIn(0, n - 1)
        // The noise floor: a low percentile, so a signal filling most of the view still stands out of it.
        val floor = db.sortedArray()[n / 10]
        // Lightly smoothed (in power): an FSK signal's spectrum is humps and dips (4FSK has four), and the FFT ripples.
        val w = max(SMOOTH_MIN, n / 256) or 1
        val half = w / 2
        val lin = DoubleArray(n) { Math.pow(10.0, db[it] / 10.0) }
        val sm = FloatArray(n) { i ->
            var acc = 0.0
            var cnt = 0
            for (j in max(0, i - half)..minOf(n - 1, i + half)) { acc += lin[j]; cnt++ }
            (10 * log10(acc / cnt)).toFloat()
        }
        val reach = max(3, n / 100)
        var near = markerIdx
        for (i in max(0, markerIdx - reach)..minOf(n - 1, markerIdx + reach)) if (sm[i] > sm[near]) near = i
        val snr = sm[near] - floor
        if (snr < MIN_SNR_DB) return Measure(hzOf(markerIdx.toDouble()), snr, null, res, false)
        // Grows the run of bins above [thr] around [from], stepping over dips shorter than [gap] bins that stay above
        // [dip]: a gap down to the noise is between two signals, not inside one.
        fun grow(from: Int, thr: Float, gap: Int, dip: Float = Float.NEGATIVE_INFINITY): IntArray {
            fun across(i: Int, dir: Int): Int {
                var k = 1
                while (k <= gap) {
                    val j = i + dir * k
                    if (j !in 0 until n) return 0
                    if (sm[j] > thr) return k
                    if (sm[j] <= dip) return 0
                    k++
                }
                return 0
            }
            var l = from
            var r = from
            while (true) { val k = across(l, -1); if (k == 0) break; l -= k }
            while (true) { val k = across(r, 1); if (k == 0) break; r += k }
            return intArrayOf(l, r)
        }
        // First the whole signal, roughly (half way up from the floor), so that where the marker sits in it does not
        // matter; then its width 10 dB under its own top, as the signal is usually described.
        val coarse = grow(near, floor + snr / 2, max(2, w))
        var top = coarse[0]
        for (i in coarse[0]..coarse[1]) if (sm[i] > sm[top]) top = i
        val span0 = coarse[1] - coarse[0] + 1
        val (l, r) = grow(top, max(sm[top] - 10f, floor + 4f), max(max(2, w), span0 / 8), floor + (sm[top] - floor) / 4).let { it[0] to it[1] }
        val truncated = l == 0 || r == n - 1
        // Smoothing widened the run by w - 1 bins.
        val bins = (r - l + 1) - (w - 1)
        val bw = if (bins <= 2) null else bins * res
        return Measure(hzOf((l + r) / 2.0), snr, bw, res, truncated)
    }

    /** A candidate and how likely it is, 0 to 1 among those found. */
    data class Guess(val kind: Kind, val confidence: Double, val bandwidthFits: Boolean?, val proof: SignalProof.Proof? = null)

    /**
     * The most likely kinds for [m], best first, at most [limit]. With the signal's samples looked at, [traits] says how it
     * is made; [proof] is what a receiver read in it.
     */
    fun identify(m: Measure, limit: Int = 3, traits: SignalTraits? = null, proof: SignalProof.Proof? = null): List<Guess> {
        val t = traits?.takeIf { it.present }
        val hz = t?.centreHz?.toLong() ?: m.hz
        val width = t?.widthHz ?: m.bwHz
        val truncated = t == null && m.truncated
        val resolution = if (t != null) t.widthHz / 8 else m.resolutionHz
        val scored = Kinds.mapNotNull { kd ->
            if (kd.ranges.none { hz in it }) return@mapNotNull null
            // By its place alone, a bare carrier or a use found on any band could be anything: only its samples tell it.
            if (t == null && (kd.family == Family.Noise || kd.weight < 0.5)) return@mapNotNull null
            var score = if (t == null && kd.family != null && kd.weight < 1) kd.weight * 0.4 else kd.weight
            var fits: Boolean? = null
            if (width != null) {
                // How far outside the expected widths, in factors of two; the view's resolution blurs narrow ones.
                val lo = kd.bwMin / 1.6
                val hi = max(kd.bwMax * 1.6, resolution * 3)
                val off = when {
                    width < lo -> if (truncated) 0.0 else ln(lo / width) / ln(2.0)
                    width > hi -> ln(width / hi) / ln(2.0)
                    else -> 0.0
                }
                fits = off == 0.0
                score *= if (off == 0.0) 2.5 else max(0.08, 1.0 / (1 + off * off))
            } else if (m.tooNarrow) {
                // Narrower than a few points: only the kinds narrower than that are likely.
                fits = kd.bwMin <= m.resolutionHz * 3
                score *= if (fits) 1.6 else 0.35
            }
            if (t != null) score *= likeness(kd.look, t)
            kd to (score to fits)
        }
        val total = scored.sumOf { it.second.first }
        val read = proof?.let { p -> Kinds.firstOrNull { it.key == p.key } }
        val best = if (total <= 0) emptyList() else scored.sortedByDescending { it.second.first }.map { (kd, sf) -> Guess(kd, min(MOST_SURE, sf.first / total), sf.second) }
        if (read == null) return best.take(limit)
        // Read by a receiver: nothing else is worth naming.
        return listOf(Guess(read, 1.0, true, proof))
    }

    /** How much more (over 1) or less likely a kind made as [look] is, for a signal that shows [t]. */
    private fun likeness(look: Look?, t: SignalTraits): Double {
        if (look == null) return 1.0
        var f = 1.0
        if (t.mod != SignalMod.Unknown) f *= if (t.mod in look.mods) 2.0 else 0.12
        if (t.baud != null) f *= when {
            look.bauds.any { abs(it - t.baud) < it * 2e-3 } -> 5.0
            look.bauds.isNotEmpty() -> 0.12
            else -> 0.7
        }
        if (t.levels > 0 && look.levels > 0 && t.mod == SignalMod.Fsk) f *= if (t.levels == look.levels) 1.4 else 0.3
        if (t.ofdm != null) f *= if (t.ofdm in look.ofdm) 4.0 else 0.15
        if (t.marks.isNotEmpty()) f *= if (t.marks.any { it in look.marks }) 12.0 else 0.2
        else if (look.marks.isNotEmpty() && t.mod in look.mods) f *= 0.5
        if (look.bursts != null) f *= if ((t.burstMs != null) == look.bursts) 1.4 else 0.6
        return f
    }

    /** Without having read the signal, never surer than this. */
    private const val MOST_SURE = 0.95

    /** A width as people write it: "12.5 kHz", "1.5 MHz". */
    fun widthLabel(hz: Double): String = when {
        hz >= 1e6 -> "%.1f MHz".format(java.util.Locale.ROOT, hz / 1e6).replace(".0 ", " ")
        hz >= 1e3 -> (if (hz >= 1e5) "%.0f kHz" else "%.1f kHz").format(java.util.Locale.ROOT, hz / 1e3).replace(".0 ", " ")
        else -> "%.0f Hz".format(java.util.Locale.ROOT, hz)
    }
}
