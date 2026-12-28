package com.allnetworktools.ui.pages.wifi

import com.allnetworktools.util.P
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.allnetworktools.data.WifiConnection
import com.allnetworktools.data.net.LanCategory
import com.allnetworktools.data.net.LanDevice
import com.allnetworktools.data.net.LanScanner
import com.allnetworktools.data.net.subnetHosts
import com.allnetworktools.data.net.subnetLabel
import com.allnetworktools.data.net.LanTarget
import com.allnetworktools.ui.components.AntFilterChip
import com.allnetworktools.ui.components.LeadingIcon
import com.allnetworktools.ui.components.Symbol
import com.allnetworktools.ui.components.groupShape
import com.allnetworktools.ui.components.rise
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
import com.allnetworktools.ui.tools.HeroMetric
import com.allnetworktools.ui.tools.Phase
import com.allnetworktools.ui.tools.ProgressBar
import com.allnetworktools.ui.tools.ToolButton
import com.allnetworktools.ui.tools.ToolButtons
import com.allnetworktools.ui.tools.ToolEmpty
import com.allnetworktools.ui.tools.ToolError
import com.allnetworktools.ui.tools.active
import com.allnetworktools.ui.tools.mono
import com.allnetworktools.util.fmt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import com.allnetworktools.R
import com.allnetworktools.util.S

/** How long the network is still watched after a scan, for the devices that wake up (a phone asleep). */
private const val WatchMs = 3 * 60_000L

class LanController(private val scope: CoroutineScope, private val scanner: LanScanner) {
    var phase by mutableStateOf(Phase.Idle)
    var scanned by mutableIntStateOf(0)
    var total by mutableIntStateOf(254)
    var filter by mutableStateOf<LanCategory?>(null)
    var subnet by mutableStateOf("")
    /** The network typed by the user (double NAT…), or null for the Wi-Fi's own; kept while the app runs. */
    var target by mutableStateOf<LanTarget?>(null)
    var startedAt by mutableLongStateOf(0L)
    var durationMs by mutableLongStateOf(0L)
    /** Still watching, after the scan, for devices that wake up. */
    var watching by mutableStateOf(false)
    val devices = mutableStateListOf<LanDevice>()
    private var job: Job? = null

    fun device(ip: String) = devices.firstOrNull { it.ip == ip }

    fun start(conn: WifiConnection?) {
        job?.cancel()
        val ip = conn?.ipv4
        if (ip == null) {
            phase = Phase.Error; return
        }
        val t = target
        val prefix = conn.prefix ?: 24
        val hosts = t?.hosts ?: subnetHosts(ip, prefix)
        subnet = t?.label ?: subnetLabel(ip, prefix)
        // The Wi-Fi's gateway is only marked when it lies in the network scanned.
        val gateway = conn.gateway?.takeIf { t == null || t.contains(it) }
        devices.clear(); scanned = 0; total = hosts.size; filter = null
        phase = Phase.Running
        startedAt = System.currentTimeMillis()
        job = scope.launch {
            try {
                scanner.scan(hosts, ip, gateway, typed = t != null, watchMs = WatchMs).collect { p ->
                    scanned = p.scanned
                    devices.clear(); devices.addAll(p.devices)
                    watching = p.watching
                    val others = devices.count { !it.isSelf }
                    if (p.done && phase == Phase.Running) {
                        durationMs = System.currentTimeMillis() - startedAt
                        phase = if (others == 0) Phase.Empty else Phase.Results
                    } else if (phase == Phase.Empty && others > 0) {
                        // A device woke up after the scan.
                        phase = Phase.Results
                    }
                }
            } finally {
                watching = false
            }
        }
    }

    fun stop() {
        job?.cancel()
        watching = false
        if (phase != Phase.Running) return
        durationMs = System.currentTimeMillis() - startedAt
        phase = if (devices.isEmpty()) Phase.Idle else Phase.Results
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun LanTool(c: LanController, conn: WifiConnection?, onDevice: (String) -> Unit) {
    val haptics = AntTheme.haptics
    val acc = AntTheme.accent
    LaunchedEffect(c.phase) { if (c.phase == Phase.Results) haptics.confirm() }
    val start = { haptics.confirm(); c.start(conn) }
    if (c.phase != Phase.Running) TopBarAction(Sym.Refresh, start)
    val wifiSubnet = conn?.ipv4?.let { subnetLabel(it, conn.prefix) }
    val subnet = c.target?.label ?: c.subnet.ifEmpty { wifiSubnet ?: "—" }
    var editTarget by remember { mutableStateOf(false) }
    PagePanes(
        hasRight = c.phase.active || c.phase == Phase.Empty,
        left = {
            if (c.phase == Phase.Error) {
                ToolError(Sym.WifiOff, S(R.string.no_local_network), S(R.string.connect_to_a_wi_fi_network_2), S(R.string.retry), start)
            }
            HeroCard {
                Row(verticalAlignment = Alignment.Top) {
                    // A tap on the network chooses another one to scan (behind a second router, for instance).
                    val editLabel = S(R.string.lan_target_edit)
                    Column(
                        Modifier.weight(1f)
                            .clickable(enabled = c.phase != Phase.Running, onClickLabel = editLabel, role = androidx.compose.ui.semantics.Role.Button) { editTarget = true },
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(subnet, Modifier.weight(1f, fill = false), style = gs(26, 32, 500), maxLines = 1, overflow = TextOverflow.Ellipsis)
                            if (c.phase != Phase.Running) Symbol(Sym.Edit, size = 20.dp, tint = acc.accent)
                        }
                        Text(
                            (if (c.target != null) listOfNotNull(S(R.string.lan_target_custom), conn?.ssid?.let { S(R.string.lan_target_via, it) })
                            else listOfNotNull(conn?.ssid, conn?.gateway?.let { S(R.string.gateway_2, it) })).joinToString(" · ").ifEmpty { S(R.string.local_network) },
                            Modifier.graphicsLayer { alpha = 0.85f }, style = rf(13, 18),
                        )
                    }
                    Symbol(Sym.Lan, size = 28.dp, filled = true, tint = acc.accent)
                }
                when (c.phase) {
                    Phase.Running -> {
                        Row(Modifier.padding(top = 18.dp), verticalAlignment = Alignment.Bottom) {
                            HeroMetric(c.scanned.toString(), "/ ${c.total}", 52)
                            Box(Modifier.weight(1f))
                            Text(S(R.string.found_2, c.devices.size), Modifier.padding(bottom = 8.dp), style = rf(13, 18, 600))
                        }
                        ProgressBar(c.scanned / c.total.toFloat().coerceAtLeast(1f), Modifier.padding(top = 10.dp), track = cs.surface)
                        Text(S(R.string.icmp_tcp_probes_mdns_listening), Modifier.padding(top = 8.dp).graphicsLayer { alpha = 0.85f }, style = mono(12, 16))
                    }
                    Phase.Results -> {
                        HeroMetric(c.devices.size.toString(), P(R.plurals.p_devices, c.devices.size), 52, Modifier.padding(top = 18.dp))
                        Text(S(R.string.scan_finished_in_s_icmp_tcp, fmt(c.durationMs / 1000f, 1)), Modifier.graphicsLayer { alpha = 0.85f }, style = rf(13, 18))
                        if (c.watching) Row(Modifier.padding(top = 12.dp)) { HeroChip(S(R.string.lan_watching), AntTheme.net.good, blink = true) }
                    }
                    else -> {
                        FlowRow(Modifier.padding(top = 16.dp), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            listOf("ICMP", "TCP", "mDNS", "SSDP", "WS-Discovery", "NetBIOS", S(R.string.reverse_dns)).forEach {
                                Box(Modifier.height(28.dp).clip(RoundedCornerShape(8.dp)).background(cs.surface).padding(horizontal = 10.dp), contentAlignment = Alignment.Center) {
                                    Text(it, style = rf(12, 16, 500), color = cs.onSurface)
                                }
                            }
                        }
                    }
                }
                val b = when (c.phase) {
                    Phase.Running -> ToolButton(S(R.string.stop), Sym.Stop, BtnKind.Outline) { c.stop() }
                    Phase.Results, Phase.Empty -> ToolButton(S(R.string.restart_the_scan), Sym.Refresh, BtnKind.Outline, start)
                    else -> ToolButton(S(R.string.start_the_scan), Sym.PlayArrow, BtnKind.Big, start)
                }
                ToolButtons(b, modifier = Modifier.padding(top = 16.dp))
            }
        },
        right = {
            if (c.phase == Phase.Results) {
                val cats = c.devices.map { it.kind.third }.distinct()
                Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    AntFilterChip(S(R.string.all), c.filter == null, { c.filter = null })
                    LanCategory.entries.filter { it in cats }.forEach { cat -> AntFilterChip(cat.label, c.filter == cat, { c.filter = cat }) }
                }
            }
            if (c.phase.active) {
                val list = c.devices.filter { c.filter == null || it.kind.third == c.filter }
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    list.forEachIndexed { i, d -> LanItem(d, if (c.phase == Phase.Running) 0 else i, i, list.size) { onDevice(d.ip) } }
                }
            }
            if (c.phase == Phase.Empty) {
                ToolEmpty(Sym.DevicesOther, S(R.string.no_other_device), S(R.string.only_this_device_answers_the_network), S(R.string.restart_the_scan), start)
            }
        },
    )
    if (editTarget) LanTargetDialog(c.target?.label ?: wifiSubnet.orEmpty(), wifiSubnet, custom = c.target != null, onDismiss = { editTarget = false }) { t ->
        editTarget = false
        c.target = t
        start()
    }
}

/** The network to scan: typed (address and prefix), or back to the Wi-Fi's own. */
@Composable
private fun LanTargetDialog(initial: String, wifiSubnet: String?, custom: Boolean, onDismiss: () -> Unit, onScan: (LanTarget?) -> Unit) {
    var text by remember { mutableStateOf(initial) }
    val target = LanTarget.parse(text).first
    val apply = { if (target != null) onScan(target) }
    androidx.compose.material3.AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(S(R.string.lan_target_title)) },
        text = { LanTargetForm(text, { text = it }, wifiSubnet.takeIf { custom }, onWifi = { onScan(null) }, onDone = apply) },
        confirmButton = { androidx.compose.material3.TextButton({ apply() }, enabled = target != null) { Text(S(R.string.lan_target_scan)) } },
        dismissButton = { androidx.compose.material3.TextButton(onDismiss) { Text(S(R.string.cancel)) } },
    )
}

/** The window's content: the field, what the text gives (addresses to scan, or what is wrong), the way back to the Wi-Fi's network. */
@Composable
internal fun LanTargetForm(text: String, onText: (String) -> Unit, backToWifi: String?, onWifi: () -> Unit, onDone: () -> Unit) {
    val (target, error) = LanTarget.parse(text)
    Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(S(R.string.lan_target_help), style = rf(14, 20), color = cs.onSurfaceVariant)
        com.allnetworktools.ui.tools.HostInputField(text, onText, S(R.string.lan_target_hint), Sym.Lan) { onDone() }
        val msg = when (error) {
            null -> target?.let { P(R.plurals.p_lan_target_count, it.hosts.size, it.hosts.size) }
            LanTarget.Error.Invalid -> S(R.string.lan_target_err_invalid)
            LanTarget.Error.TooLarge -> S(R.string.lan_target_err_large, LanTarget.MIN_PREFIX)
            LanTarget.Error.NotPrivate -> S(R.string.lan_target_err_private)
        }
        if (msg != null && text.isNotBlank()) Text(msg, style = rf(13, 18), color = if (error == null) cs.onSurfaceVariant else cs.error)
        if (backToWifi != null) AntFilterChip(S(R.string.lan_target_back_to_wifi, backToWifi), false, onWifi)
    }
}

@Composable
private fun LanItem(d: LanDevice, riseIndex: Int, index: Int, count: Int, onClick: () -> Unit) {
    val acc = AntTheme.accent
    val (icon, type, _) = d.kind
    Row(
        Modifier.rise(riseIndex).fillMaxWidth().clip(groupShape(index, count)).background(cs.surfaceContainerLow).clickable(onClick = onClick)
            .padding(start = 14.dp, end = 10.dp, top = 12.dp, bottom = 12.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        LeadingIcon(icon, acc.container, acc.onContainer, shape = RoundedCornerShape(14.dp))
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(d.name, Modifier.weight(1f, fill = false), style = rf(15, 20, 600), maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (d.isSelf) {
                    Box(Modifier.height(20.dp).clip(RoundedCornerShape(6.dp)).background(acc.accent).padding(horizontal = 6.dp), contentAlignment = Alignment.Center) {
                        Text(S(R.string.you).uppercase(), style = rf(10, 12, 700), color = acc.onAccent)
                    }
                }
            }
            Text(listOf(d.ip, if (d.silent) S(R.string.lan_silent) else type).joinToString(" · "), style = rf(12, 16), color = cs.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Column(horizontalAlignment = Alignment.End) {
            Text(if (d.isSelf || d.ms == null) "—" else fmt(d.ms), style = gs(16, 20, 500, tnum = true))
            Text("ms", style = rf(11, 14), color = cs.onSurfaceVariant)
        }
        Symbol(Sym.ChevronRight, size = 20.dp, tint = cs.onSurfaceVariant)
    }
}
