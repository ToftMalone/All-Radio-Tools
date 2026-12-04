package com.allnetworktools.data

import com.allnetworktools.R
import com.allnetworktools.data.net.CarrierCheck
import com.allnetworktools.data.net.CarrierResult
import com.allnetworktools.util.P
import com.allnetworktools.util.S
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Everything one look at the mobile network gathered; [carrier] is null until the carrier was tested. */
data class CellAuditInput(
    val state: CellState?,
    /** The cells could be read (location and phone state allowed). */
    val permitted: Boolean,
    /** The background watch is on, and what it raised, newest first. */
    val watching: Boolean,
    val anomalies: List<CellAnomaly>,
    val carrier: CarrierResult?,
)

data class CellAuditGroup(val kind: Kind, val checks: List<SecCheck>) {
    enum class Kind { Link, Watch, Carrier }
}

/**
 * The mobile network audit: how well the current connection protects the phone, whether the watch (fake base
 * stations, SIM swap, jammers) is on and what it saw, and what the carrier does to traffic.
 */
object CellAudit {
    fun groups(i: CellAuditInput): List<CellAuditGroup> = listOf(
        CellAuditGroup(CellAuditGroup.Kind.Link, link(i)),
        CellAuditGroup(CellAuditGroup.Kind.Watch, watch(i)),
        CellAuditGroup(CellAuditGroup.Kind.Carrier, carrier(i.carrier)),
    ).filter { it.checks.isNotEmpty() }

    fun score(groups: List<CellAuditGroup>): Int = NetworkAudit.score(groups.flatMap { it.checks })

    fun title(k: CellAuditGroup.Kind): String = when (k) {
        CellAuditGroup.Kind.Link -> S(R.string.ca_group_link)
        CellAuditGroup.Kind.Watch -> S(R.string.ca_group_watch)
        CellAuditGroup.Kind.Carrier -> S(R.string.ca_group_carrier)
    }

    fun link(i: CellAuditInput): List<SecCheck> = buildList {
        val s = i.state
        if (s == null && !i.permitted) return@buildList
        if (s == null || !s.hasService) {
            add(SecCheck(CheckLevel.Info, S(R.string.ca_noservice_title), S(R.string.ca_noservice_detail)))
            return@buildList
        }
        val fix2g = S(R.string.ca_2g_fix)
        when (s.techLabel) {
            "2G" -> add(SecCheck(CheckLevel.Bad, S(R.string.ca_2g_title), S(R.string.ca_2g_detail), fix2g))
            "3G" -> add(SecCheck(CheckLevel.Info, S(R.string.ca_3g_title), S(R.string.ca_3g_detail)))
            "5G SA" -> add(SecCheck(CheckLevel.Good, S(R.string.ca_5gsa_title), S(R.string.ca_5gsa_detail)))
            "4G", "4G+", "5G NSA", "5G+" -> add(SecCheck(CheckLevel.Good, S(R.string.ca_4g_title, s.techLabel), S(R.string.ca_4g_detail)))
        }
        if (s.techLabel != "2G") {
            val fell = i.anomalies.firstOrNull { it.kind == CellAnomalyKind.Downgrade2G }
            if (fell != null) {
                val at = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(fell.timeMs))
                add(SecCheck(CheckLevel.Warn, S(R.string.ca_2g_seen_title), S(R.string.ca_2g_seen_detail, at), fix2g))
            } else {
                add(SecCheck(CheckLevel.Info, S(R.string.ca_2g_allowed_title), S(R.string.ca_2g_allowed_detail), fix2g))
            }
        }
        if (s.roaming) add(SecCheck(CheckLevel.Info, S(R.string.ca_roaming_title, s.operator ?: "—"), S(R.string.ca_roaming_detail)))
        if (s.serving?.csg != null) add(SecCheck(CheckLevel.Info, S(R.string.ca_femto_title), S(R.string.anomaly_femtocell_body), S(R.string.ca_femto_fix)))
    }

    fun watch(i: CellAuditInput): List<SecCheck> = buildList {
        if (i.watching) add(SecCheck(CheckLevel.Good, S(R.string.ca_watch_on_title), S(R.string.ca_watch_on_detail)))
        else add(SecCheck(CheckLevel.Info, S(R.string.ca_watch_off_title), S(R.string.ca_watch_off_detail), S(R.string.ca_watch_off_fix)))
        val strong = i.anomalies.filter { it.kind.severity >= 2 }
        if (strong.isNotEmpty()) {
            add(
                SecCheck(
                    if (strong.any { it.kind.severity >= 3 }) CheckLevel.Bad else CheckLevel.Warn,
                    P(R.plurals.p_ca_alerts, strong.size, strong.size),
                    S(R.string.ca_alerts_detail, strong.map { anomalyTitle(it.kind) }.distinct().joinToString(", ")),
                    S(R.string.ca_alerts_fix),
                ),
            )
        }
    }

    fun carrier(c: CarrierResult?): List<SecCheck> = buildList {
        if (c == null) return@buildList
        if (!c.reached) {
            add(SecCheck(CheckLevel.Info, S(R.string.ca_nodata_title), S(R.string.ca_nodata_detail), S(R.string.ca_nodata_fix)))
            return@buildList
        }
        val webFix = S(R.string.ca_headers_fix)
        c.added?.let { added ->
            val id = c.identity
            when {
                id.isNotEmpty() -> add(SecCheck(CheckLevel.Bad, S(R.string.ca_number_title), S(R.string.ca_number_detail, id.joinToString(", ") { "${it.first}: ${it.second}" }), S(R.string.ca_number_fix)))
                added.isNotEmpty() -> add(SecCheck(CheckLevel.Warn, S(R.string.ca_headers_title), S(R.string.ca_headers_detail, added.joinToString(", ") { it.first }), webFix))
                else -> add(SecCheck(CheckLevel.Good, S(R.string.ca_headers_ok_title), S(R.string.ca_headers_ok_detail)))
            }
        }
        if (c.proxy.isNotEmpty()) add(SecCheck(CheckLevel.Warn, S(R.string.ca_proxy_title), S(R.string.ca_proxy_detail, c.proxy.joinToString(", ")), webFix))
        when (c.contentChanged) {
            true -> add(SecCheck(CheckLevel.Warn, S(R.string.ca_content_title), S(R.string.ca_content_detail), webFix))
            false -> add(SecCheck(CheckLevel.Good, S(R.string.ca_content_ok_title), S(R.string.ca_content_ok_detail)))
            null -> Unit
        }
        c.dns?.let { d ->
            // With the DNS in clear, its own check below already says to turn private DNS on.
            val fix = if (c.privateDns == false) null else S(R.string.ca_dns_fix)
            when {
                d.wrong.isNotEmpty() -> d.wrong.first().let { (name, want, got) -> add(SecCheck(CheckLevel.Bad, S(R.string.wa_dns_fake_title), S(R.string.wa_dns_fake_detail, name, want, got), fix)) }
                d.nxAnswer != null -> add(SecCheck(CheckLevel.Warn, S(R.string.wa_dns_nx_title), S(R.string.wa_dns_nx_detail, d.nxAnswer), fix))
                else -> add(SecCheck(CheckLevel.Good, S(R.string.wa_dns_ok_title), S(R.string.wa_dns_ok_detail)))
            }
        }
        c.tls?.let { t ->
            add(
                if (t.untrustedHost != null) SecCheck(CheckLevel.Bad, S(R.string.wa_tls_bad_title), S(R.string.wa_tls_bad_detail, t.untrustedHost), S(R.string.ca_tls_fix))
                else SecCheck(CheckLevel.Good, S(R.string.wa_tls_ok_title), S(R.string.wa_tls_ok_detail)),
            )
        }
        c.privateDns?.let { on -> add(NetworkAudit.dnsPrivacy(LinkSnapshot(false, null, emptyList(), emptyList(), null, on, c.privateDnsServer, true, false))) }
        c.exitIp?.let { ip ->
            val local = c.localIp
            val shared = local == null || local != ip && CarrierCheck.shared(local)
            add(SecCheck(CheckLevel.Info, S(R.string.ca_ip_title), S(if (shared) R.string.ca_ip_shared_detail else R.string.ca_ip_public_detail, ip)))
        }
    }
}
