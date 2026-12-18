package com.allnetworktools

import com.allnetworktools.data.sdr.AptDecoder
import com.allnetworktools.data.sdr.AptImage
import com.allnetworktools.data.sdr.WefaxSignal
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AptSensitivityTest {
    /** [lines] lines after a third of a line of noise words, FM at 48 kHz with Gaussian noise [noise]: lines, synced, and the picture's error. */
    private fun run(lines: Int, noise: Float, seed: Long): Triple<Int, Int, Double> {
        val lead = 700
        val words = FloatArray(lead + lines * AptImage.WIDTH)
        val r = java.util.Random(seed)
        for (i in 0 until lead) words[i] = r.nextFloat()
        val truth = FloatArray(AptImage.WIDTH)
        for (l in 0 until lines) {
            val line = AptDecoder.line({ x -> x / 909f }, { x -> 1 - x / 909f })
            line.copyInto(words, lead + l * AptImage.WIDTH)
            if (l == 0) line.copyInto(truth)
        }
        val (re, im) = AptDecoder.modulate(words, dopplerHz = 1_500.0)
        WefaxSignal.noisy(re, im, noise, seed)
        val d = AptDecoder(clock = { 0L }) { }
        var off = 0
        while (off < re.size) { val n = minOf(8192, re.size - off); d.feed(re.copyOfRange(off, off + n), im.copyOfRange(off, off + n), n); off += n }
        val img = d.take() ?: return Triple(0, 0, 1.0)
        // How far the picture of channel A is from the truth: mean absolute error of the grey levels in its middle.
        val g = img.grey()
        var err = 0.0; var cnt = 0
        for (y in 0 until img.lines) for (x in 136 until 936 step 8) { err += kotlin.math.abs((g[y * AptImage.WIDTH + x].toInt() and 0xFF) / 255.0 - truth[x]); cnt++ }
        return Triple(img.lines, img.synced, err / maxOf(1, cnt))
    }

    private fun noiseLines(seconds: Int, seed: Long): Int {
        val r = java.util.Random(seed)
        val d = AptDecoder(clock = { 0L }) { }
        val re = FloatArray(48_000); val im = FloatArray(48_000)
        repeat(seconds) {
            for (i in re.indices) { re[i] = r.nextGaussian().toFloat(); im[i] = r.nextGaussian().toFloat() }
            d.feed(re, im, re.size)
        }
        return d.take()?.lines ?: 0
    }

    /**
     * Sync A and B together, a lock confirmed one line later: at noise 0.8, sync A alone gave 24, 28 and 29 of the 29
     * lines (21, 25, 26 found by their sync), now 29 each, all synced; at 1.0, 18, 10 and 23 lines (3, 3, 2 synced), now
     * 22, 28 and 29 (16, 16, 20 synced).
     */
    @Test fun weakerPassesKeepTheirLines() {
        val weak = (1L..3L).map { run(30, 1.0f, it) }
        assertTrue(weak.toString(), weak.sumOf { it.first } >= 70)
        assertTrue(weak.toString(), weak.sumOf { it.second } >= 40)
        val fair = (1L..3L).map { run(30, 0.8f, it) }
        assertTrue(fair.toString(), fair.all { it.first == 29 && it.second >= 28 })
    }

    /** Noise alone: sync A alone locked onto it (some 110 lines of noise a minute), the two syncs and the check do not. */
    @Test fun noiseGivesNoLines() {
        for (seed in 1L..5L) assertEquals("seed $seed", 0, noiseLines(60, seed))
    }
}
