package com.allnetworktools.data.sdr

import kotlin.math.PI
import kotlin.math.cos

/**
 * Lightning and arcs on the mains lift a whole short-wave band by 20 to 40 dB, some hundredths of the time, and a decoder that
 * goes by the mean noise hears 5 dB worse for it. So the 8 kHz around the dial are watched, 375 times a second, in slices of
 * 187 Hz, each against the power it usually has: a station lifts its own slices, static lifts them all, and the samples are
 * turned down by as much as it does. What is left of them still counts, for what it is worth.
 *
 * For complex samples at 12 kS/s, which come out [LATE] samples later.
 */
internal class StaticBlanker {
    private val fft = Fft(LATE)
    private val window = FloatArray(LATE) { (0.5 - 0.5 * cos(2 * PI * (it + 0.5) / LATE)).toFloat() }
    private val re = FloatArray(LATE)
    private val im = FloatArray(LATE)
    private val sr = FloatArray(LATE)
    private val si = FloatArray(LATE)
    private val usual = FloatArray(SLICES)
    private val ratio = FloatArray(SLICES)
    private var at = 0
    private var sinceLook = 0
    private var looks = 0
    private var upFor = 0
    private var gain = 1f
    private var gainBefore = 1f

    /** [outR] and [outI] may be [r] and [i]. */
    fun process(r: FloatArray, i: FloatArray, n: Int, outR: FloatArray, outI: FloatArray) {
        for (k in 0 until n) {
            // The sample that leaves lies between the middles of the last two looks.
            val g = gainBefore + (gain - gainBefore) * sinceLook / HOP
            val x = re[at] * g; val y = im[at] * g
            re[at] = r[k]; im[at] = i[k]
            outR[k] = x; outI[k] = y
            at = (at + 1) and (LATE - 1)
            if (++sinceLook == HOP) { sinceLook = 0; gainBefore = gain; gain = look() }
        }
    }

    /** What the last [LATE] samples are to be multiplied by. */
    private fun look(): Float {
        for (k in 0 until LATE) { val j = (at + k) and (LATE - 1); sr[k] = re[j] * window[k]; si[k] = im[j] * window[k] }
        fft.forward(sr, si)
        // Each slice's usual power is the one it is over as often as under.
        val step = 1 + maxOf(STEP, 1f / (looks + 2))
        for (q in 0 until SLICES) {
            val b = (q - SLICES / 2) and (LATE - 1)
            val p = sr[b] * sr[b] + si[b] * si[b]
            if (p == 0f) return 1f // nothing comes in
            if (looks < HOPS) usual[q] = p // silence may have filled the first
            ratio[q] = p / usual[q]
            if (p > usual[q]) usual[q] *= step else usual[q] /= step
        }
        if (looks < 1000) looks++
        // A band full of stations that start together lifts up to half of the slices: three quarters must be up.
        ratio.sort()
        val up = ratio[SLICES / 4] / QUARTER
        if (up <= LEAST) { upFor = 0; return 1f }
        // No crash lasts that long: the radio's gain went up, and the usual power is learnt anew.
        if (++upFor == LONGEST) { upFor = 0; looks = 0 }
        return 1 / up
    }

    companion object {
        /** The samples of a look, and the delay. */
        const val LATE = 64
        private const val HOPS = 2
        private const val HOP = LATE / HOPS
        /** ±3.9 kHz, which the filters before leave flat. */
        private const val SLICES = 43
        /** The usual power moves by this much a look, 16 dB a second at the most. */
        private const val STEP = 0.01f
        /** The lower quartile of a power in noise, over its median. */
        private const val QUARTER = 0.415f
        /** Noise by itself gets here twice in a thousand looks. */
        private const val LEAST = 3f
        /** Half a second. */
        private const val LONGEST = 188
    }
}
