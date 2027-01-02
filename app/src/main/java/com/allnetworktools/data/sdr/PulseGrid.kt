package com.allnetworktools.data.sdr

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * The pulses on 1090 MHz as the Mode S and the Mode A/C demodulators look for them: interleaved signed 8-bit I/Q at
 * [rate] (2 to 4 MS/s, 1090 MHz in the middle) turned into the power of a half-microsecond pulse centred on each step of
 * a grid of four steps a microsecond, whatever the rate.
 *
 * The samples of a pulse are added up before they are squared (a filter matched to the pulse): their noise averages out,
 * where the mean power of single samples keeps it all. At 4 MS/s a step is the sum of two samples; under that, where a
 * pulse covers hardly more than one and falls between them, it is worked out from eight ([PulseFilter]).
 *
 * One grid serves both demodulators: [feed] hands it a buffer, a block at a time, and calls them after each block.
 */
class PulseGrid(val rate: Double = 2_000_000.0) {
    init { require(rate in 2e6..4e6) { "$rate samples/s" } }

    /** Samples from one step to the next, and where the first step is centred. */
    private val apart = rate / STEPS_PER_S
    private val direct = apart == 1.0
    private val centre = if (direct) 0.5 else PulseFilter.CENTRE.toDouble()
    /** The pattern of the steps among the samples repeats: 1 sample makes 2 steps at 2 MS/s, 3 make 5 at 2.4. */
    private val unitSteps = (1..MAX_UNIT).first { k -> (k * apart).let { abs(it - Math.rint(it)) < 1e-9 } }
    private val unitSamples = Math.round(unitSteps * apart).toInt()
    private val filter = PulseFilter(rate, HALF_US)

    /** The samples kept, without their mean: a radio's own offset sits on 1090 MHz itself when tuned there. */
    val re = FloatArray(KEEP + BLOCK + 64)
    val im = FloatArray(re.size)
    private var samples = 0
    private var meanRe = 0f
    private var meanIm = 0f
    private var started = false

    /** The power of the pulse centred on each step there; the noise of [noise] is that of a filter of unit energy. */
    val power = FloatArray(((KEEP + BLOCK + 64) / apart).toInt() + 2 * unitSteps)
    /** Steps there, and how many came before the first of them since the start: the clock of both demodulators. */
    var size = 0
        private set
    var first = 0L
        private set

    /** The mean power of a step on noise alone, 0 until known. */
    var noise = 0f
        private set
    private val levels = FloatArray((BLOCK / apart).toInt() / STRETCH + 32)
    private var levelN = 0
    private var stretch = 0f
    private var stretchN = 0

    /** The sample [step] is centred on. */
    fun sampleAt(step: Double): Double = step * apart + centre

    /** Takes [len] bytes, calling [look] each time new steps are there; the last [KEEP] steps before them are still there. */
    fun feed(buf: ByteArray, len: Int, look: () -> Unit) {
        val n = len / 2
        var at = 0
        while (at < n) {
            val k = minOf(BLOCK, n - at)
            forget()
            take(buf, at, k)
            look()
            at += k
        }
    }

    private fun forget() {
        val units = (size - KEEP) / unitSteps
        if (units <= 0) return
        val s = units * unitSamples
        val g = units * unitSteps
        System.arraycopy(re, s, re, 0, samples - s)
        System.arraycopy(im, s, im, 0, samples - s)
        System.arraycopy(power, g, power, 0, size - g)
        samples -= s
        size -= g
        first += g
    }

    private fun take(buf: ByteArray, at: Int, n: Int) {
        var si = 0
        var sq = 0
        for (k in at until at + n) { si += buf[2 * k]; sq += buf[2 * k + 1] }
        // The mean is followed slowly: a few strong pulses in a block must not move it.
        val weight = if (started) 0.1f * n / BLOCK else 1f
        started = true
        meanRe += weight * (si.toFloat() / n - meanRe)
        meanIm += weight * (sq.toFloat() / n - meanIm)
        val a = meanRe
        val b = meanIm
        val to = samples
        for (k in 0 until n) { re[to + k] = buf[2 * (at + k)] - a; im[to + k] = buf[2 * (at + k) + 1] - b }
        samples += n
        val from = size
        if (direct) {
            size = samples - 1
            for (k in from until size) {
                val x = re[k] + re[k + 1]
                val y = im[k] + im[k + 1]
                power[k] = (x * x + y * y) * 0.5f
            }
        } else {
            size = (samples - PulseFilter.TAPS + 1).coerceAtLeast(0) / unitSamples * unitSteps
            for (q in 0 until unitSteps) filter.power(re, im, sampleAt(q.toDouble()), unitSamples, from / unitSteps, size / unitSteps, power, q, unitSteps)
        }
        listen(from)
    }

    /**
     * The noise, from the mean power of stretches of 32 µs: three tenths of the way up, which traffic does not reach, and
     * 6 % more, as the lower ones are under the mean by chance.
     */
    private fun listen(from: Int) {
        var k = from
        while (k < size) {
            val end = minOf(size, k + STRETCH - stretchN)
            stretchN += end - k
            var s = stretch
            while (k < end) s += power[k++]
            stretch = s
            if (stretchN == STRETCH) { levels[levelN++] = stretch / STRETCH; stretch = 0f; stretchN = 0 }
        }
        if (levelN < 12) return
        java.util.Arrays.sort(levels, 0, levelN)
        val v = levels[levelN * 3 / 10] * 1.06f
        levelN = 0
        noise = if (noise == 0f) v else noise + 0.3f * (v - noise)
    }

    companion object {
        private const val STEPS_PER_S = 4e6
        /** Half a microsecond, a pulse of Mode S and half of one of its bits: in seconds and in steps. */
        const val HALF_US = 0.5e-6
        const val HALF = 2
        /** A microsecond in steps. */
        const val US = 4
        private const val BLOCK = 16_384
        /** 350 µs: more than the Mode S search looks back from the first start it has left, and ahead of it. */
        const val KEEP = 350 * US
        private const val STRETCH = 32 * US
        private const val MAX_UNIT = 40
    }
}

/**
 * The filter matched to a pulse of [seconds] at [rate] samples/s, for a pulse centred anywhere between two samples: a
 * windowed sinc run over the pulse, eight taps of unit energy, worked out at 32 places from one sample to the next.
 */
class PulseFilter(rate: Double, seconds: Double) {
    private val taps = Array(PLACES + 1) { place ->
        val width = rate * seconds
        val middle = CENTRE + place.toDouble() / PLACES
        val h = DoubleArray(TAPS) { k ->
            (0 until 16).sumOf { j ->
                val u = k - (middle - width / 2 + (j + 0.5) / 16 * width)
                val w = abs(u) / (TAPS / 2.0)
                if (w >= 1) 0.0 else (if (abs(u) < 1e-9) 1.0 else sin(PI * u) / (PI * u)) * (0.5 + 0.5 * cos(PI * w))
            }
        }
        val norm = sqrt(h.sumOf { it * it })
        FloatArray(TAPS) { (h[it] / norm).toFloat() }
    }

    /** What comes out for [n] pulses [apart] samples from each other, the first centred on sample [x], into [outRe] and [outIm]. */
    fun read(re: FloatArray, im: FloatArray, x: Double, apart: Double, n: Int, outRe: FloatArray, outIm: FloatArray) {
        for (k in 0 until n) {
            val y = x + k * apart - CENTRE
            val b = floor(y).toInt()
            val h = taps[((y - b) * PLACES + 0.5).toInt()]
            var r = 0f
            var i = 0f
            for (j in 0 until TAPS) { r += h[j] * re[b + j]; i += h[j] * im[b + j] }
            outRe[k] = r
            outIm[k] = i
        }
    }

    /**
     * For [n] pulses [apart] samples from each other, the first centred on sample [x]: the share of each that the filter still
     * finds at the place of the next one, into [out].
     */
    fun leak(x: Double, apart: Double, n: Int, out: FloatArray) {
        for (k in 0 until n) {
            val y = x + k * apart
            val z = y + apart
            val b = floor(y).toInt()
            val c = floor(z).toInt()
            val g = taps[((y - b) * PLACES + 0.5).toInt()]
            val h = taps[((z - c) * PLACES + 0.5).toInt()]
            val late = c - b
            var s = 0f
            for (j in 0 until TAPS - late) s += g[j + late] * h[j]
            out[k] = s
        }
    }

    /** The power of the pulses centred [x] + k * [apart] samples in, for k from [from] until [to], into every [step]th of [out] from [q] on. */
    internal fun power(re: FloatArray, im: FloatArray, x: Double, apart: Int, from: Int, to: Int, out: FloatArray, q: Int, step: Int) {
        val y = x - CENTRE
        val b = floor(y).toInt()
        val h = taps[((y - b) * PLACES + 0.5).toInt()]
        for (k in from until to) {
            val at = k * apart + b
            var r = 0f
            var i = 0f
            for (j in 0 until TAPS) { r += h[j] * re[at + j]; i += h[j] * im[at + j] }
            out[k * step + q] = r * r + i * i
        }
    }

    companion object {
        const val TAPS = 8
        /** The tap a pulse centred on a sample falls on. */
        const val CENTRE = TAPS / 2 - 1
        private const val PLACES = 32
    }
}
