package com.allnetworktools.ui.pages.sdr

import com.allnetworktools.ui.components.pictureFit
import android.graphics.Bitmap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.allnetworktools.MainViewModel
import com.allnetworktools.R
import com.allnetworktools.data.sdr.AptDecoder
import com.allnetworktools.data.sdr.AptImage
import com.allnetworktools.data.sdr.AptReceiver
import com.allnetworktools.data.sdr.AptSatellite
import com.allnetworktools.data.sdr.HackRf
import com.allnetworktools.data.sdr.Nrf24
import com.allnetworktools.data.sdr.Nrf24Demod
import com.allnetworktools.data.sdr.Nrf24Kind
import com.allnetworktools.data.sdr.PulseBurst
import com.allnetworktools.data.sdr.PulseReceiver
import com.allnetworktools.data.sdr.SdrDevice
import com.allnetworktools.data.sdr.SdrKind
import com.allnetworktools.data.sdr.SdrRadio
import com.allnetworktools.data.sdr.SdrRepository
import com.allnetworktools.data.sdr.SweepPeak
import com.allnetworktools.data.sdr.SweepSpectrum
import com.allnetworktools.data.sdr.WeakReads
import com.allnetworktools.ui.LocalActions
import com.allnetworktools.ui.components.AntFilterChip
import com.allnetworktools.ui.components.Hairline
import com.allnetworktools.ui.components.LeadingIcon
import com.allnetworktools.ui.components.NoteCard
import com.allnetworktools.ui.components.SectionCard
import com.allnetworktools.ui.components.SectionTitle
import com.allnetworktools.ui.components.wideScreen
import com.allnetworktools.ui.pages.TopBarAction
import com.allnetworktools.ui.theme.AntTheme
import com.allnetworktools.ui.theme.Sym
import com.allnetworktools.ui.theme.cs
import com.allnetworktools.ui.theme.rf
import com.allnetworktools.ui.tools.BtnKind
import com.allnetworktools.ui.tools.HeroCard
import com.allnetworktools.ui.tools.HeroChip
import com.allnetworktools.ui.tools.StartButton
import com.allnetworktools.ui.tools.ToolButton
import com.allnetworktools.ui.tools.ToolButtons
import com.allnetworktools.util.Export
import com.allnetworktools.util.P
import com.allnetworktools.util.S
import java.io.ByteArrayOutputStream
import java.text.DateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// ---------------------------------------------------------------- NOAA APT

/** An APT image as a picture, and as a PNG. */
class AptPicture(val image: AptImage, val bitmap: ImageBitmap, private val raw: Bitmap) {
    fun png(): ByteArray = ByteArrayOutputStream().also { raw.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
}

fun aptPicture(i: AptImage): AptPicture? {
    if (i.lines == 0) return null
    val g = i.grey()
    val px = IntArray(g.size) { val v = g[it].toInt() and 0xFF; (0xFF shl 24) or (v shl 16) or (v shl 8) or v }
    val b = Bitmap.createBitmap(px, AptImage.WIDTH, i.lines, Bitmap.Config.ARGB_8888)
    return AptPicture(i, b.asImageBitmap(), b)
}

/**
 * NOAA APT: the analogue pictures of NOAA 15, 18 and 19 at 137 MHz, drawn line by line during a pass, each line found
 * by its sync. NOAA stopped the three in 2025: the tool is kept for a satellite back on the air, or another APT sender.
 */
class AptController(repo: SdrRepository, scope: CoroutineScope, onAcquire: () -> Unit = {}) :
    SdrRxController(repo, scope, onAcquire, SdrGain(listOf(16, 24, 32, 40), 32, listOf(20, 30, 40), 30, amp = true, profile = com.allnetworktools.data.sdr.GainProfile.Data), "sdr-apt") {
    var satellite by mutableStateOf(AptSatellite.Noaa19)
    var picture by mutableStateOf<AptPicture?>(null)
        private set
    @Volatile private var newWanted = false

    override val sampleRate = AptReceiver.SAMPLE_RATE
    override fun tuneHz() = satellite.hz - sampleRate / 4

    fun newImage() { newWanted = true; picture = null }

    fun choose(s: AptSatellite, device: SdrDevice?) {
        if (s == satellite) return
        val was = running
        if (was) stop()
        satellite = s
        if (was && device != null) start(device)
    }

    override fun newSink(): SdrSink {
        val dec = AptDecoder { }
        val rx = AptReceiver(dec)
        return object : SdrSink {
            override fun feed(buf: ByteArray, len: Int) {
                if (newWanted) { newWanted = false; dec.newImage() }
                rx.feed(buf, len)
            }
            override fun tick(nowMs: Long) {
                // The picture is built only for the page on screen (B: battery); the decoder keeps every line.
                if (!com.allnetworktools.data.sdr.ScreenShown.shows(com.allnetworktools.model.Tool.Apt)) return
                val p = dec.take()?.let(::aptPicture) ?: return
                post { picture = p }
            }
        }
    }

    internal fun setForTest(p: AptPicture?) { picture = p; markRunningForTest() }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun AptTool(vm: MainViewModel) {
    val c = vm.tools.apt
    val device by vm.sdrDevice.collectAsStateWithLifecycle()
    val actions = LocalActions.current
    val p = c.picture
    if (p != null) TopBarAction(Sym.Download) {
        val png = p.png()
        actions.saveFile("apt-${c.satellite.name.lowercase()}-${Export.stamp(p.image.startMs)}.png", "image/png") { png }
    }
    ToolPage("AptTool0", top = {
        HeroCard {
            Text(if (p != null) S(R.string.apt_receiving, P(R.plurals.p_wefax_lines, p.image.lines, p.image.lines)) else "NOAA APT", style = rf(24, 30, 600))
            Text("${c.satellite.label} · ${"%.4f".format(Locale.getDefault(), c.satellite.hz / 1e6)} MHz", style = rf(14, 20, tnum = true))
            Row(Modifier.padding(top = 12.dp)) {
                when {
                    c.error != null -> HeroChip(c.error!!, AntTheme.net.poor)
                    c.starting -> HeroChip(S(R.string.starting_the_hackrf), AntTheme.net.fair, blink = true)
                    c.running && p != null && p.image.synced > 0 -> HeroChip(S(R.string.apt_synced), AntTheme.net.good, blink = true)
                    c.running -> HeroChip(S(R.string.apt_waiting), AntTheme.net.fair, blink = true)
                    device == null -> HeroChip(S(R.string.no_hackrf_plugged_in), AntTheme.net.poor)
                    else -> HeroChip(S(R.string.ready, device!!.name), AntTheme.net.good)
                }
            }
        }
        val d = device
        if (c.running || c.starting) StartButton(S(R.string.stop), Sym.Stop) { c.stop() }
        else StartButton(S(R.string.start_receiving), Sym.PlayArrow, enabled = d != null) { d?.let(c::start) }
    }, main = {
        if (p == null) ReceiveEmpty(c.running || c.starting, Sym.SatelliteAlt, S(R.string.apt_none_yet), S(R.string.apt_none_yet_body))
        else {
            SectionCard {
                Image(p.bitmap, null, Modifier.pictureFit(AptImage.WIDTH.toFloat() / maxOf(p.image.lines, 1)).clip(RoundedCornerShape(12.dp)))
            }
            if (c.running) ToolButtons(ToolButton(S(R.string.apt_new), Sym.Refresh, BtnKind.Outline) { c.newImage() })
        }
    }, settings = {
        SectionCard {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(S(R.string.apt_satellite), style = rf(13, 18, 600), color = cs.onSurfaceVariant)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    AptSatellite.entries.forEach { s -> AntFilterChip(s.label, c.satellite == s, { if (!c.starting) c.choose(s, device) }) }
                }
                GainSettings(c.gain) { c.applyGains() }
            }
        }
        NoteCard(S(R.string.apt_how))
    })
}

// ---------------------------------------------------------------- ProtoView

/** Where on-off keyed remotes and sensors send. */
val PulseBands = listOf(433_920_000L, 868_350_000L, 315_000_000L, 434_420_000L)

/**
 * ProtoView: the pulses of an unknown remote, doorbell or sensor, as they come, with what they look like (PWM, PPM,
 * Manchester, NRZ), the base unit and the bits. After the Mayhem firmware's ProtoView.
 */
class ProtoViewController(repo: SdrRepository, scope: CoroutineScope, onAcquire: () -> Unit = {}) :
    SdrRxController(repo, scope, onAcquire, SdrGain(listOf(16, 24, 32, 40), 32, listOf(20, 30, 40), 30, amp = true, profile = com.allnetworktools.data.sdr.GainProfile.Data), "sdr-protoview") {
    var bursts by mutableStateOf<List<PulseBurst>>(emptyList())
        private set
    var opened by mutableStateOf<PulseBurst?>(null)

    override val sampleRate = PulseReceiver.SAMPLE_RATE
    override val free = FreeFrequency(PulseBands.first(), 1.0, 6000.0)
    override fun tuneHz() = free.nominalHz - sampleRate / 4

    fun choose(hz: Long, device: SdrDevice?) {
        val was = running
        if (was) stop()
        if (hz == free.nominalHz) free.reset() else free.set(hz)
        if (was && device != null) start(device)
    }

    fun clear() { bursts = emptyList(); opened = null }

    override fun newSink(): SdrSink {
        val got = ArrayList<PulseBurst>()
        val rx = PulseReceiver(free.effectiveHz, weak = WeakReads.thread("sdr-pulses-weak")) { synchronized(got) { got += it } }
        return object : SdrSink {
            override fun feed(buf: ByteArray, len: Int) = rx.feed(buf, len)
            override fun tick(nowMs: Long) {
                val add = synchronized(got) { got.toList().also { got.clear() } }
                if (add.isNotEmpty()) post { bursts = (add.reversed() + bursts).take(MAX) }
            }
        }
    }

    internal fun setForTest(list: List<PulseBurst>, open: PulseBurst?) { bursts = list; opened = open; markRunningForTest() }

    companion object { const val MAX = 50 }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ProtoViewTool(vm: MainViewModel) {
    val c = vm.tools.protoView
    TakeHandoff(com.allnetworktools.model.Tool.ProtoView) { c.free.set(it) }
    val device by vm.sdrDevice.collectAsStateWithLifecycle()
    val time = remember { DateFormat.getTimeInstance(DateFormat.MEDIUM) }
    ToolPage("ProtoViewTool0", top = {
        HeroCard {
            Text(if (c.bursts.isEmpty()) "ProtoView" else P(R.plurals.p_pv_bursts, c.bursts.size, c.bursts.size), style = rf(24, 30, 600))
            Text("${"%.3f".format(Locale.getDefault(), c.free.effectiveHz / 1e6)} MHz", style = rf(14, 20, tnum = true))
            Row(Modifier.padding(top = 12.dp)) {
                when {
                    c.error != null -> HeroChip(c.error!!, AntTheme.net.poor)
                    c.starting -> HeroChip(S(R.string.starting_the_hackrf), AntTheme.net.fair, blink = true)
                    c.running -> HeroChip(S(R.string.pv_listening), AntTheme.net.good, blink = true)
                    device == null -> HeroChip(S(R.string.no_hackrf_plugged_in), AntTheme.net.poor)
                    else -> HeroChip(S(R.string.ready, device!!.name), AntTheme.net.good)
                }
            }
        }
        val d = device
        if (c.running || c.starting) StartButton(S(R.string.stop), Sym.Stop) { c.stop() }
        else StartButton(S(R.string.start_receiving), Sym.PlayArrow, enabled = d != null) { d?.let(c::start) }
    }, main = {
        val o = c.opened
        if (o != null) {
            SectionTitle(time.format(Date(o.timeMs)))
            SectionCard {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    PulseTimeline(o)
                    Text(burstSummary(o), style = rf(13, 18, tnum = true), color = cs.onSurfaceVariant)
                    if (o.bits.isNotEmpty()) {
                        Text(S(R.string.pv_bits), style = rf(13, 18, 600))
                        Text(o.bits.chunked(8).joinToString(" "), fontFamily = FontFamily.Monospace, fontSize = 13.sp, lineHeight = 18.sp)
                        Text("0x${o.hex}", fontFamily = FontFamily.Monospace, fontSize = 13.sp)
                    }
                    Text(S(R.string.pv_pulses), style = rf(13, 18, 600))
                    Text(o.pulses.take(200).joinToString(" "), fontFamily = FontFamily.Monospace, fontSize = 12.sp, lineHeight = 16.sp, color = cs.onSurfaceVariant)
                }
            }
            ToolButtons(ToolButton(S(R.string.pv_back), Sym.ArrowBack, BtnKind.Outline) { c.opened = null })
        } else if (c.bursts.isEmpty()) {
            ReceiveEmpty(c.running || c.starting, Sym.Bolt, S(R.string.pv_none_yet), S(R.string.pv_none_yet_body))
        } else {
            SectionCard {
                c.bursts.forEachIndexed { i, b ->
                    if (i > 0) Hairline()
                    Row(Modifier.fillMaxWidth().clickable { c.opened = b }.padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        LeadingIcon(Sym.Bolt, AntTheme.accent.container, AntTheme.accent.onContainer, 40.dp, RoundedCornerShape(12.dp), 22.dp)
                        Column(Modifier.weight(1f)) {
                            Text("${b.coding.label}${if (b.bits.isNotEmpty()) " · 0x${b.hex}" else ""}", style = rf(15, 20, 600), maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text("${time.format(Date(b.timeMs))} · ${burstSummary(b)}", style = rf(12, 16, tnum = true), color = cs.onSurfaceVariant, maxLines = 2)
                        }
                    }
                }
            }
            ToolButtons(ToolButton(S(R.string.clear), Sym.Delete, BtnKind.Outline) { c.clear() })
        }
    }, settings = {
        SectionCard {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(S(R.string.frequency), style = rf(13, 18, 600), color = cs.onSurfaceVariant)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    PulseBands.forEach { hz -> AntFilterChip("${"%.2f".format(Locale.getDefault(), hz / 1e6)} MHz", c.free.effectiveHz == hz, { if (!c.starting) c.choose(hz, device) }) }
                }
                FreeFrequencySettings(c.free, c.running || c.starting)
                GainSettings(c.gain) { c.applyGains() }
            }
        }
        NoteCard(S(R.string.pv_how))
    })
}

private fun burstSummary(b: PulseBurst): String = listOfNotNull(
    P(R.plurals.p_pv_pulses, b.pulses.size, b.pulses.size),
    if (b.unitUs > 0) S(R.string.pv_unit, b.unitUs) else null,
    if (b.bits.isNotEmpty()) P(R.plurals.p_pv_bits, b.bits.length, b.bits.length) else null,
    if (b.repeats > 1) "×${b.repeats}" else null,
    "%.0f dB".format(Locale.getDefault(), b.levelDb),
).joinToString(" · ")

/** The pulses drawn as levels, wide enough to see each; scrolls sideways. */
@Composable
private fun PulseTimeline(b: PulseBurst) {
    val total = b.durationUs.coerceAtLeast(1)
    val shortest = (b.pulses.minOrNull() ?: 1).coerceAtLeast(1)
    // The shortest pulse 6 dp wide, the whole at most 4000 dp.
    val widthDp = (total.toFloat() / shortest * 6f).coerceIn(300f, 4000f)
    val line = AntTheme.accent.accent
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).clip(RoundedCornerShape(8.dp)).background(cs.surfaceContainerLow)) {
        Canvas(Modifier.width(widthDp.dp).height(72.dp).padding(8.dp)) {
            var x = 0f
            val k = size.width / total
            var prevY = size.height
            b.pulses.forEachIndexed { i, d ->
                val y = if (i % 2 == 0) 0f else size.height
                val w = d * k
                drawLine(line, Offset(x, prevY), Offset(x, y), 2f)
                drawLine(line, Offset(x, y), Offset(x + w, y), 2f)
                if (i % 2 == 0) drawRect(line.copy(alpha = 0.15f), Offset(x, 0f), Size(w, size.height))
                x += w
                prevY = y
            }
            drawLine(line, Offset(x, prevY), Offset(x, size.height), 2f)
        }
    }
}

// ---------------------------------------------------------------- nRF24

/** A wireless mouse, keyboard or other nRF24 device heard. */
data class Nrf24Device(val address: String, val kind: Nrf24Kind, val channels: Set<Int>, val packets: Int, val lastSeenMs: Long, val levelDb: Float)

/**
 * Wireless mice and keyboards on nRF24 (Logitech Unifying, Microsoft, the cheap ones): the 2.4 GHz channels in turn,
 * 2 Mbit/s packets found by their CRC without knowing their address. Which devices are around, of what kind, on which
 * channels; and whether their mouse frames are open to MouseJack. Detection only: no keystroke is shown.
 * Needs a HackRF (2.4 GHz).
 */
class Nrf24Controller(repo: SdrRepository, scope: CoroutineScope, onAcquire: () -> Unit = {}) :
    SdrRxController(repo, scope, onAcquire, SdrGain(listOf(16, 24, 32, 40), 32, listOf(20, 30, 40), 30, amp = true, profile = com.allnetworktools.data.sdr.GainProfile.Wideband), "sdr-nrf24") {
    var devices by mutableStateOf<List<Nrf24Device>>(emptyList())
        private set
    var channel by mutableIntStateOf(CHANNELS.first())
        private set

    override val sampleRate = Nrf24Demod.SAMPLE_RATE
    override fun tuneHz() = Nrf24.channelHz(CHANNELS.first())

    override fun newSink(): SdrSink {
        val seen = LinkedHashMap<String, Nrf24Device>()
        val demod = Nrf24Demod { p ->
            val now = System.currentTimeMillis()
            val k = Nrf24.kind(p.payload)
            val old = seen[p.addressText]
            seen[p.addressText] = Nrf24Device(
                p.addressText, if (old != null && k == Nrf24Kind.Other) old.kind else k, (old?.channels ?: emptySet()) + p.channel,
                (old?.packets ?: 0) + 1, now, p.levelDb,
            )
        }
        demod.channel = CHANNELS.first()
        val re = FloatArray(65_536); val im = FloatArray(re.size)
        var samples = 0L
        var idx = 0
        var hopping = false
        return object : SdrSink {
            override fun feed(buf: ByteArray, len: Int) {
                if (hopping) return
                demod.feed(buf, len, re, im)
                samples += len / 2
                // The next channel after a dwell: a mouse sends every few ms while it moves, a keyboard on each key.
                if (samples >= DWELL) {
                    samples = 0
                    idx = (idx + 1) % CHANNELS.size
                    val ch = CHANNELS[idx]
                    hopping = true
                    retune(Nrf24.channelHz(ch)) { demod.channel = ch; hopping = false; post { channel = ch } }
                }
            }
            override fun tick(nowMs: Long) {
                val list = seen.values.sortedByDescending { it.lastSeenMs }
                post { devices = list }
            }
        }
    }

    internal fun setForTest(list: List<Nrf24Device>) { devices = list; markRunningForTest() }

    companion object {
        /** 2402 to 2480 MHz every 2 MHz, and the Logitech channels first. */
        val CHANNELS: List<Int> = (listOf(5, 8, 14, 17, 32, 35, 41, 44, 62, 65, 71, 74) + (2..80 step 3)).distinct()
        /** 80 ms a channel. */
        const val DWELL = Nrf24Demod.SAMPLE_RATE / 1000L * 80
    }
}

@Composable
fun Nrf24Tool(vm: MainViewModel) {
    val c = vm.tools.nrf24
    val device by vm.sdrDevice.collectAsStateWithLifecycle()
    val time = remember { DateFormat.getTimeInstance(DateFormat.MEDIUM) }
    val hackrf = device?.kind == SdrKind.HackRf
    ToolPage("Nrf24Tool0", top = {
        HeroCard {
            Text(if (c.devices.isEmpty()) "nRF24" else P(R.plurals.p_nrf_devices, c.devices.size, c.devices.size), style = rf(24, 30, 600))
            Text(S(R.string.nrf_channel, c.channel, (2400 + c.channel).toString()), style = rf(14, 20, tnum = true))
            Row(Modifier.padding(top = 12.dp)) {
                when {
                    c.error != null -> HeroChip(c.error!!, AntTheme.net.poor)
                    c.starting -> HeroChip(S(R.string.starting_the_hackrf), AntTheme.net.fair, blink = true)
                    c.running -> HeroChip(S(R.string.nrf_scanning), AntTheme.net.good, blink = true)
                    device == null -> HeroChip(S(R.string.no_hackrf_plugged_in), AntTheme.net.poor)
                    !hackrf -> HeroChip(S(R.string.nrf_needs_hackrf), AntTheme.net.poor)
                    else -> HeroChip(S(R.string.ready, device!!.name), AntTheme.net.good)
                }
            }
        }
        val d = device
        if (c.running || c.starting) StartButton(S(R.string.stop), Sym.Stop) { c.stop() }
        else StartButton(S(R.string.start_receiving), Sym.PlayArrow, enabled = d != null && hackrf) { d?.let(c::start) }
    }, main = {
        if (c.devices.isEmpty()) ReceiveEmpty(c.running || c.starting, Sym.Mouse, S(R.string.nrf_none_yet), S(R.string.nrf_none_yet_body))
        else SectionCard {
            c.devices.forEachIndexed { i, dv ->
                if (i > 0) Hairline()
                Row(Modifier.fillMaxWidth().padding(vertical = 10.dp), verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    val icon = when (dv.kind) { Nrf24Kind.LogitechMouse -> Sym.Mouse; Nrf24Kind.LogitechKeyboard, Nrf24Kind.Microsoft -> Sym.Keyboard; else -> Sym.SettingsInputAntenna }
                    LeadingIcon(icon, AntTheme.accent.container, AntTheme.accent.onContainer, 40.dp, RoundedCornerShape(12.dp), 22.dp)
                    Column(Modifier.weight(1f)) {
                        Text(kindLabel(dv.kind), style = rf(15, 20, 600))
                        Text(dv.address, style = rf(13, 18, tnum = true), fontFamily = FontFamily.Monospace)
                        Text(
                            listOf(
                                S(R.string.nrf_channels, dv.channels.sorted().joinToString(", ")),
                                "×${dv.packets}", "%.0f dB".format(Locale.getDefault(), dv.levelDb), time.format(Date(dv.lastSeenMs)),
                            ).joinToString(" · "),
                            style = rf(12, 16, tnum = true), color = cs.onSurfaceVariant,
                        )
                        if (Nrf24.unencryptedMouse(dv.kind)) Text(S(R.string.nrf_mousejack), Modifier.padding(top = 4.dp), style = rf(12, 16, 600), color = AntTheme.net.fair)
                    }
                }
            }
        }
    }, settings = {
        SectionCard { GainSettings(c.gain) { c.applyGains() } }
        NoteCard(S(R.string.nrf_how))
    })
}

@Composable
private fun kindLabel(k: Nrf24Kind): String = when (k) {
    Nrf24Kind.LogitechMouse -> S(R.string.nrf_logitech_mouse)
    Nrf24Kind.LogitechKeyboard -> S(R.string.nrf_logitech_keyboard)
    Nrf24Kind.Logitech -> "Logitech Unifying"
    Nrf24Kind.Microsoft -> S(R.string.nrf_microsoft)
    Nrf24Kind.Other -> S(R.string.nrf_other)
}

// ---------------------------------------------------------------- Looking Glass

/** A range for the wide sweep. */
data class GlassRange(val label: Int, val loMhz: Int, val hiMhz: Int)

val GlassRanges = listOf(
    GlassRange(R.string.hunt_all, 0, 6000),
    GlassRange(R.string.hunt_vhf_uhf, 0, 1000),
    GlassRange(R.string.hunt_cellular, 700, 2700),
    GlassRange(R.string.glass_ism, 400, 940),
    GlassRange(R.string.hunt_wifi, 2400, 2500),
    GlassRange(R.string.hunt_58, 5640, 5940),
)

/**
 * The real frequencies this range covers with the radio's converter, null when it takes them out of the HackRF's reach. The
 * whole range is all the HackRF reaches: with a downconverter, that may be far above 6 GHz.
 */
internal fun GlassRange.real(converterHz: Long = com.allnetworktools.data.sdr.SdrSettings.converterHz): Pair<Int, Int>? =
    SweepSpectrum.reach(loMhz, if (this === GlassRanges.first()) Int.MAX_VALUE else hiMhz, converterHz)

/**
 * Looking Glass: the HackRF's own sweep, the whole of a range several times a second (up to 6 GHz), as a spectrum,
 * a waterfall, and the strongest carriers; tapping one opens it in Listen. HackRF only: the sweep is its firmware's.
 */
class GlassController(private val repo: SdrRepository, private val scope: CoroutineScope, private val onAcquire: () -> Unit = {}) : SdrErrorHolder {
    val gain = SdrGain(listOf(0, 8, 16, 24, 32, 40), 24, listOf(10, 20, 30, 40), 24, amp = false, profile = com.allnetworktools.data.sdr.GainProfile.Wideband)
    var range by mutableStateOf(GlassRanges.first())
    var running by mutableStateOf(false)
        private set
    var starting by mutableStateOf(false)
        private set
    var error by mutableStateOf<String?>(null)
        private set
    var spectrum by mutableStateOf<FloatArray?>(null)
        private set
    var hold by mutableStateOf<FloatArray?>(null)
        private set
    var holdOn by mutableStateOf(false)
    var waterfall by mutableStateOf<ImageBitmap?>(null)
        private set
    var peaks by mutableStateOf<List<SweepPeak>>(emptyList())
        private set
    var sweeps by mutableIntStateOf(0)
        private set
    var perSecond by mutableStateOf(0f)
        private set
    var swept by mutableStateOf(0 to 0)
        private set

    override fun forgetError() { error = null }

    private var radio: SdrRadio? = null
    @Volatile private var dsp = false
    private var gen = 0
    val active get() = running || starting

    fun start(device: SdrDevice) {
        if (active) return
        if (device.kind != SdrKind.HackRf) { error = S(R.string.glass_needs_hackrf); return }
        // The sweep goes past the wrapped radio, which adds the converter's offset for the other tools: here it is added below.
        val converter = com.allnetworktools.data.sdr.SdrSettings.converterHz
        val real = range.real(converter) ?: run { error = S(R.string.glass_out_of_reach); return }
        onAcquire()
        error = null
        starting = true
        val g = ++gen
        scope.launch {
            try {
                if (!repo.hasPermission(device) && !repo.requestPermission(device)) { error = S(R.string.usb_access_to_the_hackrf_refused); return@launch }
                if (g != gen) return@launch
                val r = withContext(Dispatchers.IO) { repo.open(device) } ?: run { error = sdrOpenError(); return@launch }
                // open() hands back the radio wrapped (ManagedRadio): the HackRF is inside it.
                val h = (r as? com.allnetworktools.data.sdr.ManagedRadio)?.hackRf ?: r as? HackRf ?: run { withContext(Dispatchers.IO) { r.close() }; error = S(R.string.glass_needs_hackrf); return@launch }
                if (g != gen) { withContext(Dispatchers.IO) { r.close() }; return@launch }
                val (lo, hi) = SweepSpectrum.hardwarePlan(real.first, real.second, converter)
                val shift = converter / 1e6
                swept = (lo - shift).roundToInt().coerceAtLeast(0) to (hi - shift).roundToInt()
                val spec = SweepSpectrum(lo, hi)
                val ok = withContext(Dispatchers.IO) { h.setLnaGain(gain.lna) && h.setVgaGain(gain.vga) && h.setAmp(gain.ampOn) }
                if (!ok) {
                    val why = com.allnetworktools.data.sdr.sdrFailureText(r.lastFailure)
                    withContext(Dispatchers.IO) { r.close() }
                    if (g == gen) error = why
                    return@launch
                }
                // Stopped while the gains were being set: this start is void.
                if (g != gen) { withContext(Dispatchers.IO) { r.close() }; return@launch }
                radio = r
                spectrum = null; hold = null; waterfall = null; peaks = emptyList(); sweeps = 0
                pipeline(h, spec, converter)
                // Null when the sweep did not start: the tool is already stopped.
                running = radio != null
            } finally { starting = false }
        }
    }

    private fun pipeline(h: HackRf, spec: SweepSpectrum, converterHz: Long) {
        val free = ArrayBlockingQueue<ByteArray>(16)
        val full = ArrayBlockingQueue<Pair<ByteArray, Int>>(16)
        repeat(16) { free.add(ByteArray(262_144)) }
        dsp = true
        Thread({
            val rows = ArrayDeque<FloatArray>()
            var held: FloatArray? = null
            var t0 = System.currentTimeMillis()
            var n0 = 0
            var lastPost = 0L
            val pace = com.allnetworktools.data.sdr.DrawingPace(1)
            while (dsp) dspStep {
                val (b, n) = full.poll(200, TimeUnit.MILLISECONDS) ?: return@dspStep
                // Looking Glass only draws: out of sight, its blocks are handed back unread (B: battery).
                if (!com.allnetworktools.data.sdr.ScreenShown.shows(com.allnetworktools.model.Tool.Glass)) { free.offer(b); return@dspStep }
                free.lend(b) {
                    val began = System.nanoTime()
                    spec.feed(b, n) { db ->
                        val small = SweepSpectrum.shrink(db, POINTS)
                        held = held?.let { hh -> FloatArray(POINTS) { maxOf(hh[it], small[it]) } } ?: small
                        rows.addFirst(small)
                        while (rows.size > ROWS) rows.removeLast()
                        val now = System.currentTimeMillis()
                        // The screen at most 5 times a second, whatever the sweep rate.
                        if (now - lastPost >= 200) {
                            lastPost = now
                            // All the sweeps since the last post: the line and the list have the time the waterfall's rows lack.
                            val look = spec.look({ spec.hzOf(it) - converterHz })
                            val line = look?.let { SweepSpectrum.shrink(it.db, POINTS) } ?: small
                            val pk = look?.peaks.orEmpty().filter { it.hz > 0 }
                            val wf = waterfallBitmap(rows)
                            val hd = held.copyOf()
                            val count = spec.sweeps
                            if (now - t0 >= 2000) { val rate = (count - n0) * 1000f / (now - t0); t0 = now; n0 = count; scope.launch { perSecond = rate } }
                            scope.launch { spectrum = line; hold = hd; waterfall = wf; peaks = pk; sweeps = count }
                        }
                    }
                    pace.spent(System.nanoTime() - began, n / 2, HackRf.SWEEP_STEP_HZ)
                    spec.ffts = SweepSpectrum.FFTS shr pace.cut
                }
            }
        }, "sdr-glass").start()
        gain.attach { applyGains() }
        // The sweep goes past the wrapped radio, so it reports to the session itself.
        var first = true
        val started = h.startSweep(
            listOf(spec.startMhz to spec.stopMhz),
            { data, len ->
                if (first) { first = false; com.allnetworktools.data.sdr.SdrSession.receptionStarted() }
                free.poll()?.let { b -> val m = minOf(len, b.size); System.arraycopy(data, 0, b, 0, m); full.offer(b to m) }
            },
            // Still running: the link went by itself, nobody pressed Stop.
            { msg -> scope.launch { if (running) com.allnetworktools.data.sdr.SdrSession.linkLost(msg); error = msg; stop() } },
        )
        if (!started) {
            val why = h.lastFailure
            error = if (why == com.allnetworktools.data.sdr.SdrFailure.NoAnswer) com.allnetworktools.data.sdr.sdrFailureText(why) else S(R.string.glass_refused)
            stop()
        }
    }

    fun applyGains() {
        val r = radio ?: return
        val lna = gain.lna; val vga = gain.vga; val amp = gain.ampOn
        scope.launch(Dispatchers.IO) { r.setLnaGain(lna); r.setVgaGain(vga); r.setAmp(amp) }
    }

    fun clearHold() { hold = null }

    fun stop() {
        gen++
        dsp = false
        val r = radio
        radio = null
        running = false
        if (r != null) scope.launch(Dispatchers.IO) { r.close() }
    }

    internal fun setForTest(db: FloatArray, peaks: List<SweepPeak>, sweeps: Int, range: Pair<Int, Int>) {
        spectrum = SweepSpectrum.shrink(db, POINTS); this.peaks = peaks; this.sweeps = sweeps; swept = range; running = true; perSecond = 4.2f
        val rows = ArrayDeque<FloatArray>().apply { repeat(ROWS) { k -> addLast(FloatArray(POINTS) { i -> spectrum!![i] - (k % 7) * 1.5f }) } }
        waterfall = waterfallBitmap(rows)
    }

    companion object {
        const val POINTS = 1024
        const val ROWS = 160

        /** Rows of dB as colours, from deep blue (quiet, -105 dBFS) through green and yellow to red (loud, -30 dBFS). */
        fun waterfallBitmap(rows: Collection<FloatArray>): ImageBitmap {
            val w = POINTS
            val h = maxOf(1, rows.size)
            val px = IntArray(w * h)
            rows.forEachIndexed { y, r ->
                for (x in 0 until w) {
                    val t = ((r[x] + 105f) / 75f).coerceIn(0f, 1f)
                    px[y * w + x] = heat(t)
                }
            }
            return Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888).asImageBitmap()
        }

        private fun heat(t: Float): Int {
            val stops = floatArrayOf(0f, 0.35f, 0.6f, 0.8f, 1f)
            val cols = intArrayOf(0x0B1026, 0x1E4FA0, 0x2FB86E, 0xF2D64B, 0xE5483B)
            var i = 0
            while (i < stops.size - 2 && t > stops[i + 1]) i++
            val f = ((t - stops[i]) / (stops[i + 1] - stops[i])).coerceIn(0f, 1f)
            fun ch(c: Int, s: Int) = (c shr s) and 0xFF
            val r = (ch(cols[i], 16) + (ch(cols[i + 1], 16) - ch(cols[i], 16)) * f).toInt()
            val g = (ch(cols[i], 8) + (ch(cols[i + 1], 8) - ch(cols[i], 8)) * f).toInt()
            val b = (ch(cols[i], 0) + (ch(cols[i + 1], 0) - ch(cols[i], 0)) * f).toInt()
            return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun GlassTool(vm: MainViewModel) {
    val c = vm.tools.glass
    val device by vm.sdrDevice.collectAsStateWithLifecycle()
    val hackrf = device?.kind == SdrKind.HackRf
    ToolPage("GlassTool0", top = {
        HeroCard {
            Text("Looking Glass", style = rf(24, 30, 600))
            val (lo, hi) = if (c.running) c.swept else c.range.real() ?: (c.range.loMhz to c.range.hiMhz)
            Text(
                listOfNotNull(
                    "$lo – $hi MHz",
                    if (c.sweeps > 0) P(R.plurals.p_hunt_sweeps, c.sweeps, c.sweeps) else null,
                    if (c.perSecond > 0) S(R.string.glass_rate, "%.1f".format(Locale.getDefault(), c.perSecond)) else null,
                ).joinToString(" · "),
                style = rf(14, 20, tnum = true),
            )
            Row(Modifier.padding(top = 12.dp)) {
                when {
                    c.error != null -> HeroChip(c.error!!, AntTheme.net.poor)
                    c.starting -> HeroChip(S(R.string.starting_the_hackrf), AntTheme.net.fair, blink = true)
                    c.running -> HeroChip(S(R.string.glass_sweeping), AntTheme.net.good, blink = true)
                    device == null -> HeroChip(S(R.string.no_hackrf_plugged_in), AntTheme.net.poor)
                    !hackrf -> HeroChip(S(R.string.glass_needs_hackrf), AntTheme.net.poor)
                    else -> HeroChip(S(R.string.ready, device!!.name), AntTheme.net.good)
                }
            }
        }
        val d = device
        if (c.active) StartButton(S(R.string.stop), Sym.Stop) { c.stop() }
        else StartButton(S(R.string.glass_start), Sym.PlayArrow, enabled = d != null && hackrf) { d?.let(c::start) }
    }, main = {
        // In a wide window the spectrum and the waterfall share the height, both in view on a phone on its side too.
        val room = androidx.compose.ui.platform.LocalConfiguration.current.screenHeightDp - 200
        val plot = if (wideScreen) (room / 2).coerceIn(100, 300) else 180
        val fall = if (wideScreen) (room / 2 - 20).coerceIn(90, 280) else 160
        SpectrumView(c.spectrum, if (c.holdOn) c.hold else null, null, null, height = plot)
        val (lo, hi) = if (c.running) c.swept else c.range.real() ?: (c.range.loMhz to c.range.hiMhz)
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp)) {
            Text("$lo", style = rf(11, 14, tnum = true), color = cs.onSurfaceVariant)
            Text("${(lo + hi) / 2}", Modifier.weight(1f), style = rf(11, 14, tnum = true), color = cs.onSurfaceVariant, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
            Text("$hi MHz", style = rf(11, 14, tnum = true), color = cs.onSurfaceVariant)
        }
        c.waterfall?.let { wf ->
            Image(wf, null, Modifier.fillMaxWidth().height(fall.dp).clip(RoundedCornerShape(16.dp)), contentScale = androidx.compose.ui.layout.ContentScale.FillBounds)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            AntFilterChip(S(R.string.glass_max_hold), c.holdOn, { c.holdOn = !c.holdOn; if (!c.holdOn) c.clearHold() })
        }
        if (c.peaks.isNotEmpty()) {
            SectionTitle(S(R.string.glass_strongest))
            SectionCard {
                c.peaks.forEachIndexed { i, p ->
                    if (i > 0) Hairline()
                    Row(
                        Modifier.fillMaxWidth().clickable {
                            c.stop()
                            vm.tools.listen.listenAt(p.hz)
                            vm.navigate { it.copy(page = com.allnetworktools.Page.ToolPage(com.allnetworktools.model.Tool.Listen)) }
                        }.padding(vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(hzLabel(p.hz), Modifier.weight(1f), style = rf(15, 20, 600, tnum = true))
                        Text("%.0f dBFS".format(Locale.getDefault(), p.db), style = rf(13, 18, tnum = true), color = cs.onSurfaceVariant)
                        com.allnetworktools.ui.components.Symbol(Sym.Headphones, Modifier.padding(start = 10.dp), size = 20.dp, tint = cs.onSurfaceVariant)
                    }
                }
            }
        }
    }, settings = {
        SectionCard {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(S(R.string.glass_range), style = rf(13, 18, 600), color = cs.onSurfaceVariant)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    GlassRanges.forEach { r -> val (rl, rh) = r.real() ?: (r.loMhz to r.hiMhz); AntFilterChip("${S(r.label)} ($rl–$rh)", c.range == r, { if (!c.active) c.range = r }) }
                }
                GainSettings(c.gain) { c.applyGains() }
            }
        }
        NoteCard(S(R.string.glass_how))
    })
}
