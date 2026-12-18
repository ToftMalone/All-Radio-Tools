package com.allnetworktools

import com.allnetworktools.data.sdr.Nrf24
import com.allnetworktools.data.sdr.Nrf24Demod
import com.allnetworktools.data.sdr.Nrf24Packet
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/** How far the 2.4 GHz and sub-GHz IoT receivers hear: packets decoded as the signal sinks into the noise. */
class IotSensitivityTest {
    private val addr = byteArrayOf(0x7B, 0x1A, 0x5C, 0x33, 0x07)

    private fun mouse(k: Int): ByteArray {
        val p = byteArrayOf(0x00, 0xC2.toByte(), k.toByte(), 0, 0x10, 0xF0.toByte(), 0x01, 0, 0, 0)
        p[9] = ((-p.sumOf { it.toInt() and 0xFF }) and 0xFF).toByte()
        return p
    }

    /** nRF24 packets of unit amplitude decoded out of [count], over complex noise of [sigma] per component at 8 MS/s, offset by [cfoHz]. */
    private fun nrfHeard(sigma: Double, cfoHz: Double, count: Int, seed: Long): Int {
        val rnd = java.util.Random(seed)
        val got = ArrayList<Nrf24Packet>()
        val d = Nrf24Demod { got += it }
        for (k in 0 until count) {
            val (re, im) = Nrf24.modulate(Nrf24.airBits(addr, mouse(k), pid = k and 3), leadBits = 300 + rnd.nextInt(40))
            for (i in re.indices) {
                val ph = 2 * PI * cfoHz * i / 8e6
                val c = cos(ph); val s = sin(ph)
                val r = re[i] * c - im[i] * s; val q = re[i] * s + im[i] * c
                re[i] = (r + sigma * rnd.nextGaussian()).toFloat(); im[i] = (q + sigma * rnd.nextGaussian()).toFloat()
            }
            d.feed(re, im, re.size)
        }
        got.forEach { g -> assertTrue("a wrong packet ${g.addressText} ${g.payload.joinToString(",")} at sigma $sigma", g.addressText == "7B:1A:5C:33:07" && (0 until count).any { mouse(it).contentEquals(g.payload) }) }
        return got.size
    }

    /**
     * Measured before the channel filter and the carrier offset tracking: 1/40 at sigma 0.25 (in-band SNR about 10 dB)
     * with no offset, 3/40 at sigma 0.2 with 60 kHz; now 29/40 and 40/40.
     */
    @Test fun nrf24HearsFurther() {
        val a = nrfHeard(0.25, 0.0, 40, 5)
        val b = nrfHeard(0.2, 60_000.0, 40, 5)
        val c = nrfHeard(0.25, 60_000.0, 40, 5)
        println("NRF sigma 0.25: $a/40, sigma 0.2 at 60 kHz: $b/40, sigma 0.25 at 60 kHz: $c/40")
        assertTrue("$a", a >= 24)
        assertTrue("$b", b >= 36)
        assertTrue("$c", c >= 26)
    }

    /** Packets drowned in noise (the old demodulator once took a wrong one out of these) and noise alone give nothing wrong. */
    @Test fun nrf24NoWrongPacketInNoise() {
        for (s in doubleArrayOf(0.5, 0.6, 0.7, 0.8, 1.0)) nrfHeard(s, 30_000.0, 60, 7 + (s * 10).toLong())
        val got = ArrayList<Nrf24Packet>()
        val d = Nrf24Demod { got += it }
        val rnd = java.util.Random(3)
        val n = 1 shl 16
        val re = FloatArray(n); val im = FloatArray(n)
        for (round in 0 until 240) {
            // Steady noise, and now and then a louder stretch as when a Wi-Fi burst goes by.
            val sd = if (round % 8 == 7) 0.6f else 0.05f + 0.01f * (round % 5)
            for (i in 0 until n) { re[i] = rnd.nextGaussian().toFloat() * sd; im[i] = rnd.nextGaussian().toFloat() * sd }
            d.feed(re, im, n)
        }
        assertEquals(0, got.size)
    }
}
