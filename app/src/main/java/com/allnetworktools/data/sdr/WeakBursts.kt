package com.allnetworktools.data.sdr

import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executor
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/*
 * Bursts too weak for the squelches of the sensor, tyre valve and remote receivers. Those listen to the power of a whole
 * channel, some 240 kHz, for signals that fill a few kHz of it. Here a running spectrum finds them: the on/off keyed ones as
 * narrow lines over the others, the frequency keyed ones as a little more power for some milliseconds. They are read by
 * OokWeak.kt, FskWeak.kt and ProtoView.kt, away from the radio's thread: one costs tens of milliseconds, more on a phone.
 */

/**
 * An on/off keyed burst brought to 0 Hz, filtered and slowed down to one sample every step of the reader, its carrier [hz]
 * from the channel's centre; [noise]: the noise's share of a sample's power before the filter and the decimation.
 */
internal class NarrowBurst(val re: FloatArray, val im: FloatArray, val n: Int, val noise: Double, val hz: Double)

/** A burst as received, with the power of each spectrum line before it ([quiet]) and the noise's power per sample. */
internal class WideBurst(val re: FloatArray, val im: FloatArray, val n: Int, val quiet: DoubleArray, val noise: Double)

/** Which narrow bursts a [BurstScan] cuts out: every [decimation]-th sample through a filter of [halfBandHz] either side. */
internal class NarrowCut(val decimation: Int, val halfBandHz: Double)

/**
 * The running spectrum of a channel of [rate] samples a second that [Decimator] made from the radio's 2 MS/s (48 taps, cut at
 * 0.06), and the bursts found in it: [onNarrow] and [onWide] get them, with the first and the last sample of the stretch they
 * were seen in, on the caller's thread.
 */
internal class BurstScan(
    private val rate: Double,
    private val cut: NarrowCut?,
    private val onNarrow: (NarrowBurst, Long, Long) -> Unit,
    private val onWide: ((WideBurst, Long, Long) -> Unit)?,
) {
    /** 1.95 kHz a line, 0.256 ms a frame whatever the rate. */
    private val size = if (rate > 300_000) 256 else 128
    private val hop = size / 2
    private val fft = Fft(size)
    private val window = FloatArray(size) { (0.5 - 0.5 * cos(2 * PI * it / size)).toFloat() }
    private val windowPower = window.sumOf { (it * it).toDouble() }
    /** What the filter ahead let through of the noise in each line (what folds back from beyond the rate included), undone. */
    private val flat = FloatArray(LINES) { b ->
        val f = (b - LINES / 2) * rate / size
        var p = 0.0
        for (fold in -2..2) p += filterPower((f + fold * rate) / RADIO_RATE)
        (1 / p).toFloat()
    }
    private val ring = if (rate > 300_000) 1 shl 20 else 1 shl 19 // 2.1 s
    private val mask = (ring - 1).toLong()
    /** The ring's first [TAPS] samples again after its end: a filter never has to turn around in the middle. */
    private val ringRe = FloatArray(ring + TAPS)
    private val ringIm = FloatArray(ring + TAPS)
    private var total = 0L
    private val fr = FloatArray(size)
    private val fi = FloatArray(size)
    private val power = FloatArray(LINES)
    private var frames = 0L

    fun feed(re: FloatArray, im: FloatArray, n: Int) {
        for (i in 0 until n) {
            val k = (total and mask).toInt()
            ringRe[k] = re[i]; ringIm[k] = im[i]
            if (k < TAPS) { ringRe[ring + k] = re[i]; ringIm[ring + k] = im[i] }
            total++
            if (total and (hop - 1).toLong() == 0L && total >= size) frame()
        }
    }

    private fun frame() {
        for (k in 0 until size) { val i = ((total - size + k) and mask).toInt(); fr[k] = ringRe[i] * window[k]; fi[k] = ringIm[i] * window[k] }
        fft.forward(fr, fi)
        for (b in 0 until LINES) { val j = (b - LINES / 2 + size) and (size - 1); power[b] = fr[j] * fr[j] + fi[j] * fi[j] + 1e-12f }
        frames++
        if (onWide != null) listenWide(onWide)
        if (cut == null) return
        for (b in 0 until LINES) part[b] += power[b] * flat[b]
        if (frames % STEP != 0L) return
        val slot = (looks % LONG).toInt()
        val gone = parts[slot]
        parts[slot] = part; part = gone; part.fill(0f)
        looks++
        if (looks >= SHORT) look(cut)
    }

    // ---------------------------------------------------------------- narrow lines

    /** Lines' powers added over [STEP] frames, the last [LONG] of these sums. */
    private val parts = Array(LONG) { FloatArray(LINES) }
    private var part = FloatArray(LINES)
    private var looks = 0L
    private val short = DoubleArray(LINES)
    private val long = DoubleArray(LINES)
    private val sorted = DoubleArray(LINES)
    private val ratio = FloatArray(LINES)
    /** How far over the noise a line stands all the time: a steady carrier, learnt when a track does not end. */
    private val steady = FloatArray(LINES) { 1f }

    /** Lines from [lo] to [hi] over the noise since the frame [start], seen first at [first] and last at [last]. */
    private class Track(val start: Long, val first: Long, var lo: Int, var hi: Int) {
        var last = 0L
        val over = DoubleArray(LINES)
        var floor = 0.0
        var looks = 0
    }
    private val tracks = ArrayList<Track>()
    /** The first sample of the narrow bursts still on, [Long.MAX_VALUE] when there is none. */
    val openFrom: Long get() { var f = Long.MAX_VALUE; for (t in tracks) f = min(f, t.first * hop); return f }

    private fun gather(into: DoubleArray, count: Int): Double {
        into.fill(0.0)
        for (c in 1..count) { val p = parts[((looks - c) % LONG).toInt()]; for (b in 0 until LINES) into[b] += p[b].toDouble() }
        into.copyInto(sorted)
        sorted.sort()
        return sorted[LINES / 2]
    }

    private fun look(cut: NarrowCut) {
        // The median line is the noise: a signal fills a few.
        val floor = gather(short, SHORT)
        for (b in 0 until LINES) ratio[b] = (short[b] / floor).toFloat()
        if (looks >= LONG) {
            // Four times longer, for what is too weak for the short look; its smaller limit brought onto the same scale.
            val f = gather(long, LONG)
            for (b in 0 until LINES) ratio[b] = max(ratio[b], 1 + ((long[b] / f).toFloat() - 1) * ((OPEN - 1) / (OPEN_LONG - 1)))
        }
        for (b in 0 until LINES) ratio[b] /= steady[b]
        var b = 0
        while (b < LINES) {
            if (ratio[b] < HOLD) { b++; continue }
            // Lines that touch, one missing allowed, are one signal.
            val lo = b
            var hi = b
            var top = 0f
            while (b < LINES && b - hi < 3) { if (ratio[b] >= HOLD) { hi = b; top = max(top, ratio[b]) }; b++ }
            var t = tracks.firstOrNull { it.lo - 2 <= hi && it.hi + 2 >= lo }
            if (t == null && top >= OPEN && tracks.size < MAX_TRACKS) {
                val span = (if (short[(lo + hi) / 2] / floor > OPEN) SHORT else LONG) * STEP
                t = Track(frames - span - STEP, frames - SHORT * STEP, lo, hi).also { tracks += it }
            }
            if (t == null) continue
            t.last = frames
            t.lo = min(t.lo, lo); t.hi = max(t.hi, hi)
            for (k in max(0, lo - 2)..min(LINES - 1, hi + 2)) t.over[k] += short[k] - floor
            t.floor += floor; t.looks++
        }
        val each = tracks.iterator()
        while (each.hasNext()) {
            val t = each.next()
            val endless = frames - t.start > MAX_FRAMES
            if (frames - t.last <= CLOSE && !endless) continue
            each.remove()
            if (endless) for (k in t.lo..t.hi) steady[k] = max(1f, (short[k] / floor).toFloat())
            narrow(t, cut)?.let { onNarrow(it, t.first * hop, t.last * hop) }
        }
        for (k in 0 until LINES) if (steady[k] > 1f) {
            val r = (short[k] / floor).toFloat()
            if (r < steady[k]) steady[k] = max(1f, steady[k] + (r - steady[k]) * 0.05f)
        }
    }

    /** 128 µs of them. */
    private val taps = (rate * 128e-6).toInt()
    private val lowPass = if (cut == null) FloatArray(0) else kaiserLowPass(taps, cut.halfBandHz / rate, 50.0)

    /** The track's burst from the ring, turned to 0 Hz by where its lines peak, then by its own carrier. */
    private fun narrow(t: Track, cut: NarrowCut): NarrowBurst? {
        var top = t.lo
        for (b in t.lo..t.hi) if (t.over[b] > t.over[top]) top = b
        val l = if (top > 0) t.over[top - 1] else 0.0
        val r = if (top < LINES - 1) t.over[top + 1] else 0.0
        val den = l - 2 * t.over[top] + r
        val line = top - LINES / 2 + if (den < 0) (0.5 * (l - r) / den).coerceIn(-0.5, 0.5) else 0.0
        val d = cut.decimation
        // A weak burst opens its track late: a little more is read before it.
        val s0 = maxOf(0L, total - ring + TAPS, (t.start - LEAD) * hop)
        val n = ((min(total, t.last * hop) - s0 - taps) / d).toInt()
        if (n < MIN_STEPS) return null
        // The filter turned onto the signal; each output is turned back afterwards.
        val w = 2 * PI * line / size
        val hr = FloatArray(taps) { (lowPass[it] * cos(w * it)).toFloat() }
        val hi = FloatArray(taps) { (-lowPass[it] * sin(w * it)).toFloat() }
        val re = FloatArray(n)
        val im = FloatArray(n)
        for (k in 0 until n) {
            val o = ((s0 + k.toLong() * d) and mask).toInt()
            var a = 0f; var b = 0f
            for (j in 0 until taps) {
                val x = ringRe[o + j]; val y = ringIm[o + j]
                a += hr[j] * x - hi[j] * y; b += hr[j] * y + hi[j] * x
            }
            re[k] = a; im[k] = b
        }
        turn(re, im, n, -w * d)
        // What is left of the carrier's frequency, from the phase's mean advance over 128 µs.
        val lag = (rate / d * 128e-6).toInt()
        var ar = 0.0; var ai = 0.0
        for (k in lag until n) { ar += re[k] * re[k - lag] + im[k] * im[k - lag]; ai += im[k] * re[k - lag] - re[k] * im[k - lag] }
        val left = atan2(ai, ar) / lag
        turn(re, im, n, -left)
        return NarrowBurst(re, im, n, t.floor / t.looks / (SHORT * STEP) / windowPower, line * rate / size + left * rate / d / (2 * PI))
    }

    /** Turns the samples by [w] more each. */
    private fun turn(re: FloatArray, im: FloatArray, n: Int, w: Double) {
        var pr = 1.0; var pi = 0.0
        val cr = cos(w); val ci = sin(w)
        for (k in 0 until n) {
            val a = re[k] * pr - im[k] * pi
            im[k] = (re[k] * pi + im[k] * pr).toFloat(); re[k] = a.toFloat()
            val q = pr * cr - pi * ci
            pi = pr * ci + pi * cr; pr = q
            if (k and 1023 == 1023) { val g = 1 / sqrt(pr * pr + pi * pi); pr *= g; pi *= g }
        }
    }

    // ---------------------------------------------------------------- more power in the whole channel

    private val sums = FloatArray(WIDE_FRAMES)
    private var floor = 0.0
    private val quiet = DoubleArray(LINES)
    private var open = false
    private var from = 0L
    private var last = 0L

    private fun listenWide(on: (WideBurst, Long, Long) -> Unit) {
        var s = 0f
        for (p in power) s += p
        sums[(frames % WIDE_FRAMES).toInt()] = s
        if (frames < WIDE_FRAMES) return
        s = 0f
        for (v in sums) s += v
        val now = (s / WIDE_FRAMES).toDouble()
        if (frames < WIDE_SETTLE) {
            floor += (now - floor) * 0.1
            for (b in 0 until LINES) quiet[b] += (power[b] - quiet[b]) * 0.03
            return
        }
        val over = now / floor - 1
        if (!open) {
            if (over > WIDE_OPEN) { open = true; from = frames - WIDE_FRAMES; last = frames }
            else if (over < WIDE_OPEN / 2) { floor += (now - floor) * 0.01; for (b in 0 until LINES) quiet[b] += (power[b] - quiet[b]) * 0.004 }
            return
        }
        if (over > WIDE_OPEN / 2) last = frames
        val endless = frames - from > WIDE_MAX
        if (frames - last <= 8 && !endless) return
        open = false
        val s0 = maxOf(0L, total - ring, (from - 2) * hop)
        val n = (min(total, last * hop) - s0).toInt()
        if (n >= 4 * size) on(
            WideBurst(
                FloatArray(n) { ringRe[((s0 + it) and mask).toInt()] }, FloatArray(n) { ringIm[((s0 + it) and mask).toInt()] }, n,
                quiet.copyOf(), floor / LINES / windowPower,
            ),
            from * hop, last * hop,
        )
        // It does not end: a louder noise, or a transmitter that stays. The floor from now on.
        if (endless) { val g = now / floor; floor = now; for (b in 0 until LINES) quiet[b] *= g }
    }

    companion object {
        private const val RADIO_RATE = 2_000_000.0
        /** Spectrum lines kept: ±110 kHz. */
        const val LINES = 112
        /** Frames between two looks (4.1 ms), and the looks a short and a long sum hold: 33 and 131 ms. */
        private const val STEP = 16
        private const val SHORT = 8
        private const val LONG = 32
        /** How far over the median a line opens a track, in a short and in a long sum, and holds it: noise opens one every two minutes or so. */
        private const val OPEN = 1.55f
        private const val OPEN_LONG = 1.26f
        private const val HOLD = 1.3f
        /** Frames after the last look over [HOLD] that end a track (12 ms), and the longest one (1.6 s). */
        private const val CLOSE = 48L
        private const val MAX_FRAMES = 6400L
        private const val MAX_TRACKS = 8
        private const val LEAD = 32L
        private const val TAPS = 64
        private const val MIN_STEPS = 1000
        /** Frames the channel's power is added up over (4.1 ms), and how far over its floor it opens a burst: 50 dB-Hz adds 42 %. */
        private const val WIDE_FRAMES = 16
        private const val WIDE_OPEN = 0.18
        /** Frames the floor is first learnt over (51 ms), and the longest burst (230 ms). */
        private const val WIDE_SETTLE = 200L
        private const val WIDE_MAX = 900L

        /** The power [Decimator]'s filter ahead (48 taps, cut at 0.06 of the radio's rate) lets through at [f] of that rate. */
        private fun filterPower(f: Double): Double {
            var re = 0.0; var im = 0.0; var sum = 0.0
            for (i in 0 until 48) {
                val m = i - 23.5
                val h = sin(2 * PI * 0.06 * m) / (PI * m) * (0.42 - 0.5 * cos(2 * PI * i / 47) + 0.08 * cos(4 * PI * i / 47))
                sum += h; re += h * cos(2 * PI * f * i); im += h * sin(2 * PI * f * i)
            }
            return (re * re + im * im) / (sum * sum)
        }
    }
}

/**
 * Keeps weak bursts out of the ordinary receiver's way and reads them on [executor]. A burst waits until that receiver is
 * done with the same moment, and is dropped when it read something there; the readings come back to [give] on the caller's
 * thread, at the end of a [turn].
 */
internal class WeakReads<T>(private val executor: Executor, private val give: (T) -> Unit) {
    private class Held<T>(val from: Long, val to: Long, val otherwise: List<T>, val read: () -> List<T>)
    private val held = ArrayList<Held<T>>()
    private val reading = AtomicInteger()
    private val done = ConcurrentLinkedQueue<T>()
    /** The last stretches the ordinary receiver dealt with, first and last sample in turn. */
    private val dealt = LongArray(2 * 16) { -1 }
    private var dealtAt = 0

    /** The ordinary receiver read the samples [from] to [to], or heard them so well that it could have: nothing is left there for a weak reader. */
    fun dealtWith(from: Long, to: Long) { dealt[dealtAt] = from; dealt[dealtAt + 1] = to; dealtAt = (dealtAt + 2) % dealt.size }

    /** A burst seen from [from] to [to], and what to give if nothing is read from it; the newest are not read when the reader cannot keep up. */
    fun offer(from: Long, to: Long, otherwise: List<T> = emptyList(), read: () -> List<T>) {
        if (held.size + reading.get() < QUEUE) held += Held(from, to, otherwise, read) else done.addAll(otherwise)
    }

    /** [busyFrom]: where the burst began that the ordinary receiver is still in, [Long.MAX_VALUE] when in none. */
    fun turn(busyFrom: Long) {
        var i = 0
        while (i < held.size) {
            val h = held[i]
            if (h.to >= busyFrom) { i++; continue }
            held.removeAt(i)
            if ((0 until dealt.size step 2).any { dealt[it] in 0..h.to && dealt[it + 1] >= h.from }) { done.addAll(h.otherwise); continue }
            reading.incrementAndGet()
            executor.execute {
                // A frame that trips a reader loses that burst, never the app: nothing above this thread would catch it.
                val got = try { h.read() } catch (e: Throwable) { DebugLogSafe.e("SDR", "a weak burst could not be read: $e"); emptyList() }
                done.addAll(got.ifEmpty { h.otherwise })
                reading.decrementAndGet()
            }
        }
        while (true) give(done.poll() ?: return)
    }

    companion object {
        private const val QUEUE = 4

        /** One thread of low priority that ends by itself when nothing was heard for a while. */
        fun thread(name: String): Executor =
            ThreadPoolExecutor(1, 1, 10, TimeUnit.SECONDS, LinkedBlockingQueue()) { r -> Thread(r, name).apply { isDaemon = true; priority = Thread.MIN_PRIORITY } }.apply { allowCoreThreadTimeOut(true) }
    }
}
