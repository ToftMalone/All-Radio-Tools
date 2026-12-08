package com.allnetworktools.data

import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/** A Wi-Fi network as drawn on the 2.4 GHz map: the stretch it occupies, its level, and whether it is the phone's own. */
data class BandBlock(val ssid: String, val bssid: String, val channel: Int, val loMhz: Double, val hiMhz: Double, val rssi: Int, val own: Boolean)

/** One of the three Bluetooth LE advertising channels and the Wi-Fi networks lying over it. */
data class AdvChannel(val number: Int, val mhz: Int, val wifiChannels: List<Int>, val networks: Int, val loadDbm: Double) {
    val load: ChannelLoad get() = when {
        loadDbm < -85 -> ChannelLoad.Free
        loadDbm < -75 -> ChannelLoad.Calm
        loadDbm < -65 -> ChannelLoad.Busy
        else -> ChannelLoad.Saturated
    }
}

/** The 2.4 GHz band as Wi-Fi and Bluetooth share it. */
data class BandMap(val blocks: List<BandBlock>, val adv: List<AdvChannel>, val phoneOn24: Boolean)

/** What lowers the coexistence score, each with the points it takes. */
sealed interface CoexFactor {
    val points: Int

    /** The phone's own Wi-Fi is on 2.4 GHz: the two radios take turns on one antenna. [audio] when sound goes over Bluetooth. */
    data class PhoneOn24(val audio: Boolean, override val points: Int) : CoexFactor
    /** Loud 2.4 GHz networks around (above [BandAnalyzer.LOUD_RSSI]). */
    data class LoudNetworks(val count: Int, override val points: Int) : CoexFactor
    /** Bluetooth LE advertising channels under busy Wi-Fi: devices are found and reconnect more slowly. */
    data class BusyAdvertising(val channels: List<Int>, override val points: Int) : CoexFactor
    /** Many Bluetooth devices connected at once share the phone's radio time. */
    data class ManyLinks(val count: Int, override val points: Int) : CoexFactor
}

enum class CoexLevel { Good, Fair, Poor }

data class CoexScore(val score: Int, val factors: List<CoexFactor>, val audio: Boolean) {
    val level: CoexLevel get() = when {
        score >= 75 -> CoexLevel.Good
        score >= 45 -> CoexLevel.Fair
        else -> CoexLevel.Poor
    }
}

/**
 * The 2.4 GHz band shared by Wi-Fi and Bluetooth: where each network sits, what lies over the three advertising
 * channels Bluetooth LE uses to be found (37 at 2402 MHz, 38 at 2426, 39 at 2480), and a score out of 100 for how
 * well Bluetooth gets on with the Wi-Fi around.
 */
object BandAnalyzer {
    const val BAND_LO = 2400.0
    const val BAND_HI = 2483.5
    const val LOUD_RSSI = -70

    /** Bluetooth LE advertising channels: number to centre frequency. */
    val AdvChannels = listOf(37 to 2402, 38 to 2426, 39 to 2480)

    private fun mw(dbm: Int) = 10.0.pow(dbm / 10.0)

    fun map(scan: List<WifiAp>, phoneFreq: Int?, phoneBssid: String?): BandMap {
        val blocks = scan.filter { it.band == WifiBand.B24 }.map { ap ->
            val centre = (ap.centerFrequency.takeIf { it > 0 } ?: ap.frequency).toDouble()
            val w = (if (ap.widthMhz > 0) ap.widthMhz else 20).toDouble()
            BandBlock(ap.ssid, ap.bssid, ap.channel, centre - w / 2, centre + w / 2, ap.rssi, ap.bssid.equals(phoneBssid, true))
        }.sortedBy { it.rssi }
        val adv = AdvChannels.map { (n, f) ->
            // A BLE channel is 2 MHz wide: a network covers it when its stretch reaches into that.
            val over = blocks.filter { it.loMhz < f + 1 && it.hiMhz > f - 1 }
            val power = over.sumOf { mw(it.rssi) }
            AdvChannel(n, f, wifiChannelsOver(f), over.size, 10 * log10(power + mw(-95)))
        }
        return BandMap(blocks, adv, phoneFreq != null && phoneFreq > 0 && bandOf(phoneFreq) == WifiBand.B24)
    }

    /** Wi-Fi channels (20 MHz, 1 to 13) whose span reaches into the 2 MHz Bluetooth channel at [mhz]. */
    fun wifiChannelsOver(mhz: Int): List<Int> = (1..13).filter { abs(2407 + 5 * it - mhz) < 11 }

    /**
     * The score: 100 less the points of each factor. The phone's Wi-Fi on 2.4 GHz weighs most (40, 25 without audio),
     * then loud networks (4 each beyond the first, up to 30), busy advertising channels (5 each, 10 when saturated)
     * and more than two Bluetooth links at once (5 each beyond two, up to 15).
     */
    fun score(map: BandMap, connected: List<BondedDevice>): CoexScore {
        val audio = connected.any { d -> d.profiles.any { it == "A2DP" || it == "HFP" || it == "LE Audio" } }
        val factors = mutableListOf<CoexFactor>()
        if (map.phoneOn24) factors += CoexFactor.PhoneOn24(audio, if (audio) 40 else 25)
        val loud = map.blocks.count { it.rssi >= LOUD_RSSI && !it.own }
        if (loud >= 2) factors += CoexFactor.LoudNetworks(loud, min(30, 4 * (loud - 1)))
        val busy = map.adv.filter { it.load >= ChannelLoad.Busy }
        if (busy.isNotEmpty()) factors += CoexFactor.BusyAdvertising(busy.map { it.number }, busy.sumOf { if (it.load == ChannelLoad.Saturated) 10 else 5 })
        if (connected.size > 2) factors += CoexFactor.ManyLinks(connected.size, min(15, 5 * (connected.size - 2)))
        return CoexScore(max(0, 100 - factors.sumOf { it.points }), factors.sortedByDescending { it.points }, audio)
    }
}

/** A device heard both on Wi-Fi (its access point, Wi-Fi Direct group or hotspot) and on Bluetooth, from neighbouring addresses. */
data class DualDevice(
    val wifiSsid: String,
    val wifiAddress: String,
    val btName: String?,
    val btAddress: String,
    val maker: String?,
    /** Paired with this phone (else heard in Bluetooth LE). */
    val paired: Boolean,
    val wifiRssi: Int,
    val btRssi: Int?,
)

/**
 * Pairs Wi-Fi and Bluetooth addresses that belong to one device: makers number a device's radios from one block, so its
 * Bluetooth address and Wi-Fi address share their maker prefix and differ by a few units at the end. The Wi-Fi side
 * is often the "locally administered" variant (bit 0x02 of the first byte set), as Wi-Fi Direct and hotspots use.
 * Only fixed Bluetooth addresses can match: phones and most wearables show a random one that changes.
 */
object DualRadio {
    /** How far apart the two addresses may be. */
    const val MAX_GAP = 4

    fun mac(s: String): Long? {
        val h = s.filter { it.isLetterOrDigit() }
        if (h.length != 12) return null
        return h.toLongOrNull(16)
    }

    /** True when [wifi] and [bt] are two radios of one device. */
    fun sameDevice(wifi: String, bt: String): Boolean {
        val w = mac(wifi) ?: return false
        val b = mac(bt) ?: return false
        if (w == b) return false
        // A Bluetooth address used here must be a public one: no local bit, and not multicast.
        if ((b ushr 40) and 0x03L != 0L) return false
        val wTop = ((w ushr 40) and 0xFDL)
        if (wTop != (b ushr 40)) return false
        if ((w ushr 24) and 0xFFFFL != (b ushr 24) and 0xFFFFL) return false
        return abs((w and 0xFFFFFFL) - (b and 0xFFFFFFL)) <= MAX_GAP
    }

    /**
     * Every pairing found: [scan] gives the Wi-Fi side, [bonded] the paired devices (their address is the real one),
     * [ble] the LE devices with a public address. [maker] names the maker of an address prefix.
     */
    fun find(scan: List<WifiAp>, bonded: List<BondedDevice>, ble: List<BleDevice>, maker: (String) -> String?): List<DualDevice> {
        val bt = bonded.map { Triple(it.address, it.name as String?, true to (null as Int?)) } +
            ble.filter { d -> d.publicAddress != false && bonded.none { it.address.equals(d.address, true) } }
                .map { Triple(it.address, it.name, false to it.rssi) }
        val out = mutableListOf<DualDevice>()
        for ((addr, name, info) in bt) {
            val w = scan.filter { sameDevice(it.bssid, addr) }.maxByOrNull { it.rssi } ?: continue
            out += DualDevice(w.ssid, w.bssid, name, addr, maker(addr), info.first, w.rssi, info.second)
        }
        return out.distinctBy { it.btAddress.uppercase() }.sortedWith(compareByDescending<DualDevice> { it.paired }.thenByDescending { it.wifiRssi })
    }
}
