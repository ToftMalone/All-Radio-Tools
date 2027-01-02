package com.allnetworktools.ui.pages.sdr

import com.allnetworktools.ui.pages.PagePane
import com.allnetworktools.ui.pages.PagePanes
import com.allnetworktools.ui.components.wideScreen
import com.allnetworktools.ui.components.leftPane
import com.allnetworktools.ui.components.PaneGap
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.ColumnScope
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.allnetworktools.MainViewModel
import com.allnetworktools.R
import com.allnetworktools.data.sdr.ListenMode
import com.allnetworktools.data.sdr.ListenReceiver
import com.allnetworktools.data.sdr.OffCentre
import com.allnetworktools.data.sdr.RadioSound
import com.allnetworktools.data.sdr.SdrRepository
import com.allnetworktools.data.sdr.RowSpectrum
import com.allnetworktools.ui.components.AntFilterChip
import com.allnetworktools.ui.components.SectionCard
import com.allnetworktools.ui.components.Symbol
import com.allnetworktools.ui.pages.PageColumn
import com.allnetworktools.ui.theme.AntTheme
import com.allnetworktools.ui.theme.Sym
import com.allnetworktools.ui.theme.cs
import com.allnetworktools.ui.theme.rf
import com.allnetworktools.ui.tools.HostInputField
import com.allnetworktools.util.S
import java.util.Locale
import kotlin.math.roundToLong
import kotlinx.coroutines.launch
import kotlinx.coroutines.CoroutineScope

/** The groups the stations are sorted in, one tab each. */
enum class ListenBand(val label: Int) {
    Ham(R.string.listen_cat_ham),
    Broadcast(R.string.listen_cat_broadcast),
    AirSea(R.string.listen_cat_air_sea),
    Utility(R.string.listen_cat_utility),
    Space(R.string.listen_cat_space),
}

/** A frequency worth one tap: where it is, how it is modulated, which group it belongs to. */
class ListenPreset(val label: String, val hz: Long, val mode: ListenMode, val band: ListenBand = ListenBand.Utility)

/**
 * Listens to a station: the 2 MHz around the frequency are shown as a spectrum, and the channel picked in it (by tapping
 * or dragging, or by typing the frequency) is demodulated as WFM, NFM, AM or SSB and played. Moving inside the window
 * only moves the digital tuner; the radio is retuned only when the frequency leaves it.
 */
class ListenController(repo: SdrRepository, scope: CoroutineScope, onAcquire: () -> Unit = {}) :
    SdrRxController(repo, scope, onAcquire, SdrGain(listOf(0, 8, 16, 24, 32, 40), 24, listOf(10, 20, 30, 40), 30, amp = false, profile = com.allnetworktools.data.sdr.GainProfile.Strong), "sdr-listen") {
    var frequencyHz by mutableLongStateOf(100_000_000L)
        private set
    var mode by mutableStateOf(ListenMode.Wfm)
        private set
    /** The last digital call heard in DMR/dPMR mode: (description, encrypted). */
    var dvCall by mutableStateOf<Pair<String, Boolean>?>(null)

    private fun dvDescribe(e: com.allnetworktools.data.sdr.PmrEvent): Pair<String, Boolean>? {
        fun who(group: Boolean, id: Int?) = when { id == null -> "?"; group -> "TG $id"; else -> "$id" }
        return when (e) {
            is com.allnetworktools.data.sdr.PmrEvent.Dmr -> when (val b = e.burst) {
                is com.allnetworktools.data.sdr.Dmr.Burst.Header -> "DMR · ${who(b.lc.group, b.lc.dst)} ← ${b.lc.src} · TS${e.slot}" to b.lc.privacy
                else -> null
            }
            is com.allnetworktools.data.sdr.PmrEvent.DpmrHeader -> "dPMR · ${who(e.header.callType == 0, e.header.called)} ← ${e.header.own}" to false
            is com.allnetworktools.data.sdr.PmrEvent.DigitalCall -> when {
                e.text != null -> listOfNotNull(e.system, e.src.ifBlank { null }, "« ${e.text} »").joinToString(" · ") to false
                e.end -> null
                else -> listOfNotNull(e.system, e.dst?.let { if (e.group && it.all(Char::isDigit)) "TG $it" else it }?.let { "$it ← ${e.src}" } ?: e.src).joinToString(" · ") to e.encrypted
            }
            else -> null
        }
    }
    var frequencyText by mutableStateOf("100.000")
    var volume by mutableFloatStateOf(0.8f)
    /** Below [SQUELCH_MIN] the squelch is off. */
    var squelch by mutableFloatStateOf(SQUELCH_MIN)
    var spectrum by mutableStateOf<FloatArray?>(null)
        private set
    var levelDb by mutableFloatStateOf(-120f)
        private set
    /** The Morse decoded in CW mode (issue #42), its last characters, and its speed in words a minute. */
    var cwText by mutableStateOf("")
        private set
    var cwWpm by mutableStateOf<Double?>(null)
        private set
    /** The last seconds of the spectrum, each line with the frequencies it covers. */
    val waterfall = ListenWaterfall()
    /** The centre the samples received now are on: [centerHz] once the radio has really moved there. */
    @Volatile private var streamHz = 0L
    /** The sound's manners with the phone's other sounds, and whether it is muted. */
    val sound = RadioSound(speech = false)
    /** Records what is heard, before the volume: turned down or muted by a call, the recording keeps the whole sound. */
    var recorder = com.allnetworktools.data.sdr.SoundRecorder()
        internal set

    fun startRecording() {
        if (!running) return
        val at = java.text.SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.ROOT).format(java.util.Date())
        // Broadcast FM in stereo; the other modes have a single sound.
        recorder.start("${mhz(frequencyHz)}MHz_${mode.label}_$at.wav", stereo = mode == ListenMode.Wfm, rate = ListenReceiver.AUDIO_RATE)
    }

    /** Where the radio is tuned (the middle of the 2 MHz window). */
    var centerHz by mutableLongStateOf(99_750_000L)
        private set
    /** The step of the dial; null follows the mode (100 kHz in WFM, 12.5 kHz in NFM…). */
    var stepChoice by mutableStateOf<Long?>(null)
    val stepHz: Long get() = stepChoice ?: autoStepHz
    /** The step "Auto" picks: in AM, 9 kHz on long and medium wave, 5 kHz on shortwave, the mode's step above. */
    val autoStepHz: Long get() = autoStep(mode, frequencyHz)
    /** How much of the window the spectrum shows: 1 for all of it, 16 for an eighth of a megahertz. */
    var zoom by mutableIntStateOf(1)
        private set
    /** The middle of what the spectrum shows, while zoomed in; it follows the channel when the channel leaves it. */
    var viewHz by mutableLongStateOf(100_000_000L)
        private set
    /** The middle of the spectrum frame shown, from the samples it was made of; 0 before the first one. */
    var frameMidHz by mutableLongStateOf(0L)
        private set
    var stationBand by mutableStateOf(ListenBand.Broadcast)
    /** What the FM station sends as RDS (null outside broadcast FM, or before anything has come). */
    var rds by mutableStateOf<com.allnetworktools.data.sdr.RdsInfo?>(null)
        private set
    /** The FM station is heard in stereo. */
    var stereo by mutableStateOf(false)
        private set
    /** Broadcast FM listened to for a while with no RDS heard. */
    var rdsSilent by mutableStateOf(false)
        private set
    /** Broadcast FM in mono whatever the station sends: less hiss on a weak one. */
    var forceMono by mutableStateOf(false)
        private set
    @Volatile private var wantMono = false
    fun chooseMono(on: Boolean) { forceMono = on; wantMono = on }
    /** The noise blanker: clicks set to zero before the filters. */
    var blanker by mutableStateOf(false)
        private set
    @Volatile private var wantBlanker = false
    fun chooseBlanker(on: Boolean) { blanker = on; wantBlanker = on }
    @Volatile private var wantStation = 100_000_000L

    @Volatile private var wantMode = ListenMode.Wfm
    @Volatile private var wantVolume = 0.8f
    @Volatile private var wantSquelch: Double? = null
    @Volatile private var wantZoom = 1
    /** The middle of the view, as a frequency: it stays in place while the radio moves under it. */
    @Volatile private var wantView = 0L

    override val sampleRate = ListenReceiver.SAMPLE_RATE
    override fun tuneHz(): Long {
        // The channel sits 250 kHz off the centre, away from the radio's own DC spike.
        centerHz = OffCentre.listenCentre(frequencyHz, below = true, range())
        streamHz = centerHz
        frameMidHz = 0L
        wantStation = frequencyHz
        follow(force = true)
        return centerHz
    }

    /** What the radio plugged in reaches (through its converter); null when unknown. */
    private fun range(): LongRange? {
        val s = com.allnetworktools.data.sdr.SdrSettings
        return s.kind?.let { s.tunable(it, s.product) }
    }

    /** Width of the spectrum shown, in Hz. */
    val viewSpanHz: Long get() = ListenReceiver.SAMPLE_RATE.toLong() / zoom

    /** The middle of the view as an offset from the window's centre, kept inside the window. */
    fun viewOffsetHz(): Long {
        val room = (ListenReceiver.SAMPLE_RATE - viewSpanHz) / 2
        return (viewHz - centerHz).coerceIn(-room, room)
    }

    /** The middle of the spectrum on screen: where its last frame was cut, or where the view is when none comes. */
    val shownMidHz: Long get() = if (running && frameMidHz != 0L) frameMidHz else centerHz + viewOffsetHz()

    fun chooseZoom(z: Int) {
        zoom = z.coerceIn(1, MAX_ZOOM)
        wantZoom = zoom
        follow(force = true)
    }

    /** Recentres the view on the channel when it is forced to or when the channel left it. */
    private fun follow(force: Boolean) {
        val half = viewSpanHz / 2
        // Not while a finger drags along the spectrum: the view recentring under it would carry the frequency away.
        if (force || (!dragging && kotlin.math.abs(frequencyHz - (centerHz + viewOffsetHz())) > half * 9 / 10)) viewHz = frequencyHz
        wantView = centerHz + viewOffsetHz()
    }

    fun parsedHz(): Long? = parseMhz(frequencyText)

    fun typedFrequency() { parsedHz()?.let { rasterHz = if (it % 12_500 == 6_250L) it else 0L; tune(it) } }

    fun chooseMode(m: ListenMode) {
        takeMode(m)
        clearCentre()
    }

    private fun takeMode(m: ListenMode) {
        dvCall = null
        if (m != mode) { cwText = ""; cwWpm = null }
        mode = m
        wantMode = m
        gain.profile = when (m) {
            ListenMode.Wfm -> com.allnetworktools.data.sdr.GainProfile.Strong
            ListenMode.Am, ListenMode.Usb, ListenMode.Lsb, ListenMode.Cw -> com.allnetworktools.data.sdr.GainProfile.Narrow
            else -> com.allnetworktools.data.sdr.GainProfile.Data
        }
    }

    fun setVolumeLevel(v: Float) { volume = v; wantVolume = v }

    fun setSquelchLevel(v: Float) { squelch = v; wantSquelch = if (v <= SQUELCH_MIN) null else v.toDouble() }

    /** Loudness boost after the demodulator, 0 to [MAX_BOOST_DB] dB, held under full scale by a look-ahead limiter (issue #39). */
    var boostDb by mutableFloatStateOf(0f)
        private set
    @Volatile private var wantBoost = 0f
    fun setBoost(db: Float) { boostDb = db; wantBoost = db }

    /** Notches set from the spectrum, in absolute hertz: they stay on their frequency when the dial moves. */
    val notches = androidx.compose.runtime.mutableStateListOf<Long>()

    fun addNotch(hz: Long) {
        if (notches.any { kotlin.math.abs(it - hz) < 500 }) return
        if (notches.size >= MAX_NOTCHES) notches.removeAt(0)
        notches += hz
    }

    fun removeNotch(hz: Long) { notches.remove(hz) }

    /** Where a long press at [fraction] of the spectrum width falls, in hertz. */
    fun hzAt(fraction: Float): Long = centerHz + viewOffsetHz() + ((fraction.coerceIn(0f, 1f) - 0.5f) * viewSpanHz).toLong()

    /** Tunes to [hz]: inside the window only the digital tuner moves, outside the radio follows. */
    fun tune(hz: Long) {
        if (hz != frequencyHz) { dvCall = null; rds = null; stereo = false }
        // Not while transmitting: the radio stays where the transmission was checked.
        if (tx.transmitting) return
        val down = hz < frequencyHz
        frequencyHz = hz
        wantStation = hz
        frequencyText = mhz(hz)
        if (!running && !starting) {
            // Stopped, the window follows too: the channel stays in the view, and a tap there tunes near it.
            if (kotlin.math.abs(hz - centerHz) > MAX_OFFSET_HZ) { centerHz = OffCentre.listenCentre(hz, below = true, range()); viewHz = hz }
            else if (!dragging) viewHz = hz
            return
        }
        val off = hz - centerHz
        val inside = kotlin.math.abs(off) <= MAX_OFFSET_HZ
        // Crossing the radio's own DC residue, the radio moves to the other side of the channel, with room ahead the way
        // the dial goes; not under a finger, which may only pass over it ([endDrag] looks again).
        if (inside && (dragging || OffCentre.clear(mode, off, ListenReceiver.SAMPLE_RATE))) follow(force = false)
        else moveWindow(below = !inside || !down, force = !inside)
    }

    /** Tunes the radio beside the channel, under it or over it; [force]: the view goes back on the channel. */
    private fun moveWindow(below: Boolean, force: Boolean) {
        val to = OffCentre.listenCentre(frequencyHz, below, range())
        centerHz = to
        follow(force)
        retune(to) { streamHz = to }
    }

    /** The channel was left on the radio's own DC residue (a drag that ended there, a wider mode): the radio moves aside. */
    private fun clearCentre() {
        if (!running || dragging || tx.transmitting) return
        val off = frequencyHz - centerHz
        if (!OffCentre.clear(mode, off, ListenReceiver.SAMPLE_RATE)) moveWindow(below = off >= 0, force = false)
    }

    /** A step on the dial, in the chosen step. */
    fun step(direction: Int) = tune(next(frequencyHz, direction, stepHz, rasterHz))

    /** A channel the dial's steps are counted from, for the bands whose channels are not whole steps; 0 for whole steps. */
    private var rasterHz = 0L

    private fun snap(hz: Long): Long = snap(hz, stepHz, rasterHz)

    /** [fraction] is the position along the spectrum shown, 0 on the left edge and 1 on the right one. */
    fun tuneFraction(fraction: Float) {
        val hz = centerHz + viewOffsetHz() + ((fraction.coerceIn(0.01f, 0.99f) - 0.5f) * viewSpanHz).toLong()
        // Never past the edges of the window, where the filters cut; while dragging, not past where the radio would have
        // to be retuned either (the view would jump under the finger): the edge steps of [dragFraction] go further.
        val lim = if (dragging) MAX_OFFSET_HZ else MAX_OFFSET_HZ + 100_000L
        var v = snap(hz.coerceIn(centerHz - lim, centerHz + lim))
        // Rounding to the step must not carry a drag past that limit either.
        if (dragging) { while (v > centerHz + lim) v -= stepHz; while (v < centerHz - lim) v += stepHz }
        tune(v)
    }

    /** A finger is dragging along the spectrum. */
    private var dragging = false
    private var lastEdgeMs = 0L

    fun startDrag() { dragging = true; lastEdgeMs = 0L }

    fun endDrag() { dragging = false; clearCentre() }

    /**
     * A drag along the spectrum at [fraction]: the view stays still under the finger and the channel follows it. Held
     * against an edge, the view and the channel move by a quarter of the width at a time, every [EDGE_MS], as the
     * spectrum analyser does (recentring at each move made the frequency run away there).
     */
    fun dragFraction(fraction: Float, nowMs: Long = System.currentTimeMillis()) {
        val f = fraction.coerceIn(0f, 1f)
        if (f >= EDGE && f <= 1 - EDGE) { tuneFraction(f); return }
        if (nowMs - lastEdgeMs < EDGE_MS) return
        lastEdgeMs = nowMs
        val step = (if (f < EDGE) -1 else 1) * viewSpanHz / 4
        viewHz = centerHz + viewOffsetHz() + step
        tune(snap(frequencyHz + step))
        wantView = centerHz + viewOffsetHz()
    }

    /** Tunes to [hz] in the mode its band usually uses (from the spectrum's marker). */
    fun listenAt(hz: Long) {
        takeMode(ListenMode.guess(hz))
        rasterHz = 0L
        tune(hz)
    }

    fun preset(p: ListenPreset) {
        takeMode(p.mode)
        rasterHz = p.hz
        tune(p.hz)
    }

    override fun newSink(): SdrSink {
        val track = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
            .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_FLOAT).setSampleRate(ListenReceiver.AUDIO_RATE).setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build())
            .setTransferMode(AudioTrack.MODE_STREAM).setBufferSizeInBytes(ListenReceiver.AUDIO_RATE * 8 / 2).build()
        track.play()
        audioOut = track
        val scaled = FloatArray(8192)
        val rx = ListenReceiver { _, _ -> }
        // Stereo frames in every mode: broadcast FM in stereo, the others the same on both sides.
        rx.stereoOut = { b, n ->
            recorder.write(b, n)
            val v = wantVolume * wantVolume
            for (i in 0 until 2 * n) scaled[i] = b[i] * v
            // Reception picks up after a transmission: the speaker was cut for it, and comes back with the first sound.
            if (track.playState != AudioTrack.PLAYSTATE_PLAYING) runCatching { track.play() }
            track.write(scaled, 0, 2 * n, AudioTrack.WRITE_NON_BLOCKING)
        }
        rx.fm.deemphasisUs = if (Locale.getDefault().country in com.allnetworktools.data.sdr.FmMpx.DEEMPHASIS_75) 75.0 else 50.0
        // Digital voice: who talks to whom, and whether the call is encrypted (then it stays silent).
        rx.dvEvent = { e -> dvDescribe(e)?.let { d -> post { dvCall = d } } }
        var analyzer = RowSpectrum(BINS)
        // The sound shares this thread: on a phone it fills, the spectrum is what gives way.
        val pace = com.allnetworktools.data.sdr.DrawingPace(2)
        var lastFrame = 0L
        var notchKey: Pair<List<Long>, Long>? = null
        var quietSinceMs = 0L
        var open = false
        var fmStation = -1L
        var fmSinceMs = 0L
        val voice = sound.open()
        voice.attach { track.setVolume(it) }
        return object : SdrSink {
            override fun feed(buf: ByteArray, len: Int) {
                val t0 = System.nanoTime()
                rx.mode = wantMode
                // From where the samples are, not where the radio is going. Too far, it has not got there yet.
                val at = streamHz
                val off = wantStation - at
                if (kotlin.math.abs(off) < ListenReceiver.SAMPLE_RATE / 2) rx.offsetHz = off.toDouble()
                rx.stationHz = wantStation
                rx.fm.forceMono = wantMono
                rx.squelchDb = wantSquelch
                rx.boostDb = wantBoost
                rx.blankerOn = wantBlanker
                // The notches as offsets from the middle of the stream; a new array only when they or the centre moved.
                val nk = notches.toList() to at
                if (nk != notchKey) { notchKey = nk; rx.notchesHz = DoubleArray(nk.first.size) { (nk.first[it] - nk.second).toDouble() } }
                rx.feed(buf, len)
                // Zoomed in, a longer FFT keeps BINS points across the narrower view.
                val z = wantZoom
                if (analyzer.points != BINS * z) analyzer = RowSpectrum(BINS * z)
                // The spectrum is drawing work: only while the page is on screen (B: battery).
                val showing = com.allnetworktools.data.sdr.ScreenShown.shows(com.allnetworktools.model.Tool.Listen)
                val t1 = System.nanoTime()
                if (showing) analyzer.accumulate(buf, len, maxOf(1, analyzer.count(len / 2, DRAWN_SHARE) shr pace.cut))
                pace.spent(System.nanoTime() - t1, len / 2, ListenReceiver.SAMPLE_RATE, rest = t1 - t0)
                val now = System.currentTimeMillis()
                if (now - lastFrame >= 100) {
                    lastFrame = now
                    val room = (ListenReceiver.SAMPLE_RATE - ListenReceiver.SAMPLE_RATE / z) / 2L
                    val view = (wantView - at).coerceIn(-room, room)
                    val f = if (showing) analyzer.frame()?.let { cutView(it, z, view) } else null
                    // What the frame covers, for the waterfall; unzoomed, it is the whole window.
                    val mid = at + view
                    val width = ListenReceiver.SAMPLE_RATE.toLong() / z
                    val level = rx.levelDb.toFloat()
                    // With a squelch set: a station coming up after at least 2 s of quiet sounds the "found" cue.
                    val sq = wantSquelch
                    val nowOpen = sq != null && level >= sq
                    if (nowOpen && !open && quietSinceMs != 0L && now - quietSinceMs >= 2_000) com.allnetworktools.util.SoundCues.play(com.allnetworktools.util.Cue.Found)
                    if (!nowOpen && (open || quietSinceMs == 0L)) quietSinceMs = now
                    open = nowOpen
                    // Stereo and RDS in broadcast FM only; an equal snapshot changes nothing on screen.
                    val fmOn = wantMode == ListenMode.Wfm
                    val info = if (fmOn) rx.fm.rds.info.takeIf { it.groups > 0 || it.synced || it.pi != 0 } else null
                    val st = fmOn && rx.fm.stereo
                    if (!fmOn || wantStation != fmStation) { fmStation = if (fmOn) wantStation else -1L; fmSinceMs = now }
                    val silent = fmOn && info == null && now - fmSinceMs > 8_000
                    // The Morse decoded, read here with the level (ten times a second) rather than letter by letter.
                    val morse = rx.cwText
                    val speed = rx.cwWpm
                    post { if (f != null) { spectrum = f; frameMidHz = mid; waterfall.add(f, mid, width) }; levelDb = level; rds = info; stereo = st; rdsSilent = silent; cwText = morse; cwWpm = speed }
                }
            }

            override fun close() {
                recorder.stop()
                voice.close()
                if (audioOut === track) audioOut = null
                runCatching { track.stop(); track.release() }
                post { spectrum = null; dvCall = null; rds = null; stereo = false; rdsSilent = false; cwWpm = null }
            }
        }
    }

    private var mic: com.allnetworktools.data.sdr.MicSource? = null
    @Volatile private var audioOut: AudioTrack? = null

    /** What the current mode transmits as; WFM (broadcast) never. */
    val txMode: com.allnetworktools.data.sdr.TxMode? get() = when (mode) {
        ListenMode.Nfm -> com.allnetworktools.data.sdr.TxMode.Fm
        ListenMode.Am -> com.allnetworktools.data.sdr.TxMode.Am
        ListenMode.Usb -> com.allnetworktools.data.sdr.TxMode.Usb
        ListenMode.Lsb -> com.allnetworktools.data.sdr.TxMode.Lsb
        // CW is receive only here: keying a carrier by hand is not what push to talk does.
        ListenMode.Wfm, ListenMode.Dv, ListenMode.Cw -> null
    }

    /** Push to talk: the microphone goes out on the tuned frequency, in the tuned mode, until [releaseTalk]. */
    fun pushToTalk(device: com.allnetworktools.data.sdr.SdrDevice?) {
        if (tx.transmitting) return
        val m = txMode ?: return
        // The sound the receiver still holds (about half a second) must not reach the microphone: the speaker stops and
        // empties first, and what is still decoded until the radio transmits stays silent.
        sound.hold(true)
        audioOut?.let { runCatching { it.pause(); it.flush() } }
        val src = com.allnetworktools.data.sdr.MicSource()
        if (!src.start()) { sound.hold(false); tx.error = S(R.string.tx_mic_failed); return }
        val (below, above) = when (m) {
            com.allnetworktools.data.sdr.TxMode.Fm -> 6_000 to 6_000
            com.allnetworktools.data.sdr.TxMode.Am -> 3_000 to 3_000
            com.allnetworktools.data.sdr.TxMode.Usb -> 0 to 3_000
            com.allnetworktools.data.sdr.TxMode.Lsb -> 3_000 to 0
        }
        val e = com.allnetworktools.data.sdr.Emission.around(frequencyHz, below, above, com.allnetworktools.data.sdr.TxUse.Amateur)
        val stream = com.allnetworktools.data.sdr.TxStream(com.allnetworktools.data.sdr.AudioModulator(src, m), TX_RATE, TX_SHIFT.toDouble())
        mic = src
        if (!tx.send(device, this, e, TX_RATE, frequencyHz - TX_SHIFT, stream) { src.close(); sound.hold(false); clearCentre() }) { src.close(); sound.hold(false); mic = null; return }
        // A transmission never outlives a press by accident: it is cut after [MAX_TALK_MS], as a radio's time-out timer does.
        talkTimer?.cancel()
        talkTimer = scope.launch(block = { kotlinx.coroutines.delay(MAX_TALK_MS); releaseTalk() })
    }

    private var talkTimer: kotlinx.coroutines.Job? = null

    fun releaseTalk() { talkTimer?.cancel(); talkTimer = null; mic?.close(); mic = null }

    internal fun setForTest(db: FloatArray, level: Float, rdsInfo: com.allnetworktools.data.sdr.RdsInfo? = null, inStereo: Boolean = false, morse: String = "", morseWpm: Double? = null) {
        repeat(ListenWaterfall.ROWS) { k -> waterfall.add(FloatArray(db.size) { i -> db[i] + ((k * 7 + i) % 5) - 2f }, centerHz + viewOffsetHz(), viewSpanHz) }
        frameMidHz = centerHz + viewOffsetHz()
        spectrum = db; levelDb = level; rds = rdsInfo; stereo = inStereo; cwText = morse; cwWpm = morseWpm; markRunningForTest()
    }

    companion object {
        const val BINS = 1024
        /** The part of the signal the spectrum goes through: 4 FFTs of 4 096 points a transfer. */
        private const val DRAWN_SHARE = 0.25
        /** Transmit rate: 50 times the microphone's 48 kHz. */
        const val TX_RATE = 2_400_000
        /** The signal goes out this far above the tuned frequency of the radio, clear of its carrier leak. */
        const val TX_SHIFT = 300_000L
        /** The longest one press may transmit. */
        const val MAX_TALK_MS = 180_000L
        const val MAX_ZOOM = 16
        const val MAX_BOOST_DB = 24f
        const val MAX_NOTCHES = 4
        val Zooms = listOf(1, 2, 4, 8, 16)
        val Steps = listOf(100L, 500L, 1_000L, 5_000L, 12_500L, 25_000L, 100_000L)

        fun autoStep(mode: ListenMode, hz: Long): Long = when {
            mode != ListenMode.Am -> mode.stepHz
            hz < 1_710_000L -> 9_000L
            hz < 30_000_000L -> 5_000L
            else -> mode.stepHz
        }

        /**
         * [hz] on the nearest step of [step], counted from [raster], within 1 MHz of it, for the steps of a channel plan (5 to 25 kHz).
         * PMR446's channels sit half a step off whole ones (446.00625, 446.01875… MHz), however the dial got there.
         */
        fun snap(hz: Long, step: Long, raster: Long): Long {
            val from = when {
                step == 12_500L && hz in 446_000_000L until 446_200_000L -> 446_006_250L
                step in 5_000L..25_000L && kotlin.math.abs(hz - raster) <= 1_000_000L -> raster % step
                else -> 0L
            }
            return Math.floorDiv(hz - from + step / 2, step) * step + from
        }

        /** The first step of the dial past [hz], up ([direction] 1) or down (-1). */
        fun next(hz: Long, direction: Int, step: Long, raster: Long): Long = snap(hz + direction * (step / 2 + 1), step, raster)

        /** The frequency in MHz down to 100 Hz, as typed in the field. */
        fun mhz(hz: Long): String = "%.4f".format(Locale.US, hz / 1e6)

        /** A frequency typed in MHz, with a point or a comma; null when it is not one from 0.1 to 6000 MHz. */
        fun parseMhz(text: String): Long? = text.trim().replace(',', '.').toDoubleOrNull()?.takeIf { it in 0.1..6000.0 }?.let { (it * 1e6).roundToLong() }

        /** The [BINS] points of a frame from an FFT [z] times longer, around [viewOffsetHz] from its centre. */
        fun cutView(frame: FloatArray, z: Int, viewOffsetHz: Long): FloatArray {
            if (z == 1) return frame
            val mid = frame.size / 2 + (viewOffsetHz.toDouble() / ListenReceiver.SAMPLE_RATE * frame.size).toInt()
            val from = (mid - BINS / 2).coerceIn(0, frame.size - BINS)
            return frame.copyOfRange(from, from + BINS)
        }

        const val SQUELCH_MIN = -70f
        private const val MAX_OFFSET_HZ = 800_000L
        /** Held this close to an edge of the spectrum (a fraction of its width), a drag moves the view. */
        const val EDGE = 0.04f
        const val EDGE_MS = 700L
    }
}

/** Characters of decoded Morse shown on one line. */
internal const val CW_LINE = 40

private fun presets(): List<ListenPreset> {
    val ham = ListenBand.Ham
    val bc = ListenBand.Broadcast
    val air = ListenBand.AirSea
    val ut = ListenBand.Utility
    val sp = ListenBand.Space
    return listOf(
        // Radio amateurs: the voice part of each band, lower sideband below 10 MHz and upper above.
        ListenPreset("160 m", 1_840_000L, ListenMode.Lsb, ham),
        ListenPreset("80 m", 3_700_000L, ListenMode.Lsb, ham),
        ListenPreset("40 m", 7_100_000L, ListenMode.Lsb, ham),
        ListenPreset("20 m", 14_200_000L, ListenMode.Usb, ham),
        ListenPreset("FT8 20 m", 14_074_000L, ListenMode.Usb, ham),
        ListenPreset("17 m", 18_130_000L, ListenMode.Usb, ham),
        ListenPreset("15 m", 21_250_000L, ListenMode.Usb, ham),
        ListenPreset("12 m", 24_950_000L, ListenMode.Usb, ham),
        ListenPreset("10 m", 28_500_000L, ListenMode.Usb, ham),
        ListenPreset("6 m", 50_150_000L, ListenMode.Usb, ham),
        ListenPreset("2 m", 145_500_000L, ListenMode.Nfm, ham),
        ListenPreset("70 cm", 433_500_000L, ListenMode.Nfm, ham),
        // Broadcasting: FM, medium wave and the shortwave broadcast bands, named by their wavelength.
        ListenPreset(S(R.string.fm_radio), 100_000_000L, ListenMode.Wfm, bc),
        ListenPreset(S(R.string.listen_mw), 1_215_000L, ListenMode.Am, bc),
        ListenPreset("90 m", 3_250_000L, ListenMode.Am, bc),
        ListenPreset("75 m", 3_950_000L, ListenMode.Am, bc),
        ListenPreset("60 m", 4_900_000L, ListenMode.Am, bc),
        ListenPreset("49 m", 6_000_000L, ListenMode.Am, bc),
        ListenPreset("41 m", 7_300_000L, ListenMode.Am, bc),
        ListenPreset("31 m", 9_650_000L, ListenMode.Am, bc),
        ListenPreset("25 m", 11_850_000L, ListenMode.Am, bc),
        ListenPreset("22 m", 13_700_000L, ListenMode.Am, bc),
        ListenPreset("19 m", 15_400_000L, ListenMode.Am, bc),
        ListenPreset("16 m", 17_700_000L, ListenMode.Am, bc),
        ListenPreset("13 m", 21_600_000L, ListenMode.Am, bc),
        ListenPreset("11 m", 25_900_000L, ListenMode.Am, bc),
        // Aviation and sea.
        ListenPreset(S(R.string.aviation), 121_500_000L, ListenMode.Am, air),
        ListenPreset("VOLMET", 5_505_000L, ListenMode.Usb, air),
        ListenPreset(S(R.string.listen_marine), 156_800_000L, ListenMode.Nfm, air),
        // Everyday radios and time signals.
        ListenPreset("PMR446", 446_006_250L, ListenMode.Nfm, ut),
        ListenPreset("CB 19", 27_185_000L, ListenMode.Am, ut),
        ListenPreset("LPD 433", 433_075_000L, ListenMode.Nfm, ut),
        ListenPreset("WWV", 10_000_000L, ListenMode.Am, ut),
        ListenPreset("WWV", 15_000_000L, ListenMode.Am, ut),
        // Satellites and the space station.
        ListenPreset("ISS", 145_800_000L, ListenMode.Nfm, sp),
        ListenPreset("ISS APRS", 145_825_000L, ListenMode.Nfm, sp),
        ListenPreset("SO-50", 436_795_000L, ListenMode.Nfm, sp),
        ListenPreset("Meteor-M", 137_900_000L, ListenMode.Wfm, sp),
    )
}

/** Hz as a short label: "500 Hz", "12.5 kHz". */
private fun stepLabel(hz: Long): String =
    if (hz < 1_000) "$hz Hz" else "%s kHz".format(Locale.getDefault(), if (hz % 1_000 == 0L) (hz / 1_000).toString() else "%.1f".format(Locale.getDefault(), hz / 1e3))

/** The key under which the side picked (reception or transmission) is remembered. */
internal const val LISTEN_KEY = "ListenTool"

@Composable
fun ListenTool(vm: MainViewModel) {
    val c = vm.tools.listen
    val device by vm.sdrDevice.collectAsStateWithLifecycle()
    // Reception and transmission are two pages of the same tool.
    if (RxTxMemory.chosen[LISTEN_KEY] == RxTx.Tx) ListenTxPage(c, device)
    else ListenRxPage(c, device)
}

/** Reception, laid out as the spectrum analyser: the spectrum, the waterfall and the tuning line stay, only the settings scroll. */
@Composable
private fun ListenRxPage(c: ListenController, device: com.allnetworktools.data.sdr.SdrDevice?) {
    val nav = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val layout = ListenLayout.of(maxWidth.value, (maxHeight - nav).value, wideScreen)
        val settingsWidth = leftPane(maxWidth, even = false) + 16.dp
        if (layout.sideBySide) Row(Modifier.fillMaxSize()) {
            // The settings on the left and the spectrum on the right, as every tool in a wide window.
            Box(Modifier.width(settingsWidth)) { PagePane { ListenSettings(c, device, layout) } }
            ListenTop(c, device, layout, Modifier.weight(1f).padding(start = PaneGap, end = 16.dp, top = 4.dp))
        } else Column(Modifier.fillMaxSize()) {
            ListenTop(c, device, layout, Modifier.padding(horizontal = 16.dp).padding(top = 4.dp, bottom = 8.dp))
            Box(Modifier.weight(1f)) { PageColumn { ListenSettings(c, device, layout) } }
        }
    }
}

/** What scrolls on the reception page. */
@Composable
private fun ColumnScope.ListenSettings(c: ListenController, device: com.allnetworktools.data.sdr.SdrDevice?, layout: ListenLayout) {
    if (!layout.tabsOnTop) RxTxRow(LISTEN_KEY)
    if (ToolTabRow("ListenTool0", map = false, mainLabel = S(R.string.listen_title)) == ToolTab.Main) {
        // A tap on a notch's chip removes it.
        if (c.notches.isNotEmpty()) SectionCard {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                c.notches.toList().forEach { hz ->
                    AntFilterChip(S(R.string.listen_notch_chip, ListenController.mhz(hz)), true, { c.removeNotch(hz) })
                }
            }
        }
        if (c.mode == ListenMode.Dv) SectionCard {
            // The whole call, and what may be heard while there is none; the spectrum shows its first two lines.
            Text(c.dvCall?.let { dvText(it) } ?: S(R.string.listen_dv_waiting), style = rf(13, 18, 600, tnum = true))
        }
        RecordCard(c)
        if (c.mode == ListenMode.Wfm && (c.running || c.rds != null)) RdsCard(c)
        SectionCard {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                ModeChips(c, transmit = false)
                StepChips(c)
            }
        }
        StationsCard(c, device)
        SoundCard(c)
        SectionCard {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(S(R.string.listen_zoom), style = rf(13, 18, 600), color = cs.onSurfaceVariant)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    ListenController.Zooms.forEach { z ->
                        val w = ListenReceiver.SAMPLE_RATE / z
                        AntFilterChip(if (w >= 1_000_000) "%d MHz".format(Locale.getDefault(), w / 1_000_000) else "%d kHz".format(Locale.getDefault(), w / 1_000), c.zoom == z, { c.chooseZoom(z) })
                    }
                }
                Text(S(R.string.listen_tap_hint) + " " + S(R.string.listen_pinch_hint) + " " + S(R.string.listen_notch_hint), style = rf(12, 16), color = cs.onSurfaceVariant)
            }
        }
    } else {
        SectionCard {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(S(R.string.gain), style = rf(13, 18, 600), color = cs.onSurfaceVariant)
                GainSettings(c.gain) { c.applyGains() }
            }
        }
        SectionCard {
            Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Symbol(Sym.Info, size = 22.dp, tint = AntTheme.accent.accent)
                Text(S(R.string.listen_how_it_works) + " " + S(R.string.listen_fm_how), style = rf(13, 18), color = cs.onSurfaceVariant)
            }
        }
    }
}

/** Records what is heard, then plays or shares the last recording. */
@Composable
private fun RecordCard(c: ListenController) {
    val r = c.recorder
    val actions = com.allnetworktools.ui.LocalActions.current
    androidx.compose.runtime.LaunchedEffect(r) { r.recover() }
    SectionCard {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            val enabled = c.running || r.active
            val fg = if (r.active) cs.onError else if (enabled) AntTheme.accent.onContainer else cs.onSurface.copy(alpha = 0.38f)
            Row(
                Modifier.fillMaxWidth().height(48.dp).clip(RoundedCornerShape(24.dp))
                    .background(if (r.active) cs.error else if (enabled) AntTheme.accent.container else cs.onSurface.copy(alpha = 0.12f))
                    .clickable(enabled = enabled, role = androidx.compose.ui.semantics.Role.Button) { if (r.active) r.stop() else c.startRecording() }
                    .padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterHorizontally),
            ) {
                if (r.active) Symbol(Sym.Stop, size = 22.dp, filled = true, tint = fg, description = null)
                else Box(Modifier.size(14.dp).clip(CircleShape).background(if (enabled) cs.error else fg))
                Text(
                    if (r.active) S(R.string.listen_rec_stop) + " · " + recTime(r.seconds) else S(R.string.listen_rec),
                    style = rf(15, 20, 600, tnum = true), color = fg, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                )
            }
            r.problem?.let {
                Text(S(if (it == com.allnetworktools.data.sdr.SoundRecorder.Problem.Full) R.string.listen_rec_full else R.string.could_not_write_the_file), style = rf(13, 18), color = AntTheme.net.poor)
            }
            val last = r.last
            if (last != null && !r.active) Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(last.name, style = rf(13, 18, 600, tnum = true), maxLines = 2, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                    val size = android.text.format.Formatter.formatShortFileSize(androidx.compose.ui.platform.LocalContext.current, last.bytes)
                    Text(recTime(last.seconds) + " · " + size, style = rf(12, 16, tnum = true), color = cs.onSurfaceVariant)
                }
                com.allnetworktools.ui.components.IconCircleButton(Sym.PlayArrow, { actions.openMedia(last.uri, "audio/x-wav") }, label = S(R.string.listen_rec_play))
                com.allnetworktools.ui.components.IconCircleButton(Sym.Share, { actions.shareMedia(last.name, last.uri, "audio/x-wav") }, label = S(R.string.listen_rec_share))
            }
            Text(S(R.string.listen_rec_hint), style = rf(12, 16), color = cs.onSurfaceVariant)
        }
    }
}

/** "4:05", "1:12:30". */
internal fun recTime(s: Int): String =
    if (s >= 3600) "%d:%02d:%02d".format(Locale.US, s / 3600, s / 60 % 60, s % 60) else "%d:%02d".format(Locale.US, s / 60, s % 60)

/** Stations one tap away, one tab per group; those the radio cannot tune are left out. */
@Composable
private fun StationsCard(c: ListenController, device: com.allnetworktools.data.sdr.SdrDevice?) {
    SectionCard {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(S(R.string.listen_presets), style = rf(13, 18, 600), color = cs.onSurfaceVariant)
            val range = device?.let { com.allnetworktools.data.sdr.SdrSettings.tunable(it.kind, it.usb?.productName) }
            val all = presets().filter { range == null || it.hz in range }
            val bands = ListenBand.entries.filter { b -> all.any { it.band == b } }
            val band = if (c.stationBand in bands) c.stationBand else bands.firstOrNull()
            androidx.compose.foundation.lazy.LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                items(bands.size) { i -> val b = bands[i]; AntFilterChip(S(b.label), b == band, { c.stationBand = b }) }
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                all.filter { it.band == band }.forEach { p ->
                    AntFilterChip("${p.label} · ${"%.3f".format(Locale.getDefault(), p.hz / 1e6)}", c.frequencyHz == p.hz && c.mode == p.mode, { c.preset(p) })
                }
            }
        }
    }
}

/** The volume and its boost, the squelch, the noise blanker. */
@Composable
private fun SoundCard(c: ListenController) {
    SectionCard {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(S(R.string.listen_volume), style = rf(13, 18, 600), color = cs.onSurfaceVariant)
            Slider(c.volume, { c.setVolumeLevel(it) }, valueRange = 0f..1f)
            Text(
                if (c.boostDb <= 0f) S(R.string.listen_boost_off) else S(R.string.listen_boost, "%.0f".format(Locale.getDefault(), c.boostDb)),
                style = rf(13, 18, 600), color = cs.onSurfaceVariant,
            )
            Slider(c.boostDb, { c.setBoost(Math.round(it / 3f) * 3f) }, valueRange = 0f..ListenController.MAX_BOOST_DB, steps = 7)
            Text(
                if (c.squelch <= ListenController.SQUELCH_MIN) S(R.string.listen_squelch_off) else S(R.string.listen_squelch, "%.0f".format(Locale.getDefault(), c.squelch)),
                style = rf(13, 18, 600), color = cs.onSurfaceVariant,
            )
            Slider(c.squelch, { c.setSquelchLevel(it) }, valueRange = ListenController.SQUELCH_MIN..-5f)
            AntFilterChip(S(R.string.listen_noise_blanker), c.blanker, { c.chooseBlanker(!c.blanker) })
            Text(S(R.string.listen_noise_blanker_hint), style = rf(12, 16), color = cs.onSurfaceVariant)
        }
    }
}

/** Broadcast FM: stereo or mono, and what the station sends as RDS; its other frequencies tune with a tap. */
@Composable
private fun RdsCard(c: ListenController) {
    val info = c.rds
    SectionCard {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(S(R.string.listen_rds_title), Modifier.weight(1f), style = rf(13, 18, 600), color = cs.onSurfaceVariant)
                if (c.running) com.allnetworktools.ui.components.StatusChip(
                    S(if (c.stereo) R.string.listen_stereo else R.string.listen_mono), if (c.stereo) AntTheme.net.good else cs.outline,
                )
            }
            if (info == null) {
                Text(S(if (c.rdsSilent) R.string.listen_rds_none else R.string.listen_rds_waiting), style = rf(13, 18), color = cs.onSurfaceVariant)
            } else {
                val name = info.ps.ifEmpty { info.psPartial }.trim()
                if (name.isNotEmpty()) Text(name, style = rf(22, 28, 700))
                if (info.radioText.isNotBlank()) Text(info.radioText.trim(), style = rf(15, 20))
                val rbds = Locale.getDefault().country in RBDS_COUNTRIES
                val facts = listOfNotNull(
                    rdsPtyName(info.pty, rbds),
                    info.country?.let { Locale("", it).getDisplayCountry(Locale.getDefault()) },
                    if (rbds) info.callSign else null,
                    if (info.pi != 0) "PI %04X".format(info.pi) else null,
                )
                if (facts.isNotEmpty()) Text(facts.joinToString(" · "), style = rf(13, 18, tnum = true), color = cs.onSurfaceVariant)
                if (info.tp) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Symbol(Sym.DirectionsCar, size = 18.dp, tint = if (info.ta) AntTheme.net.fair else cs.onSurfaceVariant)
                    Text(
                        S(if (info.ta) R.string.listen_rds_traffic_now else R.string.listen_rds_traffic),
                        style = rf(13, 18, if (info.ta) 600 else 400), color = if (info.ta) cs.onSurface else cs.onSurfaceVariant,
                    )
                }
                if (info.clockUtcSec > 0) {
                    val t = java.time.Instant.ofEpochMilli(info.clockUtcSec * 1000 + (System.currentTimeMillis() - info.clockAtMs))
                        .atOffset(java.time.ZoneOffset.ofTotalSeconds(info.clockOffsetMin * 60))
                    Text(S(R.string.listen_rds_clock, "%02d:%02d".format(t.hour, t.minute)), style = rf(13, 18, tnum = true), color = cs.onSurfaceVariant)
                }
                val others = info.afMhz.filter { kotlin.math.abs(it * 1e6 - c.frequencyHz) > 50_000 }
                if (others.isNotEmpty()) {
                    Text(S(R.string.listen_rds_also_on), style = rf(13, 18, 600), color = cs.onSurfaceVariant)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        others.forEach { mhz ->
                            AntFilterChip("%.1f MHz".format(Locale.getDefault(), mhz), false, { c.tune(Math.round(mhz * 10) * 100_000L) })
                        }
                    }
                }
                if (info.synced) Text(S(R.string.listen_rds_quality, "%.0f".format(Locale.getDefault(), info.okPct)), style = rf(12, 16, tnum = true), color = cs.onSurfaceVariant)
            }
            AntFilterChip(S(R.string.listen_force_mono), c.forceMono, { c.chooseMono(!c.forceMono) })
        }
    }
}

/** Where stations follow the RBDS (North America): its own programme types, and call letters in the PI. */
private val RBDS_COUNTRIES = setOf("US", "CA", "MX", "PR")

// NRSC-4-B, the RBDS's programme types: the names of the American formats, as the radios there show them.
private val RBDS_PTY = listOf(
    "", "News", "Information", "Sports", "Talk", "Rock", "Classic rock", "Adult hits", "Soft rock", "Top 40", "Country",
    "Oldies", "Soft", "Nostalgia", "Jazz", "Classical", "Rhythm and blues", "Soft R&B", "Foreign language", "Religious music",
    "Religious talk", "Personality", "Public", "College", "Spanish talk", "Spanish music", "Hip hop", "", "", "Weather",
    "Emergency test", "Emergency",
)

private val RDS_PTY = intArrayOf(
    0, R.string.rds_pty_1, R.string.rds_pty_2, R.string.rds_pty_3, R.string.rds_pty_4, R.string.rds_pty_5, R.string.rds_pty_6,
    R.string.rds_pty_7, R.string.rds_pty_8, R.string.rds_pty_9, R.string.rds_pty_10, R.string.rds_pty_11, R.string.rds_pty_12,
    R.string.rds_pty_13, R.string.rds_pty_14, R.string.rds_pty_15, R.string.rds_pty_16, R.string.rds_pty_17, R.string.rds_pty_18,
    R.string.rds_pty_19, R.string.rds_pty_20, R.string.rds_pty_21, R.string.rds_pty_22, R.string.rds_pty_23, R.string.rds_pty_24,
    R.string.rds_pty_25, R.string.rds_pty_26, R.string.rds_pty_27, R.string.rds_pty_28, R.string.rds_pty_29, R.string.rds_pty_30,
    R.string.rds_pty_31,
)

/** The programme type's name; null for none. */
@Composable
private fun rdsPtyName(pty: Int, rbds: Boolean): String? = when {
    pty !in 1..31 -> null
    rbds -> RBDS_PTY[pty].ifEmpty { null }
    else -> S(RDS_PTY[pty])
}

/** One step down or up the dial; [label] is what a screen reader says. */
@Composable
internal fun DialButton(icon: String, label: String, onClick: () -> Unit) {
    Box(
        Modifier.size(48.dp).clip(CircleShape).background(cs.surfaceContainerHigh)
            .clickable(role = androidx.compose.ui.semantics.Role.Button, onClick = onClick).semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) {
        Symbol(icon, size = 24.dp, tint = cs.onSurface, description = null)
    }
}

/** Push to talk: hold the button to transmit the microphone on the tuned frequency, in the tuned mode. */
@Composable
private fun TalkCard(c: ListenController, device: com.allnetworktools.data.sdr.SdrDevice, gate: LicenceGate) {
    val vmPerms = com.allnetworktools.ui.LocalActions.current
    val e = com.allnetworktools.data.sdr.Emission.around(c.frequencyHz, 3_000, 3_000, com.allnetworktools.data.sdr.TxUse.Amateur)
    val why = if (c.txMode == null) S(when (c.mode) { ListenMode.Dv -> R.string.tx_not_in_dv; ListenMode.Cw -> R.string.tx_not_in_cw; else -> R.string.tx_not_in_wfm }) else com.allnetworktools.data.sdr.TxPolicy.refuse(e, ignoreLicence = true)
    val red = cs.error
    SectionCard {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(S(R.string.tx_talk_title), style = rf(13, 18, 600), color = cs.onSurfaceVariant)
            val on = c.tx.transmitting
            Box(
                Modifier.fillMaxWidth().height(64.dp).clip(RoundedCornerShape(32.dp))
                    .background(if (why != null) cs.surfaceContainerHigh else if (on) red else AntTheme.accent.container)
                    .pointerInput(why) {
                        if (why != null) return@pointerInput
                        detectTapGestures(onPress = {
                            if (!androidx.core.content.ContextCompat.checkSelfPermission(com.allnetworktools.util.Res.context!!, android.Manifest.permission.RECORD_AUDIO).let { it == android.content.pm.PackageManager.PERMISSION_GRANTED }) {
                                vmPerms.request(com.allnetworktools.data.PermGroup.Microphone)
                                return@detectTapGestures
                            }
                            // No call sign or licence yet: the press opens the dialog instead of transmitting.
                            if (!com.allnetworktools.data.sdr.TxSettings.amateurReady) { gate.run { }; return@detectTapGestures }
                            c.pushToTalk(device)
                            // Whatever ends the press (the finger lifted, the page left, the screen redrawn, the app
                            // in the background), the transmission ends with it.
                            try { tryAwaitRelease() } finally { c.releaseTalk() }
                        })
                    },
                contentAlignment = Alignment.Center,
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Symbol(Sym.Mic, size = 24.dp, tint = if (on) cs.onError else if (why != null) cs.onSurfaceVariant else AntTheme.accent.onContainer)
                    Text(
                        S(if (on) R.string.tx_talk_release else R.string.tx_talk_hold),
                        style = rf(16, 22, 600), color = if (on) cs.onError else if (why != null) cs.onSurfaceVariant else AntTheme.accent.onContainer,
                    )
                }
            }
            if (why != null) Text(why, style = rf(12, 16), color = cs.onSurfaceVariant)
            TxStatus(c.tx)
        }
    }
}

/** On the transmit page: the tuned frequency, the dial and its step, and the modes that transmit. */
@Composable
private fun FrequencyCard(c: ListenController) {
    SectionCard {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(S(R.string.frequency), style = rf(13, 18, 600), color = cs.onSurfaceVariant)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                DialButton(Sym.Remove, S(R.string.spectrum_move_left)) { c.step(-1) }
                Box(Modifier.weight(1f)) {
                    HostInputField(c.frequencyText, { c.frequencyText = it }, S(R.string.frequency_mhz), Sym.Antenna, keyboardType = KeyboardType.Decimal, onDone = c::typedFrequency)
                }
                DialButton(Sym.Add, S(R.string.spectrum_move_right)) { c.step(1) }
            }
            StepChips(c)
            ModeChips(c, transmit = true)
        }
    }
}

/** The step of the dial. */
@Composable
private fun StepChips(c: ListenController) {
    Text(S(R.string.listen_step), style = rf(13, 18, 600), color = cs.onSurfaceVariant)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        AntFilterChip(S(R.string.listen_step_auto, stepLabel(c.autoStepHz)), c.stepChoice == null, { c.stepChoice = null })
        ListenController.Steps.forEach { st -> AntFilterChip(stepLabel(st), c.stepChoice == st, { c.stepChoice = st }) }
    }
}

/** The mode; to [transmit], only those that can. */
@Composable
private fun ModeChips(c: ListenController, transmit: Boolean) {
    Text(S(R.string.listen_mode), style = rf(13, 18, 600), color = cs.onSurfaceVariant)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        ListenMode.entries.filter { !transmit || (it != ListenMode.Wfm && it != ListenMode.Dv && it != ListenMode.Cw) }.forEach { m -> AntFilterChip(m.label, c.mode == m, { c.chooseMode(m) }) }
    }
}

/** The transmit page: the frequency and mode to talk on, push to talk, and the transmit power. In a wide window push to talk stays on the left, what is set goes to the right. */
@Composable
private fun ListenTxPage(c: ListenController, device: com.allnetworktools.data.sdr.SdrDevice?) {
    val gate = rememberLicenceGate()
    val e = com.allnetworktools.data.sdr.Emission.around(c.frequencyHz, 3_000, 3_000, com.allnetworktools.data.sdr.TxUse.Amateur)
    val why = if (c.txMode == null) S(when (c.mode) { ListenMode.Dv -> R.string.tx_not_in_dv; ListenMode.Cw -> R.string.tx_not_in_cw; else -> R.string.tx_not_in_wfm }) else com.allnetworktools.data.sdr.TxPolicy.refuse(e, ignoreLicence = true)
    val wide = wideScreen
    PagePanes(left = {
        RxTxRow(LISTEN_KEY)
        TxHero("%.4f MHz".format(Locale.getDefault(), c.frequencyHz / 1e6), c.mode.label + " · " + S(R.string.tx_talk_title), c.tx, device, why)
        SoundMutedRow(c.sound)
        if (wide && canTransmitWith(device)) TalkCard(c, device!!, gate)
    }, right = {
        FrequencyCard(c)
        if (canTransmitWith(device)) {
            if (!wide) TalkCard(c, device!!, gate)
            TxSettingsCard(gate = gate)
        }
        SectionCard {
            Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Symbol(Sym.Info, size = 22.dp, tint = AntTheme.accent.accent)
                Text(S(R.string.listen_tx_note), style = rf(13, 18), color = cs.onSurfaceVariant)
            }
        }
    })
}
