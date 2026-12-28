package com.allnetworktools.ui.pages.cell

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.allnetworktools.R
import com.allnetworktools.data.AuditReport
import com.allnetworktools.data.CellAudit
import com.allnetworktools.data.CellAuditInput
import com.allnetworktools.data.CellState
import com.allnetworktools.data.CellWatchHub
import com.allnetworktools.data.net.CarrierCheck
import com.allnetworktools.data.net.CarrierResult
import com.allnetworktools.ui.LocalActions
import com.allnetworktools.ui.components.NoteCard
import com.allnetworktools.ui.components.wideScreen
import com.allnetworktools.ui.pages.PagePanes
import com.allnetworktools.ui.pages.TopBarAction
import com.allnetworktools.ui.pages.wifi.CheckList
import com.allnetworktools.ui.pages.wifi.summary
import com.allnetworktools.ui.theme.AntTheme
import com.allnetworktools.ui.theme.Sym
import com.allnetworktools.ui.theme.cs
import com.allnetworktools.ui.theme.gs
import com.allnetworktools.ui.theme.rf
import com.allnetworktools.ui.tools.BtnKind
import com.allnetworktools.ui.tools.HeroCard
import com.allnetworktools.ui.tools.HeroChip
import com.allnetworktools.ui.tools.IndeterminateBar
import com.allnetworktools.ui.tools.ToolButton
import com.allnetworktools.ui.tools.ToolButtons
import com.allnetworktools.ui.tools.ToolEmpty
import com.allnetworktools.util.Export
import com.allnetworktools.util.P
import com.allnetworktools.util.S
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** Keeps the carrier's test while the app runs: it goes over mobile data and takes a few seconds. */
class CellAuditController(private val scope: CoroutineScope) {
    var carrier by mutableStateOf<CarrierResult?>(null)
        private set
    var running by mutableStateOf(false)
        private set
    private var frozen = false

    fun run(context: android.content.Context) {
        if (running || frozen) return
        running = true
        val app = context.applicationContext
        scope.launch {
            try {
                carrier = CarrierCheck.run(app)
            } finally {
                running = false
            }
        }
    }

    internal fun setForTest(c: CarrierResult?) {
        frozen = true
        carrier = c
    }
}

/**
 * The mobile network audit: the connection and its protection, the watch (fake base stations, SIM swap, jammers),
 * and what the carrier does to traffic. The connection and the watch are read live; the carrier is tested once.
 */
@Composable
fun CellAuditTool(c: CellAuditController, state: CellState?, permitted: Boolean, onGrant: () -> Unit) {
    val context = LocalContext.current
    val watch by CellWatchHub.state.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) { if (c.carrier == null) c.run(context) }
    if (!c.running) TopBarAction(Sym.Refresh) { c.run(context) }
    val groups = CellAudit.groups(CellAuditInput(state, permitted, watch.running, watch.anomalies, c.carrier))
    val label = listOfNotNull(state?.operator, state?.techLabel?.takeIf { it != "—" }).joinToString(" · ")
    val ending = @Composable {
        if (c.carrier != null && !c.running) {
            val actions = LocalActions.current
            ToolButtons(
                ToolButton(S(R.string.pdf_export), Sym.Description, BtnKind.Outline) {
                    val blocks = AuditReport.cell(groups, label.ifEmpty { null })
                    actions.saveFile("mobile-audit-${Export.stamp(System.currentTimeMillis())}.pdf", "application/pdf") { AuditReport.pdf(blocks) }
                },
            )
        }
        NoteCard(S(R.string.ca_note))
    }
    val wide = wideScreen
    PagePanes(left = {
        HeroCard {
            if (c.carrier == null) {
                Text(S(R.string.ca_title), style = gs(24, 30, 500))
                Text(S(R.string.ca_running), Modifier.padding(top = 4.dp), style = rf(14, 20))
                IndeterminateBar(Modifier.padding(top = 16.dp))
            } else {
                val (bad, warn) = summary(groups.flatMap { it.checks })
                Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    com.allnetworktools.ui.components.RollingText("${CellAudit.score(groups)}", style = gs(64, 68, 500, tnum = true))
                    Column(Modifier.padding(bottom = 10.dp)) {
                        Text("/ 100", style = rf(18, 24, 600, tnum = true))
                        Text(label, style = rf(14, 20), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
                Row(Modifier.padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    HeroChip(if (bad == 0) S(R.string.no_risk) else P(R.plurals.p_wa_risks, bad, bad), if (bad == 0) AntTheme.net.good else cs.error)
                    if (warn > 0) HeroChip(S(R.string.to_improve_2, warn), AntTheme.net.fair)
                    if (c.running) HeroChip(S(R.string.analysing_again), AntTheme.net.fair, blink = true)
                }
            }
        }
        if (!permitted) ToolEmpty(Sym.CellTower, S(R.string.permissions_needed), S(R.string.cell_watch_permission_body), S(R.string.allow), onGrant)
        // Beside the checks, the report's button stays at hand rather than under them.
        if (wide) ending()
    }, right = {
        groups.forEach { g -> key(g.kind) { CheckList(CellAudit.title(g.kind), g.checks) } }
        if (!wide) ending()
    })
}
