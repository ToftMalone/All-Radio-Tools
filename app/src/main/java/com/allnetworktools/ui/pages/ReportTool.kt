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
fun ReportTool(vm: MainViewModel) {
    val actions = LocalActions.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val conn = vm.wifi.collectAsStateWithLifecycle().value.connection
    val scan = vm.wifiScan.collectAsStateWithLifecycle().value.orEmpty()
    val cell = vm.cell.collectAsStateWithLifecycle().value.state
    val audit = vm.tools.audit
    var wifi by remember { mutableStateOf(true) }
    var neighbours by remember { mutableStateOf(true) }
    var mobile by remember { mutableStateOf(true) }
    var security by remember { mutableStateOf(true) }
    var busy by remember { mutableStateOf(false) }
    fun data() = ReportData(
        System.currentTimeMillis(), "${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL} · Android ${android.os.Build.VERSION.RELEASE}",
        com.allnetworktools.BuildConfig.VERSION_NAME, conn, scan, cell, audit.checks, audit.auditedSsid, wifi, neighbours, mobile, security,
    )
    val sections = remember(conn, scan, cell, audit.checks, wifi, neighbours, mobile, security) { DiagnosticReport.sections(data()) }
    fun name() = "diagnostic-${com.allnetworktools.util.Export.stamp(System.currentTimeMillis())}.pdf"
    PageColumn {
        HeroCard {
            Text(S(R.string.report_title), style = rf(24, 30, 600))
            Text(S(R.string.report_subtitle), style = rf(14, 20))
            val poor = sections.sumOf { s -> s.rows.count { it.verdict == ReportVerdict.Poor } }
            Row(Modifier.padding(top = 12.dp)) {
                HeroChip(
                    if (poor == 0) S(R.string.report_all_good) else com.allnetworktools.util.P(R.plurals.p_report_issues, poor, poor),
                    if (poor == 0) AntTheme.net.good else AntTheme.net.fair,
                )
            }
        }
        SectionCard {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                listOf(
                    Triple(S(R.string.report_wifi), wifi) { v: Boolean -> wifi = v },
                    Triple(S(R.string.report_neighbours_toggle), neighbours) { v: Boolean -> neighbours = v },
                    Triple(S(R.string.report_mobile), mobile) { v: Boolean -> mobile = v },
                    Triple(S(R.string.report_audit), security) { v: Boolean -> security = v },
                ).forEach { (label, on, set) ->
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
        if (security && audit.checks == null && conn != null) {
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
                        actions.shareFile(S(R.string.report_title), f, "application/pdf")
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
                s.notes.forEach { Text("• $it", Modifier.padding(vertical = 4.dp), style = rf(13, 18), color = cs.onSurfaceVariant) }
            }
        }
        Text(S(R.string.report_footer), style = rf(12, 16), color = cs.onSurfaceVariant)
    }
}
