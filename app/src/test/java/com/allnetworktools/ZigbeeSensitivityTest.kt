package com.allnetworktools

import com.allnetworktools.data.sdr.BleLink
import com.allnetworktools.data.sdr.Zigbee
import com.allnetworktools.data.sdr.ZigbeeReceiver
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/** How weak an 802.15.4 frame is still read, from the radio's 8-bit samples at 4 MS/s with the sender's crystal off (carrier and chips alike). */
class ZigbeeSensitivityTest {
    /**
     * [psdu] as O-QPSK with half-sine chips, [late] samples late and [cfoHz] off, its chips' clock [ppm] off; [miss]: how much more than a
     * quarter of a turn the phase makes over each chip, as a part of it.
     */
    private fun frame(psdu: ByteArray, cfoHz: Double, late: Double, phase: Double, ppm: Double = cfoHz / 2440, miss: Double = 0.0): Pair<FloatArray, FloatArray> {
        val bytes = byteArrayOf(0, 0, 0, 0, 0xA7.toByte(), psdu.size.toByte()) + psdu
        val chips = IntArray(bytes.size * 64) { c ->
            val s = (bytes[c / 64].toInt() ushr (4 * (c / 32 and 1))) and 15
            if ((Zigbee.CHIPS[s] ushr (31 - c % 32)) and 1 == 1) 1 else -1
        }
        val perChip = 2 / (1 + ppm * 1e-6)
        val turns = IntArray(chips.size + 1)
        for (c in 1 until chips.size) turns[c + 1] = turns[c] + chips[c] * chips[c - 1] * (if (c and 1 == 1) 1 else -1)
        val n = ceil((chips.size + 1) * perChip + late).toInt()
        val re = FloatArray(n)
        val im = FloatArray(n)
        for (i in 0 until n) {
            val t = (i - late) / perChip
            if (t < 0) continue
            val rails = DoubleArray(2)
            for (c in maxOf(0, t.toInt() - 1)..minOf(chips.size - 1, t.toInt())) rails[c and 1] += chips[c] * sin(PI * (t - c) / 2)
            val c = t.toInt().coerceAtMost(chips.size - 1)
            val p = 2 * PI * cfoHz * i / 4e6 + phase + miss * PI / 2 * (turns[c] + (t - c) * (turns[c + 1] - turns[c]))
            re[i] = (rails[0] * cos(p) - rails[1] * sin(p)).toFloat()
            im[i] = (rails[0] * sin(p) + rails[1] * cos(p)).toFloat()
        }
        return re to im
    }

    /**
     * [bursts] of amplitude [amp] on noise of 4 steps, [gap] to twice as many samples apart; the frames heard. The silence at the end is as
     * long as the longest frame: what looked like one just before the last burst is read to its end first.
     */
    private fun hear(bursts: List<Pair<FloatArray, FloatArray>>, amp: Double, gap: Int, rnd: Random): List<ByteArray> {
        val got = ArrayList<ByteArray>()
        val rx = ZigbeeReceiver(15) { got += it.raw }
        val fr = FloatArray(65536)
        val fi = FloatArray(65536)
        for (b in bursts + listOf(FloatArray(0) to FloatArray(0))) {
            val lead = if (b.first.isEmpty()) 20_000 else gap + rnd.nextInt(gap)
            val buf = ByteArray(2 * (lead + b.first.size))
            for (i in 0 until buf.size / 2) {
                val k = i - lead
                buf[2 * i] = ((if (k >= 0) amp * b.first[k] else 0.0) + 4 * rnd.nextGaussian() + 2).roundToInt().coerceIn(-128, 127).toByte()
                buf[2 * i + 1] = ((if (k >= 0) amp * b.second[k] else 0.0) + 4 * rnd.nextGaussian() - 1).roundToInt().coerceIn(-128, 127).toByte()
            }
            rx.feedBytes(buf, buf.size, fr, fi)
        }
        return got
    }

    /** How many of [count] frames of [size] bytes are read at [ebn0] dB, none of them wrong nor twice. */
    private fun read(ebn0: Double, cfoHz: Double, size: Int, count: Int, seed: Long, ppm: Double = cfoHz / 2440, miss: Double = 0.0): Int {
        val rnd = Random(seed)
        val sent = (0 until count).map { k -> Zigbee.buildMac(Zigbee.DATA, k, 0x1A62, 0x0000, 0x4321, ByteArray(size - 11).also(rnd::nextBytes)) }
        val amp = 4 * sqrt(2 * 250e3 / 4e6 * 10.0.pow(ebn0 / 10))
        val got = hear(sent.map { frame(it, cfoHz, rnd.nextDouble() * 4, rnd.nextDouble() * 2 * PI, ppm, miss) }, amp, 800, rnd).map { it.toList() }
        assertTrue("a wrong frame", sent.map { it.toList() }.containsAll(got))
        assertEquals("a frame twice", got.size, got.toSet().size)
        return got.size
    }

    /**
     * Half of the 41-byte frames are read at 3.6 dB of Eb/N0, whatever the carrier, where telling each chip from the one before took
     * 9.5 dB: that read none of these. The longest frames also need the symbols' clock to follow the carrier.
     */
    @Test fun hearsSixDecibelsFurther() {
        val near = read(5.5, 0.0, 41, 40, 1)
        val off = read(5.5, 48_000.0, 41, 40, 2)
        val far = read(6.0, -150_000.0, 41, 40, 3)
        val long = read(7.0, 90_000.0, 127, 40, 4)
        println("802.15.4: $near/40, 48 kHz off $off/40, 150 kHz off $far/40, 127 bytes $long/40")
        assertTrue("$near", near >= 34)
        assertTrue("$off", off >= 34)
        assertTrue("$far", far >= 34)
        assertTrue("$long", long >= 34)
    }

    /** A clock that is not the carrier's, and chips made as FSK whose index is 3 % off, cost little; 10 % off, strong frames are still read. */
    @Test fun hearsLooseSenders() {
        val clock = read(6.5, 30_000.0, 100, 40, 11, ppm = -50.0)
        val over = read(9.0, 0.0, 100, 40, 12, miss = 0.03)
        val under = read(9.0, 30_000.0, 100, 40, 13, ppm = -50.0, miss = -0.03)
        println("802.15.4, clock 62 ppm from the carrier $clock/40, index 3 % over $over/40, 3 % under $under/40")
        assertTrue("$clock", clock >= 34)
        assertTrue("$over", over >= 34)
        assertTrue("$under", under >= 34)
        for (miss in listOf(-0.1, 0.1)) assertEquals("$miss", 20, read(25.0, 20_000.0, 60, 20, 14, miss = miss))
    }

    /** From 15 dB to far past the 8 bits, every frame is read, and an acknowledgement 192 µs behind its frame too. */
    @Test fun strongFramesAreAllRead() {
        for (e in 15..55 step 5) assertEquals("$e dB", 20, read(e.toDouble(), 30_000.0, 41, 20, e.toLong()))
        val rnd = Random(5)
        val pairs = (0 until 20).flatMap { k ->
            listOf(Zigbee.buildMac(Zigbee.DATA, k, 0x1A62, 0x0000, 0x4321, ByteArray(20).also(rnd::nextBytes)), ack(k))
        }
        val got = ArrayList<List<Byte>>()
        for (p in pairs.chunked(2)) {
            val (a, b) = p.map { frame(it, -20_000.0, 0.0, 1.0) }
            val both = FloatArray(a.first.size + 768 + b.first.size) { i -> a.first.getOrElse(i) { b.first.getOrElse(i - a.first.size - 768) { 0f } } } to
                FloatArray(a.first.size + 768 + b.first.size) { i -> a.second.getOrElse(i) { b.second.getOrElse(i - a.first.size - 768) { 0f } } }
            got += hear(listOf(both), 30.0, 3000, rnd).map { it.toList() }
        }
        assertEquals(pairs.map { it.toList() }, got)
    }

    private fun ack(seq: Int): ByteArray {
        val b = byteArrayOf(2, 0, seq.toByte())
        val c = Zigbee.crc16(b, 3)
        return b + byteArrayOf(c.toByte(), (c shr 8).toByte())
    }

    /** Strong bursts of Bluetooth low energy and Wi-Fi around the channel, as its neighbours send them, give no frame. */
    @Test fun otherSignalsGiveNothing() {
        val rnd = Random(6)
        val ble = (0 until 150).map {
            val bits = BleLink.airBits(BleLink.pdu(0, ByteArray(6 + rnd.nextInt(32)).also(rnd::nextBytes), txRandom = true), 39)
            val off = (rnd.nextDouble() - 0.5) * if (it % 2 == 0) 200e3 else 2e6
            var p = 0.0
            val phases = DoubleArray(bits.size * 4) { i -> p += 2 * PI * (off + if (bits[i / 4].toInt() == 1) 250e3 else -250e3) / 4e6; p }
            FloatArray(phases.size) { i -> cos(phases[i]).toFloat() } to FloatArray(phases.size) { i -> sin(phases[i]).toFloat() }
        }
        val wifi = (0 until 20).map { WifiAttackTest().modulate(ByteArray(60).also(rnd::nextBytes), 1, false, 4_000_000, (rnd.nextDouble() - 0.5) * 2e6, filter = false) }
        assertEquals(0, hear(ble + wifi, 30.0, 400, rnd).size)
    }
}
