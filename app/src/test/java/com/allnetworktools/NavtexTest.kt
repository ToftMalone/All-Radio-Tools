package com.allnetworktools

import com.allnetworktools.data.sdr.Navtex
import com.allnetworktools.data.sdr.NavtexDecoder
import com.allnetworktools.data.sdr.NavtexMessage
import com.allnetworktools.data.sdr.NavtexReceiver
import com.allnetworktools.data.sdr.WefaxSignal
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NavtexTest {
    private val msg = "ZCZC FA12\nCULLERCOATS RADIO\nGALE WARNING 1234 UTC\nTHAMES DOVER SW 8 TO SEVERE GALE 9\nNNNN\n"

    @Test fun everyWordHasFourMarks() {
        Navtex.encode(msg).forEach { assertTrue(Navtex.valid(it)) }
    }

    @Test fun decoderReadsAMessageFromBitsEvenWithDamage() {
        val bits = Navtex.bits(Navtex.slots(Navtex.encode(msg)))
        // Every 40th bit flipped: the time diversity repairs them.
        val soft = FloatArray(bits.size) { if (it % 40 == 17) (if (bits[it] == 1) -0.3f else 0.3f) else (if (bits[it] == 1) 1f else -1f) }
        val got = ArrayList<NavtexMessage>()
        val d = NavtexDecoder(clock = { 0L }) { got += it }
        repeat(13) { d.pushBit(-1f) }
        soft.forEach { d.pushBit(it) }
        repeat(400) { d.pushBit(if (it % 2 == 0) 1f else -1f) }
        d.flush()
        val m = got.first()
        assertEquals('F', m.station); assertEquals('A', m.subject); assertEquals("12", m.number)
        assertTrue(m.complete)
        assertTrue(m.text, m.text.contains("GALE WARNING 1234 UTC"))
        assertTrue(m.text, m.text.contains("SEVERE GALE 9"))
    }

    @Test fun receiverFromTonesEitherSense() {
        for (invert in listOf(false, true)) {
            val bits = Navtex.bits(Navtex.slots(Navtex.encode(msg), phasing = 40)).map { if (invert) 1 - it else it }.toIntArray()
            val (re, im) = NavtexReceiver.modulate(bits, 1_030.0)
            WefaxSignal.noisy(re, im, 0.4f)
            val got = ArrayList<NavtexMessage>()
            val rx = NavtexReceiver { got += it }
            var off = 0
            while (off < re.size) { val n = minOf(4096, re.size - off); rx.feed12k(re.copyOfRange(off, off + n), im.copyOfRange(off, off + n), n); off += n }
            rx.flush()
            assertTrue("invert $invert: ${got.map { it.text }}", got.any { it.text.contains("GALE WARNING") })
        }
    }
}
