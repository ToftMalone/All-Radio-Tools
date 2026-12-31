package com.allnetworktools.ui.pages.sdr

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import com.allnetworktools.data.sdr.AutoGain
import com.allnetworktools.data.sdr.BtDevice
import com.allnetworktools.data.sdr.BtLink
import com.allnetworktools.data.sdr.BtReceiver
import com.allnetworktools.data.sdr.BtWatch
import com.allnetworktools.data.sdr.FloorGain
import com.allnetworktools.data.sdr.FloorMeter
import com.allnetworktools.data.sdr.OfdmFrame
import com.allnetworktools.data.sdr.OfdmReceiver
import com.allnetworktools.data.sdr.PadButton
import com.allnetworktools.data.sdr.PadPlan
import com.allnetworktools.data.sdr.PadState
import com.allnetworktools.data.sdr.SdrDevice
import com.allnetworktools.data.sdr.SdrHealth
import com.allnetworktools.data.sdr.SdrKind
import com.allnetworktools.data.sdr.SdrRepository
import com.allnetworktools.data.sdr.SdrSettings
import com.allnetworktools.data.sdr.Stays
import com.allnetworktools.data.sdr.Wifi80211
import com.allnetworktools.data.sdr.WifiFrame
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
import com.allnetworktools.util.DebugLog
import com.allnetworktools.util.P
import com.allnetworktools.util.S
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.LockSupport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Game controllers heard over the air. Xbox One and Series talk to their console in Wi-Fi frames of their own
 * ([OfdmReceiver], [XboxWatch]), on one of 27 channels; the others use Bluetooth Classic ([BtReceiver], [BtWatch]), where a
 * device names itself only when it opens a link or answers a search. A HackRF hops through all of it more than once a second
 * ([PadPlan]), its samples flowing on at one rate; a PlutoSDR, too narrow for the Wi-Fi frames, stays on Bluetooth.
 */
class GamepadController(private val context: Context, repo: SdrRepository, scope: CoroutineScope, onAcquire: () -> Unit = {}) :
    SdrRxController(repo, scope, onAcquire, SdrGain(listOf(16, 24, 32, 40), 40, listOf(20, 30, 40), 26, amp = true, profile = com.allnetworktools.data.sdr.GainProfile.Wideband), "sdr-pads") {
    /** The radio cannot hear the Xbox. */
    var bluetoothOnly by mutableStateOf(false)
        private set
    /** The Xbox channel listened to alone; null for all of them. */
    var fixedChannel by mutableStateOf<Int?>(null)
    /** How long the radio takes to go round everything; 0 until known. */
    var roundMs by mutableIntStateOf(0)
        private set
    var xboxPads by mutableStateOf<List<XboxPad>>(emptyList())
        private set
    /** The consoles heard: they show that the radio hears, while no controller is. */
    var consoles by mutableStateOf<List<XboxConsole>>(emptyList())
        private set
    var btPads by mutableStateOf<List<BtDevice>>(emptyList())
        private set
    /** Makers of the addresses heard, from the public list. */
    var makers by mutableStateOf<Map<Long, String>>(emptyMap())
        private set
    private val xbox = XboxWatch()
    private val bt = BtWatch()

    private val pluto get() = SdrSettings.kind == SdrKind.Pluto
    /** Bluetooth channels heard at once. */
    private val width get() = if (pluto) 4 else 20

    override val sampleRate get() = width * 1_000_000
    // A HackRF's usual one, 15 MHz, although the frames are 18 wide: noise and frames fade alike on the edges, so nothing is
    // lost, while the channels next to this one fold onto it 10 dB fainter than through the wider ones. Bluetooth alone
    // goes up to the edges of the little that a PlutoSDR samples.
    override val filterHz get() = if (pluto) sampleRate else super.filterHz
    // The top of the band for Bluetooth, above the Wi-Fi networks' usual channels: links move away from those.
    private val btHz get() = BtLink.channelHz(TOP - width + 1) + (width - 1) * 500_000L

    override fun tuneHz(): Long {
        bluetoothOnly = pluto
        gain.steered = !pluto
        roundMs = 0
        return if (pluto) btHz else QUIET_HZ
    }

    fun canHear(d: SdrDevice?): Boolean = d != null && d.kind.canRun(4_000_000, listOf(2_402_000_000L..2_480_000_000L), d.usb?.productName)

    override fun newSink(): SdrSink = if (pluto) BluetoothSink() else HopSink(fixedChannel)

    /** The gains were changed elsewhere (by hand, or by the amplifier's test): the next hop sets them again. */
    private val regain = AtomicBoolean(false)
    /** Held while gains go to the radio: the amplifier's test and the hops must not mix theirs. */
    private val setting = Any()

    override fun applyGains() {
        if (bluetoothOnly) { super.applyGains(); return }
        regain.set(true)
        val r = activeRadio ?: return
        if (gain.testing) scope.launch(Dispatchers.IO) {
            synchronized(setting) { if (gain.testing) { r.setLnaGain(gain.lna); r.setVgaGain(gain.vga); r.setAmp(gain.ampOn) } }
        }
    }

    private fun newBlue() = BtReceiver(width, threads = 3) { bt.packet(it, System.currentTimeMillis()) }.also { it.firstChannel = TOP - width + 1 }

    /** What is known by now, for the page. */
    private fun publish(nowMs: Long, blue: BtReceiver): List<XboxPad> {
        val p = xbox.pads(nowMs)
        val x = xbox.consoles()
        val d = bt.devices(nowMs).filter { it.isController }
        blue.lookFor(d.flatMap { listOfNotNull((it.address and 0xFFFFFF).toInt(), it.called) }.distinct())
        name(p.map { it.address } + d.map { it.address })
        post { xboxPads = p; consoles = x; btPads = d }
        return p
    }

    private inner class BluetoothSink : SdrSink {
        private val blue = newBlue()
        override fun feed(buf: ByteArray, len: Int) = blue.feed(buf, len)
        override fun tick(nowMs: Long) { publish(nowMs, blue) }
        override fun close() = blue.close()
    }

    /** The radio's stay on a channel ([PadPlan.BLUETOOTH] or an Xbox one), how it was set there, and the frames of an Xbox it gave. */
    private class Stay(val channel: Int, val gain: Int, val amp: Boolean) { var xbox = 0 }

    /**
     * Every Xbox channel and Bluetooth, over and over. A thread of its own moves the radio, and never waits for what is
     * heard: the samples are told apart by when they were taken ([Stays]), so that all the time spent on a channel counts.
     */
    private inner class HopSink(private val fixed: Int?) : SdrSink {
        private val stays = Stays<Stay>()
        private val plan = System.currentTimeMillis().let { now -> PadPlan(XboxRadio.CHANNELS, fixed, xbox.pads(now).filter { now - it.lastMs < KNOWN_MS }.map { it.channel }, now) }
        private val gains = FloorGain()
        private val floor = FloorMeter()
        private val wifi = OfdmReceiver(XboxRadio::mayMatter, onFrame = ::frame)
        private val blue = newBlue()
        private val journal = PadJournal(wifi)
        private val hopper = Thread(::hop, "sdr-pads-hop").apply { isDaemon = true; priority = Thread.MAX_PRIORITY }
        private var hopping = false
        @Volatile private var closed = false
        private var here: Stay? = null
        private var publishedMs = 0L

        override fun feed(buf: ByteArray, len: Int) = Unit

        override fun feed(buf: ByteArray, len: Int, endNs: Long) {
            // From the first samples on: the amplifier's test, when there is one, has begun by then, and goes first.
            if (!hopping) { hopping = true; hopper.start() }
            stays.sort(len, endNs, sampleRate, { s, from, n -> listen(s, buf, from, n) }, ::left)
        }

        private fun listen(s: Stay, buf: ByteArray, from: Int, n: Int) {
            if (s !== here) {
                here = s
                floor.reset()
                if (s.channel == PadPlan.BLUETOOTH) blue.reset() else wifi.reset()
            }
            floor.feed(buf, from, n)
            if (s.channel == PadPlan.BLUETOOTH) blue.feed(buf, n, from) else wifi.feed(buf, n, from)
        }

        /** The last sample of [s] was read. */
        private fun left(s: Stay) {
            if (s !== here) return
            here = null
            val level = floor.level()
            // The amplifier's test sets gains of its own.
            if (level != null && gain.auto && !gain.testing) gains.heard(s.channel, s.gain, level)
            if (s.channel == PadPlan.BLUETOOTH) return
            val now = System.currentTimeMillis()
            plan.heard(s.channel, s.xbox > 0, journal.left(s.channel, s.gain, level, s.xbox), now)
            if (s.xbox > 0 && now - publishedMs >= SHOW_MS) show(now)
        }

        private fun frame(f: OfdmFrame) {
            val s = here ?: return
            val w = Wifi80211.parse(f.mpdu) ?: return
            // As if the gain were always the same.
            val level = f.levelDb - (s.gain + (if (s.amp) 14 else 0) - FloorGain.START)
            if (xbox.frame(w, level, s.channel, System.currentTimeMillis(), f.leanDb)) s.xbox++ else journal.other(w, s.channel)
        }

        private fun show(nowMs: Long) {
            publishedMs = nowMs
            plan.reading = publish(nowMs, blue).any { it.state != null && nowMs - it.lastMs < 2_000 }
        }

        override fun tick(nowMs: Long) {
            show(nowMs)
            val round = (journal.roundNs / 1_000_000).toInt()
            val (l, v) = AutoGain.split(gains.of(fixed ?: XboxRadio.CHANNELS.first()), MAX_LNA)
            post {
                roundMs = round
                if (gain.auto && !gain.testing) { gain.lna = l; gain.vga = v }
            }
            journal.tick(nowMs, gain.ampOn)
        }

        override fun close() {
            closed = true
            LockSupport.unpark(hopper)
            blue.close()
        }

        private fun pause(untilNs: Long) {
            while (!closed) { val left = untilNs - System.nanoTime(); if (left <= 0) return; LockSupport.parkNanos(left) }
        }

        private fun hop() {
            val r = activeRadio ?: return
            var lna = -1
            var vga = -1
            var amp: Boolean? = null

            /** The gains for [channel], those the radio has not yet; null while the amplifier's test has them. */
            fun gainsFor(channel: Int): Stay? = synchronized(setting) {
                if (gain.testing) return null
                if (regain.getAndSet(false)) { lna = -1; vga = -1; amp = null }
                val auto = gain.auto
                val total = if (auto) gains.of(channel) else gain.lna + gain.vga
                val (l, v) = if (auto) AutoGain.split(total, MAX_LNA) else gain.lna to gain.vga
                val a = gain.ampOn
                if (l != lna && r.setLnaGain(l)) lna = l
                if (v != vga && r.setVgaGain(v)) vga = v
                if (a != amp && r.setAmp(a)) amp = a
                Stay(channel, total, a)
            }

            // Null, or another, once the tool has stopped.
            while (!closed && activeRadio === r) {
                val now = System.nanoTime()
                if (gain.testing) { stays.leave(now); pause(now + 2_000_000); continue }
                val stop = plan.next(System.currentTimeMillis())
                stays.leave(now)
                if (!retuneNow(if (stop.channel == PadPlan.BLUETOOTH) btHz else XboxRadio.channelHz(stop.channel))) { pause(now + 300_000_000); continue }
                val stay = gainsFor(stop.channel) ?: continue
                val there = System.nanoTime()
                journal.moved(there, there - now, plan.rounds)
                pause(stays.arrive(stay, there) + stop.ms * 1_000_000L)
            }
        }
    }

    private val named = ConcurrentHashMap.newKeySet<Long>()

    /** Finds the makers of new [addresses]. Not on the samples' thread: the first look reads the whole list. */
    private fun name(addresses: List<Long>) {
        val new = addresses.filter(named::add)
        if (new.isEmpty()) return
        scope.launch(Dispatchers.IO) {
            val table = Wardrive.oui(context)
            val found = new.associateWith { table.vendor(Wifi80211.macText(it)) ?: "" }
            post { makers = makers + found }
        }
    }

    internal fun setForTest(d: PadDemo) {
        bluetoothOnly = false; roundMs = 600; xboxPads = d.xboxPads; consoles = d.consoles; btPads = d.btPads; makers = d.makers
        markRunningForTest()
    }

    private companion object {
        /**
         * Where a HackRF begins, before its first hop: the amplifier's test needs a place where nothing comes and goes, and
         * this is one, between the 2.4 GHz band and the mobile networks above it.
         */
        const val QUIET_HZ = 2_490_000_000L
        /** Bluetooth's last channel. */
        const val TOP = 78
        const val MAX_LNA = 40
        /** At most ten updates of the page a second. */
        const val SHOW_MS = 100L
        /** A controller heard less than this ago is looked for first. */
        const val KNOWN_MS = 600_000L
    }
}

/** For the debug log, a line every ten seconds: how fast the radio goes round, and what each channel gave. */
private class PadJournal(private val wifi: OfdmReceiver) {
    private class Tally { var stays = 0; var preambles = 0; var headers = 0; var frames = 0; var xbox = 0; var gain = 0; var floor = Double.NaN }

    private val tallies = java.util.TreeMap<Int, Tally>()
    /** Good frames that were no Xbox's, or were read beside their own channel. */
    private val others = HashMap<String, Int>()
    private val named = HashSet<Long>()
    private var preambles = 0
    private var headers = 0
    private var frames = 0
    private var sinceMs = 0L
    private var lost = 0L

    // From the thread that moves the radio.
    private var moves = 0
    private var movesNs = 0L
    private var longestNs = 0L
    private var rounds = 0
    private var roundAt = 0L

    /** How long the last round took; 0 before the first. */
    @Volatile var roundNs = 0L
        private set

    @Synchronized fun moved(nowNs: Long, tookNs: Long, rounds: Int) {
        moves++; movesNs += tookNs; longestNs = maxOf(longestNs, tookNs)
        if (rounds == this.rounds) return
        this.rounds = rounds
        if (roundAt != 0L) roundNs = nowNs - roundAt
        roundAt = nowNs
    }

    @Synchronized private fun pace(): String? {
        if (moves == 0) return null
        val s = "$moves stays, round ${roundNs / 1_000_000} ms, move ${movesNs / moves / 1000} us (most ${longestNs / 1000})"
        moves = 0; movesNs = 0; longestNs = 0
        return s
    }

    /** A stay on [channel] is over; true when something spoke there. */
    fun left(channel: Int, gain: Int, floorDb: Double?, xbox: Int): Boolean {
        val t = tallies.getOrPut(channel) { Tally() }
        val spoke = wifi.preambles - preambles
        t.stays++; t.preambles += spoke; t.headers += wifi.headers - headers; t.frames += wifi.frames - frames; t.xbox += xbox; t.gain = gain
        if (floorDb != null) t.floor = floorDb
        preambles = wifi.preambles; headers = wifi.headers; frames = wifi.frames
        return spoke > 0
    }

    /** Its kind, and the maker's part of the address it is for. */
    fun other(f: WifiFrame, channel: Int) {
        val key = "${f.type}.${f.subtype} ${Wifi80211.macText(f.addr1).take(8)}"
        if (key in others || others.size < 200) others[key] = (others[key] ?: 0) + 1
        val from = f.addr2 ?: return
        if (f.isBeacon && named.size < 40 && named.add(from)) DebugLog.i("SDR", "Controllers: nameless network ${Wifi80211.macText(from)} on channel $channel, elements ${Wifi80211.elements(f.body, 12).joinToString { (id, d) -> if (id == 221) "221:" + d.take(4).joinToString("") { b -> "%02x".format(b) } else "$id" }}")
    }

    fun tick(nowMs: Long, amp: Boolean) {
        if (sinceMs == 0L) sinceMs = nowMs
        if (nowMs - sinceMs < 10_000) return
        val pace = pace() ?: return
        val dropped = SdrHealth.snapshot().dropped
        val heard = tallies.entries.filter { it.value.preambles > 0 }.joinToString { (ch, t) ->
            "$ch: ${t.stays}x ${t.preambles}/${t.headers}/${t.frames}${if (t.xbox > 0) "/xbox ${t.xbox}" else ""} at ${t.gain} dB noise ${"%.0f".format(Locale.US, t.floor)}"
        }
        DebugLog.i(
            "SDR",
            "Controllers: $pace, ${(dropped - lost) / 1_000_000} MB dropped, amplifier ${if (amp) "on" else "off"}; ${tallies.size} channels, stays preambles/headers/frames: $heard; " +
                "not read ${wifi.skipped}; others ${others.entries.sortedByDescending { it.value }.take(6).joinToString { "${it.key} x${it.value}" }}",
        )
        sinceMs = nowMs; lost = dropped
        tallies.clear(); others.clear(); wifi.skipped.clear()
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
            listOf(Wifi80211.macText(p.address)), listOfNotNull(S(R.string.zigbee_channel_n, p.channel), p.levelDb.takeIf { !it.isNaN() }?.let(::db), agoText(now, p.lastMs)),
            p.state, when { p.console == null && p.packets > 0 -> S(R.string.gp_pairing); p.state == null && p.encrypted == true -> S(R.string.gp_encrypted); else -> null },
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
            FlowRow(Modifier.padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                when {
                    c.error != null -> HeroChip(c.error!!, AntTheme.net.poor)
                    c.starting -> HeroChip(S(R.string.starting_the_hackrf), AntTheme.net.fair, blink = true)
                    c.running && c.bluetoothOnly -> HeroChip("Bluetooth · 2.48 GHz", AntTheme.net.good, blink = true)
                    c.running -> {
                        HeroChip("Xbox + Bluetooth", AntTheme.net.good, blink = true)
                        val round = c.roundMs.takeIf { it > 0 }?.let { "%.1f s".format(Locale.getDefault(), it / 1000f) }
                        HeroChip(c.fixedChannel?.let { "Xbox · " + S(R.string.zigbee_channel_n, it) } ?: listOfNotNull(S(R.string.zigbee_all_channels), round).joinToString(" · "), AntTheme.net.good)
                    }
                    device == null -> HeroChip(S(R.string.no_hackrf_plugged_in), AntTheme.net.poor)
                    else -> HeroChip(S(R.string.ready, device!!.name), AntTheme.net.good)
                }
                // Only while no controller of theirs is heard: this page is about controllers.
                if (c.xboxPads.none { near(now, it.lastMs) }) c.consoles.filter { near(now, it.lastMs) }.maxByOrNull { it.levelDb }?.let {
                    HeroChip(S(R.string.xbox_console) + " · " + S(R.string.zigbee_channel_n, it.channel), AntTheme.net.good)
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

/** A controller silent for this long is off, or away: a HackRF goes round everything more than once a second. */
private const val LIVE_MS = 10_000L
private fun db(v: Float) = "%.0f dB".format(Locale.getDefault(), v)

private fun familyTitle(f: PadFamily): String = when (f) {
    PadFamily.PlayStation -> S(R.string.playstation_controller)
    PadFamily.Xbox -> S(R.string.xbox_controller)
    PadFamily.Nintendo -> "Nintendo · " + S(R.string.gamepad)
    PadFamily.Other -> S(R.string.gamepad)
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

internal class PadDemo(val xboxPads: List<XboxPad>, val btPads: List<BtDevice>, val makers: Map<Long, String>, val consoles: List<XboxConsole>)

/** For the screenshot tests. */
internal fun gamepadDemo(now: Long): PadDemo {
    val console = 0x62455A99_8877L
    val pad = 0xA05A5C_123456L
    return PadDemo(
        listOf(
            XboxPad(0x7EED8A_112233L, console, 40, 8_412, 124, true, null, -47f, now),
            XboxPad(0x7EED8A_4455C1L, console, 40, 96, 60, false, PadState(setOf(PadButton.South, PadButton.Up), leftX = 0.6f, leftY = -0.5f), -58f, now - 1_000),
        ),
        listOf(BtDevice(pad, 0x002508, 0x81ABCD, -51f, now - 9_000, now), BtDevice(0x98B6E9_0A0B0CL, 0x002508, null, -66f, now - 30_000, 0)),
        mapOf(pad to "Sony Interactive Entertainment Inc.", 0x98B6E9_0A0B0CL to "Nintendo Co.,Ltd"),
        listOf(XboxConsole(console, 40, false, -52f, now)),
    )
}
