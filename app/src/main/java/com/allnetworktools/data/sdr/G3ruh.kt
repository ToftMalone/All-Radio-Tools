package com.allnetworktools.data.sdr

import kotlin.math.abs
import kotlin.math.atan2

/**
 * 9600 baud G3RUH read burst by burst, by following the signal's phase ([CpmReader]) instead of its frequency alone: half the frames of 64
 * bytes at 5.9 dB per bit where [G3ruhDemodulator] needs 12, and as far off tune as the channel goes, where that one needs 40 ms to centre
 * itself, half a frame. Nothing of such a signal is known beforehand (its flags are scrambled), so a burst is found by its power; the
 * turn of its phase over two samples, on average, tells its offset; and its clock and deviation are those with which some of its bits are
 * read best. It wants a channel at 50 kS/s open to the signal wherever it is, hence +/-22 kHz.
 */
internal class G3ruhBurstReader(private val onFrame: (bits: ByteArray, count: Int) -> Unit) {
    private val tape = IqTape(LONGEST + 2 * LEAD)
    private val readers = DEVIATIONS.map { CpmReader(CpmShape.gaussian(2 * it / 9600, 0.5), hold = 12.0, clock = 0.02f, stretch = 0.01f) }
    private val soft = FloatArray((LONGEST / SPB).toInt() + 16)

    // The step being filled: its power, and the products of its samples with those two before.
    private var filled = 0
    private var power = 0.0
    private var turnRe = 0.0
    private var turnIm = 0.0
    /** The power of the last steps, [WINDOW] of them, and how many have come. */
    private val last = DoubleArray(WINDOW)
    private var steps = 0
    /** The noise's own power, and its products at two samples: the channel's filter makes neighbouring samples alike. */
    private var floor = 0.0
    private var noiseRe = 0.0
    private var noiseIm = 0.0
    /** The burst being heard: its first sample (-1: none) and the sum of its products. */
    private var from = -1L
    private var sumRe = 0.0
    private var sumIm = 0.0

    fun feed(re: FloatArray, im: FloatArray, count: Int) {
        for (i in 0 until count) {
            val p = ((tape.count - 2 + tape.size) % tape.size).toInt()
            val r = re[i]; val q = im[i]
            power += r * r + q * q
            turnRe += r * tape.re[p] + q * tape.im[p]
            turnIm += q * tape.re[p] - r * tape.im[p]
            tape.put(r, q)
            if (++filled == STEP) { step(power / STEP, turnRe / STEP, turnIm / STEP); filled = 0; power = 0.0; turnRe = 0.0; turnIm = 0.0 }
        }
    }

    private fun step(p: Double, re: Double, im: Double) {
        last[steps++ % WINDOW] = p
        val heard = last.sum() / minOf(steps, WINDOW)
        if (from < 0) {
            if (steps > SETTLE && heard > OPEN * floor) { from = tape.count; sumRe = 0.0; sumIm = 0.0; return }
            // The floor follows the noise, a radio turned down at once, and hardly what stands above it.
            val a = if (heard > CLOSE * floor && steps > SETTLE) 0.002 else maxOf(0.01, 1.0 / steps)
            if (heard < 0.7 * floor) floor = heard else floor += (p - floor) * a
            noiseRe += (re - noiseRe) * a; noiseIm += (im - noiseIm) * a
            return
        }
        sumRe += re - noiseRe; sumIm += im - noiseIm
        val long = tape.count - from >= LONGEST
        if (heard >= CLOSE * floor && !long) return
        val good = tape.count - from > WINDOW * STEP && read()
        // A signal that goes on: the next piece begins with the longest frame this one may have cut. One that says nothing becomes the floor.
        if (long && good) { from = tape.count - LEAD; sumRe *= LEAD.toDouble() / LONGEST; sumIm *= LEAD.toDouble() / LONGEST }
        else { if (long) floor = minOf(heard, 1.5 * floor); from = -1 }
    }

    private fun read(): Boolean {
        val at = tape.place(from)
        if (at < 0) return false
        val to = at + (tape.count - from).toInt()
        val turn = atan2(sumIm, sumRe) / 2
        // The clock and the deviation, by a stretch of bits well inside the burst: it may begin with a bare carrier.
        var reader = readers[0]
        var start = 0.0
        var fit = 0f
        for (part in 1..3) for (r in readers) for (k in 0 until CLOCKS) {
            val x = at + (to - at) * part / 4 + k * SPB / CLOCKS
            r.read(tape.re, tape.im, to, x, SPB, turn, FIRST, soft, trust = 8)
            if (r.fit > fit) { fit = r.fit; reader = r; start = x }
        }
        if (fit <= 0f) return false
        var frames = 0
        val hdlc = Hdlc(Hdlc.AX25_MAX_BITS, scrambled = true) { bits, count -> frames++; onFrame(bits, count) }
        fun level(k: Int) = hdlc.level(if (soft[k] > 0) 1 else 0, abs(soft[k]))
        // From there back to the start, then on to the end, each over the other's first bits, which are read without what led to them.
        val before = reader.read(tape.re, tape.im, to, start + (SEAM - 1) * SPB, SPB, turn, ((start - at) / SPB).toInt() - 1 + SEAM, soft, back = true, trust = 8)
        for (k in before - 1 downTo SEAM) level(k)
        val after = reader.read(tape.re, tape.im, to, start - SEAM * SPB, SPB, turn, ((to - start) / SPB).toInt() + SEAM, soft, trust = 8)
        for (k in SEAM until after) level(k)
        return frames > 0
    }

    private companion object {
        /** Samples a bit, at 50 kS/s. */
        const val SPB = 50_000.0 / 9600
        /** The power is looked at in steps of 2.5 ms, averaged over four of them. */
        const val STEP = 125
        const val WINDOW = 4
        /** Steps of noise (40 ms) before a burst can be told from it. */
        const val SETTLE = 16
        /**
         * How far over the noise a burst opens and closes: noise alone strays 4 % over 10 ms, and a signal at 5 dB per bit, below what
         * can be read, adds 60 % in this channel.
         */
        const val OPEN = 1.35
        const val CLOSE = 1.2
        /** The longest piece read at once, 1.6 s, and the longest frame, 0.35 s. */
        const val LONGEST = 80_000
        const val LEAD = 17_500
        /** What transmitters use, in Hz: 3 kHz in a 25 kHz channel, down to a quarter of the bit rate. */
        val DEVIATIONS = doubleArrayOf(2_400.0, 3_000.0, 3_600.0)
        /** Clocks tried in a bit, and the bits they are judged on, at three places. */
        const val CLOCKS = 5
        const val FIRST = 96
        const val SEAM = 16
    }
}
