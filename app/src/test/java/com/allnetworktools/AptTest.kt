package com.allnetworktools

import com.allnetworktools.data.sdr.AptDecoder
import com.allnetworktools.data.sdr.AptImage
import com.allnetworktools.data.sdr.WefaxSignal
import org.junit.Assert.assertTrue
import org.junit.Test

class AptTest {
    @Test fun linesAreFoundByTheirSyncAndKeepThePicture() {
        // Half a line of noise first: the decoder must find where lines begin.
        val lines = 40
        val words = FloatArray(AptImage.WIDTH / 2 + lines * AptImage.WIDTH)
        val r = java.util.Random(3)
        for (i in 0 until AptImage.WIDTH / 2) words[i] = r.nextFloat()
        for (l in 0 until lines) {
            val line = AptDecoder.line({ x -> x / 909f }, { x -> 1 - x / 909f })
            line.copyInto(words, AptImage.WIDTH / 2 + l * AptImage.WIDTH)
        }
        val (re, im) = AptDecoder.modulate(words, dopplerHz = 2_500.0)
        WefaxSignal.noisy(re, im, 0.15f)
        val d = AptDecoder(clock = { 0L }) { }
        var off = 0
        while (off < re.size) { val n = minOf(8192, re.size - off); d.feed(re.copyOfRange(off, off + n), im.copyOfRange(off, off + n), n); off += n }
        val img = d.take()!!
        assertTrue("lines ${img.lines}", img.lines >= lines - 3)
        assertTrue("synced ${img.synced}", img.synced >= img.lines - 2)
        val g = img.grey()
        // Channel A darkens to the left, channel B to the right, in a middle line.
        val y = img.lines / 2
        fun px(x: Int) = g[y * AptImage.WIDTH + x].toInt() and 0xFF
        assertTrue("A ${px(86 + 50)} ${px(86 + 850)}", px(86 + 50) + 60 < px(86 + 850))
        assertTrue("B ${px(1126 + 50)} ${px(1126 + 850)}", px(1126 + 50) > px(1126 + 850) + 60)
        // Sync A is at the line's start: its first white words.
        assertTrue(px(5) > 150 && px(2) < 100)
    }
}
