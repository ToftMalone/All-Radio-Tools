package com.allnetworktools.ui.pages.sdr

import android.graphics.Bitmap
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.allnetworktools.data.sdr.HackRf
import com.allnetworktools.data.sdr.OffCentre
import com.allnetworktools.data.sdr.DrawingPace
import com.allnetworktools.data.sdr.RadioSound
import com.allnetworktools.data.sdr.RowSpectrum
import com.allnetworktools.data.sdr.SdrDevice
import com.allnetworktools.data.sdr.SdrRadio
import com.allnetworktools.data.sdr.SdrRepository
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import com.allnetworktools.R
import com.allnetworktools.util.S

/** A one-tap starting point on the band plan. */
enum class SpectrumPreset(val label: String, val centerMhz: Double, val spanMhz: Int) {
    Fm(S(R.string.fm_radio), 98.0, 20),
    Air(S(R.string.aviation), 127.5, 20),
    Ham2m(S(R.string.n_2_m_amateur_radio), 145.0, 5),
    Meteor("Meteor-M 137 MHz", 137.5, 2),
    Aprs("APRS 144,800", 144.8, 2),
    Marine(S(R.string.marine_ais), 162.0, 2),
    Sondes(S(R.string.weather_sondes), 403.0, 5),
    Ism433("433 MHz", 433.92, 2),
    Ism868("868 MHz", 868.3, 2),
    Adsb("ADS-B 1090", 1090.0, 2),
    Wifi(S(R.string.wi_fi_2_4_ghz), 2442.0, 20),
}

/**
 * The rate the analyser's sound is demodulated at: the one the radio really runs at when its driver knows it (an
 * RTL-SDR's resampler is a little off the rate asked), else [asked] (issue #38).
 */
internal fun soundRate(radio: SdrRadio, asked: Int): Int =
    radio.actualRate.takeIf { it > 0 }?.let { Math.round(it).toInt() } ?: asked

/** The stereo frames of sound that [bytes] of I/Q (two bytes a sample) at [rate] samples per second would have made. */
internal fun silenceFrames(bytes: Long, rate: Int): Int =
    if (bytes <= 0 || rate <= 0) 0 else (bytes / 2 * com.allnetworktools.data.sdr.ListenReceiver.AUDIO_RATE / rate).toInt()

/**
 * One turn of the analyser's sound loop: waits for an item of [full] and hands it to [work]. What a decoder throws loses
 * that item, not the loop nor the app, and the item always goes [back] to its pool, or the pool would run dry.
 */
internal fun <T : Any> soundTurn(full: java.util.concurrent.BlockingQueue<T>, back: (T) -> Unit, work: (T) -> Unit) = dspStep {
    val item = full.poll(200, TimeUnit.MILLISECONDS) ?: return@dspStep
    try { work(item) } finally { back(item) }
}

/**
 * Live spectrum and waterfall from the HackRF. Only a few FFTs per USB transfer are computed: the display needs
 * an average, not every sample, which keeps wide spans cheap on a phone.
 */
class SpectrumController(private val repo: SdrRepository, private val scope: CoroutineScope, private val onAcquire: () -> Unit = {}) : SdrErrorHolder {
    var centerMhz by mutableStateOf("98.000")
    var spanMhz by mutableIntStateOf(10)
    val gain = SdrGain(listOf(0, 8, 16, 24, 32, 40), 24, listOf(10, 20, 30, 40), 20, amp = false, profile = com.allnetworktools.data.sdr.GainProfile.Wideband)
    var lnaGain by gain::lna
    var vgaGain by gain::vga
    var amp: Boolean
        get() = gain.ampOn
        set(v) { gain.amp = v }
    var peakHold by mutableStateOf(false)
    /**
     * Long averaging: every sample goes through overlapping FFTs and the spectra are averaged over a few seconds. The
     * noise flattens (its ripple shrinks as the square root of the number of FFTs), so a steady carrier a few dB under
     * the single-FFT noise rises out of it. Costs CPU, and short bursts fade into the average.
     */
    var deepAverage by mutableStateOf(false)
    @Volatile private var deepWanted = false
    @Volatile private var resetAverage = false

    fun toggleDeepAverage() {
        deepAverage = !deepAverage
        deepWanted = deepAverage
        resetAverage = true
    }
    /**
     * The vertical scale (GitHub issue 33): automatic by default (the spectrum from -110 to -10 dB, the waterfall from
     * just under the noise over 55 dB); by hand, [scaleBottomDb] and [scaleRangeDb] set both the spectrum's and the
     * waterfall's, so a weak signal can fill the view.
     */
    var manualScale by mutableStateOf(false)
    var scaleBottomDb by androidx.compose.runtime.mutableFloatStateOf(-100f)
    var scaleRangeDb by androidx.compose.runtime.mutableFloatStateOf(60f)
    @Volatile private var scaleWanted: Pair<Float, Float>? = null

    fun setScale(manual: Boolean, bottomDb: Float = scaleBottomDb, rangeDb: Float = scaleRangeDb) {
        manualScale = manual
        scaleBottomDb = bottomDb.coerceIn(SCALE_BOTTOM_MIN, SCALE_BOTTOM_MAX)
        scaleRangeDb = rangeDb.coerceIn(SCALE_RANGE_MIN, SCALE_RANGE_MAX)
        scaleWanted = if (manual) scaleBottomDb to scaleRangeDb else null
    }

    /** By hand, the bottom just under the noise now shown and the top a little over the strongest signal. */
    fun fitScaleToSignal() {
        val db = spectrum ?: return
        val sorted = db.sortedArray()
        val bottom = sorted[sorted.size / 2] - 6f
        val top = sorted.last() + 6f
        setScale(true, bottom, (top - bottom).coerceAtLeast(SCALE_RANGE_MIN))
    }

    /** The bottom and top of the spectrum's scale, dB. */
    val scaleDb: Pair<Float, Float> get() = if (manualScale) scaleBottomDb to scaleBottomDb + scaleRangeDb else -110f to -10f

    // ---- Sound in the analyser (GitHub issue 31): the marker's signal demodulated and played, as in Listen.

    /** The marker's signal is demodulated and played. */
    var demodOn by mutableStateOf(false)
        private set
    /** The sound's manners with the phone's other sounds, and whether it is muted. */
    val sound = RadioSound(speech = false)
    /** The sound opens again by itself (another width, the marker back in view), not because the user asked: still muted if it was. */
    @Volatile private var soundAgain = false
    /** The mode picked by hand; null for the band's usual one (the band plan, from the marker's frequency). */
    var demodPick by mutableStateOf<com.allnetworktools.data.sdr.ListenMode?>(null)
        private set
    var volume by androidx.compose.runtime.mutableFloatStateOf(0.8f)
        private set
    /** Below [ListenController.SQUELCH_MIN] the squelch is off. */
    var squelch by androidx.compose.runtime.mutableFloatStateOf(ListenController.SQUELCH_MIN)
        private set
    /** The level of the demodulated channel, dB of full scale. */
    var demodLevelDb by androidx.compose.runtime.mutableFloatStateOf(-120f)
        private set
    /** The Morse decoded while the sound is in CW (issue #42): shown in place of the peak under the spectrum. */
    var cwText by mutableStateOf("")
        private set

    /** The mode the sound is made in: the one picked, else the band's usual one at the marker. */
    val demodMode: com.allnetworktools.data.sdr.ListenMode
        get() = demodPick ?: com.allnetworktools.data.sdr.ListenMode.guess(markerHz ?: tunedHz)

    /** "USB 2,4" or "WFM 200": the mode and the channel width, in kHz. */
    fun demodLabel(): String {
        val m = demodMode
        val khz = m.bandwidthHz / 1000.0
        return m.label + " " + if (khz % 1.0 == 0.0) "%.0f".format(java.util.Locale.getDefault(), khz) else "%.1f".format(java.util.Locale.getDefault(), khz)
    }

    /** Sound on or off; on without a marker, the marker goes to [centerHz]. */
    fun setDemod(on: Boolean, centerHz: Long) {
        if (on && markerHz == null) markerHz = centerHz
        if (on && !demodOn) {
            soundAgain = false
            // Off and on faster than the sound's thread sees it: the sound still there is asked for all the same.
            sound.turnOn()
        }
        demodOn = on
        keepOffCentre()
    }

    /** A mode by hand (null: the band's own), which turns the sound on. */
    fun chooseDemodMode(m: com.allnetworktools.data.sdr.ListenMode?, centerHz: Long) {
        if (m != demodPick) cwText = ""
        demodPick = m
        setDemod(true, centerHz)
    }

    fun setVolumeLevel(v: Float) { volume = v.coerceIn(0f, 1f) }
    fun setSquelchLevel(v: Float) { squelch = v }

    /** The frequency marked by a tap on the spectrum, shown with its level; null for none. */
    var markerHz: Long?
        get() = markedHz
        set(v) { if (v != markedHz) { markedHz = v; settleSoon() } }
    private var markedHz by mutableStateOf<Long?>(null)
    /** How much of the span is shown, around its centre: 1 for all of it, up to [MAX_ZOOM]. */
    var zoom by mutableIntStateOf(1)
        private set
    /** The move buttons step a twentieth of the view (fine) instead of half of it (coarse); a long press switches. */
    var fineMove by androidx.compose.runtime.mutableStateOf(false)
    /** The marker's arrows step a tenth of [markerStepHz] (fine) instead of all of it (coarse); a long press switches (issue #29). */
    var fineMarker by androidx.compose.runtime.mutableStateOf(false)
    @Volatile private var wantZoom = 1

    fun chooseZoom(z: Int) {
        val v = z.coerceIn(1, MAX_ZOOM)
        if (v == zoom) return
        zoom = v
        wantZoom = v
        hold = null
        resetAverage = true
        dropMarkerOutside(if (running) tunedHz else parsedCenterHz() ?: 0L)
    }

    /** The marker is a frequency: it stays while it is in the view around [centerHz], and goes when the view moves away from it. */
    private fun dropMarkerOutside(centerHz: Long) {
        val m = markerHz ?: return
        val half = spanMhz * 1e6 / zoom / 2
        if (m < centerHz - half || m > centerHz + half) markerHz = null
    }

    /** Moves the marker by [steps] of [markerStepHz], on the grid of that step, kept inside the view around [centerHz]. */
    fun nudgeMarker(steps: Int, centerHz: Long) {
        val m = markerHz ?: return
        val step = if (fineMarker) fineMarkerStepHz() else markerStepHz()
        val half = spanMhz * 1e6 / zoom / 2
        val moved = (Math.round(m.toDouble() / step) + steps) * step
        markerHz = moved.coerceIn((centerHz - half).toLong(), (centerHz + half).toLong())
    }

    /** A tenth of the coarse step (1 kHz for 10 kHz, 250 Hz for 2.5 kHz), never under 1 Hz. */
    fun fineMarkerStepHz(): Long = maxOf(1L, markerStepHz() / 10)

    /** About 1 % of the view, rounded to 1, 2.5 or 5 times a power of ten (10 kHz for 1 MHz, 100 kHz for 10 MHz). */
    fun markerStepHz(): Long {
        val raw = spanMhz * 1e6 / zoom / 100
        val p = Math.pow(10.0, Math.floor(Math.log10(raw)))
        val m = raw / p
        val nice = when { m < 1.75 -> 1.0; m < 3.5 -> 2.5; m < 7.5 -> 5.0; else -> 10.0 }
        return maxOf(1L, Math.round(nice * p))
    }

    var running by mutableStateOf(false)
        private set
    var starting by mutableStateOf(false)
        private set
    var error by mutableStateOf<String?>(null)
        private set
    /** The middle of the band shown. The radio itself is tuned beside it when the sound needs it ([OffCentre]). */
    var tunedHz by mutableLongStateOf(0L)
        private set
    /** The point of [spectrum] the radio itself is tuned to, where its own DC residue shows; it may be out of the view. */
    var dcPoint by mutableIntStateOf(FFT / 2)
        private set
    /** The radio is tuned to the side for the sound: unzoomed, a strip at one edge shows nothing. */
    var aside by mutableStateOf(false)
        private set
    var spectrum by mutableStateOf<FloatArray?>(null)
        private set
    var hold by mutableStateOf<FloatArray?>(null)
        private set
    var frames by mutableIntStateOf(0)
        private set

    val waterfall: Bitmap = Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.ARGB_8888).apply { eraseColor(COLD) }
    private val pixels = IntArray(WIDTH * HEIGHT) { COLD }

    override fun forgetError() { error = null }

    /** What is shown in the middle, and where the radio is tuned for it; the samples follow it. */
    private class Tuned(val viewHz: Long, val radioHz: Long) { val asideHz get() = viewHz - radioHz }
    @Volatile private var tuned = Tuned(0L, 0L)
    /** The last move asked for, which may still be on its way to the radio. */
    private var asked = tuned
    private val tuning = Mutex()
    private var settling: kotlinx.coroutines.Job? = null
    private var device: SdrDevice? = null

    private var radio: SdrRadio? = null
    private var dsp: Thread? = null
    @Volatile private var dspRunning = false

    fun parsedCenterHz(): Long? = centerMhz.trim().replace(',', '.').toDoubleOrNull()?.takeIf { it in 1.0..6000.0 }?.let { (it * 1e6).toLong() }

    fun start(device: SdrDevice) {
        if (running || starting) return
        // A width the radio cannot show (20 MHz on an RTL-SDR) falls back to the widest one it can.
        spanMhz = fitSpan(spanMhz, device.spectrumSpans)
        val hz = parsedCenterHz() ?: run { error = S(R.string.invalid_frequency_1_to_6000_mhz); return }
        dropMarkerOutside(hz)
        onAcquire()
        error = null
        starting = true
        soundAgain = false
        this.device = device
        val gen = ++startGen
        scope.launch {
            try {
                if (!repo.hasPermission(device) && !repo.requestPermission(device)) { error = S(R.string.usb_access_to_the_hackrf_refused); return@launch }
                // Stopped while Android asked for USB access: the radio is not even opened.
                if (gen != startGen) return@launch
                // a restart: the radio this tool just let go must be closed before it is opened again
                closing?.join()
                val r = withContext(Dispatchers.IO) { repo.open(device) } ?: run { error = sdrOpenError(); return@launch }
                val rate = spanMhz * 1_000_000
                val lna = lnaGain
                val vga = vgaGain
                val withAmp = amp
                val at = Tuned(hz, radioFor(hz, hz))
                val ok = withContext(Dispatchers.IO) {
                    r.setSampleRate(rate, HackRf.filterFor(rate)) && r.setFrequency(at.radioHz) && r.setLnaGain(lna) && r.setVgaGain(vga) && r.setAmp(withAmp)
                }
                if (!ok) {
                    val why = com.allnetworktools.data.sdr.sdrFailureText(r.lastFailure)
                    withContext(Dispatchers.IO) { r.close() }
                    if (gen == startGen) error = why
                    return@launch
                }
                // Stopped (or another tool took over) while the radio was opening: this start is void.
                if (gen != startGen) { withContext(Dispatchers.IO) { r.close() }; return@launch }
                radio = r
                tuned = at
                asked = at
                tunedHz = hz
                aside = at.asideHz != 0L
                hold = null
                startPipeline(r)
                // Null when the radio refused to start: the error has already stopped the tool.
                running = radio != null
                // The marker or the sound may have changed while the radio was opening.
                keepOffCentre()
            } finally {
                starting = false
            }
        }
    }

    /** Changes the centre frequency without restarting the stream. */
    fun retune(hz: Long) {
        dropMarkerOutside(hz)
        val r = radio ?: run { centerMhz = "%.3f".format(java.util.Locale.US, hz / 1e6); return }
        centerMhz = "%.3f".format(java.util.Locale.US, hz / 1e6)
        hold = null
        resetAverage = true
        moveTo(r, Tuned(hz, radioFor(hz, hz)))
    }

    /** Where to tune the radio to show [viewHz], [nowHz] being where it is: on it, or beside it when the sound would be on its DC residue. */
    private fun radioFor(viewHz: Long, nowHz: Long): Long {
        val m = markerHz
        if (!demodOn || m == null) return viewHz
        val range = device?.let { com.allnetworktools.data.sdr.SdrSettings.tunable(it.kind, it.usb?.productName) }
        return OffCentre.place(viewHz, m, demodMode, spanMhz * 1_000_000, nowHz, range)
    }

    /** Moves the radio beside the view, or back on it, when the sound now asks for it; the view stays. */
    private fun keepOffCentre() {
        val r = radio ?: return
        val hz = radioFor(asked.viewHz, asked.radioHz)
        if (hz != asked.radioHz) moveTo(r, Tuned(asked.viewHz, hz))
    }

    /** [keepOffCentre] once the marker has stopped moving: a drag does not retune the radio at every step. */
    private fun settleSoon() {
        settling?.cancel()
        if (radio == null) return
        settling = scope.launch { delay(SETTLE_MS); keepOffCentre() }
    }

    private fun moveTo(r: SdrRadio, to: Tuned) {
        asked = to
        scope.launch {
            tuning.withLock {
                // Another move was asked for meanwhile, or the radio was let go: nothing to do.
                if (asked !== to || radio !== r) return@withLock
                val at = withContext(Dispatchers.IO) {
                    if (r.setFrequency(to.radioHz)) to
                    else if (to.asideHz != 0L && r.setFrequency(to.viewHz)) Tuned(to.viewHz, to.viewHz)
                    else null
                }
                if (radio !== r) return@withLock
                if (asked === to) asked = at ?: tuned
                if (at != null) {
                    tuned = at
                    tunedHz = at.viewHz
                    aside = at.asideHz != 0L
                } else {
                    error = S(R.string.frequency_refused_by_the_hackrf)
                }
            }
        }
    }

    fun applyGains() {
        val r = radio ?: return
        val lna = lnaGain
        val vga = vgaGain
        val withAmp = amp
        scope.launch(Dispatchers.IO) { r.setLnaGain(lna); r.setVgaGain(vga); r.setAmp(withAmp) }
    }

    /** What the magnifier hears at the marker while its window is open. */
    val probe = SignalProbe()

    /** Listens at the marker until cancelled; [measure] gives what the spectrum shows there. Nothing without a running radio. */
    suspend fun probeSignal(marker: Long, measure: () -> com.allnetworktools.data.sdr.SignalId.Measure) {
        val r = radio ?: return
        probe.listen(soundRate(r, spanMhz * 1_000_000), marker, measure)
    }

    private fun startPipeline(r: SdrRadio) {
        val free = ArrayBlockingQueue<ByteArray>(POOL)
        val full = ArrayBlockingQueue<Pair<ByteArray, Int>>(POOL)
        repeat(POOL) { free.add(ByteArray(131072)) }
        var analyzer = RowSpectrum(FFT)
        val pace = DrawingPace(4)
        var avg: FloatArray? = null
        val rate = spanMhz * 1_000_000
        var seen = tuned
        var skipUntil = 0L
        // The samples still on their way when the radio moves, at most 0.3 s.
        val drainNs = (r.pipelineBytes / 2 * 1_000_000_000.0 / rate).toLong().coerceAtMost(300_000_000L)
        resetAverage = true
        dspRunning = true
        dsp = Thread({
            var last = System.nanoTime()
            while (dspRunning) dspStep {
                val (buf, len) = full.poll(200, TimeUnit.MILLISECONDS) ?: continue
                val at = tuned
                val deep = deepWanted
                try {
                    // Nothing but drawing here: out of sight, the transfers are only handed back (B: battery).
                    if (!com.allnetworktools.data.sdr.ScreenShown.shows(com.allnetworktools.model.Tool.Spectrum)) return@dspStep
                    // Zoomed in, a longer FFT keeps FFT points across the narrower view.
                    val z = wantZoom
                    if (analyzer.points != FFT * z) analyzer = RowSpectrum(FFT * z)
                    if (at.asideHz != seen.asideHz) {
                        // The radio moved under a view that stays: the samples from before would show beside their frequency.
                        analyzer.frame()
                        resetAverage = true
                        skipUntil = System.nanoTime() + drainNs
                    }
                    seen = at
                    if (skipUntil != 0L) { if (System.nanoTime() < skipUntil) return@dspStep; skipUntil = 0L }
                    // All of the signal at 2 MS/s, a part of it above; deep: FFTs half-overlapping across the whole transfer.
                    val count = if (deep) analyzer.countAll(len / 2) else analyzer.count(len / 2, FOLLOWED_RATE / rate)
                    val t0 = System.nanoTime()
                    analyzer.accumulate(buf, len, maxOf(1, count shr pace.cut), bursts = !deep)
                    pace.spent(System.nanoTime() - t0, len / 2, rate)
                } finally {
                    free.offer(buf)
                }
                val now = System.nanoTime()
                if (now - last >= FRAME_NS) {
                    last = now
                    analyzer.frame()?.let { raw ->
                        val f = OffCentre.cut(raw, FFT, at.asideHz, rate)
                        val dc = FFT / 2 - OffCentre.shiftOf(at.asideHz, raw.size, rate)
                        if (!deep) { avg = null; publish(f, dc); return@let }
                        val a = avg
                        if (a == null || a.size != f.size || resetAverage) {
                            resetAverage = false
                            avg = FloatArray(f.size) { i -> dbToPower(f[i]) }
                            publish(f, dc)
                        } else {
                            // Averaged in power, not in dB, so that the level of a carrier stays right.
                            for (i in a.indices) a[i] += (dbToPower(f[i]) - a[i]) * DEEP_ALPHA
                            publish(FloatArray(a.size) { i -> (10 * kotlin.math.log10(a[i].toDouble().coerceAtLeast(1e-14))).toFloat() }, dc)
                        }
                    }
                }
            }
        }, "sdr-spectrum").apply { start() }
        gain.attach { applyGains() }
        val sound = startSound(soundRate(r, spanMhz * 1_000_000))
        r.startRx(
            onSamples = { data, len ->
                gain.feed(data, len)
                sound(data, len)
                probe.feed(data, len, tuned.radioHz)
                // Spare buffers only: when the phone is busy, skipping transfers just thins the average.
                free.poll()?.let { b -> System.arraycopy(data, 0, b, 0, len); full.offer(b to len) }
            },
            onError = { msg -> scope.launch { error = msg; stop() } },
        )
    }

    /** The sound's thread runs while this is set: one flag a start, so that a restart never keeps the thread before going. */
    private var soundRunning = java.util.concurrent.atomic.AtomicBoolean()

    /**
     * The sound's own thread: every transfer (not only the spare ones the picture takes) goes through Listen's receiver
     * at the radio's real rate, the channel as far from the middle as [markerHz] is from where the radio is tuned; the
     * speaker is opened while the sound is on. Returns what the USB thread calls with each transfer.
     *
     * When the phone falls behind and a transfer has no free buffer, it is dropped, counted for the advice
     * ([com.allnetworktools.data.sdr.SdrHealth]), and the next transfer queued carries how much was lost: the sound
     * thread plays that much silence in its place. The speaker then keeps time, a short gap instead of the sound sped up
     * and running dry over and over (issue #38).
     */
    private fun startSound(rate: Int): (ByteArray, Int) -> Unit {
        val free = ArrayBlockingQueue<ByteArray>(POOL)
        val full = ArrayBlockingQueue<SoundChunk>(POOL)
        repeat(POOL) { free.add(ByteArray(131072)) }
        val on = java.util.concurrent.atomic.AtomicBoolean(true)
        soundRunning = on
        Thread({
            var receiver: com.allnetworktools.data.sdr.ListenReceiver? = null
            var track: android.media.AudioTrack? = null
            var voice: RadioSound.Voice? = null
            // Frames written since the speaker opened: it starts playing only with some sound ahead of it, so the
            // first second does not stutter on an empty buffer.
            var primed = 0
            val scaled = FloatArray(8192)
            val silence = FloatArray(8192)
            fun play(b: FloatArray, n: Int) {
                val t = track ?: return
                t.write(b, 0, 2 * n, android.media.AudioTrack.WRITE_NON_BLOCKING)
                if (primed < PRIME_FRAMES) { primed += n; if (primed >= PRIME_FRAMES) runCatching { t.play() } }
            }
            fun newReceiver() = com.allnetworktools.data.sdr.ListenReceiver(rate) { _, _ -> }.also { rx ->
                rx.stereoOut = { b, n ->
                    val v = volume * volume
                    for (i in 0 until 2 * n) scaled[i] = b[i] * v
                    play(scaled, n)
                }
                rx.fm.deemphasisUs = if (java.util.Locale.getDefault().country in com.allnetworktools.data.sdr.FmMpx.DEEMPHASIS_75) 75.0 else 50.0
            }
            fun hush() {
                voice?.close()
                voice = null
                track?.let { t -> runCatching { t.stop() }; runCatching { t.release() } }
                track = null
            }
            var lastLevel = 0L
            while (on.get()) {
                // Checked at every turn: once the sound is off nothing comes any more, and the focus must not stay held.
                if (track != null && (!demodOn || markerHz == null)) hush()
                soundTurn(full, { free.offer(it.buf) }) { item ->
                    val m = markerHz
                    val at = tuned.radioHz
                    if (demodOn && m != null && kotlin.math.abs(m - at) < rate / 2) {
                        if (track == null) {
                            val t = openTrack()
                            track = t
                            primed = 0
                            voice = sound.open(carryOn = soundAgain).also { v -> v.attach { t.setVolume(it) } }
                            soundAgain = true
                        }
                        var gap = silenceFrames(item.lostBefore, rate)
                        while (gap > 0) { val n = minOf(gap, silence.size / 2); play(silence, n); gap -= n }
                        val rx = receiver ?: newReceiver().also { receiver = it }
                        rx.mode = demodMode
                        rx.offsetHz = (m - at).toDouble()
                        rx.stationHz = m
                        val sq = squelch
                        rx.squelchDb = if (sq <= ListenController.SQUELCH_MIN) null else sq.toDouble()
                        // After a fault, a new receiver: the one that failed may be left half way through a block.
                        try { rx.feed(item.buf, item.len) } catch (e: Throwable) { receiver = null; throw e }
                        val now = System.currentTimeMillis()
                        if (now - lastLevel >= 200) {
                            lastLevel = now
                            val l = rx.levelDb.toFloat()
                            val t = rx.cwText
                            scope.launch { demodLevelDb = l; cwText = t }
                        }
                    } else if (track != null) hush()
                }
            }
            hush()
        }, "sdr-spectrum-sound").apply { start() }
        // Only the USB thread touches it: the bytes dropped since the last transfer queued.
        var lost = 0L
        return { data, len ->
            if (!demodOn) lost = 0L
            else {
                val b = free.poll()
                if (b == null) { lost += len; com.allnetworktools.data.sdr.SdrHealth.dropped(len) }
                else { System.arraycopy(data, 0, b, 0, len); full.offer(SoundChunk(b, len, lost)); lost = 0L }
            }
        }
    }

    /** A transfer for the sound, with the bytes dropped just before it (played as silence). */
    private class SoundChunk(val buf: ByteArray, val len: Int, val lostBefore: Long)

    private fun openTrack(): android.media.AudioTrack = android.media.AudioTrack.Builder()
        .setAudioAttributes(android.media.AudioAttributes.Builder().setUsage(android.media.AudioAttributes.USAGE_MEDIA).setContentType(android.media.AudioAttributes.CONTENT_TYPE_MUSIC).build())
        .setAudioFormat(android.media.AudioFormat.Builder().setEncoding(android.media.AudioFormat.ENCODING_PCM_FLOAT).setSampleRate(com.allnetworktools.data.sdr.ListenReceiver.AUDIO_RATE).setChannelMask(android.media.AudioFormat.CHANNEL_OUT_STEREO).build())
        .setTransferMode(android.media.AudioTrack.MODE_STREAM).setBufferSizeInBytes(com.allnetworktools.data.sdr.ListenReceiver.AUDIO_RATE * 8 / 2).build()

    /** Runs on the DSP thread: waterfall row first, then the new frame for Compose. */
    private fun publish(db: FloatArray, dc: Int = db.size / 2) {
        val manual = scaleWanted
        val floor: Float
        val top: Float
        if (manual != null) { floor = manual.first; top = manual.first + manual.second }
        else { val sorted = db.sortedArray(); floor = sorted[sorted.size / 2] - 4f; top = floor + 55f }
        System.arraycopy(pixels, 0, pixels, WIDTH, WIDTH * (HEIGHT - 1))
        val per = db.size / WIDTH
        for (x in 0 until WIDTH) {
            var m = -200f
            for (k in 0 until per) m = maxOf(m, db[x * per + k])
            pixels[x] = color(((m - floor) / (top - floor)).coerceIn(0f, 1f))
        }
        val snapshot = pixels.copyOf()
        scope.launch {
            waterfall.setPixels(snapshot, 0, WIDTH, 0, 0, WIDTH, HEIGHT)
            spectrum = db
            dcPoint = dc
            hold = if (peakHold) hold?.let { h -> FloatArray(db.size) { maxOf(h[it], db[it]) } } ?: db else null
            frames++
        }
    }

    /** Counts starts and stops: a start still opening the radio when [stop] comes is dropped. */

    private var startGen = 0


    fun stop() {

        startGen++
        dspRunning = false
        soundRunning.set(false)
        settling?.cancel()
        val r = radio
        radio = null
        running = false
        if (r != null) closing = scope.launch(Dispatchers.IO) { r.close() }
    }

    /** The close of the radio stopped last, which a new start waits for. */
    private var closing: kotlinx.coroutines.Job? = null

    /**
     * Applies a setting that needs the radio opened again (rate, band, channel): when it was receiving, it stops and
     * starts again by itself with the new setting (GitHub issue 32), instead of staying stopped.
     */
    fun restartWith(device: com.allnetworktools.data.sdr.SdrDevice?, change: () -> Unit) {
        if (starting) return
        val was = running
        if (was) stop()
        change()
        if (was && device != null) { start(device); soundAgain = true }
    }

    internal fun setForTest(db: FloatArray, centerHz: Long) {
        repeat(HEIGHT) { publish(FloatArray(db.size) { i -> db[i] + ((it * 7 + i) % 5) - 2f }) }
        spectrum = db
        tunedHz = centerHz
        tuned = Tuned(centerHz, centerHz)
        asked = tuned
        running = true
    }

    /** For screenshots: Morse as if decoded by the sound in CW. */
    internal fun setCwForTest(text: String) { cwText = text }

    companion object {
        const val FFT = 1024
        const val MAX_ZOOM = 16
        const val SCALE_BOTTOM_MIN = -150f
        const val SCALE_BOTTOM_MAX = -20f
        const val SCALE_RANGE_MIN = 10f
        const val SCALE_RANGE_MAX = 120f
        val Zooms = listOf(1, 2, 4, 8, 16)
        const val WIDTH = 512
        const val HEIGHT = 160
        private const val POOL = 16
        /** The marker still for this long: the radio is moved if its sound needs it. */
        private const val SETTLE_MS = 300L
        /** The sound ahead of the speaker before it starts playing: 100 ms. */
        private const val PRIME_FRAMES = com.allnetworktools.data.sdr.ListenReceiver.AUDIO_RATE / 10
        private const val FRAME_NS = 66_000_000L
        /** The samples a second the spectrum goes through: all of them up to there, as many of a wider span. */
        private const val FOLLOWED_RATE = 2_500_000.0
        /** Each new frame's weight in long averaging: about 30 frames, two seconds, carry the average. */
        private const val DEEP_ALPHA = 1f / 30f
        private fun dbToPower(db: Float) = Math.pow(10.0, db / 10.0).toFloat()
        private const val COLD = 0xFF0B1026.toInt()

        /** Dark blue → blue → cyan → yellow → red. */
        fun color(t: Float): Int {
            val stops = floatArrayOf(0f, 0.25f, 0.5f, 0.75f, 1f)
            val rgb = arrayOf(intArrayOf(11, 16, 38), intArrayOf(30, 60, 170), intArrayOf(0, 190, 220), intArrayOf(250, 220, 40), intArrayOf(230, 40, 30))
            var i = 0
            while (i < 3 && t > stops[i + 1]) i++
            val u = ((t - stops[i]) / (stops[i + 1] - stops[i])).coerceIn(0f, 1f)
            val r = (rgb[i][0] + (rgb[i + 1][0] - rgb[i][0]) * u).toInt()
            val g = (rgb[i][1] + (rgb[i + 1][1] - rgb[i][1]) * u).toInt()
            val b = (rgb[i][2] + (rgb[i + 1][2] - rgb[i][2]) * u).toInt()
            return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
    }
}
