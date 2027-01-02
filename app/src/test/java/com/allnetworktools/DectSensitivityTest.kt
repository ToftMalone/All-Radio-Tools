package com.allnetworktools

import com.allnetworktools.data.sdr.Dect
import com.allnetworktools.data.sdr.DectBurst
import com.allnetworktools.data.sdr.DectReceiver
import com.allnetworktools.data.sdr.DectTracker
import java.util.Random
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Weak DECT bursts from the radio's bytes. Eb/N0 is the energy of a bit over the noise's density: 6 dB more than the signal over the noise of the radio's band. */
class DectSensitivityTest {
    private val rate = DectReceiver.SAMPLE_RATE.toDouble()
    private val rf = 1_890_432_000.0

    private class Sent(val a: Long, val sec: Double)

    /**
     * [frames] frames of 10 ms with a burst in each of [slots], [eb] dB over the noise, as a radio with a crystal [ppm] off gives them, the sender's
     * deviation [h] / 0.5 of the nominal one and its own carrier [strays] Hz off while its clock is right, [carrier] carriers above. [field]: what the burst of a slot holds in a frame. [sync] 0: bits that are no sync.
     */
    private fun air(frames: Int, slots: List<Int>, eb: Double, ppm: Double, seed: Long, h: Double = 0.5, sync: Long = Dect.SYNC_RFP, carrier: Int = 0, strays: Double = 0.0, field: (Int, Int) -> Long): Pair<ByteArray, List<Sent>> {
        val rnd = Random(seed)
        val n = frames * 46_080
        val e = 1 + ppm * 1e-6
        // The noise is held to 20 steps of the converter, a strong signal to 70.
        val rel = sqrt(10.0.pow(eb / 10) / 2); val noise = minOf(20.0, 70 / rel); val amp = noise * rel
        val turn = 2 * PI * (rf + carrier * 1_728_000.0 + strays - (rf - rate / 4) * e) / (rate * e)
        val shape = CpmAir.gaussian(h, 0.5)
        val re = FloatArray(n); val im = FloatArray(n); val sent = ArrayList<Sent>()
        for (f in 0 until frames) for ((i, s) in slots.withIndex()) {
            val a = field(i, f)
            val row = if (sync == 0L) rnd.nextLong() else sync
            val bits = ByteArray(if (i % 2 == 0) 420 else 96) { k -> (if (k < 32) (row shr (31 - k)) and 1 else if (k < 96) (a ushr (95 - k)) and 1 else rnd.nextInt(2).toLong()).toByte() }
            val at = (700 + 17.3 * i + f * 46_080.0 + s * 1920) * e
            val from = at.toInt() - 4
            if (from + 4 * bits.size + 20 > n) continue
            val (r, q) = shape.draw(bits, 4 * e, at - from + 2, 4 * bits.size + 16, turn, rnd.nextDouble() * 6, amp, keyed = true)
            for (k in r.indices) { re[from + k] += r[k]; im[from + k] += q[k] }
            sent += Sent(a, at / rate)
        }
        val b = ByteArray(2 * n)
        for (i in 0 until n) {
            b[2 * i] = (re[i] + noise * rnd.nextGaussian()).roundToInt().coerceIn(-128, 127).toByte()
            b[2 * i + 1] = (im[i] + noise * rnd.nextGaussian()).roundToInt().coerceIn(-128, 127).toByte()
        }
        return b to sent
    }

    private fun DectReceiver.take(b: ByteArray) {
        val buf = ByteArray(131_072)
        var o = 0
        while (o < b.size) { val k = minOf(buf.size, b.size - o); System.arraycopy(b, o, buf, 0, k); feed(buf, k); o += k }
    }

    private fun receive(b: ByteArray, weak: Boolean = true): List<DectBurst> {
        val got = ArrayList<DectBurst>()
        val rx = DectReceiver(weak, background = false) { got += it }
        rx.take(b)
        rx.secondEnded()
        return got
    }

    private fun named(bursts: List<DectBurst>) = DectTracker().also { t -> bursts.forEach { t.update(it, 0, 0L) } }.bases().map { it.rfpi.value }.toSet()

    /** What an idle base sends: its identity but for every other frame (paging) and one in 16 (system information). */
    private fun idle(ids: List<Long>, rnd: Random): (Int, Int) -> Long = { i, f ->
        when {
            (f + i) % 16 == 8 -> Dect.makeAField(Dect.TA_QT, 1, rnd.nextLong() and 0xFFFFFFFFFFL)
            (f + i) % 2 == 0 && (f + i) % 16 != 14 -> Dect.makeAField(7, 1, rnd.nextLong() and 0xFFFFFFFFFFL)
            else -> Dect.makeAField(Dect.TA_NT, 1, ids[i])
        }
    }

    /**
     * The base's identity added up over a second on its carrier: half the bases are named at -10.5 dB, where one burst at least had to be read by
     * itself, which took 6 dB. On tune, the crystal 20 ppm off either way, and with senders 10 % off their deviation.
     */
    @Test fun basesFarUnderTheNoise() {
        var right = 0; var before = 0
        for ((k, v) in listOf(0.0 to 0.5, 20.0 to 0.5, -20.0 to 0.55, 20.0 to 0.45).withIndex()) {
            val rnd = Random(60L + k)
            val ids = List(5) { Dect.rfpiA(rnd.nextInt(65536), rnd.nextInt(1 shl 17)).value }
            val (b, _) = air(95, listOf(1, 5, 10, 14, 19), -7.0, v.first, 70L + k, v.second, field = idle(ids, rnd))
            val got = named(receive(b))
            assertTrue("a base that is not there", ids.containsAll(got))
            right += got.size
            before += named(receive(b, weak = false)).size
        }
        assertEquals(0, before)
        assertTrue("$right of 20", right >= 18)
    }

    /**
     * One burst at a time, from a base or a handset: half are read at 3.9 dB (4.1 dB at -20 ppm), where the demodulator alone takes 8.6 dB. Each is
     * given once.
     */
    @Test fun singleBursts() {
        for ((k, ppm) in listOf(0.0, 20.0, -20.0).withIndex()) {
            val rnd = Random(80L + k)
            val sync = if (k == 1) Dect.SYNC_PP else Dect.SYNC_RFP
            val (b, sent) = air(96, listOf(4), 5.5, ppm, 90L + k, sync = sync) { _, _ -> Dect.makeAField(Dect.TA_QT, 1, rnd.nextLong() and 0xFFFFFFFFFFL) }
            val got = receive(b)
            for (g in got) assertTrue("a wrong burst", sent.any { it.a == g.a.raw && abs(it.sec - g.sec) < 20e-6 } && g.fromBase == (k != 1))
            assertEquals("a burst given twice", got.size, got.map { it.a.raw }.toSet().size)
            assertTrue("${got.size} of ${sent.size} at $ppm ppm", got.size >= 62)
            assertTrue(receive(b, weak = false).size <= 10)
        }
    }

    /** Nothing in the noise, in bursts that are no DECT, nor in slots whose bursts hold something else than an identity, weak or strong. */
    @Test fun nothingInvented() {
        assertEquals(0, List(6) { receive(air(95, emptyList(), 0.0, 0.0, 100L + it) { _, _ -> 0L }.first).size }.sum())
        val rnd = Random(5)
        for ((k, eb) in listOf(-3.0, 2.0, 12.0).withIndex()) {
            val slots = listOf(2, 9, 17)
            assertEquals("no sync", 0, receive(air(95, slots, eb, 10.0, 110L + k, sync = 0L) { _, _ -> rnd.nextLong() }.first).size)
            val (b, sent) = air(95, slots, eb, 10.0, 120L + k) { _, _ -> Dect.makeAField(listOf(0, 1, 4, 5, 6, 7)[rnd.nextInt(6)], 1, rnd.nextLong() and 0xFFFFFFFFFFL) }
            val got = receive(b)
            assertTrue("a wrong burst", got.all { g -> sent.any { it.a == g.a.raw } })
            assertEquals("a base without identity", 0, named(got).size)
        }
    }

    /** A base whose clock and carrier do not go together: each may be off by itself. */
    @Test fun carrierOffByItself() {
        val rnd = Random(9)
        for ((k, hz) in listOf(36_000.0, -36_000.0).withIndex()) {
            val ids = List(4) { Dect.rfpiA(rnd.nextInt(65536), rnd.nextInt(1 shl 17)).value }
            val (b, _) = air(95, listOf(1, 7, 13, 19), -5.0, 0.0, 140L + k, strays = hz, field = idle(ids, rnd))
            val got = named(receive(b))
            assertTrue("${got.size} of 4 at $hz Hz", got.size >= 3 && ids.containsAll(got))
        }
    }

    /** A strong base on the next carrier shows in the power of this one, but it is no reason to stay: nothing is named, and nobody waits for it. */
    @Test fun strongNeighbour() {
        for ((k, side) in listOf(1, -1).withIndex()) {
            val rnd = Random(11)
            val (b, _) = air(95, listOf(6), 30.0, 10.0, 150L + k, carrier = side, field = idle(listOf(Dect.rfpiA(0x1234, 0x0ABCD).value), rnd))
            val got = ArrayList<DectBurst>()
            val rx = DectReceiver(weak = true, background = false) { got += it }
            rx.take(b)
            assertTrue("a neighbour to wait for", !rx.secondEnded())
            assertEquals(0, got.size)
        }
    }

    /** A weak burst is given late: its base's slot is the right one although another was read before it. */
    @Test fun slotOfALateBurst() {
        val t = DectTracker()
        fun burst(slot: Int, sec: Double) = DectBurst(true, Dect.AField(Dect.makeAField(Dect.TA_NT, 0, 5)), -20.0, sec + slot * Dect.FRAME_S / Dect.SLOTS)
        t.update(burst(8, 1.0), 0, 0L); t.update(burst(4, 0.5), 0, 0L)
        assertEquals(1 or (1 shl 20), t.bases().single().slots)
    }

    /** As the tool goes: the second is worked out while the radio is on the next carrier already, and its base is given to the right one. */
    @Test fun nextCarrierMeanwhile() {
        val rnd = Random(7)
        val id = Dect.rfpiA(0x1234, 0x0ABCD).value
        val (b, _) = air(95, listOf(6), -5.0, 15.0, 130, field = idle(listOf(id), rnd))
        val (quiet, _) = air(20, emptyList(), 0.0, 0.0, 131) { _, _ -> 0L }
        val got = ArrayList<DectBurst>()
        val rx = DectReceiver(weak = true) { got += it }
        rx.goTo(3)
        rx.take(ByteArray(2 * DectReceiver.SAMPLE_RATE / 20))
        rx.take(b)
        assertTrue("a slot in use", rx.secondEnded())
        rx.goTo(4)
        val until = System.nanoTime() + 20_000_000_000
        while (got.isEmpty() && System.nanoTime() < until) { rx.take(quiet); Thread.sleep(5) }
        assertEquals(listOf(3), got.map { it.carrier }.distinct())
        assertEquals(id, got.first().a.tail)
        assertTrue("noise alone", !rx.secondEnded())
    }

    /** A burst that had to be mended, or one of many weak ones, names a base only when it says so twice. */
    @Test fun unsureIdentityTwice() {
        val t = DectTracker()
        fun burst(id: Long, doubt: Boolean) = DectBurst(true, Dect.AField(Dect.makeAField(Dect.TA_NT, 0, id)), -20.0, 0.0).also { it.unsure = doubt }
        t.update(burst(1, true), 0, 0L); t.update(burst(2, true), 0, 0L)
        assertEquals(0, t.bases().size)
        t.update(burst(2, true), 0, 0L); t.update(burst(3, false), 0, 0L)
        assertEquals(listOf(2L, 3L), t.bases().map { it.rfpi.value })
    }
}
