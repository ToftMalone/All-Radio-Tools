package com.allnetworktools.data

import com.allnetworktools.R
import com.allnetworktools.data.net.FirmwareCpe
import com.allnetworktools.data.net.Product
import com.allnetworktools.data.net.ProductVulns
import com.allnetworktools.data.net.Severity
import com.allnetworktools.util.P
import com.allnetworktools.util.S

/** What a network is, for the filters and the neighbourhood summary. */
enum class NearbyTag { Open, Weak, Wps, NoPmf, Default, Old, Hidden, Iot, Phone, Personal, Public, Flaws }

/** How a network is protected, from its scan capabilities and RSN element. */
enum class NearbyProtection { Open, Owe, Wep, Wpa1, Wpa2, Transition, Wpa3, Enterprise, Enterprise192 }

/** One network around, as audited: the access points sharing its name, what was found, its score and its tags. */
data class NearbyNetwork(
    val key: String,
    /** Null for a hidden network. */
    val ssid: String?,
    val aps: List<WifiAp>,
    val protection: NearbyProtection,
    val checks: List<SecCheck>,
    val tags: Set<NearbyTag>,
    val wps: WpsInfo?,
    /** The router's firmware, from its WPS maker and model, to look up in the NVD. */
    val product: Product?,
) {
    val rssi: Int get() = aps.maxOf { it.rssi }
    val score: Int get() = NetworkAudit.score(checks)
    val worst: CheckLevel get() = checks.minOfOrNull { it.level.ordinal }?.let { CheckLevel.entries[it] } ?: CheckLevel.Good
}

/** The neighbourhood in numbers: how many networks, and how many of them show each weakness. */
data class NearbySummary(val total: Int, val counts: Map<NearbyTag, Int>) {
    fun count(t: NearbyTag) = counts[t] ?: 0
    fun percent(t: NearbyTag) = if (total == 0) 0 else (100.0 * count(t) / total).let { kotlin.math.round(it).toInt() }
}

/**
 * The audit of the Wi-Fi networks around, without joining them: everything comes from what each access point
 * broadcasts to everyone (beacons and probe responses, as Android's scans collect them). Nothing is sent to the networks,
 * and no password is tried.
 */
object NearbyAudit {
    fun protection(ap: WifiAp): NearbyProtection {
        val c = ap.caps.uppercase()
        val akms = ap.rsn?.akms.orEmpty()
        return when {
            "WEP" in c -> NearbyProtection.Wep
            "SUITE_B_192" in c || "802.1X-SuiteB-192" in akms -> NearbyProtection.Enterprise192
            "EAP" in c || akms.any { it.startsWith("802.1X") || it.startsWith("FT-802.1X") } -> NearbyProtection.Enterprise
            "OWE" in c || "OWE" in akms -> NearbyProtection.Owe
            listOf("WPA", "RSN", "SAE", "PSK").none { it in c } && ap.rsn == null -> NearbyProtection.Open
            "[WPA-" in c && "[RSN-" !in c && "[WPA2-" !in c -> NearbyProtection.Wpa1
            ("SAE" in c || akms.any { it.contains("SAE") }) && ("PSK" in c.replace("SAE", "") || akms.any { it.contains("PSK") }) -> NearbyProtection.Transition
            "SAE" in c || akms.any { it.contains("SAE") } -> NearbyProtection.Wpa3
            else -> NearbyProtection.Wpa2
        }
    }

    /** Weakest first: the protection a group of access points offers is that of its weakest one. */
    private val weakness = listOf(
        NearbyProtection.Open, NearbyProtection.Wep, NearbyProtection.Wpa1, NearbyProtection.Owe, NearbyProtection.Wpa2,
        NearbyProtection.Transition, NearbyProtection.Wpa3, NearbyProtection.Enterprise, NearbyProtection.Enterprise192,
    )

    fun tkip(ap: WifiAp): Boolean = "TKIP" in ap.caps.uppercase() || ap.rsn?.let { "TKIP" in it.pairwise } == true

    /** WPA1 alongside WPA2 (mixed mode): the old protocol is still accepted. */
    fun wpa1Mixed(ap: WifiAp): Boolean = "[WPA-" in ap.caps.uppercase() && ("[RSN-" in ap.caps.uppercase() || "[WPA2-" in ap.caps.uppercase())

    // ---- Names ------------------------------------------------------------------------------------

    private val IotPrefixes = listOf(
        "esp_", "esp-", "esp32", "esp8266", "tasmota", "shelly", "sonoff", "itead", "ewelink", "smartlife", "tuyasmart", "tuya", "sl-",
        "tapo_", "meross_", "yeelink", "yeelight", "wyze", "ring-", "ring setup", "nest-", "wled", "broadlink", "mihome", "xiaomi-",
        "zhimi-", "chuangmi-", "lumi-", "roborock-", "dreame-", "viomi-", "ezviz_", "ipcam", "reolink", "sengled", "lifx", "govee",
        "ecovacs", "tado", "netatmo", "wemo", "kasa", "tp-link_smart", "hp-setup", "canon_ij_", "dyson", "philips-hue", "midea_",
        "smart_", "nuki", "rachio", "ecobee", "switchbot", "aqara", "blink-", "arlo", "eufy", "imou", "tplink_smart",
    )
    private val SetupWords = Regex("(?i)(setup|config|provision|_miap|-miap|onboard|pairing)")

    /** A connected object broadcasting its own network to be set up ("ESP_3A1B2C", "shelly1-A4CF12", "Tapo_Plug_1234"). */
    fun iotSetup(ssid: String): Boolean {
        val s = ssid.lowercase()
        if (s.startsWith("direct-")) return false
        return IotPrefixes.any { s.startsWith(it) } || SetupWords.containsMatchIn(ssid)
    }

    private val PhonePatterns = Regex(
        "(?i)(^|\\s|'s\\s)(iphone|ipad)\\b|^androidap|^android\\s?\\w*$|^galaxy|^redmi|^poco\\b|^pixel\\b|^oneplus|^huawei (p|mate|nova)|^xiaomi \\d|^moto\\b|^oppo|^vivo\\b|^realme|^nothing phone|^honor",
    )

    /** A phone sharing its connection ("iPhone de Léa", "Galaxy S23", "AndroidAP_1234"). */
    fun phoneHotspot(ssid: String): Boolean = PhonePatterns.containsMatchIn(ssid.trim())

    private val PersonalPatterns = Regex(
        "(?i)(\\b(de|d'|von|van|di|da|del)\\s*\\p{Lu}\\p{Ll}{2,})|(\\p{L}{3,}'s\\b)|(\\b(famille|family|familie|famiglia|familia|fam\\.)\\b)|(\\b(apt|appt|appart\\w*|flat|étage|etage|floor|chambre|room|wohnung|piso)\\b\\s*\\d*)",
    )

    /** A name that gives away a person or a place: a first name, a family, a flat. */
    fun personal(ssid: String): Boolean = PersonalPatterns.containsMatchIn(ssid)

    private val PublicPatterns = listOf(
        "freewifi", "free wifi", "free-wifi", "sfr wifi", "sfr_wifi", "orange wifi", "orange_wifi", "_sncf", "sncf", "wifi_gare", "wifi gare",
        "mcdonald", "starbucks", "burger king", "airport", "aeroport", "aéroport", "hotel", "hôtel", "guest", "invité", "invite", "gast",
        "public", "wifi gratuit", "wifi-gratuit", "bt wi-fi", "xfinitywifi", "boingo", "bouygues telecom wi-fi", "fon", "paris_wi-fi",
        "paris wi-fi", "wifirst", "ikea", "decathlon", "carrefour", "auchan", "leclerc", "free_wifi", "telekom", "vodafone hotspot",
    )

    /** A public hotspot: a café, a station, a hotel, an operator's network. */
    fun publicHotspot(ssid: String): Boolean {
        val s = ssid.lowercase()
        return PublicPatterns.any { p -> if (p == "fon" || p == "gast" || p == "public") Regex("(^|[^a-z])$p([^a-z]|$)").containsMatchIn(s) else p in s }
    }

    // ---- The audit ----------------------------------------------------------------------------------

    /** Every network around, grouped by name (each hidden access point on its own), with its checks. */
    fun networks(aps: Collection<WifiAp>, vulns: Map<String, ProductVulns> = emptyMap()): List<NearbyNetwork> =
        aps.groupBy { if (it.hidden) "hidden:${it.bssid.lowercase()}" else "ssid:${it.ssid}" }.map { (key, group) -> audit(key, group, vulns) }

    fun audit(key: String, group: List<WifiAp>, vulns: Map<String, ProductVulns>): NearbyNetwork {
        val hidden = group.first().hidden
        val ssid = if (hidden) null else group.first().ssid
        val prot = group.map(::protection).minBy { weakness.indexOf(it) }
        val tags = mutableSetOf<NearbyTag>()
        val checks = mutableListOf<SecCheck>()
        val public = ssid != null && publicHotspot(ssid)

        // 1. Encryption.
        when (prot) {
            NearbyProtection.Open -> {
                tags += NearbyTag.Open
                checks += SecCheck(if (public) CheckLevel.Warn else CheckLevel.Bad, S(R.string.open_network), S(R.string.no_encryption_anyone_in_range_can), S(R.string.na_open_fix))
            }
            NearbyProtection.Owe -> checks += SecCheck(CheckLevel.Info, "Enhanced Open (OWE)", S(R.string.traffic_is_encrypted_but_anyone_can))
            NearbyProtection.Wep -> {
                tags += NearbyTag.Weak
                checks += SecCheck(CheckLevel.Bad, S(R.string.wep_encryption), S(R.string.wep_breaks_in_minutes_switch_the))
            }
            NearbyProtection.Wpa1 -> {
                tags += NearbyTag.Weak
                checks += SecCheck(CheckLevel.Bad, S(R.string.wa_wpa1_title), S(R.string.wa_wpa1_detail))
            }
            NearbyProtection.Wpa2 -> checks += SecCheck(CheckLevel.Info, S(R.string.wpa2_personal), S(R.string.fine_if_the_password_is_long))
            NearbyProtection.Transition -> checks += SecCheck(CheckLevel.Info, S(R.string.wpa2_wpa3_transition_mode), S(R.string.the_access_point_still_accepts_wpa2))
            NearbyProtection.Wpa3 -> checks += SecCheck(CheckLevel.Good, S(R.string.wpa3_personal), S(R.string.current_protocol_protects_the_password_against))
            NearbyProtection.Enterprise -> checks += SecCheck(CheckLevel.Good, S(R.string.wpa_enterprise), S(R.string.every_user_has_their_own_credentials))
            NearbyProtection.Enterprise192 -> checks += SecCheck(CheckLevel.Good, S(R.string.wpa3_enterprise_192_bit), S(R.string.the_strongest_level_of_wi_fi))
        }
        if (prot != NearbyProtection.Wpa1 && group.any(::wpa1Mixed)) {
            tags += NearbyTag.Weak
            checks += SecCheck(CheckLevel.Bad, S(R.string.na_wpa_mixed_title), S(R.string.na_wpa_mixed_detail))
        }
        if (prot !in setOf(NearbyProtection.Open, NearbyProtection.Wep) && group.any(::tkip)) {
            tags += NearbyTag.Weak
            checks += SecCheck(CheckLevel.Bad, S(R.string.tkip_encryption), S(R.string.tkip_wpa1_is_obsolete_and_vulnerable))
        }

        // 2. Protected management frames, for the networks that have an RSN element.
        val rsnAps = group.filter { it.rsn != null || "[RSN-" in it.caps.uppercase() || "[WPA2-" in it.caps.uppercase() }
        if (rsnAps.isNotEmpty() && prot != NearbyProtection.Wep) {
            val required = rsnAps.all { it.rsn?.mfpRequired == true || "MFPR" in it.caps.uppercase() }
            val capable = rsnAps.all { it.rsn?.mfpCapable == true || it.rsn?.mfpRequired == true || "MFP" in it.caps.uppercase() }
            when {
                required || prot == NearbyProtection.Wpa3 -> checks += SecCheck(CheckLevel.Good, S(R.string.protected_management_frames_pmf), S(R.string.required_prevents_forced_disconnections_and_some))
                capable -> checks += SecCheck(CheckLevel.Info, S(R.string.protected_management_frames_pmf), S(R.string.offered_but_not_required_older_devices))
                else -> {
                    tags += NearbyTag.NoPmf
                    checks += SecCheck(CheckLevel.Warn, S(R.string.unprotected_management_frames), S(R.string.the_access_point_does_not_advertise))
                }
            }
        }

        // 3. WPS.
        val wps = group.mapNotNull { it.wps }.maxByOrNull { listOfNotNull(it.manufacturer, it.modelName, it.serial).size }
        val wpsOn = wps != null || group.any { "[WPS" in it.caps.uppercase() }
        if (wpsOn) {
            tags += NearbyTag.Wps
            when {
                wps?.unconfigured == true -> checks += SecCheck(CheckLevel.Bad, S(R.string.na_wps_unconf_title), S(R.string.na_wps_unconf_detail))
                wps != null && !wps.version2 && wps.pin -> checks += SecCheck(CheckLevel.Bad, S(R.string.na_wps_v1_title), S(R.string.na_wps_v1_detail))
                wps != null && !wps.pin -> checks += SecCheck(CheckLevel.Info, S(R.string.na_wps_pbc_title), S(R.string.na_wps_pbc_detail))
                else -> checks += SecCheck(CheckLevel.Warn, S(R.string.wps_enabled), S(R.string.the_wps_pin_can_be_brute))
            }
            if (wps?.locked == true) checks += SecCheck(CheckLevel.Warn, S(R.string.na_wps_locked_title), S(R.string.na_wps_locked_detail))
        }

        // 4. What WPS gives away about the device.
        if (wps != null) {
            val parts = listOfNotNull(
                wps.manufacturer, wps.model, wps.deviceName?.takeIf { d -> d != wps.modelName && d != wps.manufacturer },
                wps.serial?.let { S(R.string.na_serial, it) },
            ).distinct()
            if (parts.isNotEmpty()) {
                checks += SecCheck(if (wps.serial != null) CheckLevel.Warn else CheckLevel.Info, S(R.string.na_leak_title), S(R.string.na_leak_detail, parts.joinToString(" · ")))
            }
        }

        // 5. Known flaws of the router's model.
        val product = wps?.let { w -> FirmwareCpe.from(w.manufacturer, w.modelName?.takeIf { m -> m.any(Char::isDigit) } ?: w.modelNumber) }
        product?.let { p -> vulns[p.key] }?.takeIf { !it.failed && it.cves.isNotEmpty() }?.let { v ->
            tags += NearbyTag.Flaws
            val bad = v.exploited > 0 || v.worst == Severity.Critical
            val top = v.cves.take(3).joinToString("\n") { c -> listOfNotNull(c.id, c.score?.let { s -> "%.1f".format(java.util.Locale.ROOT, s) }, if (c.kev) S(R.string.da_kev) else null).joinToString(" · ") }
            checks += SecCheck(
                if (bad) CheckLevel.Bad else CheckLevel.Warn, P(R.plurals.p_na_cves, v.cves.size, v.cves.size),
                S(R.string.na_cve_detail, v.product.label) + "\n" + top, S(R.string.na_cve_fix),
            )
        }

        // 6. Factory name.
        if (ssid != null && DefaultSsid.model(ssid) != null) {
            tags += NearbyTag.Default
            checks += SecCheck(CheckLevel.Warn, S(R.string.wa_default_ssid_title), S(R.string.wa_default_ssid_detail, ssid))
        }

        // 7. Old hardware.
        if (group.all { it.standard in 1..4 } || prot in setOf(NearbyProtection.Wep, NearbyProtection.Wpa1)) {
            tags += NearbyTag.Old
            checks += SecCheck(CheckLevel.Info, S(R.string.old_hardware_wi_fi_4_or), S(R.string.old_access_points_often_no_longer))
        }

        // 9. Hidden.
        if (hidden) {
            tags += NearbyTag.Hidden
            checks += SecCheck(CheckLevel.Info, S(R.string.wa_hidden_title), S(R.string.wa_hidden_detail))
        }

        // 10. Objects in setup mode.
        if (ssid != null && iotSetup(ssid)) {
            tags += NearbyTag.Iot
            checks += if (prot == NearbyProtection.Open) SecCheck(CheckLevel.Bad, S(R.string.na_iot_title), S(R.string.na_iot_open_detail, ssid))
            else SecCheck(CheckLevel.Info, S(R.string.na_iot_title), S(R.string.na_iot_detail, ssid))
        }

        // 11. Privacy.
        if (ssid != null && phoneHotspot(ssid)) {
            tags += NearbyTag.Phone
            checks += SecCheck(CheckLevel.Info, S(R.string.na_phone_title), S(R.string.na_phone_detail))
        }
        if (ssid != null && personal(ssid)) {
            tags += NearbyTag.Personal
            checks += SecCheck(CheckLevel.Warn, S(R.string.na_name_title), S(R.string.na_name_detail, ssid))
        }

        // 12. Public hotspots.
        if (public) {
            tags += NearbyTag.Public
            checks += SecCheck(CheckLevel.Info, S(R.string.na_public_title), S(R.string.na_public_detail))
        }
        return NearbyNetwork(key, ssid, group.sortedByDescending { it.rssi }, prot, checks, tags, wps, product)
    }

    fun label(p: NearbyProtection) = when (p) {
        NearbyProtection.Open -> S(R.string.open)
        NearbyProtection.Owe -> "OWE"
        NearbyProtection.Wep -> "WEP"
        NearbyProtection.Wpa1 -> "WPA"
        NearbyProtection.Wpa2 -> "WPA2"
        NearbyProtection.Transition -> "WPA2/WPA3"
        NearbyProtection.Wpa3 -> "WPA3"
        NearbyProtection.Enterprise -> "Enterprise"
        NearbyProtection.Enterprise192 -> "WPA3 192-bit"
    }

    /** The protection as shown, "WPA/WPA2" when old WPA is still accepted alongside. */
    fun label(n: NearbyNetwork): String =
        if (n.protection == NearbyProtection.Wpa2 && n.aps.any(::wpa1Mixed)) "WPA/WPA2" else label(n.protection)

    fun summary(list: List<NearbyNetwork>): NearbySummary =
        NearbySummary(list.size, NearbyTag.entries.associateWith { t -> list.count { t in it.tags } })
}
