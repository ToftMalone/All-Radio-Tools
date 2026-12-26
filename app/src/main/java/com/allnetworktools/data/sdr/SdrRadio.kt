package com.allnetworktools.data.sdr

import com.allnetworktools.R
import com.allnetworktools.ui.pages.sdr.hzLabel
import com.allnetworktools.util.DebugLog
import com.allnetworktools.util.S

/** What a radio can do; the tools check it before asking for a frequency or a rate. */
data class SdrCaps(
    val name: String,
    val minHz: Long,
    val maxHz: Long,
    /** Highest sample rate the driver offers, in samples per second. */
    val maxRate: Int,
)

/** Why a radio did not take a setting. */
enum class SdrFailure {
    /** Nothing came back over USB: unplugged, a loose cable, or a radio that hangs. */
    NoAnswer,
    /** The radio answers, but did not take the setting (a PLL that does not lock, a command its firmware rejects). */
    Refused,
    /** The frequency or the sample rate is outside what the radio can do. */
    OutOfRange,
}

/** "Out of range", with the limits of the radio plugged in; null while they are not known (see [SdrSettings.knownRange]). */
internal fun sdrRangeText(): String? = SdrSettings.knownRange?.let { S(R.string.sdr_out_of_range_known, hzLabel(it.first), hzLabel(it.last)) }

/** What to tell the user when a radio did not start; a failure nobody identified is never called out of range. */
fun sdrFailureText(f: SdrFailure?): String = when (f) {
    SdrFailure.NoAnswer -> S(R.string.sdr_no_answer)
    SdrFailure.OutOfRange -> sdrRangeText() ?: S(R.string.sdr_settings_refused)
    SdrFailure.Refused, null -> S(R.string.sdr_radio_refused)
}

/**
 * The failures of one driver's settings, each written to the debug log. Android reports a command the radio rejected
 * and one it never answered the same way, so after a failure [answers] asks the radio something harmless.
 */
internal class SettingFailures(private val radio: String, private val answers: () -> Boolean) {
    @Volatile var last: SdrFailure? = null
        private set

    /** Returns [ok]; when false, finds out why. */
    fun check(what: String, ok: Boolean, inRange: Boolean = true): Boolean = ok || fail(
        what,
        when {
            !inRange -> SdrFailure.OutOfRange
            answers() -> SdrFailure.Refused
            else -> SdrFailure.NoAnswer
        },
    )

    /** Notes a failure whose cause is known; always false. */
    fun fail(what: String, why: SdrFailure): Boolean {
        last = why
        DebugLog.w("SDR", "$radio: $what not taken ($why)")
        return false
    }
}

/** The control transfers of a radio (type, request, value, index, data, length), as Android's; tests put their own. */
internal typealias UsbControl = (Int, Int, Int, Int, ByteArray?, Int) -> Int

/**
 * A software defined radio on the USB bus, whatever its make. Every driver hands the tools the same thing:
 * interleaved signed 8-bit I/Q at the requested rate, so the decoders do not care which radio is plugged in. The radios
 * that can transmit (the HackRF) take the same format back; the others only receive.
 */
interface SdrRadio {
    val caps: SdrCaps

    /** [filterHz] is the baseband filter a HackRF wants; other radios choose theirs. */
    fun setSampleRate(hz: Int, filterHz: Int): Boolean

    /**
     * The rate the radio really runs at since the last [setSampleRate], in samples per second, when the driver knows it
     * (an RTL-SDR's resampler makes a rate a little off the one asked); 0 when unknown, which means the rate asked.
     */
    val actualRate: Double get() = 0.0
    fun setFrequency(hz: Long): Boolean

    /** Why the last setting that returned false did, when the driver knows; see [sdrFailureText]. */
    val lastFailure: SdrFailure? get() = null

    /** The gains use the HackRF scale (LNA 0-40 dB, VGA 0-62 dB, amplifier 14 dB); drivers map it to their own. */
    fun setLnaGain(db: Int): Boolean
    fun setVgaGain(db: Int): Boolean
    fun setAmp(on: Boolean): Boolean

    /**
     * Bytes of samples that may still be queued between the radio and the tools when a setting reaches it: what still
     * carries the old gains. Too many only costs time; too few would let the automatic gain judge old samples.
     */
    val pipelineBytes: Long get() = 1L shl 21

    /** Power on the antenna port (bias tee), when the radio has one. */
    fun setAntennaPower(on: Boolean): Boolean

    /** The radio's own gain, in the steps of [SdrKind.gainSteps]; false for a radio that has none (the HackRF). */
    fun setNativeGain(value: Int): Boolean = false

    /** [onSamples] gets each buffer on a dedicated thread; [onError] fires once if the radio stops answering. */
    fun startRx(onSamples: (ByteArray, Int) -> Unit, onError: (String) -> Unit)
    fun close()

    /** Whether the radio can transmit at all. */
    val canTransmit: Boolean get() = false

    /** Transmit gain, 0 to 47 dB on the HackRF. */
    fun setTxGain(db: Int): Boolean = false

    /**
     * Starts transmitting at the rate and frequency set: [fill] writes the next buffer of interleaved signed 8-bit I/Q
     * (all of it) on the USB thread. False when the radio cannot or will not transmit. [onError] fires once on failure.
     */
    fun startTx(fill: (ByteArray) -> Unit, onError: (String) -> Unit): Boolean = false

    /** Stops receiving or transmitting and leaves the radio idle and open, ready to start again in either direction. */
    fun stopStreaming() {}
}

/**
 * For a radio without the HackRF's amplifier (RTL-SDR, Airspy, PlutoSDR): the HackRF-scale LNA + VGA the tools send, as
 * a share of the radio's own gain range, 0 to 1. The automatic gain moves LNA + VGA over 0 to 102 dB with a full LNA cap,
 * so that is the whole range. The amplifier flag is left out: these radios have none, and counting it in (out of 116)
 * kept the top of their range out of reach of every tool that leaves it off (ADS-B, radiosondes, APRS, the spectrum):
 * 43.4 dB of an RTL-SDR's 49.6, Airspy preset 18 of 21, 64 dB of a PlutoSDR's 73. The Strong profile (broadcast FM,
 * Listen) caps the LNA at 24 and so tops out at 86 of 102 on purpose: its signals are strong, and these radios' front
 * ends overload (intermodulation the loop cannot see) before their converter clips.
 */
fun nativeGainShare(lna: Int, vga: Int): Double = (lna.coerceIn(0, 40) + vga.coerceIn(0, 62)) / 102.0

/** The most bytes of samples a driver hands the tools at once: the size of the buffers they prepare. */
const val SDR_MAX_CHUNK = 131_072

/**
 * Hands [len] bytes of [buf] to [sink] in pieces of at most [SDR_MAX_CHUNK] bytes, each a whole number of I/Q pairs.
 * A driver whose USB transfers are bigger than the tools' buffers (an RTL-SDR reads 256 KB at a time) goes through it.
 */
fun deliverInChunks(buf: ByteArray, len: Int, sink: (ByteArray, Int) -> Unit) {
    if (len <= SDR_MAX_CHUNK) { sink(buf, len); return }
    var off = 0
    val piece = ByteArray(SDR_MAX_CHUNK)
    while (off < len) {
        val n = minOf(SDR_MAX_CHUNK, len - off) and 1.inv()
        if (n <= 0) break
        System.arraycopy(buf, off, piece, 0, n)
        sink(piece, n)
        off += n
    }
}
