package com.allnetworktools

import com.allnetworktools.data.sdr.Ft8
import com.allnetworktools.data.sdr.Ft8Decode
import com.allnetworktools.data.sdr.HfDigitalReceiver
import com.allnetworktools.data.sdr.HfMode
import com.allnetworktools.data.sdr.SlotBuffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class HfReceiverTest {
    @Test fun slotBufferKeepsTime() {
        val b = SlotBuffer(100, 10)
        // Samples numbered by their time: sample k at 1000 + 10 k ms.
        val r = FloatArray(1) ; val i = FloatArray(1)
        for (k in 0 until 1500) { r[0] = k.toFloat(); b.append(r, i, 1, 1000L + 10 * k) }
        val (x, _) = b.extract(10_000, 2f)!!
        assertEquals(200, x.size)
        assertEquals(900f, x[0], 1f)
        assertEquals(1099f, x.last(), 1f)
        // Older than what is kept, or not all there yet.
        assertNull(b.extract(1_000, 2f))
        assertNull(b.extract(15_000, 2f))
    }

    /** A slot fed in real-time chunks on a simulated clock is decoded once it is over, with the slot's start. */
    @Test fun decodesTheSlotOnTheUtcClock() {
        val base = 1_700_000_000_000L / 15_000 * 15_000
        var clock = base + 10_000 // 10 s into a slot
        val slot0 = base + 15_000
        val got = ArrayList<Pair<Long, List<Ft8Decode>>>()
        val done = CountDownLatch(1)
        val rx = HfDigitalReceiver(HfMode.Ft8, clock = { clock }, onFt8 = { s, d -> synchronized(got) { got += s to d }; done.countDown() })
        // 5 s of nothing, then the slot with a signal half a second in, then a little more.
        val (sr, si) = Ft8Synth.slot(listOf(Triple("CQ F4ABC JN18", 1200f, 0.5f)), -10f, seed = 4)
        val chunk = 1200
        fun feed(r: FloatArray, i: FloatArray) {
            var off = 0
            while (off < r.size) {
                val n = minOf(chunk, r.size - off)
                clock += n * 1000L / Ft8.SAMPLE_RATE
                rx.feed12k(r.copyOfRange(off, off + n), i.copyOfRange(off, off + n), n)
                off += n
            }
        }
        feed(FloatArray(5 * 12_000), FloatArray(5 * 12_000))
        assertEquals(slot0, clock)
        feed(sr, si)
        feed(FloatArray(12_000), FloatArray(12_000))
        assertTrue("no decode", done.await(20, TimeUnit.SECONDS))
        val (s, d) = got.single()
        assertEquals(slot0, s)
        assertEquals(listOf("CQ F4ABC JN18"), d.map { it.text })
        assertEquals(0f, d[0].dtS, 0.15f)
        rx.close()
    }

    /** The full chain from the radio: 2.4 MS/s bytes a quarter of the rate below, to a 1 kHz tone at 12 kS/s. */
    @Test fun radioFrontEndPutsTheDialAtZero() {
        var clock = 0L
        val rx = HfDigitalReceiver(HfMode.Ft8, clock = { clock })
        val rate = HfDigitalReceiver.SAMPLE_RATE
        val n = rate / 2
        val buf = ByteArray(2 * n)
        // The dial is at +rate/4 in the I/Q; a USB tone 1 kHz above it.
        val f = rate / 4.0 + 1_000.0
        for (k in 0 until n) {
            val ph = 2 * Math.PI * f * k / rate
            buf[2 * k] = (60 * Math.cos(ph)).toInt().toByte(); buf[2 * k + 1] = (60 * Math.sin(ph)).toInt().toByte()
        }
        clock = 500
        rx.feed(buf, buf.size)
        // The level reached the 12 kS/s stage: a strong tone, well above the empty -120 dB.
        assertTrue("${rx.levelDb}", rx.levelDb > -20)
        rx.close()
    }
}
