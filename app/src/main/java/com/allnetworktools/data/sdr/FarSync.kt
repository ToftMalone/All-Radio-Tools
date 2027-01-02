package com.allnetworktools.data.sdr

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Finds the frames of a wide, slow FSK on the channel's samples, by a known row of bits they start with, with the carrier one or two bit
 * rates off tune: a radiosonde 20 ppm off is 8 kHz away at 4800 bit/s, out of the reach of [CpmSync]. What it measures (start, carrier
 * and deviation) is what [CpmReader] needs to read the frame.
 *
 * Each sample is weighed against the one half a bit before, and that summed over a bit: the carrier's offset turns all of these sums
 * alike, the bits turn them one way or the other, and how well they follow the row tells a frame without knowing the offset. The same sum
 * gives that offset but for whole turns in half a bit; the row's own waveform, for each offset and deviation possible, then settles it.
 *
 * [rows]: rows of one length, sent [baud] a second behind a Gaussian filter of [bt], with one of the modulation indexes [indexes], each
 * either way up. [reachHz]: how far off tune a frame may be. [least]: what the sums must follow the row by, and [explains]: the share of
 * the power its waveform must then explain. [frame]: bits a frame lasts from the row's first one. [found] is called once they have come;
 * it returns how many bits the frame took from there (another sonde's may start before its end), 0 when it was none, or more bits than
 * there are ([symbols]) to be called again once they have come, [longest] at the most.
 * [alone]: the last bits of a row are taken without those before them, which another make of sender may lack, where they alone follow it
 * by [leastAlone].
 */
internal class FarSync(
    private val rate: Double, baud: Double, bt: Double, private val indexes: DoubleArray, private val rows: List<ByteArray>,
    private val reachHz: Double, private val least: Float, private val explains: Double,
    private val frame: Int, private val longest: Int = frame, private val alone: Int = 0, private val leastAlone: Float = 1f,
    private val found: (FarSync) -> Int,
) {
    /** Samples a bit. */
    val sps = rate / baud
    private val n = rows[0].size
    private val lag = maxOf(1, (sps / 2 - 0.2).roundToInt())
    private val box = maxOf(1, sps.roundToInt())
    private val place = IntArray(n) { (it * sps).roundToInt() }
    /** From a bit's first sample to where the sum over it stands. */
    private val late = box - 1 + (lag + 1) / 2
    /** The rows as -1 and +1, and how many of their first bits are the same in all of them. */
    private val row = rows.map { r -> FloatArray(n) { 2f * r[it] - 1 } }
    private val sum = FloatArray(rows.size) { row[it].sum() }
    private val sumAlone = FloatArray(rows.size) { r -> (n - alone until n).fold(0f) { a, k -> a + row[r][k] } }
    private val same = (0 until n).firstOrNull { k -> row.any { it[k] != row[0][k] } } ?: n

    private val slack = (4 * sps).toInt() + 4
    private val tape = IqTape(maxOf(span(longest) + 2 * slack, 4096) + 4096)
    /** The sums over a bit, sample for sample. */
    private val sums = IqTape(tape.size)
    private val ringRe = FloatArray(box)
    private val ringIm = FloatArray(box)
    private var ring = 0
    private var sumRe = 0.0
    private var sumIm = 0.0
    private var next = slack.toLong()
    private var wanted = frame

    private fun span(bits: Int) = ceil(bits * sps).toInt() + slack

    /** The samples, good until [to]. */
    val re: FloatArray get() = tape.re
    val im: FloatArray get() = tape.im
    var to = 0; private set
    /** The start of the row's first bit in them, the carrier's turn a sample (rad), and which row and index it is, or the row upside down. */
    var start = 0.0; private set
    var turn = 0.0; private set
    var which = 0; private set
    var index = 0; private set
    var swapped = false; private set
    /** Bits there are from the row's first one. */
    var symbols = 0; private set

    fun feed(re: FloatArray, im: FloatArray, count: Int) {
        for (i in 0 until count) {
            val r = re[i]; val q = im[i]
            val p = (tape.count % tape.size).toInt() + tape.size - lag
            val a = r * tape.re[p] + q * tape.im[p]
            val b = q * tape.re[p] - r * tape.im[p]
            sumRe += a - ringRe[ring]; sumIm += b - ringIm[ring]
            ringRe[ring] = a; ringIm[ring] = b
            if (++ring == box) ring = 0
            tape.put(r, q)
            sums.put(sumRe.toFloat(), sumIm.toFloat())
            if (tape.count >= next + span(wanted)) search()
        }
    }

    private var corrRe = 0f
    private var corrIm = 0f
    private var best = 0
    /** The first bit of the row that counts: 0, or that of its last [alone] ones. */
    private var begin = 0

    /** How well the sums follow a row that starts at [at] in the tape, 0 to 1 once over what it takes: the [best] one. */
    private fun follows(at: Int): Float {
        val re = sums.re; val im = sums.im
        var power = 0f; var allRe = 0f; var allIm = 0f
        var headRe = 0f; var headIm = 0f
        val first = row[0]
        // What was summed when the last [alone] bits began.
        var powerThen = 0f; var allReThen = 0f; var allImThen = 0f; var headReThen = 0f; var headImThen = 0f
        for (k in 0 until n) {
            if (k == n - alone) { powerThen = power; allReThen = allRe; allImThen = allIm; headReThen = headRe; headImThen = headIm }
            val p = at + late + place[k]
            val u = re[p]; val v = im[p]
            power += u * u + v * v
            allRe += u; allIm += v
            if (k < same) { headRe += first[k] * u; headIm += first[k] * v }
        }
        var top = 0f
        for (r in row.indices) {
            val t = row[r]
            var a = headRe; var b = headIm
            for (k in same until n) { val p = at + late + place[k]; a += t[k] * re[p]; b += t[k] * im[p] }
            val whole = share(a, b, allRe, allIm, power, sum[r], n) / least
            if (whole > top) { top = whole; best = r; begin = 0; corrRe = turnedRe; corrIm = turnedIm }
            if (alone == 0) continue
            val part = share(a - headReThen, b - headImThen, allRe - allReThen, allIm - allImThen, power - powerThen, sumAlone[r], alone) / leastAlone
            if (part > top) { top = part; best = r; begin = n - alone; corrRe = turnedRe; corrIm = turnedIm }
        }
        return top
    }

    private var turnedRe = 0f
    private var turnedIm = 0f

    /** The share of [power] that follows [count] bits that add up to [ones], from what the sums weighed by them and as they are come to. */
    private fun share(re: Float, im: Float, allRe: Float, allIm: Float, power: Float, ones: Float, count: Int): Float {
        // What does not change with the bits is the carrier's doing.
        val own = power - (allRe * allRe + allIm * allIm) / count
        turnedRe = re - ones / count * allRe; turnedIm = im - ones / count * allIm
        return if (own > 0) (turnedRe * turnedRe + turnedIm * turnedIm) / ((count - ones * ones / count) * own) else 0f
    }

    private fun search() {
        while (tape.count >= next + span(wanted)) {
            // With [slack] samples before it in the same piece: the row's start may turn out a little earlier.
            val p = tape.place(next - slack) + slack
            if (p < slack) { next = tape.count - tape.size + slack + 1; wanted = frame; continue }
            if (follows(p) < 1) { next += 2; continue }
            var at = p; var top = 0f
            for (d in 0..(2 * sps).toInt()) { val f = follows(p + d); if (f > top) { top = f; at = p + d } }
            to = p + (tape.count - next).toInt()
            symbols = ((to - at) / sps).toInt()
            follows(at)
            which = best
            val used = if (measure(at)) found(this) else 0
            if (used > symbols && used <= longest) { wanted = used + 2; continue }
            wanted = frame
            // On from just behind, where the real frame may be; or from behind the row read, as another sonde's frame may start during this one.
            next += at - p + ((if (used > 0) n.toDouble() else 1.5) * sps).toInt()
        }
    }

    /** The phase of each row's waveform, [GRID] points a bit, for each index. */
    private val waves = rows.map { r ->
        Array(indexes.size) { q ->
            val shape = CpmShape.gaussian(indexes[q], bt)
            FloatArray(n * GRID + 2) { g ->
                val t = g / GRID.toDouble()
                var turns = 0.0
                for (k in 0 until n) turns += (2 * r[k] - 1) * shape.share(t - k - 0.5)
                (PI * indexes[q] * turns).toFloat()
            }
        }
    }
    private val fft = Fft(512)
    private val fRe = FloatArray(fft.n)
    private val fIm = FloatArray(fft.n)
    /** What is left of the carrier's turn, rad a sample, as [match] finds it. */
    private var left = 0.0

    /** What the waveform of the row and index [q], [side] up, sums to from [at] on with the carrier turning by [turn], and with what is [left] of it. */
    private fun match(at: Double, turn: Double, q: Int, side: Int): Double {
        val wave = waves[which][q]
        java.util.Arrays.fill(fRe, 0f); java.util.Arrays.fill(fIm, 0f)
        var i = ceil(at + begin * sps).toInt()
        for (k in begin until n) {
            val end = at + (k + 1) * sps
            var a = 0.0; var b = 0.0
            while (i < end) {
                val u = (i - at) / sps * GRID
                val g = u.toInt()
                val w = side * (wave[g] + (wave[g + 1] - wave[g]) * (u - g)) + turn * (i - at)
                val c = cos(w); val s = sin(w)
                a += tape.re[i] * c + tape.im[i] * s; b += tape.im[i] * c - tape.re[i] * s
                i++
            }
            fRe[k] = a.toFloat(); fIm[k] = b.toFloat()
        }
        fft.forward(fRe, fIm)
        fun size(k: Int) = hypot(fRe[k and fft.n - 1].toDouble(), fIm[k and fft.n - 1].toDouble())
        var bin = 0; var top = -1f
        for (k in 0 until fft.n) { val p = fRe[k] * fRe[k] + fIm[k] * fIm[k]; if (p > top) { top = p; bin = k } }
        val before = size(bin - 1); val y = size(bin); val after = size(bin + 1)
        val bend = before - 2 * y + after
        val x = if (bend < 0) (0.5 * (before - after) / bend).coerceIn(-0.5, 0.5) else 0.0
        left = 2 * PI * ((if (bin > fft.n / 2) bin - fft.n else bin) + x) / fft.n / sps
        return y - 0.25 * (before - after) * x
    }

    /** The carrier, the index and the start of the row that [follows] found at [at]. */
    private fun measure(at: Int): Boolean {
        var top = -1.0
        // Upside down, the sums look half a turn away.
        for (side in intArrayOf(1, -1)) {
            val turned = (atan2(corrIm.toDouble(), corrRe.toDouble()) - side * PI / 2) / lag
            val whole = 2 * PI / lag
            for (m in -2..2) {
                val t = turned + m * whole
                if (abs(t) > 2 * PI * reachHz / rate) continue
                for (q in indexes.indices) { val y = match(at.toDouble(), t, q, side); if (y > top) { top = y; turn = t + left; index = q; swapped = side < 0 } }
            }
        }
        if (top < 0) return false
        val side = if (swapped) -1 else 1
        var s = at.toDouble()
        var step = sps / 4
        var here = match(s, turn, index, side)
        repeat(4) {
            val a = match(s - step, turn, index, side)
            val b = match(s + step, turn, index, side)
            if (a > here && a >= b) { s -= step; here = a } else if (b > here) { s += step; here = b }
            step /= 2
        }
        for (q in indexes.indices) { val y = match(s, turn, q, side); if (y > here) { here = y; index = q } }
        here = match(s, turn, index, side)
        turn += left
        start = s
        var power = 0.0
        val a = (s + begin * sps).toInt(); val b = (s + n * sps).toInt()
        for (i in a until b) power += tape.re[i] * tape.re[i] + tape.im[i] * tape.im[i]
        return here * here > explains * power * (b - a)
    }

    private companion object { const val GRID = 32 }
}
