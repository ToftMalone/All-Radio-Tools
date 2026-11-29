package com.allnetworktools.data

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import com.allnetworktools.R
import com.allnetworktools.util.S
import java.io.ByteArrayOutputStream
import java.text.DateFormat
import java.util.Date
import com.allnetworktools.RoamEvent

/** How a measure stands: drawn as a coloured dot in the report. */
enum class ReportVerdict { Good, Fair, Poor, None }

/** [scored]: counts in the summary's score (the rows of long lists, such as the networks around, do not). */
data class ReportRow(val label: String, val value: String, val verdict: ReportVerdict = ReportVerdict.None, val scored: Boolean = true)

data class ReportSection(val title: String, val rows: List<ReportRow>, val notes: List<String> = emptyList())

/** Which report: the Wi-Fi one never shows the mobile network, and the mobile one never shows Wi-Fi. */
enum class ReportScope { Wifi, Mobile }

/** Parts of a report the user can leave out. The summary is always there. */
enum class ReportPart { Link, Channels, Speed, Audit, Glossary, Cell, CellNeighbours }

/** A speed test as the report needs it (bits per second, milliseconds). */
data class SpeedResult(
    val downBps: Double?, val upBps: Double?, val latencyMs: Double?, val jitterMs: Double?,
    val loadedDownMs: Double?, val loadedUpMs: Double?, val lossRatio: Double?, val isp: String?, val server: String?, val atMs: Long,
)

/** What the report is made from: a snapshot taken when it is generated. */
data class ReportData(
    val createdMs: Long,
    val device: String,
    val appVersion: String,
    val scope: ReportScope = ReportScope.Wifi,
    val wifi: WifiConnection? = null,
    val scan: List<WifiAp> = emptyList(),
    val wifiHistory: List<Float> = emptyList(),
    val roams: List<RoamEvent> = emptyList(),
    val audit: List<SecCheck>? = null,
    val auditSsid: String? = null,
    val lan: List<com.allnetworktools.data.net.LanDevice> = emptyList(),
    val cell: CellState? = null,
    val cellHistory: List<Float> = emptyList(),
    val sims: List<SimInfo> = emptyList(),
    val speed: SpeedResult? = null,
    /** Milliseconds since boot when the report was made (for how long the Wi-Fi has been connected). */
    val nowElapsedMs: Long = 0L,
    /** The maker of a MAC address, when known. */
    val vendor: (String) -> String? = { null },
    val parts: Set<ReportPart> = ReportPart.entries.toSet(),
)

/**
 * A diagnostic report to hand to an installer, an operator or a landlord. The Wi-Fi report: the link and the access
 * point in every detail, the signal's stability, addressing and DNS, the other access points of the network and the
 * roaming between them, the channels and the networks around, the speed, the devices on the network and the security
 * audit. The mobile report: the SIMs, the serving cell in every detail, the quality of the signal and what it allows,
 * its stability, the neighbour cells and the speed. Both open on a summary with a score and every advice gathered, and
 * end on a glossary. Built as sections (tested on their own), then drawn to an A4 PDF.
 */
object DiagnosticReport {
    private typealias V = ReportVerdict

    fun wifiVerdict(rssi: Int) = when { rssi >= -60 -> V.Good; rssi >= -72 -> V.Fair; else -> V.Poor }
    fun rsrpVerdict(rsrp: Int) = when { rsrp >= -95 -> V.Good; rsrp >= -108 -> V.Fair; else -> V.Poor }
    private fun rsrqVerdict(v: Int) = when { v >= -10 -> V.Good; v >= -15 -> V.Fair; else -> V.Poor }
    private fun sinrVerdict(v: Int) = when { v >= 13 -> V.Good; v >= 3 -> V.Fair; else -> V.Poor }
    private fun cqiVerdict(v: Int) = when { v >= 10 -> V.Good; v >= 7 -> V.Fair; else -> V.Poor }

    /** Networks sharing the connection's channel (other access points heard on it). */
    fun sameChannel(conn: WifiConnection, scan: List<WifiAp>): Int =
        scan.count { it.frequency == conn.frequency && !it.bssid.equals(conn.bssid, ignoreCase = true) }

    /** 2.4 GHz channels 5 apart do not overlap: the access points within 4 channels of [ch] weigh on it. */
    fun overlapLoad(ch: Int, scan: List<WifiAp>): Int = scan.count { it.band == WifiBand.B24 && kotlin.math.abs(it.channel - ch) <= 4 }

    /** The quietest of the three channels that do not overlap (1, 6, 11). */
    fun best24(scan: List<WifiAp>): Int = listOf(1, 6, 11).minBy { overlapLoad(it, scan) * 100 - it }

    private val QUIET_5 = listOf(36, 40, 44, 48, 149, 153, 157, 161)
    fun best5(scan: List<WifiAp>): Int = QUIET_5.minBy { c -> scan.count { it.band == WifiBand.B5 && it.channel == c } * 1000 + QUIET_5.indexOf(c) }

    data class Stats(val n: Int, val min: Float, val max: Float, val mean: Float, val sd: Float)
    fun stats(v: List<Float>): Stats? {
        val x = v.filter { !it.isNaN() }
        if (x.isEmpty()) return null
        val m = x.average().toFloat()
        val sd = kotlin.math.sqrt(x.sumOf { ((it - m) * (it - m)).toDouble() } / x.size).toFloat()
        return Stats(x.size, x.min(), x.max(), m, sd)
    }

    private fun dns(server: String, gateway: String?): String = when {
        server == gateway -> S(R.string.rp_dns_box)
        server in setOf("8.8.8.8", "8.8.4.4") || server.startsWith("2001:4860:4860") -> "Google Public DNS"
        server in setOf("1.1.1.1", "1.0.0.1") || server.startsWith("2606:4700:4700") -> "Cloudflare"
        server in setOf("9.9.9.9", "149.112.112.112") -> "Quad9"
        server in setOf("208.67.222.222", "208.67.220.220") -> "OpenDNS"
        server.startsWith("192.168.") || server.startsWith("10.") || Regex("^172\\.(1[6-9]|2\\d|3[01])\\.").containsMatchIn(server) || server.startsWith("fe80") || server.startsWith("fd") -> S(R.string.rp_dns_local)
        else -> S(R.string.rp_dns_isp)
    }

    private fun netmask(prefix: Int): String {
        val m = if (prefix == 0) 0L else (0xFFFFFFFFL shl (32 - prefix)) and 0xFFFFFFFFL
        return "${m shr 24 and 255}.${m shr 16 and 255}.${m shr 8 and 255}.${m and 255}"
    }

    private fun mbps(bps: Double) = if (bps >= 100e6) "%.0f Mb/s".format(bps / 1e6) else "%.1f Mb/s".format(bps / 1e6)
    private fun duration(ms: Long): String {
        val m = ms / 60_000
        return when { m < 1 -> S(R.string.rp_under_a_minute); m < 60 -> S(R.string.rp_minutes, m.toInt()); else -> S(R.string.rp_hours, (m / 60).toInt(), (m % 60).toInt()) }
    }
    private val timeFmt get() = DateFormat.getTimeInstance(DateFormat.SHORT)

    fun title(scope: ReportScope) = S(if (scope == ReportScope.Wifi) R.string.rp_title_wifi else R.string.rp_title_mobile)

    fun sections(d: ReportData): List<ReportSection> {
        val body = if (d.scope == ReportScope.Wifi) wifiSections(d) else mobileSections(d)
        val glossary = if (ReportPart.Glossary in d.parts) listOf(glossary(d.scope)) else emptyList()
        // Advice is gathered in the summary, not repeated in its section.
        return listOf(summary(body)) + body.map { it.copy(notes = it.notes.filter { n -> !n.startsWith(ADVICE) }) } + glossary
    }

    /** A score from every verdict, and every advice of the report gathered first. */
    private fun summary(body: List<ReportSection>): ReportSection {
        val v = body.flatMap { it.rows }.filter { it.scored }.map { it.verdict }
        val good = v.count { it == V.Good }; val fair = v.count { it == V.Fair }; val poor = v.count { it == V.Poor }
        val judged = good + fair + poor
        val score = if (judged == 0) null else Math.round(100f * (good + 0.5f * fair) / judged)
        val rows = listOfNotNull(
            score?.let { ReportRow(S(R.string.rp_overall), "$it / 100", when { it >= 80 -> V.Good; it >= 55 -> V.Fair; else -> V.Poor }) },
            ReportRow(S(R.string.rp_measures_judged), S(R.string.rp_judged_counts, good, fair, poor)),
        )
        val advice = body.flatMap { it.notes.filter { n -> n.startsWith(ADVICE) } }.map { it.removePrefix(ADVICE) }.distinct()
        return ReportSection(S(R.string.rp_summary), rows, if (advice.isEmpty()) listOf(S(R.string.report_all_good)) else advice)
    }

    /** Notes that are advice (gathered in the summary) start with this mark, taken off when shown. */
    private const val ADVICE = "\u2192 "
    fun shownNote(n: String) = n.removePrefix(ADVICE)

    // ---- Wi-Fi ----

    private fun wifiSections(d: ReportData): List<ReportSection> = buildList {
        val w = d.wifi
        val ap = w?.bssid?.let { b -> d.scan.firstOrNull { it.bssid.equals(b, ignoreCase = true) } }
        if (ReportPart.Link in d.parts) {
            if (w == null) add(ReportSection(S(R.string.report_wifi), emptyList(), listOf(S(R.string.report_no_wifi))))
            else {
                val std = standardLabel(w.standard)
                val crowd = sameChannel(w, d.scan)
                val snr = w.rssi + 95
                add(ReportSection(
                    S(R.string.report_wifi),
                    listOfNotNull(
                        ReportRow(S(R.string.report_network), w.ssid ?: S(R.string.hidden_network)),
                        w.bssid?.let { b -> ReportRow(S(R.string.report_access_point), b.uppercase() + (d.vendor(b)?.let { " · $it" } ?: "")) },
                        ReportRow(S(R.string.report_signal), "${w.rssi} dBm", wifiVerdict(w.rssi)),
                        ReportRow(S(R.string.rp_quality), "${((w.rssi + 100) * 2).coerceIn(0, 100)} %"),
                        ReportRow(S(R.string.rp_snr), "≈ $snr dB", when { snr >= 30 -> V.Good; snr >= 20 -> V.Fair; else -> V.Poor }),
                        ReportRow(S(R.string.report_band), "${w.band.label} GHz"),
                        ReportRow(S(R.string.report_channel), "${channelOf(w.frequency)} · ${w.frequency} MHz"),
                        ap?.takeIf { it.widthMhz > 0 }?.let { ReportRow(S(R.string.rp_width), "${it.widthMhz} MHz") },
                        std?.let { ReportRow(S(R.string.rp_standard), "${it.first} · ${it.second}", if (w.standard >= 6) V.Good else if (w.standard >= 5) V.Fair else V.Poor) },
                        w.linkRx?.let { ReportRow(S(R.string.report_link_rate), "$it / ${w.linkTx ?: "—"} Mb/s", when { it >= 300 -> V.Good; it >= 72 -> V.Fair; else -> V.Poor }) },
                        w.security?.let { ReportRow(S(R.string.report_security), it, if (it.contains("WPA3")) V.Good else if (it.contains("WPA2")) V.Fair else V.Poor) },
                        ReportRow(S(R.string.report_same_channel), crowd.toString(), when { crowd <= 2 -> V.Good; crowd <= 5 -> V.Fair; else -> V.Poor }),
                        w.connectedAtElapsed?.takeIf { d.nowElapsedMs > it }?.let { ReportRow(S(R.string.rp_connected_for), duration(d.nowElapsedMs - it)) },
                    ),
                    listOfNotNull(
                        when (wifiVerdict(w.rssi)) { V.Poor -> ADVICE + S(R.string.report_note_weak_wifi); V.Fair -> ADVICE + S(R.string.report_note_fair_wifi); else -> null },
                        if (crowd > 5) ADVICE + S(R.string.report_note_crowded, crowd) else null,
                        if (w.band == WifiBand.B24 && d.scan.any { it.ssid == w.ssid && it.band != WifiBand.B24 }) ADVICE + S(R.string.rp_note_use_5) else null,
                        if (std != null && w.standard < 5) ADVICE + S(R.string.rp_note_old_standard) else null,
                    ),
                ))
                stats(d.wifiHistory)?.let { st ->
                    val weak = d.wifiHistory.count { it < -75 }
                    add(ReportSection(
                        S(R.string.rp_stability),
                        listOf(
                            ReportRow(S(R.string.rp_samples), st.n.toString()),
                            ReportRow(S(R.string.rp_min_mean_max), "%.0f / %.0f / %.0f dBm".format(st.min, st.mean, st.max)),
                            ReportRow(S(R.string.rp_variation), "± %.1f dB".format(st.sd), when { st.sd <= 3 -> V.Good; st.sd <= 6 -> V.Fair; else -> V.Poor }),
                            ReportRow(S(R.string.rp_time_weak), "${Math.round(100f * weak / st.n)} %", when { weak == 0 -> V.Good; weak * 10 <= st.n -> V.Fair; else -> V.Poor }),
                        ),
                        listOfNotNull(if (st.sd > 6) ADVICE + S(R.string.rp_note_unstable) else null),
                    ))
                }
                add(ReportSection(
                    S(R.string.rp_addressing),
                    listOfNotNull(
                        w.ipv4?.let { ReportRow("IPv4", it + (w.prefix?.let { p -> "/$p" } ?: "")) },
                        w.prefix?.let { ReportRow(S(R.string.rp_netmask), netmask(it)) },
                        w.gateway?.let { g -> ReportRow(S(R.string.report_gateway), g + (d.lan.firstOrNull { it.isGateway }?.let { it.mdnsName ?: it.hostname }?.let { n -> " · $n" } ?: "")) },
                        ReportRow("IPv6", w.ipv6 ?: S(R.string.rp_none), if (w.ipv6 != null) V.Good else V.Fair),
                    ) + w.dns.mapIndexed { i, s -> ReportRow("DNS ${i + 1}", "$s · ${dns(s, w.gateway)}") },
                    listOfNotNull(if (w.ipv6 == null) S(R.string.rp_note_no_ipv6) else null),
                ))
                if (ap != null) {
                    val c = ap.caps
                    val wps = "WPS" in c
                    val pmf = when { "MFPR" in c -> S(R.string.rp_pmf_required); "MFPC" in c -> S(R.string.rp_pmf_capable); else -> S(R.string.rp_none) }
                    add(ReportSection(
                        S(R.string.rp_ap_details),
                        listOfNotNull(
                            ReportRow(S(R.string.rp_maker), d.vendor(ap.bssid) ?: S(R.string.rp_unknown)),
                            ReportRow("WPS", if (wps) S(R.string.rp_on) else S(R.string.rp_off), if (wps) V.Poor else V.Good),
                            ReportRow(S(R.string.rp_pmf), pmf, when { "MFPR" in c -> V.Good; "MFPC" in c -> V.Fair; else -> V.Poor }),
                            ReportRow("TKIP", if ("TKIP" in c) S(R.string.rp_present) else S(R.string.rp_absent), if ("TKIP" in c) V.Poor else V.Good),
                            ReportRow(S(R.string.rp_fast_roaming), if ("FT/" in c) S(R.string.rp_on) else S(R.string.rp_off)),
                            ReportRow(S(R.string.rp_capabilities), c.ifEmpty { "—" }),
                        ),
                        listOfNotNull(
                            if (wps) ADVICE + S(R.string.rp_note_wps) else null,
                            if ("TKIP" in c) ADVICE + S(R.string.rp_note_tkip) else null,
                            if ("MFPR" !in c && "MFPC" !in c) ADVICE + S(R.string.rp_note_pmf) else null,
                        ),
                    ))
                }
                val siblings = d.scan.filter { it.ssid == w.ssid && w.ssid != null && !it.bssid.equals(w.bssid, ignoreCase = true) }.sortedByDescending { it.rssi }
                if (siblings.isNotEmpty()) {
                    val better = siblings.firstOrNull { it.rssi >= w.rssi + 8 }
                    add(ReportSection(
                        S(R.string.rp_mesh, siblings.size),
                        siblings.take(12).map { s -> ReportRow(s.bssid.uppercase(), "${s.rssi} dBm · ${s.band.label} GHz · ch ${s.channel}" + (d.vendor(s.bssid)?.let { " · $it" } ?: ""), wifiVerdict(s.rssi), scored = false) },
                        listOfNotNull(better?.let { ADVICE + S(R.string.rp_note_sticky, it.rssi - w.rssi) }),
                    ))
                }
                if (d.roams.isNotEmpty()) add(ReportSection(
                    S(R.string.rp_roaming, d.roams.size),
                    d.roams.take(10).map { r -> ReportRow(timeFmt.format(Date(r.atMs)), "${r.fromBssid.takeLast(8).uppercase()} → ${r.toBssid.takeLast(8).uppercase()} · ${r.rssiBefore} → ${r.rssiAfter} dBm" + (r.stayedMs?.let { " · " + duration(it) } ?: ""), if (r.rssiAfter > r.rssiBefore) V.Good else V.Fair, scored = false) },
                ))
            }
        }
        if (ReportPart.Channels in d.parts && d.scan.isNotEmpty()) {
            val byBand = d.scan.groupBy { it.band }
            val rows = ArrayList<ReportRow>()
            byBand.entries.sortedBy { it.key.ordinal }.forEach { (b, l) ->
                val per = l.groupingBy { it.channel }.eachCount().entries.sortedBy { it.key }
                rows += ReportRow("${b.label} GHz", per.joinToString("  ") { "ch ${it.key} : ${it.value}" })
            }
            val notes = ArrayList<String>()
            if (w != null && w.band == WifiBand.B24) {
                val cur = channelOf(w.frequency)
                val load = overlapLoad(cur, d.scan) - 1
                val best = best24(d.scan)
                rows += ReportRow(S(R.string.rp_overlap), load.coerceAtLeast(0).toString(), when { load <= 2 -> V.Good; load <= 6 -> V.Fair; else -> V.Poor })
                rows += ReportRow(S(R.string.rp_best_channel, "2.4 GHz"), best.toString())
                if (cur !in listOf(1, 6, 11)) notes += ADVICE + S(R.string.rp_note_off_grid, cur)
                if (best != cur && overlapLoad(best, d.scan) + 2 < load) notes += ADVICE + S(R.string.rp_note_move_channel, best)
            }
            if (byBand.containsKey(WifiBand.B5)) rows += ReportRow(S(R.string.rp_best_channel, "5 GHz"), best5(d.scan).toString())
            if (w != null && w.band == WifiBand.B5 && channelOf(w.frequency) in 52..144) notes += S(R.string.rp_note_dfs)
            add(ReportSection(S(R.string.rp_channels), rows, notes))
        }
        if (ReportPart.Channels in d.parts && d.scan.isNotEmpty()) {
            val open = d.scan.count { it.security.equals("Open", ignoreCase = true) || it.security.isBlank() || it.security == "OPEN" }
            val wps = d.scan.count { "WPS" in it.caps }
            val hidden = d.scan.count { it.ssid.isEmpty() }
            val modern = d.scan.count { it.standard >= 6 }
            add(ReportSection(
                S(R.string.report_neighbours, d.scan.size),
                listOf(
                    ReportRow(S(R.string.rp_counts), S(R.string.rp_neighbour_counts, open, wps, hidden, modern)),
                ) + d.scan.sortedByDescending { it.rssi }.take(40).map { a ->
                    ReportRow(
                        a.ssid.ifEmpty { S(R.string.hidden_network) },
                        "${a.rssi} dBm · ${a.band.label} GHz ch ${a.channel}" + (if (a.widthMhz > 0) " · ${a.widthMhz} MHz" else "") +
                            (standardLabel(a.standard)?.let { " · ${it.first}" } ?: "") + " · ${a.security}" + (if ("WPS" in a.caps) " · WPS" else "") +
                            " · ${a.bssid.uppercase()}" + (d.vendor(a.bssid)?.let { " · $it" } ?: ""),
                        wifiVerdict(a.rssi), scored = false,
                    )
                },
            ))
        }
        if (ReportPart.Speed in d.parts) add(speedSection(d.speed, d.scope))
        if (ReportPart.Speed in d.parts) {
            if (d.lan.isEmpty()) add(ReportSection(S(R.string.rp_lan), emptyList(), listOf(S(R.string.rp_no_lan))))
            else add(ReportSection(
                S(R.string.rp_lan_n, d.lan.size),
                d.lan.sortedBy { it.lastOctet }.take(40).map { l ->
                    ReportRow(l.ip, listOfNotNull(l.name.takeIf { it != l.ip }, if (l.isGateway) S(R.string.report_gateway) else null, if (l.isSelf) S(R.string.rp_this_phone) else null, l.ms?.let { "%.0f ms".format(it) }, l.openPorts.takeIf { it.isNotEmpty() }?.sorted()?.joinToString(",", prefix = "ports ")).joinToString(" · "))
                },
            ))
        }
        if (ReportPart.Audit in d.parts) {
            val a = d.audit
            if (a == null) add(ReportSection(S(R.string.report_audit), emptyList(), listOf(S(R.string.report_no_audit))))
            else {
                val score = NetworkAudit.score(a)
                add(ReportSection(
                    S(R.string.report_audit) + (d.auditSsid?.let { " · $it" } ?: ""),
                    listOf(ReportRow(S(R.string.report_score), "$score / 100", when { score >= 80 -> V.Good; score >= 50 -> V.Fair; else -> V.Poor })) +
                        a.sortedBy { it.level.ordinal }.map { ReportRow(it.title, it.detail, when (it.level) { CheckLevel.Good -> V.Good; CheckLevel.Warn -> V.Fair; CheckLevel.Bad -> V.Poor; CheckLevel.Info -> V.None }) },
                    a.filter { it.level == CheckLevel.Bad }.map { ADVICE + it.title + " : " + it.detail },
                ))
            }
        }
    }

    private fun speedSection(sp: SpeedResult?, scope: ReportScope): ReportSection {
        if (sp == null) return ReportSection(S(R.string.rp_speed), emptyList(), listOf(S(R.string.rp_no_speed)))
        val bloat = listOfNotNull(sp.loadedDownMs, sp.loadedUpMs).maxOrNull()?.let { l -> sp.latencyMs?.let { l - it } }
        return ReportSection(
            S(R.string.rp_speed),
            listOfNotNull(
                sp.downBps?.let { ReportRow(S(R.string.rp_download), mbps(it), when { it >= 50e6 -> V.Good; it >= 10e6 -> V.Fair; else -> V.Poor }) },
                sp.upBps?.let { ReportRow(S(R.string.rp_upload), mbps(it), when { it >= 20e6 -> V.Good; it >= 3e6 -> V.Fair; else -> V.Poor }) },
                sp.latencyMs?.let { ReportRow(S(R.string.rp_latency), "%.0f ms".format(it), when { it <= 30 -> V.Good; it <= 80 -> V.Fair; else -> V.Poor }) },
                sp.jitterMs?.let { ReportRow(S(R.string.rp_jitter), "%.1f ms".format(it), when { it <= 10 -> V.Good; it <= 30 -> V.Fair; else -> V.Poor }) },
                bloat?.let { ReportRow(S(R.string.rp_bufferbloat), "+%.0f ms".format(it), when { it <= 30 -> V.Good; it <= 100 -> V.Fair; else -> V.Poor }) },
                sp.lossRatio?.let { ReportRow(S(R.string.rp_loss), "%.1f %%".format(it * 100), when { it == 0.0 -> V.Good; it < 0.02 -> V.Fair; else -> V.Poor }) },
                sp.isp?.let { ReportRow(S(R.string.rp_isp), it) },
                sp.server?.let { ReportRow(S(R.string.rp_server), it) },
                ReportRow(S(R.string.rp_measured_at), DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(sp.atMs))),
            ),
            listOfNotNull(if (bloat != null && bloat > 100) ADVICE + S(if (scope == ReportScope.Wifi) R.string.rp_note_bufferbloat else R.string.rp_note_bufferbloat_mobile) else null),
        )
    }

    // ---- mobile ----

    private fun mobileSections(d: ReportData): List<ReportSection> = buildList {
        val c = d.cell
        val s = c?.serving
        if (ReportPart.Cell in d.parts) {
            if (d.sims.isNotEmpty() || c != null) add(ReportSection(
                S(R.string.rp_sims),
                d.sims.map { m ->
                    ReportRow(
                        S(R.string.rp_sim_n, m.slot + 1) + (if (m.embedded) " (eSIM)" else ""),
                        listOfNotNull(m.operator, m.tech, "${m.bars}/4", m.roles.joinToString(", ").takeIf { it.isNotEmpty() }, if (m.isDefaultData && m.roles.isEmpty()) S(R.string.rp_default_data) else null).joinToString(" · "),
                    )
                } + listOfNotNull(
                    c?.let { ReportRow(S(R.string.rp_roaming_state), if (it.roaming) S(R.string.rp_yes) else S(R.string.rp_no), if (it.roaming) V.Fair else V.Good) },
                    c?.let { ReportRow(S(R.string.rp_voice_data), if (it.voiceAndData) S(R.string.rp_yes) else S(R.string.rp_no)) },
                ),
            ))
            if (c == null || s == null) add(ReportSection(S(R.string.report_mobile), emptyList(), listOf(S(R.string.report_no_cell))))
            else {
                val bw = c.servingBandwidthsKhz
                val ta = s.timingAdvance?.takeIf { it in 0..1282 && s.tech == RadioTech.LTE }
                add(ReportSection(
                    S(R.string.rp_serving_cell),
                    listOfNotNull(
                        ReportRow(S(R.string.report_operator), c.operator ?: "—"),
                        ReportRow(S(R.string.report_technology), c.techLong.ifEmpty { c.techLabel }),
                        if (s.mcc != null && s.mnc != null) ReportRow("MCC / MNC", "${s.mcc} / ${s.mnc}") else null,
                        s.tac?.let { ReportRow(if (s.tech == RadioTech.GSM || s.tech == RadioTech.WCDMA) "LAC" else "TAC", it.toString()) },
                        s.cellId?.let { ReportRow(S(R.string.report_cell_id), "$it (0x${it.toString(16).uppercase()})") },
                        s.nodeId?.let { ReportRow(if (s.tech == RadioTech.NR) "gNB" else "eNB", it.toString() + (s.sector?.let { sec -> " · " + S(R.string.rp_sector, sec) } ?: "")) },
                        s.pci?.let { ReportRow("PCI", it.toString()) },
                        s.band?.let { ReportRow(S(R.string.report_band), it) },
                        s.arfcn?.let { ReportRow(s.arfcnLabel ?: "ARFCN", it.toString()) },
                        s.downlinkMhz?.let { ReportRow(S(R.string.rp_downlink), "%.1f MHz".format(it)) },
                        (s.bandwidthKhz ?: bw.firstOrNull())?.let { ReportRow(S(R.string.rp_width), "${it / 1000} MHz") },
                        if (bw.size > 1) ReportRow(S(R.string.rp_ca), S(R.string.rp_ca_value, bw.size, bw.sum() / 1000), V.Good) else null,
                        ta?.let { ReportRow(S(R.string.rp_timing_advance), S(R.string.rp_ta_value, it, Math.round(it * 78.12).toInt())) },
                        ReportRow(S(R.string.rp_registered), if (s.registered) S(R.string.rp_yes) else S(R.string.rp_no)),
                    ),
                    listOfNotNull(s.band?.let { b -> lowBand(b)?.let { S(it) } }),
                ))
                add(ReportSection(
                    S(R.string.rp_signal_quality),
                    listOfNotNull(
                        s.rsrp?.let { ReportRow("RSRP", "$it dBm", rsrpVerdict(it)) },
                        s.rsrq?.let { ReportRow("RSRQ", "$it dB", rsrqVerdict(it)) },
                        s.sinr?.let { ReportRow("SINR", "$it dB", sinrVerdict(it)) },
                        s.rssi?.let { ReportRow("RSSI", "$it dBm" + if (s.rssiEstimated) " (" + S(R.string.rp_estimated) + ")" else "") },
                        s.cqi?.takeIf { it in 0..15 }?.let { ReportRow("CQI", "$it / 15", cqiVerdict(it)) },
                        ReportRow(S(R.string.rp_bars), "${c.signalLevel} / 4", when { c.signalLevel >= 3 -> V.Good; c.signalLevel >= 2 -> V.Fair; else -> V.Poor }),
                        ReportRow(S(R.string.rp_expected), expected(s)),
                    ),
                    listOfNotNull(
                        s.rsrp?.takeIf { rsrpVerdict(it) == V.Poor }?.let { ADVICE + S(R.string.rp_note_weak_cell) },
                        if ((s.rsrp ?: -200) >= -100 && (s.sinr ?: 99) < 3) ADVICE + S(R.string.rp_note_interference) else null,
                        if ((s.rsrq ?: 0) < -15) ADVICE + S(R.string.rp_note_loaded) else null,
                    ),
                ))
                stats(d.cellHistory)?.let { st ->
                    add(ReportSection(
                        S(R.string.rp_stability),
                        listOf(
                            ReportRow(S(R.string.rp_samples), st.n.toString()),
                            ReportRow(S(R.string.rp_min_mean_max), "%.0f / %.0f / %.0f dBm".format(st.min, st.mean, st.max)),
                            ReportRow(S(R.string.rp_variation), "± %.1f dB".format(st.sd), when { st.sd <= 3 -> V.Good; st.sd <= 6 -> V.Fair; else -> V.Poor }),
                        ),
                        listOfNotNull(if (st.sd > 6) ADVICE + S(R.string.rp_note_unstable_cell) else null),
                    ))
                }
            }
        }
        if (ReportPart.CellNeighbours in d.parts && c != null) {
            val nb = c.neighbors.sortedByDescending { it.level ?: -200 }
            val strongest = nb.firstOrNull()?.level
            val margin = if (strongest != null && s?.level != null) strongest - s.level!! else null
            add(ReportSection(
                S(R.string.rp_neighbours_n, nb.size),
                listOfNotNull(margin?.let { ReportRow(S(R.string.rp_margin), "%+d dB".format(it), when { it <= -6 -> V.Good; it <= 3 -> V.Fair; else -> V.Poor }) }) +
                    nb.take(30).map { n ->
                        ReportRow(
                            "${n.tech.short}${n.band?.let { " $it" } ?: ""}" + (n.pci?.let { " · PCI $it" } ?: ""),
                            listOfNotNull(n.level?.let { "$it dBm" }, n.rsrq?.let { "RSRQ $it dB" }, n.arfcn?.let { "${n.arfcnLabel ?: "ARFCN"} $it" }).joinToString(" · "),
                            n.level?.let { if (n.rsrp != null) rsrpVerdict(it) else V.None } ?: V.None, scored = false,
                        )
                    },
                listOfNotNull(
                    if (nb.isEmpty()) S(R.string.rp_no_neighbours) else null,
                    if (margin != null && margin > 3) ADVICE + S(R.string.rp_note_pingpong, margin) else null,
                ),
            ))
        }
        if (ReportPart.Speed in d.parts) add(speedSection(d.speed, d.scope))
    }

    private fun lowBand(b: String): Int? {
        val n = Regex("\\d+").find(b)?.value?.toIntOrNull() ?: return null
        return when {
            b.startsWith("n") && (n == 78 || n == 77) -> R.string.rp_band_c
            n in setOf(20, 28, 8, 5, 12, 13, 14, 71) -> R.string.rp_band_low
            n in setOf(7, 38, 40, 41) -> R.string.rp_band_high
            else -> null
        }
    }

    /** What the signal allows, in words. */
    private fun expected(s: CellMeasure): String {
        val r = s.rsrp ?: s.level ?: return "—"
        val q = s.sinr ?: 10
        return S(when {
            r >= -90 && q >= 13 -> R.string.rp_exp_excellent
            r >= -100 && q >= 5 -> R.string.rp_exp_good
            r >= -110 && q >= 0 -> R.string.rp_exp_fair
            else -> R.string.rp_exp_poor
        })
    }

    private fun glossary(scope: ReportScope): ReportSection = ReportSection(
        S(R.string.rp_glossary),
        if (scope == ReportScope.Wifi) listOf(
            ReportRow("RSSI", S(R.string.rp_g_rssi)), ReportRow(S(R.string.rp_snr), S(R.string.rp_g_snr)), ReportRow(S(R.string.report_channel), S(R.string.rp_g_channel)),
            ReportRow(S(R.string.rp_width), S(R.string.rp_g_width)), ReportRow("WPA2 / WPA3", S(R.string.rp_g_wpa)), ReportRow("WPS", S(R.string.rp_g_wps)),
            ReportRow(S(R.string.rp_pmf), S(R.string.rp_g_pmf)), ReportRow(S(R.string.rp_bufferbloat), S(R.string.rp_g_bufferbloat)), ReportRow("DNS", S(R.string.rp_g_dns)),
        ) else listOf(
            ReportRow("RSRP", S(R.string.rp_g_rsrp)), ReportRow("RSRQ", S(R.string.rp_g_rsrq)), ReportRow("SINR", S(R.string.rp_g_sinr)), ReportRow("CQI", S(R.string.rp_g_cqi)),
            ReportRow("PCI", S(R.string.rp_g_pci)), ReportRow("eNB / gNB", S(R.string.rp_g_enb)), ReportRow(S(R.string.rp_ca), S(R.string.rp_g_ca)),
            ReportRow(S(R.string.rp_timing_advance), S(R.string.rp_g_ta)), ReportRow("TAC", S(R.string.rp_g_tac)),
        ),
    )

    const val PAGE_W = 595
    const val PAGE_H = 842

    /** The A4 PDF (595 × 842 points), pages added as the sections need. */
    fun pdf(d: ReportData): ByteArray {
        val doc = PdfDocument()
        var page: PdfDocument.Page? = null
        draw(d, { n -> page?.let { doc.finishPage(it) }; page = doc.startPage(PdfDocument.PageInfo.Builder(PAGE_W, PAGE_H, n).create()); page!!.canvas }) {
            page?.let { doc.finishPage(it) }
        }
        return ByteArrayOutputStream().also { doc.writeTo(it); doc.close() }.toByteArray()
    }

    /** Draws the report on pages of [PAGE_W] × [PAGE_H] given by [newPage] (numbered from 1); [done] after the last. */
    fun draw(d: ReportData, newPage: (Int) -> Canvas, done: () -> Unit) {
        val w = PAGE_W
        val h = PAGE_H
        val margin = 40f
        val title = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 22f; typeface = Typeface.DEFAULT_BOLD; color = Color.rgb(0x1B, 0x1B, 0x1F) }
        val head = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 14f; typeface = Typeface.DEFAULT_BOLD; color = Color.rgb(0x00, 0x67, 0x7A) }
        val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 10f; color = Color.rgb(0x1B, 0x1B, 0x1F) }
        val dim = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 9f; color = Color.rgb(0x5F, 0x63, 0x68) }
        val line = Paint().apply { color = Color.rgb(0xDA, 0xDC, 0xE0); strokeWidth = 0.6f }
        val dot = Paint(Paint.ANTI_ALIAS_FLAG)
        var pageNo = 0
        var canvas: Canvas? = null
        var y = 0f
        fun newPage() {
            pageNo++
            canvas = newPage(pageNo)
            y = margin
            canvas!!.drawText("All Network Tools · ${d.appVersion}", margin, h - 20f, dim)
            canvas!!.drawText("$pageNo", w - margin, h - 20f, dim.apply { textAlign = Paint.Align.RIGHT })
            dim.textAlign = Paint.Align.LEFT
        }
        fun need(px: Float) { if (y + px > h - 50f) newPage() }
        /** [s] cut to lines that fit [width]. */
        fun wrap(s: String, p: Paint, width: Float): List<String> {
            val out = ArrayList<String>()
            for (para in s.split('\n')) {
                var cur = ""
                for (word in para.split(' ')) {
                    val t = if (cur.isEmpty()) word else "$cur $word"
                    if (p.measureText(t) <= width || cur.isEmpty()) cur = t else { out += cur; cur = word }
                }
                out += cur
            }
            return out
        }
        newPage()
        canvas!!.drawText(title(d.scope), margin, y + 18f, title)
        y += 30f
        canvas!!.drawText(DateFormat.getDateTimeInstance(DateFormat.LONG, DateFormat.SHORT).format(Date(d.createdMs)) + " · " + d.device, margin, y + 10f, dim)
        y += 26f
        val labelW = 170f
        val valueX = margin + labelW + 18f
        for (s in sections(d)) {
            // A title is not left alone at the foot of a page: it keeps its first rows with it.
            need(40f + 18f * minOf(s.rows.size, 4))
            canvas!!.drawText(s.title, margin, y + 14f, head)
            y += 22f
            canvas!!.drawLine(margin, y, w - margin, y, line)
            y += 6f
            for (r in s.rows) {
                val vLines = wrap(r.value, text, w - margin - valueX)
                val lLines = wrap(r.label, text, labelW)
                val rowH = 14f * maxOf(vLines.size, lLines.size) + 4f
                need(rowH)
                if (r.verdict != ReportVerdict.None) {
                    dot.color = when (r.verdict) { ReportVerdict.Good -> Color.rgb(0x1E, 0x8E, 0x3E); ReportVerdict.Fair -> Color.rgb(0xF2, 0x99, 0x00); else -> Color.rgb(0xD9, 0x30, 0x25) }
                    canvas!!.drawCircle(margin + labelW + 8f, y + 7f, 3.5f, dot)
                }
                lLines.forEachIndexed { k, t -> canvas!!.drawText(t, margin, y + 10f + 14f * k, dim) }
                vLines.forEachIndexed { k, t -> canvas!!.drawText(t, valueX, y + 10f + 14f * k, text) }
                y += rowH
            }
            for (n in s.notes.map(::shownNote)) {
                val nl = wrap(n, text, w - 2 * margin - 12f)
                need(14f * nl.size + 6f)
                y += 4f
                nl.forEachIndexed { k, t -> canvas!!.drawText((if (k == 0) "• " else "  ") + t, margin, y + 10f + 14f * k, text) }
                y += 14f * nl.size
            }
            y += 14f
        }
        need(30f)
        wrap(S(R.string.report_footer), dim, w - 2 * margin).forEach { canvas!!.drawText(it, margin, y + 10f, dim); y += 12f }
        done()
    }
}
