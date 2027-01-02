package com.allnetworktools.data.sdr

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Averaged power spectrum of HackRF I/Q bytes: Blackman-Harris window, DC removed, FFT-shifted so bin 0 is the
 * lowest frequency, in dBFS (a full-scale tone reads 0 dB).
 */
class SpectrumAnalyzer(val size: Int) {
    private val fft = Fft(size)
    private val window = blackmanHarris(size)
    private val gain = window.sumOf { it.toDouble() }.let { it * it }
    private val re = FloatArray(size)
    private val im = FloatArray(size)
    private val acc = DoubleArray(size)
    var blocks = 0
        private set

    /** Adds up to [maxBlocks] FFTs taken across the buffer, half-overlapping when that many are asked for. */
    fun accumulate(buf: ByteArray, len: Int, maxBlocks: Int = 4) {
        val samples = len / 2
        if (samples < size) return
        val count = minOf(maxBlocks, 2 * samples / size - 1)
        val stride = if (count > 1) (samples - size) / (count - 1) else 0
        for (b in 0 until count) {
            val off = 2 * b * stride
            var mr = 0f
            var mi = 0f
            for (i in 0 until size) { mr += buf[off + 2 * i]; mi += buf[off + 2 * i + 1] }
            mr /= size; mi /= size
            for (i in 0 until size) {
                re[i] = (buf[off + 2 * i] - mr) / 128f * window[i]
                im[i] = (buf[off + 2 * i + 1] - mi) / 128f * window[i]
            }
            fft.forward(re, im)
            for (k in 0 until size) acc[k] += re[k].toDouble() * re[k] + im[k].toDouble() * im[k]
            blocks++
        }
    }

    /** The averaged spectrum since the last call, in dBFS, lowest frequency first; then starts a new average. */
    fun frame(): FloatArray? {
        if (blocks == 0) return null
        val half = size / 2
        val out = FloatArray(size) { i ->
            val k = (i + half) % size
            (10 * log10((acc[k] / blocks / gain).coerceAtLeast(1e-14))).toFloat()
        }
        acc.fill(0.0)
        blocks = 0
        return out
    }
}

private fun blackmanHarris(size: Int) = FloatArray(size) { i ->
    val x = 2 * PI * i / (size - 1)
    (0.35875 - 0.48829 * cos(x) + 0.14128 * cos(2 * x) - 0.01168 * cos(3 * x)).toFloat()
}

/**
 * The spectrum the analyser and Listen draw: as [SpectrumAnalyzer]'s, in the same units and with the same [points], but from
 * bins [FINER] times narrower and from as much of the signal as the phone can go through. A point is the strongest of its bins, so a
 * carrier keeps its level while the noise around it goes down with the width of a bin. A burst shorter than a row is not
 * averaged away either: a bin one group of FFTs of which stands out of the noise and of the rest of the row shows that group.
 */
class RowSpectrum(val points: Int) {
    /** At most 16 384: zoomed in further, a point has fewer bins. */
    val size = maxOf(points, minOf(LARGEST, FINER * points))
    private val fft = PowerFft(size)
    private val window = blackmanHarris(size).also { w -> for (i in w.indices) w[i] /= 128f }
    private val gain = window.sumOf { 128.0 * it }.let { (it * it).toFloat() }
    private val re = FloatArray(size)
    private val im = FloatArray(size)
    private val part = FloatArray(size)
    private val sum = FloatArray(size)
    private val best = FloatArray(size)
    /** Where each bin is in [sum], the lowest frequency first. */
    private val place = IntArray(size).also { at -> for (p in 0 until size) at[(fft.bin[p] + size / 2) % size] = p }
    private var blocks = 0
    /** The FFTs of the smallest group in [best]; 0 without any. */
    private var group = 0

    /** How many FFTs of a transfer of [samples] to take for [share] of it: never less of it than the 4 · [points] that always were. */
    fun count(samples: Int, share: Double): Int =
        (samples * share / size + 0.01).toInt().coerceAtLeast((4 * points + size - 1) / size).coerceAtMost(maxOf(1, samples / size))

    /** How many it takes to go through all of them, half overlapping. */
    fun countAll(samples: Int): Int = maxOf(1, 2 * samples / size - 1)

    /** Adds [count] FFTs spread evenly over the buffer. [bursts]: looks for what is shorter than the row too. */
    fun accumulate(buf: ByteArray, len: Int, count: Int, bursts: Boolean = true) {
        val samples = len / 2
        if (samples < size || count < 1) return
        val stride = if (count > 1) (samples - size) / (count - 1) else 0
        var inPart = 0
        for (b in 0 until count) {
            val off = 2 * b * stride
            var sr = 0
            var si = 0
            for (i in 0 until size) { sr += buf[off + 2 * i]; si += buf[off + 2 * i + 1] }
            val mr = sr.toFloat() / size
            val mi = si.toFloat() / size
            for (i in 0 until size) {
                re[i] = (buf[off + 2 * i] - mr) * window[i]
                im[i] = (buf[off + 2 * i + 1] - mi) * window[i]
            }
            if (!bursts) { fft.add(re, im, sum); continue }
            fft.add(re, im, part)
            inPart++
            // The FFTs left over at the end go with the last group.
            if (b == count - 1 || inPart == GROUP && count - 1 - b >= GROUP) { close(inPart); inPart = 0 }
        }
        blocks += count
    }

    private fun close(n: Int) {
        val one = 1f / n
        for (k in 0 until size) {
            val p = part[k]
            sum[k] += p
            if (p * one > best[k]) best[k] = p * one
        }
        part.fill(0f)
        group = if (group == 0) n else minOf(group, n)
    }

    /** The row since the last call: [points] levels in dBFS, lowest frequency first; then starts a new one. */
    fun frame(): FloatArray? {
        if (blocks == 0) return null
        for (k in 0 until size) sum[k] /= blocks
        if (group in 1 until blocks) {
            part.also { sum.copyInto(it) }.sort()
            val floor = part[size / 2] / noiseMedian(blocks.toDouble())
            part.fill(0f)
            val top = noiseTop(group.toDouble(), BURST_SIGMAS)
            for (k in 0 until size) if (standsAlone(best[k], sum[k], group, blocks, floor, top)) sum[k] = best[k]
        }
        val per = size / points
        val out = FloatArray(points) { p ->
            var m = 0f
            // The bins on both sides of the point's own frequency.
            for (i in p * per - per / 2 until p * per - per / 2 + per) { val v = sum[place[(i + size) % size]]; if (v > m) m = v }
            decibels(m / gain)
        }
        sum.fill(0f)
        best.fill(0f)
        blocks = 0
        group = 0
        return out
    }

    private companion object {
        const val FINER = 4
        const val LARGEST = 16_384
        /** FFTs to a group: 8 ms at 2 MS/s. */
        const val GROUP = 4
        /** How far a burst stands over the noise, in its own spread: one false one in a thousand rows of noise (calculated). */
        const val BURST_SIGMAS = 5.5
    }
}

/**
 * Whether the strongest part of a sum ([best], the mean of [one] FFTs) is something short: [top] times over the [floor] and over
 * what the rest of the [n] FFTs, of mean [mean], holds. What goes on all the time, however uneven, keeps its mean.
 */
internal fun standsAlone(best: Float, mean: Float, one: Int, n: Int, floor: Float, top: Float): Boolean =
    best > top * floor && n > one && best * (n - one) > top * (mean * n - best * one)

/**
 * FFT for spectra alone: only the power of each bin is wanted, added to a sum. Four branches at a time, and the bins left in the
 * order the last stage gives them ([bin] tells which is where): nothing is put back in order but once a row. Half the time
 * of [Fft] for the same powers.
 */
internal class PowerFft(val n: Int) {
    /** The bin (0: the middle frequency, then up, the negative ones last) whose power is at each place of the sums. */
    val bin = IntArray(n)
    /** The turns of every stage but the last ones, one after the other as they are used: w, w², w³, real then imaginary. */
    private val turns: FloatArray

    init {
        require(n >= 4 && n and (n - 1) == 0) { "FFT size must be a power of two" }
        var total = 0
        var len = n
        while (len > 4) { total += 6 * (len / 4); len /= 4 }
        turns = FloatArray(total)
        var at = 0
        len = n
        while (len > 4) {
            for (j in 0 until len / 4) for (m in 1..3) {
                turns[at++] = cos(2 * PI * m * j / len).toFloat()
                turns[at++] = -sin(2 * PI * m * j / len).toFloat()
            }
            len /= 4
        }
        place(0, n, 0, 1)
    }

    private fun place(at: Int, len: Int, first: Int, step: Int) {
        if (len == 1) { bin[at] = first; return }
        val ways = if (len == 2) 2 else 4
        for (w in 0 until ways) place(at + w * (len / ways), len / ways, first + w * step, step * ways)
    }

    /** Transforms [re] and [im] (left changed) and adds the power of each bin to [sum], in the order of [bin]. */
    fun add(re: FloatArray, im: FloatArray, sum: FloatArray) {
        var len = n
        var table = 0
        while (len > 4) {
            val q = len / 4
            var start = 0
            while (start < n) {
                var t = table
                for (a in start until start + q) {
                    val b = a + q; val c = b + q; val d = c + q
                    val acR = re[a] + re[c]; val acI = im[a] + im[c]
                    val amR = re[a] - re[c]; val amI = im[a] - im[c]
                    val bdR = re[b] + re[d]; val bdI = im[b] + im[d]
                    val bmR = re[b] - re[d]; val bmI = im[b] - im[d]
                    re[a] = acR + bdR; im[a] = acI + bdI
                    val r1 = amR + bmI; val i1 = amI - bmR
                    val r2 = acR - bdR; val i2 = acI - bdI
                    val r3 = amR - bmI; val i3 = amI + bmR
                    re[b] = r1 * turns[t] - i1 * turns[t + 1]; im[b] = r1 * turns[t + 1] + i1 * turns[t]
                    re[c] = r2 * turns[t + 2] - i2 * turns[t + 3]; im[c] = r2 * turns[t + 3] + i2 * turns[t + 2]
                    re[d] = r3 * turns[t + 4] - i3 * turns[t + 5]; im[d] = r3 * turns[t + 5] + i3 * turns[t + 4]
                    t += 6
                }
                start += len
            }
            table += 6 * q
            len = q
        }
        if (len == 4) for (a in 0 until n step 4) {
            val acR = re[a] + re[a + 2]; val acI = im[a] + im[a + 2]
            val amR = re[a] - re[a + 2]; val amI = im[a] - im[a + 2]
            val bdR = re[a + 1] + re[a + 3]; val bdI = im[a + 1] + im[a + 3]
            val bmR = re[a + 1] - re[a + 3]; val bmI = im[a + 1] - im[a + 3]
            sum[a] += square(acR + bdR, acI + bdI)
            sum[a + 1] += square(amR + bmI, amI - bmR)
            sum[a + 2] += square(acR - bdR, acI - bdI)
            sum[a + 3] += square(amR - bmI, amI + bmR)
        } else for (a in 0 until n step 2) {
            sum[a] += square(re[a] + re[a + 1], im[a] + im[a + 1])
            sum[a + 1] += square(re[a] - re[a + 1], im[a] - im[a + 1])
        }
    }

    private fun square(r: Float, i: Float): Float = r * r + i * i
}

/**
 * How far over its own mean the power of noise averaged over [looks] FFTs goes with a chance of [sigmas] (Wilson and Hilferty:
 * the cube root of such a mean is as good as Gaussian).
 */
internal fun noiseTop(looks: Double, sigmas: Double): Float {
    val a = 1 / (9 * looks)
    return (1 - a + sigmas * sqrt(a)).pow(3).toFloat()
}

/** The median of that power over its mean: a little under 1, and most of all for few looks. */
internal fun noiseMedian(looks: Double): Float = noiseTop(looks, 0.0)

/** [power] in dB, 0.01 dB near: a tenth of the time of log10, for the hundreds of thousands of bins drawn each second. */
internal fun decibels(power: Float): Float {
    val bits = maxOf(power, 1e-14f).toRawBits()
    val m = Float.fromBits((bits and 0x7FFFFF) or 0x3F800000)
    // log2 of 1..2 by a polynomial, the exponent beside.
    val log2 = (bits ushr 23) - 127 + ((((-0.080011f * m + 0.635511f) * m - 2.099402f) * m + 4.049617f) * m - 2.505615f)
    return 3.0103f * log2
}

/**
 * How much of the drawing a phone can follow: [cut] says how many times to halve the FFTs taken, so that a slow phone draws a
 * little less finely instead of lagging. One more when a second of signal takes over 0.6 s to go through; one less after five
 * seconds in a row where three times the drawing would still fit in that (from one FFT back to three, at the most), so that it
 * does not go back and forth.
 */
internal class DrawingPace(private val most: Int) {
    var cut = 0
        private set
    private var drawNs = 0L
    private var restNs = 0L
    private var signalNs = 0.0
    private var easy = 0

    /** [samples] at [rate] took [draw] ns to draw, and [rest] ns for what else the same thread does with them (the sound). */
    fun spent(draw: Long, samples: Int, rate: Int, rest: Long = 0) {
        drawNs += draw
        restNs += rest
        signalNs += samples * 1e9 / rate
        if (signalNs < 1e9) return
        val load = (drawNs + restNs) / signalNs
        easy = if ((3 * drawNs + restNs) / signalNs < 0.6) easy + 1 else 0
        drawNs = 0
        restNs = 0
        signalNs = 0.0
        if (load > 0.6) cut = minOf(most, cut + 1)
        else if (easy >= 5) { cut = maxOf(0, cut - 1); easy = 0 }
    }
}

/** The strongest line of a spectrum, without the radio's own DC spike. */
object SpectrumPeak {
    /**
     * The strongest bin of [db] (lowest frequency first, centred on the tuned frequency). The radio's own DC spike (the
     * offset of its converter, the local oscillator leaking in) is a line at most 3 bins wide on the very centre: in a
     * quiet span it was the "peak" shown. It is left out when it stands 6 dB over the bins 5 away on both sides; a wide
     * signal over the centre is kept. [dc]: the bin the radio itself is tuned to, when the view is centred elsewhere.
     */
    fun index(db: FloatArray, dc: Int = db.size / 2): Int? {
        if (db.isEmpty()) return null
        val n = db.size
        val c = dc
        val lo = (c - 3).coerceAtLeast(0)
        val hi = (c + 2).coerceAtMost(n - 1)
        var top = Float.NEGATIVE_INFINITY
        for (i in lo..hi) if (db[i] > top) top = db[i]
        val left = c - 6
        val right = c + 5
        val spike = n >= 16 && left >= 0 && right < n && top - db[left] >= 6 && top - db[right] >= 6
        var best = -1
        for (i in 0 until n) {
            if (spike && i in lo..hi) continue
            if (best < 0 || db[i] > db[best]) best = i
        }
        return if (best < 0) null else best
    }
}
