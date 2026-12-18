package com.allnetworktools

import com.allnetworktools.data.sdr.Navtex
import com.allnetworktools.data.sdr.NavtexMessage
import com.allnetworktools.data.sdr.NavtexReceiver
import com.allnetworktools.data.sdr.WefaxSignal
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Weak-signal measurements for the maritime decoders (NAVTEX, DSC, AIS, COSPAS-SARSAT). */
class MaritimeSensitivityTest {
    private val msg = "ZCZC FA12\nCULLERCOATS RADIO\nGALE WARNING 1234 UTC\nTHAMES DOVER SW 8 TO SEVERE GALE 9\nNNNN\n"

    private fun navtex(sd: Float, seed: Long, offsetHz: Double = 0.0): Boolean {
        val bits = Navtex.bits(Navtex.slots(Navtex.encode(msg), phasing = 40))
        val (re, im) = NavtexReceiver.modulate(bits, 1_000.0 + offsetHz)
        WefaxSignal.noisy(re, im, sd, seed)
        val got = ArrayList<NavtexMessage>()
        val rx = NavtexReceiver { got += it }
        var off = 0
        while (off < re.size) { val n = minOf(4096, re.size - off); rx.feed12k(re.copyOfRange(off, off + n), im.copyOfRange(off, off + n), n); off += n }
        rx.flush()
        return got.any { it.text.contains("GALE WARNING 1234 UTC") && it.text.contains("THAMES DOVER SW 8 TO SEVERE GALE 9") }
    }

    /**
     * Measured before the matched filters (discriminator integrated over each bit): at noise 2.5, 8 of 20 copies read
     * whole, and none from 2.75 up; 25 Hz off tune the same; 40 Hz off, 15 of 20 at 2.0 and none from 2.5. Now: 20 of
     * 20 up to 3.0 on tune (7 at 3.5, about 2.8 dB further), 19 at 3.0 25 Hz off (AFC), 13 at 2.75 40 Hz off.
     */
    @Test fun navtexWeakSignal() {
        assertTrue((0 until 20).count { navtex(3f, 100L + it) } >= 18)
        assertTrue((0 until 20).count { navtex(3f, 100L + it, 25.0) } >= 16)
        assertTrue((0 until 20).count { navtex(2.5f, 100L + it, 40.0) } >= 16)
    }

    @Test fun navtexNoiseAloneGivesNoMessage() {
        val n = 12_000 * 120
        val re = FloatArray(n); val im = FloatArray(n)
        WefaxSignal.noisy(re, im, 1f, 9)
        val got = ArrayList<NavtexMessage>()
        val rx = NavtexReceiver { got += it }
        var off = 0
        while (off < n) { val k = minOf(4096, n - off); rx.feed12k(re.copyOfRange(off, off + k), im.copyOfRange(off, off + k), k); off += k }
        rx.flush()
        assertEquals(emptyList<NavtexMessage>(), got)
    }
}
