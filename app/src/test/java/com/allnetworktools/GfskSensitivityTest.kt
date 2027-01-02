package com.allnetworktools

import com.allnetworktools.data.sdr.Ant
import com.allnetworktools.data.sdr.AntReceiver
import com.allnetworktools.data.sdr.BleLink
import com.allnetworktools.data.sdr.BlePacket
import com.allnetworktools.data.sdr.BleReceiver
import com.allnetworktools.data.sdr.Nrf24
import com.allnetworktools.data.sdr.Nrf24Demod
import com.allnetworktools.data.sdr.Nrf24Packet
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

/**
 * How far the GFSK receivers of the 2.4 GHz band hear (BLE adverts, nRF24, ANT+), from the radio's 8-bit samples: noise of 4 steps, an offset of
 * the radio's own, every timing and phase, the carrier on tune and as far off as a 20 ppm crystal puts it (48 kHz).
 */
class GfskSensitivityTest {
    private val ble = CpmAir.gaussian(0.5, 0.5)
    private val nordic = CpmAir.gaussian(0.32, 0.5)

    /** A burst of [bits], [db] dB Eb/N0 over the noise of [air], its carrier [turn] turns a bit off. */
    private fun burst(air: CpmAir, bits: ByteArray, db: Double, turn: Double, rnd: Random, noise: Double = NOISE): Pair<FloatArray, FloatArray> =
        air.draw(bits, 4.0, 20 + 4 * rnd.nextDouble(), 4 * bits.size + 40, 2 * PI * turn / 4, 6 * rnd.nextDouble(), noise * sqrt(10.0.pow(db / 10) / 2), keyed = true)

    /** [x] with [lead] bits of bare carrier on both sides, sliding by [slide] turns a bit from its start to its end. */
    private fun odd(x: Pair<FloatArray, FloatArray>, lead: Int, slide: Double): Pair<FloatArray, FloatArray> {
        val from = x.first.indices.first { x.first[it] != 0f }; val to = x.first.indices.last { x.first[it] != 0f }
        val n = x.first.size + 8 * lead
        val re = FloatArray(n); val im = FloatArray(n)
        for (i in from..to + 8 * lead) {
            val k = (i - 4 * lead).coerceIn(from, to)
            val p = PI * slide / 4 * (i - from) * (i - from) / (to - from)
            re[i] = (x.first[k] * cos(p) - x.second[k] * sin(p)).toFloat(); im[i] = (x.first[k] * sin(p) + x.second[k] * cos(p)).toFloat()
        }
        return re to im
    }

    /** The bursts one after the other, [gap] to twice [gap] samples apart, as the radio's bytes. */
    private fun air(bursts: List<Pair<FloatArray, FloatArray>>, gap: Int, rnd: Random, noise: Double = NOISE): ByteArray {
        val gaps = IntArray(bursts.size) { gap + rnd.nextInt(gap) }
        val out = ByteArray(2 * (gaps.sum() + bursts.sumOf { it.first.size } + 6_000))
        var n = 0
        fun put(r: Float, q: Float) {
            out[2 * n] = (r + noise * rnd.nextGaussian() + 2).roundToInt().coerceIn(-128, 127).toByte()
            out[2 * n + 1] = (q + noise * rnd.nextGaussian() - 1).roundToInt().coerceIn(-128, 127).toByte()
            n++
        }
        for ((i, b) in bursts.withIndex()) { repeat(gaps[i]) { put(0f, 0f) }; for (k in b.first.indices) put(b.first[k], b.second[k]) }
        while (2 * n < out.size) put(0f, 0f)
        return out
    }

    private val re = FloatArray(65_536)
    private val im = FloatArray(65_536)
    private fun bits(b: IntArray) = ByteArray(b.size) { b[it].toByte() }
    private fun bytes(n: Int, rnd: Random) = ByteArray(n).also { rnd.nextBytes(it) }

    /** How many of [count] adverts with [size] bytes come out, and nothing else. */
    private fun bleHeard(db: Double, turn: Double, count: Int, seed: Long, size: Int = 37, type: Int = BleLink.ADV_IND, noise: Double = NOISE, from: CpmAir = ble, swapped: Boolean = false): Int {
        val rnd = Random(seed)
        val sent = List(count) { BleLink.pdu(type, bytes(size, rnd), txRandom = true) }
        val got = ArrayList<BlePacket>()
        val bursts = sent.map { p -> burst(from, BleLink.airBits(p, 39), db, turn, rnd, noise).let { if (swapped) it.second to it.first else it } }
        val b = air(bursts, 600, rnd, noise)
        BleReceiver(39) { got += it }.feed(b, b.size, re, im)
        val left = sent.map { it.toList() }.toMutableList()
        for (p in got) assertTrue("an advert nobody sent, or the same one twice", left.remove(p.pdu.toList()))
        return got.size
    }

    private fun nrfHeard(db: Double, turn: Double, count: Int, seed: Long, size: Int = 10, noise: Double = NOISE, from: CpmAir = nordic, addresses: Int = 1, lead: Int = 0): Int {
        val rnd = Random(seed)
        val own = List(addresses) { bytes(5, rnd) }
        val sent = List(count) { own[it % addresses] to bytes(size, rnd) }
        val got = ArrayList<Nrf24Packet>()
        val b = air(sent.mapIndexed { i, (a, p) -> burst(from, bits(Nrf24.airBits(a, p, i and 3)), db, turn, rnd, noise).let { if (lead > 0) odd(it, lead, 0.0) else it } }, 1_500, rnd, noise)
        Nrf24Demod { got += it }.feed(b, b.size, re, im)
        val left = sent.map { it.first.toList() to it.second.toList() }.toMutableList()
        for (p in got) assertTrue("a packet nobody sent, or the same one twice", left.remove(p.address.toList() to p.payload.toList()))
        return got.size
    }

    private fun antHeard(db: Double, turn: Double, count: Int, seed: Long, noise: Double = NOISE, from: CpmAir = nordic, swapped: Boolean = false, slide: Double = 0.0): Int {
        val rnd = Random(seed)
        val sent = List(count) { (1 + rnd.nextInt(65_535)) to bytes(8, rnd) }
        val got = ArrayList<Ant.Frame>()
        val bursts = sent.map { (n, p) -> burst(from, bits(Ant.bits(Ant.ANT_PLUS, n, Ant.HEART_RATE, 5, p)), db, turn, rnd, noise).let { if (slide != 0.0) odd(it, 0, slide) else it }.let { if (swapped) it.second to it.first else it } }
        val b = air(bursts, 600, rnd, noise)
        AntReceiver { got += it.frame }.feedBytes(b, b.size, re, im)
        val left = sent.map { it.first to it.second.toList() }.toMutableList()
        for (f in got) assertTrue("a frame nobody sent, or the same one twice", left.remove(f.deviceNumber to f.payload.toList()))
        return got.size
    }

    /** Half are read at 5.3 dB Eb/N0. The discriminator this one replaced needed 10.2, and read none of these. */
    @Test fun bleAdvertsTwiceAsFar() {
        for (turn in listOf(0.0, 0.048, -0.048, 0.15)) {
            val n = bleHeard(7.0, turn, 40, 3)
            assertTrue("$turn: $n of 40", n >= 34)
        }
    }

    /** Half are read at 7.5 dB. The discriminator needed 14 to 16, and read none of these. */
    @Test fun nrf24TwiceAsFar() {
        for (turn in listOf(0.0, 0.024, -0.024, 0.05)) {
            val n = nrfHeard(10.0, turn, 40, 4)
            assertTrue("$turn: $n of 40", n >= 34)
        }
    }

    /** Half are read at 6.4 dB. The discriminator needed 12.9, and read none of these. */
    @Test fun antTwiceAsFar() {
        for (turn in listOf(0.0, 0.048, -0.048, 0.1)) {
            val n = antHeard(9.5, turn, 40, 5)
            assertTrue("$turn: $n of 40", n >= 34)
        }
    }

    /** From a good signal to one that fills the radio's 8 bits and beyond. */
    @Test fun strongOnesAreAllRead() {
        for (db in listOf(15.0, 25.0, 35.0, 50.0)) {
            val s = db.toLong()
            assertTrue("BLE at $db dB", bleHeard(db, 0.02, 40, s, noise = 1.0) >= 39)
            assertTrue("nRF24 at $db dB", nrfHeard(db, 0.01, 40, s, noise = 1.0) >= 39)
            assertTrue("ANT+ at $db dB", antHeard(db, 0.02, 40, s, noise = 1.0) >= 39)
        }
    }

    /** Short and long ones, senders whose deviation is far off (an nRF24's compatible chips send an index of 0.5, and nRF24 chips send adverts at 0.32), and a radio with its I and Q swapped. */
    @Test fun theOddOnesToo() {
        for (size in listOf(6, 20, 37)) assertTrue("BLE of $size bytes", bleHeard(13.0, 0.02, 20, 6, size) >= 19)
        for (size in listOf(3, 60, 255)) assertTrue("extended, $size bytes", bleHeard(15.0, 0.02, 20, 7, size, BleLink.ADV_EXT_IND) >= 19)
        for (size in listOf(0, 1, 22, 32)) assertTrue("nRF24 of $size bytes", nrfHeard(14.0, 0.01, 20, 8, size) >= 19)
        for (h in listOf(0.32, 0.35, 0.4, 0.45, 0.55, 0.6)) assertTrue("BLE of index $h", bleHeard(13.0, 0.02, 20, 9, from = CpmAir.gaussian(h, 0.5)) >= 19)
        for (h in listOf(0.28, 0.36, 0.45, 0.5, 0.55)) {
            assertTrue("nRF24 of index $h", nrfHeard(14.0, 0.01, 20, 10, from = CpmAir.gaussian(h, 0.5)) >= 18)
            assertTrue("ANT+ of index $h", antHeard(14.0, 0.02, 20, 11, from = CpmAir.gaussian(h, 0.5)) >= 18)
        }
        assertTrue("BLE swapped", bleHeard(13.0, 0.03, 20, 12, swapped = true) >= 19)
        assertTrue("ANT+ swapped", antHeard(14.0, 0.03, 20, 13, swapped = true) >= 19)
    }

    /** A carrier that stands 6 us before its packet and after it (nRF24), and one that slides by 40 kHz along its frame (ANT+). */
    @Test fun carriersThatStandOrSlide() {
        val packets = nrfHeard(25.0, 0.01, 20, 16, lead = 12)
        assertTrue("nRF24: $packets of 20", packets >= 17)
        val frames = antHeard(16.0, 0.02, 20, 17, slide = 0.04)
        assertTrue("ANT+: $frames of 20", frames >= 19)
    }

    /** What the last channel left is not counted on the next one. */
    @Test fun anotherChannelStartsAnew() {
        val rnd = Random(18)
        val own = bytes(5, rnd)
        val got = ArrayList<Nrf24Packet>()
        val d = Nrf24Demod { got += it }
        for (ch in listOf(5, 8, 14)) {
            d.channel = ch
            // The last packet ends with the dwell, too late to be read.
            val b = air(List(4) { burst(nordic, bits(Nrf24.airBits(own, byteArrayOf(ch.toByte(), 1, 2, 3))), 20.0, 0.01, rnd) }, 1_500, rnd)
            d.feed(b, b.size - 2 * 6_000, re, im)
        }
        assertEquals(listOf(5, 5, 5, 8, 8, 8, 14, 14, 14), got.map { it.channel })
        for (p in got) assertEquals(p.channel, p.payload[0].toInt())
    }

    /**
     * An nRF24 packet that had to be mended or started beside its burst is held back until its address comes a second time: at a level where
     * most need it, forty senders heard once each give fewer than one heard forty times.
     */
    @Test fun aDoubtfulNrf24AddressWaitsForASecondPacket() {
        val once = nrfHeard(8.0, 0.01, 40, 14, addresses = 40)
        val often = nrfHeard(8.0, 0.01, 40, 14)
        assertTrue("$once from forty senders, $often from one", once <= often - 6)
    }

    /** Noise alone, then the strong bursts of each of the three through the two receivers they are not for: nothing comes out. */
    @Test fun nothingComesOutOfNoiseOrOfTheOthers() {
        val heard = ArrayList<String>()
        val rnd = Random(15)
        val all = listOf<Pair<String, (ByteArray) -> Unit>>(
            "BLE" to BleReceiver(39) { heard += "BLE" }.let { r -> { b -> r.feed(b, b.size, re, im) } },
            "nRF24" to Nrf24Demod { heard += "nRF24" }.let { r -> { b -> r.feed(b, b.size, re, im) } },
            "ANT+" to AntReceiver { heard += "ANT+" }.let { r -> { b -> r.feedBytes(b, b.size, re, im) } },
        )
        val noise = ByteArray(1 shl 20)
        repeat(8) {
            for (i in noise.indices) noise[i] = (NOISE * rnd.nextGaussian()).roundToInt().toByte()
            for ((_, feed) in all) feed(noise)
        }
        assertEquals("out of noise", emptyList<String>(), heard)
        fun others(name: String, make: () -> Pair<FloatArray, FloatArray>) {
            val b = air(List(150) { make() }, 500, rnd)
            for ((own, feed) in all) if (own != name) feed(b)
            assertEquals("out of $name", emptyList<String>(), heard)
        }
        fun off() = 0.1 * (rnd.nextDouble() - 0.5)
        others("BLE") { burst(ble, BleLink.airBits(BleLink.pdu(BleLink.ADV_IND, bytes(6 + rnd.nextInt(32), rnd)), 39), 17.0, off(), rnd) }
        others("nRF24") { burst(nordic, bits(Nrf24.airBits(bytes(5, rnd), bytes(1 + rnd.nextInt(32), rnd))), 17.0, off(), rnd) }
        others("ANT+") { burst(nordic, bits(Ant.bits(Ant.ANT_PLUS, 1 + rnd.nextInt(65_535), Ant.HEART_RATE, 5, bytes(8, rnd))), 17.0, off(), rnd) }
    }

    private companion object { const val NOISE = 4.0 }
}
