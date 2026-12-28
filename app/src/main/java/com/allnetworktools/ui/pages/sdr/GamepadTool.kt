package com.allnetworktools.ui.pages.sdr

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay
import com.allnetworktools.MainViewModel
import com.allnetworktools.R
import com.allnetworktools.data.PadFamily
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

/** What the controllers around are listened to on: in turn, by itself. */
enum class PadRadio { Xbox, Bluetooth }

/**
 * Game controllers heard over the air. Xbox One and Series talk to their console in Wi-Fi frames of their own
 * ([OfdmReceiver], [XboxWatch]), on one of twelve channels tried in turn; the others use Bluetooth Classic
 * ([BtReceiver], [BtWatch]), where a device names itself only when it opens a link or answers a search. A HackRF hears
 * both in turn; a PlutoSDR, too narrow for the Wi-Fi frames, Bluetooth alone.
 */
class GamepadController(private val context: Context, repo: SdrRepository, scope: CoroutineScope, onAcquire: () -> Unit = {}) :
    SdrRxController(repo, scope, onAcquire, SdrGain(listOf(16, 24, 32, 40), 32, listOf(20, 30, 40), 30, amp = true, profile = com.allnetworktools.data.sdr.GainProfile.Wideband), "sdr-pads") {
    /** What is listened to at the moment, as the page shows it. */
    var hearing by mutableStateOf(PadRadio.Xbox)
        private set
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
    private val xbox = XboxWatch()
    private val bt = BtWatch()

    private val pluto get() = SdrSettings.kind == SdrKind.Pluto
    private val width get() = if (pluto) 4 else 10

    /** What the radio is set for. */
    @Volatile private var turn = PadRadio.Xbox
    private val on get() = if (pluto) PadRadio.Bluetooth else turn

    override val sampleRate get() = if (on == PadRadio.Xbox) 20_000_000 else width * 1_000_000
    // Bluetooth channels are wanted up to the edges of what is sampled.
    override val filterHz get() = if (on == PadRadio.Xbox) super.filterHz else width * 1_000_000
    // The top of the band for Bluetooth, above the Wi-Fi networks' usual channels: links move away from those.
    private val btHz get() = BtLink.channelHz(TOP - width + 1) + (width - 1) * 500_000L
    override fun tuneHz(): Long {
        turn = if (pluto) PadRadio.Bluetooth else PadRadio.Xbox
        hearing = turn
        return if (pluto) btHz else XboxRadio.channelHz((fixedChannel ?: XboxRadio.CHANNELS.first()).also { channel = it })
    }

    fun canHear(d: SdrDevice?): Boolean = d != null && d.kind.canRun(4_000_000, listOf(2_402_000_000L..2_480_000_000L), d.usb?.productName)

    override fun newSink(): SdrSink = TurnSink(fixedChannel, pluto)

    /** The Xbox channels, then Bluetooth, over and over; longer where a controller is heard. */
    private inner class TurnSink(private val fixed: Int?, private val btOnly: Boolean) : SdrSink {
        private var heardMs = 0L
        private var at = 0
        private fun here() = fixed ?: XboxRadio.CHANNELS[at]
        private val wifi = if (btOnly) null else OfdmReceiver(XboxRadio::mayMatter) { f ->
            val now = System.currentTimeMillis()
            Wifi80211.parse(f.mpdu)?.let { if (xbox.frame(it, f.levelDb, here(), now)) heardMs = now }
        }
        private val blue = BtReceiver(width, threads = 3) { bt.packet(it, System.currentTimeMillis()) }.also { it.firstChannel = TOP - width + 1 }
        private var moving = false
        private val arrived = AtomicBoolean(false)
        private var sinceMs = 0L

        override fun feed(buf: ByteArray, len: Int) {
            val now = System.currentTimeMillis()
            if (moving) {
                // What was still on its way was sampled before the move.
                if (!arrived.getAndSet(false)) return
                moving = false
                sinceMs = 0L
            }
            val onXbox = on == PadRadio.Xbox
            if (sinceMs == 0L) { sinceMs = now; heardMs = 0; if (onXbox) wifi?.reset() else blue.reset(); return }
            if (onXbox) wifi?.feed(buf, len) else blue.feed(buf, len)
            if (btOnly) return
            val heard = heardMs > 0 && now - heardMs < 2_000
            val stay = if (heard) STAY_MS else if (onXbox && fixed == null) DWELL_MS else TURN_MS
            if (now - sinceMs < stay) return
            moving = true
            if (!onXbox) turnTo(PadRadio.Xbox)
            else {
                at = if (fixed != null) 0 else (at + 1) % XboxRadio.CHANNELS.size
                if (at == 0) turnTo(PadRadio.Bluetooth)
                else { val ch = here(); retune(XboxRadio.channelHz(ch)) { post { channel = ch }; arrived.set(true) } }
            }
        }

        private fun turnTo(r: PadRadio) {
            turn = r
            val ch = here()
            switchTo(if (r == PadRadio.Xbox) XboxRadio.channelHz(ch) else btHz) { post { hearing = r; channel = ch }; arrived.set(true) }
        }

        override fun tick(nowMs: Long) {
            val c = xbox.consoles()
            val p = xbox.pads(nowMs)
            val d = bt.devices().filter { it.isController }
            blue.lookFor(d.flatMap { listOfNotNull((it.address and 0xFFFFFF).toInt(), it.called) }.distinct())
            val l = bt.links(nowMs).sortedByDescending { it.packets }
            if (on == PadRadio.Bluetooth && d.any { nowMs - maxOf(it.linkMs, it.lastMs) < 1_500 }) heardMs = nowMs
            val m = name(c.map { it.address } + p.map { it.address } + d.map { it.address })
            post { consoles = c; xboxPads = p; btPads = d; links = l; makers = m }
        }

        override fun close() = blue.close()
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
        hearing = d.radio; consoles = d.consoles; xboxPads = d.xboxPads; btPads = d.btPads; links = d.links; makers = d.makers; channel = 40
        markRunningForTest()
    }

    private companion object {
        const val TOP = 78
        const val DWELL_MS = 260L
        const val TURN_MS = 4_000L
        const val STAY_MS = 8_000L
    }
}

/** One controller, whatever it is heard on: one line of the list. [state] is null when its buttons cannot be read. */
private class PadLine(
    val key: String, val title: String, val family: PadFamily, val live: Boolean, val who: List<String>, val facts: List<String>,
    val state: PadState? = null, val note: String? = null,
)

private fun near(now: Long, at: Long) = at > 0 && now - at < LIVE_MS

/** Every controller heard, on Wi-Fi frames or Bluetooth alike. */
private fun padLines(c: GamepadController, now: Long): List<PadLine> =
    c.xboxPads.map { p ->
        PadLine(
            Wifi80211.macText(p.address), S(R.string.xbox_controller), PadFamily.Xbox, near(now, p.lastMs),
            listOf(Wifi80211.macText(p.address)), listOf(S(R.string.zigbee_channel_n, p.channel), db(p.levelDb), agoText(now, p.lastMs)),
            p.state, when { p.console == null -> S(R.string.gp_pairing); p.state == null && p.encrypted == true -> S(R.string.gp_encrypted); else -> null },
        )
    } + c.btPads.map { p ->
        val address = Wifi80211.macText(p.address)
        val maker = c.makers[p.address]?.takeIf { it.isNotEmpty() }
        val inUse = near(now, p.linkMs)
        val family = PadFamily.ofMaker(maker)
        PadLine(
            address, familyTitle(family), family, inUse, listOfNotNull(address, maker), listOf(db(p.levelDb), agoText(now, maxOf(p.lastMs, p.linkMs))),
            note = if (inUse) S(R.string.gp_encrypted) else if (p.called == null) S(R.string.gp_pairing) else null,
        )
    }

@Composable
fun GamepadTool(vm: MainViewModel) {
    val c = vm.tools.gamepads
    val device by vm.sdrDevice.collectAsStateWithLifecycle()
    // Read again each second: a controller gone silent posts nothing new, yet its age must go on.
    var second by remember { mutableStateOf(0) }
    LaunchedEffect(Unit) { while (true) { delay(1000); second++ } }
    val now = second.let { System.currentTimeMillis() }
    val lines = padLines(c, now)
    ToolPage("Gamepads", top = {
        HeroCard {
            Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                com.allnetworktools.ui.components.RollingText("${lines.size}", style = gs(56, 60, 500, -1.5f, tnum = true))
                Text(P(R.plurals.p_gp_controllers, lines.size), Modifier.padding(bottom = 8.dp), style = rf(18, 24, 500))
            }
            Row(Modifier.padding(top = 12.dp)) {
                when {
                    c.error != null -> HeroChip(c.error!!, AntTheme.net.poor)
                    c.starting -> HeroChip(S(R.string.starting_the_hackrf), AntTheme.net.fair, blink = true)
                    c.running && c.hearing == PadRadio.Xbox -> HeroChip("Xbox · " + S(R.string.zigbee_channel_n, c.channel), AntTheme.net.good, blink = true)
                    c.running -> HeroChip("Bluetooth · 2.48 GHz", AntTheme.net.good, blink = true)
                    device == null -> HeroChip(S(R.string.no_hackrf_plugged_in), AntTheme.net.poor)
                    else -> HeroChip(S(R.string.ready, device!!.name), AntTheme.net.good)
                }
            }
        }
        val d = device
        if (c.running || c.starting) StartButton(S(R.string.stop), Sym.Stop) { c.stop() }
        else StartButton(S(R.string.start_receiving), Sym.PlayArrow, enabled = c.canHear(d)) { d?.let(c::start) }
        val missing = listOfNotNull(if (!c.canHear(d)) S(R.string.gp_needs_radio) else null, if (d?.kind != SdrKind.HackRf) S(R.string.gp_needs_hackrf) else null)
        if (missing.isNotEmpty() && !c.running) SectionCard { Text(missing.joinToString("\n"), style = rf(13, 18), color = cs.onSurfaceVariant) }
    }, main = {
        if (lines.isEmpty()) ReceiveEmpty(c.running || c.starting, Sym.Gamepad, S(R.string.gp_none), S(R.string.gp_none_body))
        else SectionCard(padding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 4.dp)) {
            lines.forEachIndexed { i, l ->
                if (i > 0) Hairline()
                androidx.compose.runtime.key(l.key) { PadRow(l) }
            }
        }
        Links(c, now)
    }, settings = {
        SectionCard {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Xbox One · Series", style = rf(13, 18, 600), color = cs.onSurfaceVariant)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    fun pick(ch: Int?) { if (!c.starting && ch != c.fixedChannel) c.restartWith(device) { c.fixedChannel = ch } }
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
    })
}

/** What is heard beside the controllers: the Xbox consoles, and the Bluetooth links that did not say what they are. */
@Composable
private fun ColumnScope.Links(c: GamepadController, now: Long) {
    // The links of the controllers named above are not told twice.
    val named = c.btPads.flatMap { listOfNotNull((it.address and 0xFFFFFF).toInt(), it.called) }
    val others = c.links.filter { it.lap !in named }
    if (c.consoles.isNotEmpty()) SectionCard(padding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 4.dp)) {
        c.consoles.forEachIndexed { i, x ->
            if (i > 0) Hairline()
            OtherRow(
                S(R.string.gp_xbox_host), near(now, x.lastMs), listOfNotNull(Wifi80211.macText(x.address), c.makers[x.address]?.takeIf { it.isNotEmpty() }),
                listOf(S(R.string.zigbee_channel_n, x.channel), db(x.levelDb), agoText(now, x.lastMs)), if (x.pairing) S(R.string.gp_pairing) else null, Sym.Tv,
            )
        }
    }
    if (others.isEmpty()) return
    Text(S(R.string.gp_links), Modifier.padding(start = 4.dp, top = 4.dp), style = rf(14, 20, 600), color = AntTheme.accent.accent)
    SectionCard(padding = PaddingValues(start = 16.dp, end = 16.dp, top = 10.dp, bottom = 4.dp)) {
        Text(S(R.string.gp_links_note), Modifier.padding(bottom = 6.dp), style = rf(12, 16), color = cs.onSurfaceVariant)
        others.take(50).forEach { l ->
            Hairline()
            OtherRow("··:··:··:%02x:%02x:%02x".format(l.lap ushr 16, (l.lap ushr 8) and 0xFF, l.lap and 0xFF), near(now, l.lastMs), emptyList(), listOf(db(l.levelDb), agoText(now, l.lastMs)), null, Sym.Link)
        }
    }
}

/** A HackRF takes this long, or nearly, to go round everything it listens to. */
private const val LIVE_MS = 20_000L
private fun db(v: Float) = "%.0f dB".format(Locale.getDefault(), v)

private fun familyTitle(f: PadFamily): String = when (f) {
    PadFamily.PlayStation -> S(R.string.playstation_controller)
    PadFamily.Xbox -> S(R.string.xbox_controller)
    PadFamily.Nintendo -> "Nintendo · " + S(R.string.gamepad)
    PadFamily.Other -> S(R.string.gamepad)
}

@Composable
private fun OtherRow(title: String, live: Boolean, who: List<String>, facts: List<String>, note: String?, icon: String) {
    Row(Modifier.fillMaxWidth().padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        RowIcon(icon, live)
        RowText(title, who, facts, note, Modifier.weight(1f))
    }
}

@Composable
private fun RowIcon(icon: String, live: Boolean) =
    LeadingIcon(icon, if (live) AntTheme.accent.container else cs.surfaceContainerHighest, if (live) AntTheme.accent.onContainer else cs.onSurfaceVariant, 36.dp, RoundedCornerShape(12.dp), 20.dp)

@Composable
private fun RowText(title: String, who: List<String>, facts: List<String>, note: String?, modifier: Modifier) = Column(modifier) {
    Text(title, style = rf(15, 20, 600, tnum = true), maxLines = 1, overflow = TextOverflow.Ellipsis)
    if (who.isNotEmpty()) Text(who.joinToString(" · "), style = rf(12, 16, tnum = true), color = cs.onSurfaceVariant)
    if (facts.isNotEmpty()) Text(facts.joinToString(" · "), style = rf(11, 16, tnum = true), color = cs.onSurfaceVariant)
    if (note != null) Text(note, style = rf(11, 16), color = AntTheme.accent.accent)
}

/** A controller's line: what is held down shows at its end, then stays there, dimmed, until the next press. A tap draws it whole. */
@Composable
private fun PadRow(l: PadLine) {
    var open by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
    val s = l.state
    val held = s?.let { p -> PadButton.entries.filter { it in p.buttons } }.orEmpty()
    var last by remember { mutableStateOf<List<PadButton>>(emptyList()) }
    LaunchedEffect(held) { if (held.isNotEmpty()) last = held }
    Column(if (s != null) Modifier.fillMaxWidth().clickable { open = !open } else Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth().padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            RowIcon(Sym.Gamepad, l.live)
            RowText(l.title, l.who, l.facts, l.note, Modifier.weight(1f))
            if (s != null) {
                if (held.isEmpty() && last.isEmpty()) Text("—", style = rf(14, 18, 600), color = cs.onSurfaceVariant)
                else ButtonCaps(l.family, held.ifEmpty { last }, held.isNotEmpty(), Modifier.weight(0.8f))
            }
        }
        if (open && s != null) {
            GamepadPicture(l.family, s, Modifier.padding(bottom = 6.dp))
            fun n(v: Float) = "%+.2f".format(Locale.getDefault(), v)
            Text(
                "${l.family.sign(PadButton.L3)} ${n(s.leftX)} ${n(s.leftY)} · ${l.family.sign(PadButton.R3)} ${n(s.rightX)} ${n(s.rightY)} · " +
                    "${l.family.sign(PadButton.L2)} ${(s.leftTrigger * 100).toInt()} % · ${l.family.sign(PadButton.R2)} ${(s.rightTrigger * 100).toInt()} %",
                Modifier.padding(bottom = 10.dp), style = rf(12, 16, tnum = true), color = cs.onSurfaceVariant,
            )
        }
    }
}

/** The buttons as keys, in the controller's own signs: lit while held. */
@Composable
private fun ButtonCaps(family: PadFamily, buttons: List<PadButton>, held: Boolean, modifier: Modifier) {
    val said = buttons.joinToString("  ") { family.sign(it) }
    FlowRow(
        modifier.clearAndSetSemantics { contentDescription = said; selected = held },
        horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.End), verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        buttons.forEach { b ->
            Text(
                family.sign(b),
                Modifier.background(if (held) AntTheme.accent.accent else cs.surfaceContainerHighest, RoundedCornerShape(8.dp)).padding(horizontal = 9.dp, vertical = 4.dp),
                style = rf(14, 18, 600), color = if (held) AntTheme.accent.onAccent else cs.onSurfaceVariant, maxLines = 1,
            )
        }
    }
}

internal class PadDemo(
    val radio: PadRadio, val consoles: List<XboxConsole>, val xboxPads: List<XboxPad>, val btPads: List<BtDevice>, val links: List<BtPiconet>, val makers: Map<Long, String>,
)

/** For the screenshot tests. */
internal fun gamepadDemo(now: Long, radio: PadRadio = PadRadio.Xbox): PadDemo {
    val console = 0x62455A99_8877L
    val pad = 0xA05A5C_123456L
    return PadDemo(
        radio, listOf(XboxConsole(console, 40, false, -52f, now)),
        listOf(
            XboxPad(0x7EED8A_112233L, console, 40, 8_412, 124, true, null, -47f, now),
            XboxPad(0x7EED8A_4455C1L, console, 40, 96, 60, false, PadState(setOf(PadButton.South, PadButton.Up), leftX = 0.6f, leftY = -0.5f), -58f, now - 1_000),
        ),
        listOf(BtDevice(pad, 0x002508, 0x81ABCD, -51f, now - 9_000, now), BtDevice(0x98B6E9_0A0B0CL, 0x002508, null, -66f, now - 30_000, 0)),
        listOf(BtPiconet(0x81ABCD, 912, 88, -50f, now), BtPiconet(0x14D3E0, 240, 31, -69f, now - 1_000)),
        mapOf(pad to "Sony Interactive Entertainment Inc.", 0x98B6E9_0A0B0CL to "Nintendo Co.,Ltd"),
    )
}
