package com.allnetworktools

import com.allnetworktools.data.sdr.Ysf
import com.allnetworktools.data.sdr.YsfEvent
import com.allnetworktools.data.sdr.YsfReader
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** YSF V/D mode 2 transmissions as the carrier weakens: the voice frames played. */
class YsfSensitivityTest {
    /** Ten transmissions (header, six communication frames, terminator) at amplitude [amp] (see [FskAir]): (headers, voice frames). */
    private fun heard(amp: Double): Pair<Int, Int> {
        var hdr = 0
        var voice = 0
        for (t in 0 until 10) {
            val rx = YsfReader { e ->
                if (e is YsfEvent.Header) { hdr++; assertEquals("F4ABC", e.src) } else voice++
            }
            val sym = ArrayList<Int>()
            sym += Ysf.headerFrame(0, "ALL", "F4ABC").toList()
            for (f in 0 until 6) sym += Ysf.vd2Frame(f, ByteArray(10), { IntArray(49) { k -> (k * 3 + f) % 2 } }).toList()
            sym += Ysf.headerFrame(2, "ALL", "F4ABC").toList()
            for (x in FskAir.hz(sym.toIntArray(), 4800.0, 900.0, amp, t.toLong())) rx.push(x)
        }
        return hdr to voice
    }

    /**
     * Amplitude 1.1 (C/N about 3.8 dB in 12.5 kHz): 170 of the 300 voice frames were played before, 250 now; 0.95
     * (2.6 dB): 110 before, 225 now. A frame whose sync the search missed is read where it is due, and a voice frame
     * whose FICH fails on the frame clock is played with the last FICH. Of those 225, 15 were not voice (issue #40,
     * sounds with no voice on the air): two terminators whose FICH failed, played as five frames of noise each, and a
     * frame of noise; the terminator is now read as such, and a frame taken on the last FICH whose repeated bits
     * disagree as noise's do is not played: 210 now.
     */
    @Test fun weakVoiceIsPlayed() {
        val (_, v11) = heard(1.1)
        val (_, v095) = heard(0.95)
        println("YSF voice frames: amplitude 1.1 $v11, 0.95 $v095 of 300")
        assertTrue("1.1: $v11", v11 >= 230)
        assertTrue("0.95: $v095", v095 >= 190)
        // A clean transmission: every frame once, nothing more.
        assertEquals(20 to 300, heard(4.0))
    }

    /** Noise alone, and strong random 4FSK, give nothing. */
    @Test fun noiseGivesNothing() {
        var ev = 0
        val rx = YsfReader { ev++ }
        val rnd = java.util.Random(5)
        for (x in FskAir.hz(IntArray(4800 * 30) { 0 }, 4800.0, 900.0, 0.0, 77)) rx.push(x)
        val junk = IntArray(4800 * 30) { intArrayOf(-3, -1, 1, 3)[rnd.nextInt(4)] }
        for (x in FskAir.hz(junk, 4800.0, 900.0, 4.0, 78)) rx.push(x)
        assertEquals(0, ev)
    }
}
