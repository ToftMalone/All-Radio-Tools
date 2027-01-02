package com.allnetworktools

import com.allnetworktools.data.sdr.Vdl2
import com.allnetworktools.data.sdr.Vdl2Message
import com.allnetworktools.data.sdr.Vdl2Receiver
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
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

    private fun raisedCosine(x: Double): Double {
        val sinc = if (x == 0.0) 1.0 else sin(PI * x) / (PI * x)
        val d = 1 - 1.44 * x * x
        return if (kotlin.math.abs(d) < 1e-9) PI / 4 * sinc else sinc * cos(PI * 0.6 * x) / d
    }

    /**
     * Bursts of 60 to 200 octets, one after the other on [hz], from the radio's bytes: how many of [count] were read,
     * every one of them as sent. [esN0] is a symbol's energy over the noise's density, [ppm] what the radio is off,
     * [beside] how much stronger (dB) another station sends all the time on the next channel, 25 kHz above.
     */
    private fun heard(esN0: Double, count: Int, seed: Int, ppm: Double = 0.0, hz: Long = 136_875_000L, beside: Double? = null): Int {
        val rnd = java.util.Random(seed.toLong())
        val rate = 2_000_000.0
        val sps = rate / Vdl2.SYMBOL_RATE
        val sigma = if (beside == null) 12.0 else 3.0
        // A shaped symbol holds 0.85 of the energy of a flat one.
        val amp = sigma * sqrt(2 * 10.0.pow(esN0 / 10) / (0.85 * sps))
        val sent = HashMap<Int, String>()
        val got = ArrayList<Vdl2Message>()
        val rx = Vdl2Receiver(listOf(hz)) { got += it }
        fun symbols(data: IntArray): IntArray {
            val air = Vdl2.burstBits(data)
            val s = ArrayList<Int>()
            Vdl2.preamblePhase.forEach { s += it and 7 }
            var ph = 0
            for (i in air.indices step 3) {
                ph = (ph + Vdl2.stepForBits((air[i] shl 2) or (air.getOrElse(i + 1) { 0 } shl 1) or air.getOrElse(i + 2) { 0 })) and 7
                s += ph
            }
            return IntArray(5) { s[0] } + s.toIntArray()
        }
        val w = 2 * PI * (500_000.0 + hz - Vdl2.CENTRE_HZ + hz * ppm * 1e-6) / rate
        val w2 = 2 * PI * (500_000.0 + hz + 25_000 - Vdl2.CENTRE_HZ + hz * ppm * 1e-6) / rate
        var t = 0L
        repeat(count) { k ->
            val text = String(CharArray(20 + rnd.nextInt(140)) { 'A' + rnd.nextInt(26) })
            sent[0x300000 + k] = text
            val s = symbols(Vdl2.hdlcBits(listOf(Vdl2.frame(ground, Vdl2.Addr(0x300000 + k, 1), 0x03, Vdl2.acarsInfo(".D-AIBL", "H1", '2', "M01ALH4AB/$text")))))
            val lead = 60_000 + rnd.nextInt(1000)
            val iq = ByteArray(2 * (lead + (s.size * sps).toInt() + 20_000))
            val p = rnd.nextDouble() * 2 * PI
            val other = IntArray((iq.size / 2 / sps).toInt() + 8) { rnd.nextInt(8) }
            fun at(sym: IntArray, x: Double, part: (Double) -> Double): Double {
                var v = 0.0
                val j0 = kotlin.math.floor(x).toInt()
                for (j in j0 - 3..j0 + 4) if (j in sym.indices) v += raisedCosine(x - j) * part(sym[j] * PI / 4)
                return v
            }
            for (i in 0 until iq.size / 2) {
                var re = sigma * rnd.nextGaussian()
                var im = sigma * rnd.nextGaussian()
                fun add(sym: IntArray, x: Double, a: Double, turn: Double) {
                    val r = at(sym, x, ::cos); val q = at(sym, x, ::sin)
                    re += a * (r * cos(turn) - q * sin(turn)); im += a * (r * sin(turn) + q * cos(turn))
                }
                val x = (i - lead) / sps
                if (x > -3 && x < s.size + 3) add(s, x, amp, w * (t % 2_000_000) + p)
                if (beside != null) add(other, i / sps, amp * 10.0.pow(beside / 20), w2 * (t % 2_000_000))
                iq[2 * i] = re.roundToInt().coerceIn(-127, 127).toByte()
                iq[2 * i + 1] = im.roundToInt().coerceIn(-127, 127).toByte()
                t++
            }
            var o = 0
            while (o < iq.size) { val n = minOf(131072, iq.size - o); rx.feed(iq.copyOfRange(o, o + n), n); o += n }
        }
        for (m in got) assertEquals("never a wrong message", sent[m.src.addr], m.acars?.text?.trimStart('/'))
        assertEquals("each only once", got.size, got.map { it.src.addr }.toSet().size)
        return got.size
    }

    /** With each symbol's phase taken from those before it only and the burst read a single way, 6 of 40 came out, on tune and 20 ppm off. */
    @Test fun weakBurstsThroughTheReceiver() {
        val got = heard(14.3, 40, 5) to heard(14.3, 40, 6, ppm = 20.0)
        println("VDL2 bursts of 40 at 14.3 dB Es/N0, on tune and 20 ppm off: $got")
        assertTrue("$got", got.first >= 24 && got.second >= 24)
    }

    /** Hardly a burst reads here, but 400 tries on each must not make one up. */
    @Test fun tooWeakIsSilentRatherThanWrong() {
        val got = heard(11.5, 20, 7)
        assertTrue("$got", got <= 5)
    }

    /** A station 30 dB stronger sends all the time on the next channel: the channel filter keeps it out of the search and the symbols. */
    @Test fun strongNeighbour() {
        val got = heard(18.0, 12, 8, beside = 30.0)
        println("VDL2 bursts of 12 beside a station 30 dB stronger: $got")
        assertTrue("$got", got >= 10)
    }
}
