package com.allnetworktools

import com.allnetworktools.data.sdr.Mt63
import com.allnetworktools.data.sdr.Mt63Decoder
import com.allnetworktools.data.sdr.WefaxSignal
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class Mt63Test {
    @Test fun walshAndInterleaverRoundTrip() {
        for (code in listOf(0, 1, 65, 77, 127)) assertEquals(code, Mt63.walshDecode(Mt63.walshEncode(code).map { it.toFloat() }.toFloatArray()).first)
        val enc = Mt63.Encoder(false)
        val de = Mt63.Deinterleaver(false)
        val text = "HELLO MT63 WORLD " + " ".repeat(40)
        val out = StringBuilder()
        for (c in text) {
            val bits = enc.process(c.code)
            // Soft values as the receiver makes them: > 0 when the Walsh bit is 0 (phase reversed).
            de.push(FloatArray(64) { if (bits[it] == 0) 1f else -1f })?.let { (code, conf) -> if (conf > 5 && code in 32..126) out.append(code.toChar()) }
        }
        assertTrue(out.toString(), out.contains("HELLO MT63 WORLD"))
    }

    @Test fun receiverFromAudio() {
        val text = "CQ CQ DE F4ABC MT63 TEST "
        val (re, im) = Mt63.modulate(text + text, 1000, 1_480.0)
        WefaxSignal.noisy(re, im, 0.3f)
        val out = StringBuilder()
        val d = Mt63Decoder(1000) { out.append(it) }
        var off = 0
        while (off < re.size) { val n = minOf(4096, re.size - off); d.feed(re.copyOfRange(off, off + n), im.copyOfRange(off, off + n), n); off += n }
        assertTrue("got '$out'", out.contains("DE F4ABC MT63 TEST"))
    }
}
