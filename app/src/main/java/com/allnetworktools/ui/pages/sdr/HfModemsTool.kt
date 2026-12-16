package com.allnetworktools.ui.pages.sdr

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.allnetworktools.MainViewModel
import com.allnetworktools.R
import com.allnetworktools.data.sdr.HfAudioFront
import com.allnetworktools.data.sdr.RttyDecoder
import com.allnetworktools.data.sdr.RttyMode
import com.allnetworktools.data.sdr.SdrRepository
import com.allnetworktools.data.sdr.WefaxDecoder
import com.allnetworktools.data.sdr.WefaxPicture
import com.allnetworktools.data.sdr.WefaxStations
import com.allnetworktools.ui.LocalActions
import com.allnetworktools.ui.components.AntFilterChip
import com.allnetworktools.ui.components.SectionCard
import com.allnetworktools.ui.components.Symbol
import com.allnetworktools.ui.pages.PageColumn
import com.allnetworktools.ui.pages.TopBarAction
import com.allnetworktools.ui.theme.AntTheme
import com.allnetworktools.ui.theme.Sym
import com.allnetworktools.ui.theme.cs
import com.allnetworktools.ui.theme.rf
import com.allnetworktools.ui.tools.HeroCard
import com.allnetworktools.ui.tools.HeroChip
import com.allnetworktools.ui.tools.StartButton
import com.allnetworktools.ui.tools.ToolButton
import com.allnetworktools.ui.tools.ToolButtons
import com.allnetworktools.ui.tools.BtnKind
import com.allnetworktools.util.Export
import com.allnetworktools.util.P
import com.allnetworktools.util.S
import java.io.ByteArrayOutputStream
import java.text.DateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.CoroutineScope

/** A weather chart, as a picture: the lines rolled so each begins where the phasing put it. */
class WefaxChart(val picture: WefaxPicture, val bitmap: ImageBitmap, private val raw: Bitmap) {
    fun png(): ByteArray = ByteArrayOutputStream().also { raw.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
}

fun wefaxChart(p: WefaxPicture): WefaxChart? {
    if (p.lines == 0) return null
    val w = p.width
    val px = IntArray(w * p.lines)
    for (y in 0 until p.lines) for (x in 0 until w) {
        // A line runs from the offset to the next line's offset.
        val i = y * w + x + p.offset
        val g = if (i < p.pixels.size) p.pixels[i].toInt() and 0xFF else 255
        px[y * w + x] = (0xFF shl 24) or (g shl 16) or (g shl 8) or g
    }
    val b = Bitmap.createBitmap(px, w, p.lines, Bitmap.Config.ARGB_8888)
    return WefaxChart(p, b.asImageBitmap(), b)
}

/**
 * Weather charts by radio fax, from the HF stations of the met offices and navies (DWD, Northwood, NOAA…): the dial
 * 1.9 kHz below the station, a chart begun by its start tone (or by hand when joined after it), lines aligned by its
 * phasing, ended by its stop tone. Charts are kept for the session; each can be saved as a PNG.
 */
class WefaxController(repo: SdrRepository, scope: CoroutineScope, onAcquire: () -> Unit = {}) :
    SdrRxController(repo, scope, onAcquire, SdrGain(listOf(16, 24, 32, 40), 32, listOf(20, 30, 40), 30, amp = true), "sdr-wefax") {
    var charts by mutableStateOf<List<WefaxChart>>(emptyList())
        private set
    var receiving by mutableStateOf(false)
        private set
    var levelDb by mutableStateOf<Double?>(null)
        private set
    @Volatile private var beginWanted = false

    override val sampleRate = HfAudioFront.SAMPLE_RATE
    override val free = FreeFrequency(WefaxStations.ALL.first().hz, 1.0, 30.0)
    override fun tuneHz() = free.nominalHz - WefaxDecoder.CENTRE_HZ.toLong() - sampleRate / 4

    /** Starts drawing now: a chart joined after its start tone. */
    fun beginNow() { beginWanted = true }

    fun choose(hz: Long, device: com.allnetworktools.data.sdr.SdrDevice?) {
        val was = running
        if (was) stop()
        if (hz == free.nominalHz) free.reset() else free.set(hz)
        if (was && device != null) start(device)
    }

    override fun newSink(): SdrSink {
        var latest: WefaxPicture? = null
        val dec = WefaxDecoder { p -> latest = p }
        val front = HfAudioFront { r, i, n -> dec.feed(r, i, n) }
        return object : SdrSink {
            override fun feed(buf: ByteArray, len: Int) {
                if (beginWanted) { beginWanted = false; dec.begin() }
                front.feed(buf, len)
            }
            override fun tick(nowMs: Long) {
                // The picture is built only for the page on screen; out of sight, the latest waits (B: battery).
                val p = latest
                val shown = com.allnetworktools.data.sdr.ScreenShown.shows(com.allnetworktools.model.Tool.Wefax)
                if (shown || p?.done == true) latest = null
                val chart = if (shown || p?.done == true) p?.let(::wefaxChart) else null
                val on = dec.receiving
                val level = front.levelDb
                post {
                    receiving = on
                    levelDb = level
                    if (chart != null) charts = listOf(chart) + charts.filter { it.picture.id != chart.picture.id }.take(MAX - 1)
                }
            }
        }
    }

    internal fun setForTest(list: List<WefaxChart>, receiving: Boolean) { charts = list; this.receiving = receiving; markRunningForTest() }

    companion object { const val MAX = 12 }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun WefaxTool(vm: MainViewModel) {
    val c = vm.tools.wefax
    val device by vm.sdrDevice.collectAsStateWithLifecycle()
    val actions = LocalActions.current
    val time = DateFormat.getTimeInstance(DateFormat.SHORT)
    PageColumn {
        val current = c.charts.firstOrNull { !it.picture.done }
        HeroCard {
            Text(if (c.receiving && current != null) S(R.string.wefax_receiving, P(R.plurals.p_wefax_lines, current.picture.lines, current.picture.lines)) else S(R.string.wefax_title), style = rf(24, 30, 600))
            val st = WefaxStations.ALL.firstOrNull { it.hz == c.free.effectiveHz }
            Text(
                listOfNotNull(st?.name, "${"%.1f".format(Locale.getDefault(), c.free.effectiveHz / 1e3)} kHz", c.levelDb?.let { "%.0f dBFS".format(Locale.getDefault(), it) }).joinToString(" · "),
                style = rf(14, 20, tnum = true),
            )
            Row(Modifier.padding(top = 12.dp)) {
                when {
                    c.error != null -> HeroChip(c.error!!, AntTheme.net.poor)
                    c.starting -> HeroChip(S(R.string.starting_the_hackrf), AntTheme.net.fair, blink = true)
                    c.running && c.receiving -> HeroChip(S(R.string.wefax_drawing), AntTheme.net.good, blink = true)
                    c.running -> HeroChip(S(R.string.wefax_waiting), AntTheme.net.fair, blink = true)
                    device == null -> HeroChip(S(R.string.no_hackrf_plugged_in), AntTheme.net.poor)
                    else -> HeroChip(S(R.string.ready, device!!.name), AntTheme.net.good)
                }
            }
        }
        val d = device
        if (c.running || c.starting) StartButton(S(R.string.stop), Sym.Stop) { c.stop() }
        else StartButton(S(R.string.start_receiving), Sym.PlayArrow, enabled = d != null) { d?.let(c::start) }
        val tab = ToolTabRow("WefaxTool0", map = false)
        if (tab == ToolTab.Main) {
            if (c.running && !c.receiving) ToolButtons(ToolButton(S(R.string.wefax_start_now), Sym.PlayArrow, BtnKind.Outline) { c.beginNow() })
            if (c.charts.isEmpty()) {
                ReceiveEmpty(c.running || c.starting, Sym.Cloud, S(R.string.wefax_none_yet), S(R.string.wefax_none_yet_body))
            } else {
                c.charts.forEach { ch ->
                    SectionCard {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Image(
                                ch.bitmap, null,
                                Modifier.fillMaxWidth().aspectRatio(ch.picture.width.toFloat() / maxOf(ch.picture.lines, 1) * 0.8f).clip(RoundedCornerShape(12.dp)),
                            )
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    "${time.format(Date(ch.picture.startMs))} · ${P(R.plurals.p_wefax_lines, ch.picture.lines, ch.picture.lines)}",
                                    Modifier.weight(1f), style = rf(13, 18, tnum = true), color = cs.onSurfaceVariant,
                                )
                                com.allnetworktools.ui.components.IconCircleButton(Sym.Download, {
                                    val png = ch.png()
                                    actions.saveFile("wefax-${Export.stamp(ch.picture.startMs)}.png", "image/png") { png }
                                }, size = 36.dp, tint = AntTheme.accent.accent, label = S(R.string.wefax_save))
                            }
                        }
                    }
                }
            }
        }
        if (tab == ToolTab.Settings) {
            SectionCard {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(S(R.string.wefax_station), style = rf(13, 18, 600), color = cs.onSurfaceVariant)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        WefaxStations.ALL.forEach { s ->
                            AntFilterChip("${s.name} ${"%.1f".format(Locale.getDefault(), s.hz / 1e3)}", c.free.effectiveHz == s.hz, { if (!c.starting) c.choose(s.hz, device) })
                        }
                    }
                    FreeFrequencySettings(c.free, c.running || c.starting)
                    GainSettings(c.gain) { c.applyGains() }
                }
            }
            HowCard(S(R.string.wefax_how))
        }
    }
}

/**
 * RTTY (teletype): weather bulletins of the DWD, radio amateurs. The tones are found wherever they sit in the
 * passband; the text is kept for the session and can be copied or saved.
 */
class RttyController(repo: SdrRepository, scope: CoroutineScope, onAcquire: () -> Unit = {}) :
    SdrRxController(repo, scope, onAcquire, SdrGain(listOf(16, 24, 32, 40), 32, listOf(20, 30, 40), 30, amp = true), "sdr-rtty") {
    var mode by mutableStateOf(RttyMode.Weather)
    var reverse by mutableStateOf(false)
    var text by mutableStateOf("")
        private set
    var centreHz by mutableStateOf<Double?>(null)
        private set
    var levelDb by mutableStateOf<Double?>(null)
        private set

    override val sampleRate = HfAudioFront.SAMPLE_RATE
    override val free = FreeFrequency(RttyDecoder.PRESETS.first().second, 1.0, 30.0)
    /** The tones' middle at 1.5 kHz in the audio. */
    override fun tuneHz() = free.nominalHz - AUDIO_HZ - sampleRate / 4

    fun choose(hz: Long, m: RttyMode, device: com.allnetworktools.data.sdr.SdrDevice?) {
        val was = running
        if (was) stop()
        if (hz == free.nominalHz) free.reset() else free.set(hz)
        mode = m
        if (was && device != null) start(device)
    }

    fun clear() { text = "" }

    override fun newSink(): SdrSink {
        val sb = StringBuilder()
        val dec = RttyDecoder(mode, reverse) { ch -> if (ch != '\r' && ch != '\u0007') sb.append(ch) }
        val front = HfAudioFront { r, i, n -> dec.feed(r, i, n) }
        var rev = reverse
        return object : SdrSink {
            override fun feed(buf: ByteArray, len: Int) {
                if (rev != reverse) { rev = reverse; dec.reverse = rev }
                front.feed(buf, len)
            }
            override fun tick(nowMs: Long) {
                val add = sb.toString(); sb.setLength(0)
                val centre = if (dec.locked) dec.centreHz else null
                val level = front.levelDb
                post {
                    if (add.isNotEmpty()) text = (text + add).takeLast(MAX_TEXT)
                    centreHz = centre
                    levelDb = level
                }
            }
        }
    }

    internal fun setForTest(t: String, centre: Double?) { text = t; centreHz = centre; markRunningForTest() }

    companion object {
        const val AUDIO_HZ = 1_500L
        const val MAX_TEXT = 20_000
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun RttyTool(vm: MainViewModel) {
    val c = vm.tools.rtty
    // Opened from the spectrum (issue #42): the frequency is the tones' middle, as the tool's own.
    TakeHandoff(com.allnetworktools.model.Tool.Rtty) { c.free.set(it) }
    val device by vm.sdrDevice.collectAsStateWithLifecycle()
    val actions = LocalActions.current
    if (c.text.isNotEmpty()) TopBarAction(Sym.Download) {
        val t = c.text
        actions.saveFile("rtty-${Export.stamp(System.currentTimeMillis())}.txt", "text/plain") { t.toByteArray() }
    }
    PageColumn {
        HeroCard {
            Text("RTTY · ${c.mode.label}", style = rf(24, 30, 600))
            Text(
                listOfNotNull(
                    "${"%.1f".format(Locale.getDefault(), c.free.effectiveHz / 1e3)} kHz",
                    c.centreHz?.let { S(R.string.rtty_tones_at, "%.0f".format(Locale.getDefault(), it)) },
                    c.levelDb?.let { "%.0f dBFS".format(Locale.getDefault(), it) },
                ).joinToString(" · "),
                style = rf(14, 20, tnum = true),
            )
            Row(Modifier.padding(top = 12.dp)) {
                when {
                    c.error != null -> HeroChip(c.error!!, AntTheme.net.poor)
                    c.starting -> HeroChip(S(R.string.starting_the_hackrf), AntTheme.net.fair, blink = true)
                    c.running && c.centreHz != null -> HeroChip(S(R.string.rtty_locked), AntTheme.net.good, blink = true)
                    c.running -> HeroChip(S(R.string.rtty_searching), AntTheme.net.fair, blink = true)
                    device == null -> HeroChip(S(R.string.no_hackrf_plugged_in), AntTheme.net.poor)
                    else -> HeroChip(S(R.string.ready, device!!.name), AntTheme.net.good)
                }
            }
        }
        val d = device
        if (c.running || c.starting) StartButton(S(R.string.stop), Sym.Stop) { c.stop() }
        else StartButton(S(R.string.start_receiving), Sym.PlayArrow, enabled = d != null) { d?.let(c::start) }
        val tab = ToolTabRow("RttyTool0", map = false)
        if (tab == ToolTab.Main) {
            if (c.text.isEmpty()) {
                ReceiveEmpty(c.running || c.starting, Sym.Description, S(R.string.rtty_none_yet), S(R.string.rtty_none_yet_body))
            } else {
                SectionCard {
                    SelectionContainer {
                        Text(
                            c.text.takeLast(6_000), Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).background(cs.surfaceContainerLow).padding(10.dp),
                            fontFamily = FontFamily.Monospace, fontSize = 13.sp, lineHeight = 18.sp,
                        )
                    }
                }
                ToolButtons(
                    ToolButton(S(R.string.copy), Sym.ContentCopy, BtnKind.Outline) { actions.copy("RTTY", c.text) },
                    ToolButton(S(R.string.clear), Sym.Delete, BtnKind.Outline) { c.clear() },
                )
            }
        }
        if (tab == ToolTab.Settings) {
            SectionCard {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(S(R.string.frequency), style = rf(13, 18, 600), color = cs.onSurfaceVariant)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        RttyDecoder.PRESETS.forEach { (name, hz, m) ->
                            AntFilterChip("$name ${"%.1f".format(Locale.getDefault(), hz / 1e3)}", c.free.effectiveHz == hz && c.mode == m, { if (!c.starting) c.choose(hz, m, device) })
                        }
                    }
                    FreeFrequencySettings(c.free, c.running || c.starting)
                    Text(S(R.string.rtty_speed_shift), style = rf(13, 18, 600), color = cs.onSurfaceVariant)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        RttyMode.entries.forEach { m -> AntFilterChip(m.label, c.mode == m, { if (!c.starting && c.mode != m) c.choose(c.free.effectiveHz, m, device) }) }
                    }
                    AntFilterChip(S(R.string.rtty_reverse), c.reverse, { c.reverse = !c.reverse })
                    GainSettings(c.gain) { c.applyGains() }
                }
            }
            HowCard(S(R.string.rtty_how))
        }
    }
}

@Composable
internal fun HowCard(text: String) {
    SectionCard {
        Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Symbol(Sym.Info, size = 22.dp, tint = AntTheme.accent.accent)
            Text(text, style = rf(13, 18), color = cs.onSurfaceVariant)
        }
    }
}
