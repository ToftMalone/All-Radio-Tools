package com.allnetworktools.ui.pages.sdr

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.core.graphics.createBitmap
import com.allnetworktools.R
import com.allnetworktools.data.sdr.AnalogDrone
import com.allnetworktools.data.sdr.AnalogDroneTracker
import com.allnetworktools.data.sdr.AnalogVideoDecoder
import com.allnetworktools.data.sdr.DjiDetection
import com.allnetworktools.data.sdr.DjiDrone
import com.allnetworktools.data.sdr.DjiFlightTracker
import com.allnetworktools.data.sdr.DjiLink
import com.allnetworktools.data.sdr.DjiLinkScan
import com.allnetworktools.data.sdr.DjiLinkTracker
import com.allnetworktools.data.sdr.DjiListener
import com.allnetworktools.data.sdr.DjiRc
import com.allnetworktools.data.sdr.DjiRcTracker
import com.allnetworktools.data.sdr.DjiTracker
import com.allnetworktools.data.sdr.DroneBands
import com.allnetworktools.data.sdr.DroneIdDetector
import com.allnetworktools.data.sdr.DroneWindow
import com.allnetworktools.data.sdr.FpvChannel
import com.allnetworktools.data.sdr.FpvChannels
import com.allnetworktools.data.sdr.FpvResult
import com.allnetworktools.data.sdr.GainProfile
import com.allnetworktools.data.sdr.HackRf
import com.allnetworktools.data.sdr.Held
import com.allnetworktools.data.sdr.LinkLook
import com.allnetworktools.data.sdr.RcBands
import com.allnetworktools.data.sdr.RcBurstDetector
import com.allnetworktools.data.sdr.RcLink
import com.allnetworktools.data.sdr.RcLinkTracker
import com.allnetworktools.data.sdr.SdrDevice
import com.allnetworktools.data.sdr.SdrHealth
import com.allnetworktools.data.sdr.SdrRadio
import com.allnetworktools.data.sdr.SdrRepository
import com.allnetworktools.data.sdr.djiDrones
import com.allnetworktools.data.sdr.droneBand
import com.allnetworktools.data.sdr.iqPowerDb
import com.allnetworktools.data.sdr.sdrFailureText
import com.allnetworktools.util.S
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** What the drones tool looks for and shows. */
enum class DroneFilter(val bands: List<Int>) {
    All(listOf(0, 24, 51, 58, 868, 915)), Dji(listOf(0, 24, 51, 58)), Fpv(listOf(0, 24, 58, 868, 915))
}

/**
 * Drones and their remote controls, with the radio only, in one sweep that goes round what [filter] and [band] ask for:
 * DJI's DroneID, read when it is not encrypted; DJI's video link, and its remote control's own; the remote controls of
 * other makes; the analogue video of FPV drones, where a drone is a channel carrying real video sync. Only what is
 * recognised is shown, never raw signals. Receive only; nothing is recorded.
 */
class FpvController(private val repo: SdrRepository, private val scope: CoroutineScope, private val onAcquire: () -> Unit = {}) : SdrErrorHolder {
    var filter by mutableStateOf(DroneFilter.All)
        private set
    /** 24, 51, 58, 868, 915, or 0 for all that [filter] covers. */
    var band by mutableIntStateOf(0)
        private set
    val gain = SdrGain(listOf(0, 8, 16, 24, 32, 40), 24, listOf(10, 20, 30, 40), 24, amp = false, profile = GainProfile.Wideband)
    var lnaGain by gain::lna
    var vgaGain by gain::vga
    var amp: Boolean
        get() = gain.ampOn
        set(v) { gain.amp = v }
    var running by mutableStateOf(false)
        private set
    var starting by mutableStateOf(false)
        private set
    var error by mutableStateOf<String?>(null)
        private set
    /** Rounds of everything there is to listen to. */
    var sweeps by mutableIntStateOf(0)
        private set
    /** Frequency listened to, in MHz. */
    var windowMhz by mutableStateOf<Double?>(null)
        private set

    // Drones.
    var dji by mutableStateOf<List<DjiDrone>>(emptyList())
        private set
    /** DroneID bursts heard, still too few to say that it is a drone. */
    var confirming by mutableStateOf(false)
        private set
    var drones by mutableStateOf<List<AnalogDrone>>(emptyList())
        private set
    var watching by mutableStateOf<FpvChannel?>(null)
        private set
    var frame by mutableStateOf<ImageBitmap?>(null)
        private set
    var frameTick by mutableIntStateOf(0)
        private set

    // Remote controls.
    var djiControls by mutableStateOf<List<DjiRc>>(emptyList())
        private set
    var rcLinks by mutableStateOf<List<RcLink>>(emptyList())
        private set

    private val analog = AnalogDroneTracker()
    private val djiTracker = DjiTracker()
    private val flightTracker = DjiFlightTracker()
    /** One per band: a link of one band says nothing of another. */
    private val linkTrackers = DjiLinkScan.bands.associateWith { DjiLinkTracker() }
    private val controlTracker = DjiRcTracker()
    private val rcTracker = RcLinkTracker()

    private val heldLinks = Held<DjiLink>({ it.lastSeenMs }, { a, b -> a.last.spacingKHz == b.last.spacingKHz && droneBand(a.last.centreMhz) == droneBand(b.last.centreMhz) }) { a, b -> b.copy(firstSeenMs = minOf(a.firstSeenMs, b.firstSeenMs)) }
    private val heldId = Held<DjiDetection>({ it.lastSeenMs }, { _, _ -> true }) { a, b -> b.copy(firstSeenMs = minOf(a.firstSeenMs, b.firstSeenMs), encrypted = a.encrypted || b.encrypted) }
    private val heldControls = Held<DjiRc>({ it.lastSeenMs }, { a, b -> a.spacingKHz == b.spacingKHz }) { a, b -> b.copy(firstSeenMs = minOf(a.firstSeenMs, b.firstSeenMs)) }
    private val heldRc = Held<RcLink>({ it.lastSeenMs }, { a, b -> a.band == b.band && a.protocol == b.protocol && a.variant == b.variant }) { a, b -> b.copy(firstSeenMs = minOf(a.firstSeenMs, b.firstSeenMs)) }

    override fun forgetError() { error = null }

    private var radio: SdrRadio? = null
    /** The run under way; one that is no longer this one ends by itself. */
    @Volatile private var session: Session? = null
    private var thread: Thread? = null
    /** Changes with what there is to listen to: the part under way then ends at once. */
    @Volatile private var plan = 0
    /** Buffers are not wanted while a capture is being looked at: they are left aside rather than lost. */
    @Volatile private var deaf = false
    private val usbBytes = java.util.concurrent.atomic.AtomicLong()

    /** The HackRF is starting or listening. */
    val active: Boolean get() = running || starting

    fun start(device: SdrDevice) = begin(device, null)

    fun show(f: DroneFilter) {
        if (f == filter) return
        filter = f
        if (band !in f.bands) band = 0
        // The picture of an FPV drone would go on, and nothing of DJI's be looked for.
        if (f == DroneFilter.Dji) { watching = null; frame = null }
        plan++
    }

    fun listenTo(b: Int) {
        if (b == band) return
        band = b
        plan++
    }

    /** Shows the picture of [ch]; starts the radio if needed. */
    fun watch(device: SdrDevice, ch: FpvChannel) {
        if (running) { watching = ch; frame = null; plan++; return }
        begin(device, ch)
    }

    fun backToScan() {
        watching = null
        plan++
    }

    private fun begin(device: SdrDevice, ch: FpvChannel?) {
        if (running || starting) return
        onAcquire()
        error = null
        starting = true
        val gen = ++startGen
        scope.launch {
            try {
                if (!repo.hasPermission(device) && !repo.requestPermission(device)) { error = S(R.string.usb_access_to_the_hackrf_refused); return@launch }
                // Stopped while Android asked for USB access: the radio is not even opened.
                if (gen != startGen) return@launch
                // a restart: the radio this tool just let go must be closed before it is opened again
                closing?.join()
                // and its last buffers looked at: the trackers are for one thread at a time
                withContext(Dispatchers.IO) { thread?.join(5_000) }
                val r = withContext(Dispatchers.IO) { repo.open(device) } ?: run { error = sdrOpenError(); return@launch }
                val rate = if (ch != null) ANALOG_RATE else firstRate()
                val lna = lnaGain
                val vga = vgaGain
                val withAmp = amp
                val ok = withContext(Dispatchers.IO) {
                    r.setSampleRate(rate, HackRf.filterFor(rate)) && r.setLnaGain(lna) && r.setVgaGain(vga) && r.setAmp(withAmp)
                }
                if (!ok) {
                    val why = sdrFailureText(r.lastFailure)
                    withContext(Dispatchers.IO) { r.close() }
                    if (gen == startGen) error = why
                    return@launch
                }
                // Stopped (or another tool took over) while the radio was opening: this start is void.
                if (gen != startGen) { withContext(Dispatchers.IO) { r.close() }; return@launch }
                radio = r
                watching = ch
                frame = null
                startPipeline(r, rate)
                // Null when the radio refused to start: the error has already stopped the tool.
                running = radio != null
            } finally {
                starting = false
            }
        }
    }

    /** Buffers from USB with their length and where they start in the stream (samples): when processing falls behind, buffers are dropped and the gap shows. */
    private class Pipe(val free: ArrayBlockingQueue<ByteArray>, val full: ArrayBlockingQueue<Triple<ByteArray, Int, Long>>) {
        fun take(ms: Long): Triple<ByteArray, Int, Long>? = full.poll(ms, TimeUnit.MILLISECONDS)
        fun give(b: ByteArray) { free.offer(b) }

        /** Throws away what arrived while the radio was still retuning. */
        fun flush(ms: Long) {
            val end = System.currentTimeMillis() + ms
            while (System.currentTimeMillis() < end) take(10)?.let { give(it.first) }
        }
    }

    private fun startPipeline(r: SdrRadio, rate: Int) {
        val pipe = Pipe(ArrayBlockingQueue(POOL), ArrayBlockingQueue(POOL))
        repeat(POOL) { pipe.free.add(ByteArray(131072)) }
        usbBytes.set(0)
        deaf = false
        val run = Session(r, pipe, rate)
        session = run
        thread = Thread({
            try {
                run.run()
            } catch (e: Exception) {
                scope.launch { error = e.message ?: S(R.string.processing_error) }
            }
        }, "sdr-drones")
        gain.attach { applyGains() }
        // The stream first: from then on only the thread starts and stops it.
        run.stream()
        thread?.start()
    }

    /** What a sweep listens to first sets the rate the radio starts at. */
    private fun firstRate() = if (filter != DroneFilter.Fpv && band < 100) DIGITAL_RATE else if (band == 58) ANALOG_RATE else RcBands.RATE

    /** Takes the lists of the trackers, which only the processing thread touches, to the screen. */
    private fun publish() {
        val now = System.currentTimeMillis()
        val id = djiTracker.state(now)
        val ids = heldId.update(listOfNotNull(id?.takeIf { it.confirmed }), now)
        val drones = djiDrones(flightTracker.list(now), heldLinks.update(linkTrackers.values.mapNotNull { it.state(now) }, now), ids.firstOrNull())
        val controls = heldControls.update(controlTracker.state(now), now)
        // One that is no longer looked for, another band being chosen, does not stay for ever.
        val video = analog.list().filter { now - it.lastSeenMs <= Held.KEEP_MS }
        val rc = heldRc.update(rcTracker.links(now), now)
        scope.launch {
            dji = drones; confirming = id != null && ids.isEmpty() && drones.isEmpty()
            djiControls = controls; this@FpvController.drones = video; rcLinks = rc
        }
    }

    /** One run of the radio, on its own thread. */
    private inner class Session(private val r: SdrRadio, private val pipe: Pipe, private var rate: Int) {
        private var myPlan = plan

        /** The part under way still has a reason to go on. */
        private val on: Boolean get() = alive && plan == myPlan
        private val alive: Boolean get() = session === this

        fun stream() = r.startRx(
            onSamples = { data, len ->
                gain.feed(data, len)
                val at = usbBytes.getAndAdd(len.toLong()) / 2
                if (!deaf) pipe.free.poll()?.let { b -> System.arraycopy(data, 0, b, 0, len); pipe.full.offer(Triple(b, len, at)) } ?: SdrHealth.dropped(len)
            },
            onError = { msg -> scope.launch { if (radio === r) { error = msg; stop() } } },
        )

        fun run() {
            while (alive) dspStep {
                myPlan = plan
                val ch = watching
                if (ch != null) { watchVideo(ch); return@dspStep }
                val f = filter
                val b = band
                rcTracker.forgetMs = if (f == DroneFilter.All && b == 0) 100_000L else 45_000L
                if (f != DroneFilter.Fpv) {
                    if (b == 0 || b == 24 || b == 58) droneIds(b)
                    for (w in DjiLinkScan.bands) if (b == 0 || b == w) djiLinks(w)
                }
                if (f != DroneFilter.Dji) {
                    if (b != 51 && b != 58) controls(b)
                    if (b == 0 || b == 24 || b == 58) videos(b)
                }
                if (on) { publish(); scope.launch { sweeps++ } }
            }
        }

        /** Another rate, for another kind of signal: the stream stops for a moment. */
        private fun at(hz: Int): Boolean {
            if (!on) return false
            if (hz == rate) return true
            deaf = true
            r.stopStreaming()
            val ok = r.setSampleRate(hz, HackRf.filterFor(hz))
            // Stopped meanwhile: the radio is being closed.
            if (!alive) return false
            if (!ok) {
                val why = sdrFailureText(r.lastFailure)
                scope.launch { if (radio === r) { error = why; stop() } }
                session = null
                return false
            }
            rate = hz
            stream()
            // A HackRF drops its amplifier when the stream stops.
            r.setLnaGain(lnaGain); r.setVgaGain(vgaGain); r.setAmp(amp)
            return on
        }

        private fun tune(mhz: Double) {
            scope.launch { if (radio === r) windowMhz = mhz }
            r.setFrequency((mhz * 1e6).toLong())
            deaf = false
            pipe.flush(SETTLE_MS)
        }

        /** Hands each buffer that comes until [until] to [use]. */
        private inline fun hear(until: () -> Long, use: (Triple<ByteArray, Int, Long>) -> Unit) {
            while (on && System.currentTimeMillis() < until()) dspStep {
                val item = pipe.take(100) ?: continue
                pipe.free.lend(item.first) { use(item) }
            }
        }

        /** DJI's DroneID, where it is known to hop. */
        private fun droneIds(band: Int) {
            for (centre in DroneBands.windows(band)) {
                if (!at(DIGITAL_RATE)) return
                tune(centre)
                val visit = DroneWindow(centre)
                val det = DroneIdDetector(DIGITAL_RATE.toDouble()) { b ->
                    val now = System.currentTimeMillis()
                    visit.add(b, now, 0.0)
                    djiTracker.add(centre, b, now)
                    b.reading?.packet?.let { flightTracker.add(it, centre + b.offsetMHz, b.levelDb, now) }
                }
                var until = System.currentTimeMillis() + ID_DWELL_MS
                var extended = false
                hear({ until }) {
                    det.feed(it.first, it.second)
                    // A burst here: stay a little longer to catch the next one at the broadcast's rhythm.
                    if (!extended && visit.count > 0) { extended = true; until += ID_DWELL_MS }
                }
                if (!alive) return
                if (visit.periodic) djiTracker.periodic(System.currentTimeMillis())
                publish()
            }
        }

        private val listener by lazy { DjiListener(DIGITAL_RATE.toDouble()) }
        private val capture by lazy { ByteArray(CAPTURE_BYTES) }

        /** The video link of a DJI drone and the bursts of its remote control, on one band. */
        private fun djiLinks(band: Int) {
            val start = System.currentTimeMillis()
            val gainDb = lnaGain + vgaGain + if (amp) 11 else 0

            /** Takes samples in a row at [mhz] and looks at them; null once stopped. */
            fun listen(mhz: Double): LinkLook? {
                if (!at(DIGITAL_RATE)) return null
                tune(mhz)
                var fill = 0
                var next = -1L
                val until = System.currentTimeMillis() + CAPTURE_MAX_MS
                hear({ if (fill < CAPTURE_BYTES) until else 0L }) { (b, len, at) ->
                    // A hole in the stream: the bursts would no longer be where they were.
                    if (at != next) fill = 0
                    val n = minOf(len, CAPTURE_BYTES - fill)
                    System.arraycopy(b, 0, capture, fill, n)
                    fill += n
                    next = at + len / 2
                }
                deaf = true
                if (!on) return null
                if (fill < CAPTURE_BYTES / 2) return LinkLook(0.0, 0.0, 15, 0.0)
                val heard = listener.hear(capture, fill)
                controlTracker.add(band, mhz, heard.rc, System.currentTimeMillis(), gainDb)
                return heard.link
            }
            // A first sighting is checked at once rather than at the next sweep.
            val tracker = linkTrackers.getValue(band)
            for (go in 0..1) {
                val p = DjiLinkScan.pass(band, ::listen) ?: return
                tracker.add(p, System.currentTimeMillis(), gainDb)
                if (p.sighting == null || !tracker.pending) break
            }
            // So are a few bursts of a control.
            repeat(3) { for (w in controlTracker.doubts(start, System.currentTimeMillis()).take(3)) listen(w) ?: return }
            publish()
        }

        /** The remote controls of other makes. */
        private fun controls(band: Int) {
            for (w in RcBands.windows(band)) {
                if (!at(RcBands.RATE)) return
                tune(w.centreMhz)
                val visit = dwell++
                val det = RcBurstDetector(RcBands.RATE.toDouble(), w.centreMhz * 1e6) { b -> rcTracker.add(w.band, visit, b, System.currentTimeMillis()) }
                val until = System.currentTimeMillis() + RC_DWELL_MS
                hear({ until }) { det.feed(it.first, it.second, it.third) }
                if (!alive) return
                publish()
            }
        }

        /** The analogue video of FPV drones, channel by channel. */
        private fun videos(band: Int) {
            val channels = FpvChannels.scan(band)
            for (ch in channels) {
                if (!at(ANALOG_RATE)) return
                tune(ch.mhz.toDouble())
                var res = measure(ch, SCAN_DWELL_MS)
                // A hint of sync: a weak or distant drone. A longer listen settles it.
                if (res.isCandidate) res = measure(ch, RECHECK_DWELL_MS)
                if (alive && analog.found(res, System.currentTimeMillis())) publish()
            }
            if (on) analog.endSweep(channels)
        }

        /** Listens to [ch] for [ms] and says what is there. */
        private fun measure(ch: FpvChannel, ms: Long): FpvResult {
            val dec = AnalogVideoDecoder(ANALOG_RATE.toDouble(), onLine = { _, _, _ -> }, onField = {})
            var sum = 0.0
            var n = 0
            val until = System.currentTimeMillis() + ms
            hear({ until }) { sum += iqPowerDb(it.first, it.second); n++; dec.feed(it.first, it.second) }
            val st = dec.stats
            return FpvResult(ch, if (n > 0) sum / n else -120.0, st.syncQuality, st.hPulses, st.standard, System.currentTimeMillis())
        }

        /** Shows the picture of [ch] until told otherwise. */
        private fun watchVideo(ch: FpvChannel) {
            if (!at(ANALOG_RATE)) return
            tune(ch.mhz.toDouble())
            val pixels = IntArray(PIC_W * PIC_H) { 0xFF000000.toInt() }
            val bitmaps = arrayOf(createBitmap(PIC_W, PIC_H), createBitmap(PIC_W, PIC_H))
            var flip = 0
            var fields = 0
            val dec = AnalogVideoDecoder(
                ANALOG_RATE.toDouble(),
                onLine = { field, line, p ->
                    val y = 2 * (line - FIRST_LINE) + (field and 1)
                    if (y in 0 until PIC_H) for (x in 0 until PIC_W) { val g = p[x].toInt() and 0xFF; pixels[y * PIC_W + x] = (0xFF shl 24) or (g shl 16) or (g shl 8) or g }
                },
                onField = {
                    if (++fields % 3 == 0) {
                        val bmp = bitmaps[flip]
                        flip = flip xor 1
                        bmp.setPixels(pixels, 0, PIC_W, 0, 0, PIC_W, PIC_H)
                        val img = bmp.asImageBitmap()
                        scope.launch { if (watching == ch) { frame = img; frameTick++ } }
                    }
                },
            )
            while (on) {
                var sum = 0.0
                var n = 0
                val until = System.currentTimeMillis() + 500
                hear({ until }) { sum += iqPowerDb(it.first, it.second); n++; dec.feed(it.first, it.second) }
                if (n > 0 && alive) {
                    val st = dec.stats
                    analog.watched(ch, sum / n, st.standard, st.syncQuality, System.currentTimeMillis())
                    publish()
                }
            }
        }
    }

    /** Listening windows so far: intervals between a control's packets only count within one. */
    private var dwell = 0

    fun applyGains() {
        val r = radio ?: return
        val lna = lnaGain
        val vga = vgaGain
        val withAmp = amp
        scope.launch(Dispatchers.IO) { r.setLnaGain(lna); r.setVgaGain(vga); r.setAmp(withAmp) }
    }

    fun clear() {
        if (running) return
        analog.clear(); djiTracker.clear(); flightTracker.clear(); linkTrackers.values.forEach { it.clear() }; controlTracker.clear(); rcTracker.clear()
        heldLinks.clear(); heldId.clear(); heldControls.clear(); heldRc.clear()
        drones = emptyList(); dji = emptyList(); djiControls = emptyList(); rcLinks = emptyList(); confirming = false; sweeps = 0
    }

    /** Counts starts and stops: a start still opening the radio when [stop] comes is dropped. */
    private var startGen = 0

    fun stop() {
        startGen++
        session = null
        val r = radio
        radio = null
        running = false
        windowMhz = null
        watching = null
        if (r != null) closing = scope.launch(Dispatchers.IO) { r.close() }
    }

    /** The close of the radio stopped last, which a new start waits for. */
    private var closing: kotlinx.coroutines.Job? = null

    internal fun setForTest(
        running: Boolean, analog: List<AnalogDrone> = emptyList(), dji: List<DjiDrone> = emptyList(), controls: List<DjiRc> = emptyList(),
        rc: List<RcLink> = emptyList(), watching: FpvChannel? = null, image: ImageBitmap? = null, sweeps: Int = 0, filter: DroneFilter = DroneFilter.All,
    ) {
        this.running = running; drones = analog; this.dji = dji; djiControls = controls; rcLinks = rc
        this.watching = watching; frame = image; this.sweeps = sweeps; this.filter = filter
    }

    companion object {
        const val ANALOG_RATE = 16_000_000
        const val DIGITAL_RATE = 20_000_000
        private const val POOL = 64
        private const val SETTLE_MS = 30L
        private const val SCAN_DWELL_MS = 140L
        private const val RECHECK_DWELL_MS = 450L
        private const val ID_DWELL_MS = 1200L
        private const val RC_DWELL_MS = 1500L
        /** A capture for DJI's links: 0.16 s of signal, given up on if the radio does not send that much. */
        private const val CAPTURE_BYTES = 6_400_000
        private const val CAPTURE_MAX_MS = 900L
        const val PIC_W = AnalogVideoDecoder.WIDTH
        const val PIC_H = 576
        private const val FIRST_LINE = 16
    }
}
