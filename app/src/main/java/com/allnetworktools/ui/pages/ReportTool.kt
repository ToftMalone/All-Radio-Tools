package com.allnetworktools.ui.pages

import androidx.compose.foundation.background
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.allnetworktools.MainViewModel
import com.allnetworktools.R
import com.allnetworktools.data.DiagnosticReport
import com.allnetworktools.data.ReportData
import com.allnetworktools.data.ReportPart
import com.allnetworktools.data.ReportScope
import com.allnetworktools.data.SpeedResult
import com.allnetworktools.data.ReportVerdict
import com.allnetworktools.ui.LocalActions
import com.allnetworktools.ui.components.InfoList
import com.allnetworktools.ui.components.SectionCard
import com.allnetworktools.ui.theme.AntTheme
import com.allnetworktools.ui.theme.Sym
import com.allnetworktools.ui.theme.cs
import com.allnetworktools.ui.theme.rf
import com.allnetworktools.ui.tools.BtnKind
import com.allnetworktools.ui.tools.HeroCard
import com.allnetworktools.ui.tools.HeroChip
import com.allnetworktools.ui.tools.ToolButton
import com.allnetworktools.ui.tools.ToolButtons
import com.allnetworktools.util.S
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The diagnostic report: what goes in, a preview of the sections, and the PDF saved or shared. */
@Composable
fun ReportTool(vm: MainViewModel, reportScope: ReportScope = ReportScope.Wifi) {
    val actions = LocalActions.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val mobileScope = reportScope == ReportScope.Mobile
    val wifiUi = vm.wifi.collectAsStateWithLifecycle().value
    val conn = wifiUi.connection
    val scan = vm.wifiScan.collectAsStateWithLifecycle().value.orEmpty()
    val roams = vm.roams.collectAsStateWithLifecycle().value
    val cellUi = vm.cell.collectAsStateWithLifecycle().value
    val sims = vm.sims.collectAsStateWithLifecycle().value
    val audit = vm.tools.audit
    val speed = if (mobileScope) vm.tools.cellSpeed else vm.tools.speed
    val lan = if (mobileScope) emptyList() else vm.tools.lan.devices.toList()
    val oui = remember { com.allnetworktools.data.Wardrive.oui(context) }
    // The toggles of this scope's parts, all on at first.
    val shown = remember(reportScope) {
        if (mobileScope) listOf(ReportPart.Cell, ReportPart.CellNeighbours, ReportPart.Speed, ReportPart.Glossary)
        else listOf(ReportPart.Link, ReportPart.Channels, ReportPart.Speed, ReportPart.Audit, ReportPart.Glossary)
    }
    var parts by remember(reportScope) { mutableStateOf(shown.toSet()) }
    var busy by remember { mutableStateOf(false) }
    fun speedResult(): SpeedResult? {
        val sn = speed.snap
        if (!sn.finished || speed.measuredAt == 0L) return null
        val m = speed.meta
        return SpeedResult(
            sn.download, sn.upload, sn.latency, sn.jitter, sn.downLoadedLatency, sn.upLoadedLatency, sn.packetLoss?.ratio,
            m?.asOrganization?.let { o -> o + (m.asn?.let { " (AS$it)" } ?: "") }, m?.colo?.let { c -> c + (m.coloCity?.let { " · $it" } ?: "") }, speed.measuredAt,
        )
    }
    fun data() = ReportData(
        createdMs = System.currentTimeMillis(),
        device = "${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL} · Android ${android.os.Build.VERSION.RELEASE}",
        appVersion = com.allnetworktools.BuildConfig.VERSION_NAME,
        scope = reportScope,
        wifi = if (mobileScope) null else conn,
        scan = if (mobileScope) emptyList() else scan,
        wifiHistory = if (mobileScope) emptyList() else wifiUi.history,
        roams = if (mobileScope) emptyList() else roams,
        audit = if (mobileScope) null else audit.checks,
        auditSsid = if (mobileScope) null else audit.auditedSsid,
        lan = lan,
        cell = if (mobileScope) cellUi.state else null,
        cellHistory = if (mobileScope) cellUi.history else emptyList(),
        sims = if (mobileScope) sims else emptyList(),
        speed = speedResult(),
        nowElapsedMs = android.os.SystemClock.elapsedRealtime(),
        vendor = { mac -> runCatching { oui.vendor(mac) }.getOrNull() },
        parts = parts,
    )
    val sections = remember(reportScope, conn, scan, roams, cellUi, sims, audit.checks, parts, speed.measuredAt, lan.size) { DiagnosticReport.sections(data()) }
    fun name() = (if (mobileScope) "diagnostic-mobile-" else "diagnostic-wifi-") + "${com.allnetworktools.util.Export.stamp(System.currentTimeMillis())}.pdf"
    PageColumn {
        HeroCard {
            Text(DiagnosticReport.title(reportScope), style = rf(24, 30, 600))
            Text(S(if (mobileScope) R.string.rp_subtitle_mobile else R.string.rp_subtitle_wifi), style = rf(14, 20))
            // The advice gathered in the summary: one point each.
            val poor = sections.firstOrNull()?.notes?.count { it != S(R.string.report_all_good) } ?: 0
            Row(Modifier.padding(top = 12.dp)) {
                HeroChip(
                    if (poor == 0) S(R.string.report_all_good) else com.allnetworktools.util.P(R.plurals.p_report_issues, poor, poor),
                    if (poor == 0) AntTheme.net.good else AntTheme.net.fair,
                )
            }
        }
        SectionCard {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                shown.map { p -> Triple(partLabel(p, mobileScope), p in parts) { v: Boolean -> parts = if (v) parts + p else parts - p } }
                .forEach { (label, on, set) ->
                    // The whole row switches, not only the switch itself.
                    Row(
                        Modifier.fillMaxWidth().toggleable(on, role = androidx.compose.ui.semantics.Role.Switch, onValueChange = set).padding(vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(label, Modifier.weight(1f), style = rf(15, 20))
                        Switch(on, null)
                    }
                }
            }
        }
        if (!mobileScope && ReportPart.Audit in parts && audit.checks == null && conn != null) {
            ToolButtons(ToolButton(if (audit.running) S(R.string.report_audit_running) else S(R.string.report_run_audit), Sym.Shield, BtnKind.Outline) {
                if (!audit.running) audit.run(conn, scan)
            })
        }
        ToolButtons(
            ToolButton(S(R.string.report_save), Sym.Download, BtnKind.Fill) {
                val d = data()
                actions.saveFile(name(), "application/pdf") { DiagnosticReport.pdf(d) }
            },
            ToolButton(S(R.string.report_share), Sym.Share, BtnKind.OutlineOnSurface) {
                if (busy) return@ToolButton
                busy = true
                val d = data()
                scope.launch {
                    try {
                        val f = withContext(Dispatchers.Default) {
                            val dir = java.io.File(context.cacheDir, "share").apply { mkdirs() }
                            java.io.File(dir, name()).apply { writeBytes(DiagnosticReport.pdf(d)) }
                        }
                        actions.shareFile(DiagnosticReport.title(reportScope), f, "application/pdf")
                    } finally { busy = false }
                }
            },
        )
        sections.forEach { s ->
            InfoList(s.title) {
                s.rows.forEach { r ->
                    Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(r.label, Modifier.weight(1f), style = rf(14, 20), color = cs.onSurfaceVariant)
                        if (r.verdict != ReportVerdict.None) Box(
                            Modifier.size(8.dp).clip(CircleShape).background(
                                when (r.verdict) { ReportVerdict.Good -> AntTheme.net.good; ReportVerdict.Fair -> AntTheme.net.fair; else -> AntTheme.net.poor },
                            ),
                        )
                        Text(r.value, Modifier.weight(1.3f), style = rf(14, 20, 500), maxLines = 3)
                    }
                }
                s.notes.forEach { Text("• " + DiagnosticReport.shownNote(it), Modifier.padding(vertical = 4.dp), style = rf(13, 18), color = cs.onSurfaceVariant) }
            }
        }
        Text(S(R.string.report_footer), style = rf(12, 16), color = cs.onSurfaceVariant)
    }
}

private fun partLabel(p: ReportPart, mobile: Boolean): String = S(when (p) {
    ReportPart.Link -> R.string.rp_part_link
    ReportPart.Channels -> R.string.rp_part_channels
    ReportPart.Speed -> if (mobile) R.string.rp_speed else R.string.rp_part_speed
    ReportPart.Audit -> R.string.report_audit
    ReportPart.Glossary -> R.string.rp_glossary
    ReportPart.Cell -> R.string.rp_part_cell
    ReportPart.CellNeighbours -> R.string.rp_part_neighbours
})
