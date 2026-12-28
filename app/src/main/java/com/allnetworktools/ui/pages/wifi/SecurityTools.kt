package com.allnetworktools.ui.pages.wifi

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.allnetworktools.data.AuditGroup
import com.allnetworktools.data.CheckLevel
import com.allnetworktools.data.EvilTwin
import com.allnetworktools.data.WifiAudit
import com.allnetworktools.data.WifiAuditInput
import com.allnetworktools.data.GatewaySnapshot
import com.allnetworktools.data.LinkReader
import com.allnetworktools.data.LinkSnapshot
import com.allnetworktools.data.MitmEvent
import com.allnetworktools.data.MitmWatch
import com.allnetworktools.data.NetProbes
import com.allnetworktools.data.SecCheck
import com.allnetworktools.data.WifiAp
import com.allnetworktools.data.WifiConnection
import com.allnetworktools.ui.components.Hairline
import com.allnetworktools.ui.components.SectionCard
import com.allnetworktools.ui.components.Symbol
import com.allnetworktools.ui.pages.PageColumn
import com.allnetworktools.ui.pages.PagePanes
import com.allnetworktools.ui.pages.TopBarAction
import com.allnetworktools.ui.theme.AntTheme
import com.allnetworktools.ui.theme.Sym
import com.allnetworktools.ui.theme.cs
import com.allnetworktools.ui.theme.gs
import com.allnetworktools.ui.theme.rf
import com.allnetworktools.ui.tools.HeroCard
import com.allnetworktools.ui.tools.HeroChip
import com.allnetworktools.ui.tools.IndeterminateBar
import com.allnetworktools.ui.tools.ToolEmpty
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import com.allnetworktools.R
import com.allnetworktools.ui.components.NoteCard
import com.allnetworktools.ui.components.wideScreen
import com.allnetworktools.util.P
import com.allnetworktools.util.S

@Composable
internal fun levelColor(l: CheckLevel): Color = when (l) {
    CheckLevel.Bad -> cs.error
    CheckLevel.Warn -> AntTheme.net.fair
    CheckLevel.Info -> AntTheme.accent.accent
    CheckLevel.Good -> AntTheme.net.good
}

@Composable
internal fun CheckList(title: String, checks: List<SecCheck>) {
    SectionCard(padding = PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 4.dp)) {
        Text(title, Modifier.padding(bottom = 4.dp), style = rf(14, 20, 600), color = AntTheme.accent.accent)
        checks.sortedBy { it.level.ordinal }.forEach { c ->
            Hairline()
            Row(Modifier.fillMaxWidth().padding(vertical = 12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                val col = levelColor(c.level)
                Box(Modifier.padding(top = 2.dp).size(22.dp).clip(CircleShape).background(col.copy(alpha = 0.18f)), contentAlignment = Alignment.Center) {
                    Symbol(
                        when (c.level) {
                            CheckLevel.Bad -> Sym.Error
                            CheckLevel.Warn -> Sym.Warning
                            CheckLevel.Info -> Sym.Info
                            CheckLevel.Good -> Sym.Check
                        },
                        size = 16.dp, filled = true, tint = col,
                    )
                }
                Column(Modifier.weight(1f)) {
                    Text(c.title, style = rf(15, 20, 600))
                    Text(c.detail, Modifier.padding(top = 2.dp), style = rf(13, 18), color = cs.onSurfaceVariant)
                    c.fix?.let { fix ->
                        Row(Modifier.padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Symbol(Sym.Handyman, size = 16.dp, tint = AntTheme.accent.accent)
                            Text(fix, style = rf(13, 18, 500), color = AntTheme.accent.accent)
                        }
                    }
                }
            }
        }
    }
}

internal fun summary(checks: List<SecCheck>): Pair<Int, Int> = checks.count { it.level == CheckLevel.Bad } to checks.count { it.level == CheckLevel.Warn }

// ---- Wi-Fi network audit --------------------------------------------------------------------------

class WifiAuditController(private val probes: NetProbes, private val links: LinkReader?, private val scope: CoroutineScope) {
    var groups by mutableStateOf<List<AuditGroup>?>(null)
        private set
    var running by mutableStateOf(false)
        private set
    var auditedSsid by mutableStateOf<String?>(null)
        private set
    /** Changes seen while the page stays open: gateway, DHCP, DNS, first router, access point. */
    val events = mutableStateListOf<MitmEvent>()
    /** When each access point and each network name was first seen this session, for those that appear later. */
    val firstSeen = mutableStateMapOf<String, Long>()
    val ssidFirstSeen = mutableStateMapOf<String, Long>()
    private var last: GatewaySnapshot? = null
    private var watchJob: Job? = null
    private var frozen = false

    fun feed(scan: List<WifiAp>, now: Long = System.currentTimeMillis()) {
        scan.forEach { ap ->
            if (ap.bssid !in firstSeen) firstSeen[ap.bssid] = now
            if (ap.ssid.isNotBlank() && ap.ssid !in ssidFirstSeen) ssidFirstSeen[ap.ssid] = now
        }
    }

    fun run(conn: WifiConnection, scan: List<WifiAp>?) {
        if (running || frozen) return
        running = true
        scope.launch {
            try {
                audit(conn, scan)
            } finally {
                running = false
            }
        }
    }

    private suspend fun audit(conn: WifiConnection, scan: List<WifiAp>?) {
        val link = links?.read()
        val gw = conn.gateway ?: link?.gateway
        coroutineScope {
            val ports = async { gw?.let { g -> listOf(23, 80, 443).filter { probes.tcpOpen(g, it) }.toSet() } }
            val hop = async { probes.firstHop() }
            val dns = async { probes.dnsVerdict() }
            val tls = async { probes.tlsVerdict() }
            val igd = async { gw?.let { probes.upnpIgd(it) } }
            val forwards = async { gw?.let { probes.upnpMappings(it) } }
            val now = System.currentTimeMillis()
            groups = WifiAudit.groups(
                WifiAuditInput(conn, scan, link, ports.await(), hop.await(), dns.await(), tls.await(), igd.await(), firstSeen.toMap(), ssidFirstSeen.toMap(), now, forwards.await()),
            )
        }
        auditedSsid = conn.ssid
    }

    /** Keeps an eye on the path every 15 s while the page is open. */
    fun watch(bssid: () -> String?) {
        if (frozen || watchJob?.isActive == true) return
        watchJob = scope.launch {
            while (isActive) {
                val l: LinkSnapshot? = links?.read()
                val s = GatewaySnapshot(System.currentTimeMillis(), l?.gateway, l?.dhcpServer, l?.dns.orEmpty(), l?.ipv6Routers.orEmpty(), probes.firstHop(), bssid())
                last?.let { prev ->
                    events.addAll(0, MitmWatch.changes(prev, s))
                    val a = prev.bssid; val b = s.bssid
                    if (a != null && b != null && !a.equals(b, true) && EvilTwin.makerKey(a) != EvilTwin.makerKey(b)) {
                        events.add(0, MitmEvent(s.timeMs, CheckLevel.Warn, S(R.string.wa_roam_other_maker, b, a)))
                    }
                }
                last = s
                delay(15_000)
            }
        }
    }

    fun stopWatch() {
        watchJob?.cancel()
        watchJob = null
    }

    internal fun setForTest(g: List<AuditGroup>, ssid: String, e: List<MitmEvent> = emptyList()) {
        frozen = true
        groups = g
        auditedSsid = ssid
        events.clear(); events.addAll(e)
    }
}

private fun groupTitle(k: AuditGroup.Kind) = when (k) {
    AuditGroup.Kind.Encryption -> S(R.string.wa_group_encryption)
    AuditGroup.Kind.Rogue -> S(R.string.fake_access_points)
    AuditGroup.Kind.Mitm -> S(R.string.man_in_the_middle)
    AuditGroup.Kind.Router -> S(R.string.wa_group_router)
}

private val hms = DateTimeFormatter.ofPattern("HH:mm:ss")

@Composable
fun WifiAuditTool(c: WifiAuditController, conn: WifiConnection?, results: StateFlow<List<WifiAp>?>, startScan: () -> Boolean) {
    val scan by results.collectAsStateWithLifecycle()
    val bssid by androidx.compose.runtime.rememberUpdatedState(conn?.bssid)
    LaunchedEffect(Unit) { startScan() }
    LaunchedEffect(scan) { scan?.let { c.feed(it) } }
    DisposableEffect(Unit) {
        c.watch { bssid }
        onDispose { c.stopWatch() }
    }
    val latestScan by androidx.compose.runtime.rememberUpdatedState(scan)
    LaunchedEffect(conn?.bssid) {
        if (conn != null && (c.groups == null || c.auditedSsid != conn.ssid)) {
            // Give the first scan a moment: the access points broadcasting the same name come from it.
            withTimeoutOrNull(5000) { while (latestScan == null) delay(200) }
            c.run(conn, latestScan)
        }
    }
    if (conn != null && !c.running) TopBarAction(Sym.Refresh) { startScan(); c.run(conn, scan) }
    if (conn == null) {
        PageColumn { ToolEmpty(Sym.WifiOff, S(R.string.no_wi_fi), S(R.string.connect_to_a_wi_fi_network_3), null) }
        return
    }
    val wide = wideScreen
    val groups = c.groups
    val all = groups.orEmpty().flatMap { it.checks }
    val end: @Composable () -> Unit = {
        if (groups != null && !c.running) {
            val actions = com.allnetworktools.ui.LocalActions.current
            com.allnetworktools.ui.tools.ToolButtons(
                com.allnetworktools.ui.tools.ToolButton(S(R.string.pdf_export), Sym.Description, com.allnetworktools.ui.tools.BtnKind.Outline) {
                    val blocks = com.allnetworktools.data.AuditReport.wifi(groups, c.auditedSsid, c.events.toList())
                    actions.saveFile("wifi-audit-${com.allnetworktools.util.Export.stamp(System.currentTimeMillis())}.pdf", "application/pdf") { com.allnetworktools.data.AuditReport.pdf(blocks) }
                },
            )
        }
        NoteCard(S(R.string.wa_note, conn.gateway ?: "192.168.1.1"))
    }
    PagePanes(hasRight = !wide || groups != null || c.events.isNotEmpty(), left = {
        HeroCard {
            if (groups == null) {
                Text(S(R.string.audit_of, conn.ssid ?: S(R.string.your_network_3)), style = gs(24, 30, 500))
                Text(S(R.string.wa_running), Modifier.padding(top = 4.dp), style = rf(14, 20))
                IndeterminateBar(Modifier.padding(top = 16.dp))
            } else {
                val score = WifiAudit.score(groups)
                val (bad, warn) = summary(all)
                Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    com.allnetworktools.ui.components.RollingText("$score", style = gs(64, 68, 500, tnum = true))
                    Column(Modifier.padding(bottom = 10.dp)) {
                        Text("/ 100", style = rf(18, 24, 600, tnum = true))
                        Text(c.auditedSsid ?: "", style = rf(14, 20), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
                Row(Modifier.padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    HeroChip(if (bad == 0) S(R.string.no_risk) else P(R.plurals.p_wa_risks, bad, bad), if (bad == 0) AntTheme.net.good else cs.error)
                    if (warn > 0) HeroChip(S(R.string.to_improve_2, warn), AntTheme.net.fair)
                    if (c.running) HeroChip(S(R.string.analysing_again), AntTheme.net.fair, blink = true)
                }
            }
        }
        if (wide) end()
    }, right = {
        groups?.forEach { g -> androidx.compose.runtime.key(g.kind) { CheckList(groupTitle(g.kind), g.checks) } }
        if (c.events.isNotEmpty()) {
            SectionCard(padding = PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 4.dp)) {
                Text(S(R.string.changes_during_monitoring), Modifier.padding(bottom = 4.dp), style = rf(14, 20, 600), color = AntTheme.accent.accent)
                c.events.take(30).forEach { e ->
                    Hairline()
                    Row(Modifier.fillMaxWidth().padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Box(Modifier.size(10.dp).clip(CircleShape).background(levelColor(e.level)))
                        Text(e.text, Modifier.weight(1f), style = rf(13, 18))
                        Text(Instant.ofEpochMilli(e.timeMs).atZone(ZoneId.systemDefault()).format(hms), style = rf(12, 16, tnum = true), color = cs.onSurfaceVariant)
                    }
                }
            }
        }
        if (!wide) end()
    })
}
