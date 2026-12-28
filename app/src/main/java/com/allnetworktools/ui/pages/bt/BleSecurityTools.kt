package com.allnetworktools.ui.pages.bt

import android.content.Context
import androidx.compose.foundation.background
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
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.allnetworktools.R
import com.allnetworktools.data.BleAddrKind
import com.allnetworktools.data.BleAudit
import com.allnetworktools.data.BleAuditReport
import com.allnetworktools.data.BleDevice
import com.allnetworktools.data.BleLeaks
import com.allnetworktools.data.BluetoothSnapshot
import com.allnetworktools.data.ClassicDevice
import com.allnetworktools.data.CheckLevel
import com.allnetworktools.data.GattAccess
import com.allnetworktools.data.GattChar
import com.allnetworktools.data.GattNames
import com.allnetworktools.data.OuiTable
import com.allnetworktools.data.SecCheck
import com.allnetworktools.data.net.DeviceFacts
import com.allnetworktools.data.net.Nvd
import com.allnetworktools.data.net.ProductVulns
import com.allnetworktools.ui.LocalActions
import com.allnetworktools.ui.components.Hairline
import com.allnetworktools.ui.components.InfoRow
import com.allnetworktools.ui.components.LeadingIcon
import com.allnetworktools.ui.components.NoteCard
import com.allnetworktools.ui.components.SectionCard
import com.allnetworktools.ui.components.wideScreen
import com.allnetworktools.ui.pages.PageColumn
import com.allnetworktools.ui.pages.PagePanes
import com.allnetworktools.ui.pages.wifi.CheckList
import com.allnetworktools.ui.pages.wifi.ProductCard
import com.allnetworktools.ui.pages.wifi.levelColor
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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The maker of an address prefix, for public addresses; the table loads once, on first use. */
private object Oui {
    @Volatile private var table: OuiTable? = null
    fun vendor(context: Context, address: String): String? =
        runCatching { (table ?: OuiTable.of(context.applicationContext).also { table = it }).vendor(address) }.getOrNull()
}

internal fun addrKindLabel(k: BleAddrKind) = S(
    when (k) {
        BleAddrKind.Public -> R.string.bta_kind_public
        BleAddrKind.Static -> R.string.bta_kind_static
        BleAddrKind.Resolvable -> R.string.bta_kind_private
        BleAddrKind.NonResolvable -> R.string.bta_kind_anonymous
        BleAddrKind.Unknown -> R.string.bta_kind_unknown
    },
)

/** When each device was first heard: a list kept in that order stays put instead of jumping as signals change. */
class FirstHeard {
    private val at = HashMap<String, Long>()

    fun <T> order(items: List<T>, key: (T) -> String): List<T> {
        val now = System.currentTimeMillis()
        // Only what is listed now is remembered: tags that change address every few minutes (or a spammer that makes
        // thousands up) would otherwise fill this map for as long as the app runs.
        val keys = items.mapTo(HashSet()) { key(it) }
        at.keys.retainAll(keys)
        items.forEach { at.getOrPut(key(it)) { now } }
        return items.sortedWith(compareBy<T>({ at[key(it)] }, { key(it) }))
    }
}

// ---- Bluetooth devices audit ------------------------------------------------------------------------

/** Audits the devices the user picks, one at a time (Android runs one GATT connection at a time well), then asks the NVD. */
class BleAuditController(private val context: Context?, private val scope: CoroutineScope) {
    val selected = mutableStateListOf<String>()
    val reports = mutableStateMapOf<String, BleAuditReport>()
    /** Rows keep the order devices were first heard in, so a checkbox does not move under the finger. */
    val order = FirstHeard()
    val vulns = mutableStateMapOf<String, ProductVulns>()
    var running by mutableStateOf(false)
        private set
    var current by mutableStateOf<String?>(null)
        private set
    var step by mutableStateOf<String?>(null)
        private set
    var done by mutableStateOf(0)
        private set
    var total by mutableStateOf(0)
        private set
    var nvdFailed by mutableStateOf(false)
        private set
    private var job: Job? = null

    fun toggle(address: String) {
        if (address in selected) selected.remove(address) else selected.add(address)
    }

    fun start(devices: List<BleDevice>, bonded: Set<String>) {
        val ctx = context ?: return
        val list = devices.filter { it.address in selected }
        if (list.isEmpty() || running) return
        running = true; done = 0; total = list.size; nvdFailed = false
        job = scope.launch {
            try {
                for (d in list) {
                    current = d.address
                    val vendor = withContext(Dispatchers.IO) { Oui.vendor(ctx, d.address) }
                    reports[d.address] = BleAudit.audit(ctx, d, vendor, d.address in bonded) { step = it }
                    selected.remove(d.address)
                    done++
                }
                current = null
                step = S(R.string.da_phase_cves)
                val products = reports.values.flatMap { it.products }.filter { it.lookable && it.key !in vulns }.distinctBy { it.key }
                for (p in products) {
                    val r = Nvd.lookup(p)
                    vulns[p.key] = ProductVulns(p, r.orEmpty(), failed = r == null)
                    if (r == null) nvdFailed = true
                }
            } finally {
                current = null; step = null; running = false
            }
        }
    }

    fun stop() {
        job?.cancel()
    }

    internal fun setForTest(r: List<BleAuditReport>, v: Map<String, ProductVulns> = emptyMap()) {
        reports.clear(); r.forEach { reports[it.address] = it }
        vulns.clear(); vulns.putAll(v)
    }
}

@Composable
fun BleAuditTool(c: BleAuditController, devices: List<BleDevice>, bt: BluetoothSnapshot, onOpen: (String) -> Unit) {
    val bonded = bt.bonded.map { it.address }.toSet()
    // The devices that take connections, in the order they were first heard; those already audited stay listed, in
    // their place.
    val connectable = devices.filter { it.connectable }
    val listed = c.order.order((c.reports.keys + connectable.map { it.address }).distinct()) { it }
    val fresh = listed.filter { it !in c.reports }.take(60).toSet()
    val rows = listed.filter { it in c.reports || it in fresh }
    val nearby = connectable.filter { it.address in fresh }
    val audited = c.reports.values.sortedBy { it.worst.ordinal }
    val risky = audited.count { it.worst == CheckLevel.Bad }
    PagePanes(left = {
        HeroCard {
            Text(S(R.string.bta_title), style = gs(24, 30, 500))
            if (audited.isEmpty() && !c.running) {
                Text(S(R.string.bta_intro), Modifier.padding(top = 6.dp), style = rf(14, 20))
            } else {
                Text(
                    listOf(P(R.plurals.p_bta_audited, audited.size, audited.size), P(R.plurals.p_da_risky_devices, risky, risky)).joinToString(" · "),
                    Modifier.padding(top = 6.dp), style = rf(14, 20),
                )
            }
            if (c.running) {
                ProgressBar(c.done / c.total.toFloat().coerceAtLeast(1f), Modifier.padding(top = 14.dp), track = cs.surface)
                val name = c.current?.let { a -> devices.firstOrNull { it.address == a }?.title ?: a }
                Text(listOfNotNull("${c.done} / ${c.total}", name, c.step).joinToString(" · "), Modifier.padding(top = 8.dp), style = mono(12, 16), maxLines = 2)
            } else if (audited.isNotEmpty()) {
                Row(Modifier.padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    HeroChip(if (risky == 0) S(R.string.no_risk) else P(R.plurals.p_da_risky_devices, risky, risky), if (risky == 0) AntTheme.net.good else cs.error)
                }
            }
            val n = c.selected.count { a -> nearby.any { it.address == a } }
            val b = when {
                c.running -> ToolButton(S(R.string.stop), Sym.Stop, BtnKind.Outline) { c.stop() }
                else -> ToolButton(P(R.plurals.p_bta_start, n, n), Sym.PlayArrow, if (n > 0) BtnKind.Big else BtnKind.Outline) { c.start(nearby, bonded) }
            }
            ToolButtons(b, modifier = Modifier.padding(top = 16.dp))
        }
        NoteCard(S(R.string.bta_note))
        if (c.nvdFailed) NoteCard(S(R.string.da_nvd_failed))
        if (!c.running && audited.isNotEmpty()) {
            val actions = LocalActions.current
            ToolButtons(
                ToolButton(S(R.string.pdf_export), Sym.Description, BtnKind.Outline) {
                    val blocks = com.allnetworktools.data.AuditReport.bluetooth(audited, c.vulns.toMap())
                    actions.saveFile("bluetooth-audit-${com.allnetworktools.util.Export.stamp(System.currentTimeMillis())}.pdf", "application/pdf") { com.allnetworktools.data.AuditReport.pdf(blocks) }
                },
            )
        }
    }, right = right@{
        if (rows.isEmpty()) {
            ToolEmpty(Sym.BluetoothSearching, S(R.string.bta_none_title), S(R.string.bta_none_body), null)
            return@right
        }
        val selectable = nearby.map { it.address }.filter { it !in c.reports }
        SectionCard(padding = PaddingValues(start = 16.dp, end = 8.dp, top = 12.dp, bottom = 4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(S(R.string.bta_devices), Modifier.weight(1f), style = rf(14, 20, 600), color = AntTheme.accent.accent)
                if (!c.running && selectable.isNotEmpty()) {
                    val all = selectable.all { it in c.selected }
                    Text(
                        S(if (all) R.string.bta_select_none else R.string.bta_select_all),
                        Modifier.clip(RoundedCornerShape(8.dp)).clickable { if (all) c.selected.clear() else selectable.forEach { if (it !in c.selected) c.selected.add(it) } }.padding(8.dp),
                        style = rf(13, 18, 600), color = AntTheme.accent.accent,
                    )
                }
            }
            rows.forEach { a ->
                key(a) {
                    Hairline()
                    val r = c.reports[a]
                    val d = devices.firstOrNull { it.address == a }
                    AuditRow(
                        title = d?.title ?: r?.title ?: a,
                        sub = listOfNotNull(a, (d?.rssi ?: r?.rssi)?.let { "$it dBm" }, if (a in bonded) S(R.string.bta_paired) else null).joinToString(" · "),
                        icon = d?.icon ?: Sym.Bluetooth,
                        report = r, checking = c.current == a, selected = a in c.selected, enabled = !c.running,
                        onClick = { if (r != null) onOpen(a) else if (!c.running) c.toggle(a) },
                    )
                }
            }
        }
    })
}

@Composable
private fun AuditRow(title: String, sub: String, icon: String, report: BleAuditReport?, checking: Boolean, selected: Boolean, enabled: Boolean, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable(enabled = enabled || report != null, onClick = onClick).padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        LeadingIcon(icon, AntTheme.accent.container, AntTheme.accent.onContainer, 40.dp, RoundedCornerShape(12.dp), 22.dp)
        Column(Modifier.weight(1f)) {
            Text(title, style = rf(15, 20, 600), maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(sub, style = rf(12, 16, tnum = true), color = cs.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        when {
            checking -> Text(S(R.string.da_checking), Modifier.padding(end = 8.dp), style = rf(12, 16, 600), color = AntTheme.net.fair)
            report != null -> {
                val col = if (report.connected) levelColor(report.worst) else cs.onSurfaceVariant
                Row(Modifier.padding(end = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Box(Modifier.size(8.dp).clip(CircleShape).background(col))
                    Text(if (report.connected) report.worst.label else S(R.string.bta_unreachable), style = rf(13, 18, 600), color = col)
                }
            }
            else -> Checkbox(checked = selected, onCheckedChange = { onClick() }, enabled = enabled)
        }
    }
}

private fun accessText(c: GattChar): String = listOfNotNull(
    when (c.read) {
        GattAccess.Open -> S(R.string.bta_read_open)
        GattAccess.Protected -> S(R.string.bta_read_protected)
        GattAccess.Failed -> S(R.string.bta_read_failed)
        GattAccess.NotTried -> null
    },
    when (c.write) {
        GattAccess.Open -> S(R.string.bta_write_open)
        GattAccess.Protected -> S(R.string.bta_write_protected)
        else -> null
    },
).joinToString(" · ")

private fun props(c: GattChar) = buildString {
    if (c.readable) append('R')
    if (c.writable) append('W')
    if (c.notifies) append('N')
}

@Composable
fun BleAuditDetail(c: BleAuditController, address: String?) {
    val r = address?.let { c.reports[it] }
    if (r == null) {
        PageColumn { ToolEmpty(Sym.Bluetooth, S(R.string.bta_none_title), S(R.string.bta_none_body), null) }
        return
    }
    val wide = wideScreen
    PagePanes(left = {
        HeroCard {
            Text(r.info.name ?: r.title, style = gs(24, 30, 500), maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(r.address, Modifier.padding(top = 4.dp), style = rf(14, 20, tnum = true))
            Row(Modifier.padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (r.connected) HeroChip(r.worst.label, levelColor(r.worst)) else HeroChip(S(R.string.bta_unreachable), cs.outline)
                if (r.bonded) HeroChip(S(R.string.bta_paired), AntTheme.accent.accent)
            }
        }
        SectionCard(padding = PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 4.dp)) {
            Text(S(R.string.identity), Modifier.padding(bottom = 4.dp), style = rf(14, 20, 600), color = AntTheme.accent.accent)
            listOfNotNull(
                S(R.string.address) to "${r.address} · ${addrKindLabel(r.addressKind)}",
                r.ouiVendor?.let { S(R.string.bta_address_maker) to it },
                r.info.manufacturer?.let { S(R.string.manufacturer) to it },
                r.info.model?.let { S(R.string.model) to it },
                r.info.firmware?.let { S(R.string.firmware_revision) to it },
                r.info.hardware?.let { S(R.string.hardware_revision) to it },
                r.info.software?.let { S(R.string.software_revision) to it },
                r.info.serial?.let { S(R.string.serial_number) to it },
                r.info.pnpVendor?.let { S(R.string.pnp_id) to "0x%04X · 0x%04X · %d".format(it, r.info.pnpProduct ?: 0, r.info.pnpVersion ?: 0) },
            ).forEach { (k, v) -> InfoRow(k, v) }
        }
        if (wide) NoteCard(S(R.string.bta_note))
    }, right = {
        CheckList(S(R.string.da_findings), r.findings)
        r.products.filter { it.lookable }.forEach { p -> key(p.key) { ProductCard(c.vulns[p.key], p, DeviceFacts(), c.running) } }
        if (r.chars.isNotEmpty()) {
            SectionCard(padding = PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 8.dp)) {
                Text(S(R.string.bta_services), Modifier.padding(bottom = 4.dp), style = rf(14, 20, 600), color = AntTheme.accent.accent)
                r.chars.groupBy { it.service }.forEach { (s, list) ->
                    Hairline()
                    val name = BleAudit.UpdateServices[s] ?: BleAudit.SerialServices[s] ?: GattNames.serviceName(s)
                    Text("$name · ${GattNames.short(s)}", Modifier.padding(top = 10.dp, bottom = 2.dp), style = rf(14, 20, 600))
                    list.forEach { ch ->
                        Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text(props(ch), Modifier.padding(top = 1.dp), style = mono(12, 16, 600), color = AntTheme.accent.accent)
                            Column(Modifier.weight(1f)) {
                                Text("${GattNames.charName(ch.uuid)} · ${GattNames.short(ch.uuid)}", style = rf(13, 18))
                                val access = accessText(ch)
                                if (access.isNotEmpty()) {
                                    val col = when {
                                        ch.write == GattAccess.Open -> cs.error
                                        ch.read == GattAccess.Protected || ch.write == GattAccess.Protected -> AntTheme.net.good
                                        else -> cs.onSurfaceVariant
                                    }
                                    Text(access, style = rf(12, 16, 600), color = col)
                                }
                                ch.value?.let { v -> Text(GattNames.decode(ch.uuid, v) ?: GattNames.hex(v), style = mono(11, 15), color = cs.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis) }
                            }
                        }
                    }
                }
            }
        }
        if (!wide) NoteCard(S(R.string.bta_note))
    })
}

// ---- identity leaks ---------------------------------------------------------------------------------

/**
 * What the identity leaks tool keeps while the app runs: the order devices were first heard in, and the Bluetooth
 * classic devices its searches found (searches run while the tool or one of its devices is on screen).
 */
class BleLeaksController(private val bluetooth: com.allnetworktools.data.BluetoothRepository?) {
    val order = FirstHeard()
    var classic by mutableStateOf(emptyList<ClassicDevice>())
        private set

    /** Searches for Bluetooth classic devices until cancelled; those found stay a minute after their last answer. */
    suspend fun watch() {
        val repo = bluetooth ?: return
        repo.classicScan().collect { list ->
            val now = android.os.SystemClock.elapsedRealtime()
            val merged = LinkedHashMap<String, ClassicDevice>()
            classic.forEach { merged[it.address] = it }
            list.forEach { d -> merged[d.address] = d.copy(firstSeen = merged[d.address]?.firstSeen ?: d.firstSeen) }
            classic = merged.values.filter { now - it.lastSeen <= ClassicKeepMs }
        }
    }

    internal fun setForTest(list: List<ClassicDevice>) {
        classic = list
    }

    private companion object {
        const val ClassicKeepMs = 60_000L
    }
}

/** A device heard nearby, over BLE or Bluetooth classic, with what it gives away. */
data class LeakingDevice(
    val address: String,
    val title: String,
    val icon: String,
    val name: String?,
    val rssi: Int?,
    /** Found by a Bluetooth classic search rather than heard over BLE. */
    val classic: Boolean,
    val leaks: List<SecCheck>,
    val mine: Boolean,
    val trackable: Boolean,
) {
    val worst: CheckLevel get() = leaks.filter { it.level != CheckLevel.Good }.minOfOrNull { it.level.ordinal }?.let { CheckLevel.entries[it] } ?: CheckLevel.Good
}

fun leakingDevices(context: Context?, devices: List<BleDevice>, classic: List<ClassicDevice>, bt: BluetoothSnapshot): List<LeakingDevice> {
    val bondedAddresses = bt.bonded.map { it.address }.toSet()
    // The BLE side of a headset often puts "LE-" before its name, under another address.
    fun plain(name: String) = name.lowercase().removePrefix("le-").removePrefix("le_").trim()
    fun names(b: com.allnetworktools.data.BondedDevice) = listOfNotNull(b.name, b.ownName).map(::plain)
    val bondedNames = bt.bonded.flatMap(::names).toSet()
    fun mine(address: String, name: String?) = address in bondedAddresses || name?.let(::plain) in bondedNames
    val ble = devices.map { d ->
        val vendor = context?.let { Oui.vendor(it, d.address) }
        val fixed = d.addressKind(vendor != null) in setOf(BleAddrKind.Public, BleAddrKind.Static)
        LeakingDevice(
            d.address, d.title, d.icon, d.name, d.rssi, classic = false, BleLeaks.device(d, vendor), mine(d.address, d.name),
            trackable = fixed || BleLeaks.nameIdentifier(d.name) != null,
        )
    }
    // A device in both lists (dual mode, same address) is shown once, as heard over BLE.
    val heard = devices.map { it.address }.toSet()
    val searched = classic.filter { it.address !in heard }.map { c ->
        val vendor = context?.let { Oui.vendor(it, c.address) }
        LeakingDevice(c.address, c.name ?: c.kind, c.icon, c.name, c.rssi, classic = true, BleLeaks.classic(c, vendor), mine(c.address, c.name), trackable = true)
    }
    // A paired device connected to this phone is nearby, though it may stop announcing itself.
    val known = (ble + searched).mapNotNull { it.name?.let(::plain) }.toSet()
    val connected = bt.connected.filter { it.address !in heard && searched.none { c -> c.address == it.address } && names(it).none { n -> n in known } }.map { b ->
        LeakingDevice(b.address, b.name, b.icon, b.ownName, null, classic = false, BleLeaks.paired(b), mine = true, trackable = BleLeaks.nameIdentifier(b.ownName) != null)
    }
    return (ble + searched + connected).filter { it.worst != CheckLevel.Good }
}

/** [c] keeps the order devices were first heard in and the Bluetooth classic devices found, while the app runs. */
@Composable
fun BleLeaksTool(devices: List<BleDevice>, bt: BluetoothSnapshot, c: BleLeaksController, onOpen: (String) -> Unit) {
    val context = androidx.compose.ui.platform.LocalContext.current
    androidx.compose.runtime.LaunchedEffect(Unit) { c.watch() }
    val classic = c.classic
    val list = c.order.order(androidx.compose.runtime.remember(devices, classic, bt) { leakingDevices(context, devices, classic, bt) }) { it.address }
    // The first names given away nearby, each counted once.
    val names = list.mapNotNull { it.name }.mapNotNull { BleLeaks.ownerName(it)?.name?.lowercase() }.distinct().size
    val trackable = list.count { it.trackable }
    val shown = list.count { it.classic }
    val wide = wideScreen
    PagePanes(left = {
        HeroCard {
            Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                com.allnetworktools.ui.components.RollingText(list.size.toString(), style = gs(56, 60, 500, -1.5f, tnum = true))
                Text(P(R.plurals.p_leak_devices, list.size), Modifier.padding(bottom = 8.dp), style = rf(18, 24, 500))
            }
            androidx.compose.foundation.layout.FlowRow(Modifier.padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                HeroChip(S(R.string.bluetooth_listening_in_progress), AntTheme.net.good, blink = true)
                if (names > 0) HeroChip(P(R.plurals.p_leak_names, names, names), cs.error)
                if (shown > 0) HeroChip(P(R.plurals.p_leak_visible, shown, shown), AntTheme.net.fair)
                if (trackable > 0) HeroChip(P(R.plurals.p_leak_trackable, trackable, trackable), AntTheme.net.fair)
            }
        }
        if (wide) NoteCard(S(R.string.leak_note))
    }, right = {
        val mine = list.filter { it.mine }
        val others = list.filter { !it.mine }
        if (mine.isNotEmpty()) LeakSection(S(R.string.leak_mine_section), mine, onOpen)
        if (others.isNotEmpty()) LeakSection(S(R.string.leak_nearby_section), others, onOpen)
        if (list.isEmpty()) ToolEmpty(Sym.VerifiedUser, S(R.string.leak_none_title), S(R.string.leak_none_body), null)
        if (!wide) NoteCard(S(R.string.leak_note))
    })
}

@Composable
private fun LeakSection(title: String, list: List<LeakingDevice>, onOpen: (String) -> Unit) {
    SectionCard(padding = PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 4.dp)) {
        Text(title, Modifier.padding(bottom = 4.dp), style = rf(14, 20, 600), color = AntTheme.accent.accent)
        list.forEach { l ->
            key(l.address) {
                Hairline()
                val top = l.leaks.first()
                val more = l.leaks.count { it.level != CheckLevel.Good } - 1
                Row(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable { onOpen(l.address) }.padding(vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    LeadingIcon(l.icon, AntTheme.accent.container, AntTheme.accent.onContainer, 40.dp, RoundedCornerShape(12.dp), 22.dp)
                    Column(Modifier.weight(1f)) {
                        Text(l.title, style = rf(15, 20, 600), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(
                            listOfNotNull(if (l.classic) S(R.string.classic) else null, top.title + if (more > 0) " · +$more" else "").joinToString(" · "),
                            style = rf(12, 16, 600), color = levelColor(top.level), maxLines = 1, overflow = TextOverflow.Ellipsis,
                        )
                    }
                    com.allnetworktools.ui.components.Symbol(Sym.ChevronRight, size = 22.dp, tint = cs.onSurfaceVariant)
                }
            }
        }
    }
}

/** One device of the leaks list: heard over BLE, or found by a Bluetooth classic search. */
@Composable
fun BleLeakDetail(devices: List<BleDevice>, bt: BluetoothSnapshot, c: BleLeaksController, address: String?) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val d = devices.firstOrNull { it.address == address }
    // The classic search only for a device it found: a BLE one needs none.
    androidx.compose.runtime.LaunchedEffect(d == null) { if (d == null) c.watch() }
    val classic = if (d == null) c.classic.firstOrNull { it.address == address } else null
    val paired = if (d == null && classic == null) bt.connected.firstOrNull { it.address == address } else null
    if (d == null && classic == null && paired == null) {
        PageColumn { ToolEmpty(Sym.PersonSearch, S(R.string.tracker_not_found), S(R.string.tracker_gone_body), null) }
        return
    }
    val vendor = androidx.compose.runtime.remember(address) { address?.let { Oui.vendor(context, it) } }
    val leaks = when { d != null -> BleLeaks.device(d, vendor); classic != null -> BleLeaks.classic(classic, vendor); else -> BleLeaks.paired(paired!!) }
    val title = d?.title ?: classic?.let { it.name ?: it.kind } ?: paired!!.name
    val icon = d?.icon ?: classic?.icon ?: paired!!.icon
    val rssi = d?.rssi ?: classic?.rssi
    PagePanes(left = {
        HeroCard {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                LeadingIcon(icon, cs.surface, AntTheme.accent.accent, 56.dp, RoundedCornerShape(20.dp), 30.dp)
                Column(Modifier.weight(1f)) {
                    Text(title, style = gs(22, 28, 500), maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Text(listOfNotNull(address, rssi?.let { "$it dBm" }).joinToString(" · "), style = rf(13, 18, tnum = true))
                }
            }
        }
        SectionCard(padding = PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 4.dp)) {
            Text(S(R.string.identity), Modifier.padding(bottom = 4.dp), style = rf(14, 20, 600), color = AntTheme.accent.accent)
            if (d != null) {
                listOfNotNull(
                    d.name?.let { S(R.string.leak_advertised_name) to it },
                    S(R.string.address) to "${d.address} · ${addrKindLabel(d.addressKind(vendor != null))}",
                    vendor?.let { S(R.string.bta_address_maker) to it },
                    d.model?.takeIf { d.confidence >= 50 }?.let { S(R.string.model) to it },
                ).forEach { (k, v) -> InfoRow(k, v) }
            } else if (classic != null) {
                listOfNotNull(
                    classic.name?.let { S(R.string.leak_advertised_name) to it },
                    S(R.string.address) to "${classic.address} · ${addrKindLabel(BleAddrKind.Public)}",
                    vendor?.let { S(R.string.bta_address_maker) to it },
                    S(R.string.type) to "${classic.kind} · ${S(R.string.classic_br_edr)}",
                ).forEach { (k, v) -> InfoRow(k, v) }
            } else if (paired != null) {
                listOfNotNull(
                    S(R.string.address) to paired.address,
                    vendor?.let { S(R.string.bta_address_maker) to it },
                    S(R.string.type) to "${paired.kind} · ${paired.transport}",
                ).forEach { (k, v) -> InfoRow(k, v) }
            }
        }
    }, right = {
        CheckList(S(R.string.leak_found), leaks)
        NoteCard(S(R.string.leak_note))
    })
}
