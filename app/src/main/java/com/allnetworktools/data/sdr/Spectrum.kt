package com.allnetworktools.data.sdr

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.log10

/**
 * Averaged power spectrum of HackRF I/Q bytes: Blackman-Harris window, DC removed, FFT-shifted so bin 0 is the
 * lowest frequency, in dBFS (a full-scale tone reads 0 dB).
 */
class SpectrumAnalyzer(val size: Int) {
    private val fft = Fft(size)
    private val window = FloatArray(size) { i ->
        val x = 2 * PI * i / (size - 1)
        (0.35875 - 0.48829 * cos(x) + 0.14128 * cos(2 * x) - 0.01168 * cos(3 * x)).toFloat()
    }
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
