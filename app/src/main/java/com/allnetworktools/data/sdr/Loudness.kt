package com.allnetworktools.data.sdr

import kotlin.math.abs
import kotlin.math.exp

/**
 * The Listen tool's loudness boost (issue #39): a make-up gain followed by a look-ahead peak limiter, on stereo frames.
 *
 * The boost used to be a per-sample tanh curve. Broadcast FM already sits near full scale, so any boost pushed most of
 * the waveform into the curve and the sound came out harmonically distorted. A limiter instead turns the gain down over
 * several milliseconds, ahead of the peaks it sees coming, and lets it back up slowly: the waveform keeps its shape, only
 * its level moves, and the output never goes past [CEILING].
 *
 * How the gain is made, per frame:
 *  - the gain each new frame would need to stay under the ceiling (1 when it is already under);
 *  - the lowest of those over the look-ahead window, so the gain is already down when a peak arrives;
 *  - a slow release back up (the gain follows a fall at once, a rise only with [RELEASE_S]);
 *  - a moving average over the same window, which turns each step down into a ramp of a few ms (the attack).
 * The averaged value covers a frame only from windows that all saw it, so it is never above what that frame needs: no
 * overshoot, even on the first peak. The frames come out [delay] frames late.
 *
 * Both channels share one gain, so the stereo image does not move. With the boost at 0 dB nothing is touched at all: the
 * frames go straight through, bit for bit, and the state is reset for the next time the boost is turned on.
 * A few multiplies and adds per frame, plus a monotonic queue: cheap enough at 50 kHz on a phone.
 */
class Loudness(rate: Int) {
    /** Look-ahead and attack length, in frames. */
    private val window = (rate * LOOKAHEAD_S).toInt().coerceAtLeast(1)
    /** How many frames late the boosted sound comes out. */
    val delay: Int get() = window - 1

    private val releaseCoef = (1 - exp(-1.0 / (rate * RELEASE_S))).toFloat()

    // Delay line of the boosted frames.
    private val dl = FloatArray(window)
    private val dr = FloatArray(window)
    // The gain each frame needs, and a monotonic queue of indices over it for the window's minimum.
    private val need = FloatArray(window)
    private val qIdx = LongArray(window)
    private var qHead = 0
    private var qLen = 0
    // Moving average of the released gain.
    private val held = FloatArray(window)
    private var heldSum = 0.0
    private var env = 1f
    private var n = 0L
    private var active = false

    private var lastDb = Float.NaN
    private var makeUp = 1f

    /** The frame that came out of the last [process]. */
    var left = 0f
        private set
    var right = 0f
        private set

    /** One frame in, one frame out (in [left] and [right]), [boostDb] louder and limited; untouched at 0 dB. */
    fun process(l: Float, r: Float, boostDb: Float) {
        if (boostDb <= 0f) {
            if (active) reset()
            left = l; right = r
            return
        }
        active = true
        if (boostDb != lastDb) { lastDb = boostDb; makeUp = ListenReceiver.dbGain(boostDb) }
        val bl = l * makeUp
        val br = r * makeUp
        val slot = (n % window).toInt()

        // In the delay line; out comes the oldest frame still in it, [delay] frames old.
        dl[slot] = bl; dr[slot] = br
        val oldest = if (slot == window - 1) 0 else slot + 1
        val outL = dl[oldest]
        val outR = dr[oldest]

        // The gain this frame needs, and the window's minimum through the monotonic queue (oldest first).
        val peak = maxOf(abs(bl), abs(br))
        val g = if (peak > CEILING) CEILING / peak else 1f
        if (qLen > 0 && qIdx[qHead] <= n - window) { qHead = if (qHead == window - 1) 0 else qHead + 1; qLen-- }
        while (qLen > 0 && need[(qIdx[(qHead + qLen - 1) % window] % window).toInt()] >= g) qLen--
        need[slot] = g
        qIdx[(qHead + qLen) % window] = n
        qLen++
        val m = need[(qIdx[qHead] % window).toInt()]

        // Down at once, back up slowly; then the ramp.
        env = if (m < env) m else env + (m - env) * releaseCoef
        heldSum += env - held[slot]
        held[slot] = env
        n++
        // Rounding in the running sum: started over from the values once a window.
        if (slot == window - 1) heldSum = held.sum().toDouble()
        val gain = (heldSum / window).toFloat()
        left = outL * gain
        right = outR * gain
    }

    private fun reset() {
        active = false
        dl.fill(0f); dr.fill(0f); need.fill(0f)
        // The ramp starts at unity gain, as if the boost had been on in silence.
        held.fill(1f); heldSum = window.toDouble(); env = 1f
        qHead = 0; qLen = 0; n = 0L
    }

    init { reset() }

    companion object {
        /** Highest output level, a little under full scale. */
        const val CEILING = 0.9f
        /** Look-ahead, also the attack time. */
        const val LOOKAHEAD_S = 0.004
        /** Time constant of the gain coming back up after a peak. */
        const val RELEASE_S = 0.2
    }
}
