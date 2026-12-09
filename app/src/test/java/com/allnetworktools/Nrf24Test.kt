package com.allnetworktools

import com.allnetworktools.data.sdr.Nrf24
import com.allnetworktools.data.sdr.Nrf24Demod
import com.allnetworktools.data.sdr.Nrf24Kind
import com.allnetworktools.data.sdr.Nrf24Packet
import com.allnetworktools.data.sdr.WefaxSignal
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class Nrf24Test {
    private val addr = byteArrayOf(0x7B, 0x1A, 0x5C, 0x33, 0x07)

    /** A Logitech mouse movement frame: 10 bytes, the last making the sum zero. */
    private fun mouse(): ByteArray {
        val p = byteArrayOf(0x00, 0xC2.toByte(), 0, 0, 0x10, 0xF0.toByte(), 0x01, 0, 0, 0)
        val sum = p.sumOf { it.toInt() and 0xFF }
        p[9] = ((-sum) and 0xFF).toByte()
        return p
    }

    @Test fun parseFindsTheAddressLengthByTheCrc() {
        val bits = Nrf24.airBits(addr, mouse())
        val pkt = Nrf24.parse(bits.copyOfRange(8, bits.size) + IntArray(64), bits.size - 8 + 64, 5, 0f)!!
        assertEquals("7B:1A:5C:33:07", pkt.addressText)
        assertTrue(pkt.payload.contentEquals(mouse()))
        assertEquals(Nrf24Kind.LogitechMouse, Nrf24.kind(pkt.payload))
        assertTrue(Nrf24.unencryptedMouse(Nrf24.kind(pkt.payload)))
    }

    @Test fun demodulatorFindsPacketsInNoise() {
        val got = ArrayList<Nrf24Packet>()
        val d = Nrf24Demod { got += it }
        repeat(3) {
            val (re, im) = Nrf24.modulate(Nrf24.airBits(addr, mouse(), pid = it), leadBits = 1_000)
            WefaxSignal.noisy(re, im, 0.15f, seed = it.toLong())
            d.feed(re, im, re.size)
        }
        assertEquals(3, got.size)
        assertEquals("7B:1A:5C:33:07", got[0].addressText)
        // Noise alone gives nothing.
        val n = 400_000
        val r = java.util.Random(9)
        val before = got.size
        d.feed(FloatArray(n) { r.nextGaussian().toFloat() * 0.2f }, FloatArray(n) { r.nextGaussian().toFloat() * 0.2f }, n)
        assertEquals(before, got.size)
    }
}
