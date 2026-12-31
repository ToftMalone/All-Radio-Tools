package com.allnetworktools.ui.pages.sdr

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.allnetworktools.R
import com.allnetworktools.data.sdr.HackRf
import com.allnetworktools.data.sdr.SdrDevice
import com.allnetworktools.data.sdr.SdrRadio
import com.allnetworktools.data.sdr.SdrRepository
import com.allnetworktools.util.S
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** What a tool does with the samples, on its DSP thread: [feed] for each buffer, [tick] about once a second, [close] at the end. */
interface SdrSink {
    fun feed(buf: ByteArray, len: Int)
    fun tick(nowMs: Long) {}
    /** Once reception has stopped, on the DSP thread. */
    fun close() {}
    /** A decoder ran out of memory on what it heard: let go of what it holds, reception goes on. */
    fun outOfMemory() {}
}

/** A tool that shows why it stopped or did not start: the message goes once a radio is plugged in again. */
interface SdrErrorHolder {
    fun forgetError()
}

/** How many times a decoder failed on what it was given, this session (shown in the debug journal). */
object DspFaults {
    private val count = java.util.concurrent.atomic.AtomicInteger()
    @Volatile private var lastLogMs = 0L
    val total: Int get() = count.get()

    fun report(e: Throwable) {
        val n = count.incrementAndGet()
        // At most one every 10 s, however many came before: a decoder failing on every buffer must not fill the
        // journal, and one cleared by the user must still show the faults that follow (issue #26).
        val now = System.currentTimeMillis()
        if (now - lastLogMs >= 10_000) {
            lastLogMs = now
            com.allnetworktools.util.DebugLog.e("SDR", "Decoder failed on a buffer (fault $n) on ${Thread.currentThread().name}", e)
        }
    }
}

/**
 * One turn of a receive loop. What a radio hears is not trusted: a malformed or hostile frame that trips a decoder
 * loses that buffer, not the tool, and never the app (an exception leaving a thread ends the whole process).
 */
internal inline fun dspStep(onOutOfMemory: () -> Unit = {}, block: () -> Unit) {
    try {
        block()
    } catch (e: Exception) {
        DspFaults.report(e)
        // Not a busy loop if the fault comes before the wait for samples.
        try { Thread.sleep(5) } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
    } catch (e: OutOfMemoryError) {
        // A size read from the air that the decoder could not allocate: the allocation failed, the heap is whole. The
        // decoder lets go of what it holds and the next buffer goes on, rather than the process ending.
        onOutOfMemory()
        DspFaults.report(e)
        try { Thread.sleep(5) } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
    }
}

/**
 * The part every receive-only HackRF tool shares: opening the radio, tuning, gains (automatic by default), the buffer
 * pool between the USB thread and a DSP thread, and stopping. A tool gives its rate, where to tune and a fresh [SdrSink]
 * per start, built on the main thread.
 */
abstract class SdrRxController(
    private val repo: SdrRepository,
    protected val scope: CoroutineScope,
    private val onAcquire: () -> Unit,
    val gain: SdrGain,
    private val threadName: String,
) : RxHost, SdrErrorHolder {
    var running by mutableStateOf(false)
        private set
    var starting by mutableStateOf(false)
        private set
    var error by mutableStateOf<String?>(null)
        private set

    override fun forgetError() { error = null; tx.error = null }

    private var radio: SdrRadio? = null
    @Volatile private var dspRunning = false
    @Volatile private var tunedHz = 0L
    private var rxSamples: ((ByteArray, Int) -> Unit)? = null
    private var rxError: ((String) -> Unit)? = null

    /** Transmissions from this tool, with its radio lent while receiving. */
    val tx by lazy { SdrTransmitter(repo, scope, onAcquire) }

    override val activeRadio: SdrRadio? get() = radio

    override fun pauseRx() { radio?.stopStreaming() }

    /** Back to receiving after a transmission: the rate, frequency and gains are set again. */
    override fun resumeRx() {
        val r = radio ?: return
        val rate = sampleRate
        r.setSampleRate(rate, filterHz)
        r.setFrequency(tunedHz)
        r.setLnaGain(gain.lna); r.setVgaGain(gain.vga); r.setAmp(gain.ampOn)
        gain.retest()
        val s = rxSamples ?: return
        val e = rxError ?: return
        r.startRx(s, e)
    }

    protected abstract val sampleRate: Int
    /** The radio's own filter; wider for a tool that listens up to the edges of its band. */
    protected open val filterHz: Int get() = HackRf.filterFor(sampleRate)
    protected abstract fun tuneHz(): Long

    /** The tool's main channel moved elsewhere, for the tools that allow it; its whole tuning moves by as much. */
    open val free: FreeFrequency? get() = null
    protected abstract fun newSink(): SdrSink

    fun start(device: SdrDevice) {
        if (running || starting) return
        if (free?.valid == false) { error = S(R.string.invalid_frequency_1_to_6000_mhz); return }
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
                val r = withContext(Dispatchers.IO) { repo.open(device) } ?: run { error = sdrOpenError(); return@launch }
                val lna = gain.lna
                val vga = gain.vga
                val withAmp = gain.ampOn
                // tuneHz first: a tool that alternates sets its rate and filter there.
                val hz = tuneHz() + (free?.shiftHz ?: 0L)
                val rate = sampleRate
                tunedHz = hz
                val ok = withContext(Dispatchers.IO) {
                    r.setSampleRate(rate, filterHz) && r.setFrequency(hz) &&
                        r.setLnaGain(lna) && r.setVgaGain(vga) && r.setAmp(withAmp)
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
                startPipeline(r, newSink())
                // Null when the radio refused to start: the error has already stopped the tool.
                running = radio != null
            } finally {
                starting = false
            }
        }
    }

    private fun startPipeline(r: SdrRadio, sink: SdrSink) {
        val free = ArrayBlockingQueue<ByteArray>(POOL)
        val full = ArrayBlockingQueue<Pair<ByteArray, Int>>(POOL)
        repeat(POOL) { free.add(ByteArray(131072)) }
        dspRunning = true
        Thread({
            var last = 0L
            while (dspRunning) dspStep({ sink.outOfMemory() }) {
                val item = full.poll(200, TimeUnit.MILLISECONDS)
                if (item != null) {
                    // Back to the pool even when the decoder fails on it, or the pool runs dry.
                    try { sink.feed(item.first, item.second) } finally { free.offer(item.first) }
                }
                val now = System.currentTimeMillis()
                if (now - last >= 1000) { last = now; sink.tick(now) }
            }
            sink.close()
        }, threadName).start()
        gain.attach { applyGains() }
        val samples: (ByteArray, Int) -> Unit = { data, len -> gain.feed(data, len); free.poll()?.let { b -> System.arraycopy(data, 0, b, 0, len); full.offer(b to len) } ?: com.allnetworktools.data.sdr.SdrHealth.dropped(len) }
        val failed: (String) -> Unit = { msg -> scope.launch { error = msg; stop() } }
        rxSamples = samples
        rxError = failed
        r.startRx(samples, failed)
    }

    fun applyGains() {
        val r = radio ?: return
        val lna = gain.lna
        val vga = gain.vga
        val withAmp = gain.ampOn
        scope.launch(Dispatchers.IO) { r.setLnaGain(lna); r.setVgaGain(vga); r.setAmp(withAmp) }
    }

    /** Retunes while running, for tools that hop between channels; [done] runs once the radio has taken the frequency. */
    protected fun retune(hz: Long, done: () -> Unit = {}) {
        tunedHz = hz
        val r = radio ?: return
        scope.launch(Dispatchers.IO) { r.setFrequency(hz); done() }
    }

    /**
     * Takes [sampleRate], [filterHz] and the frequency [hz] while running, for a tool that listens to two kinds of signals
     * in turn: the stream stops for a moment. [done] runs once samples flow again.
     */
    protected fun switchTo(hz: Long, done: () -> Unit) {
        val r = radio ?: return
        val s = rxSamples ?: return
        val e = rxError ?: return
        val rate = sampleRate
        val filter = filterHz
        tunedHz = hz
        scope.launch(Dispatchers.IO) {
            r.stopStreaming()
            val ok = r.setSampleRate(rate, filter) && r.setFrequency(hz)
            // Stopped meanwhile: the radio is being closed.
            if (radio !== r) return@launch
            if (!ok) { e(com.allnetworktools.data.sdr.sdrFailureText(r.lastFailure)); return@launch }
            r.startRx(s) { msg -> if (radio === r) e(msg) }
            // A HackRF drops its amplifier when the stream stops.
            r.setLnaGain(gain.lna); r.setVgaGain(gain.vga); r.setAmp(gain.ampOn)
            done()
        }
    }

    /** Counts starts and stops: a start still opening the radio when [stop] comes is dropped. */

    private var startGen = 0


    fun stop() {

        startGen++
        if (tx.transmitting) tx.stop()
        dspRunning = false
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
        if (was && device != null) start(device)
    }

    /** Publishes DSP results on the main thread. */
    protected fun post(block: () -> Unit) { scope.launch { block() } }

    internal fun markRunningForTest() { running = true }

    companion object {
        private const val POOL = 32
    }
}
