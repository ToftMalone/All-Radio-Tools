package com.allnetworktools.data.sdr

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Narrow FM from a weak station. The clicks that drown it come from the noise of the whole channel (±12 kHz, wide so that a radio
 * off tune still fits): beside that channel a second one, ±3 to ±4.5 kHz wide and turned onto the carrier, takes the sound over
 * as the noise grows. The same voice is understood 3 dB lower on tune and 5 dB lower 4.5 kHz off (10 ppm at 446 MHz). From 12 dB
 * of carrier to noise in 16 kHz (14 dB off tune) nothing but the wide channel is heard.
 */
internal class NfmNarrow {
    private val seek = kaiserLowPass(TAPS, 8_000.0 / RATE, STOP_DB)
    private val widths = doubleArrayOf(3_000.0, 3_500.0, 4_000.0, 4_500.0).map { kaiserLowPass(TAPS, it / RATE, STOP_DB) }
    private val narrow = widths.last().copyOf()
    // The last samples as they came, and turned onto the carrier.
    private val rawRe = FloatArray(2 * TAPS)
    private val rawIm = FloatArray(2 * TAPS)
    private val onRe = FloatArray(2 * TAPS)
    private val onIm = FloatArray(2 * TAPS)
    private var pos = 0
    // The oscillator that turns them, and its step.
    private var oscRe = 1.0
    private var oscIm = 0.0
    private var stepRe = 1.0
    private var stepIm = 0.0
    // The carrier's place: the product of the ±8 kHz channel with itself three samples before, averaged.
    private val lagRe = FloatArray(LAG)
    private val lagIm = FloatArray(LAG)
    private var lagPos = 0
    private var corrRe = 0.0
    private var corrIm = 0.0
    private var corrPower = 0.0
    private var age = 0
    private var found = false
    /** What the narrow channel finds left of the offset, rad a sample. */
    private var trim = 0.0
    private var offset = 0.0
    private var prevRe = 0f
    private var prevIm = 0f
    // The discriminator's noise above the voice, Hz squared: over 50 ms, and over 10 ms to see a carrier arrive.
    private val aboveVoice = Biquad.butterworth(RATE, 4_500.0, 4, true)
    private var noise = START_HZ * START_HZ
    private var quickNoise = noise
    private var tick = 0
    // The second and fourth moments of the envelope in the wide channel and in the narrow one: how strong the carrier is in each.
    private var sumW2 = 0.0
    private var sumW4 = 0.0
    private var sumN2 = 0.0
    private var sumN4 = 0.0
    private var summed = 0
    private var measured = 0
    private var wide2 = 0.0
    private var wide4 = 0.0
    private var narrow2 = 0.0
    private var narrow4 = 0.0
    /** The carrier in the narrow channel over the one in the wide channel. */
    private var fit = 1f
    /** How much of the sound the narrow channel may take: all of it, or nothing when the station's deviation does not fit in it. */
    private var room = 1f

    /** The narrow channel's share in the sound: 0 today's wide channel alone, 1 the narrow one alone. */
    var share = 0f
        private set

    /** Back to the start, for another station. */
    fun reset() {
        for (b in aboveVoice) b.reset()
        for (a in arrayOf(rawRe, rawIm, onRe, onIm, lagRe, lagIm)) a.fill(0f)
        oscRe = 1.0; oscIm = 0.0; stepRe = 1.0; stepIm = 0.0
        corrRe = 0.0; corrIm = 0.0; corrPower = 0.0; age = 0; found = false; trim = 0.0; offset = 0.0
        noise = START_HZ * START_HZ; quickNoise = noise; tick = 0; share = 0f
        prevRe = 0f; prevIm = 0f; clearMoments(); fit = 1f; room = 1f
    }

    private fun clearMoments() {
        sumW2 = 0.0; sumW4 = 0.0; sumN2 = 0.0; sumN4 = 0.0; summed = 0; measured = 0
        wide2 = 0.0; wide4 = 0.0; narrow2 = 0.0; narrow4 = 0.0
    }

    /**
     * One 50 kS/s sample before the channel filter, the same after the wide one ([wideRe], [wideIm]) and the sound it makes ([wide],
     * Hz of deviation); the sound in Hz.
     */
    fun push(re: Float, im: Float, wideRe: Float, wideIm: Float, wide: Float): Float {
        var v = wide
        for (b in aboveVoice) v = b.filter(v)
        v *= v
        noise += (v - noise) * 4e-4f
        quickNoise += (v - quickNoise) * 2e-3f
        rawRe[pos] = re; rawRe[pos + TAPS] = re
        rawIm[pos] = im; rawIm[pos + TAPS] = im
        val c = oscRe.toFloat()
        val s = oscIm.toFloat()
        val tr = re * c - im * s
        val ti = re * s + im * c
        onRe[pos] = tr; onRe[pos + TAPS] = tr
        onIm[pos] = ti; onIm[pos + TAPS] = ti
        val n = oscRe * stepRe - oscIm * stepIm
        oscIm = oscRe * stepIm + oscIm * stepRe; oscRe = n
        if (++pos == TAPS) pos = 0
        if (++tick == TICK) { tick = 0; judge() }
        if (age < 25_000) age++
        // Nothing to win on a clean station: neither the carrier's place nor the narrow channel is worked out.
        if (share <= 0f && noise < IDLE_HZ * IDLE_HZ) return wide
        seekCarrier()
        var yr = 0f
        var yi = 0f
        for (k in 0 until TAPS) { val h = narrow[k]; yr += h * onRe[pos + k]; yi += h * onIm[pos + k] }
        val dr = yr * prevRe + yi * prevIm
        val di = yi * prevRe - yr * prevIm
        val pw = (wideRe * wideRe + wideIm * wideIm).toDouble()
        val pn = (yr * yr + yi * yi).toDouble()
        sumW2 += pw; sumW4 += pw * pw; sumN2 += pn; sumN4 += pn * pn; summed++
        // The mean step left from sample to sample, each weighed by its strength: a click hardly moves it.
        val power = yr * yr + yi * yi + prevRe * prevRe + prevIm * prevIm
        if (power > 0) trim = (trim + 5e-4 * di / power).coerceIn(-TRIM_MAX, TRIM_MAX)
        prevRe = yr; prevIm = yi
        if (share <= 0f) return wide
        val sound = atan2(di, dr) * HZ + (offset * HZ).toFloat()
        return wide + (sound - wide) * share
    }

    /**
     * ±8 kHz wide, so that a stronger station on the next 12.5 kHz channel does not pull the measure (105 Hz beside one 20 dB
     * stronger without this filter, 2 Hz with it).
     */
    private fun seekCarrier() {
        var yr = 0f
        var yi = 0f
        for (k in 0 until TAPS) { val h = seek[k]; yr += h * rawRe[pos + k]; yi += h * rawIm[pos + k] }
        val pr = lagRe[lagPos]
        val pi = lagIm[lagPos]
        lagRe[lagPos] = yr; lagIm[lagPos] = yi
        if (++lagPos == LAG) lagPos = 0
        // A plain mean at first, then over a quarter of a second.
        val a = max(8e-5, 1.0 / (age + 200))
        corrRe += (yr * pr + yi * pi - corrRe) * a
        corrIm += (yi * pr - yr * pi - corrIm) * a
        corrPower += (yr * yr + yi * yi - corrPower) * a
    }

    /** Every 10 ms: where the carrier is, how wide to listen around it, and how much of it goes in the sound. */
    private fun judge() {
        val g = 1 / hypot(oscRe, oscIm); oscRe *= g; oscIm *= g
        val slow = sqrt(noise)
        val quick = sqrt(quickNoise)
        // A carrier that comes up quiets the noise at once: its place is looked for afresh, without waiting for the slow measure.
        if (quick < 0.8f * slow && age > 2_500) { age = 0; trim = 0.0; clearMoments() }
        val rms = if (quick < 0.7f * slow) quick else slow
        // Noise alone is left as it is: a carrier that comes up off tune would otherwise start in a channel turned elsewhere.
        found = hypot(corrRe, corrIm) > (if (found) 0.15 else 0.3) * max(corrPower, 1e-20)
        val at = if (found) atan2(corrIm, corrRe) / LAG else 0.0
        offset = (at + trim).coerceIn(-OFFSET_MAX, OFFSET_MAX)
        stepRe = cos(offset); stepIm = -sin(offset)
        // Further off than the narrow channel goes, only the wide one still has some of the station.
        measureRoom()
        val want = if (!found || abs(at) > OFFSET_MAX) 0f else min(room, ((rms - SHARE_LO_HZ) / (SHARE_HI_HZ - SHARE_LO_HZ)).coerceIn(0f, 1f))
        share += (want - share) * (if (want < share) 0.5f else 0.1f)
        if (want == 0f && share < 0.01f) share = 0f
        // ±4.5 kHz from 1 700 Hz of noise (7 dB) down to ±3 kHz at 2 900 Hz (3 dB): the sides of a ±5 kHz voice are worth less than their noise.
        val u = ((2_900 - rms) / 1_200 * 3).coerceIn(0f, 3f)
        val i = min(2, u.toInt())
        val a = widths[i]
        val b = widths[i + 1]
        for (k in 0 until TAPS) narrow[k] = a[k] + (b[k] - a[k]) * (u - i)
    }

    /**
     * A loud voice at ±5 kHz spends much of its time out of the narrow channel, which then makes nothing but clicks of it (12 dB
     * worse than the wide one). Its carrier is then weaker there than in the wide channel: the share goes down at once, and comes
     * back over some seconds only, not between two words.
     */
    private fun measureRoom() {
        if (summed < TICK) { if (summed == 0) clearMoments(); return }
        val a = max(0.08, 1.0 / ++measured)
        wide2 += (sumW2 / summed - wide2) * a; wide4 += (sumW4 / summed - wide4) * a
        narrow2 += (sumN2 / summed - narrow2) * a; narrow4 += (sumN4 / summed - narrow4) * a
        sumW2 = 0.0; sumW4 = 0.0; sumN2 = 0.0; sumN4 = 0.0; summed = 0
        if (measured < 5) return
        val w = sqrt(max(0.0, 2 * wide2 * wide2 - wide4))
        val n = sqrt(max(0.0, 2 * narrow2 * narrow2 - narrow4))
        // With hardly any carrier there is nothing to compare.
        fit = if (w > 0.25 * wide2) (n / w).toFloat() else 1f
        room = min(room + 0.004f, ((fit - FIT_LO) / (FIT_HI - FIT_LO)).coerceIn(0f, 1f))
    }

    private companion object {
        const val RATE = 50_000.0
        /** From rad a sample to Hz. */
        const val HZ = (RATE / (2 * PI)).toFloat()
        /** As long as the wide channel's filter: both sounds are in step. */
        const val TAPS = 63
        const val STOP_DB = 50.0
        const val LAG = 3
        const val TICK = 500
        /**
         * The discriminator's noise above 4.5 kHz, rms: 4 100 Hz with no carrier, 2 180 at 5 dB of carrier to noise in 16 kHz,
         * 1 330 at 8, 1 010 at 10, 780 at 12, 300 at 20. Where it starts for a new station, under which the narrow channel is not
         * worked out, and between which two its share goes from nothing to all.
         */
        const val START_HZ = 900f
        const val IDLE_HZ = 850f
        const val SHARE_LO_HZ = 1_000f
        const val SHARE_HI_HZ = 1_400f
        const val TRIM_MAX = 0.12
        /**
         * The carrier in the narrow channel over the one in the wide channel: 0.8 to 1 for a voice whose peaks alone reach its
         * deviation, down to 2 dB of carrier to noise; 0.2 to 0.6 for one held at ±5 kHz. None of the sound, and all of it.
         */
        const val FIT_LO = 0.6f
        const val FIT_HI = 0.8f
        /** 6 kHz: a carrier further away than that is nearer to the next 12.5 kHz channel. */
        const val OFFSET_MAX = 0.75
    }
}

/**
 * Broadcast FM from a weak station. Under some 9 dB of carrier to noise in 200 kHz the discriminator clicks each time the noise
 * turns the carrier round the wrong way; a loop that follows the phase with some inertia makes far fewer: the same sound comes
 * 2.8 dB lower. It distorts the loud passages of a clean station, which therefore never goes through it. In and out in the
 * multiplex's own scale (±75 kHz of deviation to ±1). [sideNoiseDb] is the noise beside the pilot ([FmMpx.sideNoiseDb]).
 */
internal class WfmLoop(private val sideNoiseDb: () -> Float) {
    private val h = kaiserLowPass(TAPS, 75_000.0 / 250_000, 50.0)
    private val histRe = FloatArray(2 * TAPS)
    private val histIm = FloatArray(2 * TAPS)
    private var pos = 0
    // The discriminator, held back as long as the loop's filter takes.
    private val lateBuf = FloatArray(DELAY)
    private var latePos = 0
    // The loop: its phase as a phasor, its frequency (rad a sample), the envelope's mean.
    private var c = 1f
    private var s = 0f
    private var freq = 0f
    private var amp = 0f
    private var norm = 0
    private var running = false
    // The envelope's second and fourth moments.
    private var sum2 = 0.0
    private var sum4 = 0.0
    private var count = 0
    private var m2 = 0.0
    private var m4 = 0.0
    private var blocks = 0

    /** The loop's share in the sound: 0 the discriminator alone, 1 the loop alone. */
    var share = 0f
        private set

    /** The discriminator, in step with what [push] returns: the pilot, the stereo difference and RDS are read from it. */
    var late = 0f
        private set

    /** Back to the start, for another station. */
    fun reset() {
        histRe.fill(0f); histIm.fill(0f); lateBuf.fill(0f)
        running = false; sum2 = 0.0; sum4 = 0.0; count = 0; m2 = 0.0; m4 = 0.0; blocks = 0; share = 0f; late = 0f
    }

    /** One 250 kS/s sample and the discriminator's [plain] answer to it; the multiplex for the sound, [DELAY] samples late. */
    fun push(re: Float, im: Float, plain: Float): Float {
        late = lateBuf[latePos]
        lateBuf[latePos] = plain
        if (++latePos == DELAY) latePos = 0
        val p = re * re + im * im
        sum2 += p; sum4 += p * p
        if (++count == BLOCK) judge()
        histRe[pos] = re; histRe[pos + TAPS] = re
        histIm[pos] = im; histIm[pos + TAPS] = im
        if (++pos == TAPS) pos = 0
        if (share <= 0f) { running = false; return late }
        var a = 0f
        var b = 0f
        for (k in 0 until TAPS) { val t = h[k]; a += t * histRe[pos + k]; b += t * histIm[pos + k] }
        if (!running) {
            // Let in on the carrier as it stands.
            running = true
            amp = hypot(a, b).coerceAtLeast(1e-9f)
            c = a / amp; s = b / amp; freq = 0f
        }
        val u = a * c + b * s
        val v = b * c - a * s
        val m = sqrt(u * u + v * v)
        amp += (m - amp) * 5e-4f
        // A faint sample, where the clicks are born, hardly moves the loop.
        val e = atan2(v, u) * min(1f, m / amp.coerceAtLeast(1e-9f))
        // Held in the channel: on noise alone the frequency ran away in a few seconds, until nothing was a number any more.
        freq = (freq + K2 * e).coerceIn(-FREQ_MAX, FREQ_MAX)
        val step = (freq + K1 * e).coerceIn(-PI.toFloat(), PI.toFloat())
        turn(step)
        return late + (step * SCALE - late) * share
    }

    /** The phase turned by [step], up to half a turn: a quarter of it from a few terms, then the double angle twice. */
    private fun turn(step: Float) {
        val t = step * 0.25f
        val t2 = t * t
        var cd = 1 - t2 * (0.5f - t2 * (1f / 24 - t2 * (1f / 720)))
        var sd = t * (1 - t2 * (1f / 6 - t2 * (1f / 120 - t2 * (1f / 5040))))
        repeat(2) { val x = cd * cd - sd * sd; sd = 2 * sd * cd; cd = x }
        val x = c * cd - s * sd
        s = c * sd + s * cd
        c = x
        if (++norm == 64) { norm = 0; val g = 1.5f - 0.5f * (c * c + s * s); c *= g; s *= g }
    }

    /**
     * Every 10 ms, the loop's share. The carrier to noise comes from the envelope's moments (within 0.2 dB from -2 to 14 dB in
     * 200 kHz): all the loop under 7.5 dB, none over 9.5. An echo moves the envelope as noise does (a clean station with one of
     * -6 dB reads 6 dB), but not the noise beside the pilot: that one must be high too.
     */
    private fun judge() {
        val x2 = sum2 / BLOCK
        val x4 = sum4 / BLOCK
        sum2 = 0.0; sum4 = 0.0; count = 0
        val a = max(0.05, 1.0 / ++blocks)
        m2 += (x2 - m2) * a
        m4 += (x4 - m4) * a
        val carrier = sqrt(max(0.0, 2 * m2 * m2 - m4))
        val noise = max(m2 - carrier, 1e-3 * m2)
        val cnDb = (10 * log10(max(carrier, 1e-6 * m2) / max(noise, 1e-30))).toFloat()
        val weak = ((CN_HI_DB - cnDb) / (CN_HI_DB - CN_LO_DB)).coerceIn(0f, 1f)
        val noisy = ((sideNoiseDb() - SIDE_LO_DB) / (SIDE_HI_DB - SIDE_LO_DB)).coerceIn(0f, 1f)
        val want = min(weak, noisy)
        share += (want - share) * 0.1f
        if (want == 0f && share < 0.02f) share = 0f
    }

    companion object {
        /** ±75 kHz, the whole of the deviation: 61 taps, [DELAY] samples of delay. */
        private const val TAPS = 61
        /** Six whole samples of the 50 kS/s sound, so a strong station gives the very samples it gives without the loop. */
        internal const val DELAY = 30
        private const val BLOCK = 2_500
        /** From rad a sample to the multiplex's scale. */
        private const val SCALE = (250_000 / (2 * PI) / 75_000).toFloat()
        /** A second order loop of 100 krad/s, damping 1: 2·w/fs and (w/fs)². Slower ones lose the loud passages, faster ones click more. */
        private const val K1 = 0.8f
        private const val K2 = 0.16f
        /** 100 kHz, rad a sample: ±75 kHz of deviation and a station well off tune. */
        private const val FREQ_MAX = 2.5f
        private const val CN_LO_DB = 7.5f
        private const val CN_HI_DB = 9.5f
        /** [FmMpx.sideNoiseDb] reads -36 at 4 dB, -41.5 at 6, -43.5 at 7, -45 at 8, -51 at 16; with the echo above -43 to -45 at any level. */
        private const val SIDE_LO_DB = -44f
        private const val SIDE_HI_DB = -41f
    }
}
