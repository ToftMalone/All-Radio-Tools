package com.allnetworktools.ui.pages.sdr

import android.content.Context
import android.hardware.input.InputManager
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.allnetworktools.MainViewModel
import com.allnetworktools.R
import com.allnetworktools.data.BluetoothSnapshot
import com.allnetworktools.data.ClassicDevice
import com.allnetworktools.data.Gamepads
import com.allnetworktools.data.PadFamily
import com.allnetworktools.data.PadModels
import com.allnetworktools.data.PhonePad
import com.allnetworktools.data.Wardrive
import com.allnetworktools.data.sdr.BtDevice
import com.allnetworktools.data.sdr.BtLink
import com.allnetworktools.data.sdr.BtPiconet
import com.allnetworktools.data.sdr.BtReceiver
import com.allnetworktools.data.sdr.BtWatch
import com.allnetworktools.data.sdr.OfdmReceiver
import com.allnetworktools.data.sdr.PadButton
import com.allnetworktools.data.sdr.PadState
import com.allnetworktools.data.sdr.SdrDevice
import com.allnetworktools.data.sdr.SdrKind
import com.allnetworktools.data.sdr.SdrRepository
import com.allnetworktools.data.sdr.SdrSettings
import com.allnetworktools.data.sdr.Wifi80211
import com.allnetworktools.data.sdr.XboxConsole
import com.allnetworktools.data.sdr.XboxPad
import com.allnetworktools.data.sdr.XboxRadio
import com.allnetworktools.data.sdr.XboxWatch
import com.allnetworktools.ui.components.AntFilterChip
import com.allnetworktools.ui.components.Hairline
import com.allnetworktools.ui.components.LeadingIcon
import com.allnetworktools.ui.components.SectionCard
import com.allnetworktools.ui.components.SegmentedRow
import com.allnetworktools.ui.components.Symbol
import com.allnetworktools.ui.theme.AntTheme
import com.allnetworktools.ui.theme.Sym
import com.allnetworktools.ui.theme.cs
import com.allnetworktools.ui.theme.gs
import com.allnetworktools.ui.theme.rf
import com.allnetworktools.ui.tools.HeroCard
import com.allnetworktools.ui.tools.HeroChip
import com.allnetworktools.ui.tools.StartButton
import com.allnetworktools.util.P
import com.allnetworktools.util.S
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay

/** What the controllers around are listened to on. */
enum class PadRadio { Xbox, Bluetooth }

/**
 * Game controllers heard over the air. Xbox One and Series talk to their console in Wi-Fi frames of their own
 * ([OfdmReceiver], [XboxWatch]), on one of twelve channels tried in turn; the others use Bluetooth Classic
 * ([BtReceiver], [BtWatch]), where a device names itself only when it opens a link or answers a search.
 */
class GamepadController(private val context: Context, repo: SdrRepository, scope: CoroutineScope, onAcquire: () -> Unit = {}) :
    SdrRxController(repo, scope, onAcquire, SdrGain(listOf(16, 24, 32, 40), 32, listOf(20, 30, 40), 30, amp = true, profile = com.allnetworktools.data.sdr.GainProfile.Wideband), "sdr-pads") {
    var radio by mutableStateOf(PadRadio.Xbox)
    /** The Xbox channel listened to alone; null for all in turn. */
    var fixedChannel by mutableStateOf<Int?>(null)
    var channel by mutableIntStateOf(XboxRadio.CHANNELS.first())
        private set
    var consoles by mutableStateOf<List<XboxConsole>>(emptyList())
        private set
    var xboxPads by mutableStateOf<List<XboxPad>>(emptyList())
        private set
    var btPads by mutableStateOf<List<BtDevice>>(emptyList())
        private set
    var links by mutableStateOf<List<BtPiconet>>(emptyList())
        private set
    /** Makers of the addresses heard, from the public list. */
    var makers by mutableStateOf<Map<Long, String>>(emptyMap())
        private set
    var showButtons by mutableStateOf(false)

    /** The Bluetooth addresses of the controllers the phone knows, whose links are worth hearing from afar. */
    @Volatile var knownLaps: List<Int> = emptyList()

    private val xbox = XboxWatch()
    private val bt = BtWatch()

    private val width get() = if (SdrSettings.kind == SdrKind.Pluto) 4 else 10

    override val sampleRate get() = if (radio == PadRadio.Xbox) 20_000_000 else width * 1_000_000
    // Bluetooth channels are wanted up to the edges of what is sampled.
    override val filterHz get() = if (radio == PadRadio.Xbox) super.filterHz else width * 1_000_000
    override fun tuneHz(): Long = when (radio) {
        PadRadio.Xbox -> XboxRadio.channelHz((fixedChannel ?: XboxRadio.CHANNELS.first()).also { channel = it })
        // The top of the band, above the Wi-Fi networks' usual channels: links move away from those.
        PadRadio.Bluetooth -> BtLink.channelHz(TOP - width + 1) + (width - 1) * 500_000L
    }

    fun canHear(d: SdrDevice?): Boolean = d != null && when (radio) {
        PadRadio.Xbox -> d.kind == SdrKind.HackRf
        PadRadio.Bluetooth -> d.kind.canRun(4_000_000, listOf(2_402_000_000L..2_480_000_000L), d.usb?.productName)
    }

    override fun newSink(): SdrSink = if (radio == PadRadio.Xbox) xboxSink() else btSink()

    private fun xboxSink(): SdrSink {
        var heardMs = 0L
        val fixed = fixedChannel
        var at = 0
        fun here() = fixed ?: XboxRadio.CHANNELS[at]
        val rx = OfdmReceiver(XboxRadio::mayMatter) { f ->
            val now = System.currentTimeMillis()
            Wifi80211.parse(f.mpdu)?.let { if (xbox.frame(it, f.levelDb, here(), now)) heardMs = now }
        }
        var sinceMs = 0L
        val moved = AtomicBoolean(true)
        return object : SdrSink {
            override fun feed(buf: ByteArray, len: Int) {
                val now = System.currentTimeMillis()
                if (moved.getAndSet(false)) { rx.reset(); sinceMs = now; heardMs = 0; return }
                rx.feed(buf, len)
                if (fixed != null) return
                // An Xbox heard: its channel is kept a while, then the others get their turn.
                val stay = if (heardMs > 0 && now - heardMs < 2_000) STAY_MS else DWELL_MS
                if (now - sinceMs < stay) return
                sinceMs = Long.MAX_VALUE / 2
                at = (at + 1) % XboxRadio.CHANNELS.size
                val ch = here()
                retune(XboxRadio.channelHz(ch)) { post { channel = ch }; moved.set(true) }
            }

            override fun tick(nowMs: Long) {
                val c = xbox.consoles()
                val p = xbox.pads(nowMs)
                val m = name(c.map { it.address } + p.map { it.address })
                post { consoles = c; xboxPads = p; makers = m }
            }
        }
    }

    private fun btSink(): SdrSink {
        val rx = BtReceiver(width, threads = 3) { bt.packet(it, System.currentTimeMillis()) }
        rx.firstChannel = TOP - width + 1
        return object : SdrSink {
            override fun feed(buf: ByteArray, len: Int) = rx.feed(buf, len)
            override fun close() = rx.close()
            override fun tick(nowMs: Long) {
                val d = bt.devices().filter { it.isController }
                rx.lookFor((d.flatMap { listOfNotNull((it.address and 0xFFFFFF).toInt(), it.called) } + knownLaps).distinct())
                val l = bt.links(nowMs).sortedByDescending { it.packets }
                val m = name(d.map { it.address })
                post { btPads = d; links = l; makers = m }
            }
        }
    }

    /** On the DSP thread: the first look reads the list of makers. */
    private fun name(addresses: List<Long>): Map<Long, String> {
        val old = makers
        val new = addresses.filter { it !in old }
        if (new.isEmpty()) return old
        val table = Wardrive.oui(context)
        return old + new.map { it to (table.vendor(Wifi80211.macText(it)) ?: "") }
    }

    internal fun setForTest(d: PadDemo) {
        radio = d.radio; consoles = d.consoles; xboxPads = d.xboxPads; btPads = d.btPads; links = d.links; makers = d.makers; channel = 40
        markRunningForTest()
    }

    private companion object {
        const val TOP = 78
        const val DWELL_MS = 260L
        const val STAY_MS = 20_000L
    }
}

/** A controller the phone itself knows or sees. */
private class SeenPad(val address: String, val name: String, val family: PadFamily, val rssi: Int?, val connected: Boolean, val battery: Int?)

private fun seenPads(bt: BluetoothSnapshot, classic: List<ClassicDevice>, ble: List<com.allnetworktools.data.BleDevice>): List<SeenPad> {
    fun lap(address: String) = address.uppercase()
    val out = LinkedHashMap<String, SeenPad>()
    fun add(address: String, name: String?, deviceClass: Int?, rssi: Int?, connected: Boolean, battery: Int?, gamepad: Boolean = false) {
        val family = PadModels.named(name)
        if (family == null && !gamepad && (deviceClass == null || !BtLink.isController(deviceClass))) return
        val key = lap(address)
        val old = out[key]
        out[key] = SeenPad(address, name ?: old?.name ?: S(R.string.gamepad), family ?: old?.family ?: PadFamily.Other, rssi ?: old?.rssi, connected || old?.connected == true, battery ?: old?.battery)
    }
    bt.bonded.forEach { add(it.address, it.name, it.deviceClass, null, it.connected, it.battery) }
    classic.forEach { add(it.address, it.name, it.deviceClass, it.rssi, false, null) }
    ble.forEach { add(it.address, it.name, null, it.rssi, false, null, gamepad = it.identIcon == Sym.Gamepad) }
    return out.values.toList()
}

private fun lapOf(address: String): Int? = address.replace(":", "").takeIf { it.length == 12 }?.takeLast(6)?.toIntOrNull(16)

/** [permitted]: Android lets the app use Bluetooth; [onGrant] asks for it. */
@Composable
fun GamepadTool(vm: MainViewModel, permitted: Boolean, onGrant: () -> Unit) {
    val c = vm.tools.gamepads
    val device by vm.sdrDevice.collectAsStateWithLifecycle()
    val now = System.currentTimeMillis()
    val count = if (c.showButtons) Gamepads.pads.size else if (c.radio == PadRadio.Xbox) c.xboxPads.size else c.btPads.size
    ToolPage("Gamepads", top = {
        SegmentedRow(listOf(false to S(R.string.gp_around), true to S(R.string.gp_buttons)), c.showButtons, { c.showButtons = it }, Modifier.fillMaxWidth())
        HeroCard {
            Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                com.allnetworktools.ui.components.RollingText("$count", style = gs(56, 60, 500, -1.5f, tnum = true))
                Text(P(R.plurals.p_gp_controllers, count), Modifier.padding(bottom = 8.dp), style = rf(18, 24, 500))
            }
            Row(Modifier.padding(top = 12.dp)) {
                when {
                    c.showButtons -> HeroChip(if (count > 0) S(R.string.gp_press) else S(R.string.gp_none_phone), if (count > 0) AntTheme.net.good else AntTheme.net.fair)
                    c.error != null -> HeroChip(c.error!!, AntTheme.net.poor)
                    c.starting -> HeroChip(S(R.string.starting_the_hackrf), AntTheme.net.fair, blink = true)
                    c.running && c.radio == PadRadio.Xbox -> HeroChip("Xbox · " + S(R.string.zigbee_channel_n, c.channel), AntTheme.net.good, blink = true)
                    c.running -> HeroChip("Bluetooth · 2.48 GHz", AntTheme.net.good, blink = true)
                    device == null -> HeroChip(S(R.string.no_hackrf_plugged_in), AntTheme.net.poor)
                    else -> HeroChip(S(R.string.ready, device!!.name), AntTheme.net.good)
                }
            }
        }
        if (!c.showButtons) {
            val d = device
            if (c.running || c.starting) StartButton(S(R.string.stop), Sym.Stop) { c.stop() }
            else StartButton(S(R.string.start_receiving), Sym.PlayArrow, enabled = c.canHear(d)) { d?.let(c::start) }
            if (!c.canHear(d) && !c.running) SectionCard { Text(S(if (c.radio == PadRadio.Xbox) R.string.gp_needs_hackrf else R.string.gp_needs_radio), style = rf(13, 18), color = cs.onSurfaceVariant) }
        }
    }, main = {
        if (c.showButtons) Buttons() else {
            SegmentedRow(
                listOf(PadRadio.Xbox to "Xbox One · Series", PadRadio.Bluetooth to "Bluetooth"), c.radio,
                { r -> if (!c.starting && r != c.radio) { val was = c.running; if (was) c.stop(); c.radio = r; if (was && c.canHear(device)) c.start(device!!) } }, Modifier.fillMaxWidth(),
            )
            if (c.radio == PadRadio.Xbox) XboxAround(c, now) else BluetoothAround(vm, c, now, permitted, onGrant)
        }
    }, settings = {
        SectionCard {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Xbox One · Series", style = rf(13, 18, 600), color = cs.onSurfaceVariant)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    fun pick(ch: Int?) {
                        if (c.starting || ch == c.fixedChannel) return
                        if (c.radio == PadRadio.Xbox) c.restartWith(device) { c.fixedChannel = ch } else c.fixedChannel = ch
                    }
                    AntFilterChip(S(R.string.zigbee_all_channels), c.fixedChannel == null, { pick(null) })
                    XboxRadio.CHANNELS.forEach { ch -> AntFilterChip("$ch", c.fixedChannel == ch, { pick(ch) }) }
                }
                GainSettings(c.gain) { c.applyGains() }
            }
        }
        SectionCard {
            Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Symbol(Sym.Info, size = 22.dp, tint = AntTheme.accent.accent)
                Text(S(R.string.gp_how), style = rf(13, 18), color = cs.onSurfaceVariant)
            }
        }
    }, mainLabel = if (c.showButtons) S(R.string.gp_buttons) else null)
}

@Composable
private fun ColumnScope.XboxAround(c: GamepadController, now: Long) {
    if (c.consoles.isEmpty() && c.xboxPads.isEmpty()) {
        ReceiveEmpty(c.running || c.starting, Sym.Gamepad, S(R.string.gp_none), S(R.string.gp_none_xbox))
        return
    }
    SectionCard(padding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 4.dp)) {
        c.xboxPads.forEachIndexed { i, p ->
            if (i > 0) Hairline()
            PadRow(
                S(R.string.xbox_controller), live = now - p.lastMs < 5_000,
                listOfNotNull(Wifi80211.macText(p.address), p.console?.let { S(R.string.gp_with, Wifi80211.macText(it)) } ?: S(R.string.gp_pairing)),
                listOf(S(R.string.zigbee_channel_n, p.channel), S(R.string.bs_per_second, p.perSecond), db(p.levelDb), agoText(now, p.lastMs)),
                when { p.state != null -> null; p.encrypted == true -> S(R.string.gp_encrypted); else -> null },
            )
            p.state?.let { GamepadPicture(PadFamily.Xbox, it, Modifier.padding(bottom = 10.dp)) }
        }
        c.consoles.forEachIndexed { i, x ->
            if (i > 0 || c.xboxPads.isNotEmpty()) Hairline()
            PadRow(
                S(R.string.gp_xbox_host), live = now - x.lastMs < 5_000,
                listOfNotNull(Wifi80211.macText(x.address), c.makers[x.address]?.takeIf { it.isNotEmpty() }),
                listOf(S(R.string.zigbee_channel_n, x.channel), db(x.levelDb), agoText(now, x.lastMs)), if (x.pairing) S(R.string.gp_pairing) else null, icon = Sym.Tv,
            )
        }
    }
}

@Composable
private fun ColumnScope.BluetoothAround(vm: MainViewModel, c: GamepadController, now: Long, permitted: Boolean, onGrant: () -> Unit) {
    val snapshot by vm.bluetooth.collectAsStateWithLifecycle()
    var searching by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
    val classic by androidx.compose.runtime.produceState(emptyList<ClassicDevice>(), searching, permitted) {
        if (!searching || !permitted) return@produceState
        vm.classicBluetooth().collect { value = it }
    }
    val ble by androidx.compose.runtime.produceState(emptyList<com.allnetworktools.data.BleDevice>(), searching, permitted) {
        if (!searching || !permitted) return@produceState
        vm.ble.collect { value = it }
    }
    // The phone's search hurts its other links: it ends by itself.
    LaunchedEffect(searching) { if (searching) { delay(SEARCH_MS); searching = false } }
    val seen = seenPads(snapshot, classic, ble)
    val laps = seen.mapNotNull { lapOf(it.address) }
    LaunchedEffect(laps) { c.knownLaps = laps }

    if (c.btPads.isEmpty() && c.links.isEmpty()) ReceiveEmpty(c.running || c.starting, Sym.Gamepad, S(R.string.gp_none), S(R.string.gp_none_bt))
    if (c.btPads.isNotEmpty()) SectionCard(padding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 4.dp)) {
        c.btPads.forEachIndexed { i, p ->
            if (i > 0) Hairline()
            val address = Wifi80211.macText(p.address)
            val maker = c.makers[p.address]?.takeIf { it.isNotEmpty() }
            val known = seen.firstOrNull { it.address.equals(address, ignoreCase = true) }
            PadRow(
                known?.name ?: familyTitle(PadModels.ofMaker(maker)), live = p.linkMs > 0 && now - p.linkMs < 5_000,
                listOfNotNull(address, maker),
                listOf(db(p.levelDb), agoText(now, maxOf(p.lastMs, p.linkMs))),
                if (p.linkMs > 0 && now - p.linkMs < 5_000) S(R.string.gp_in_use) else if (p.called == null) S(R.string.gp_pairing) else null,
            )
        }
    }
    StartButton(S(if (searching) R.string.stop else R.string.gp_search), if (searching) Sym.Stop else Sym.BluetoothSearching) { if (permitted) searching = !searching else onGrant() }
    if (seen.isNotEmpty()) {
        Text(S(R.string.gp_phone_sees), Modifier.padding(start = 4.dp, top = 4.dp), style = rf(14, 20, 600), color = AntTheme.accent.accent)
        SectionCard(padding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 4.dp)) {
            seen.forEachIndexed { i, s ->
                if (i > 0) Hairline()
                val link = c.links.firstOrNull { it.lap == lapOf(s.address) }
                PadRow(
                    s.name, live = s.connected || link != null && now - link.lastMs < 5_000, listOfNotNull(s.address.lowercase(), if (s.connected) S(R.string.connected) else null),
                    listOfNotNull(s.rssi?.let { "$it dBm" }, s.battery?.let { "${S(R.string.battery)} $it %" }).ifEmpty { null }, if (link != null) S(R.string.gp_in_use) else null,
                )
            }
        }
    }
    // The links of the controllers named above are not told twice.
    val named = c.btPads.flatMap { listOfNotNull((it.address and 0xFFFFFF).toInt(), it.called) } + laps
    val others = c.links.filter { it.lap !in named }
    if (others.isNotEmpty()) {
        Text(S(R.string.gp_links), Modifier.padding(start = 4.dp, top = 4.dp), style = rf(14, 20, 600), color = AntTheme.accent.accent)
        SectionCard(padding = PaddingValues(start = 16.dp, end = 16.dp, top = 10.dp, bottom = 4.dp)) {
            Text(S(R.string.gp_links_note), Modifier.padding(bottom = 6.dp), style = rf(12, 16), color = cs.onSurfaceVariant)
            others.take(50).forEach { l ->
                Hairline()
                PadRow(
                    "··:··:··:%02x:%02x:%02x".format(l.lap ushr 16, (l.lap ushr 8) and 0xFF, l.lap and 0xFF), live = now - l.lastMs < 5_000, emptyList(),
                    listOf(S(R.string.bs_per_second, l.perSecond), db(l.levelDb), agoText(now, l.lastMs)), null, icon = Sym.Link,
                )
            }
        }
    }
}

private const val SEARCH_MS = 60_000L

private fun db(v: Float) = "%.0f dB".format(Locale.getDefault(), v)

private fun familyTitle(f: PadFamily): String = when (f) {
    PadFamily.PlayStation -> S(R.string.playstation_controller)
    PadFamily.Xbox -> S(R.string.xbox_controller)
    PadFamily.Nintendo -> "Nintendo · " + S(R.string.gamepad)
    PadFamily.Other -> S(R.string.gamepad)
}

@Composable
private fun PadRow(title: String, live: Boolean, who: List<String>, facts: List<String>?, state: String?, icon: String = Sym.Gamepad) {
    Row(Modifier.fillMaxWidth().padding(vertical = 10.dp), verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        LeadingIcon(icon, if (live) AntTheme.accent.container else cs.surfaceContainerHighest, if (live) AntTheme.accent.onContainer else cs.onSurfaceVariant, 36.dp, RoundedCornerShape(12.dp), 20.dp)
        Column(Modifier.weight(1f)) {
            Text(title, style = rf(15, 20, 600, tnum = true), maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (who.isNotEmpty()) Text(who.joinToString(" · "), style = rf(12, 16, tnum = true), color = cs.onSurfaceVariant)
            if (facts != null) Text(facts.joinToString(" · "), style = rf(11, 16, tnum = true), color = cs.onSurfaceVariant)
            if (state != null) Text(state, style = rf(11, 16), color = AntTheme.accent.accent)
        }
    }
}

/** The controllers connected to the phone, live. While it shows, their events come here and nowhere else in the app. */
@Composable
private fun ColumnScope.Buttons() {
    val context = LocalContext.current
    LifecycleResumeEffect(Unit) {
        Gamepads.watch(true)
        onPauseOrDispose { Gamepads.watch(false) }
    }
    DisposableEffect(Unit) {
        val im = context.getSystemService(InputManager::class.java)
        val l = object : InputManager.InputDeviceListener {
            override fun onInputDeviceAdded(id: Int) = Gamepads.refresh()
            override fun onInputDeviceRemoved(id: Int) = Gamepads.refresh()
            override fun onInputDeviceChanged(id: Int) = Gamepads.refresh()
        }
        im?.registerInputDeviceListener(l, android.os.Handler(android.os.Looper.getMainLooper()))
        onDispose { im?.unregisterInputDeviceListener(l) }
    }
    // The battery says nothing when it changes.
    LaunchedEffect(Unit) { while (true) { delay(30_000); Gamepads.refresh() } }
    val pads = Gamepads.pads
    if (pads.isEmpty()) {
        com.allnetworktools.ui.tools.ToolEmpty(Sym.Gamepad, S(R.string.gp_none_phone), S(R.string.gp_none_phone_body), null)
        return
    }
    pads.forEach { PhonePadCard(it) }
    Text(S(R.string.gp_buttons_note), Modifier.padding(horizontal = 4.dp), style = rf(12, 16), color = cs.onSurfaceVariant)
}

@Composable
private fun PhonePadCard(p: PhonePad) {
    SectionCard {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(p.model ?: p.name, style = rf(16, 22, 600), maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (p.model != null) Text(p.name, style = rf(12, 16), color = cs.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            p.batteryPercent?.let { Text("${S(R.string.battery)} $it %", style = rf(12, 16, tnum = true), color = cs.onSurfaceVariant) }
        }
        GamepadPicture(p.family, p.state, Modifier.padding(vertical = 10.dp))
        val s = p.state
        Text(p.family.held(s).ifEmpty { "—" }, style = rf(16, 22, 600), color = if (s.buttons.isEmpty()) cs.onSurfaceVariant else AntTheme.accent.accent)
        fun n(v: Float) = "%+.2f".format(Locale.getDefault(), v)
        Text(
            "${p.family.sign(PadButton.L3)} ${n(s.leftX)} ${n(s.leftY)} · ${p.family.sign(PadButton.R3)} ${n(s.rightX)} ${n(s.rightY)} · " +
                "${p.family.sign(PadButton.L2)} ${(s.leftTrigger * 100).toInt()} % · ${p.family.sign(PadButton.R2)} ${(s.rightTrigger * 100).toInt()} %",
            style = rf(12, 16, tnum = true), color = cs.onSurfaceVariant,
        )
    }
}

internal class PadDemo(
    val radio: PadRadio, val consoles: List<XboxConsole> = emptyList(), val xboxPads: List<XboxPad> = emptyList(),
    val btPads: List<BtDevice> = emptyList(), val links: List<BtPiconet> = emptyList(), val makers: Map<Long, String> = emptyMap(),
)

/** For the screenshot tests. */
internal fun gamepadDemo(now: Long, radio: PadRadio): PadDemo {
    val console = 0x62455A99_8877L
    val pad = 0xA05A5C_123456L
    return if (radio == PadRadio.Xbox) PadDemo(
        radio, listOf(XboxConsole(console, 40, true, -52f, now)),
        listOf(
            XboxPad(0x7EED8A_112233L, console, 40, 8_412, 124, true, null, -47f, now),
            XboxPad(0x7EED8A_4455C1L, console, 40, 96, 60, false, PadState(setOf(PadButton.South, PadButton.Up), leftX = 0.6f, leftY = -0.5f, rightTrigger = 0.7f), -58f, now - 1_000),
        ),
    ) else PadDemo(
        radio, btPads = listOf(BtDevice(pad, 0x002508, 0x81ABCD, -51f, now - 9_000, now), BtDevice(0x98B6E9_0A0B0CL, 0x002508, null, -66f, now - 30_000, 0)),
        links = listOf(BtPiconet(0x81ABCD, 912, 88, -50f, now), BtPiconet(0x14D3E0, 240, 31, -69f, now - 1_000)),
        makers = mapOf(pad to "Sony Interactive Entertainment Inc.", 0x98B6E9_0A0B0CL to "Nintendo Co.,Ltd"),
    )
}

internal fun phonePadDemo(): List<PhonePad> = listOf(
    PhonePad(1, "Wireless Controller", "DualSense (PS5)", PadFamily.PlayStation, 75, PadState(setOf(PadButton.South, PadButton.L1, PadButton.Up, PadButton.R2), 0.7f, -0.6f, 0f, 0f, 0f, 0.45f)),
    PhonePad(2, "Xbox Wireless Controller", "Xbox Series X|S", PadFamily.Xbox, null, PadState(setOf(PadButton.North, PadButton.Start), rightX = -0.9f, leftTrigger = 1f)),
)
