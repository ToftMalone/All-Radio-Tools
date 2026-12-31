package com.allnetworktools

import com.allnetworktools.data.sdr.BtHeard
import com.allnetworktools.data.sdr.BtLink
import com.allnetworktools.data.sdr.BtReceiver
import com.allnetworktools.data.sdr.BtWatch
import java.util.Random
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** A Bluetooth Classic transmitter, for the tests. */
internal object BtAir {
    fun syncBits(lap: Int): List<Int> = BtLink.syncWord(lap).let { w -> List(64) { ((w ushr (63 - it)) and 1).toInt() } }

    /** Preamble, sync word, trailer. */
    private fun access(lap: Int): List<Int> {
        val s = syncBits(lap)
        return List(4) { if (it % 2 == 0) s[0] else 1 - s[0] } + s + List(4) { if (it % 2 == 0) 1 - s[63] else s[63] }
    }

    private fun bits(v: Long, n: Int) = List(n) { ((v ushr it) and 1).toInt() }

    private fun packet(lap: Int, uap: Int, type: Int, white: Int, payload: List<Int>): List<Int> {
        val data = 1 or (type shl 3)
        val h = bits(data.toLong() or (BtLink.hec(data, uap).toLong() shl 10), 18)
        val w = BtLink.whitening(white, 18 + payload.size)
        val head = h.mapIndexed { i, b -> b xor w[i].toInt() }.flatMap { listOf(it, it, it) }
        val body = payload.mapIndexed { i, b -> b xor w[18 + i].toInt() }
        return access(lap) + head + if (type != 2) body else body.chunked(10).flatMap { c ->
            val v = c.foldIndexed(0) { i, a, b -> a or (b shl i) }
            c + bits(BtLink.fecParity(v).toLong(), 5)
        }
    }

    /** The FHS packet [address] sends under [lap]: its own details, for a call or a search. */
    fun fhs(address: Long, deviceClass: Int, lap: Int, uap: Int, white: Int): List<Int> {
        val own = (address and 0xFFFFFF).toInt()
        val p = syncBits(own).take(34) + bits(own.toLong(), 24) + bits(0, 6) + bits((address ushr 24) and 0xFF, 8) + bits(address ushr 32, 16) +
            bits(deviceClass.toLong(), 24) + bits(1, 3) + bits(0x155AA5, 26) + bits(1, 3)
        val crc = BtLink.crc(ByteArray(144) { p[it].toByte() }, 144, uap)
        return packet(lap, uap, 2, white, p + List(16) { (crc ushr (15 - it)) and 1 })
    }

    fun data(lap: Int, uap: Int, white: Int, rnd: Random) = packet(lap, uap, 4, white, List(200) { rnd.nextInt(2) })

    class Burst(val atUs: Int, val channel: Int, val bits: List<Int>)

    /** [bursts] over [width] MHz from [first], power 1 each, with noise [snr] dB down in a channel's 1 MHz. */
    fun air(bursts: List<Burst>, width: Int, first: Int, us: Int, snr: Double, cfoHz: Double, ppm: Double, h: Double = 0.32, seed: Long = 1): Pair<FloatArray, FloatArray> {
        val n = us * width
        val r = DoubleArray(n); val q = DoubleArray(n)
        // Gaussian filter, BT 0.5.
        val sig = sqrt(kotlin.math.ln(2.0)) / (2 * PI * 0.5) * width
        val g = DoubleArray(2 * width + 1) { exp(-((it - width) / sig).pow(2) / 2) }.let { a -> val s = a.sum(); DoubleArray(a.size) { a[it] / s } }
        for (b in bursts) {
            val len = b.bits.size * width
            val nrz = DoubleArray(len) { val k = (it * (1 + ppm * 1e-6) / width).toInt().coerceAtMost(b.bits.size - 1); 2.0 * b.bits[k] - 1 }
            val f = b.channel - first - (width - 1) / 2.0
            var ph = 1.3 * b.atUs
            for (i in 0 until len) {
                var v = 0.0
                for (k in g.indices) v += g[k] * nrz[(i + k - width).coerceIn(0, len - 1)]
                ph += PI * h * v / width + 2 * PI * (f * 1e6 + cfoHz) / (width * 1e6)
                val at = b.atUs * width + i
                if (at < n) { r[at] += cos(ph); q[at] += sin(ph) }
            }
        }
        val rnd = Random(seed)
        val sd = sqrt(10.0.pow(-snr / 10) * width / 2)
        return FloatArray(n) { (0.05 * (r[it] + sd * rnd.nextGaussian())).toFloat() } to FloatArray(n) { (0.05 * (q[it] + sd * rnd.nextGaussian())).toFloat() }
    }
}

class BtClassicTest {
    private fun receive(x: Pair<FloatArray, FloatArray>, width: Int, first: Int): List<BtHeard> {
        val out = ArrayList<BtHeard>()
        BtReceiver(width) { out += it }.apply { firstChannel = first }.feed(x.first, x.second, x.first.size)
        return out
    }

    /** The specification's sample data (Core, Vol 2 Part G). */
    @Test
    fun specificationSamples() {
        assertEquals(0x7e7041e34000000dL, BtLink.syncWord(0))
        assertEquals(0xe758b5227ffffff2uL.toLong(), BtLink.syncWord(0xFFFFFF))
        assertEquals(0x475c58cc73345e72L, BtLink.syncWord(BtLink.GIAC))
        // Headers and the HEC they carry, for a UAP of 0 then 0x47.
        assertEquals(listOf(0xe1, 0x32, 0x5a), listOf(0x123, 0x124, 0x125).map { BtLink.hec(it, 0) })
        assertEquals(listOf(0x06, 0xd5, 0xbd), listOf(0x123, 0x124, 0x125).map { BtLink.hec(it, 0x47) })
        val d = byteArrayOf(0x4e, 1, 2, 3, 4, 5, 6, 7, 8, 9)
        assertEquals(0x6d, BtLink.crc(ByteArray(80) { ((d[it / 8].toInt() shr (it % 8)) and 1).toByte() }, 80, 0x47).let { Integer.reverse(it) ushr 16 } and 0xFF)
        assertEquals(listOf(0x0b, 0x16, 0x07, 0x0e, 0x1c, 0x13, 0x0d, 0x1a, 0x1f, 0x15), List(10) { BtLink.fecParity(1 shl it) })
        val r = Random(4)
        repeat(200) {
            val lap = r.nextInt(1 shl 24); val u = r.nextInt(256); val h = r.nextInt(1024)
            assertEquals(lap, BtLink.lapOf(BtLink.syncWord(lap))); assertEquals(0, BtLink.errors(BtLink.syncWord(lap)))
            assertEquals(u, BtLink.uapOf(h, BtLink.hec(h, u)))
        }
    }

    private val pad = 0xA05A5C123456L
    private val console = 0x78C881ABCDEFL

    @Test
    fun wholeAddressesOnEveryChannel() {
        for (width in listOf(10, 4, 20)) {
            val first = 30
            for ((snr, sign) in listOf(40.0 to 1, 20.0 to 1, 16.0 to -1, 13.0 to 1)) {
                val n = 60
                val bursts = List(n) { i ->
                    if (i % 2 == 0) BtAir.Burst(50 + 700 * i, first + i / 2 % width, BtAir.fhs(pad, 0x002508, BtLink.GIAC, 0, 1 + i))
                    else BtAir.Burst(50 + 700 * i, first + i / 2 % width, BtAir.fhs(pad, 0x002508, (console and 0xFFFFFF).toInt(), ((console shr 24) and 0xFF).toInt(), 127 - i))
                }
                val got = receive(BtAir.air(bursts, width, first, 700 * n + 500, snr, sign * 75_000.0, sign * 40.0, if (sign > 0) 0.28 else 0.35), width, first)
                val f = got.mapNotNull { it.fhs }
                println("width $width at $snr dB: ${f.size}/$n FHS, ${got.size} packets")
                if (snr > 14) assertTrue("$width ${f.size}", f.size >= n * 9 / 10)
                assertTrue("twice", got.size <= n)
                assertTrue(f.all { it.address == pad && it.deviceClass == 0x002508 && BtLink.isController(it.deviceClass) })
                assertTrue(f.all { (it.calledLap == null && it.calledUap == null) || (it.calledLap == 0xABCDEF && it.calledUap == 0x81) })
                assertEquals((first until first + width).toSet(), got.map { it.channel }.toSet())
            }
        }
    }

    @Test
    fun linksAndTheirChannels() {
        val rnd = Random(8)
        val first = 10
        val laps = listOf(0xABCDEF, 0x102030)
        for (snr in listOf(40.0, 20.0, 16.0, 13.0)) {
            // Two links at once, on different channels.
            val sent = List(100) { i -> BtAir.Burst(40 + 625 * (i / 2) + 30 * (i % 2), first + (3 * i + 5 * (i % 2)) % 10, BtAir.data(laps[i % 2], 0x47, 1 + i % 127, rnd)) }
            val got = receive(BtAir.air(sent, 10, first, 625 * 51, snr, 30_000.0, -20.0), 10, first)
            println("links at $snr dB: ${got.size}/100")
            if (snr > 14) assertTrue("${got.size}", got.size in 80..100)
            assertTrue(got.all { it.lap in laps && it.fhs == null })
            assertTrue(got.all { g -> sent.any { it.channel == g.channel } })
        }
    }

    /** Noise makes a sync word now and then, but no link and no device. */
    @Test
    fun noiseNamesNobody() {
        val rnd = Random(6)
        val w = BtWatch()
        var n = 0
        val rx = BtReceiver(10) { p -> n++; assertNull(p.fhs); w.packet(p, 1_000) }
        val a = FloatArray(1_000_000); val b = FloatArray(a.size)
        repeat(20) {
            for (i in a.indices) { a[i] = 0.05f * rnd.nextGaussian().toFloat(); b[i] = 0.05f * rnd.nextGaussian().toFloat() }
            rx.feed(a, b, a.size)
        }
        println("noise: $n sync words in 2 s")
        assertTrue("$n", n < 20)
        assertTrue(w.devices(1_000).isEmpty())
    }

    @Test
    fun theLinkOfAKnownController() {
        val w = BtWatch()
        val fhs = com.allnetworktools.data.sdr.BtFhs(pad, 0x002508, 0xABCDEF, 0x81)
        w.packet(BtHeard(0xABCDEF, 5, -40f, fhs), 1_000)
        assertEquals(0L, w.devices(2_100).single().linkMs)
        repeat(4) { w.packet(BtHeard(0xABCDEF, 5, -40f, null), 2_000L + it) }
        val d = w.devices(2_100).single()
        assertTrue(d.isController); assertEquals(0xABCDEF, d.called); assertEquals(2_003L, d.linkMs)
        // Headphones and keyboards are no controllers.
        assertFalse(BtLink.isController(0x240404)); assertFalse(BtLink.isController(0x002540)); assertTrue(BtLink.isController(0x000504))
    }

    /** This thread's own time: the machine may be shared. */
    private fun cpu() = java.lang.management.ManagementFactory.getThreadMXBean().currentThreadCpuTime

    @Test
    fun speed() {
        for (width in listOf(10, 20)) for (threads in listOf(1, 3)) {
            val x = BtAir.air(List(20) { BtAir.Burst(700 * it, it % width, BtAir.fhs(pad, 0x2508, BtLink.GIAC, 0, 5)) }, width, 0, 14_500, 15.0, 0.0, 0.0)
            var ns = Long.MAX_VALUE
            val rx = BtReceiver(width, threads) {}
            repeat(40) { val t = cpu(); rx.feed(x.first, x.second, x.first.size); ns = minOf(ns, cpu() - t) }
            println("BT $width MS/s, $threads threads: ${"%.1f".format(x.first.size / (width * 1e6) / (ns / 1e9))} x real time")
            rx.close()
        }
    }
}
