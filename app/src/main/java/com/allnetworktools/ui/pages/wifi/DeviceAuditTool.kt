package com.allnetworktools.ui.pages.wifi

import androidx.compose.foundation.background
import com.allnetworktools.ui.components.Symbol
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.allnetworktools.R
import com.allnetworktools.data.CheckLevel
import com.allnetworktools.data.WifiConnection
import com.allnetworktools.data.net.Applicability
import com.allnetworktools.data.net.Assessment
import com.allnetworktools.data.net.Cve
import com.allnetworktools.data.net.DeviceFacts
import com.allnetworktools.data.net.Reason
import com.allnetworktools.data.net.CveVerdict
import com.allnetworktools.data.net.DeviceAuditor
import com.allnetworktools.data.net.DeviceReport
import com.allnetworktools.data.net.LanScanner
import com.allnetworktools.data.net.Nvd
import com.allnetworktools.data.net.ProductVulns
import com.allnetworktools.data.net.Severity
import com.allnetworktools.data.net.Ssdp
import com.allnetworktools.data.net.SsdpReply
import com.allnetworktools.data.net.subnetHosts
import com.allnetworktools.ui.LocalActions
import com.allnetworktools.ui.components.Hairline
import com.allnetworktools.ui.components.InfoRow
import com.allnetworktools.ui.components.LeadingIcon
import com.allnetworktools.ui.components.NoteCard
import com.allnetworktools.ui.components.SectionCard
import com.allnetworktools.ui.components.wideScreen
import com.allnetworktools.ui.pages.PageColumn
import com.allnetworktools.ui.pages.PagePanes
import com.allnetworktools.ui.theme.AntTheme
import com.allnetworktools.ui.theme.Sym
import com.allnetworktools.ui.theme.cs
import com.allnetworktools.ui.theme.gs
import com.allnetworktools.ui.theme.rf
import com.allnetworktools.ui.tools.BtnKind
import com.allnetworktools.ui.tools.HeroCard
import com.allnetworktools.ui.tools.HeroChip
import com.allnetworktools.ui.tools.ProgressBar
import com.allnetworktools.ui.tools.ToolButton
import com.allnetworktools.ui.tools.ToolButtons
import com.allnetworktools.ui.tools.ToolEmpty
import com.allnetworktools.ui.tools.mono
import com.allnetworktools.util.P
import com.allnetworktools.util.S
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch

/** The network is watched for devices waking up while ports are checked: a minute at least, a quarter of an hour at most. */
private const val MinWatchMs = 60_000L
private const val MaxWatchMs = 15 * 60_000L

class DeviceAuditController(private val scope: CoroutineScope, private val scanner: LanScanner) {
    /** Pick: the network is swept (and still watched) and the user is to tap the one device to audit. */
    enum class Phase { Idle, Discover, Pick, Probe, Cves, Done, NoWifi }

    var phase by mutableStateOf(Phase.Idle)
        private set
    var scanned by mutableIntStateOf(0)
        private set
    var total by mutableIntStateOf(0)
        private set
    var cvesDone by mutableIntStateOf(0)
        private set
    var cvesTotal by mutableIntStateOf(0)
        private set
    /** The NVD could not be reached for at least one product. */
    var nvdFailed by mutableStateOf(false)
        private set
    var subnet by mutableStateOf("")
        private set
    var durationMs by mutableLongStateOf(0L)
        private set
    val reports = mutableStateListOf<DeviceReport>()
    /** The NVD's answer per product and version ([com.allnetworktools.data.net.Product.key]). */
    val vulns = mutableStateMapOf<String, ProductVulns>()
    private var job: Job? = null
    /** Per device being checked, the share of its ports done. */
    val portProgress = mutableStateMapOf<String, Float>()

    val running: Boolean get() = phase == Phase.Discover || phase == Phase.Pick || phase == Phase.Probe || phase == Phase.Cves
    /** One device only: the sweep lists the devices, the one tapped is audited (GitHub issue 37). */
    var single by mutableStateOf(false)
        private set
    /** Choosing: the devices listed are there to be tapped, none is checked yet. */
    val picking: Boolean get() = single && (phase == Phase.Discover || phase == Phase.Pick)
    private var lastConn: WifiConnection? = null
    private var t0 = 0L

    fun report(ip: String?) = reports.firstOrNull { it.ip == ip }

    /** [one]: sweep, then audit only the device the user taps ([pick]). */
    fun start(conn: WifiConnection?, one: Boolean = false) {
        job?.cancel()
        val ip = conn?.ipv4
        if (ip == null) {
            phase = Phase.NoWifi; return
        }
        val prefix = conn.prefix ?: 24
        val hosts = subnetHosts(ip, prefix)
        subnet = com.allnetworktools.data.net.subnetLabel(ip, prefix)
        reports.clear(); vulns.clear(); portProgress.clear()
        scanned = 0; total = hosts.size; cvesDone = 0; cvesTotal = 0; nvdFailed = false
        single = one
        lastConn = conn
        phase = Phase.Discover
        t0 = System.currentTimeMillis()
        if (one) { job = scope.launch { listDevices(hosts, ip, conn) }; return }
        job = scope.launch {
            coroutineScope {
                val ssdp = async { Ssdp.search(listOf(Ssdp.ALL), 3500) }
                val queue = Channel<com.allnetworktools.data.net.LanDevice>(Channel.UNLIMITED)
                val queued = HashSet<String>()
                val pending = AtomicInteger(0)
                val swept = CompletableDeferred<Unit>()
                // Discovery goes on while the ports are checked: a device that wakes up meanwhile (a phone asleep) is
                // audited too. One only seen through ARP is audited as well, marked as such.
                val discovery = launch {
                    scanner.scan(hosts, ip, conn.gateway, watchMs = MaxWatchMs).collect { p ->
                        scanned = p.scanned
                        val devices = p.devices.filter { !it.isSelf }
                        devices.forEach { d ->
                            // Names come at the end of the sweep: the newest sighting replaces the first.
                            val i = reports.indexOfFirst { it.ip == d.ip }
                            if (i < 0) reports.add(DeviceReport(d)) else if (reports[i].device != d) reports[i] = reports[i].copy(device = d)
                        }
                        if (p.done) {
                            swept.complete(Unit)
                            devices.filter { queued.add(it.ip) }.forEach { pending.incrementAndGet(); queue.send(it) }
                        }
                    }
                }
                swept.await()
                phase = Phase.Probe
                val replies: List<SsdpReply> = ssdp.await()
                val forwards = conn.gateway?.let { gw -> kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { com.allnetworktools.data.net.UpnpMappings.list(gw, replies) } }.orEmpty()
                val workers = List(4) {
                    launch {
                        for (d in queue) {
                            val latest = reports.firstOrNull { it.ip == d.ip }?.device ?: d
                            val r = DeviceAuditor.audit(latest, replies, forwards) { f -> scope.launch { portProgress[d.ip] = f } }
                            val i = reports.indexOfFirst { it.ip == d.ip }
                            if (i >= 0) reports[i] = r.copy(device = reports[i].device) else reports.add(r)
                            pending.decrementAndGet()
                        }
                    }
                }
                // Watched while devices are being checked, a minute at least; then the last checks end.
                val probing = System.currentTimeMillis()
                while (discovery.isActive && (pending.get() > 0 || System.currentTimeMillis() - probing < MinWatchMs)) delay(500)
                discovery.cancel()
                queue.close()
                workers.joinAll()
            }
            lookUpCves()
        }
    }

    /** The known flaws of every product found, from the NVD; then the audit is done. */
    private suspend fun lookUpCves() {
        phase = Phase.Cves
        val products = reports.flatMap { it.products }.filter { it.lookable }.distinctBy { it.key }
        cvesTotal = products.size
        for (p in products) {
            val list = Nvd.lookup(p)
            vulns[p.key] = ProductVulns(p, list.orEmpty(), failed = list == null)
            if (list == null) nvdFailed = true
            cvesDone++
        }
        durationMs = System.currentTimeMillis() - t0
        phase = Phase.Done
    }

    /** One device mode: the sweep fills the list, then keeps watching for devices waking up until one is tapped. */
    private suspend fun listDevices(hosts: List<String>, ip: String, conn: WifiConnection) {
        scanner.scan(hosts, ip, conn.gateway, watchMs = MaxWatchMs).collect { p ->
            scanned = p.scanned
            p.devices.filter { !it.isSelf }.forEach { d ->
                val i = reports.indexOfFirst { it.ip == d.ip }
                if (i < 0) reports.add(DeviceReport(d)) else if (reports[i].device != d) reports[i] = reports[i].copy(device = d)
            }
            if (p.done && phase == Phase.Discover) phase = Phase.Pick
        }
        // the watch is over: still waiting for the user's choice
        if (phase == Phase.Discover) phase = Phase.Pick
    }

    /** The device the user tapped in one device mode: only it is checked (ports, UPnP, then its flaws). */
    fun pick(ipOf: String) {
        if (!picking) return
        val chosen = reports.firstOrNull { it.ip == ipOf } ?: return
        job?.cancel()
        reports.clear(); reports.add(DeviceReport(chosen.device))
        portProgress.clear()
        phase = Phase.Probe
        val gateway = lastConn?.gateway
        job = scope.launch {
            val replies: List<SsdpReply> = Ssdp.search(listOf(Ssdp.ALL), 3500)
            val forwards = gateway?.let { gw -> kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { com.allnetworktools.data.net.UpnpMappings.list(gw, replies) } }.orEmpty()
            val r = DeviceAuditor.audit(chosen.device, replies, forwards) { f -> scope.launch { portProgress[ipOf] = f } }
            reports.clear(); reports.add(r)
            lookUpCves()
        }
    }

    fun stop() {
        job?.cancel()
        job = null
        // a choice never made leaves nothing audited
        if (picking) reports.clear()
        phase = if (reports.isEmpty()) Phase.Idle else Phase.Done
    }

    internal fun setPickingForTest(r: List<DeviceReport>, net: String) {
        reports.clear(); reports.addAll(r); subnet = net; single = true; scanned = 254; total = 254
        phase = Phase.Pick
    }

    internal fun setForTest(r: List<DeviceReport>, v: Map<String, ProductVulns>, net: String) {
        reports.clear(); reports.addAll(r)
        vulns.clear(); vulns.putAll(v)
        subnet = net
        durationMs = 94_000
        phase = Phase.Done
    }
}

@Composable
internal fun severityColor(s: Severity): Color = when (s) {
    Severity.Critical -> cs.error
    Severity.High -> AntTheme.net.poor
    Severity.Medium -> AntTheme.net.fair
    Severity.Low -> AntTheme.accent.accent
    Severity.Unknown -> cs.onSurfaceVariant
}

private fun severityLabel(s: Severity) = when (s) {
    Severity.Critical -> S(R.string.da_sev_critical)
    Severity.High -> S(R.string.da_sev_high)
    Severity.Medium -> S(R.string.da_sev_medium)
    Severity.Low -> S(R.string.da_sev_low)
    Severity.Unknown -> "—"
}

@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
fun DeviceAuditTool(c: DeviceAuditController, conn: WifiConnection?, onDevice: (String) -> Unit) {
    val haptics = AntTheme.haptics
    // "Start" asks first: every device, or one to choose from the list (issue 37)
    var asking by androidx.compose.runtime.remember { mutableStateOf(false) }
    val start = { asking = true }
    if (asking) ScopeDialog(onDismiss = { asking = false }) { one -> asking = false; haptics.confirm(); c.start(conn, one) }
    val counted = c.reports.flatMap { it.counted(c.vulns) }
    val flaws = counted.size
    val confirmed = counted.count { it.second.verdict == CveVerdict.Confirmed }
    val exploited = counted.count { it.first.kev }
    val risky = c.reports.count { it.done && it.risk(c.vulns) == CheckLevel.Bad }
    val ports = c.reports.sumOf { it.openPorts.size }
    if (c.phase == DeviceAuditController.Phase.NoWifi || (conn == null && !c.running && c.reports.isEmpty())) {
        PageColumn { ToolEmpty(Sym.WifiOff, S(R.string.no_wi_fi), S(R.string.connect_to_a_wi_fi_network_2), null) }
        return
    }
    val wide = wideScreen
    val notes: @Composable () -> Unit = {
        NoteCard(S(R.string.da_verify_note))
        NoteCard(S(R.string.da_note))
    }
    // From the start of the audit, not from the first device found: the page keeps its shape while it runs.
    PagePanes(hasRight = !wide || c.phase != DeviceAuditController.Phase.Idle || c.reports.isNotEmpty(), left = {
        HeroCard {
            if (c.picking) {
                Text(S(R.string.da_pick_title), style = gs(24, 30, 500))
                Text(S(R.string.da_pick_body), Modifier.padding(top = 6.dp), style = rf(14, 20))
                Text(listOf(P(R.plurals.p_n_devices, c.reports.size, c.reports.size), c.subnet).joinToString(" · "), Modifier.padding(top = 8.dp), style = rf(14, 20))
                if (c.phase == DeviceAuditController.Phase.Discover) {
                    ProgressBar(c.scanned / c.total.toFloat().coerceAtLeast(1f), Modifier.padding(top = 14.dp), track = cs.surface)
                    Text("${S(R.string.da_phase_discover)} · ${c.scanned} / ${c.total}", Modifier.padding(top = 8.dp), style = mono(12, 16))
                }
            } else if (c.phase == DeviceAuditController.Phase.Idle) {
                Text(S(R.string.da_intro_title), style = gs(24, 30, 500))
                Text(S(R.string.da_intro_body, conn?.ssid ?: S(R.string.your_network_3)), Modifier.padding(top = 6.dp), style = rf(14, 20))
            } else {
                Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    com.allnetworktools.ui.components.RollingText("$flaws", style = gs(56, 60, 500, -1.5f, tnum = true), color = if (flaws > 0) AntTheme.net.poor else cs.onSurface)
                    Text(P(R.plurals.p_da_known_flaws, flaws), Modifier.padding(bottom = 8.dp), style = rf(18, 24, 500))
                }
                Text(
                    listOf(P(R.plurals.p_n_devices, c.reports.size, c.reports.size), P(R.plurals.p_da_open_ports, ports, ports), c.subnet).joinToString(" · "),
                    style = rf(14, 20),
                )
                if (c.running) {
                    val (done, all, text) = when (c.phase) {
                        DeviceAuditController.Phase.Discover -> Triple(c.scanned, c.total, S(R.string.da_phase_discover))
                        DeviceAuditController.Phase.Probe -> c.reports.count { it.done }.let { Triple(it, c.reports.size, S(R.string.da_phase_probe)) }
                        else -> Triple(c.cvesDone, c.cvesTotal, S(R.string.da_phase_cves))
                    }
                    // While ports are checked, the devices half done count for their share.
                    val partial = if (c.phase == DeviceAuditController.Phase.Probe) c.reports.filter { !it.done }.sumOf { (c.portProgress[it.ip] ?: 0f).toDouble() * 0.9 }.toFloat() else 0f
                    ProgressBar((done + partial) / all.toFloat().coerceAtLeast(1f), Modifier.padding(top = 14.dp), track = cs.surface)
                    Text("$text · $done / $all", Modifier.padding(top = 8.dp), style = mono(12, 16))
                }
                androidx.compose.foundation.layout.FlowRow(Modifier.padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (confirmed > 0) HeroChip(P(R.plurals.p_da_confirmed, confirmed, confirmed), cs.error)
                    if (exploited > 0) HeroChip(P(R.plurals.p_da_exploited, exploited, exploited), cs.error)
                    if (c.phase == DeviceAuditController.Phase.Done) HeroChip(if (risky == 0) S(R.string.no_risk) else P(R.plurals.p_da_risky_devices, risky, risky), if (risky == 0) AntTheme.net.good else cs.error)
                }
            }
            val b = when {
                c.running -> ToolButton(S(R.string.stop), Sym.Stop, BtnKind.Outline) { c.stop() }
                c.phase == DeviceAuditController.Phase.Idle -> ToolButton(S(R.string.da_start), Sym.PlayArrow, BtnKind.Big, start)
                else -> ToolButton(S(R.string.da_restart), Sym.Refresh, BtnKind.Outline, start)
            }
            ToolButtons(b, modifier = Modifier.padding(top = 16.dp))
        }
        if (c.phase == DeviceAuditController.Phase.Idle) NoteCard(S(R.string.da_attacks_note))
        if (c.nvdFailed) NoteCard(S(R.string.da_nvd_failed))
        if (c.phase == DeviceAuditController.Phase.Done && c.reports.isNotEmpty()) {
            val actions = LocalActions.current
            ToolButtons(
                ToolButton(S(R.string.pdf_export), Sym.Description, BtnKind.Outline) {
                    val blocks = com.allnetworktools.data.AuditReport.devices(c.reports.toList(), c.vulns.toMap(), c.subnet)
                    actions.saveFile("devices-audit-${com.allnetworktools.util.Export.stamp(System.currentTimeMillis())}.pdf", "application/pdf") { com.allnetworktools.data.AuditReport.pdf(blocks) }
                },
            )
        }
        if (wide) notes()
    }, right = {
        if (c.reports.isNotEmpty()) {
            val list = c.reports.sortedWith(compareBy<DeviceReport>({ !it.done }, { it.risk(c.vulns).ordinal }, { -it.cveCount(c.vulns) }, { it.device.order }))
            SectionCard(padding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 4.dp)) {
                list.forEachIndexed { i, r ->
                    key(r.ip) {
                        if (i > 0) Hairline()
                            DeviceRow(r, c) { if (c.picking) { haptics.confirm(); c.pick(r.ip) } else onDevice(r.ip) }
                    }
                }
            }
        } else if (c.phase == DeviceAuditController.Phase.Done) {
            ToolEmpty(Sym.DevicesOther, S(R.string.no_other_device), S(R.string.only_this_device_answers_the_network), S(R.string.da_restart), start)
        }
        if (!wide) notes()
    })
}

@Composable
private fun DeviceRow(r: DeviceReport, c: DeviceAuditController, onClick: () -> Unit) {
    val (icon, type, _) = r.device.kind
    val risk = r.risk(c.vulns)
    val n = r.cveCount(c.vulns)
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable(enabled = r.done || c.picking, onClick = onClick).padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        LeadingIcon(icon, AntTheme.accent.container, AntTheme.accent.onContainer, 40.dp, RoundedCornerShape(12.dp), 22.dp)
        Column(Modifier.weight(1f)) {
            Text(r.name, style = rf(15, 20, 600), maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(listOfNotNull(r.ip, if (r.device.silent) S(R.string.lan_silent) else r.model ?: type).joinToString(" · "), style = rf(12, 16, tnum = true), color = cs.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (r.done) {
                Text(
                    listOfNotNull(
                        P(R.plurals.p_da_open_ports, r.openPorts.size, r.openPorts.size),
                        if (n > 0) P(R.plurals.p_da_flaws_short, n, n) else null,
                    ).joinToString(" · "),
                    style = rf(12, 16, tnum = true), color = cs.onSurfaceVariant,
                )
            }
        }
        if (c.picking) {
            Symbol(Sym.ChevronRight, size = 20.dp, tint = cs.onSurfaceVariant)
        } else if (!r.done) {
            val pct = c.portProgress[r.ip]?.let { java.text.NumberFormat.getPercentInstance().format(it.coerceIn(0f, 0.99f).toDouble()) }
            Text(listOfNotNull(S(R.string.da_checking), pct).joinToString(" "), style = rf(12, 16, 600, tnum = true), color = AntTheme.net.fair)
        } else {
            val col = levelColor(risk)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Box(Modifier.size(8.dp).clip(CircleShape).background(col))
                Text(risk.label, style = rf(13, 18, 600), color = col)
            }
        }
    }
}

@Composable
fun DeviceAuditDetail(c: DeviceAuditController, ip: String?) {
    val r = c.report(ip)
    if (r == null) {
        PageColumn { ToolEmpty(Sym.DevicesOther, S(R.string.da_title), S(R.string.da_detail_gone), null) }
        return
    }
    val wide = wideScreen
    val (icon, type, _) = r.device.kind
    val findings = r.findings
    PagePanes(hasRight = !wide || findings.isNotEmpty() || r.openPorts.isNotEmpty() || r.services.isNotEmpty() || r.products.any { it.lookable }, left = {
        HeroCard {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                LeadingIcon(icon, cs.surface, AntTheme.accent.accent, 48.dp, RoundedCornerShape(14.dp), 26.dp)
                Column(Modifier.weight(1f)) {
                    Text(r.name, style = gs(24, 30, 500), maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Text(r.ip, style = rf(14, 20, tnum = true))
                }
            }
            val risk = r.risk(c.vulns)
            Row(Modifier.padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                HeroChip(risk.label, levelColor(risk))
                val n = r.cveCount(c.vulns)
                if (n > 0) HeroChip(P(R.plurals.p_da_flaws_short, n, n), AntTheme.net.poor)
            }
        }
        SectionCard(padding = PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 4.dp)) {
            Text(S(R.string.identity), Modifier.padding(bottom = 4.dp), style = rf(14, 20, 600), color = AntTheme.accent.accent)
            listOfNotNull(
                S(R.string.type) to type,
                r.maker?.let { S(R.string.manufacturer) to it },
                r.model?.let { S(R.string.model) to it },
                r.system?.let { S(R.string.system) to it },
                (r.device.mdnsName ?: r.device.hostname)?.let { S(R.string.da_hostname) to it },
                "IP" to r.ip,
            ).forEach { (k, v) -> InfoRow(k, v) }
        }
        if (wide) NoteCard(S(R.string.da_note))
    }, right = {
        if (findings.isNotEmpty()) CheckList(S(R.string.da_findings), findings)
        if (r.openPorts.isNotEmpty()) {
            SectionCard(padding = PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 8.dp)) {
                Text(S(R.string.open_ports), Modifier.padding(bottom = 4.dp), style = rf(14, 20, 600), color = AntTheme.accent.accent)
                r.openPorts.forEachIndexed { i, s ->
                    if (i > 0) Hairline()
                    Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text("${s.port}", Modifier.padding(top = 1.dp), style = mono(13, 18, 600), color = AntTheme.accent.accent)
                        Column(Modifier.weight(1f)) {
                            Text(s.products.joinToString(", ") { it.display }.ifEmpty { s.service }, style = rf(14, 20, 600))
                            s.banner?.let { Text(it, style = mono(11, 15), color = cs.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis) }
                        }
                    }
                }
            }
        }
        r.products.filter { it.lookable }.forEach { p ->
            key(p.key) { ProductCard(c.vulns[p.key], p, r.facts, c.running) }
        }
        if (r.products.none { it.lookable } && r.services.isNotEmpty()) NoteCard(S(R.string.da_no_version))
        if (!wide) NoteCard(S(R.string.da_note))
    })
}

@Composable
private fun verdictColor(v: CveVerdict): Color = when (v) {
    CveVerdict.Confirmed -> cs.error
    CveVerdict.ToCheck -> AntTheme.net.fair
    CveVerdict.NotApplicable -> AntTheme.net.good
}

private fun verdictLabel(v: CveVerdict) = when (v) {
    CveVerdict.Confirmed -> S(R.string.da_v_confirmed)
    CveVerdict.ToCheck -> S(R.string.da_v_to_check)
    CveVerdict.NotApplicable -> S(R.string.da_v_not_applicable)
}

private fun reasonText(r: Reason) = when (r) {
    Reason.CheckedVulnerable -> S(R.string.da_r_checked_vulnerable)
    Reason.CheckedSafe -> S(R.string.da_r_checked_safe)
    Reason.Version -> S(R.string.da_r_version)
    Reason.Distro -> S(R.string.da_r_distro)
    Reason.Configuration -> S(R.string.da_r_config)
    Reason.Local -> S(R.string.da_r_local)
    Reason.Client -> S(R.string.da_r_client)
    Reason.Firmware -> S(R.string.da_r_firmware)
}

@Composable
internal fun ProductCard(v: ProductVulns?, p: com.allnetworktools.data.net.Product, facts: DeviceFacts, running: Boolean) {
    val actions = LocalActions.current
    var all by remember { mutableStateOf(false) }
    var showIgnored by remember { mutableStateOf(false) }
    val counted = v?.let { Applicability.counted(it, facts) }.orEmpty()
    val ignored = v?.let { Applicability.ignored(it, facts) }.orEmpty()
    SectionCard(padding = PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(p.display, Modifier.weight(1f), style = rf(15, 20, 600), color = AntTheme.accent.accent, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (counted.isNotEmpty()) {
                val worst = counted.minOf { it.first.severity.ordinal }.let { Severity.entries[it] }
                Box(Modifier.size(8.dp).clip(CircleShape).background(severityColor(worst)))
                Text(severityLabel(worst), style = rf(13, 18, 600), color = severityColor(worst))
            }
        }
        when {
            v == null -> Text(if (running) S(R.string.da_cve_pending) else S(R.string.da_cve_failed), Modifier.padding(vertical = 8.dp), style = rf(13, 18), color = cs.onSurfaceVariant)
            v.failed -> Text(S(R.string.da_cve_failed), Modifier.padding(vertical = 8.dp), style = rf(13, 18), color = cs.onSurfaceVariant)
            counted.isEmpty() -> Text(S(R.string.da_no_cve), Modifier.padding(vertical = 8.dp), style = rf(13, 18), color = AntTheme.net.good)
            else -> {
                val confirmed = counted.count { it.second.verdict == CveVerdict.Confirmed }
                val toCheck = counted.size - confirmed
                val exploited = counted.count { it.first.kev }
                Text(
                    listOfNotNull(
                        if (confirmed > 0) P(R.plurals.p_da_confirmed, confirmed, confirmed) else null,
                        if (toCheck > 0) P(R.plurals.p_da_to_check, toCheck, toCheck) else null,
                        if (exploited > 0) P(R.plurals.p_da_exploited, exploited, exploited) else null,
                    ).joinToString(" · "),
                    Modifier.padding(top = 2.dp), style = rf(13, 18), color = cs.onSurfaceVariant,
                )
                val fixed = Applicability.fixedIn(counted.map { it.first })
                val after = fixed?.startsWith("> ") == true
                val ver = fixed?.removePrefix("> ")
                val fix = when {
                    p.firmware -> S(R.string.da_fix_device_firmware, p.label) + (ver?.let { " " + S(if (after) R.string.da_fixed_after else R.string.da_fixed_from, it) } ?: "")
                    p.embedded -> S(R.string.da_fix_firmware, p.label) + (ver?.let { " " + S(if (after) R.string.da_fixed_after else R.string.da_fixed_from, it) } ?: "")
                    ver != null -> S(if (after) R.string.da_fix_update_after else R.string.da_fix_update, p.label, ver)
                    else -> S(R.string.da_fix_latest, p.label)
                }
                Row(Modifier.padding(top = 8.dp, bottom = 4.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    com.allnetworktools.ui.components.Symbol(Sym.Handyman, size = 16.dp, tint = AntTheme.accent.accent)
                    Text(fix, style = rf(13, 18, 500), color = AntTheme.accent.accent)
                }
                val shown = if (all) counted else counted.take(8)
                shown.forEach { (cve, a) ->
                    key(cve.id) {
                        Hairline()
                        CveRow(cve, a) { actions.openUrl(cve.url) }
                    }
                }
                if (counted.size > 8 && !all) {
                    Hairline()
                    Text(
                        S(R.string.da_show_all, counted.size),
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).clickable { all = true }.padding(vertical = 12.dp),
                        style = rf(14, 20, 600), color = AntTheme.accent.accent,
                    )
                }
            }
        }
        if (ignored.isNotEmpty()) {
            Hairline()
            Text(
                P(R.plurals.p_da_not_applicable, ignored.size, ignored.size) + if (showIgnored) "  ▴" else "  ▾",
                Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).clickable { showIgnored = !showIgnored }.padding(vertical = 12.dp),
                style = rf(13, 18, 600), color = cs.onSurfaceVariant,
            )
            if (showIgnored) ignored.forEach { (cve, a) ->
                key("n" + cve.id) {
                    Hairline()
                    CveRow(cve, a) { actions.openUrl(cve.url) }
                }
            }
        }
    }
}

@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun CveRow(cve: Cve, a: Assessment, onOpen: () -> Unit) {
    var open by remember { mutableStateOf(false) }
    val col = severityColor(cve.severity)
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).clickable { open = !open }.padding(vertical = 10.dp)) {
        androidx.compose.foundation.layout.FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(cve.id, style = mono(13, 18, 600))
            val vc = verdictColor(a.verdict)
            Box(Modifier.clip(RoundedCornerShape(6.dp)).background(vc.copy(alpha = 0.16f)).padding(horizontal = 6.dp, vertical = 1.dp)) {
                Text(verdictLabel(a.verdict), style = rf(11, 16, 600), color = vc)
            }
            Box(Modifier.clip(RoundedCornerShape(6.dp)).background(col.copy(alpha = 0.16f)).padding(horizontal = 6.dp, vertical = 1.dp)) {
                Text(listOfNotNull(cve.score?.let { "%.1f".format(java.util.Locale.ROOT, it) }, severityLabel(cve.severity)).joinToString(" "), style = rf(11, 16, 600, tnum = true), color = col)
            }
            if (cve.kev) {
                Box(Modifier.clip(RoundedCornerShape(6.dp)).background(cs.error.copy(alpha = 0.16f)).padding(horizontal = 6.dp, vertical = 1.dp)) {
                    Text(S(R.string.da_kev), style = rf(11, 16, 600), color = cs.error)
                }
            }
        }
        Text(reasonText(a.reason), Modifier.padding(top = 4.dp), style = rf(12, 16, 500), color = verdictColor(a.verdict))
        Text(cve.summary, Modifier.padding(top = 2.dp), style = rf(13, 18), color = cs.onSurfaceVariant, maxLines = if (open) Int.MAX_VALUE else 3, overflow = TextOverflow.Ellipsis)
        if (open) {
            cve.fixedIn?.let { f -> Text(if (f.startsWith("> ")) S(R.string.da_cve_fixed_after, f.removePrefix("> ")) else S(R.string.da_cve_fixed, f), Modifier.padding(top = 4.dp), style = rf(12, 16, 600), color = AntTheme.net.good) }
            Text(
                S(R.string.da_open_nvd),
                Modifier.padding(top = 6.dp).clip(RoundedCornerShape(6.dp)).clickable(onClick = onOpen).padding(vertical = 4.dp),
                style = rf(13, 18, 600), color = AntTheme.accent.accent,
            )
        }
    }
}

/** What to audit: every device found, or one to pick from the list once the network is swept. */
@Composable
private fun ScopeDialog(onDismiss: () -> Unit, onChoose: (Boolean) -> Unit) {
    androidx.compose.material3.AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(S(R.string.da_scope_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                ScopeChoice(Sym.DevicesOther, S(R.string.da_scope_all), S(R.string.da_scope_all_body)) { onChoose(false) }
                ScopeChoice(Sym.Devices, S(R.string.da_scope_one), S(R.string.da_scope_one_body)) { onChoose(true) }
            }
        },
        confirmButton = {},
        dismissButton = { androidx.compose.material3.TextButton(onDismiss) { Text(S(R.string.cancel)) } },
    )
}

@Composable
private fun ScopeChoice(icon: String, title: String, body: String, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(cs.surfaceContainerHigh).clickable(onClick = onClick).padding(12.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        LeadingIcon(icon, AntTheme.accent.container, AntTheme.accent.onContainer, 40.dp, RoundedCornerShape(12.dp), 22.dp)
        Column(Modifier.weight(1f)) {
            Text(title, style = rf(15, 20, 600))
            Text(body, style = rf(13, 18), color = cs.onSurfaceVariant)
        }
    }
}
