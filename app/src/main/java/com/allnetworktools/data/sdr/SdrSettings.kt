package com.allnetworktools.data.sdr

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.allnetworktools.util.DebugLog

/** The make of radio plugged in, with what the screens need to know before it is opened. */
enum class SdrKind(
    val label: String,
    /** Its own gain steps (null: the HackRF's LNA / VGA / amplifier lines are shown). */
    val gainSteps: List<Int>?,
    /** Unit shown next to a gain step ("dB", or nothing for an index). */
    val gainUnit: String,
    val biasTee: Boolean,
    /**
     * dB of the radio's own gain per dB of the HackRF-scale LNA + VGA the tools send (0 to 102 spread over its range):
     * the automatic gain turns what it needs into steps with it.
     */
    val dbPerUnit: Double,
) {
    HackRf("HackRF", null, "dB", true, 1.0),
    /** 0 to 49.6 dB over the 102. */
    RtlSdr("RTL-SDR", R82xx.GAINS.map { it / 10 }.distinct(), "dB", true, 0.49),
    /** libairspy's sensitivity presets, 0 (lowest) to 21 (highest): about 45 dB, not evenly spread. */
    Airspy("Airspy", (0..21).toList(), "", true, 0.45),
    /** 0 to 73 dB below 1.3 GHz (62 above 4 GHz). */
    Pluto("PlutoSDR", (0..73 step 3).toList() + 73, "dB", false, 0.72);

    /** Lowest and highest frequency it tunes; the RTL-SDR Blog V4 up-converts the HF band. */
    fun minHz(product: String?): Long = when (this) {
        HackRf -> 1_000_000L
        RtlSdr -> if (product?.startsWith("Blog V4") == true) 500_000L else 24_000_000L
        Airspy -> 24_000_000L
        Pluto -> 70_000_000L
    }

    fun maxHz(): Long = when (this) {
        HackRf, Pluto -> 6_000_000_000L
        RtlSdr -> 1_766_000_000L
        Airspy -> 1_750_000_000L
    }

    /** Whether the driver can deliver [rate] samples per second (directly or by resampling a rate the phone can take). */
    fun canRate(rate: Int, product: String?): Boolean = when (this) {
        HackRf -> rate <= 20_000_000
        RtlSdr -> rate in 225_001..300_000 || rate in 900_001..3_200_000
        Airspy -> {
            val native = if (product?.contains("mini", ignoreCase = true) == true) listOf(3_000_000, 6_000_000) else listOf(2_500_000, 10_000_000)
            rate in native || native.any { it in rate..3_000_000 && IqResampler.possible(it, rate) }
        }
        Pluto -> (1..10).map { rate * it }.firstOrNull { it >= 2_100_000 }?.let { it <= 5_000_000 && IqResampler.possible(it, rate) } == true
    }

    /** Whether a tool needing [rate] on one of [bands] can run on this radio. */
    fun canRun(rate: Int, bands: List<LongRange>, product: String?): Boolean =
        canRate(rate, product) && (bands.isEmpty() || bands.any { b -> SdrSettings.tunable(this, product).let { b.first >= it.first && b.last <= it.last } })

    /**
     * The spectrum widths, in MHz, this radio can show without resampling a wide stream on the phone. An RTL-SDR stops
     * at 2: the RTL2832U loses samples over about 2.4 MS/s (worse on a phone's USB), and at 3 MS/s the analyser's sound
     * came out at the wrong pitch, then in bursts (issue #38). The Listen tool runs it at 2 MS/s too.
     */
    fun spectrumSpans(product: String?): List<Int> = when (this) {
        HackRf -> listOf(2, 5, 10, 20)
        RtlSdr -> listOf(1, 2)
        Airspy -> if (product?.contains("mini", ignoreCase = true) == true) listOf(2, 3, 6) else listOf(2, 10)
        Pluto -> listOf(2, 3, 4, 5)
    }
}

/**
 * Settings that belong to the radio rather than to a tool: its own gain (for radios that are not a HackRF) and the
 * antenna power (bias tee). The radio in use is kept so a change applies at once.
 */
object SdrSettings {
    /** The make plugged in now, set by [SdrRepository] as it finds radios. */
    var kind by mutableStateOf<SdrKind?>(null)
        internal set
    var product by mutableStateOf<String?>(null)
        internal set

    /** Automatic gain (the tools' own loop) or the value picked in the radio's own steps. */
    var nativeAuto by mutableStateOf(true)
    var nativeGain by mutableIntStateOf(30)

    /** Power on the antenna port, for an active antenna or a preamplifier. Off at every start of the app. */
    var biasTee by mutableStateOf(false)

    /**
     * What an up- or down-converter in front of the radio adds to the frequency, in Hz: +125 MHz for a Ham It Up,
     * the converter's LO taken away for a downconverter. The tools keep showing the real frequency; the radio is tuned
     * this much higher. 0 without a converter, at every start of the app.
     */
    var converterHz by mutableLongStateOf(0L)

    /**
     * What the radio plugged in tunes, as its driver found it on opening it: an RTL-SDR stick with an FC0012 tuner covers
     * less than the others, which only shows then. Null before, and again once it is unplugged.
     */
    private var opened by mutableStateOf<Pair<SdrKind, LongRange>?>(null)

    internal fun opened(kind: SdrKind, caps: SdrCaps) { opened = kind to caps.minHz..caps.maxHz }
    internal fun forgetRange() { opened = null }

    /** The real frequencies of the radio plugged in, through the converter; null until it has been opened. */
    val knownRange: LongRange? get() = opened?.let { throughConverter(it.second) }

    /** The real frequencies the radio reaches through the converter: its own range once known, else its make's. */
    fun tunable(kind: SdrKind, product: String?): LongRange =
        throughConverter(opened?.takeIf { it.first == kind }?.second ?: kind.minHz(product)..kind.maxHz())

    private fun throughConverter(r: LongRange): LongRange =
        (r.first - converterHz).coerceAtLeast(0L)..(r.last - converterHz).coerceAtLeast(0L)

    @Volatile internal var active: SdrRadio? = null

    /** Applies [biasTee] to the radio in use, if any. Call off the main thread. */
    fun applyBiasTee() {
        val r = active ?: return
        val ok = runCatching { r.setAntennaPower(biasTee) }.getOrDefault(false)
        DebugLog.i("SDR", "Bias tee ${if (biasTee) "on" else "off"} on ${r.caps.name}: $ok")
    }
}

/**
 * Wraps the radio a tool opens: for a radio with its own gain scale, a picked value replaces the HackRF-scale gains the
 * tools send; the bias tee is applied as soon as the radio is open.
 */
internal class ManagedRadio(private val inner: SdrRadio, private val kind: SdrKind) : SdrRadio by inner {
    /** The HackRF itself, for what only it can do (a hardware sweep); null for another radio. */
    val hackRf: HackRf? get() = inner as? HackRf

    private fun native(): Boolean? =
        if (kind.gainSteps != null && !SdrSettings.nativeAuto) inner.setNativeGain(SdrSettings.nativeGain) else null

    /**
     * True from the start of a transmission to its end. Nothing a receiving tool does meanwhile (retuning, changing the
     * rate, the gains or the amplifier, which the HackRF shares between both directions) reaches the radio: what goes
     * out is what was checked, on the frequency it was checked for.
     */
    @Volatile private var transmitting = false

    private fun held(what: String): Boolean {
        if (transmitting) DebugLog.w("SDR", "${inner.caps.name}: $what ignored while transmitting")
        return transmitting
    }

    /**
     * When the radio last took a whole gain setting (System.nanoTime): the automatic gain measures only after it. Every
     * tool sets the LNA, the VGA, then the amplifier, so it is stamped once the amplifier is in, the last of the three:
     * a stamp at the LNA opened the measuring before an amplifier-only change (the amplifier's test) had reached it.
     */
    @Volatile var gainAppliedNs = 0L
        private set

    /** The frequency the radio itself is tuned to (converter included), 0 before the first; for the amplifier's test. */
    @Volatile var tunedHz = 0L
        private set

    override fun setLnaGain(db: Int): Boolean = if (held("LNA gain")) false else native() ?: inner.setLnaGain(db)
    override fun setVgaGain(db: Int): Boolean = if (held("VGA gain")) false else native() ?: inner.setVgaGain(db)
    override fun setAmp(on: Boolean): Boolean =
        if (held("amplifier")) false else (native() ?: inner.setAmp(on)).also { if (it) gainAppliedNs = System.nanoTime() }

    override fun setSampleRate(hz: Int, filterHz: Int): Boolean = if (held("sample rate")) false else
        inner.setSampleRate(hz, filterHz).also { DebugLog.i("SDR", "${inner.caps.name}: sample rate $hz -> $it"); if (it) rate = hz }

    /** The rate the tool asked for, which [SdrHealth] expects the samples at. */
    @Volatile private var rate = 0
    /** The first reception on this radio is a new session for [SdrHealth]; later ones resume after a transmission. */
    @Volatile private var received = false

    /** The real frequency last asked for, which a transmission is checked against. */
    @Volatile private var lastHz = 0L

    /** Never past the licence and the band, whichever tool asks: see [TxPolicy]. */
    override fun startTx(fill: (ByteArray) -> Unit, onError: (String) -> Unit): Boolean {
        val e = TxPolicy.declared
        val why = when {
            e == null -> "no emission declared"
            // The signal must lie in what the radio is tuned to, so the declaration is the real one.
            kotlin.math.abs((e.lowHz + e.highHz) / 2 - lastHz) > 1_200_000L -> "emission away from the tuned frequency"
            else -> TxPolicy.refuse(e)
        }
        if (why != null) { DebugLog.w("SDR", "TX refused (LO $lastHz Hz, $e): $why"); onError(why); return false }
        DebugLog.i("SDR", "${inner.caps.name}: transmitting $e")
        // Held before the radio starts, so nothing slips in between.
        transmitting = true
        return inner.startTx(fill, onError).also { if (!it) transmitting = false }
    }

    override fun stopStreaming() {
        DebugLog.i("SDR", "${inner.caps.name}: idle")
        SdrHealth.rxStopped()
        inner.stopStreaming()
        transmitting = false
    }

    override fun setFrequency(hz: Long): Boolean {
        if (held("frequency $hz")) return false
        lastHz = hz
        val tuned = hz + SdrSettings.converterHz
        return inner.setFrequency(tuned).also { if (!it) DebugLog.w("SDR", "${inner.caps.name}: frequency $tuned refused") else tunedHz = tuned }
    }

    override fun startRx(onSamples: (ByteArray, Int) -> Unit, onError: (String) -> Unit) {
        DebugLog.i("SDR", "${inner.caps.name}: start receiving")
        SdrHealth.rxStarted(rate, fresh = !received)
        received = true
        var first = true
        inner.startRx({ b, n ->
            if (first) { first = false; SdrSession.receptionStarted() }
            SdrHealth.delivered(n)
            onSamples(b, n)
        }) { msg ->
            DebugLog.e("SDR", "${inner.caps.name}: $msg")
            // Not when the radio is being closed: that is a stop someone asked for.
            if (!closed) SdrSession.linkLost(msg)
            onError(msg)
        }
    }

    @Volatile private var closed = false

    override fun close() {
        if (closed) return
        closed = true
        transmitting = false
        SdrHealth.rxStopped()
        // Closed first, released after: the radio is free only once its last command (receive mode off) is sent.
        inner.close()
        DebugLog.i("SDR", "${inner.caps.name}: closed")
        synchronized(Gate) {
            if (SdrSettings.active === this) SdrSettings.active = null
            (Gate as Object).notifyAll()
        }
    }

    /**
     * One tool at a time holds the radio. A tool that takes over asks the others to stop, and they close their radio
     * in the background; opening it meanwhile let the old one's last command (receive mode off) land after the new
     * one started, and the radio fell silent ("no more samples"). [awaitFree] waits for that close to finish.
     */
    object Gate {
        private const val WAIT_MS = 5_000L

        fun awaitFree() {
            val stale = synchronized(Gate) {
                val until = System.currentTimeMillis() + WAIT_MS
                while (SdrSettings.active != null) {
                    val left = until - System.currentTimeMillis()
                    if (left <= 0) break
                    (Gate as Object).wait(left)
                }
                SdrSettings.active
            }
            // Its tool was told to stop and did not close it in time: closed here, so the new one starts on a quiet radio.
            if (stale != null) {
                DebugLog.w("SDR", "The previous radio was still open after ${WAIT_MS / 1000} s: closing it")
                runCatching { stale.close() }
            }
        }
    }
}
