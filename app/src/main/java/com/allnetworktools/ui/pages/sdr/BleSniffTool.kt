package com.allnetworktools.ui.pages.sdr

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.allnetworktools.MainViewModel
import com.allnetworktools.R
import com.allnetworktools.data.Ad
import com.allnetworktools.data.BleAddrKind
import com.allnetworktools.data.BleIdentify
import com.allnetworktools.data.BleIdentity
import com.allnetworktools.data.Companies
import com.allnetworktools.data.TrackerDetect
import com.allnetworktools.data.TrackerSignal
import com.allnetworktools.data.sdr.BleAlert
import com.allnetworktools.data.sdr.BleConnection
import com.allnetworktools.data.sdr.BleDevice
import com.allnetworktools.data.sdr.BleLink
import com.allnetworktools.data.sdr.BleReceiver
import com.allnetworktools.data.sdr.BleScanner
import com.allnetworktools.data.sdr.BleWatch
import com.allnetworktools.data.sdr.SdrRepository
import com.allnetworktools.ui.components.AntFilterChip
import com.allnetworktools.ui.components.Hairline
import com.allnetworktools.ui.components.LeadingIcon
import com.allnetworktools.ui.components.SectionCard
import com.allnetworktools.ui.components.SegmentedRow
import com.allnetworktools.ui.components.Symbol
import com.allnetworktools.ui.pages.PageColumn
import com.allnetworktools.ui.theme.AntTheme
import com.allnetworktools.ui.theme.Sym
import com.allnetworktools.ui.theme.cs
import com.allnetworktools.ui.theme.gs
import com.allnetworktools.ui.theme.rf
import com.allnetworktools.ui.tools.HeroCard
import com.allnetworktools.ui.tools.HeroChip
import com.allnetworktools.ui.tools.StartButton
import com.allnetworktools.util.Cue
import com.allnetworktools.util.P
import com.allnetworktools.util.S
import com.allnetworktools.util.SoundCues
import java.util.Locale
import kotlinx.coroutines.CoroutineScope

/** A device as the screen shows it: what was heard, and what the identification engine makes of its adverts. */
class BleSniffed(val d: BleDevice, val identity: BleIdentity, val tracker: TrackerSignal?, val company: String?) {
    val icon: String get() = identity.icon ?: identity.kind.icon
    val title: String
        get() = d.name ?: identity.model?.takeIf { identity.confidence >= 50 } ?: (identity.maker ?: company)?.let { S(R.string.device, it) } ?: S(R.string.unknown_device)
}

/**
 * Bluetooth LE sniffer: the radio sits on one advertising channel and decodes every packet sent there, adverts, scan
 * requests and responses, connection requests ([BleReceiver], [BleWatch]): what a phone's own Bluetooth only partly
 * reports, and never the requests other devices send.
 */
class BleSniffController(repo: SdrRepository, scope: CoroutineScope, onAcquire: () -> Unit = {}) :
    SdrRxController(repo, scope, onAcquire, SdrGain(listOf(16, 24, 32, 40), 32, listOf(20, 30, 40), 30, amp = true, profile = com.allnetworktools.data.sdr.GainProfile.Wideband), "sdr-ble") {
    var channel by mutableIntStateOf(39)
    var devices by mutableStateOf<List<BleSniffed>>(emptyList())
        private set
    var scanners by mutableStateOf<List<BleScanner>>(emptyList())
        private set
    var connections by mutableStateOf<List<BleConnection>>(emptyList())
        private set
    var alerts by mutableStateOf<List<BleAlert>>(emptyList())
        private set
    var packets by mutableIntStateOf(0)
        private set
    var perSecond by mutableIntStateOf(0)
        private set
    var showActivity by mutableStateOf(false)

    private val watch = BleWatch()
    /** Identities by device, with the adverts they were made from: identifying is only redone when those change. */
    private val ids = HashMap<Long, Pair<Int, BleSniffed>>()

    override val sampleRate = BleReceiver.SAMPLE_RATE
    override fun tuneHz() = BleLink.channelHz(channel)

    fun clear() {
        synchronized(watch) { watch.clear() }
        synchronized(ids) { ids.clear() }
        devices = emptyList(); scanners = emptyList(); connections = emptyList(); alerts = emptyList(); packets = 0; perSecond = 0
    }

    private fun sniffed(d: BleDevice): BleSniffed {
        val key = d.address or (if (d.random) 1L shl 48 else 0L)
        val h = 31 * d.ads.hashCode() + (d.name?.hashCode() ?: 0)
        synchronized(ids) {
            ids[key]?.let { (hash, s) -> if (hash == h) return BleSniffed(d, s.identity, s.tracker, s.company) }
        }
        val addr = BleLink.addrText(d.address)
        val s = BleSniffed(d, BleIdentify.identify(d.name, d.ads, addr), TrackerDetect.classify(d.ads, addr), Ad.manufacturer(d.ads).keys.firstOrNull()?.let { Companies.plain(it) })
        synchronized(ids) { ids[key] = h to s }
        return s
    }

    override fun newSink(): SdrSink {
        val rx = BleReceiver(channel) { pkt ->
            val p = BleLink.parse(pkt.pdu) ?: return@BleReceiver
            synchronized(watch) { watch.packet(p, pkt.levelDb, pkt.atUs, System.currentTimeMillis()) }
        }
        val re = FloatArray(65_536)
        val im = FloatArray(65_536)
        var known = alerts.size
        var rateAt = 0L
        var rateCount = 0
        return object : SdrSink {
            override fun feed(buf: ByteArray, len: Int) = rx.feed(buf, len, re, im)
            override fun tick(nowMs: Long) {
                val ds: List<BleDevice>
                val sc: List<BleScanner>
                val cn: List<BleConnection>
                val al: List<BleAlert>
                val n: Int
                synchronized(watch) { ds = watch.devices(); sc = watch.scanners(); cn = watch.connections(); al = watch.alerts(); n = watch.packets }
                // In the order they were first heard, so that the list does not jump about.
                val list = ds.sortedBy { it.firstMs }.map { sniffed(it) }
                if (al.size > known) SoundCues.play(Cue.Found)
                known = al.size
                var rate: Int? = null
                if (nowMs - rateAt >= 1_000) {
                    if (rateAt > 0) rate = ((n - rateCount) * 1000L / (nowMs - rateAt)).toInt()
                    rateAt = nowMs; rateCount = n
                }
                post {
                    devices = list
                    scanners = sc.sortedByDescending { it.lastMs }
                    connections = cn
                    alerts = al
                    packets = n
                    if (rate != null) perSecond = rate
                }
            }
        }
    }

    internal fun setForTest(d: List<BleSniffed>, s: List<BleScanner>, c: List<BleConnection>, a: List<BleAlert>, n: Int, rate: Int) {
        devices = d; scanners = s; connections = c; alerts = a; packets = n; perSecond = rate
        markRunningForTest()
    }
}

private fun agoText(now: Long, t: Long): String {
    val s = ((now - t) / 1000).coerceAtLeast(0)
    return if (s <= 2) S(R.string.just_now) else if (s < 60) S(R.string.s_ago, s.toString()) else S(R.string.min_ago, (s / 60).toString())
}

private fun kindText(k: BleAddrKind) = S(
    when (k) {
        BleAddrKind.Public -> R.string.bta_kind_public
        BleAddrKind.Static -> R.string.bta_kind_static
        BleAddrKind.Resolvable -> R.string.bta_kind_private
        BleAddrKind.NonResolvable -> R.string.bta_kind_anonymous
        BleAddrKind.Unknown -> R.string.bta_kind_unknown
    },
)

private fun mhz(ch: Int) = (BleLink.channelHz(ch) / 1_000_000).toString()

@Composable
fun BleSniffTool(vm: MainViewModel) {
    val c = vm.tools.bleSniff
    val device by vm.sdrDevice.collectAsStateWithLifecycle()
    val now = System.currentTimeMillis()
    PageColumn {
        HeroCard {
            Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                com.allnetworktools.ui.components.RollingText("${c.devices.size}", style = gs(56, 60, 500, -1.5f, tnum = true))
                Text(P(R.plurals.p_bs_devices, c.devices.size), Modifier.padding(bottom = 8.dp), style = rf(18, 24, 500))
            }
            Text(P(R.plurals.p_bs_packets, c.packets, c.packets) + " · " + S(R.string.bs_per_second, c.perSecond), style = rf(14, 20, tnum = true))
            Row(Modifier.padding(top = 12.dp)) {
                when {
                    c.error != null -> HeroChip(c.error!!, AntTheme.net.poor)
                    c.starting -> HeroChip(S(R.string.starting_the_hackrf), AntTheme.net.fair, blink = true)
                    c.running && c.alerts.any { now - it.lastMs < 30_000 } -> HeroChip(S(R.string.bs_spam_now), AntTheme.net.poor, blink = true)
                    c.running -> HeroChip(S(R.string.bs_listening, c.channel, mhz(c.channel)), AntTheme.net.good, blink = true)
                    device == null -> HeroChip(S(R.string.no_hackrf_plugged_in), AntTheme.net.poor)
                    else -> HeroChip(S(R.string.ready, device!!.name), AntTheme.net.good)
                }
            }
        }
        val d = device
        if (c.running || c.starting) StartButton(S(R.string.stop), Sym.Stop) { c.stop() }
        else StartButton(S(R.string.start_receiving), Sym.PlayArrow, enabled = d != null) { d?.let(c::start) }
        val tab = ToolTabRow("BleSniff", map = false)
        if (tab == ToolTab.Main) {
            if (c.alerts.isNotEmpty()) {
                SectionCard(padding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 4.dp)) {
                    c.alerts.forEachIndexed { i, a ->
                        if (i > 0) Hairline()
                        AlertRow(a, now)
                    }
                }
            }
            SegmentedRow(listOf(false to S(R.string.devices), true to S(R.string.bs_activity_tab)), c.showActivity, { c.showActivity = it }, Modifier.fillMaxWidth())
            if (!c.showActivity) {
                if (c.devices.isEmpty()) ReceiveEmpty(c.running || c.starting, Sym.Bluetooth, S(R.string.bs_none), S(R.string.bs_none_body))
                else SectionCard(padding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 4.dp)) {
                    // A crowded place can hold hundreds: the latest heard first past a few hundred.
                    val shown = if (c.devices.size > 300) c.devices.sortedByDescending { it.d.lastMs }.take(300) else c.devices
                    shown.forEachIndexed { i, s ->
                        if (i > 0) Hairline()
                        DeviceRow(s, c.devices, now)
                    }
                }
            } else {
                Text(S(R.string.bs_scanners), Modifier.padding(start = 4.dp, top = 4.dp), style = rf(14, 20, 600), color = AntTheme.accent.accent)
                if (c.scanners.isEmpty()) SectionCard { Text(S(R.string.bs_scanners_none), style = rf(13, 18), color = cs.onSurfaceVariant) }
                else SectionCard(padding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 4.dp)) {
                    c.scanners.take(100).forEachIndexed { i, s ->
                        if (i > 0) Hairline()
                        Row(Modifier.fillMaxWidth().padding(vertical = 10.dp), verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            LeadingIcon(Sym.Search, AntTheme.accent.container, AntTheme.accent.onContainer, 36.dp, RoundedCornerShape(12.dp), 20.dp)
                            Column(Modifier.weight(1f)) {
                                Text(BleLink.addrText(s.address), style = rf(15, 20, 600, tnum = true))
                                Text(kindText(s.kind), style = rf(12, 16), color = cs.onSurfaceVariant)
                                Text(
                                    listOf(P(R.plurals.p_bs_requests, s.requests, s.requests), P(R.plurals.p_bs_asked, s.targets, s.targets), "%.0f dB".format(Locale.getDefault(), s.levelDb), agoText(now, s.lastMs)).joinToString(" · "),
                                    style = rf(11, 16, tnum = true), color = cs.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
                Text(S(R.string.bs_connections), Modifier.padding(start = 4.dp, top = 4.dp), style = rf(14, 20, 600), color = AntTheme.accent.accent)
                if (c.connections.isEmpty()) SectionCard { Text(S(R.string.bs_connections_none), style = rf(13, 18), color = cs.onSurfaceVariant) }
                else SectionCard(padding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 4.dp)) {
                    c.connections.forEachIndexed { i, x ->
                        if (i > 0) Hairline()
                        ConnectionRow(x, c.devices, now)
                    }
                }
            }
        }
        if (tab == ToolTab.Settings) {
            SectionCard {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(S(R.string.bs_channel), style = rf(13, 18, 600), color = cs.onSurfaceVariant)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        BleLink.ADV_CHANNELS.forEach { ch ->
                            AntFilterChip("$ch · ${mhz(ch)} MHz", c.channel == ch, { if (!c.starting && c.channel != ch) { c.restartWith(device) { c.channel = ch } } })
                        }
                    }
                    Text(S(R.string.bs_channel_note), style = rf(12, 16), color = cs.onSurfaceVariant)
                    GainSettings(c.gain) { c.applyGains() }
                }
            }
            SectionCard {
                Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Symbol(Sym.Info, size = 22.dp, tint = AntTheme.accent.accent)
                    Text(S(R.string.bs_how_it_works), style = rf(13, 18), color = cs.onSurfaceVariant)
                }
            }
        }
    }
}

@Composable
private fun DeviceRow(s: BleSniffed, all: List<BleSniffed>, now: Long) {
    val d = s.d
    val tag = s.tracker != null
    Row(Modifier.fillMaxWidth().padding(vertical = 10.dp), verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        LeadingIcon(
            s.icon,
            if (tag) AntTheme.net.fair.copy(alpha = 0.18f) else AntTheme.accent.container,
            if (tag) AntTheme.net.fair else AntTheme.accent.onContainer, 36.dp, RoundedCornerShape(12.dp), 20.dp,
        )
        Column(Modifier.weight(1f)) {
            Text(s.title, style = rf(15, 20, 600), maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                listOfNotNull(BleLink.addrText(d.address), kindText(d.kind), s.tracker?.let { "${S(R.string.tracker_2)} ${it.kind.label}" }).joinToString(" · "),
                style = rf(12, 16, tnum = true), color = if (tag) AntTheme.net.fair else cs.onSurfaceVariant,
            )
            Text(
                listOfNotNull(P(R.plurals.p_bs_packets, d.packets, d.packets), d.intervalMs?.let { S(R.string.bs_every, it) }, "%.0f dB".format(Locale.getDefault(), d.levelDb), agoText(now, d.lastMs)).joinToString(" · "),
                style = rf(11, 16, tnum = true), color = cs.onSurfaceVariant,
            )
            val extra = listOfNotNull(
                if (d.connectable) S(R.string.connectable) else null,
                d.scanners.takeIf { it > 0 }?.let { P(R.plurals.p_bs_asked_by, it, it) },
                d.target?.let { t -> S(R.string.bs_calls, all.firstOrNull { it.d.address == t }?.title ?: BleLink.addrText(t)) },
            )
            if (extra.isNotEmpty()) Text(extra.joinToString(" · "), style = rf(11, 16), color = AntTheme.accent.accent)
        }
    }
}

@Composable
private fun ConnectionRow(x: BleConnection, all: List<BleSniffed>, now: Long) {
    fun who(a: Long) = all.firstOrNull { it.d.address == a }?.title ?: BleLink.addrText(a)
    Row(Modifier.fillMaxWidth().padding(vertical = 10.dp), verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        LeadingIcon(Sym.Link, AntTheme.accent.container, AntTheme.accent.onContainer, 36.dp, RoundedCornerShape(12.dp), 20.dp)
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(S(R.string.bs_connects, who(x.initiator), who(x.advertiser)), Modifier.weight(1f), style = rf(14, 19, 600), maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(agoText(now, x.atMs), style = rf(12, 16, tnum = true), color = cs.onSurfaceVariant)
            }
            val ms = x.params.intervalMs
            Text(
                S(R.string.bs_link, if (ms % 1.0 == 0.0) "%.0f".format(Locale.getDefault(), ms) else "%.2f".format(Locale.getDefault(), ms), x.params.channels, x.params.hop),
                style = rf(12, 16, tnum = true), color = cs.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun AlertRow(a: BleAlert, now: Long) {
    val (title, body) = when (a.kind) {
        BleAlert.Kind.ApplePopups -> S(R.string.bs_apple_spam) to P(R.plurals.p_bs_popups_body, a.count, a.count)
        BleAlert.Kind.FastPairPopups -> S(R.string.bs_fastpair_spam) to P(R.plurals.p_bs_popups_body, a.count, a.count)
        BleAlert.Kind.SwiftPairPopups -> S(R.string.bs_swiftpair_spam) to P(R.plurals.p_bs_popups_body, a.count, a.count)
        BleAlert.Kind.AdvertFlood -> S(R.string.bs_flood) to P(R.plurals.p_bs_flood_body, a.count, a.count)
    }
    Row(Modifier.fillMaxWidth().padding(vertical = 10.dp), verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        LeadingIcon(Sym.Warning, AntTheme.net.poor.copy(alpha = 0.18f), AntTheme.net.poor, 40.dp, RoundedCornerShape(12.dp), 22.dp)
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(title, Modifier.weight(1f), style = rf(15, 20, 600), maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(agoText(now, a.lastMs), style = rf(12, 16, tnum = true), color = cs.onSurfaceVariant)
            }
            Text(body, style = rf(13, 18))
        }
    }
}

/** For the screenshot tests: a street with a few phones, earbuds, a tag, a connection and a Flipper Zero. */
internal fun bleSniffDemo(now: Long): BleSniffDemo {
    fun adv(a: Long, random: Boolean, vararg ads: com.allnetworktools.data.AdStructure, types: Int = 1, packets: Int, level: Float, interval: Int?, ago: Long, scanners: Int = 0): BleSniffed {
        val list = ads.toList()
        val d = BleDevice(a, random, BleLink.addrKind(a, random), list, Ad.name(list), types, packets, level, now - 600_000, now - ago, interval, scanners, null)
        val addr = BleLink.addrText(a)
        return BleSniffed(d, BleIdentify.identify(d.name, list, addr), TrackerDetect.classify(list, addr), Ad.manufacturer(list).keys.firstOrNull()?.let { Companies.plain(it) })
    }
    fun s(type: Int, vararg b: Int) = com.allnetworktools.data.AdStructure(type, ByteArray(b.size) { b[it].toByte() })
    fun name(n: String) = com.allnetworktools.data.AdStructure(Ad.NAME, n.toByteArray())
    val airtag = ByteArray(27).also { it[0] = 0x12; it[1] = 25; it[2] = 0x10 }
    val devices = listOf(
        adv(0x5A_12_34_56_78_9AL, true, s(Ad.FLAGS, 0x1A), s(Ad.MANUFACTURER, 0x4C, 0x00, 0x10, 0x05, 0x01, 0x18, 0x44, 0x9B, 0x12), packets = 412, level = -48f, interval = 152, ago = 1_000, scanners = 1),
        adv(0xC4_7A_2B_11_09_FEL, true, name("Galaxy Watch6 (2F1A)"), s(Ad.MANUFACTURER, 0x75, 0x00, 0x01, 0x00, 0x02, 0x00), packets = 230, level = -61f, interval = 302, ago = 2_000),
        adv(0x00_1A_7D_DA_71_13L, false, s(Ad.FLAGS, 0x06), name("JBL Flip 6"), packets = 96, level = -67f, interval = 100, ago = 3_000, scanners = 2),
        adv(0x7C_44_19_3A_02_B8L, true, com.allnetworktools.data.AdStructure(Ad.MANUFACTURER, byteArrayOf(0x4C, 0x00) + airtag), types = 1 shl BleLink.ADV_NONCONN_IND, packets = 41, level = -72f, interval = 2_000, ago = 4_000),
        adv(0xE8_01_02_03_04_05L, true, name("Thermo Salon"), s(Ad.SERVICE_DATA16, 0x1A, 0x18, 0x04, 0x09), types = 1 shl BleLink.ADV_NONCONN_IND, packets = 58, level = -80f, interval = 1_000, ago = 9_000),
    )
    val scanners = listOf(BleScanner(0x4B_91_A2_33_C0_01L, true, BleAddrKind.Resolvable, 37, 4, -52f, now - 1_000))
    val ll = BleLink.parse(
        BleLink.pdu(
            BleLink.CONNECT_IND,
            BleLink.addrBytes(0x4B_91_A2_33_C0_01L) + BleLink.addrBytes(0x00_1A_7D_DA_71_13L) +
                byteArrayOf(0x3B, 0x4A, 0x65, 0x50, 0x56, 0x34, 0x12, 2, 5, 0, 24, 0, 0, 0, 72, 0, -1, -1, -1, -1, 0x1F, 7),
            txRandom = true,
        ),
    )!!.connect!!
    val conns = listOf(BleConnection(now - 40_000, 0x4B_91_A2_33_C0_01L, true, 0x00_1A_7D_DA_71_13L, false, ll, -55f))
    val alerts = listOf(BleAlert(BleAlert.Kind.ApplePopups, now - 30_000, now - 5_000, 14))
    return BleSniffDemo(devices, scanners, conns, alerts)
}

internal class BleSniffDemo(val devices: List<BleSniffed>, val scanners: List<BleScanner>, val connections: List<BleConnection>, val alerts: List<BleAlert>)
