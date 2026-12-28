package com.allnetworktools.ui.pages.wifi

import android.os.SystemClock
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.allnetworktools.R
import com.allnetworktools.data.AuditReport
import com.allnetworktools.data.CheckLevel
import com.allnetworktools.data.NearbyAudit
import com.allnetworktools.data.NearbyNetwork
import com.allnetworktools.data.NearbyTag
import com.allnetworktools.data.WifiAp
import com.allnetworktools.data.net.Nvd
import com.allnetworktools.data.net.Product
import com.allnetworktools.data.net.ProductVulns
import com.allnetworktools.ui.LocalActions
import com.allnetworktools.ui.components.LeadingIcon
import com.allnetworktools.ui.components.NoteCard
import com.allnetworktools.ui.components.SectionCard
import com.allnetworktools.ui.components.Symbol
import com.allnetworktools.ui.components.wideScreen
import com.allnetworktools.ui.pages.PagePanes
import com.allnetworktools.ui.pages.TopBarAction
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
import com.allnetworktools.util.Export
import com.allnetworktools.util.P
import com.allnetworktools.util.S
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

enum class NearbyFilter { All, Risk, Open, Wps, Iot, Phone, Public, Hidden }
enum class NearbySort { Score, Signal, Name }

/**
 * The audit of the networks around: every access point heard this session (scans come and go), the routers' models
 * looked up in the NVD one after the other (5 requests per 30 s without a key), the filter, sort and opened networks.
 */
class NearbyAuditController(private val scope: CoroutineScope) {
    val seen = mutableStateMapOf<String, WifiAp>()
    val vulns = mutableStateMapOf<String, ProductVulns>()
    var pending by mutableIntStateOf(0)
        private set
    var filter by mutableStateOf(NearbyFilter.All)
    var sort by mutableStateOf(NearbySort.Score)
    val opened = mutableStateMapOf<String, Boolean>()
    private val queued = LinkedHashMap<String, Product>()
    private var job: Job? = null
    private var frozen = false

    fun feed(scan: List<WifiAp>) {
        if (frozen) return
        scan.forEach { seen[it.bssid.lowercase()] = it }
        NearbyAudit.networks(scan).mapNotNull { it.product }.forEach { p -> if (p.key !in vulns && p.key !in queued) queued[p.key] = p }
        pending = queued.size
        if (queued.isNotEmpty() && job?.isActive != true) job = scope.launch {
            while (queued.isNotEmpty()) {
                val (k, p) = queued.entries.first()
                vulns[k] = Nvd.lookup(p)?.let { ProductVulns(p, it) } ?: ProductVulns(p, emptyList(), failed = true)
                queued.remove(k)
                pending = queued.size
            }
        }
    }

    fun reset() {
        if (frozen) return
        seen.clear(); opened.clear()
    }

    internal fun setForTest(aps: List<WifiAp>, v: Map<String, ProductVulns>, open: List<String> = emptyList()) {
        frozen = true
        seen.clear(); aps.forEach { seen[it.bssid.lowercase()] = it }
        vulns.clear(); vulns.putAll(v)
        open.forEach { opened[it] = true }
    }
}


private fun filterLabel(f: NearbyFilter) = S(
    when (f) {
        NearbyFilter.All -> R.string.na_f_all
        NearbyFilter.Risk -> R.string.na_f_risk
        NearbyFilter.Open -> R.string.na_f_open
        NearbyFilter.Wps -> R.string.na_f_wps
        NearbyFilter.Iot -> R.string.na_f_iot
        NearbyFilter.Phone -> R.string.na_f_phone
        NearbyFilter.Public -> R.string.na_f_public
        NearbyFilter.Hidden -> R.string.na_f_hidden
    },
)

private fun NearbyNetwork.matches(f: NearbyFilter) = when (f) {
    NearbyFilter.All -> true
    NearbyFilter.Risk -> worst == CheckLevel.Bad
    NearbyFilter.Open -> NearbyTag.Open in tags
    NearbyFilter.Wps -> NearbyTag.Wps in tags
    NearbyFilter.Iot -> NearbyTag.Iot in tags
    NearbyFilter.Phone -> NearbyTag.Phone in tags || NearbyTag.Personal in tags
    NearbyFilter.Public -> NearbyTag.Public in tags
    NearbyFilter.Hidden -> NearbyTag.Hidden in tags
}

@Composable
fun NearbyAuditTool(c: NearbyAuditController, results: StateFlow<List<WifiAp>?>, startScan: () -> Boolean, throttledUntil: StateFlow<Long>) {
    val scan by results.collectAsStateWithLifecycle()
    LaunchedEffect(scan) { scan?.let { c.feed(it) } }
    // Fresh scans while the page is open, as often as Android allows (4 every 2 minutes).
    LaunchedEffect(Unit) {
        while (true) {
            val ok = startScan()
            delay(if (ok) 30_000 else (throttledUntil.value - SystemClock.elapsedRealtime()).coerceAtLeast(5_000))
        }
    }
    TopBarAction(Sym.Refresh) { c.reset(); startScan(); scan?.let { c.feed(it) } }
    val networks = remember(c.seen.toMap(), c.vulns.toMap()) { NearbyAudit.networks(c.seen.values, c.vulns) }
    val summary = remember(networks) { NearbyAudit.summary(networks) }
    val actions = LocalActions.current
    val wide = wideScreen
    val export: @Composable () -> Unit = {
        ToolButtons(
            ToolButton(S(R.string.pdf_export), Sym.Description, BtnKind.Outline) {
                val blocks = AuditReport.nearby(networks, summary)
                actions.saveFile("wifi-nearby-audit-${Export.stamp(System.currentTimeMillis())}.pdf", "application/pdf") { AuditReport.pdf(blocks) }
            },
        )
    }
    PagePanes(hasRight = !wide || networks.isNotEmpty(), left = {
        HeroCard {
            if (networks.isEmpty()) {
                Text(S(R.string.na_title), style = gs(24, 30, 500))
                Text(S(R.string.na_scanning), Modifier.padding(top = 4.dp), style = rf(14, 20))
                IndeterminateBar(Modifier.padding(top = 16.dp))
            } else {
                val risky = networks.count { it.worst == CheckLevel.Bad }
                val warn = networks.count { it.worst == CheckLevel.Warn }
                Text(P(R.plurals.p_na_networks, networks.size, networks.size), style = gs(28, 34, 500))
                Text(S(R.string.na_hero_sub), Modifier.padding(top = 2.dp), style = rf(14, 20))
                Row(Modifier.padding(top = 12.dp).horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    HeroChip(if (risky == 0) S(R.string.no_risk) else P(R.plurals.p_na_at_risk, risky, risky), if (risky == 0) AntTheme.net.good else cs.error)
                    if (warn > 0) HeroChip(S(R.string.to_improve_2, warn), AntTheme.net.fair)
                    if (c.pending > 0) HeroChip(S(R.string.na_cve_checking), AntTheme.net.fair, blink = true)
                }
            }
        }
        if (networks.isNotEmpty()) {
            SummaryCard(summary)
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                NearbyFilter.entries.forEach { f ->
                    val n = networks.count { it.matches(f) }
                    if (f == NearbyFilter.All || n > 0) Pill("${filterLabel(f)} · $n", c.filter == f) { c.filter = f }
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Symbol(Sym.SwapVert, size = 18.dp, tint = cs.onSurfaceVariant)
                NearbySort.entries.forEach { s ->
                    Pill(S(when (s) { NearbySort.Score -> R.string.na_sort_score; NearbySort.Signal -> R.string.na_sort_signal; NearbySort.Name -> R.string.na_sort_name }), c.sort == s) { c.sort = s }
                }
            }
            if (wide) export()
        }
        if (wide) NoteCard(S(R.string.na_note))
    }, right = {
        if (networks.isNotEmpty()) {
            val shown = networks.filter { it.matches(c.filter) }.let { l ->
                when (c.sort) {
                    NearbySort.Score -> l.sortedWith(compareBy<NearbyNetwork> { it.score }.thenByDescending { it.rssi })
                    NearbySort.Signal -> l.sortedByDescending { it.rssi }
                    NearbySort.Name -> l.sortedBy { (it.ssid ?: "￿").lowercase() }
                }
            }
            shown.forEach { n ->
                key(n.key) {
                    NetworkRow(n, c.opened[n.key] == true) { c.opened[n.key] = c.opened[n.key] != true }
                    if (c.opened[n.key] == true) {
                        val title = listOfNotNull(n.wps?.manufacturer, n.wps?.model).joinToString(" ").ifBlank { n.aps.joinToString(", ") { it.bssid.uppercase() } }
                        CheckList(title, n.checks)
                    }
                }
            }
            if (!wide) export()
        }
        if (!wide) NoteCard(S(R.string.na_note))
    })
}

@Composable
private fun Pill(text: String, on: Boolean, onClick: () -> Unit) {
    val acc = AntTheme.accent
    Text(
        text,
        Modifier.clip(RoundedCornerShape(10.dp)).background(if (on) acc.accent else cs.surfaceContainerHigh).clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 7.dp),
        style = rf(13, 18, 600), color = if (on) acc.onAccent else cs.onSurface, maxLines = 1,
    )
}

/** The neighbourhood in a few figures: the share of networks showing each weakness. */
@Composable
private fun SummaryCard(s: com.allnetworktools.data.NearbySummary) {
    val rows = listOf(
        NearbyTag.Open to R.string.na_sum_open, NearbyTag.Weak to R.string.na_sum_weak, NearbyTag.Wps to R.string.na_sum_wps,
        NearbyTag.NoPmf to R.string.na_sum_nopmf, NearbyTag.Default to R.string.na_sum_default, NearbyTag.Flaws to R.string.na_sum_flaws,
        NearbyTag.Old to R.string.na_sum_old, NearbyTag.Iot to R.string.na_sum_iot, NearbyTag.Phone to R.string.na_sum_phones,
        NearbyTag.Personal to R.string.na_sum_personal, NearbyTag.Hidden to R.string.na_sum_hidden, NearbyTag.Public to R.string.na_sum_public,
    ).filter { s.count(it.first) > 0 }
    if (rows.isEmpty()) return
    SectionCard {
        Text(S(R.string.na_summary_title), style = rf(14, 20, 600), color = AntTheme.accent.accent)
        rows.chunked(2).forEach { pair ->
            Row(Modifier.padding(top = 10.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                pair.forEach { (t, label) ->
                    Column(Modifier.weight(1f)) {
                        Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text("${s.percent(t)} %", style = gs(22, 26, 500, tnum = true))
                            Text("(${s.count(t)})", Modifier.padding(bottom = 2.dp), style = rf(12, 16, tnum = true), color = cs.onSurfaceVariant)
                        }
                        Text(S(label), style = rf(12, 16), color = cs.onSurfaceVariant)
                    }
                }
                if (pair.size == 1) Column(Modifier.weight(1f)) {}
            }
        }
    }
}

@Composable
private fun NetworkRow(n: NearbyNetwork, open: Boolean, onClick: () -> Unit) {
    val col = levelColor(n.worst)
    SectionCard(onClick = onClick) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            LeadingIcon(
                when {
                    NearbyTag.Hidden in n.tags -> Sym.WifiFind
                    NearbyTag.Open in n.tags -> Sym.LockOpen
                    NearbyTag.Iot in n.tags -> Sym.Devices
                    NearbyTag.Phone in n.tags -> Sym.Smartphone
                    else -> Sym.Lock
                },
                col.copy(alpha = 0.16f), col, 44.dp, CircleShape, 22.dp,
            )
            Column(Modifier.weight(1f)) {
                Text(n.ssid ?: S(R.string.hidden_network), style = rf(15, 20, 600), maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    listOf(NearbyAudit.label(n), P(R.plurals.p_na_aps, n.aps.size, n.aps.size), "${n.rssi} dBm").joinToString(" · "),
                    style = rf(12, 16), color = cs.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
            }
            Column(horizontalAlignment = Alignment.End) {
                Text("${n.score}", style = gs(22, 26, 500, tnum = true), color = col)
                Text("/ 100", style = rf(11, 14), color = cs.onSurfaceVariant)
            }
            Symbol(if (open) Sym.UnfoldLess else Sym.ChevronRight, size = 22.dp, tint = cs.onSurfaceVariant)
        }
    }
}
