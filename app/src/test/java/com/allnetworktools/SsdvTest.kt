package com.allnetworktools

import com.allnetworktools.data.sdr.Ssdv
import com.allnetworktools.data.sdr.SsdvReceiver
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class SsdvTest {
    private val w = 64
    private val h = 48
    private val picture = IntArray(w * h) { i ->
        val x = i % w; val y = i / w
        val r = (x * 4) and 255; val g = (y * 5) and 255; val b = if ((x / 16 + y / 16) % 2 == 0) 200 else 40
        (0xFF shl 24) or (r shl 16) or (g shl 8) or b
    }

    private fun close(img: Ssdv.Image, tol: Int): Double {
        var bad = 0
        for (i in picture.indices) {
            val a = picture[i]; val b = img.pixels[i]
            for (sh in intArrayOf(16, 8, 0)) if (abs(((a shr sh) and 255) - ((b shr sh) and 255)) > tol) { bad++; break }
        }
        return bad.toDouble() / picture.size
    }

    @Test
    fun packetsRoundTrip() {
        assertEquals("F4ABC", Ssdv.decodeCallsign(Ssdv.encodeCallsign("F4ABC")))
        val pk = Ssdv.encode("F4ABC", 7, w, h, picture, quality = 6)
        assertTrue(pk.size >= 2)
        val first = Ssdv.check(pk[0].copyOf())!!
        assertEquals("F4ABC", first.callsign)
        assertEquals(64, first.width)
        // a damaged packet is mended by its Reed-Solomon code
        val hurt = pk[1].copyOf(); for (i in 20 until 30) hurt[i] = (hurt[i].toInt() xor 0x5A).toByte()
        assertNotNull(Ssdv.check(hurt))
        val img = Ssdv.Image("F4ABC", 7, w, h, first.quality, first.mcuMode)
        for (p in pk) { val c = p.copyOf(); img.feed(c, Ssdv.check(c)!!) }
        assertTrue(img.complete)
        assertTrue("mismatch ${close(img, 40)}", close(img, 40) < 0.05)
    }

    @Test
    fun receivesOverFsk() {
        val pk = Ssdv.encode("F4ABC", 3, w, h, picture, quality = 4)
        val got = ArrayList<Ssdv.Info>()
        val rx = SsdvReceiver { _, i -> got += i }
        for (p in pk) {
            val (re, im) = SsdvReceiver.modulate(p, 600)
            rx.feed(re, im, re.size)
        }
        assertEquals(pk.size, got.size)
        assertEquals("F4ABC", got[0].callsign)
    }

    /** A first packet re-signed (no-FEC type, fresh CRC) after its size bytes are set to [w16] × [h16] units of 16. */
    private fun sized(w16: Int, h16: Int, id: Int = 7): ByteArray {
        val p = Ssdv.encode("F4ABC", id, w, h, picture)[0].copyOf()
        p[1] = 0x67; p[9] = w16.toByte(); p[10] = h16.toByte()
        val n = Ssdv.PKT - 4 - 1
        val c = Ssdv.crc32(p, 1, n)
        p[1 + n] = (c ushr 24).toByte(); p[2 + n] = (c ushr 16).toByte(); p[3 + n] = (c ushr 8).toByte(); p[4 + n] = c.toByte()
        return p
    }

    @Test
    fun aHugePictureIsRefused() {
        // 4080 × 4080, the most the header can say: 117 MB to decode, an OutOfMemoryError on the first packet.
        assertNull(Ssdv.check(sized(255, 255)))
        // A real size still passes.
        assertEquals(1920, Ssdv.check(sized(120, 68))!!.width)
    }

    @Test
    fun thePicturesKeptStayWithinTheirMemory() {
        val images = LinkedHashMap<String, Ssdv.Image>()
        for (id in 0 until 20) {
            val h = Ssdv.check(sized(128, 96, id))!!
            assertNotNull(Ssdv.imageFor(images, h, 12))
            assertTrue(images.values.sumOf { it.width * it.height } <= Ssdv.MAX_KEPT_PIXELS)
        }
        // The newest is kept, the same picture comes back for its next packets, a packet of another size is left out.
        val last = Ssdv.check(sized(128, 96, 19))!!
        assertSame(images["F4ABC/19"], Ssdv.imageFor(images, last, 12))
        assertNull(Ssdv.imageFor(images, Ssdv.check(sized(4, 3, 19))!!, 12))
        // Small pictures: at most [max] of them.
        images.clear()
        for (id in 0 until 20) Ssdv.imageFor(images, Ssdv.check(sized(4, 3, id))!!, 12)
        assertEquals(12, images.size)
    }
}
