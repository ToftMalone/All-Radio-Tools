package com.allnetworktools

import com.allnetworktools.data.sdr.Vdl2
import com.allnetworktools.data.sdr.Vdl2Message
import com.allnetworktools.data.sdr.Vdl2Receiver
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** VDL2 bursts in strong noise. */
class Vdl2SensitivityTest {
    private val aircraft = Vdl2.Addr(0x3C6586, 1)
    private val ground = Vdl2.Addr(0x10916D, 4)

    private fun frames() = listOf(
        Vdl2.frame(ground, aircraft, 0x03, Vdl2.acarsInfo(".D-AIBL", "H1", '2', "M01ALH4AB/POS N48.1 E011.5")),
        Vdl2.frame(Vdl2.Addr(0xFFFFFF, 7), ground, 0xAF, Vdl2.xidGroundStation(48.4, 11.8, "EDDMEDMA")),
    )

    /** Erasures and errors together, up to what six parity octets allow (two errors and two erasures, ...). */
    @Test fun erasuresAndErrors() {
        val r = Random(5)
        repeat(200) {
            val data = IntArray(Vdl2.RS_K) { r.nextInt(256) }
            val cw = data + Vdl2.rsEncode(data)
            val pos = (0 until 255).shuffled(r).take(6)
            for ((f, e) in listOf(2 to 2, 4 to 1, 1 to 2, 3 to 1, 6 to 0, 0 to 3)) {
                val x = cw.copyOf()
                for (i in pos.take(f + e)) x[i] = x[i] xor (1 + r.nextInt(255))
                assertTrue("$f erasures, $e errors", Vdl2.rsDecode(x, 6, pos.take(f).toIntArray()) >= 0)
                assertTrue(x.contentEquals(cw))
            }
            // Three errors and two erasures are beyond the code: refused, not mended wrongly.
            val x = cw.copyOf()
            for (i in pos.take(5)) x[i] = x[i] xor (1 + r.nextInt(255))
            if (Vdl2.rsDecode(x, 6, pos.take(2).toIntArray()) >= 0) assertTrue(!x.contentEquals(cw))
        }
    }

    /**
     * Four octets wrong in a block, one more than six parity octets correct: with the bits' reliabilities, the two least
     * reliable are erased and the other two corrected. Short blocks with four parity octets too.
     */
    @Test fun fourOctetsMendedFromReliabilities() {
        val short = listOf(Vdl2.frame(ground, aircraft, 0x03, Vdl2.acarsInfo(".D-AIBL", "Q0", '2', "")))
        for (fr in listOf(frames(), short)) {
            val bits = Vdl2.hdlcBits(fr)
            val l = Vdl2.layout(bits.size)!!
            val air = Vdl2.burstBits(bits)
            Vdl2.scramble(air)
            val rel = FloatArray(air.size) { 1f + (it % 7) * 0.1f }
            val hit = if (l.lastFec == 6) listOf(3, 20, 41, 60) else listOf(2, 9, 15)
            for (k in hit) { val at = Vdl2.HEADER_BITS + 8 * k + 5; air[at] = air[at] xor 1; rel[at] = 0.05f }
            assertEquals("without reliabilities", null, Vdl2.burstData(air, Vdl2.HEADER_BITS, l, bits.size))
            val back = Vdl2.burstData(air, Vdl2.HEADER_BITS, l, bits.size, rel)
            assertTrue(back!!.contentEquals(bits))
        }
    }

    /** Errors-only decoding heard 54, 34 and 22 of 72 messages at noise 200, 210 and 220. */
    @Test fun weakBurstsInNoise() {
        val got = listOf(200.0, 210.0, 220.0).associateWith { noise -> (1..3).sumOf { air(12, noise, it).size } }
        println("VDL2 messages of 72 by noise: $got")
        assertTrue("$got", got.getValue(210.0) >= 38 && got.getValue(220.0) >= 24)
    }

    /** Noise alone, at the level of the bursts above: no message. */
    @Test fun noiseAloneGivesNothing() {
        for ((seed, noise) in listOf(4 to 210.0, 5 to 120.0)) {
            val rnd = Random(seed)
            val got = ArrayList<Vdl2Message>()
            val rx = Vdl2Receiver { got += it }
            val buf = ByteArray(131072)
            repeat(32) {
                for (i in buf.indices) buf[i] = ((rnd.nextDouble() - 0.5) * noise).roundToInt().coerceIn(-127, 127).toByte()
                rx.feed(buf, buf.size)
            }
            assertEquals(0, got.size)
        }
    }

    private fun air(bursts: Int, noise: Double, seed: Int = 8): List<Vdl2Message> {
        val air = Vdl2.burstBits(Vdl2.hdlcBits(frames()))
        val syms = ArrayList<Int>()
        Vdl2.preamblePhase.forEach { syms += ((it % 8) + 8) % 8 }
        var ph = syms.last()
        var i = 0
        while (i < air.size) {
            val b = (air[i] shl 2) or (air.getOrElse(i + 1) { 0 } shl 1) or air.getOrElse(i + 2) { 0 }
            ph = (ph + Vdl2.stepForBits(b)) % 8
            syms += ph
            i += 3
        }
        val rate = 2_000_000.0
        val sps = rate / Vdl2.SYMBOL_RATE
        val gap = 300_000
        // As a radio sends it: five ramp-up symbols, then every symbol shaped by a raised cosine with α = 0.6
        // (ICAO Annex 10 Vol III), which takes the envelope down on the training sequence's half-turn steps.
        val ramp = 5
        val all = IntArray(ramp) { syms[0] } + syms.toIntArray()
        val gain = DoubleArray(all.size) { if (it < ramp) (it + 1.0) / (ramp + 1) else 1.0 }
        fun rc(x: Double): Double {
            val alpha = 0.6
            val sinc = if (x == 0.0) 1.0 else sin(PI * x) / (PI * x)
            val d = 1 - (2 * alpha * x) * (2 * alpha * x)
            return if (kotlin.math.abs(d) < 1e-9) PI / 4 * sinc else sinc * cos(PI * alpha * x) / d
        }
        val period = (all.size * sps).roundToInt() + gap
        val n = gap + bursts * period
        val out = ByteArray(2 * n)
        val rnd = Random(seed)
        val off = 500_000.0 + (136_975_000 - 136_850_000) + 300.0
        for (k in 0 until n) {
            val tSym = ((k - gap) % period + period) % period / sps - ramp - (if (k < gap) 1e9 else 0.0)
            var re = 0.0
            var im = 0.0
            val j0 = kotlin.math.floor(tSym).toInt()
            for (j in j0 - 5..j0 + 6) {
                val idx = j + ramp
                if (idx < 0 || idx >= all.size) continue
                val h = rc(tSym - j) * gain[idx]
                re += h * cos(all[idx] * PI / 4); im += h * sin(all[idx] * PI / 4)
            }
            val c = 2 * PI * off * k / rate
            val r = re * cos(c) - im * sin(c)
            val q = re * sin(c) + im * cos(c)
            out[2 * k] = (r * 40 + (rnd.nextDouble() - 0.5) * noise).roundToInt().coerceIn(-127, 127).toByte()
            out[2 * k + 1] = (q * 40 + (rnd.nextDouble() - 0.5) * noise).roundToInt().coerceIn(-127, 127).toByte()
        }
        val got = ArrayList<Vdl2Message>()
        val rx = Vdl2Receiver { got += it }
        var o = 0
        while (o < out.size) { val k = minOf(131072, out.size - o); rx.feed(out.copyOfRange(o, o + k), k); o += k }
        return got
    }
}
