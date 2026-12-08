package com.allnetworktools.data

import android.graphics.Color
import android.graphics.Paint
import android.graphics.pdf.PdfDocument
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import com.allnetworktools.R
import com.allnetworktools.data.net.Applicability
import com.allnetworktools.data.net.CveVerdict
import com.allnetworktools.data.net.DeviceReport
import com.allnetworktools.data.net.ProductVulns
import com.allnetworktools.util.P
import com.allnetworktools.util.S
import java.io.ByteArrayOutputStream
import java.text.DateFormat
import java.util.Date

/** One block of a report: titles, a line of details, a paragraph, or a point with its level and what to do. */
sealed interface ReportBlock {
    data class Title(val text: String) : ReportBlock
    data class Section(val text: String) : ReportBlock
    data class Sub(val text: String) : ReportBlock
    data class Meta(val text: String) : ReportBlock
    data class Text(val text: String) : ReportBlock
    data class Item(val level: CheckLevel, val title: String, val detail: String, val fix: String?) : ReportBlock
}

/** The audits as printable reports, made only when the user exports one. */
object AuditReport {
    private fun stamp(now: Long) = DateFormat.getDateTimeInstance(DateFormat.LONG, DateFormat.SHORT).format(Date(now))

    fun wifi(groups: List<AuditGroup>, ssid: String?, events: List<MitmEvent>, now: Long = System.currentTimeMillis()): List<ReportBlock> = buildList {
        add(ReportBlock.Title(S(R.string.wa_title)))
        add(ReportBlock.Meta(listOfNotNull(ssid, stamp(now), "All Radio Tools").joinToString(" · ")))
        val all = groups.flatMap { it.checks }
        add(ReportBlock.Text(S(R.string.pdf_score, WifiAudit.score(groups))))
        groups.forEach { g ->
            add(
                ReportBlock.Section(
                    when (g.kind) {
                        AuditGroup.Kind.Encryption -> S(R.string.wa_group_encryption)
                        AuditGroup.Kind.Rogue -> S(R.string.fake_access_points)
                        AuditGroup.Kind.Mitm -> S(R.string.man_in_the_middle)
                        AuditGroup.Kind.Router -> S(R.string.wa_group_router)
                    },
                ),
            )
            g.checks.sortedBy { it.level.ordinal }.forEach { add(ReportBlock.Item(it.level, it.title, it.detail, it.fix)) }
        }
        if (events.isNotEmpty()) {
            add(ReportBlock.Section(S(R.string.changes_during_monitoring)))
            events.forEach { add(ReportBlock.Item(it.level, it.text, stamp(it.timeMs), null)) }
        }
        if (all.isEmpty()) add(ReportBlock.Text("—"))
    }

    fun nearby(networks: List<NearbyNetwork>, summary: NearbySummary, now: Long = System.currentTimeMillis()): List<ReportBlock> = buildList {
        add(ReportBlock.Title(S(R.string.na_title)))
        add(ReportBlock.Meta(listOf(stamp(now), "All Radio Tools").joinToString(" · ")))
        val risky = networks.count { it.worst == CheckLevel.Bad }
        add(ReportBlock.Text(listOf(P(R.plurals.p_na_networks, networks.size, networks.size), P(R.plurals.p_na_at_risk, risky, risky)).joinToString(" · ")))
        add(ReportBlock.Section(S(R.string.na_summary_title)))
        listOf(
            NearbyTag.Open to R.string.na_sum_open, NearbyTag.Weak to R.string.na_sum_weak, NearbyTag.Wps to R.string.na_sum_wps,
            NearbyTag.NoPmf to R.string.na_sum_nopmf, NearbyTag.Default to R.string.na_sum_default, NearbyTag.Flaws to R.string.na_sum_flaws,
            NearbyTag.Old to R.string.na_sum_old, NearbyTag.Iot to R.string.na_sum_iot, NearbyTag.Phone to R.string.na_sum_phones,
            NearbyTag.Personal to R.string.na_sum_personal, NearbyTag.Hidden to R.string.na_sum_hidden, NearbyTag.Public to R.string.na_sum_public,
        ).filter { summary.count(it.first) > 0 }.forEach { (t, label) ->
            add(ReportBlock.Text("${summary.percent(t)} % (${summary.count(t)}) · ${S(label)}"))
        }
        networks.sortedWith(compareBy<NearbyNetwork> { it.score }.thenByDescending { it.rssi }).forEach { n ->
            add(ReportBlock.Section("${n.ssid ?: S(R.string.hidden_network)} — ${n.score} / 100"))
            add(
                ReportBlock.Meta(
                    listOfNotNull(
                        NearbyAudit.label(n), "${n.rssi} dBm",
                        listOfNotNull(n.wps?.manufacturer, n.wps?.model).joinToString(" ").takeIf { it.isNotBlank() },
                        n.aps.joinToString(", ") { it.bssid.uppercase() },
                    ).joinToString(" · "),
                ),
            )
            n.checks.sortedBy { it.level.ordinal }.forEach { add(ReportBlock.Item(it.level, it.title, it.detail, it.fix)) }
        }
        add(ReportBlock.Section(S(R.string.pdf_about)))
        add(ReportBlock.Text(S(R.string.na_note)))
    }

    fun cell(groups: List<CellAuditGroup>, label: String?, now: Long = System.currentTimeMillis()): List<ReportBlock> = buildList {
        add(ReportBlock.Title(S(R.string.ca_title)))
        add(ReportBlock.Meta(listOfNotNull(label, stamp(now), "All Radio Tools").joinToString(" · ")))
        add(ReportBlock.Text(S(R.string.pdf_score, CellAudit.score(groups))))
        groups.forEach { g ->
            add(ReportBlock.Section(CellAudit.title(g.kind)))
            g.checks.sortedBy { it.level.ordinal }.forEach { add(ReportBlock.Item(it.level, it.title, it.detail, it.fix)) }
        }
        if (groups.isEmpty()) add(ReportBlock.Text("—"))
    }

    fun devices(reports: List<DeviceReport>, vulns: Map<String, ProductVulns>, subnet: String, now: Long = System.currentTimeMillis()): List<ReportBlock> = buildList {
        add(ReportBlock.Title(S(R.string.da_title)))
        add(ReportBlock.Meta(listOf(subnet, stamp(now), "All Radio Tools").joinToString(" · ")))
        val counted = reports.flatMap { it.counted(vulns) }
        val confirmed = counted.count { it.second.verdict == CveVerdict.Confirmed }
        val ports = reports.sumOf { it.openPorts.size }
        add(
            ReportBlock.Text(
                listOf(
                    P(R.plurals.p_n_devices, reports.size, reports.size), P(R.plurals.p_da_open_ports, ports, ports),
                    P(R.plurals.p_da_confirmed, confirmed, confirmed), P(R.plurals.p_da_to_check, counted.size - confirmed, counted.size - confirmed),
                ).joinToString(" · "),
            ),
        )
        reports.sortedWith(compareBy<DeviceReport>({ it.risk(vulns).ordinal }, { it.device.order })).forEach { r ->
            add(ReportBlock.Section("${r.name} — ${r.ip}"))
            add(ReportBlock.Meta(listOfNotNull(r.device.kind.second, r.maker, r.model, r.system, r.risk(vulns).label).distinct().joinToString(" · ")))
            r.findings.forEach { add(ReportBlock.Item(it.level, it.title, it.detail, it.fix)) }
            if (r.openPorts.isNotEmpty()) {
                add(ReportBlock.Text(S(R.string.pdf_open_ports, r.openPorts.joinToString(", ") { s -> "${s.port} ${s.products.joinToString("/") { it.display }.ifEmpty { s.service }}" })))
            }
            val f = r.facts
            r.products.filter { it.lookable }.forEach { p ->
                val v = vulns[p.key] ?: return@forEach
                val list = Applicability.counted(v, f)
                if (list.isEmpty()) return@forEach
                add(ReportBlock.Sub(p.display))
                Applicability.fixedIn(list.map { it.first })?.let { fixed ->
                    add(ReportBlock.Text(S(if (fixed.startsWith("> ")) R.string.da_fix_update_after else R.string.da_fix_update, p.label, fixed.removePrefix("> "))))
                }
                list.forEach { (cve, a) ->
                    val level = when {
                        a.verdict == CveVerdict.Confirmed -> CheckLevel.Bad
                        else -> CheckLevel.Warn
                    }
                    val head = listOfNotNull(cve.id, cve.score?.let { "%.1f".format(java.util.Locale.ROOT, it) }, if (a.verdict == CveVerdict.Confirmed) S(R.string.da_v_confirmed) else S(R.string.da_v_to_check), if (cve.kev) S(R.string.da_kev) else null).joinToString(" · ")
                    add(ReportBlock.Item(level, head, cve.summary.take(400), null))
                }
            }
        }
        add(ReportBlock.Section(S(R.string.pdf_about)))
        add(ReportBlock.Text(S(R.string.da_verify_note)))
        add(ReportBlock.Text(S(R.string.da_note)))
    }

    fun bluetooth(reports: List<BleAuditReport>, vulns: Map<String, ProductVulns>, now: Long = System.currentTimeMillis()): List<ReportBlock> = buildList {
        add(ReportBlock.Title(S(R.string.bta_title)))
        add(ReportBlock.Meta(listOf(stamp(now), "All Radio Tools").joinToString(" · ")))
        val risky = reports.count { it.worst == CheckLevel.Bad }
        add(ReportBlock.Text(listOf(P(R.plurals.p_bta_audited, reports.size, reports.size), P(R.plurals.p_da_risky_devices, risky, risky)).joinToString(" · ")))
        reports.sortedBy { it.worst.ordinal }.forEach { r ->
            add(ReportBlock.Section("${r.info.name ?: r.title} — ${r.address}"))
            add(ReportBlock.Meta(listOfNotNull(r.info.manufacturer ?: r.ouiVendor, r.info.model, r.info.firmware, if (r.connected) r.worst.label else S(R.string.bta_unreachable)).distinct().joinToString(" · ")))
            r.findings.forEach { add(ReportBlock.Item(it.level, it.title, it.detail, it.fix)) }
            r.products.filter { it.lookable }.forEach { p ->
                val v = vulns[p.key] ?: return@forEach
                val list = Applicability.counted(v, com.allnetworktools.data.net.DeviceFacts())
                if (list.isEmpty()) return@forEach
                add(ReportBlock.Sub(p.display))
                list.take(20).forEach { (cve, _) ->
                    val head = listOfNotNull(cve.id, cve.score?.let { "%.1f".format(java.util.Locale.ROOT, it) }, S(R.string.da_v_to_check), if (cve.kev) S(R.string.da_kev) else null).joinToString(" · ")
                    add(ReportBlock.Item(CheckLevel.Warn, head, cve.summary.take(400), null))
                }
            }
        }
        add(ReportBlock.Section(S(R.string.pdf_about)))
        add(ReportBlock.Text(S(R.string.bta_note)))
    }

    /**
     * A5 pages (148 × 210 mm), 28 pt margins: a PDF cannot reflow, so the page is narrow enough to read on a phone screen
     * fitted to its width without zooming, and still a normal page on a computer or printed. Each block is laid out with
     * Android's own text layout (wrapping, right-to-left, CJK).
     */
    fun pdf(blocks: List<ReportBlock>): ByteArray {
        val doc = PdfDocument()
        var page: PdfDocument.Page? = null
        render(
            blocks,
            start = { n -> doc.startPage(PdfDocument.PageInfo.Builder(PAGE_W, PAGE_H, n).create()).also { page = it }.canvas },
            finish = { page?.let { doc.finishPage(it) }; page = null },
        )
        return ByteArrayOutputStream().also { doc.writeTo(it); doc.close() }.toByteArray()
    }

    const val PAGE_W = 420
    const val PAGE_H = 595

    /** The pages as images, [scale] pixels per point: to look at a report without a PDF reader (tests). */
    fun pages(blocks: List<ReportBlock>, scale: Float = 2f): List<android.graphics.Bitmap> {
        val out = mutableListOf<android.graphics.Bitmap>()
        render(blocks, start = { _ ->
            val b = android.graphics.Bitmap.createBitmap((PAGE_W * scale).toInt(), (PAGE_H * scale).toInt(), android.graphics.Bitmap.Config.ARGB_8888)
            out += b
            android.graphics.Canvas(b).apply { drawColor(Color.WHITE); scale(scale, scale) }
        }, finish = {})
        return out
    }

    /** Lays [blocks] out on pages that [start] opens (page number → canvas) and [finish] closes. */
    private fun render(blocks: List<ReportBlock>, start: (Int) -> android.graphics.Canvas, finish: () -> Unit) {
        val w = PAGE_W; val h = PAGE_H; val margin = 28f; val width = (w - 2 * margin).toInt()
        var pageNo = 0
        var canvas: android.graphics.Canvas? = null
        var y = 0f
        fun newPage() {
            if (canvas != null) finish()
            pageNo++
            canvas = start(pageNo)
            y = margin
            val foot = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 8.5f; color = Color.GRAY }
            canvas!!.drawText("All Radio Tools · $pageNo", margin, h - 14f, foot)
        }
        fun paint(size: Float, bold: Boolean = false, color: Int = Color.BLACK) = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = size; this.color = color; isFakeBoldText = bold
        }
        fun layout(text: String, p: TextPaint, indent: Float) =
            StaticLayout.Builder.obtain(text, 0, text.length, p, (width - indent).toInt()).setAlignment(Layout.Alignment.ALIGN_NORMAL).build()
        fun draw(text: String, p: TextPaint, indent: Float = 0f, before: Float = 0f, keep: Float = 0f) {
            val layout = layout(text, p, indent)
            val bottom = h - margin
            // A block is kept on one page when it fits on one, with [keep] points of what follows (a heading is never
            // left alone at the bottom); a longer one goes on over the next pages, line by line.
            if (canvas == null || (y + before + layout.height + keep > bottom && layout.height + keep <= bottom - margin)) newPage() else y += before
            var from = 0
            while (from < layout.lineCount) {
                val top = layout.getLineTop(from)
                var to = from
                while (to < layout.lineCount && y + layout.getLineBottom(to) - top <= bottom) to++
                if (to == from) {
                    if (y > margin) { newPage(); continue }
                    to = from + 1
                }
                val sliceH = (layout.getLineBottom(to - 1) - top).toFloat()
                val c = canvas!!
                c.save(); c.clipRect(margin + indent, y, w.toFloat(), y + sliceH); c.translate(margin + indent, y - top); layout.draw(c); c.restore()
                y += sliceH
                from = to
                if (from < layout.lineCount) newPage()
            }
        }
        fun levelColor(l: CheckLevel) = when (l) {
            CheckLevel.Bad -> Color.rgb(0xBA, 0x1A, 0x1A)
            CheckLevel.Warn -> Color.rgb(0xB2, 0x6A, 0x00)
            CheckLevel.Info -> Color.rgb(0x34, 0x5C, 0xA8)
            CheckLevel.Good -> Color.rgb(0x2E, 0x7D, 0x32)
        }
        newPage()
        blocks.forEach { b ->
            when (b) {
                is ReportBlock.Title -> draw(b.text, paint(21f, bold = true))
                is ReportBlock.Meta -> draw(b.text, paint(10.5f, color = Color.DKGRAY), before = 3f)
                is ReportBlock.Section -> draw(b.text, paint(15.5f, bold = true, color = Color.rgb(0x34, 0x5C, 0xA8)), before = 16f, keep = 60f)
                is ReportBlock.Sub -> draw(b.text, paint(13f, bold = true), before = 10f, keep = 40f)
                is ReportBlock.Text -> draw(b.text, paint(12f), before = 5f)
                is ReportBlock.Item -> {
                    // The title stays with its whole description (or the first lines of a very long one).
                    val detailPaint = paint(11.5f, color = Color.DKGRAY)
                    val keep = if (b.detail.isBlank()) 0f else minOf(layout(b.detail, detailPaint, 12f).height + 2f, 80f)
                    draw("● " + b.title, paint(12.5f, bold = true, color = levelColor(b.level)), before = 8f, keep = keep)
                    if (b.detail.isNotBlank()) draw(b.detail, detailPaint, indent = 12f, before = 2f)
                    b.fix?.let { draw("→ $it", paint(11.5f, color = Color.rgb(0x34, 0x5C, 0xA8)), indent = 12f, before = 2f) }
                }
            }
        }
        if (canvas != null) finish()
    }

    /** The plain text of a report, for tests and for sharing as text. */
    fun text(blocks: List<ReportBlock>): String = blocks.joinToString("\n") { b ->
        when (b) {
            is ReportBlock.Title -> b.text.uppercase()
            is ReportBlock.Section -> "\n## " + b.text
            is ReportBlock.Sub -> "### " + b.text
            is ReportBlock.Meta -> b.text
            is ReportBlock.Text -> b.text
            is ReportBlock.Item -> "- [${b.level.name}] ${b.title}: ${b.detail}" + (b.fix?.let { " → $it" } ?: "")
        }
    }
}
