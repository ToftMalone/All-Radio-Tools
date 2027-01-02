package com.allnetworktools

import com.allnetworktools.data.sdr.BleLink
import com.allnetworktools.data.sdr.DsssReceiver
import com.allnetworktools.data.sdr.Wifi80211
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/** How weak an 802.11b frame is still read, from the radio's 8-bit samples with the sender's crystal off (carrier and chips alike). */
class DsssSensitivityTest {
    private val air = WifiAttackTest()

    /** [bursts] of amplitude [amp] on noise of 4 steps, [gapUs] to twice as long apart, over the radio's offset of [dc] steps; the frames heard. */
    private fun hear(bursts: List<Pair<FloatArray, FloatArray>>, amp: Double, fs: Int, rnd: Random, dc: Int = 2, gapUs: Int = 300): List<ByteArray> {
        val got = ArrayList<ByteArray>()
        val rx = DsssReceiver(fs) { if (it.fcsOk) got += it.mpdu }
        for (b in bursts + listOf(FloatArray(0) to FloatArray(0))) {
            val lead = (gapUs + rnd.nextInt(gapUs)) * (fs / 1_000_000)
            val buf = ByteArray(2 * (lead + b.first.size))
            for (i in 0 until buf.size / 2) {
                val k = i - lead
                buf[2 * i] = ((if (k >= 0) amp * b.first[k] else 0.0) + 4 * rnd.nextGaussian() + dc).roundToInt().coerceIn(-128, 127).toByte()
                buf[2 * i + 1] = ((if (k >= 0) amp * b.second[k] else 0.0) + 4 * rnd.nextGaussian() - dc / 2).roundToInt().coerceIn(-128, 127).toByte()
            }
            rx.feed(buf, buf.size)
        }
        return got
    }

    /** How many of [count] frames of [size] bytes are read at [ebn0] dB, none of them wrong nor twice. */
    private fun read(
        ebn0: Double, cfoHz: Double, size: Int, count: Int, seed: Long, rate: Int = 1, short: Boolean = false, fs: Int = 10_000_000, dc: Int = 2, gapUs: Int = 300,
        ppm: Double = cfoHz / 2437,
    ): Int {
        val rnd = Random(seed)
        val sent = (0 until count).map {
            val b = ByteArray(size - 4).also(rnd::nextBytes)
            val c = Wifi80211.crc32(b, 0, b.size)
            b + ByteArray(4) { k -> (c ushr (8 * k)).toByte() }
        }
        val amp = 4 * sqrt(2e6 * rate / fs * 10.0.pow(ebn0 / 10))
        val clock = (fs / (1 + ppm * 1e-6)).roundToInt()
        val got = hear(sent.map { air.modulate(it, rate, short, clock, cfoHz, rnd.nextDouble() * 2 * PI, filter = false) }, amp, fs, rnd, dc, gapUs).map { it.toList() }
        assertTrue("a wrong frame", sent.map { it.toList() }.containsAll(got))
        assertEquals("a frame twice", got.size, got.toSet().size)
        return got.size
    }

    @Test fun hearsBeaconsThreeDecibelsFurther() {
        val near = read(9.0, 0.0, 120, 40, 1)
        val off = read(9.5, 48_000.0, 120, 40, 2)
        val offset = read(9.0, -24_000.0, 120, 40, 3, dc = 8)
        println("802.11b, 1 Mbit/s: $near/40, 48 kHz off $off/40, the radio's offset at 8 steps $offset/40")
        assertTrue("$near", near >= 32)
        assertTrue("$off", off >= 32)
        assertTrue("$offset", offset >= 32)
    }

    /** The symbols' clock 60 ppm from what the carrier tells: 200 bytes drift by more than a chip. */
    @Test fun followsAClockOfItsOwn() {
        val one = read(10.0, -24_000.0, 200, 40, 9, ppm = 50.0)
        val two = read(12.5, 24_000.0, 400, 40, 10, rate = 2, ppm = -50.0)
        println("802.11b, clock 60 ppm from the carrier: 1 Mbit/s $one/40, 2 Mbit/s $two/40")
        assertTrue("$one", one >= 32)
        assertTrue("$two", two >= 32)
        assertEquals(10, read(25.0, 0.0, 1000, 10, 11, ppm = 40.0))
    }

    @Test fun hearsTwoMegabitsFurther() {
        val long = read(11.0, 30_000.0, 120, 40, 4, rate = 2)
        val short = read(11.0, 30_000.0, 120, 40, 5, rate = 2, short = true)
        println("802.11b, 2 Mbit/s: $long/40, short preamble $short/40")
        assertTrue("$long", long >= 32)
        assertTrue("$short", short >= 32)
    }

    /** From 15 dB to far past the 8 bits, at each rate a radio gives, close behind one another: all are read. */
    @Test fun strongFramesAreAllRead() {
        for (e in 15..50 step 7) {
            assertEquals("1 Mbit/s, $e dB", 10, read(e.toDouble(), 24_000.0, 60, 10, e.toLong(), gapUs = 30))
            assertEquals("2 Mbit/s, $e dB", 10, read(e.toDouble(), -48_000.0, 60, 10, e.toLong(), rate = 2, gapUs = 30))
            assertEquals("short, $e dB", 10, read(e.toDouble(), 10_000.0, 60, 10, e.toLong(), rate = 2, short = true, gapUs = 30))
        }
        for (fs in listOf(5_000_000, 20_000_000)) assertEquals("$fs S/s", 10, read(25.0, 24_000.0, 60, 10, 7, fs = fs))
    }

    /** Two seconds of noise, then strong bursts of Bluetooth low energy and 802.15.4, give no frame. */
    @Test fun noiseAndOtherSignalsGiveNothing() {
        val rnd = Random(8)
        var got = 0
        val rx = DsssReceiver(10_000_000) { if (it.fcsOk) got++ }
        val buf = ByteArray(1 shl 18)
        for (round in 0 until 153) {
            for (i in buf.indices) buf[i] = (4 * rnd.nextGaussian()).roundToInt().toByte()
            rx.feed(buf, buf.size)
        }
        assertEquals(0, got)
        val fsk = (0 until 100).map {
            val bits = BleLink.airBits(BleLink.pdu(0, ByteArray(6 + rnd.nextInt(32)).also(rnd::nextBytes), txRandom = true), 39)
            val off = (rnd.nextDouble() - 0.5) * if (it % 2 == 0) 200e3 else 8e6
            var p = 0.0
            val phases = DoubleArray(bits.size * 10) { i -> p += 2 * PI * (off + if (bits[i / 10].toInt() == 1) 250e3 else -250e3) / 1e7; p }
            FloatArray(phases.size) { i -> cos(phases[i]).toFloat() } to FloatArray(phases.size) { i -> sin(phases[i]).toFloat() }
        }
        val zigbee = (0 until 30).map {
            val (r, q) = ZigbeeTest().modulate(ByteArray(40).also(rnd::nextBytes), 1e7, (rnd.nextDouble() - 0.5) * 8e6, 0)
            FloatArray(r.size) { i -> r[i].toFloat() } to FloatArray(q.size) { i -> q[i].toFloat() }
        }
        assertEquals(0, hear(fsk + zigbee, 30.0, 10_000_000, rnd, gapUs = 100).size)
    }
}
