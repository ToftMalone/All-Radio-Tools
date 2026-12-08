package com.allnetworktools.data

/** How weak the protection of a network is, worst first. */
enum class WeakSecurity { Open, Wep, Wpa1, Tkip }

/** A word of advice about the network the phone is on, from the scan. */
sealed interface WifiTip {
    /** Open, WEP, WPA (first version) or TKIP: traffic can be read or the key broken. */
    data class Weak(val kind: WeakSecurity) : WifiTip

    /** WPS is on: its PIN can be guessed in hours on many boxes. */
    data object Wps : WifiTip

    /** Connected on 2.4 GHz while the box's 5 GHz network is heard well. [ssid] is that 5 GHz network's name. */
    data class Use5Ghz(val ssid: String, val sameName: Boolean, val rssi: Int) : WifiTip

    /** Another access point of the same network is much louder: the phone stays on a far one. */
    data class Roam(val bssid: String, val rssi: Int, val currentRssi: Int, val band: WifiBand, val channel: Int) : WifiTip

    /** On 2.4 GHz, on a channel between 1, 6 and 11: it overlaps two of them at once. [best] is the quietest of the three. */
    data class Overlap24(val channel: Int, val best: Int, val networks: Int) : WifiTip

    /** 40 MHz on 2.4 GHz while other networks share that stretch: it takes most of the band and collides more. */
    data class Wide24(val widthMhz: Int, val networks: Int) : WifiTip

    /** WPA2 without protected management frames (802.11w): anyone can send forged disconnections. */
    data object NoPmf : WifiTip

    /**
     * On a radar channel (5 GHz, 52 to 144): the box must go quiet and move when it detects a radar. [movedFrom] is set
     * when the box was just seen leaving such a channel.
     */
    data class Dfs(val channel: Int, val movedFrom: Int?) : WifiTip
}

/** A change of channel by the same access point, as seen from the phone (a radar, or the box's own channel choice). */
data class ChannelMove(val atMs: Long, val bssid: String, val fromFreq: Int, val toFreq: Int)

/**
 * Advice about the network the phone is connected to, from the scan: its protection, its band, its channel and width, and
 * whether a better access point of the same network is around. Most pressing first. The crowded channel is given by
 * [ChannelAdvisor] and shown on its own.
 */
object WifiAdvisor {
    /** A 5 GHz network weaker than this is not worth moving to: 5 GHz goes less far through walls. */
    const val MIN_5G_RSSI = -70
    /** Another access point of the network must be this much louder, and the current one this weak, to suggest roaming. */
    const val ROAM_MARGIN_DB = 12
    const val ROAM_WEAK_RSSI = -67
    /** Networks below this level hardly disturb anyone. */
    const val NEIGHBOUR_RSSI = -82
    /** A channel move older than this is no longer news. */
    const val MOVE_FRESH_MS = 30 * 60_000L

    private val Clear24 = setOf(1, 6, 11)

    fun advise(
        aps: List<WifiAp>,
        ssid: String?,
        bssid: String?,
        frequency: Int,
        rssi: Int,
        move: ChannelMove? = null,
        nowMs: Long = System.currentTimeMillis(),
    ): List<WifiTip> {
        val band = bandOf(frequency)
        val channel = channelOf(frequency)
        val own = aps.firstOrNull { it.bssid.equals(bssid, true) }
        val name = ssid?.removeSurrounding("\"")?.takeIf { it.isNotEmpty() } ?: own?.ssid
        val tips = mutableListOf<WifiTip>()

        own?.caps?.takeIf { it.isNotEmpty() }?.let { caps ->
            weakness(caps)?.let { tips += WifiTip.Weak(it) }
            if ("[WPS" in caps) tips += WifiTip.Wps
        }

        if (band == WifiBand.B24) better5(aps, name, bssid)?.let { tips += it }

        if (rssi <= ROAM_WEAK_RSSI && name != null) {
            val alt = aps.filter { it.ssid == name && !it.bssid.equals(bssid, true) && !(bssid != null && sameBox(it.bssid, bssid)) }
                .maxByOrNull { it.rssi }
            if (alt != null && alt.rssi - rssi >= ROAM_MARGIN_DB && alt.rssi >= -70) tips += WifiTip.Roam(alt.bssid, alt.rssi, rssi, alt.band, alt.channel)
        }

        if (band == WifiBand.B24) {
            val others = aps.filter { it.band == WifiBand.B24 && it.rssi >= NEIGHBOUR_RSSI && it.ssid != name && !it.bssid.equals(bssid, true) }
            if (channel !in Clear24 && channel in 1..13) {
                val near = others.count { kotlin.math.abs(it.channel - channel) <= 4 }
                if (near > 0) {
                    val best = ChannelAdvisor.advise(aps, band, name, bssid).best?.channel ?: Clear24.minBy { kotlin.math.abs(it - channel) }
                    tips += WifiTip.Overlap24(channel, best, near)
                }
            }
            val width = own?.widthMhz ?: 20
            if (width >= 40) {
                val centre = own?.centerFrequency?.takeIf { it > 0 } ?: frequency
                val near = others.count { kotlin.math.abs((it.centerFrequency.takeIf { c -> c > 0 } ?: it.frequency) - centre) < (width + it.widthMhz.coerceAtLeast(20)) / 2 }
                if (near >= 2) tips += WifiTip.Wide24(width, near)
            }
        }

        own?.caps?.let { caps ->
            if (weakness(caps) == null && "PSK" in caps && "SAE" !in caps && "[MFP" !in caps && ("RSN" in caps || "WPA2" in caps)) tips += WifiTip.NoPmf
        }

        val fresh = move?.takeIf { nowMs - it.atMs in 0..MOVE_FRESH_MS && it.bssid.equals(bssid, true) && isDfs(it.fromFreq) && it.toFreq == frequency }
        if (isDfs(frequency) || fresh != null) tips += WifiTip.Dfs(channel, fresh?.let { channelOf(it.fromFreq) })
        return tips
    }

    /** 5 GHz channels 52 to 144: radar detection required. */
    fun isDfs(freq: Int) = bandOf(freq) == WifiBand.B5 && channelOf(freq) in 52..144

    /** The weakest protection a network allows, from its scan capabilities; null when it is sound. */
    fun weakness(caps: String): WeakSecurity? {
        val c = caps.uppercase()
        return when {
            "WEP" in c -> WeakSecurity.Wep
            listOf("WPA", "RSN", "SAE", "OWE", "EAP", "PSK").none { it in c } -> WeakSecurity.Open
            "[WPA-" in c -> WeakSecurity.Wpa1
            "TKIP" in c -> WeakSecurity.Tkip
            else -> null
        }
    }

    /** The 5 GHz network of the same box, heard well enough to move to. */
    private fun better5(aps: List<WifiAp>, name: String?, bssid: String?): WifiTip.Use5Ghz? {
        val key = name?.let(::baseName)
        val cands = aps.filter { it.band == WifiBand.B5 && it.rssi >= MIN_5G_RSSI }.mapNotNull { ap ->
            when {
                name != null && ap.ssid == name -> ap to true
                key != null && key.length >= 3 && baseName(ap.ssid) == key -> ap to false
                bssid != null && sameBox(ap.bssid, bssid) && !ap.ssid.contains("guest", true) -> ap to false
                else -> null
            }
        }
        val (ap, same) = cands.maxWithOrNull(compareBy<Pair<WifiAp, Boolean>> { it.second }.thenBy { it.first.rssi }) ?: return null
        return WifiTip.Use5Ghz(ap.ssid, same, ap.rssi)
    }

    private val BandMarks = Regex("""(5g(hz)?|2[.,]?4g(hz)?|2g)$""")

    /** A network's name without its band mark: "Box-1234_5GHz" and "Box-1234" give the same. */
    internal fun baseName(ssid: String): String {
        var s = ssid.lowercase().filter { it.isLetterOrDigit() || it == '.' || it == ',' || it.isWhitespace() }
        s = s.replace(Regex("""\s+"""), "")
        s = BandMarks.replace(s, "")
        return s.filter { it.isLetterOrDigit() }
    }

    /**
     * Two BSSIDs of one box: boxes give each radio an address that differs from the others only in its first byte (the
     * "locally administered" variant) and its last.
     */
    fun sameBox(a: String, b: String): Boolean {
        val x = a.split(':', '-')
        val y = b.split(':', '-')
        if (x.size != 6 || y.size != 6 || a.equals(b, true)) return false
        return (1..4).all { x[it].equals(y[it], true) }
    }
}
