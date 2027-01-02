package com.allnetworktools.data.sdr

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

/**
 * The last samples of a radio channel at four samples a bit, for the GFSK bursts of the 2.4 GHz band: the radio's own offset taken off,
 * half of the band kept (a 15-tap half-band filter, where every other tap is zero), all in one piece of memory. Twice as wide as the
 * signal on purpose: [CpmReader] does its own filtering, and a carrier 150 kHz off still passes whole. At least [hold] samples
 * before the newest [BLOCK] are kept.
 */
internal class GfskTape(private val hold: Int) {
    val re = FloatArray(hold + 3 * BLOCK)
    val im = FloatArray(re.size)

    /** Samples in [re] and [im], and the number, counted from the start, of the first one there. */
    var size = 0; private set
    var base = 0L; private set

    /** The noise's power a sample: the quietest mean over [QUIET] samples among the last 32. */
    var floor = Float.MAX_VALUE; private set

    private val rawR = FloatArray(BLOCK + 2 * HALF)
    private val rawI = FloatArray(BLOCK + 2 * HALF)
    private var dcR = 0f
    private var dcI = 0f
    private var rawSumR = 0f; private var rawSumI = 0f; private var rawPower = 0f; private var rawSummed = 0
    private var weightedR = 0f; private var weightedI = 0f; private var weight = 0f
    private val means = FloatArray(32) { Float.MAX_VALUE }
    private var meanAt = 0
    private var sum = 0f
    private var summed = 0

    /** Takes [n] samples ([BLOCK] at most) of [r] and [q] from [from] on: they become the last [n] of [re] and [im]. */
    fun put(r: FloatArray, q: FloatArray, from: Int, n: Int) {
        if (size + n > re.size) {
            val gone = size - hold
            System.arraycopy(re, gone, re, 0, hold); System.arraycopy(im, gone, im, 0, hold)
            base += gone; size = hold
        }
        for (i in from until from + n) offset(r[i], q[i])
        val a = dcR; val b = dcI
        val x = rawR; val y = rawI
        for (i in 0 until n) { x[2 * HALF + i] = r[from + i] - a; y[2 * HALF + i] = q[from + i] - b }
        for (i in 0 until n) {
            val j = i + HALF; val o = size + i
            val u = 0.5f * x[j] + H1 * (x[j - 1] + x[j + 1]) + H3 * (x[j - 3] + x[j + 3]) + H5 * (x[j - 5] + x[j + 5]) + H7 * (x[j - 7] + x[j + 7])
            val v = 0.5f * y[j] + H1 * (y[j - 1] + y[j + 1]) + H3 * (y[j - 3] + y[j + 3]) + H5 * (y[j - 5] + y[j + 5]) + H7 * (y[j - 7] + y[j + 7])
            re[o] = u; im[o] = v
            sum += u * u + v * v
            if (++summed == QUIET) {
                means[meanAt] = sum / QUIET; meanAt = (meanAt + 1) % means.size
                sum = 0f; summed = 0
                floor = means.min()
            }
        }
        System.arraycopy(x, n, x, 0, 2 * HALF); System.arraycopy(y, n, y, 0, 2 * HALF)
        size += n
    }

    /**
     * The radio's own offset: the mean of the last 25 ms or so, each [QUIET] samples of it counting less the stronger they are.
     * A strong burst has a mean of its own, and what would be taken off for it would stand between the bursts as a carrier.
     */
    private fun offset(r: Float, q: Float) {
        rawSumR += r; rawSumI += q; rawPower += r * r + q * q
        if (++rawSummed < QUIET) return
        val a = rawSumR / QUIET; val b = rawSumI / QUIET
        // Never next to nothing: bytes that stand still, as from a radio that stalls, would outweigh all that comes after.
        val spread = maxOf(rawPower / QUIET - a * a - b * b, 1e-3f * rawPower / QUIET)
        rawSumR = 0f; rawSumI = 0f; rawPower = 0f; rawSummed = 0
        if (!(spread > 0)) return
        weightedR = FADE * weightedR + a / spread; weightedI = FADE * weightedI + b / spread; weight = FADE * weight + 1 / spread
        dcR = weightedR / weight; dcI = weightedI / weight
    }

    /** The mean power of the samples from place [from] until [to]. */
    fun power(from: Int, to: Int): Float {
        var p = 0f
        for (i in from until to) p += re[i] * re[i] + im[i] * im[i]
        return p / maxOf(1, to - from)
    }

    fun clear() {
        size = 0; base = 0; floor = Float.MAX_VALUE
        rawR.fill(0f); rawI.fill(0f); dcR = 0f; dcI = 0f
        rawSumR = 0f; rawSumI = 0f; rawPower = 0f; rawSummed = 0; weightedR = 0f; weightedI = 0f; weight = 0f
        means.fill(Float.MAX_VALUE); meanAt = 0; sum = 0f; summed = 0
    }

    companion object {
        /** Samples a bit, here and in all that reads the tape. */
        const val SPS = 4
        /** The most samples taken at a time. */
        const val BLOCK = 4096
        private const val QUIET = 512
        private const val FADE = 0.995f
        /** Taps either side of the filter's middle, and those that are not zero (a Hamming window; they add up to a half). */
        private const val HALF = 7
        private val taps = DoubleArray(4) { val m = 2 * it + 1; sin(PI * m / 2) / (PI * m) * (0.54 + 0.46 * cos(PI * m / (HALF + 1))) }
        private val H1 = (taps[0] / taps.sum() / 4).toFloat()
        private val H3 = (taps[1] / taps.sum() / 4).toFloat()
        private val H5 = (taps[2] / taps.sum() / 4).toFloat()
        private val H7 = (taps[3] / taps.sum() / 4).toFloat()
    }
}

/**
 * Watches a megabit channel, four samples a bit, for the GFSK bursts that start with the [known] bits (preamble and address), and hands
 * each one to [found] with its place and its carrier measured, as [CpmWatch] does for slow signals; weighing the row at every sample as that one
 * does would take a whole core here. Three sieves, each finer and far less often reached than the one before:
 * - the sign of the turn over each bit, for the carrier on tune and 110 kHz either side, kept in a register for each of the four places a bit may
 *   start at: at most [errors] of the known bits wrong;
 * - the same turns added up with their strength against those the known bits make, whatever the carrier within 170 kHz: at least [clear], where
 *   noise makes 1 on average and a clean burst as many as there are known bits, and more than against a bare carrier;
 * - the known bits' own waveform, by [CpmSync]: it must explain [least] of the power.
 *
 * A strong signal has to fit better than that: [LIKE] of what its height over the noise allows, or every strong burst of the other kinds, which has
 * some bits in common with the known ones, would be placed and read.
 *
 * A radio whose I and Q are swapped shows every bit turned over: looked for too, and told by [swapped].
 * [found] is called once [after] bits from the first known one are there; it returns 0 when it is done with the burst, or how many bits
 * it wants to be called again with (up to [longest]).
 */
internal class GfskWatch(
    private val known: ByteArray, private val shape: CpmShape, private val errors: Int, private val clear: Float, private val least: Float,
    private val after: Int, private val longest: Int, private val found: (GfskWatch) -> Int,
) {
    private val n = known.size
    private val span = n * SPS
    private val tape = GfskTape((longest + 4) * SPS + span)
    private val mask = (1L shl n) - 1
    private val pattern = known.fold(0L) { a, b -> (a shl 1) or b.toLong() }
    private val plain = LongArray(SPS)
    private val above = LongArray(SPS)
    private val below = LongArray(SPS)
    /** How far each known bit turns the carrier, its neighbours' share in it. */
    private val turnCos = FloatArray(n)
    private val turnSin = FloatArray(n)
    private val sync = CpmSync(shape, known, SPS.toDouble(), OFF, LOOSE)

    private class Burst { var start = 0L; var turn = 0.0; var clear = 0f; var swapped = false; var wanted = 0; var placed = false; var at = 0.0 }

    /** The place found last, held until no better one can come beside it; then those whose bits are still to come, in order. */
    private var held = Burst()
    private var holding = false
    private val waiting = ArrayList<Burst>()
    private val spare = ArrayList<Burst>()
    /** Samples before this one belong to a burst already read. */
    private var until = 0L

    /** The samples, good until [size]. */
    val re: FloatArray get() = tape.re
    val im: FloatArray get() = tape.im
    val size: Int get() = tape.size
    /** The noise's power a sample. */
    val floor: Float get() = tape.floor

    /** What [found] is called for: where the first known bit's middle is in [re] and [im], the carrier's turn a sample (rad). */
    var at = 0.0; private set
    var turn = 0.0; private set
    /** Whether every bit is turned over. */
    var swapped = false; private set
    /** How many bits are there from the first known one on. */
    var bits = 0; private set
    /** The first known bit's middle, counted from the first sample of all. */
    var time = 0.0; private set

    init {
        fun phase(t: Double): Double { var p = 0.0; for (b in 0 until n) p += PI * shape.h * (2 * known[b] - 1) * shape.share(t - b - 0.5); return p }
        for (k in 0 until n) { val a = phase(k + 1.0) - phase(k.toDouble()); turnCos[k] = cos(a).toFloat(); turnSin[k] = sin(a).toFloat() }
    }

    fun clear() {
        tape.clear(); plain.fill(0); above.fill(0); below.fill(0)
        spare += waiting; waiting.clear(); holding = false; until = 0
    }

    fun feed(r: FloatArray, q: FloatArray, count: Int) {
        var i = 0
        while (i < count) {
            val m = minOf(GfskTape.BLOCK, count - i)
            tape.put(r, q, i, m)
            search(m)
            hand()
            i += m
        }
    }

    /** The mean power of the samples from place [from] until [to]. */
    fun power(from: Int, to: Int) = tape.power(from, to)

    /** From [found]: the burst was read, [bits] long in all, and nothing else starts in it. */
    fun read(bits: Int) { until = maxOf(until, (time + (bits - 2) * SPS).toLong()) }

    private fun search(count: Int) {
        val x = tape.re; val y = tape.im
        val from = maxOf(tape.size - count, SPS)
        for (o in from until tape.size) {
            val a = x[o - SPS]; val b = y[o - SPS]
            val dr = x[o] * a + y[o] * b; val di = y[o] * a - x[o] * b
            val f = (o + tape.base).toInt() and SPS - 1
            val b0 = (plain[f] shl 1) or (if (di > 0f) 1L else 0L); plain[f] = b0
            val u = di * LEAN_COS; val v = dr * LEAN_SIN
            val b1 = (above[f] shl 1) or (if (u > v) 1L else 0L); above[f] = b1
            val b2 = (below[f] shl 1) or (if (u > -v) 1L else 0L); below[f] = b2
            val e0 = java.lang.Long.bitCount((b0 xor pattern) and mask)
            val e1 = java.lang.Long.bitCount((b1 xor pattern) and mask)
            val e2 = java.lang.Long.bitCount((b2 xor pattern) and mask)
            if (e0 <= errors || e1 <= errors || e2 <= errors) weigh(o, false)
            else if (n - e0 <= errors || n - e1 <= errors || n - e2 <= errors) weigh(o, true)
        }
        if (holding && tape.base + tape.size - held.start > span + SPS) keep()
    }

    /** The known bits seem to end at sample [o]: their turns added up against those expected. */
    private fun weigh(o: Int, swap: Boolean) {
        if (o < span) return
        val x = tape.re; val y = tape.im
        var r = 0f; var q = 0f; var p = 0f
        var flatR = 0f; var flatI = 0f
        var i = o - span + SPS
        for (k in 0 until n) {
            val a = x[i - SPS]; val b = y[i - SPS]
            val dr = x[i] * a + y[i] * b; val di = y[i] * a - x[i] * b
            val c = turnCos[k]; val s = if (swap) -turnSin[k] else turnSin[k]
            r += c * dr + s * di; q += c * di - s * dr
            flatR += dr; flatI += di
            p += x[i] * x[i] + y[i] * y[i]
            i += SPS
        }
        val along = r * r + q * q
        // The deviation is small: a carrier with nothing on it looks two thirds like the known bits.
        if (!(along > flatR * flatR + flatI * flatI)) return
        val sure = along / (p * p) * n
        val own = own(p / n)
        if (!(sure >= maxOf(clear, LIKE * n * own * own))) return
        val w = atan2(q, r).toDouble()
        if (abs(w) > 2 * PI * FARTHEST) return
        val start = tape.base + o - span
        if (start < until) return
        if (holding) {
            if (start - held.start <= SPS) { if (sure <= held.clear) return } else keep()
        }
        held.start = start; held.turn = w / SPS; held.clear = sure; held.swapped = swap
        holding = true
    }

    /** The share of a [power] that is not noise. */
    private fun own(power: Float) = maxOf(0f, 1 - tape.floor / power)

    private fun keep() {
        holding = false
        if (waiting.size == MOST) return
        held.wanted = after; held.placed = false
        waiting += held
        held = spare.removeLastOrNull() ?: Burst()
    }

    private fun hand() {
        var k = 0
        while (k < waiting.size) {
            val b = waiting[k]
            if (b.start >= until) {
                if (tape.base + tape.size < b.start + (b.wanted + 2) * SPS) { k++; continue }
                val more = give(b)
                if (more > b.wanted && b.wanted < longest) { b.wanted = minOf(more, longest); continue }
            }
            spare += waiting.removeAt(k)
        }
    }

    private fun give(b: Burst): Int {
        if (!b.placed) {
            if (!sync.place(tape.re, tape.im, tape.size, (b.start - tape.base).toInt(), b.swapped, b.turn) ||
                sync.fit < maxOf(least, LIKE * own(tape.power(sync.at.toInt(), sync.at.toInt() + span - SPS)))
            ) return 0
            b.at = tape.base + sync.at; b.turn = sync.turn; b.placed = true
        }
        time = b.at; at = b.at - tape.base; turn = b.turn; swapped = b.swapped; bits = b.wanted
        return found(this)
    }

    companion object {
        private const val SPS = GfskTape.SPS
        /** The carriers either side are 40 degrees a bit away, 111 kHz at 1 Mbit/s: between them, one is never farther than 20 off. */
        private val LEAN_COS = cos(2 * PI / 9).toFloat()
        private val LEAN_SIN = sin(2 * PI / 9).toFloat()
        /** The farthest carrier, in turns a bit, and how far from where the turns put it the exact one is looked for. */
        private const val FARTHEST = 0.17
        private const val OFF = 0.04
        /** How far a sender's deviation may be from the standard's: both are loosely held (BLE allows 10 % either way). */
        private const val LOOSE = 0.1
        private const val LIKE = 0.5f
        private const val MOST = 32
    }
}
