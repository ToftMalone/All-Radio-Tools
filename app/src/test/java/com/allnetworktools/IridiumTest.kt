package com.allnetworktools

import com.allnetworktools.data.sdr.Iridium
import com.allnetworktools.data.sdr.IridiumHeard
import com.allnetworktools.data.sdr.IridiumReceiver
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

class IridiumTest {
    @Test
    fun ringAlertRoundTrip() {
        val d = Iridium.buildIra(57, 12, 48.5, 2.3, 780.0, pages = 2)
        assertEquals(864, d.size)
        val f = Iridium.decode(d)
        assertEquals("IRA", f.type); assertTrue(f.ok)
        assertEquals(57, f.satId); assertEquals(12, f.beamId); assertEquals(2, f.paged)
        assertEquals(48.5, f.lat!!, 0.5); assertEquals(2.3, f.lon!!, 0.5); assertEquals(780.0, f.altKm!!, 6.0)
        // two wrong bits in a block are corrected
        d[3] = (d[3].toInt() xor 1).toByte(); d[200] = (d[200].toInt() xor 1).toByte()
        val g = Iridium.decode(d)
        assertTrue(g.ok); assertEquals(57, g.satId); assertTrue(g.corrected > 0)
    }

    @Test
    fun broadcastTime() {
        val t = 1_781_000_000.0
        val f = Iridium.decode(Iridium.buildIbc(33, 5, t), refUnix = t)
        assertEquals("IBC", f.type); assertTrue(f.ok)
        assertEquals(33, f.satId); assertEquals(5, f.beamId)
        assertEquals(t, f.unixTime!!, 0.1)
    }

    @Test
    fun pagerMessage() {
        val f = Iridium.decode(Iridium.buildMsg(123456, 7, "HELLO FROM ORBIT"))
        assertEquals("MSG", f.type); assertTrue(f.ok)
        assertEquals(123456, f.ric); assertEquals(7, f.seq); assertEquals("HELLO FROM ORBIT", f.text)
        val m = Iridium.MsgAssembler().feed(f, 0.0)
        assertEquals("HELLO FROM ORBIT", m!!.text)
    }

    @Test
    fun bchCorrectsTwo() {
        val cw = Iridium.BCH1207.encode(0x12345)
        val (c, e) = Iridium.BCH1207.repair(cw xor 0x41, 31)!!
        assertEquals(cw, c); assertEquals(2, e)
    }

    /** Bursts at 2 MS/s with Doppler offsets, noise, 8-bit I/Q: every one is read. */
    @Test
    fun receiverReadsBursts() {
        val rate = IridiumReceiver.SAMPLE_RATE.toDouble()
        val sps = 80
        val t0 = 1_781_000_000.0
        val bursts = listOf(
            Iridium.buildIra(57, 12, 48.5, 2.3, 780.0) to 520_833.0 + 23_400,      // ring alert channel, Doppler +23 kHz
            Iridium.buildIbc(33, 5, t0) to -310_000.0 - 17_000,
            Iridium.buildMsg(4242, 3, "TEST") to 687_500.0 - 8_000,
        )
        val total = 300_000 * (bursts.size + 1)
        val re = FloatArray(total); val im = FloatArray(total)
        val rnd = Random(9)
        for (i in 0 until total) { re[i] = (rnd.nextFloat() - 0.5f) * 0.06f; im[i] = (rnd.nextFloat() - 0.5f) * 0.06f }
        bursts.forEachIndexed { b, (bits, off) ->
            val (r, q) = IridiumReceiver.modulate(bits, sps)
            val at = 200_000 + 300_000 * b
            val ph0 = rnd.nextDouble() * 2 * PI
            for (k in r.indices) {
                val ph = ph0 + 2 * PI * off * k / rate
                val c = cos(ph).toFloat(); val s = sin(ph).toFloat()
                re[at + k] += 0.12f * (r[k] * c - q[k] * s); im[at + k] += 0.12f * (r[k] * s + q[k] * c)
            }
        }
        val buf = ByteArray(2 * total) { i -> ((if (i % 2 == 0) re[i / 2] else im[i / 2]) * 127).toInt().coerceIn(-127, 127).toByte() }
        val got = ArrayList<IridiumHeard>()
        val rx = IridiumReceiver(IridiumReceiver.CENTER_HZ) { got += it }
        var o = 0
        while (o < buf.size) { val k = minOf(262_144, buf.size - o); rx.feed(buf.copyOfRange(o, o + k), k); o += k }
        val ira = got.firstOrNull { it.frame.type == "IRA" }
        assertNotNull("frames: " + got.map { it.frame.type }, ira); assertEquals(57, ira!!.frame.satId)
        assertTrue(got.map { it.frame.type }.toString(), got.any { it.frame.type == "IBC" && it.frame.satId == 33 })
        val msg = got.firstOrNull { it.frame.type == "MSG" }
        assertNotNull(msg); assertEquals("TEST", msg!!.message?.text)
        assertEquals(3, got.size)
    }
}
