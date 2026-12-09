package com.allnetworktools

import com.allnetworktools.data.sdr.Baudot
import com.allnetworktools.data.sdr.RttyDecoder
import com.allnetworktools.data.sdr.RttyMode
import com.allnetworktools.data.sdr.WefaxDecoder
import com.allnetworktools.data.sdr.WefaxPicture
import com.allnetworktools.data.sdr.WefaxSignal
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.sin

class HfModemsTest {
    @Test fun baudotRoundTrip() {
        val b = Baudot()
        val text = "CQ CQ DE F4ABC 73"
        val out = StringBuilder()
        var fig = false
        b.decode(Baudot.LTRS)
        for (ch in text) {
            val (code, f) = Baudot.encode(ch)!!
            if (ch != ' ' && f != fig) { b.decode(if (f) Baudot.FIGS else Baudot.LTRS); fig = f }
            b.decode(code)?.let { out.append(it) }
            if (ch == ' ') fig = false
        }
        assertEquals(text, out.toString())
    }

    private fun rtty(mode: RttyMode, centre: Double, noise: Float): String {
        val text = "WX FORECAST GERMAN BIGHT 5 TO 6 CQ DE DDK9 "
        val (re, im) = RttyDecoder.modulate(text + text + text, mode, centre, idleBits = 60)
        WefaxSignal.noisy(re, im, noise)
        val out = StringBuilder()
        val d = RttyDecoder(mode) { out.append(it) }
        var off = 0
        while (off < re.size) { val n = minOf(4096, re.size - off); d.feed(re.copyOfRange(off, off + n), im.copyOfRange(off, off + n), n); off += n }
        assertEquals(centre, d.centreHz, 15.0)
        return out.toString()
    }

    @Test fun rttyHamAndWeatherDecodeWithTheTonesFoundByThemselves() {
        assertTrue(rtty(RttyMode.Ham, 915.0, 0.3f).contains("WX FORECAST GERMAN BIGHT 5 TO 6 CQ DE DDK9"))
        assertTrue(rtty(RttyMode.Weather, 1_800.0, 0.3f).contains("WX FORECAST GERMAN BIGHT 5 TO 6 CQ DE DDK9"))
    }

    @Test fun wefaxStartPhasingPictureStop() {
        val rate = WefaxDecoder.RATE
        val w = WefaxDecoder.WIDTH
        val levels = ArrayList<Float>()
        // 2 s of nothing in particular, 5 s of start tone (300 Hz black/white).
        repeat(2 * rate) { levels += 0.5f }
        repeat(5 * rate) { levels += if ((it * 300 * 2 / rate) % 2 == 0) 1f else 0f }
        // Phasing: black lines with a white pulse (5 %) whose middle is 300 pixels into our lines.
        val pulseMid = 300
        repeat(60) { repeat(w) { x -> levels += if (kotlin.math.abs(x - pulseMid) <= w / 40) 1f else 0f } }
        // The chart: a horizontal gradient, aligned on the pulse's middle.
        repeat(100) { repeat(w) { x -> levels += (((x - pulseMid + w) % w).toFloat() / w) } }
        repeat(5 * rate) { levels += if ((it * 450 * 2 / rate) % 2 == 0) 1f else 0f }
        val (re, im) = WefaxSignal.complex(levels.toFloatArray())
        WefaxSignal.noisy(re, im, 0.2f)
        var last: WefaxPicture? = null
        val d = WefaxDecoder(clock = { 0L }) { last = it }
        var off = 0
        while (off < re.size) { val n = minOf(8192, re.size - off); d.feed(re.copyOfRange(off, off + n), im.copyOfRange(off, off + n), n); off += n }
        val p = last!!
        assertTrue(p.done)
        assertEquals(300.0, d.lastStartTone, 0.1)
        assertTrue("lines ${p.lines}", p.lines in 150..175)
        // The lines begin at the pulse's middle (within the filters' delay of a few pixels).
        assertEquals(pulseMid.toDouble(), p.offset.toDouble(), 20.0) // the filters delay every line by about 12 pixels
        // In a chart line, the grey rises from the line start to its end.
        val row = 60 + 30
        fun px(x: Int) = p.pixels[row * w + (p.offset + x) % w].toInt() and 0xFF
        assertTrue("${px(150)} < ${px(750)} < ${px(1350)}", px(150) + 40 < px(750) && px(750) + 40 < px(1350))
        sin(0.0)
    }
}
