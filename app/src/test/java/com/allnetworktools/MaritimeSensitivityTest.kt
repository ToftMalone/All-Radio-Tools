package com.allnetworktools

import com.allnetworktools.data.sdr.Navtex
import com.allnetworktools.data.sdr.Sarsat
import com.allnetworktools.data.sdr.SarsatBurst
import com.allnetworktools.data.sdr.SarsatReceiver
import com.allnetworktools.data.sdr.NavtexMessage
import com.allnetworktools.data.sdr.NavtexReceiver
import com.allnetworktools.data.sdr.WefaxSignal
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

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

    /** One long-message burst at 1 MS/s (as the app feeds the receiver), 22 kHz below the centre, [cn0] dB-Hz. */
    private fun sarsat(cn0: Double, seed: Long, driftHz: Double = 0.0): Sarsat.Beacon? {
        val bits = Sarsat.encode(true, 227, 7, (123L shl 14) or 4567, 43.6047, 1.4442)
        val fs = 1_000_000.0
        val pad = 500_000
        val spb = fs / Sarsat.BIT_RATE
        val pre = (0.16 * fs).toInt()
        val len = pre + (bits.size * spb).toInt()
        val n = 2 * pad + len
        val sd = Math.sqrt(fs / Math.pow(10.0, cn0 / 10) / 2)
        val rnd = java.util.Random(seed)
        val re = FloatArray(n); val im = FloatArray(n)
        var ph = rnd.nextDouble() * 2 * PI
        for (i in 0 until n) {
            val k = i - pad
            var mod = 0.0
            if (k in pre until len) {
                val t = (k - pre) / spb
                val b = bits[t.toInt()]
                mod = if ((t - t.toInt() < 0.5) == (b == 1)) 1.1 else -1.1
            }
            ph += 2 * PI * (-22_000.0 + 7.0 + driftHz * k / fs) / fs
            val a = if (k in 0 until len) 1.0 else 0.0
            re[i] = (a * cos(ph + mod) + sd * rnd.nextGaussian()).toFloat()
            im[i] = (a * sin(ph + mod) + sd * rnd.nextGaussian()).toFloat()
        }
        val got = ArrayList<SarsatBurst>()
        val rx = SarsatReceiver(fs) { got += it }
        var o = 0
        while (o < n) { val k = minOf(65536, n - o); rx.feed(re.copyOfRange(o, o + k), im.copyOfRange(o, o + k), k); o += k }
        return got.firstOrNull()?.beacon
    }

    private val sarsatId = Sarsat.decode(Sarsat.encode(true, 227, 7, (123L shl 14) or 4567, 43.6047, 1.4442))!!.hexId

    /**
     * Measured before (differential detection, the burst cut 6 blocks after the last block its line stood out in): 40 of 40
     * at 38 dB-Hz, 35 at 37, 19 at 36, none at 35 (with 4 wrong identities from BCH miscorrections), none at 34. Now: 40 of
     * 40 at 34, 39 at 33, 29 at 32, 7 at 31: some 4.4 dB further, and no wrong identity in 240 bursts from 30 to 36 dB-Hz.
     */
    @Test fun sarsatWeakBurst() {
        assertTrue((0 until 20).count { sarsat(33.0, 300L + it)?.hexId == sarsatId } >= 17)
    }

    @Test fun sarsatWeakBurstsGiveNoWrongIdentity() {
        for (cn0 in listOf(35.0, 31.0)) repeat(20) {
            val b = sarsat(cn0, 300L + it)
            assertTrue("$cn0 dB-Hz: ${b?.hexId}", b == null || b.hexId == sarsatId)
        }
    }
}
