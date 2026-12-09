package com.allnetworktools

import com.allnetworktools.data.sdr.CwDecoder
import com.allnetworktools.data.sdr.Psk31Decoder
import com.allnetworktools.data.sdr.WefaxSignal
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HfTextTest {
    private fun run(feed: (FloatArray, FloatArray, Int) -> Unit, re: FloatArray, im: FloatArray) {
        var off = 0
        while (off < re.size) { val n = minOf(4096, re.size - off); feed(re.copyOfRange(off, off + n), im.copyOfRange(off, off + n), n); off += n }
    }

    @Test fun cwAtTwoSpeeds() {
        for (wpm in listOf(15.0, 25.0)) {
            val text = "CQ CQ DE F4ABC F4ABC K"
            val (re, im) = CwDecoder.modulate("VVV $text $text", wpm, 650.0)
            WefaxSignal.noisy(re, im, 0.15f)
            val out = StringBuilder()
            val d = CwDecoder { out.append(it) }
            run(d::feed, re, im)
            assertTrue("$wpm: $out", out.contains("DE F4ABC F4ABC K"))
            assertEquals(wpm, d.wpm, wpm * 0.2)
        }
    }

    @Test fun psk31() {
        val text = "CQ CQ de F4ABC pse k "
        val (re, im) = Psk31Decoder.modulate(text + text + text, 1_234.0)
        WefaxSignal.noisy(re, im, 0.3f)
        val out = StringBuilder()
        val d = Psk31Decoder { out.append(it) }
        run(d::feed, re, im)
        assertTrue(out.toString(), out.contains("CQ CQ de F4ABC pse k"))
        assertEquals(1_234.0, d.carrierHz, 3.0)
    }
}
