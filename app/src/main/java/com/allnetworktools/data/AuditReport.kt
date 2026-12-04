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

    /** A4 pages, 40 pt margins; each block laid out with Android's own text layout (wrapping, right-to-left, CJK). */
    fun pdf(blocks: List<ReportBlock>): ByteArray {
        val w = 595; val h = 842; val margin = 40f; val width = (w - 2 * margin).toInt()
        val doc = PdfDocument()
        var pageNo = 0
        var page: PdfDocument.Page? = null
        var y = 0f
        fun newPage() {
            page?.let { doc.finishPage(it) }
            pageNo++
            page = doc.startPage(PdfDocument.PageInfo.Builder(w, h, pageNo).create())
            y = margin
            val foot = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 8f; color = Color.GRAY }
            page!!.canvas.drawText("All Radio Tools · $pageNo", margin, h - 20f, foot)
        }
        fun paint(size: Float, bold: Boolean = false, color: Int = Color.BLACK) = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = size; this.color = color; isFakeBoldText = bold
        }
        fun draw(text: String, p: TextPaint, indent: Float = 0f, before: Float = 0f) {
            val layout = StaticLayout.Builder.obtain(text, 0, text.length, p, (width - indent).toInt()).setAlignment(Layout.Alignment.ALIGN_NORMAL).build()
            val bottom = h - margin
            // A block is kept on one page when it fits on one; a longer one goes on over the next pages, line by line.
            if (page == null || (y + before + layout.height > bottom && layout.height <= bottom - margin)) newPage() else y += before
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
                val c = page!!.canvas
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
                is ReportBlock.Title -> draw(b.text, paint(20f, bold = true))
                is ReportBlock.Meta -> draw(b.text, paint(9f, color = Color.DKGRAY), before = 2f)
                is ReportBlock.Section -> draw(b.text, paint(14f, bold = true, color = Color.rgb(0x34, 0x5C, 0xA8)), before = 14f)
                is ReportBlock.Sub -> draw(b.text, paint(11.5f, bold = true), before = 8f)
                is ReportBlock.Text -> draw(b.text, paint(10f), before = 4f)
                is ReportBlock.Item -> {
                    draw("● " + b.title, paint(10.5f, bold = true, color = levelColor(b.level)), before = 6f)
                    if (b.detail.isNotBlank()) draw(b.detail, paint(9.5f, color = Color.DKGRAY), indent = 12f, before = 1f)
                    b.fix?.let { draw("→ $it", paint(9.5f, color = Color.rgb(0x34, 0x5C, 0xA8)), indent = 12f, before = 1f) }
                }
            }
        }
        page?.let { doc.finishPage(it) }
        return ByteArrayOutputStream().also { doc.writeTo(it); doc.close() }.toByteArray()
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
