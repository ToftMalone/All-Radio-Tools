package com.allnetworktools.data.sdr

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/*
 * Weak frequency keyed bursts of sensors and tyre valves. A discriminator hears the noise of the whole channel, and lengths
 * between its crossings say nothing any more when noise makes some. Here the two tones come from the burst's own spectrum and
 * each bit from the two tones' energies over the whole of it, on a clock found over the whole burst.
 */

/** A burst's [bits] (1: the upper tone) of [us] microseconds; [soft]: how much louder the upper tone was; [quality]: how well the bits stand apart. */
internal class FskBits(val bits: ByteArray, val soft: FloatArray, val us: Double, val quality: Float)

/** Reads [WideBurst]s at [rate] samples a second. [lengths]: the bit lengths there are, shortest and longest in µs. Not for two threads at once. */
internal class FskWeak(private val rate: Double, private val lengths: List<ClosedFloatingPointRange<Double>>) {
    private val size = if (rate > 300_000) 256 else 128
    private val fft = Fft(size)
    private val window = FloatArray(size) { (0.5 - 0.5 * cos(2 * PI * it / size)).toFloat() }
    private val line = rate / size
    /** How far each line of the burst's spectrum stands over the noise. */
    private val over = DoubleArray(LINES)
    /** Running sums of the burst turned by each tone: what a tone gives over any stretch is the difference of two. */
    private class Tone(n: Int) {
        val re = DoubleArray(n + 1); val im = DoubleArray(n + 1)
        fun of(c: DoubleArray, t: Double): Double { val i = t.toInt(); return c[i] + (c[i + 1] - c[i]) * (t - i) }
        fun loud(a: Double, b: Double): Double { val x = of(re, b) - of(re, a); val y = of(im, b) - of(im, a); return sqrt(x * x + y * y) }
    }

    /** The burst's bits at every length that fits about as well as the best, best first; none when it has no two tones. */
    fun read(b: WideBurst): List<FskBits> {
        val fr = FloatArray(size); val fi = FloatArray(size)
        over.fill(0.0)
        val count = (b.n - size) / (size / 2) + 1
        for (c in 0 until count) {
            val o = c * size / 2
            for (k in 0 until size) { fr[k] = b.re[o + k] * window[k]; fi[k] = b.im[o + k] * window[k] }
            fft.forward(fr, fi)
            for (l in 0 until LINES) { val j = (l - LINES / 2 + size) and (size - 1); over[l] += (fr[j] * fr[j] + fi[j] * fi[j]).toDouble() }
        }
        for (l in 0 until LINES) over[l] = over[l] / count / b.quiet[l] - 1
        val up = Tone(b.n); val down = Tone(b.n)
        val found = lengths.mapNotNull { read(b, it.start, it.endInclusive, up, down) }.sortedByDescending { it.quality }
        return found.filter { it.quality > 0.7f * found[0].quality }
    }

    private fun turn(b: WideBurst, w: Double, t: Tone) {
        var x = 0.0; var y = 0.0
        var pr = 1.0; var pi = 0.0
        val cr = cos(w); val ci = -sin(w)
        for (k in 0 until b.n) {
            x += b.re[k] * pr - b.im[k] * pi; y += b.re[k] * pi + b.im[k] * pr
            t.re[k + 1] = x; t.im[k + 1] = y
            val q = pr * cr - pi * ci
            pi = pr * ci + pi * cr; pr = q
            if (k and 1023 == 1023) { val g = 1 / sqrt(pr * pr + pi * pi); pr *= g; pi *= g }
        }
    }

    /** A clock: a bit's start and length in samples, and how far apart the two tones stand on it. */
    private class Clock(val at: Double, val length: Double, val fit: Double)

    /** The clock with a bit of [length] starting [at], over [count] bits around it. */
    private fun clock(at: Double, length: Double, count: Int, n: Int, up: Tone, down: Tone): Clock {
        var s = 0.0
        for (i in max(-(count / 2), ceil((1 - at) / length).toInt()) until min(count - count / 2, ((n - 1 - length - at) / length).toInt())) {
            val a = at + i * length
            val d = up.loud(a, a + length) - down.loud(a, a + length)
            s += d * d
        }
        return Clock(at, length, s / length)
    }

    /** The burst in bits of [lo] to [hi] µs; null when it has no two tones, or too few bits. */
    private fun read(b: WideBurst, lo: Double, hi: Double, up: Tone, down: Tone): FskBits? {
        val us = sqrt(lo * hi)
        val n = b.n
        // The loudest place for a lobe as wide as the bit rate, and the loudest a usual distance away.
        val half = max(1, (0.5e6 / us / line).roundToInt())
        fun lobe(at: Int, of: (Int, Double) -> Double): Double { var s = 0.0; for (i in -half..half) if (at + i in 0 until LINES) s += of(i, over[at + i]); return s }
        val lobes = DoubleArray(LINES) { l -> lobe(l) { _, v -> v } }
        val one = lobes.indices.maxBy { lobes[it] }
        val apart = max(2, (0.8e6 / us / line).roundToInt())
        val two = lobes.indices.filter { abs(it - one) >= apart && abs(it - one) * line < 150_000 }.maxByOrNull { lobes[it] } ?: return null
        if (lobes[two] < 0.25 * lobes[one]) return null
        fun centre(l: Int): Double { val s = lobe(l) { _, v -> max(0.0, v) }; return (l - LINES / 2 + if (s > 0) lobe(l) { i, v -> max(0.0, v) * i } / s else 0.0) * 2 * PI / size }
        var upper = centre(max(one, two))
        var lower = centre(min(one, two))
        val whole = (n / (us * rate / 1e6)).toInt()
        if (whole < MIN_BITS) return null
        var best = Clock(0.0, 0.0, 0.0)
        for (pass in 0..1) {
            turn(b, upper, up); turn(b, lower, down)
            // Few bits in the burst's middle first, every length and start; then more bits, around the best of them.
            var count = min(64, whole)
            var tries = ArrayList<Clock>()
            if (pass == 0) {
                var t = lo * rate / 1e6
                while (t <= hi * rate / 1e6) {
                    for (f in 0 until 10) tries += clock(n / 2 + f * t / 10, t, count, n, up, down)
                    t *= 1 + 0.3 / count
                }
            } else tries += best
            while (true) {
                tries.sortByDescending { it.fit }
                val kept = ArrayList<Clock>()
                for (x in tries) {
                    if (kept.none { abs(it.length / x.length - 1) * count < 0.5 && abs(it.at - x.at) < 0.25 * x.length }) kept += x
                    if (kept.size == if (count < 200) 6 else 2) break
                }
                best = kept[0]
                if (count >= whole) break
                count = min(whole, count * 3)
                tries = ArrayList()
                for (x in kept) for (e in -4..4) for (f in -1..1) { val t = x.length * (1 + e * 0.25 / count); tries += clock(x.at + f * 0.06 * t, t, count, n, up, down) }
            }
            if (pass == 1) break
            // Each tone's own frequency, from how far its phase turns between the two halves of its bits; then the clock once more.
            val t = best.length
            var ar1 = 0.0; var ai1 = 0.0; var ar0 = 0.0; var ai0 = 0.0
            for (i in firstBit(best) until endBit(best, n)) {
                val a = best.at + i * t; val m = a + t / 2; val e = a + t
                val high = up.loud(a, e) > down.loud(a, e)
                val c = if (high) up else down
                val x0 = c.of(c.re, m) - c.of(c.re, a); val y0 = c.of(c.im, m) - c.of(c.im, a)
                val x1 = c.of(c.re, e) - c.of(c.re, m); val y1 = c.of(c.im, e) - c.of(c.im, m)
                val r = x1 * x0 + y1 * y0; val q = y1 * x0 - x1 * y0
                if (high) { ar1 += r; ai1 += q } else { ar0 += r; ai0 += q }
            }
            upper += atan2(ai1, ar1) / (t / 2); lower += atan2(ai0, ar0) / (t / 2)
        }
        val t = best.length
        val i0 = firstBit(best)
        val k = endBit(best, n) - i0
        if (k < MIN_BITS) return null
        val noise = b.noise * t
        val soft = FloatArray(k); val loud = FloatArray(k)
        for (i in 0 until k) {
            val a = best.at + (i0 + i) * t
            val u = up.loud(a, a + t); val d = down.loud(a, a + t)
            soft[i] = ((u - d) / sqrt(noise)).toFloat()
            loud[i] = (max(u * u, d * d) / noise).toFloat()
        }
        // The burst's own ends, the stretch where the louder tone stands over the noise: a bit too many at either end and some
        // stations are taken for another model (the louder of two tones of noise alone is 1.5 on average).
        val cut = 1.5f + 0.4f * max(0f, loud.sortedArray()[k * 3 / 4] - 1.5f)
        var run = 0f; var from = 0; var top = 0f; var first = 0; var end = k
        for (i in 0 until k) { run += loud[i] - cut; if (run <= 0) { run = 0f; from = i + 1 } else if (run > top) { top = run; first = from; end = i + 1 } }
        if (end - first < MIN_BITS) return null
        var q = 0f
        for (i in first until end) q += abs(soft[i])
        return FskBits(ByteArray(end - first) { if (soft[first + it] > 0) 1 else 0 }, soft.copyOfRange(first, end), t * 1e6 / rate, q / sqrt((end - first).toFloat()))
    }

    private fun firstBit(c: Clock) = ceil((1 - c.at) / c.length).toInt()
    private fun endBit(c: Clock, n: Int) = ((n - 1 - c.length - c.at) / c.length).toInt()

    private companion object {
        const val LINES = BurstScan.LINES
        const val MIN_BITS = 40
    }
}
