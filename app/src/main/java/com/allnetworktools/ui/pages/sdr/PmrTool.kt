package com.allnetworktools.ui.pages.sdr

import com.allnetworktools.util.P
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.allnetworktools.MainViewModel
import com.allnetworktools.R
import com.allnetworktools.data.sdr.Dmr
import com.allnetworktools.data.sdr.Dpmr
import com.allnetworktools.data.sdr.NfmVoice
import com.allnetworktools.data.sdr.Pmr446
import com.allnetworktools.data.sdr.Pmr446Receiver
import com.allnetworktools.data.sdr.PmrEvent
import com.allnetworktools.data.sdr.RadioSound
import com.allnetworktools.data.sdr.SdrRepository
import com.allnetworktools.ui.components.AntFilterChip
import com.allnetworktools.ui.components.Hairline
import com.allnetworktools.ui.components.LeadingIcon
import com.allnetworktools.ui.components.LevelBar
import com.allnetworktools.ui.components.SectionCard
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
import com.allnetworktools.util.S
import java.text.DateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.CoroutineScope

/** One PMR446 channel as last seen: level over the band's floor, what it carried, its CTCSS tone. */
data class PmrChannelState(val ch: Int, val hz: Long, val overDb: Double, val lastMs: Long, val kind: String?, val ctcss: Double?, val busy: Boolean = overDb > com.allnetworktools.data.sdr.Pmr446Receiver.ACTIVE_DB)

/** A digital call or its end, as the signalling gave it. */
data class PmrCall(
    val atMs: Long, val hz: Long, val dmr: Boolean, val cc: Int?, val group: Boolean, val src: Int?, val dst: Int?, val slot: Int,
    val emergency: Boolean, val encrypted: Boolean, val end: Boolean,
    /** A Kenwood FleetSync identity on an analogue call, instead of digital signalling. */
    val fleet: com.allnetworktools.data.sdr.FleetSync.Message? = null,
    /** A Motorola MDC-1200 burst. */
    val mdc: com.allnetworktools.data.sdr.Mdc1200.Message? = null,
    /** A selective call or DTMF string: (standard, digits). */
    val tones: Pair<String, String>? = null,
)

/**
 * The PMR446 band at once: activity on the 16 analogue channels, CTCSS tones, DMR446 and dPMR446 call signalling with
 * their ids, and the audio of one channel on demand (FM, or the digital voice decoded). Kept in memory for the session only.
 */
class PmrController(repo: SdrRepository, scope: CoroutineScope, onAcquire: () -> Unit = {}) :
    SdrRxController(repo, scope, onAcquire, SdrGain(listOf(16, 24, 32, 40), 32, listOf(20, 30, 40), 30, amp = true), "sdr-pmr") {
    var channels by mutableStateOf(List(16) { PmrChannelState(it + 1, Pmr446.analogueHz(it + 1), 0.0, 0L, null, null) })
        private set
    var calls by mutableStateOf<List<PmrCall>>(emptyList())
        private set
    /** The channel being listened to, or null. */
    var listening by mutableStateOf<Int?>(null)
        private set
    @Volatile private var wantListen: Int? = null
    /** The sound's manners with the phone's other sounds, and whether it is muted. */
    val sound = RadioSound(speech = true)
    /** Follows the activity: the audio goes to whichever channel comes on, as a scanner does. */
    var follow by mutableStateOf(false)
        private set
    @Volatile private var followOn = false

    fun followActivity(on: Boolean) { follow = on; followOn = on }

    override val sampleRate = Pmr446Receiver.SAMPLE_RATE
    override fun tuneHz() = Pmr446.CENTRE_HZ - sampleRate / 4
    override val free = FreeFrequency(com.allnetworktools.data.sdr.Pmr446.CENTRE_HZ)

    fun listen(ch: Int?) {
        val next = if (listening == ch) null else ch
        listening = next
        wantListen = next
        // Picking a channel by hand stops the scanner, which would take the audio elsewhere.
        if (follow) followActivity(false)
        // A channel picked by hand asks for its sound; the scanner's own moves leave it muted.
        if (next != null) sound.turnOn()
    }

    override fun newSink(): SdrSink {
        val log = ArrayDeque<PmrCall>()
        val kind = HashMap<Int, String>()
        val last = HashMap<Int, Long>()
        var changed = false
        fun chOf(hz: Long) = ((hz - 446_006_250L + 6_250) / 12_500).toInt() + 1
        var audio: AudioTrack? = null
        var audioCh: Int? = null
        // One run of the sound from the first channel heard to the last: the scanner's moves do not ask for the focus again.
        var line: RadioSound.Voice? = null
        // Decoded digital voice, 8 kHz, brought to the track's 25 kHz by linear interpolation.
        var vPrev = 0f
        var vPhase = 0.0
        val vOut = FloatArray(520)
        val rx = Pmr446Receiver { e ->
            if (e is PmrEvent.Voice) {
                if (audioCh != null && chOf(e.hz) == audioCh) {
                    var n = 0
                    for (x in e.pcm) {
                        while (vPhase < 1.0) { vOut[n++] = (vPrev + (x - vPrev) * vPhase.toFloat()).coerceIn(-1f, 1f); vPhase += 8_000.0 / 25_000.0 }
                        vPhase -= 1.0
                        vPrev = x
                    }
                    audio?.write(vOut, 0, n, AudioTrack.WRITE_NON_BLOCKING)
                }
                return@Pmr446Receiver
            }
            val now = System.currentTimeMillis()
            val call: PmrCall? = when (e) {
                is PmrEvent.Dmr -> when (val b = e.burst) {
                    is Dmr.Burst.Header -> PmrCall(now, e.hz, true, b.cc, b.lc.group, b.lc.src, b.lc.dst, e.slot, b.lc.emergency, b.lc.privacy, false)
                    is Dmr.Burst.Terminator -> PmrCall(now, e.hz, true, b.cc, b.lc.group, b.lc.src, b.lc.dst, e.slot, b.lc.emergency, b.lc.privacy, true)
                    is Dmr.Burst.Control -> PmrCall(now, e.hz, true, b.cc, false, b.csbk.src, b.csbk.dst, e.slot, false, false, false)
                    is Dmr.Burst.Other -> null
                }
                is PmrEvent.DmrVoice -> null
                is PmrEvent.DpmrHeader -> PmrCall(now, e.hz, false, e.cc, e.header.callType == 0, e.header.own, e.header.called, 0, e.header.emergency, false, false)
                // The end frame names nobody: the call it closes is the last one heard on this channel.
                is PmrEvent.DpmrEnd -> PmrCall(now, e.hz, false, null, true, log.firstOrNull { !it.dmr && it.hz == e.hz }?.src, null, 0, false, false, true)
                is PmrEvent.Voice, is PmrEvent.DigitalCall -> null
                is PmrEvent.FleetSyncId -> PmrCall(now, e.hz, false, null, false, e.msg.unit, null, 0, false, false, false, fleet = e.msg)
                is PmrEvent.Tones -> PmrCall(now, e.hz, false, null, false, null, null, 0, false, false, false, tones = e.standard to e.digits)
                is PmrEvent.MdcId -> PmrCall(now, e.hz, false, null, false, e.msg.unit, null, 0, e.msg.op == 0x00, false, e.msg.op == 0x01 && e.msg.arg == 0x00, mdc = e.msg)
            }
            val ch = chOf(e.hz)
            kind[ch] = when (e) { is PmrEvent.Dmr, is PmrEvent.DmrVoice -> "DMR"; is PmrEvent.FleetSyncId -> "FleetSync"; is PmrEvent.MdcId -> "MDC-1200"; is PmrEvent.DigitalCall -> e.system; is PmrEvent.Tones -> if (e.standard == "DTMF") "DTMF" else S(R.string.pmr_selcall); else -> "dPMR" }
            last[ch] = now
            if (call != null) {
                // A header or terminator is sent several times: one line per call and end.
                val prev = log.firstOrNull()
                if (prev == null || prev.src != call.src || prev.dst != call.dst || prev.end != call.end || prev.hz != call.hz || prev.tones != call.tones || prev.mdc != call.mdc || now - prev.atMs > 5_000) {
                    log.addFirst(call); changed = true
                    while (log.size > 300) log.removeLast()
                }
            }
        }
        var voice = NfmVoice(25_000.0)
        val pcm = FloatArray(1024)
        // The scanner: the channel heard last, and since when the one listened to is quiet.
        var quietSince = 0L
        return object : SdrSink {
            override fun feed(buf: ByteArray, len: Int) {
                val want = wantListen
                if (want != audioCh) {
                    rx.chains.values.forEach { it.audio = null }
                    line?.detach()
                    audio?.let { runCatching { it.stop() }; it.release() }
                    audio = null
                    audioCh = want
                    if (want == null) { line?.close(); line = null }
                    else {
                        val track = try {
                            AudioTrack.Builder()
                                .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                                .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_FLOAT).setSampleRate(25_000).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                                .setTransferMode(AudioTrack.MODE_STREAM).setBufferSizeInBytes(25_000).build().also { it.play() }
                        } catch (e: Exception) {
                            // No sound on this channel: the focus is not kept for nothing.
                            line?.close()
                            line = null
                            throw e
                        }
                        audio = track
                        (line ?: sound.open().also { line = it }).attach { track.setVolume(it) }
                        // A fresh audio stage per channel: squelch, CTCSS out, de-emphasis, voice band, level.
                        voice = NfmVoice(25_000.0)
                        rx.ensure(Pmr446.analogueHz(want), false).audio = { x, n ->
                            voice.process(x, n, pcm)
                            audio?.write(pcm, 0, n, AudioTrack.WRITE_NON_BLOCKING)
                        }
                    }
                }
                rx.feed(buf, len)
            }

            override fun tick(nowMs: Long) {
                val busy = (1..16).filter { rx.channelBusy(it) }
                if (followOn) {
                    val cur = audioCh
                    if (cur != null && cur in busy) quietSince = 0L
                    else if (cur != null && quietSince == 0L) quietSince = nowMs
                    // The channel heard goes on being heard through the pauses of a conversation; then the newest one.
                    if (busy.isNotEmpty() && (cur == null || (quietSince > 0 && nowMs - quietSince > FOLLOW_HOLD_MS))) {
                        val next = busy.maxBy { rx.channelOverDb(it) }
                        if (next != cur) { wantListen = next; quietSince = 0L; post { listening = next } }
                    }
                }
                val list = (1..16).map { ch ->
                    val over = rx.channelOverDb(ch)
                    if (ch in busy) last[ch] = nowMs
                    val chain = rx.chains[Pmr446.analogueHz(ch)]
                    val tone = chain?.ctcss()
                    if (tone != null && kind[ch] == null) kind[ch] = "FM"
                    if (chain == null && nowMs - (last[ch] ?: 0L) > 30_000) kind.remove(ch)
                    PmrChannelState(ch, Pmr446.analogueHz(ch), over, last[ch] ?: 0L, kind[ch] ?: if (ch in busy) "FM" else null, tone, ch in busy)
                }
                val c = if (changed) { changed = false; log.toList() } else null
                post { channels = list; if (c != null) calls = c }
            }

            override fun close() {
                line?.close()
                line = null
                audio?.let { runCatching { it.stop() }; it.release() }
                audio = null
                wantListen = null
                post { listening = null }
            }
        }
    }

    internal fun setForTest(ch: List<PmrChannelState>, log: List<PmrCall>) { channels = ch; calls = log; markRunningForTest() }

    private companion object {
        /** How long the channel listened to may stay quiet before the scanner moves on: a conversation's pauses. */
        const val FOLLOW_HOLD_MS = 2_500L
    }
}

@Composable
fun PmrTool(vm: MainViewModel) {
    val c = vm.tools.pmr
    TakeHandoff(com.allnetworktools.model.Tool.Pmr) { c.free.offer(it, it in 446_000_000L..446_200_000L) }
    val device by vm.sdrDevice.collectAsStateWithLifecycle()
    val now = System.currentTimeMillis()
    val active = c.channels.count { it.busy }
    PageColumn {
        HeroCard {
            Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                com.allnetworktools.ui.components.RollingText("$active", style = gs(56, 60, 500, -1.5f, tnum = true))
                Text(S(R.string.pmr_active), Modifier.padding(bottom = 8.dp), style = rf(18, 24, 500))
            }
            Text(S(R.string.pmr_heard, c.channels.count { it.lastMs > 0 }.let { P(R.plurals.p_pmr_channels, it, it) }, c.calls.count { it.fleet == null && it.mdc == null && it.tones == null }.let { P(R.plurals.p_pmr_calls, it, it) }), style = rf(14, 20))
            Row(Modifier.padding(top = 12.dp)) {
                when {
                    c.error != null -> HeroChip(c.error!!, AntTheme.net.poor)
                    c.starting -> HeroChip(S(R.string.starting_the_hackrf), AntTheme.net.fair, blink = true)
                    c.running -> HeroChip(c.listening?.let { S(R.string.pmr_listening_to, it) } ?: S(R.string.pmr_listening), AntTheme.net.good, blink = true)
                    device == null -> HeroChip(S(R.string.no_hackrf_plugged_in), AntTheme.net.poor)
                    else -> HeroChip(S(R.string.ready, device!!.name), AntTheme.net.good)
                }
            }
        }
        val d = device
        if (c.running || c.starting) StartButton(S(R.string.stop), Sym.Stop) { c.stop() }
        else StartButton(S(R.string.start_receiving), Sym.PlayArrow, enabled = d != null) { d?.let(c::start) }
        SoundMutedRow(c.sound)
        val tab = ToolTabRow("PmrTool0", map = false)
        if (tab == ToolTab.Main) {
            SectionCard(padding = PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 8.dp)) {
                Text(S(R.string.pmr_tap_to_listen), Modifier.padding(bottom = 6.dp), style = rf(12, 16), color = cs.onSurfaceVariant)
                Box(Modifier.padding(bottom = 6.dp)) { AntFilterChip(S(R.string.pmr_follow), c.follow, { c.followActivity(!c.follow) }) }
                com.allnetworktools.ui.components.LiveRows("pmr-channels", c.channels, { ch -> ch.ch }, tapToSee = true) { i, ch ->
                    if (i > 0) Hairline()
                    ChannelRow(ch, c.listening == ch.ch, c.running, now) { c.listen(ch.ch) }
                }
            }
        }
        if (tab == ToolTab.Main) {
            if (c.calls.isNotEmpty()) {
                SectionCard(padding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 4.dp)) {
                    com.allnetworktools.ui.components.LiveRows("pmr-calls", c.calls.take(100), { call -> call }, tapToSee = false) { i, call ->
                        if (i > 0) Hairline()
                        CallRow(call)
                    }
                }
            } else ReceiveEmpty(c.running || c.starting, Sym.SettingsInputAntenna, S(R.string.receive_none_yet), S(R.string.receive_none_yet_body))
        }
        if (tab == ToolTab.Settings) {
            SectionCard {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    FreeFrequencySettings(c.free, c.running || c.starting)
                    GainSettings(c.gain) { c.applyGains() }
                }
            }
        }
        if (tab == ToolTab.Settings) {
            SectionCard {
                Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Symbol(Sym.Info, size = 22.dp, tint = AntTheme.accent.accent)
                    Text(S(R.string.pmr_how_it_works), style = rf(13, 18), color = cs.onSurfaceVariant)
                }
            }
        }
    }
}

@Composable
private fun ChannelRow(s: PmrChannelState, listening: Boolean, running: Boolean, now: Long, onTap: () -> Unit) {
    val acc = AntTheme.accent
    val on = s.busy
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable(enabled = running, onClick = onTap).padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(
            Modifier.size(32.dp).clip(RoundedCornerShape(10.dp)).background(if (on) acc.accent else acc.container),
            contentAlignment = Alignment.Center,
        ) { Text("${s.ch}", style = rf(14, 18, 600, tnum = true), color = if (on) acc.onAccent else acc.onContainer) }
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("%.5f".format(Locale.getDefault(), s.hz / 1e6), style = rf(13, 18, 500, tnum = true))
                s.kind?.let { Text(it, style = rf(12, 16, 600), color = acc.accent) }
                s.ctcss?.let { tone ->
                    val code = Pmr446.ctcss.indexOfFirst { it == tone } + 1
                    Text("CTCSS %.1f Hz (%d)".format(Locale.getDefault(), tone, code), style = rf(12, 16, tnum = true), color = cs.onSurfaceVariant)
                }
            }
            LevelBar((s.overDb.toFloat() / 40f).coerceIn(0f, 1f), if (on) acc.accent else cs.outlineVariant, Modifier.fillMaxWidth().padding(top = 4.dp), height = 6.dp)
        }
        Column(Modifier.width(64.dp), horizontalAlignment = Alignment.End) {
            if (listening) Symbol(Sym.VolumeUp, size = 20.dp, tint = acc.accent)
            else if (s.lastMs > 0) {
                val ago = ((now - s.lastMs) / 1000).coerceAtLeast(0)
                Text(if (ago <= 2) S(R.string.just_now) else S(R.string.s_ago, ago.toString()), style = rf(11, 14, tnum = true), color = cs.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

@Composable
private fun CallRow(c: PmrCall) {
    val acc = AntTheme.accent
    Row(Modifier.fillMaxWidth().padding(vertical = 10.dp), verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        LeadingIcon(if (c.end) Sym.Stop else Sym.Mic, if (c.emergency) cs.errorContainer else acc.container, if (c.emergency) cs.onErrorContainer else acc.onContainer, 40.dp, RoundedCornerShape(12.dp), 22.dp)
        Column(Modifier.weight(1f)) {
            val id = { v: Int? -> v?.let { if (c.dmr) "$it" else Dpmr.idText(it) } ?: "?" }
            val tn = c.tones
            if (tn != null) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text((if (tn.first == "DTMF") "DTMF" else S(R.string.pmr_selcall) + " " + tn.first) + " · " + tn.second, Modifier.weight(1f), style = rf(15, 20, 600, tnum = true), maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Text(DateFormat.getTimeInstance(DateFormat.MEDIUM).format(Date(c.atMs)), style = rf(12, 16, tnum = true), color = cs.onSurfaceVariant)
                }
                Text("%.5f MHz".format(Locale.getDefault(), c.hz / 1e6), style = rf(12, 16, tnum = true), color = cs.onSurfaceVariant)
                return@Column
            }
            val md = c.mdc
            if (md != null) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("MDC-1200 · " + mdcLabel(md), Modifier.weight(1f), style = rf(15, 20, 600), maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Text(DateFormat.getTimeInstance(DateFormat.MEDIUM).format(Date(c.atMs)), style = rf(12, 16, tnum = true), color = cs.onSurfaceVariant)
                }
                Text(
                    listOfNotNull(S(R.string.pmr_mdc_unit, md.unitHex), "%.5f MHz".format(Locale.getDefault(), c.hz / 1e6), "op %02X/%02X".format(md.op, md.arg),
                        if (c.emergency && md.op != 0x00) S(R.string.pmr_emergency) else null).joinToString(" · "),
                    style = rf(12, 16, tnum = true), color = cs.onSurfaceVariant,
                )
                return@Column
            }
            val fs = c.fleet
            if (fs != null) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        (if (fs.fs2) "FleetSync II" else "FleetSync") + " · " + S(R.string.pmr_fleetsync_id, fs.fleet, fs.unit),
                        Modifier.weight(1f), style = rf(15, 20, 600), maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                    Text(DateFormat.getTimeInstance(DateFormat.MEDIUM).format(Date(c.atMs)), style = rf(12, 16, tnum = true), color = cs.onSurfaceVariant)
                }
                Text("%.5f MHz · %s".format(Locale.getDefault(), c.hz / 1e6, fs.raw), style = rf(12, 16, tnum = true), color = cs.onSurfaceVariant)
                return@Column
            }
            val what = when {
                c.end -> S(R.string.pmr_end_of_call)
                c.group -> S(R.string.pmr_group_call, id(c.dst))
                else -> S(R.string.pmr_private_call, id(c.dst))
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("${if (c.dmr) "DMR" else "dPMR"} · $what", Modifier.weight(1f), style = rf(15, 20, 600), maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(DateFormat.getTimeInstance(DateFormat.MEDIUM).format(Date(c.atMs)), style = rf(12, 16, tnum = true), color = cs.onSurfaceVariant)
            }
            Text(
                listOfNotNull(
                    c.src?.let { S(R.string.pmr_from, id(it)) },
                    "%.5f MHz".format(Locale.getDefault(), c.hz / 1e6),
                    c.cc?.let { "CC $it" },
                    if (c.slot > 0) "TS ${c.slot}" else null,
                    if (c.emergency) S(R.string.pmr_emergency) else null,
                    if (c.encrypted) S(R.string.pmr_encrypted) else null,
                ).joinToString(" · "),
                style = rf(12, 16, tnum = true), color = cs.onSurfaceVariant,
            )
        }
    }
}

/** What an MDC-1200 burst signals, in words. */
private fun mdcLabel(m: com.allnetworktools.data.sdr.Mdc1200.Message): String {
    return when (com.allnetworktools.data.sdr.Mdc1200.label(m.op, m.arg)) {
        com.allnetworktools.data.sdr.Mdc1200.Operation.Ptt -> S(R.string.mdc_ptt)
        com.allnetworktools.data.sdr.Mdc1200.Operation.PttEnd -> S(R.string.mdc_ptt_end)
        com.allnetworktools.data.sdr.Mdc1200.Operation.Emergency -> S(R.string.pmr_emergency)
        com.allnetworktools.data.sdr.Mdc1200.Operation.StatusRequest -> S(R.string.mdc_status_request)
        com.allnetworktools.data.sdr.Mdc1200.Operation.Status -> S(R.string.mdc_status, m.arg)
        com.allnetworktools.data.sdr.Mdc1200.Operation.Inhibit -> S(R.string.mdc_inhibit)
        com.allnetworktools.data.sdr.Mdc1200.Operation.Enable -> S(R.string.mdc_enable)
        com.allnetworktools.data.sdr.Mdc1200.Operation.Message -> S(R.string.mdc_message)
        com.allnetworktools.data.sdr.Mdc1200.Operation.SelectiveCall -> S(R.string.mdc_selcall)
        com.allnetworktools.data.sdr.Mdc1200.Operation.RemoteMonitor -> S(R.string.mdc_monitor)
        com.allnetworktools.data.sdr.Mdc1200.Operation.RadioCheck -> S(R.string.mdc_radio_check)
        com.allnetworktools.data.sdr.Mdc1200.Operation.CallAlert -> S(R.string.mdc_call_alert)
        null -> "op %02X/%02X".format(m.op, m.arg)
    }
}
