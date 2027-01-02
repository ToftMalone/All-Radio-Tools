package com.allnetworktools

import com.allnetworktools.data.sdr.Ft8
import com.allnetworktools.data.sdr.Ft8Decode
import com.allnetworktools.data.sdr.HfDigitalReceiver
import com.allnetworktools.data.sdr.HfMode
import com.allnetworktools.data.sdr.SlotBuffer
import com.allnetworktools.data.sdr.StaticBlanker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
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

    /** On 6 m a crystal 20 ppm out moves the whole band by 1 kHz: both its ends are still searched. */
    @Test fun aCrystalOutLosesNoStation() {
        val base = 1_700_000_000_000L / 15_000 * 15_000
        for (hz in listOf(-550f, 3_650f)) {
            var clock = base
            var got: List<Ft8Decode>? = null
            val done = CountDownLatch(1)
            val rx = HfDigitalReceiver(HfMode.Ft8, clock = { clock }, onFt8 = { _, d -> got = d; done.countDown() }, dialHz = 50_313_000)
            val (sr, si) = Ft8Synth.slot(listOf(Triple("CQ F4ABC JN18", hz, 0.5f)), -15f, seed = 8)
            for (k in 0 until 150) {
                clock += 100
                rx.feed12k(sr.copyOfRange(1200 * k, 1200 * k + 1200), si.copyOfRange(1200 * k, 1200 * k + 1200), 1200)
            }
            clock += 100
            rx.feed12k(FloatArray(1200), FloatArray(1200), 1200)
            assertTrue("no decode", done.await(20, TimeUnit.SECONDS))
            assertEquals(listOf("CQ F4ABC JN18"), got!!.map { it.text })
            assertEquals(hz, got!![0].freqHz, 1f)
            rx.close()
        }
    }

    /** Lightning a tenth of a second long every second, 30 dB over the noise, hides a weak station no more. */
    @Test fun staticDoesNotDeafen() {
        val base = 1_700_000_000_000L / 15_000 * 15_000
        var clock = base
        var got: List<Ft8Decode>? = null
        val done = CountDownLatch(1)
        val rx = HfDigitalReceiver(HfMode.Ft8, clock = { clock }, onFt8 = { _, d -> got = d; done.countDown() })
        val (sr, si) = Ft8Synth.slot(listOf(Triple("CQ F4ABC JN18", 1_500f, 0.5f)), -18f, seed = 9)
        val r = Random(10)
        for (s in 0 until 15) { val at = 12_000 * s + r.nextInt(10_000); for (k in at until at + 1_200) { sr[k] += 22 * r.nextGaussian().toFloat(); si[k] += 22 * r.nextGaussian().toFloat() } }
        for (k in 0..150) {
            clock += 100
            if (k < 150) rx.feed12k(sr.copyOfRange(1200 * k, 1200 * k + 1200), si.copyOfRange(1200 * k, 1200 * k + 1200), 1200)
            else rx.feed12k(FloatArray(1200), FloatArray(1200), 1200)
        }
        assertTrue("no decode", done.await(20, TimeUnit.SECONDS))
        assertEquals(listOf("CQ F4ABC JN18"), got!!.map { it.text })
        rx.close()
    }

    /** The blanker takes crashes down to less than the quiet noise, and leaves that noise, and a station's keying, alone. */
    @Test fun blankerTakesOnlyStatic() {
        val r = Random(11)
        val n = 20 * 12_000
        val quiet = Array(2) { FloatArray(n) { (0.7071 * r.nextGaussian()).toFloat() } }
        fun through(x: Array<FloatArray>): Array<FloatArray> { val y = Array(2) { FloatArray(n) }; StaticBlanker().process(x[0], x[1], n, y[0], y[1]); return y }
        fun power(x: Array<FloatArray>, a: Int = 12_000, b: Int = n) = (a until b).sumOf { (x[0][it] * x[0][it] + x[1][it] * x[1][it]).toDouble() } / (b - a)
        assertEquals(power(quiet), power(through(quiet)), 0.01)
        // A Morse station 40 dB over the noise of a slice, 60 ms on and 60 off, its edges 5 ms long.
        fun key(k: Int) = 12 * (0.5 + 8 * Math.sin(Math.PI * k / 720)).coerceIn(0.0, 1.0).let { it * it * (3 - 2 * it) }
        val morse = Array(2) { c -> FloatArray(n) { k -> quiet[c][k] + (key(k) * (if (c == 0) Math.cos(0.5 * k) else Math.sin(0.5 * k))).toFloat() } }
        assertEquals(power(morse), power(through(morse)), 0.02 * power(morse))
        val crashes = Array(2) { c -> FloatArray(n) { k -> quiet[c][k] * (if (k % 6_000 < 300) 50f else 1f) } }
        assertEquals(125.0, power(crashes), 15.0)
        assertTrue("${power(through(crashes))}", power(through(crashes)) in 0.9..1.5)
    }

    /** After silence, and when the radio's gain goes up by 20 dB, the blanker is itself again within a second. */
    @Test fun blankerLearnsANewLevel() {
        val r = Random(12)
        val n = 6 * 12_000
        for (before in listOf(0f, 1e-10f, 0.1f)) {
            val x = Array(2) { FloatArray(n) { k -> (if (k < 24_003) before else 1f) * (0.7071 * r.nextGaussian()).toFloat() } }
            val y = Array(2) { FloatArray(n) }
            StaticBlanker().process(x[0], x[1], n, y[0], y[1])
            fun power(z: Array<FloatArray>, late: Int) = (36_000 until n - 64).sumOf { k -> (z[0][k + late] * z[0][k + late] + z[1][k + late] * z[1][k + late]).toDouble() }
            assertEquals("$before", 1.0, power(y, StaticBlanker.LATE) / power(x, 0), 0.02)
        }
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
