package com.allnetworktools.data.sdr

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Reads a DFM sonde two thirds of a second at a time, at [RATE], without looking for its frames first. A Manchester bit brings the phase
 * back where it was, so half the power is the same in every bit whatever the data: a set of steady lines, 1250 Hz apart around the
 * carrier, that stand far above the noise over a window of [WINDOW] samples. They give the carrier, the bit clock and the deviation. The
 * whole window is then read by following its phase ([CpmReader]), and its header sought last, over the two or three frames the window
 * holds. Half the blocks are read at 3.4 dB per bit, where a chip at a time without the phase, frame by frame, needs 8.
 *
 * It needs a sonde that goes on, as they do on the air: a header only counts where the window before, or the one before that, had it.
 * [onFrame] gets each frame's first sample (since the start) and its bits, with the code words decided ([Dfm.mend]), twice for those two
 * windows hold. [onWindow] tells after each window that no frame that starts before the sample given will come any more.
 */
internal class DfmLines(private val onFrame: (at: Long, bits: IntArray) -> Unit, private val onWindow: (upTo: Long) -> Unit) {
    private val re = FloatArray(WINDOW + TAIL)
    private val im = FloatArray(WINDOW + TAIL)
    private var held = 0
    private var from = 0L

    private val fft = Fft(WINDOW)
    private val sRe = FloatArray(WINDOW)
    private val sIm = FloatArray(WINDOW)
    private val power = FloatArray(WINDOW)

    private val shapes = INDEXES.map { CpmShape.manchester(it, 0.5) }
    private val readers = shapes.map { CpmReader(it, clock = 0.01f) }
    /** What a bit looks like on average over the data, for each index: real, the other half of the signal changing sign with the bit. */
    private val steady = shapes.map { s ->
        FloatArray(BIT) { i ->
            var sum = 0.0
            for (data in 0 until 8) {
                var turns = 0.0
                for (k in 0 until 3) turns += (2 * (data shr k and 1) - 1) * s.share(i / BIT.toDouble() - 0.5 - (k - 1))
                sum += cos(PI * s.h * turns) / 8
            }
            sum.toFloat()
        }
    }
    private val energy = FloatArray(shapes.size) { s -> steady[s].fold(0f) { a, v -> a + v * v } }

    // A window folded into one bit.
    private val bitRe = DoubleArray(BIT)
    private val bitIm = DoubleArray(BIT)
    private val pieceRe = DoubleArray(PIECES)
    private val pieceIm = DoubleArray(PIECES)
    /** The carrier (Hz), the first bit's start and the index of the last window read. */
    private var hz = 0.0
    private var clock = 0
    private var index = 0

    private val soft = FloatArray(BITS + 8)
    private val frameSoft = FloatArray(Dfm.FRAME_BITS)
    /** Where the last header stood, how many windows ago, and which way up. */
    private var lastPlace = 0L
    private var ago = NEVER
    private var lastUp = false

    fun feed(r: FloatArray, q: FloatArray, count: Int) {
        var i = 0
        while (i < count) {
            val k = minOf(count - i, re.size - held)
            System.arraycopy(r, i, re, held, k); System.arraycopy(q, i, im, held, k)
            held += k; i += k
            if (held < re.size) return
            if (ago < NEVER) ago++
            if (lines()) { place(); read() }
            onWindow(from + HOP)
            System.arraycopy(re, HOP, re, 0, held - HOP); System.arraycopy(im, HOP, im, 0, held - HOP)
            held -= HOP; from += HOP
        }
    }

    /** Whether five lines a bit rate apart stand out of the window's spectrum: their middle one is then [hz]. */
    private fun lines(): Boolean {
        System.arraycopy(re, 0, sRe, 0, WINDOW); System.arraycopy(im, 0, sIm, 0, WINDOW)
        fft.forward(sRe, sIm)
        for (k in 0 until WINDOW) power[k] = sRe[k] * sRe[k] + sIm[k] * sIm[k]
        val reach = (REACH_HZ / RATE * WINDOW).toInt()
        var top = 0f; var bin = 0
        var sum = 0.0
        for (k in -reach..reach) {
            var e = 0f
            for (d in -2..2) e += power[(k + (d * LINE).roundToInt()) and WINDOW - 1]
            sum += e
            if (e > top) { top = e; bin = k }
        }
        hz = bin * RATE / WINDOW
        return top > STAND_OUT * sum / (2 * reach + 1)
    }

    /** The bits of the window one upon another, the carrier taken as [f]. */
    private fun fold(f: Double) {
        bitRe.fill(0.0); bitIm.fill(0.0)
        val cs = cos(2 * PI * f / RATE); val sn = -sin(2 * PI * f / RATE)
        var c = 1.0; var s = 0.0
        for (i in 0 until BITS * BIT) {
            val k = i % BIT
            bitRe[k] += re[i] * c - im[i] * s; bitIm[k] += re[i] * s + im[i] * c
            val t = c * cs - s * sn; s = c * sn + s * cs; c = t
        }
    }

    /** From about where the lines are: the carrier, the clock and the index with which they all add up. */
    private fun place() {
        var top = 0.0
        val middle = hz
        for (fine in -2..2) {
            val f = middle + fine * 0.3 * RATE / WINDOW
            fold(f)
            // The middle line may be taken for its neighbour.
            for (line in -SIDE..SIDE) {
                val g = f + line * RATE / BIT
                if (abs(g) > REACH_HZ) continue
                for (k in 0 until BIT) {
                    val a = -2 * PI * line * k / BIT
                    val c = cos(a); val s = sin(a)
                    sRe[k] = (bitRe[k] * c - bitIm[k] * s).toFloat(); sIm[k] = (bitRe[k] * s + bitIm[k] * c).toFloat()
                }
                for (q in steady.indices) for (t in 0 until BIT) {
                    val w = steady[q]
                    var a = 0f; var b = 0f
                    for (k in 0 until BIT) { val v = w[if (k >= t) k - t else k - t + BIT]; a += v * sRe[k]; b += v * sIm[k] }
                    val e = (a * a + b * b).toDouble() / energy[q]
                    if (e > top) { top = e; hz = g; clock = t; index = q }
                }
            }
        }
        // What is left of the carrier's offset, by how the steady half turns from piece to piece of the window.
        pieceRe.fill(0.0); pieceIm.fill(0.0)
        val w = steady[index]
        val cs = cos(2 * PI * hz / RATE); val sn = -sin(2 * PI * hz / RATE)
        var c = 1.0; var s = 0.0
        for (i in 0 until WINDOW) {
            val v = w[(i - clock + BIT) % BIT]
            val p = i / (WINDOW / PIECES)
            pieceRe[p] += v * (re[i] * c - im[i] * s); pieceIm[p] += v * (re[i] * s + im[i] * c)
            val t = c * cs - s * sn; s = c * sn + s * cs; c = t
        }
        top = -1.0
        val near = hz
        for (step in -30..30) {
            val f = step * 0.1
            var a = 0.0; var b = 0.0
            for (p in 0 until PIECES) {
                val t = -2 * PI * f * p * (WINDOW / PIECES) / RATE
                a += pieceRe[p] * cos(t) - pieceIm[p] * sin(t); b += pieceRe[p] * sin(t) + pieceIm[p] * cos(t)
            }
            if (a * a + b * b > top) { top = a * a + b * b; hz = near + f }
        }
    }

    private fun read() {
        val n = readers[index].read(re, im, held, clock + BIT / 2.0, BIT.toDouble(), 2 * PI * hz / RATE, BITS, soft, trust = BITS / 2)
        if (n < 2 * Dfm.FRAME_BITS) return
        // No bit counts for more than a few others: the reader is too sure of some.
        var mean = 0f
        for (k in 0 until n) mean += minOf(abs(soft[k]), 50f) / n
        for (k in 0 until n) soft[k] = (soft[k] / mean).coerceIn(-4f, 4f)
        // The header, over the frames the window holds.
        var top = 0f; var second = 0f; var place = 0; var up = true
        for (o in 0 until Dfm.FRAME_BITS) {
            var sum = 0f; var count = 0
            var q = o
            while (q + HEADER.size <= n) {
                for (j in HEADER.indices) sum += HEADER[j] * soft[q + j].coerceIn(-1.5f, 1.5f)
                count += HEADER.size
                q += Dfm.FRAME_BITS
            }
            val r = abs(sum) / count
            if (r > top) { second = top; top = r; place = o; up = sum > 0 } else if (r > second) second = r
        }
        if (top < MATCH || top < 1.25f * second) return
        val at = from + clock + place * BIT
        val apart = Math.floorMod(at - lastPlace, (Dfm.FRAME_BITS * BIT).toLong())
        val again = ago <= 2 && up == lastUp && minOf(apart, Dfm.FRAME_BITS * BIT - apart) <= 2 * BIT
        lastPlace = at; lastUp = up; ago = 0
        if (!again) return
        var q = place
        while (q + Dfm.FRAME_BITS <= n) {
            var size = 0f
            for (k in frameSoft.indices) size += abs(soft[q + k]) / frameSoft.size
            for (k in frameSoft.indices) frameSoft[k] = (if (up) -soft[q + k] else soft[q + k]) / size
            val bits = IntArray(Dfm.FRAME_BITS) { if (frameSoft[it] > 0) 1 else 0 }
            Dfm.mend(bits, frameSoft, MARGIN)
            onFrame(from + clock + q * BIT, bits)
            q += Dfm.FRAME_BITS
        }
    }

    companion object {
        const val RATE = 50_000.0
        /** Samples a bit (1250 bit/s). */
        const val BIT = 40
        /** Samples looked at together, and from one window to the next: every frame (11 200) lies whole in one. */
        private const val WINDOW = 32_768
        private const val HOP = WINDOW / 2
        private const val TAIL = 4 * BIT
        /** Whole bits of a window. */
        private const val BITS = WINDOW / BIT
        /** From one line to the next, in points of the spectrum. */
        private const val LINE = WINDOW / BIT.toDouble()
        /** How far off tune a sonde may be: 20 ppm of 403 MHz is 8 kHz. */
        private const val REACH_HZ = 10_000.0
        /** How far the lines must stand over the mean: noise alone stays under 5 times, a sonde at 3 dB per bit reaches some 30. */
        private const val STAND_OUT = 7f
        private const val SIDE = 3
        private const val PIECES = 16
        /** Modulation indexes of a whole bit (twice the deviation over 1250): deviations of 2.25 kHz (rs1729's model) to 3.5. */
        private val INDEXES = doubleArrayOf(3.6, 4.2, 4.8, 5.5)
        /** The header as the chips say it: a one is low, then high, the other way from [CpmShape.manchester]'s. */
        private val HEADER = FloatArray(16) { 1f - 2f * Dfm.HEADER[it] }
        private const val MATCH = 0.55f
        /** Dfm.mend's margin: surer than the chip reader's, whose bits are of even size. */
        private const val MARGIN = 0.9f
        private const val NEVER = 9
    }
}
