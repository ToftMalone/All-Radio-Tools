package com.allnetworktools

import com.allnetworktools.data.sdr.Js8
import com.allnetworktools.data.sdr.WefaxSignal
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class Js8Test {
    @Test fun codeRoundTrip() {
        val b = Js8.frameBits(Js8.packHeartbeat("F4ABC", "JN18"), 3)
        assertTrue(Js8.checkCrc(b))
        val cw = Js8.encode174(b)
        val llr = FloatArray(174) { if (cw[it] == 1) 4f else -4f }
        for (i in 0 until 174 step 13) llr[i] = -llr[i] * 0.3f
        val (dec, bad) = Js8.ldpcDecode(llr)
        assertEquals(0, bad)
        assertTrue(dec.copyOfRange(87, 174).contentEquals(b))
    }

    @Test fun messagesUnpack() {
        assertEquals("F4ABC: @HB HEARTBEAT JN18", Js8.unpack(Js8.packHeartbeat("F4ABC", "JN18"), 0)!!.text)
        assertEquals("F4ABC: @ALLCALL CQ CQ CQ JN18", Js8.unpack(Js8.packHeartbeat("F4ABC", "JN18", 0), 0)!!.text)
        assertEquals("F4ABC: KN4CRD SNR -12", Js8.unpack(Js8.packDirected("F4ABC", "KN4CRD", 25, -12), 0)!!.text)
        assertEquals("HELLO PARIS", Js8.unpack(Js8.packData("HELLO PARIS"), 0)!!.text)
    }

    @Test fun slotDecodes() {
        val a = Js8.frameBits(Js8.packHeartbeat("F4ABC", "JN18", 0), 3)
        val b = Js8.frameBits(Js8.packDirected("DL1XYZ", "F4ABC", 25, 5), 3)
        val (r1, i1) = Js8.modulate(a, 1_200.0)
        val (r2, i2) = Js8.modulate(b, 1_650.0, startS = 0.9)
        val re = FloatArray(r1.size) { r1[it] * 0.3f + r2[it] * 0.2f }
        val im = FloatArray(r1.size) { i1[it] * 0.3f + i2[it] * 0.2f }
        WefaxSignal.noisy(re, im, 0.5f)
        val got = Js8.decode(re, im, re.size)
        val texts = got.map { it.text }
        assertTrue(texts.toString(), "F4ABC: @ALLCALL CQ CQ CQ JN18" in texts)
        assertTrue(texts.toString(), "DL1XYZ: F4ABC SNR +05" in texts)
        assertEquals(1_200f, got.first { it.from == "F4ABC" }.freqHz, 7f)
    }
}
