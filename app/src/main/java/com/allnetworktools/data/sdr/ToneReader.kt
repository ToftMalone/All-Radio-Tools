package com.allnetworktools.data.sdr

import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Weak bursts of [ToneModem] tones in a channel at 500 kS/s, beside a receiver with an FM discriminator: the bursts are found by their power,
 * and the ones that receiver said nothing of are read bit by bit as what they are on the air ([ToneBurst]), which takes about 10 dB less.
 *
 * [decode] turns a burst read into messages; [give] gets them on the thread of [feed], like the other receiver's. The reading itself takes
 * some 20 ms a burst of a second on a computer, several times that on a phone: [background] has it done on a thread of its own, its
 * messages then coming with a later [feed].
 */
internal class ToneReader<T : Any>(
    modem: ToneModem,
    /** How far off tune a sender may be heard, Hz. */
    searchHz: Double,
    private val background: Boolean,
    private val decode: (ToneBurst) -> List<T>,
    private val same: (T, T) -> Boolean,
    private val give: (T) -> Unit,
) {
    private class Heard<T>(val what: T, val from: Long, val to: Long)

    private val channel = FloatDecimator(10, 18_000.0 / 500_000, 128)
    private val band = FloatDecimator(2, (searchHz + SIDE) / ToneBurst.WIDE, 40)
    private val re = FloatArray(PIECE); private val im = FloatArray(PIECE)
    private val bre = FloatArray(PIECE / 2 + 1); private val bim = FloatArray(PIECE / 2 + 1)
    /** The last seconds of the channel, at [ToneBurst.WIDE]. */
    private val ringRe = FloatArray(RING); private val ringIm = FloatArray(RING)
    private var n = 0L

    // The power of the band a signal may fill, in blocks of 5 ms, and the noise's.
    private val powers = FloatArray(BLOCKS)
    private var blocks = 0L
    private var sum = 0.0
    private var inBlock = 0
    private var floor = 0.0
    private var open = -1L
    private var parts = 0

    private val burst = ToneBurst(modem, searchHz, (LONGEST + 20) * BLOCK / ToneBurst.WIDE)
    private val narrowing = ToneBurst.NARROW / (searchHz + SIDE)
    /** What was handed over lately by either receiver, and where the other one last spoke. */
    private val recent = ArrayDeque<Heard<T>>()
    private var heardAt = -1L
    private val found = ConcurrentLinkedQueue<Heard<T>>()
    @Volatile private var busy = false
    /** One thread at most, which ends by itself when no burst comes: nothing to close. */
    private val worker = if (!background) null else ThreadPoolExecutor(1, 1, 5, TimeUnit.SECONDS, LinkedBlockingQueue()) { r ->
        Thread(r, "sdr-tones").apply { isDaemon = true; priority = Thread.MIN_PRIORITY }
    }.apply { allowCoreThreadTimeOut(true) }

    /** A message the other receiver gave, out of the samples that [feed] is about to get. */
    fun heard(what: T) { heardAt = n; recent.addLast(Heard(what, n, n)) }

    /** Samples at 500 kS/s centred on the channel. */
    fun feed(xr: FloatArray, xi: FloatArray, count: Int) {
        val m = channel.process(xr, xi, count, re, im)
        for (i in 0 until m) { val p = ((n + i) and RING_MASK).toInt(); ringRe[p] = re[i]; ringIm[p] = im[i] }
        val q = band.process(re, im, m, bre, bim)
        val end = n + m
        for (i in 0 until q) {
            sum += bre[i] * bre[i] + bim[i] * bim[i]
            if (++inBlock == BLOCK / 2) { inBlock = 0; n = end - 2L * (q - 1 - i); block((sum / (BLOCK / 2)).toFloat()); sum = 0.0 }
        }
        n = end
        while (true) give(found.poll() ?: break)
        while (recent.isNotEmpty() && n - recent.first().to > RING) recent.removeFirst()
    }

    private fun give(h: Heard<T>) {
        if (recent.any { it.to >= h.from && it.from <= h.to && same(it.what, h.what) }) return
        recent.addLast(h)
        give(h.what)
    }

    /** The mean power of the [MEAN] blocks before block [end]. */
    private fun mean(end: Long): Double { var s = 0.0; for (k in 1..MEAN) s += powers[((end - k) and BLOCK_MASK).toInt()]; return s / MEAN }

    private fun block(p: Float) {
        powers[(blocks and BLOCK_MASK).toInt()] = p
        blocks++
        if (blocks < MEAN) return
        val m = mean(blocks)
        if (floor == 0.0) { floor = m; return }
        if (open < 0) {
            if (m > OPEN * floor) { open = blocks - MEAN - 4; parts = 0 }
            // The oldest block seen, so that a burst's first ones stay out of the floor.
            else floor += (powers[((blocks - MEAN) and BLOCK_MASK).toInt()] - floor) * 0.02
            return
        }
        if (m < CLOSE * floor) { close(open, blocks); open = -1 }
        else if (blocks - open >= LONGEST) {
            close(open, blocks)
            // Longer than any frame: a sender that goes on is read in pieces that overlap, whatever gives nothing for two of them is the new noise.
            val none = recent.none { it.to >= n - 2L * LONGEST * BLOCK }
            if (++parts >= 2 && none) { floor = (open + MEAN..blocks step 4).minOf { mean(it) }; open = -1 } else open = blocks - OVERLAP
        }
    }

    /** Has the burst in blocks [a] to [b] read, cut where its power stands half way up. */
    private fun close(a: Long, b: Long) {
        fun power(k: Long): Float { var s = 0f; for (j in 0 until 4) s += powers[((k + j) and BLOCK_MASK).toInt()]; return s / 4 }
        val steps = FloatArray((b - a - 4).toInt()) { power(a + it) }
        val half = (floor + steps.sorted()[steps.size * 2 / 3]) / 2
        // One block more before it and two after: a call's last symbols tell where it stops.
        val first = a + max(0, steps.indexOfFirst { it >= half } - 1)
        val last = min(b, a + steps.indexOfLast { it >= half } + 4 + 2)
        if (last - first < SHORTEST || busy) return
        // One message of the other receiver's is enough for the burst to be left alone; in what the piece before held too, it does not count.
        val from = n - (blocks - first) * BLOCK
        val to = n - (blocks - last) * BLOCK
        if (heardAt >= from + (if (parts > 0) OVERLAP * BLOCK else 0)) return
        busy = true
        val count = (to - from).toInt()
        for (i in 0 until count) { val p = ((from + i) and RING_MASK).toInt(); burst.re[i] = ringRe[p]; burst.im[i] = ringIm[p] }
        val noise = floor * narrowing
        if (worker == null) read(count, noise, from, to)
        else worker.execute { try { read(count, noise, from, to) } catch (e: Exception) { DebugLogSafe.e("SDR", "tones: $e") } }
    }

    private fun read(count: Int, noise: Double, from: Long, to: Long) {
        try { burst.read(count, noise); for (t in decode(burst)) found.add(Heard(t, from, to)) } finally { busy = false }
    }

    private companion object {
        /** The most samples a [feed] brings, once at [ToneBurst.WIDE]. */
        const val PIECE = 8192
        const val RING = 1 shl 18
        const val RING_MASK = RING - 1L
        /** A block of power: 5 ms. */
        const val BLOCK = 250
        const val BLOCKS = 1024
        const val BLOCK_MASK = BLOCKS - 1L
        /** Half the width of what is sent, Hz: with the search, the band whose power tells of a burst. */
        const val SIDE = 4_000.0
        /** 80 ms: noise's mean wanders by 2.8 % over 16 kHz, a burst of 35 dB-Hz adds 20 %. */
        const val MEAN = 16
        const val OPEN = 1.12
        const val CLOSE = 1.06
        /** In blocks: from a frame of a few words, 0.2 s, to the longest of AX.25, 2.5 s, with room. */
        const val SHORTEST = 38L
        const val LONGEST = 800L
        const val OVERLAP = 200L
    }
}

/** One burst of [ToneModem] tones: its carrier, its clock, its tones and their deviations are found, then every bit is read ([ToneSequence]). */
internal class ToneBurst(private val modem: ToneModem, searchHz: Double, maxSeconds: Double) {
    private val size = (maxSeconds * WIDE).toInt()
    /** The burst, at [WIDE]; then turned round, at [RATE]. */
    val re = FloatArray(size); val im = FloatArray(size)
    private val nre = FloatArray(size / 2 + 1); private val nim = FloatArray(size / 2 + 1)
    private val most = (maxSeconds * ToneModem.BAUD * (1 + 2 * ToneSequence.MOST_OFF)).toInt() + 8
    private val seq = ToneSequence(modem, RATE, most)
    /** What was read: 1 for a mark, and how sure each bit is, in the signal's own amplitude. */
    val bits = ByteArray(most)
    val sure = FloatArray(most)
    var count = 0; private set

    private val fft = Fft(FFT)
    private val window = FloatArray(FFT) { (0.5 - 0.5 * cos(2 * PI * (it + 0.5) / FFT)).toFloat() }
    private val fr = FloatArray(FFT); private val fi = FloatArray(FFT)
    private val seen = DoubleArray(FFT)
    /** The spectrum such signals have. */
    private val shape = DoubleArray(FFT)
    private val reach = ((searchHz + HALF_BAND) / WIDE * FFT).toInt().coerceAtMost(FFT / 2 - 1)
    private val tries = (searchHz / WIDE * FFT).toInt()
    private val likeness = DoubleArray(2 * tries + 1)

    private val fit = ToneFit()
    private val best = ToneFit()
    private val first = Array(TAKEN) { ToneFit() }

    init {
        // Random bits, with every pair of deviations.
        val rnd = java.util.Random(1)
        val n = 64 * FFT
        val x = FloatArray(n); val y = FloatArray(n)
        for ((m, s) in modem.deviations) {
            var tone = 0.0; var carrier = 0.0; var left = 0.0; var space = false
            for (i in 0 until n) {
                if (left <= 0) { space = rnd.nextBoolean(); left += WIDE / ToneModem.BAUD }
                left -= 1
                tone += (if (space) modem.space else modem.mark) / WIDE
                carrier += (if (space) s else m) * sin(2 * PI * tone) / WIDE
                x[i] = cos(2 * PI * carrier).toFloat(); y[i] = sin(2 * PI * carrier).toFloat()
            }
            spectrum(x, y, 0, n)
            for (k in 0 until FFT) shape[k] += seen[k]
        }
    }

    private fun spectrum(x: FloatArray, y: FloatArray, from: Int, to: Int) {
        seen.fill(0.0)
        for (i in from..to - FFT step FFT / 2) {
            for (k in 0 until FFT) { fr[k] = x[i + k] * window[k]; fi[k] = y[i + k] * window[k] }
            fft.forward(fr, fi)
            for (k in 0 until FFT) seen[k] += (fr[k] * fr[k] + fi[k] * fi[k]).toDouble()
        }
    }

    /** Where the carrier of the [n] samples stands, Hz: the place where their spectrum is most like such a signal's. */
    private fun carrier(n: Int): Double {
        spectrum(re, im, n / 10, n - n / 10)
        var top = 0
        for (o in -tries..tries) {
            // Less the mean of both, so that level noise counts for nothing.
            var both = 0.0; var a = 0.0; var b = 0.0
            for (k in -reach..reach) { val s = shape[(k - o) and (FFT - 1)]; val v = seen[k and (FFT - 1)]; both += s * v; a += s; b += v }
            likeness[o + tries] = both - a * b / (2 * reach + 1)
            if (likeness[o + tries] > likeness[top]) top = o + tries
        }
        var part = 0.0
        if (top in 1 until likeness.size - 1) {
            // The top of the parabola through the three.
            val a = likeness[top - 1]; val b = likeness[top]; val c = likeness[top + 1]
            if (a - 2 * b + c < 0) part = (0.5 * (a - c) / (a - 2 * b + c)).coerceIn(-0.5, 0.5)
        }
        return (top - tries + part) * WIDE / FFT
    }

    /** Reads the [n] samples in [re] and [im], with noise of power [noise] once narrowed to [NARROW]: [count] bits into [bits] and [sure]. */
    fun read(n: Int, noise: Double) {
        val w = -2 * PI * carrier(n) / WIDE
        for (i in 0 until n) {
            val c = cos(w * i).toFloat(); val s = sin(w * i).toFloat()
            val a = re[i]; val b = im[i]
            re[i] = a * c - b * s; im[i] = a * s + b * c
        }
        val m = FloatDecimator(2, NARROW / WIDE, 48).process(re, im, n, nre, nim)
        var p = 0.0
        for (i in 0 until m) p += nre[i] * nre[i] + nim[i] * nim[i]
        val amp = sqrt(max(p / m - noise, 0.1 * p / m)).toFloat()
        for (i in 0 until m) { nre[i] /= amp; nim[i] /= amp }
        val all = (m / BIT).toInt()
        // From well inside on, where the random bits of a message teach the clock what the flags before them do not.
        val start = all * 2 / 5
        find(m, start, all - start)
        val rest = ((m - best.at) / BIT).toInt()
        val edge = min(LEARN, rest * 4 / 5)
        seq.read(nre, nim, m, best, rest, ToneSequence.FOLLOW, edge, fit)
        val before = (fit.at / fit.bit).toInt().coerceIn(0, most - (rest - edge))
        System.arraycopy(seq.bits, edge, bits, before, rest - edge)
        System.arraycopy(seq.sure, edge, sure, before, rest - edge)
        // What comes before is read backwards from there, with all that was learnt: the same signal turned round, its phases negated.
        for (i in 0 until m) { re[i] = nre[m - 1 - i]; im[i] = -nim[m - 1 - i] }
        fit.at = m - 1 - fit.at; fit.tone = -fit.tone
        seq.read(re, im, m, fit, before, ToneSequence.FOLLOW)
        for (k in 0 until before) { bits[before - 1 - k] = seq.bits[k]; sure[before - 1 - k] = seq.sure[k] }
        count = before + rest - edge
    }

    /** The sender's clock, tones and deviations at bit [start] into [best], from the [left] bits that follow: what explains the signal best. */
    private fun find(m: Int, start: Int, left: Int) {
        // The timing and the tone's phase first, with middling deviations.
        for (f in first) f.score = -1.0
        for (t in 0 until TIMES) for (q in 0 until modem.phases) {
            fit.at = (start + t.toDouble() / TIMES) * BIT; fit.bit = BIT; fit.turn = 0.0
            fit.tone = q / (6.0 * PHASES); fit.markOff = 0.0; fit.spaceOff = 0.0
            deviations(fit, modem.middling)
            fit.score = seq.read(nre, nim, m, fit, min(FIRST, left), ToneSequence.FIND)
            var k = TAKEN
            while (k > 0 && fit.score > first[k - 1].score) k--
            if (k == TAKEN) continue
            val last = first[TAKEN - 1]
            for (j in TAKEN - 1 downTo k + 1) first[j] = first[j - 1]
            first[k] = last; last.set(fit)
        }
        best.score = -1.0
        for (f in first) for (d in modem.deviations) {
            fit.set(f); deviations(fit, d)
            fit.score = seq.read(nre, nim, m, fit, min(SECOND, left), ToneSequence.FIND)
            if (fit.score > best.score) best.set(fit)
        }
        // Then a clock or tones too far off for the reading to follow by itself, the middle of the stretch left where it is.
        val third = min(THIRD, left)
        val found = first[0]
        found.set(best); best.score = -1.0
        for (c in CLOCKS) for (o in TONES) {
            fit.set(found)
            fit.bit = BIT * (1 + c); fit.at -= third / 2 * BIT * c
            fit.markOff = o * modem.mark / ToneModem.BAUD; fit.spaceOff = o * modem.space / ToneModem.BAUD
            fit.score = seq.read(nre, nim, m, fit, third, ToneSequence.FOLLOW)
            if (fit.score > best.score) best.set(fit)
        }
    }

    private fun deviations(f: ToneFit, d: Pair<Double, Double>) { f.mark = d.first / modem.mark / (2 * PI); f.space = d.second / modem.space / (2 * PI) }

    companion object {
        /** Samples a second: of the channel, and of a burst once on its carrier. */
        const val WIDE = 50_000.0
        private const val RATE = 25_000.0
        private const val BIT = RATE / ToneModem.BAUD
        /** Half the band kept then, Hz. */
        const val NARROW = 9_000.0
        private const val FFT = 512
        /** Half the width of what is sent, Hz. */
        private const val HALF_BAND = 5_000.0
        /** What is tried: times in a bit, tone phases in a sixth of a turn, and how many of the best go on. */
        private const val TIMES = 8
        const val PHASES = 3
        private const val TAKEN = 4
        /** Bits over which each of the three steps of the search compares. */
        private const val FIRST = 40
        private const val SECOND = 64
        private const val THIRD = 96
        private val CLOCKS = doubleArrayOf(-0.0035, 0.0, 0.0035)
        private val TONES = doubleArrayOf(-0.012, -0.006, 0.0, 0.006, 0.012)
        /** Bits read before what was learnt of the sender is used for those that came before. */
        private const val LEARN = 200
    }
}
