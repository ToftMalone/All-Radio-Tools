package com.allnetworktools.ui.pages.sdr

import android.content.Context
import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.unit.dp
import androidx.core.content.edit
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.allnetworktools.MainViewModel
import com.allnetworktools.R
import com.allnetworktools.data.sdr.Dab
import com.allnetworktools.data.sdr.DabAacFormat
import com.allnetworktools.data.sdr.DabAacPlayer
import com.allnetworktools.data.sdr.DabEnsemble
import com.allnetworktools.data.sdr.DabListener
import com.allnetworktools.data.sdr.DabReceiver
import com.allnetworktools.data.sdr.DabSlide
import com.allnetworktools.data.sdr.DabStats
import com.allnetworktools.data.sdr.RadioSound
import com.allnetworktools.data.sdr.SdrDevice
import com.allnetworktools.data.sdr.SdrRepository
import com.allnetworktools.ui.components.AntFilterChip
import com.allnetworktools.ui.components.Hairline
import com.allnetworktools.ui.components.LeadingIcon
import com.allnetworktools.ui.components.PillButton
import com.allnetworktools.ui.components.SectionCard
import com.allnetworktools.ui.components.SectionTitle
import com.allnetworktools.ui.components.Symbol
import com.allnetworktools.ui.components.wideScreen
import com.allnetworktools.ui.theme.AntTheme
import com.allnetworktools.ui.theme.Sym
import com.allnetworktools.ui.theme.cs
import com.allnetworktools.ui.theme.gs
import com.allnetworktools.ui.theme.rf
import com.allnetworktools.ui.tools.HeroCard
import com.allnetworktools.ui.tools.HeroChip
import com.allnetworktools.ui.tools.StartButton
import com.allnetworktools.ui.tools.ToolEmpty
import com.allnetworktools.util.P
import com.allnetworktools.util.S
import java.util.Locale
import kotlinx.coroutines.CoroutineScope

/** A programme found by a search: where it is and what it is called. */
data class DabStation(
    val channel: String,
    val ensemble: String,
    val sid: Int,
    val label: String,
    val bitrate: Int?,
    val dabPlus: Boolean,
) {
    fun encode() = listOf(channel, ensemble.replace('|', '/'), sid.toString(), label.replace('|', '/'), bitrate?.toString() ?: "", if (dabPlus) "1" else "0").joinToString("|")

    companion object {
        fun decode(s: String): DabStation? {
            val p = s.split('|')
            if (p.size != 6) return null
            return DabStation(p[0], p[1], p[2].toIntOrNull() ?: return null, p[3], p[4].toIntOrNull(), p[5] == "1")
        }
    }
}

/**
 * DAB+ digital radio: a search through Band III lists the programmes of every multiplex in range (kept for next
 * time), and a programme plays with its text and pictures.
 */
class DabController(context: Context, repo: SdrRepository, scope: CoroutineScope, onAcquire: () -> Unit = {}) :
    SdrRxController(repo, scope, onAcquire, SdrGain(listOf(0, 8, 16, 24, 32, 40), 24, listOf(10, 20, 30, 40), 30, amp = false, profile = com.allnetworktools.data.sdr.GainProfile.Wideband), "sdr-dab") {
    private val prefs = context.getSharedPreferences("dab", Context.MODE_PRIVATE)

    /** The block being received. */
    var channel by mutableStateOf(prefs.getString("channel", null)?.takeIf { Dab.channelHz(it) != null } ?: "11C")
        private set
    var scanning by mutableStateOf(false)
        private set
    /** Blocks gone through in the current search. */
    var scanned by mutableIntStateOf(0)
        private set
    var stations by mutableStateOf(prefs.getString("stations", "").orEmpty().lines().mapNotNull { DabStation.decode(it) })
        private set
    /** The multiplex on [channel], as its FIC describes it so far. */
    var ensemble by mutableStateOf<DabEnsemble?>(null)
        private set
    var playing by mutableStateOf<DabStation?>(prefs.getString("playing", null)?.let { DabStation.decode(it) })
        private set
    /** The programme's scrolling text. */
    var text by mutableStateOf<String?>(null)
        private set
    var slide by mutableStateOf<ImageBitmap?>(null)
        private set
    var stats by mutableStateOf<DabStats?>(null)
        private set
    /** Access units decoded since the programme started: the sound is on its way once there are some. */
    var heard by mutableIntStateOf(0)
        private set
    var audioFailed by mutableStateOf(false)
        private set
    var volume by mutableFloatStateOf(0.8f)
    /** The sound's manners with the phone's other sounds, and whether it is muted. */
    val sound = RadioSound(speech = false)

    @Volatile private var wantScan = false
    @Volatile private var wantSid: Int? = playing?.sid
    @Volatile private var wantChannel: String = playing?.channel ?: channel
    /** Counts retunes; the receiver starts over when it changes. */
    @Volatile private var tuneGen = 0
    @Volatile private var pending = false

    override val sampleRate = Dab.SAMPLE_RATE
    override fun tuneHz() = Dab.channelHz(wantChannel) ?: Dab.CHANNELS.first().second

    /** Goes through every block of Band III and lists the programmes found. */
    fun scan(device: SdrDevice?) {
        wantSid = null
        playing = null
        text = null; slide = null
        scanned = 0
        scanning = true
        wantScan = true
        moveTo(Dab.CHANNELS.first().first, device)
    }

    fun stopScan() {
        wantScan = false
        scanning = false
        stop()
    }

    fun play(s: DabStation, device: SdrDevice?) {
        wantScan = false
        scanning = false
        if (playing != s) { text = null; slide = null; heard = 0 }
        playing = s
        wantSid = s.sid
        audioFailed = false
        prefs.edit { putString("playing", s.encode()) }
        // A programme picked by hand asks for its sound.
        sound.turnOn()
        moveTo(s.channel, device)
    }

    /** Receives one block's multiplex without a whole search. */
    fun receive(name: String, device: SdrDevice?) {
        wantScan = false
        scanning = false
        wantSid = null
        playing = null
        text = null; slide = null
        moveTo(name, device)
    }

    private fun moveTo(name: String, device: SdrDevice?) {
        val changed = name != wantChannel
        wantChannel = name
        channel = name
        prefs.edit { putString("channel", name) }
        if (running) {
            if (changed) { ensemble = null; pending = true; retune(Dab.channelHz(name) ?: return) { tuneGen++; pending = false } }
        } else if (!starting && device != null) {
            ensemble = null
            start(device)
        }
    }

    internal fun setForTest(list: List<DabStation>, now: DabStation?, e: DabEnsemble?, s: DabStats?, label: String?, running: Boolean) {
        stations = list; playing = now; ensemble = e; stats = s; text = label; heard = if (now != null) 12 else 0
        now?.let { channel = it.channel }
        if (running) markRunningForTest()
    }

    private fun record(e: DabEnsemble, ch: String) {
        val label = e.label ?: return
        val found = e.audio.map { s -> DabStation(ch, label, s.sid, s.label!!, s.subchannel?.let { e.subchannels[it]?.bitrate }, s.dabPlus) }
        if (found.isEmpty()) return
        post {
            stations = (stations.filter { it.channel != ch } + found).sortedWith(compareBy(java.text.Collator.getInstance()) { it.label })
            prefs.edit { putString("stations", stations.joinToString("\n") { it.encode() }) }
        }
    }

    override fun newSink(): SdrSink {
        val player = DabAacPlayer(sound) { post { audioFailed = true } }
        var gen = tuneGen
        var here = wantChannel
        var samples = 0L
        var last: DabEnsemble? = null
        var aus = 0
        var recorded = false
        val rx = DabReceiver(object : DabListener {
            override fun ensemble(e: DabEnsemble) { last = e; post { ensemble = e } }
            override fun au(data: ByteArray, off: Int, len: Int, format: DabAacFormat) {
                if (wantSid == null) return
                player.au(data, off, len, format)
                aus++
            }
            override fun label(text: String) { post { this@DabController.text = text.ifEmpty { null } } }
            override fun slide(slide: DabSlide) {
                val bmp = runCatching { BitmapFactory.decodeByteArray(slide.data, 0, slide.data.size) }.getOrNull()?.asImageBitmap() ?: return
                post { this@DabController.slide = bmp }
            }
        })

        fun nextBlock() {
            val e = last
            if (e != null) record(e, here)
            val i = Dab.CHANNELS.indexOfFirst { it.first == here } + 1
            post { scanned = i }
            if (i >= Dab.CHANNELS.size) {
                wantScan = false
                post { scanning = false; stop() }
                return
            }
            val next = Dab.CHANNELS[i]
            here = next.first
            wantChannel = next.first
            pending = true
            post { channel = next.first; ensemble = null }
            retune(next.second) { tuneGen++; pending = false }
        }

        return object : SdrSink {
            override fun feed(buf: ByteArray, len: Int) {
                if (gen != tuneGen) {
                    gen = tuneGen
                    here = wantChannel
                    rx.reset()
                    player.flush()
                    samples = 0; last = null; aus = 0; recorded = false
                }
                rx.play(wantSid)
                if (wantSid == null) player.quiet()
                player.volume = volume
                rx.feed(buf, len)
                samples += len / 2
                if (pending) return
                val t = samples.toDouble() / Dab.SAMPLE_RATE
                val e = last
                val named = e?.label != null && e.audio.isNotEmpty() && e.services.filter { it.subchannel != null }.all { it.label != null }
                if (wantScan) {
                    // Nothing there after 1.5 s, everything named, or 8 s at most on a block.
                    if ((!rx.locked && t > 1.5) || (named && t > 2.5) || t > 8) nextBlock()
                } else if (named && !recorded && t > 2.5) {
                    // A block received on its own, or a programme playing: its list is brought up to date.
                    recorded = true
                    record(e, here)
                }
            }

            override fun tick(nowMs: Long) {
                rx.tick()
                val s = rx.stats()
                val n = aus
                post { stats = s; heard = n }
            }

            override fun close() = player.close()
        }
    }
}

private fun mhz(name: String) = Dab.channelHz(name)?.let { "%.3f MHz".format(Locale.getDefault(), it / 1e6) } ?: ""

@Composable
fun DabTool(vm: MainViewModel) {
    val c = vm.tools.dab
    val device by vm.sdrDevice.collectAsStateWithLifecycle()
    val d = device
    val playing = c.playing
    val wide = wideScreen
    // With the station list in a single column, with the start button in a wide window.
    val audioFailed: @Composable () -> Unit = {
        if (c.audioFailed) SectionCard {
            Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Symbol(Sym.Warning, size = 22.dp, tint = AntTheme.net.poor)
                Text(S(R.string.dab_audio_failed), style = rf(13, 18), color = cs.onSurfaceVariant)
            }
        }
    }
    ToolPage("Dab", mainLabel = S(R.string.dab_stations), top = {
        HeroCard {
            Text(playing?.label ?: c.ensemble?.label ?: "DAB+", style = gs(34, 40, 500), maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                listOfNotNull(playing?.ensemble ?: c.ensemble?.label, c.channel, mhz(c.channel)).joinToString(" · "),
                style = rf(14, 20, tnum = true), maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
            Row(Modifier.padding(top = 12.dp)) {
                val st = c.stats
                when {
                    c.error != null -> HeroChip(c.error!!, AntTheme.net.poor)
                    c.starting -> HeroChip(S(R.string.starting_the_hackrf), AntTheme.net.fair, blink = true)
                    c.scanning -> HeroChip(S(R.string.dab_scanning, c.channel, c.scanned + 1, Dab.CHANNELS.size), AntTheme.net.fair, blink = true)
                    c.running && st?.locked != true -> HeroChip(S(R.string.dab_no_signal, c.channel), AntTheme.net.poor, blink = true)
                    c.running && playing != null && c.heard == 0 -> HeroChip(S(R.string.dab_tuning), AntTheme.net.fair, blink = true)
                    c.running && playing != null -> HeroChip(S(R.string.dab_playing), AntTheme.net.good, blink = true)
                    c.running -> HeroChip(S(R.string.dab_receiving), AntTheme.net.good, blink = true)
                    d == null -> HeroChip(S(R.string.no_hackrf_plugged_in), AntTheme.net.poor)
                    else -> HeroChip(S(R.string.ready, d.name), AntTheme.net.good)
                }
            }
        }
        if (c.running || c.starting) StartButton(S(R.string.stop), Sym.Stop) { if (c.scanning) c.stopScan() else c.stop() }
        else if (playing != null) StartButton(S(R.string.dab_listen_to, playing.label), Sym.PlayArrow, enabled = d != null) { c.play(playing, d) }
        else StartButton(S(R.string.dab_scan), Sym.Search, enabled = d != null) { c.scan(d) }
        SoundMutedRow(c.sound)
        if (wide) audioFailed()
    }, main = {
        if (!wide) audioFailed()
        if (playing != null && (c.running || c.slide != null || c.text != null)) NowPlaying(c)
        if (c.stations.isEmpty()) {
            ToolEmpty(Sym.Radio, S(R.string.dab_none_yet), S(R.string.dab_none_body), null)
        } else {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                SectionTitle(P(R.plurals.p_dab_stations, c.stations.size, c.stations.size))
                if (!c.scanning) PillButton(S(R.string.dab_scan_again), { c.scan(d) }, icon = Sym.Search, height = 40.dp, outlined = true, fg = AntTheme.accent.accent, enabled = d != null)
            }
            c.stations.groupBy { it.channel to it.ensemble }.toSortedMap(compareBy { (ch, _) -> Dab.CHANNELS.indexOfFirst { it.first == ch } }).forEach { (key, list) ->
                SectionCard(padding = PaddingValues(start = 16.dp, end = 16.dp, top = 10.dp, bottom = 4.dp)) {
                    Text("${key.second} · ${key.first} · ${mhz(key.first)}", style = rf(13, 18, 600, tnum = true), color = cs.onSurfaceVariant)
                    list.forEachIndexed { i, s ->
                        if (i > 0) Hairline()
                        val on = playing?.sid == s.sid && playing.channel == s.channel
                        Row(
                            Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
                                .then(if (s.dabPlus) Modifier.clickable { c.play(s, d) } else Modifier).padding(vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            LeadingIcon(if (on) Sym.VolumeUp else Sym.MusicNote, if (on) AntTheme.accent.accent else AntTheme.accent.container, if (on) AntTheme.accent.onAccent else AntTheme.accent.onContainer, 36.dp, RoundedCornerShape(12.dp), 20.dp)
                            Column(Modifier.weight(1f)) {
                                Text(s.label, style = rf(15, 20, 600), maxLines = 1, overflow = TextOverflow.Ellipsis, color = if (s.dabPlus) cs.onSurface else cs.onSurfaceVariant)
                                Text(
                                    if (s.dabPlus) listOfNotNull("DAB+", s.bitrate?.let { "$it kbit/s" }).joinToString(" · ") else S(R.string.dab_mp2),
                                    style = rf(12, 16, tnum = true), color = cs.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            }
        }
    }, settings = {
        SectionCard {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(S(R.string.dab_one_block), style = rf(13, 18, 600), color = cs.onSurfaceVariant)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Dab.CHANNELS.forEach { (name, _) ->
                        AntFilterChip(name, c.channel == name && !c.scanning, { if (!c.starting) c.receive(name, d) })
                    }
                }
                Text(S(R.string.dab_one_block_note), style = rf(12, 16), color = cs.onSurfaceVariant)
                GainSettings(c.gain) { c.applyGains() }
            }
        }
        SectionCard {
            Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Symbol(Sym.Info, size = 22.dp, tint = AntTheme.accent.accent)
                Text(S(R.string.dab_how_it_works), style = rf(13, 18), color = cs.onSurfaceVariant)
            }
        }
    })
}

@Composable
private fun NowPlaying(c: DabController) {
    SectionCard {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            c.slide?.let { bmp ->
                // In a wide window the picture never takes the whole height, so the stations under it stay in sight.
                val size = if (wideScreen) Modifier.align(Alignment.CenterHorizontally).heightIn(max = (LocalConfiguration.current.screenHeightDp * 0.45f).dp) else Modifier.fillMaxWidth()
                Image(
                    bmp, null,
                    size.aspectRatio(bmp.width.toFloat() / bmp.height.coerceAtLeast(1)).clip(RoundedCornerShape(16.dp)).background(cs.surfaceContainerHighest),
                    contentScale = ContentScale.Fit,
                )
            }
            c.text?.let { Text(it, style = rf(15, 21, 500)) }
            val st = c.stats
            val f = st?.format
            val sub = c.ensemble?.let { e -> e.audio.firstOrNull { it.sid == c.playing?.sid }?.subchannel?.let { e.subchannels[it] } }
            val line = listOfNotNull(f?.codec, f?.let { "${it.sampleRate / 1000} kHz" }, f?.let { if (it.channels == 2) S(R.string.dab_stereo) else S(R.string.dab_mono) }, sub?.let { "${it.bitrate} kbit/s" }, sub?.protection)
            if (line.isNotEmpty()) Text(line.joinToString(" · "), style = rf(12, 16, tnum = true), color = cs.onSurfaceVariant)
            if (st != null && st.locked) {
                Text(
                    S(R.string.dab_reception, (st.quality * 100).toInt(), (st.ficOk * 100).toInt()) +
                        (if (st.ausBad + st.rsLost > 0) " · " + P(R.plurals.p_dab_errors, st.ausBad + st.rsLost, st.ausBad + st.rsLost) else ""),
                    style = rf(12, 16, tnum = true), color = cs.onSurfaceVariant,
                )
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Symbol(Sym.VolumeUp, size = 20.dp, tint = cs.onSurfaceVariant)
                Slider(c.volume, { c.volume = it }, Modifier.weight(1f), valueRange = 0f..1f)
            }
        }
    }
}
