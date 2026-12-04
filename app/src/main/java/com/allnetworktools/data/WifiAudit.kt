package com.allnetworktools.data

import com.allnetworktools.R
import com.allnetworktools.util.S

/** What the DNS check found: [nxAnswer], the address given for a name that does not exist; [wrong], (name, expected, answered). */
data class DnsVerdict(val nxAnswer: String?, val wrong: List<Triple<String, String, String>>)

/** HTTPS seen through the network: [untrustedHost], the first site whose certificate the phone did not trust. */
data class TlsVerdict(val untrustedHost: String?)

/** Everything one run of the Wi-Fi audit gathered; null for what could not be read. */
data class WifiAuditInput(
    val conn: WifiConnection,
    /** The last Wi-Fi scan; null when Android gives none (location off or refused). */
    val scan: List<WifiAp>?,
    val link: LinkSnapshot?,
    val gatewayPorts: Set<Int>?,
    val firstHop: String?,
    val dns: DnsVerdict?,
    val tls: TlsVerdict?,
    /** Whether the gateway answered a UPnP search for an Internet gateway device. */
    val upnpIgd: Boolean?,
    val firstSeen: Map<String, Long> = emptyMap(),
    val ssidFirstSeen: Map<String, Long> = emptyMap(),
    val now: Long = 0L,
    /** The router's UPnP port forwards to the Internet. */
    val upnpMappings: List<com.allnetworktools.data.net.PortMapping>? = null,
)

data class AuditGroup(val kind: Kind, val checks: List<SecCheck>) {
    enum class Kind { Encryption, Rogue, Mitm, Router }
}

/** The Wi-Fi network audit: encryption, fake access points, man in the middle and the router, each with what to fix. */
object WifiAudit {
    fun groups(i: WifiAuditInput): List<AuditGroup> = listOf(
        AuditGroup(AuditGroup.Kind.Encryption, encryption(i)),
        AuditGroup(AuditGroup.Kind.Rogue, rogue(i)),
        AuditGroup(AuditGroup.Kind.Mitm, mitm(i)),
        AuditGroup(AuditGroup.Kind.Router, router(i)),
    ).filter { it.checks.isNotEmpty() }

    fun score(groups: List<AuditGroup>): Int = NetworkAudit.score(groups.flatMap { it.checks })

    private fun ap(i: WifiAuditInput): WifiAp? = i.scan?.firstOrNull { it.bssid.equals(i.conn.bssid, true) }

    fun encryption(i: WifiAuditInput): List<SecCheck> = buildList {
        val ap = ap(i)
        val caps = ap?.caps
        NetworkAudit.encryption(i.conn, caps).forEach { c ->
            add(
                when (c.title) {
                    S(R.string.open_network) -> c.copy(fix = S(R.string.wa_fix_open))
                    "Enhanced Open (OWE)" -> c.copy(fix = S(R.string.wa_fix_owe))
                    S(R.string.unprotected_management_frames) -> c.copy(fix = S(R.string.wa_fix_pmf))
                    else -> c
                },
            )
        }
        val c = caps.orEmpty()
        if ("[WPA-" in c && "[RSN-" !in c) {
            add(SecCheck(CheckLevel.Bad, S(R.string.wa_wpa1_title), S(R.string.wa_wpa1_detail), S(R.string.wa_wpa1_fix)))
        }
        val ssid = i.conn.ssid?.takeIf { it.isNotBlank() }
        if (ssid != null) DefaultSsid.model(ssid)?.let {
            add(SecCheck(CheckLevel.Info, S(R.string.wa_default_ssid_title), S(R.string.wa_default_ssid_detail, ssid), S(R.string.wa_default_ssid_fix)))
        }
        if (ap != null && ap.ssid.isBlank()) {
            add(SecCheck(CheckLevel.Info, S(R.string.wa_hidden_title), S(R.string.wa_hidden_detail), S(R.string.wa_hidden_fix)))
        }
    }

    fun rogue(i: WifiAuditInput): List<SecCheck> {
        val ssid = i.conn.ssid?.takeIf { it.isNotBlank() } ?: return emptyList()
        val scan = i.scan ?: return listOf(SecCheck(CheckLevel.Info, S(R.string.wa_rogue_noscan_title), S(R.string.wa_rogue_noscan_detail), S(R.string.wa_rogue_noscan_fix)))
        val report = EvilTwin.analyze(scan.filter { it.ssid == ssid }, i.firstSeen, i.ssidFirstSeen, i.now).firstOrNull()
        val findings = report?.findings.orEmpty()
        if (findings.isEmpty()) {
            return listOf(SecCheck(CheckLevel.Good, S(R.string.wa_rogue_ok_title), S(R.string.wa_rogue_ok_detail, ssid, report?.aps?.size ?: 1)))
        }
        return findings.map { f ->
            val level = when (f.risk) {
                TwinRisk.High -> CheckLevel.Bad
                TwinRisk.Medium -> CheckLevel.Warn
                TwinRisk.Low, TwinRisk.None -> CheckLevel.Info
            }
            val who = f.bssids.takeIf { it.isNotEmpty() }?.joinToString(", ")?.let { "\n$it" }.orEmpty()
            SecCheck(level, f.title, f.detail + who, if (level == CheckLevel.Info) null else S(R.string.wa_rogue_fix))
        }
    }

    fun mitm(i: WifiAuditInput): List<SecCheck> = buildList {
        val l = i.link
        if (l != null) {
            val snap = GatewaySnapshot(i.now, l.gateway, l.dhcpServer, l.dns, l.ipv6Routers, i.firstHop, i.conn.bssid)
            MitmWatch.checks(snap).forEach { c ->
                add(
                    when (c.title) {
                        S(R.string.a_device_is_in_the_middle) -> c.copy(fix = S(R.string.wa_fix_mitm))
                        S(R.string.dhcp_server_other_than_the_router) -> c.copy(fix = S(R.string.wa_fix_dhcp))
                        S(R.string.several_ipv6_routers) -> c.copy(fix = S(R.string.wa_fix_ipv6))
                        else -> c
                    },
                )
            }
        }
        i.dns?.let { d ->
            when {
                d.wrong.isNotEmpty() -> d.wrong.first().let { (name, want, got) ->
                    add(SecCheck(CheckLevel.Bad, S(R.string.wa_dns_fake_title), S(R.string.wa_dns_fake_detail, name, want, got), S(R.string.wa_fix_dns)))
                }
                d.nxAnswer != null -> add(SecCheck(CheckLevel.Warn, S(R.string.wa_dns_nx_title), S(R.string.wa_dns_nx_detail, d.nxAnswer), S(R.string.wa_fix_dns)))
                else -> add(SecCheck(CheckLevel.Good, S(R.string.wa_dns_ok_title), S(R.string.wa_dns_ok_detail)))
            }
        }
        i.tls?.let { t ->
            add(
                if (t.untrustedHost != null) SecCheck(CheckLevel.Bad, S(R.string.wa_tls_bad_title), S(R.string.wa_tls_bad_detail, t.untrustedHost), S(R.string.wa_tls_bad_fix))
                else SecCheck(CheckLevel.Good, S(R.string.wa_tls_ok_title), S(R.string.wa_tls_ok_detail)),
            )
        }
        if (l != null) add(NetworkAudit.dnsPrivacy(l))
    }

    fun router(i: WifiAuditInput): List<SecCheck> = buildList {
        i.gatewayPorts?.let { ports ->
            NetworkAudit.router(ports).forEach { c ->
                add(
                    when (c.title) {
                        S(R.string.telnet_open_on_the_router) -> c.copy(fix = S(R.string.wa_fix_telnet))
                        S(R.string.router_administration_over_http) -> c.copy(fix = S(R.string.wa_fix_http_admin))
                        else -> c
                    },
                )
            }
        }
        i.upnpMappings?.filter { it.enabled }?.takeIf { it.isNotEmpty() }?.let { m ->
            add(
                SecCheck(
                    CheckLevel.Warn, com.allnetworktools.util.P(R.plurals.p_wa_upnp_open, m.size, m.size),
                    m.take(12).joinToString("\n") { it.label } + if (m.size > 12) "\n…" else "",
                    S(R.string.wa_upnp_open_fix),
                ),
            )
        }
        when (i.upnpIgd) {
            true -> add(SecCheck(CheckLevel.Warn, S(R.string.wa_upnp_title), S(R.string.wa_upnp_detail), S(R.string.wa_upnp_fix)))
            false -> add(SecCheck(CheckLevel.Good, S(R.string.wa_upnp_off_title), S(R.string.wa_upnp_off_detail)))
            null -> Unit
        }
        val l = i.link
        if (l != null && l.captivePortal) add(SecCheck(CheckLevel.Warn, S(R.string.wa_captive_title), S(R.string.wa_captive_detail), S(R.string.wa_captive_fix)))
        else if (l != null && !l.validated) add(SecCheck(CheckLevel.Info, S(R.string.wa_noinet_title), S(R.string.wa_noinet_detail)))
    }
}

/** Network names routers and boxes broadcast as shipped: a sign their settings were never changed. */
object DefaultSsid {
    private val patterns = listOf(
        "TP-Link", "TP-LINK", "NETGEAR", "Linksys", "dlink", "D-Link", "DLink", "ASUS", "Tenda", "Xiaomi", "Redmi", "HUAWEI",
        "Huawei", "ZTE", "Belkin", "Livebox", "Freebox", "Bbox", "SFR", "Vodafone", "FRITZ!Box", "Sunrise", "Swisscom",
        "Proximus", "Telenet", "VOO", "BELL", "Fios", "ATT", "NETIASPOT", "Orange", "Movistar", "MOVISTAR", "Digi", "UPC",
        "TALKTALK", "SKY", "BTHub", "BT-", "Virgin Media", "Telekom", "o2-WLAN", "WLAN-", "MERCUSYS", "Totolink", "Cudy",
        "Wavlink", "Ubee", "Technicolor", "Sagemcom", "ARRIS", "SpectrumSetup", "MySpectrumWiFi", "Zyxel", "Keenetic", "MikroTik",
    )

    /** The maker or operator whose factory name [ssid] carries ("TP-Link_3A7F", "Livebox-1C2D"), or null. */
    fun model(ssid: String): String? {
        val brand = patterns.firstOrNull { ssid.startsWith(it) } ?: return null
        // The rest must look generated: a separator or a digit, then hex, digits or a short code, not a word chosen by someone.
        val rest = ssid.substring(brand.length).trimStart('_', '-', ' ', '!')
        val generated = rest.isEmpty() || Regex("^(?:[0-9A-Fa-f]{2,8}|\\d{2,8}|[0-9A-Za-z]{4,8}(?:[-_ ][0-9A-Za-z]{1,6})?|(?:2\\.4G|5G|5GHz|_5G|EXT)?)(?:[-_ ]?(?:2\\.4G|2G|5G|5GHz|6G|EXT|Guest|Gast|Box))?$").matches(rest)
        val looksCoded = rest.any { it.isDigit() } || rest.isEmpty() || rest.all { it.isUpperCase() || it.isDigit() }
        return if (generated && looksCoded) brand else null
    }
}
