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

/** How a measure stands: drawn as a coloured dot in the report. */
enum class ReportVerdict { Good, Fair, Poor, None }

data class ReportRow(val label: String, val value: String, val verdict: ReportVerdict = ReportVerdict.None)

data class ReportSection(val title: String, val rows: List<ReportRow>, val notes: List<String> = emptyList())

/** What the report is made from: a snapshot taken when it is generated. */
data class ReportData(
    val createdMs: Long,
    val device: String,
    val appVersion: String,
    val wifi: WifiConnection?,
    val scan: List<WifiAp>,
    val cell: CellState?,
    val audit: List<SecCheck>?,
    val auditSsid: String?,
    val includeWifi: Boolean = true,
    val includeNeighbours: Boolean = true,
    val includeCell: Boolean = true,
    val includeAudit: Boolean = true,
)

/**
 * A diagnostic report to hand to an installer, an operator or a landlord: the Wi-Fi link, the networks around and
 * their channels, the mobile cell, and the security audit, each judged in plain words. Built as sections (tested on
 * their own), then drawn to an A4 PDF.
 */
object DiagnosticReport {
    fun wifiVerdict(rssi: Int) = when { rssi >= -60 -> ReportVerdict.Good; rssi >= -72 -> ReportVerdict.Fair; else -> ReportVerdict.Poor }
    fun rsrpVerdict(rsrp: Int) = when { rsrp >= -95 -> ReportVerdict.Good; rsrp >= -108 -> ReportVerdict.Fair; else -> ReportVerdict.Poor }

    /** Networks sharing the connection's channel (other access points heard on it). */
    fun sameChannel(conn: WifiConnection, scan: List<WifiAp>): Int =
        scan.count { it.frequency == conn.frequency && !it.bssid.equals(conn.bssid, ignoreCase = true) }

    fun sections(d: ReportData): List<ReportSection> = buildList {
        val w = d.wifi
        if (d.includeWifi) {
            if (w == null) add(ReportSection(S(R.string.report_wifi), emptyList(), listOf(S(R.string.report_no_wifi))))
            else {
                val crowd = sameChannel(w, d.scan)
                add(
                    ReportSection(
                        S(R.string.report_wifi),
                        listOfNotNull(
                            ReportRow(S(R.string.report_network), w.ssid ?: S(R.string.hidden_network)),
                            w.bssid?.let { ReportRow(S(R.string.report_access_point), it.uppercase()) },
                            ReportRow(S(R.string.report_signal), "${w.rssi} dBm", wifiVerdict(w.rssi)),
                            ReportRow(S(R.string.report_channel), "${channelOf(w.frequency)} · ${w.frequency} MHz"),
                            ReportRow(S(R.string.report_same_channel), crowd.toString(), when { crowd <= 2 -> ReportVerdict.Good; crowd <= 5 -> ReportVerdict.Fair; else -> ReportVerdict.Poor }),
                            w.linkRx?.let { ReportRow(S(R.string.report_link_rate), "$it / ${w.linkTx ?: "—"} Mb/s") },
                            w.security?.let { ReportRow(S(R.string.report_security), it, if (it.contains("WPA3") || it.contains("WPA2")) ReportVerdict.Good else ReportVerdict.Poor) },
                            w.ipv4?.let { ReportRow("IPv4", it + (w.prefix?.let { p -> "/$p" } ?: "")) },
                            w.gateway?.let { ReportRow(S(R.string.report_gateway), it) },
                            ReportRow("DNS", w.dns.joinToString(", ").ifEmpty { "—" }),
                        ),
                        listOfNotNull(
                            when (wifiVerdict(w.rssi)) {
                                ReportVerdict.Poor -> S(R.string.report_note_weak_wifi)
                                ReportVerdict.Fair -> S(R.string.report_note_fair_wifi)
                                else -> null
                            },
                            if (crowd > 5) S(R.string.report_note_crowded, crowd) else null,
                        ),
                    ),
                )
            }
        }
        if (d.includeNeighbours && d.scan.isNotEmpty()) {
            val byBand = d.scan.groupBy { it.band }
            val rows = d.scan.sortedByDescending { it.rssi }.take(15).map { ap ->
                ReportRow(ap.ssid.ifEmpty { S(R.string.hidden_network) }, "${ap.rssi} dBm · ch ${ap.channel} · ${ap.security}", wifiVerdict(ap.rssi))
            }
            val busiest = d.scan.groupingBy { it.channel }.eachCount().maxByOrNull { it.value }
            add(
                ReportSection(
                    S(R.string.report_neighbours, d.scan.size),
                    rows,
                    listOfNotNull(
                        byBand.entries.sortedBy { it.key.ordinal }.joinToString(" · ") { (b, l) -> "${b.label} GHz : ${l.size}" },
                        busiest?.let { S(R.string.report_busiest, it.key, it.value) },
                    ),
                ),
            )
        }
        val c = d.cell
        if (d.includeCell) {
            val s = c?.serving
            if (c == null || s == null) add(ReportSection(S(R.string.report_mobile), emptyList(), listOf(S(R.string.report_no_cell))))
            else add(
                ReportSection(
                    S(R.string.report_mobile),
                    listOfNotNull(
                        ReportRow(S(R.string.report_operator), c.operator ?: "—"),
                        ReportRow(S(R.string.report_technology), c.techLong.ifEmpty { c.techLabel }),
                        s.band?.let { ReportRow(S(R.string.report_band), it) },
                        s.rsrp?.let { ReportRow("RSRP", "$it dBm", rsrpVerdict(it)) },
                        s.rsrq?.let { ReportRow("RSRQ", "$it dB", when { it >= -10 -> ReportVerdict.Good; it >= -15 -> ReportVerdict.Fair; else -> ReportVerdict.Poor }) },
                        s.sinr?.let { ReportRow("SINR", "$it dB", when { it >= 13 -> ReportVerdict.Good; it >= 3 -> ReportVerdict.Fair; else -> ReportVerdict.Poor }) },
                        s.pci?.let { ReportRow("PCI", it.toString()) },
                        s.cellId?.let { ReportRow(S(R.string.report_cell_id), it.toString()) },
                        ReportRow(S(R.string.report_neighbour_cells), c.neighbors.size.toString()),
                    ),
                    listOfNotNull(s.rsrp?.takeIf { rsrpVerdict(it) == ReportVerdict.Poor }?.let { S(R.string.report_note_weak_cell) }),
                ),
            )
        }
        if (d.includeAudit) {
            val a = d.audit
            if (a == null) add(ReportSection(S(R.string.report_audit), emptyList(), listOf(S(R.string.report_no_audit))))
            else {
                val score = NetworkAudit.score(a)
                add(
                    ReportSection(
                        S(R.string.report_audit) + (d.auditSsid?.let { " · $it" } ?: ""),
                        listOf(ReportRow(S(R.string.report_score), "$score / 100", when { score >= 80 -> ReportVerdict.Good; score >= 50 -> ReportVerdict.Fair; else -> ReportVerdict.Poor })) +
                            a.sortedBy { it.level.ordinal }.map { ReportRow(it.title, it.detail, when (it.level) { CheckLevel.Good -> ReportVerdict.Good; CheckLevel.Warn -> ReportVerdict.Fair; CheckLevel.Bad -> ReportVerdict.Poor; CheckLevel.Info -> ReportVerdict.None }) },
                    ),
                )
            }
        }
    }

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
        canvas!!.drawText(S(R.string.report_title), margin, y + 18f, title)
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
            for (n in s.notes) {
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
