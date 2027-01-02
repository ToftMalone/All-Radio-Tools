package com.allnetworktools

import com.allnetworktools.data.sdr.HfAudioFront
import com.allnetworktools.data.sdr.Hfdl
import com.allnetworktools.data.sdr.HfdlDecoder
import com.allnetworktools.data.sdr.HfdlMessage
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

/** HFDL bursts in noise, over one path and over two that fade, on tune and with the radio's crystal 20 ppm off. */
class HfdlSensitivityTest {
    private class Signal(val re: FloatArray, val im: FloatArray)

    /** A path that fades: [spread] Hz wide (two standard deviations), of mean power 1, one value a millisecond. */
    private fun fading(ms: Int, spread: Double, r: Random): Signal {
        val f = DoubleArray(24) { r.nextGaussian() * spread / 2 }; val p = DoubleArray(24) { r.nextDouble() * 2 * PI }
        val a = DoubleArray(24) { sqrt(-Math.log(1 - r.nextDouble()) / 24) }
        fun sum(t: Int, part: (Double) -> Double) = f.indices.sumOf { a[it] * part(2 * PI * f[it] * t / 1000 + p[it]) }.toFloat()
        return Signal(FloatArray(ms) { sum(it, ::cos) }, FloatArray(ms) { sum(it, ::sin) })
    }

    /** One burst of rate [m1] at [rate] samples a second, mean power 1, over one steady path or two 2 ms apart that fade at 1 Hz. */
    private fun burst(m1: Int, flight: String, rate: Int, hz: Double, twoPaths: Boolean, r: Random): Signal {
        val pdu = Hfdl.mpduDown(7, 12, listOf(Hfdl.unnumbered(Hfdl.perfData(flight, 53.25, -20.5, 3600, 7, 2))))
        val (x, y) = Hfdl.modulate(m1, pdu, rate, hz, 0.1 + 0.2 * r.nextDouble(), 1f)
        val late = if (twoPaths) rate / 500 else 0
        val re = FloatArray(x.size + late + rate / 10); val im = FloatArray(re.size)
        for (d in if (twoPaths) listOf(0, late) else listOf(0)) {
            val g = if (twoPaths) fading(1000 * re.size / rate + 1, 1.0, r) else null
            val p = r.nextDouble() * 2 * PI
            for (i in x.indices) {
                val t = 1000 * (i + d) / rate
                val a = if (g != null) 0.7071f * g.re[t] else cos(p).toFloat(); val b = if (g != null) 0.7071f * g.im[t] else sin(p).toFloat()
                re[i + d] += x[i] * a - y[i] * b; im[i + d] += x[i] * b + y[i] * a
            }
        }
        return Signal(re, im)
    }

    private fun flight(k: Int) = "EI%04d".format(k)

    /** Every message is one that was sent, and each is given once; how many were. */
    private fun count(got: List<HfdlMessage>, sent: Int): Int {
        // A burst whose head alone came through is given as bad: not read.
        val read = got.filter { it.kind != HfdlMessage.Kind.Bad }
        for (m in read) assertEquals("$m", HfdlMessage.Kind.Performance, m.kind)
        val f = read.map { it.flight!!.trim() }
        assertTrue("$f", f.all { it in (0 until sent).map(::flight) })
        assertEquals("each only once", f.size, f.toSet().size)
        return f.size
    }

    /** How many of [n] bursts are read at [esN0], a symbol's energy over the noise's density in dB, from 12 kS/s. */
    private fun heard(m1: Int, esN0: Double, n: Int, twoPaths: Boolean, hz: Double = 0.0, seed: Long = 1, crashes: Boolean = false): Int {
        val r = Random(seed); val got = ArrayList<HfdlMessage>()
        val dec = HfdlDecoder(8942) { got += it }
        val sigma = sqrt(HfAudioFront.RATE / Hfdl.BAUD / 10.0.pow(esN0 / 10) / 2)
        for (k in 0..n) {
            val s = if (k < n) burst(m1, flight(k), HfAudioFront.RATE, hz, twoPaths, r) else Signal(FloatArray(12_000), FloatArray(12_000))
            for (i in s.re.indices) { s.re[i] += (sigma * r.nextGaussian()).toFloat(); s.im[i] += (sigma * r.nextGaussian()).toFloat() }
            if (crashes) {
                var i = r.nextInt(4000)
                while (i < s.re.size) {
                    repeat(24 + r.nextInt(336)) { if (i < s.re.size) { s.re[i] += (12 * sigma * r.nextGaussian()).toFloat(); s.im[i] += (12 * sigma * r.nextGaussian()).toFloat() }; i++ }
                    i += r.nextInt(8000)
                }
            }
            dec.feed(s.re, s.im, s.re.size)
        }
        return count(got, n)
    }

    /**
     * Static crashes three times a second, 2 to 30 ms long and 22 dB over the noise: 29 and 30 of 30 are read.
     * Taken for plain noise, they left 3 and 4.
     */
    @Test fun staticCrashes() {
        val got = listOf(1 to 5.0, 3 to 13.0).map { (m1, db) -> heard(m1, db, 30, false, crashes = true) }
        println("HFDL bursts of 30 under static crashes at 5 and 13 dB: $got")
        assertTrue("$got", got.all { it >= 22 })
    }

    /** A burst that kept its head alone is one line, not one for each part lost; beside a part that was read, each is told. */
    @Test fun oneLineForALostBurst() {
        for ((whole, lines) in listOf(0 to 1, 1 to 4)) {
            val got = ArrayList<HfdlMessage>(); val dec = HfdlDecoder(8942) { got += it }
            val parts = List(4) { k -> Hfdl.unnumbered(Hfdl.perfData(flight(k), 53.25, -20.5, 3600, 7, 2)) }
            val pdu = Hfdl.mpduDown(7, 12, parts)
            // The head and its check take 12 octets, each part 50.
            for (k in whole until 4) pdu[12 + 50 * k + 20] = (pdu[12 + 50 * k + 20].toInt() xor 0x55).toByte()
            val (x, y) = Hfdl.modulate(2, pdu)
            dec.feed(x, y, x.size); dec.feed(FloatArray(6000), FloatArray(6000), 6000)
            assertEquals("$got", lines, got.size)
            assertEquals(whole, got.count { it.kind != HfdlMessage.Kind.Bad })
        }
    }

    /**
     * What HF does to a signal all the time: two paths 2 ms apart, each fading once a second. 26, 27, 27 and 27 of 30
     * are read; an equaliser that learnt the channel on its way through the burst gave 11, 12, 13 and 4.
     */
    @Test fun twoFadingPaths() {
        val got = listOf(0 to 0.0, 1 to 3.0, 2 to 6.0, 3 to 10.0).map { (m1, db) -> heard(m1, db, 30, true) }
        println("HFDL bursts of 30 over two fading paths at 0, 3, 6 and 10 dB: $got")
        assertTrue("$got", got.all { it >= 22 })
    }

    /**
     * One steady path: 34, 32 and 34 of 40 are read. Keeping the first way of reading a burst that gave anything, even with
     * broken parts, gave 23, 15 and 9.
     */
    @Test fun whiteNoise() {
        val got = listOf(1 to -0.6, 2 to 2.2, 3 to 6.2).map { (m1, db) -> heard(m1, db, 40, false) }
        println("HFDL bursts of 40 in white noise at -0.6, 2.2 and 6.2 dB: $got")
        assertTrue("$got", got.all { it >= 28 })
    }

    /** Strong bursts of all eight kinds, up to 550 Hz off either way. */
    @Test fun everyRateOffTune() {
        for (m1 in 0..7) for (hz in listOf(-550.0, 30.0, 550.0)) assertEquals("rate $m1, $hz Hz", 2, heard(m1, 25.0, 2, false, hz))
    }

    /**
     * From the radio's bytes, its crystal 20 ppm off at 21.934 MHz: 440 Hz, and its clock too.
     * All 8 are read; a search up to 250 Hz gave none.
     */
    @Test fun crystalOffInTheUpperBand() {
        val r = Random(3); val got = ArrayList<HfdlMessage>()
        val dec = HfdlDecoder(21934) { got += it }
        val front = HfAudioFront { re, im, n -> dec.feed(re, im, n) }
        val rate = HfAudioFront.SAMPLE_RATE * (1 + 20e-6)
        val sigma = 8.0; val amp = sigma * sqrt(2 * 10.0.pow(1.0) * Hfdl.BAUD / rate)
        // The radio is tuned a quarter of its rate under the dial, and 20 ppm over that.
        val w = 2 * PI * (HfAudioFront.SAMPLE_RATE / 4 - (21_934_000 - HfAudioFront.SAMPLE_RATE / 4) * 20e-6) / rate
        val n = 8
        for (k in 0 until n) {
            val s = burst(3, flight(k), 48_000, 0.0, true, r)
            val iq = ByteArray(2 * ((s.re.size - 2) * (rate / 48_000)).toInt())
            for (i in 0 until iq.size / 2) {
                val t = i * 48_000.0 / rate; val j = t.toInt(); val u = t - j
                val x = s.re[j] + (s.re[j + 1] - s.re[j]) * u; val y = s.im[j] + (s.im[j + 1] - s.im[j]) * u
                val c = cos(w * i); val d = sin(w * i)
                iq[2 * i] = (amp * (x * c - y * d) + sigma * r.nextGaussian()).roundToInt().coerceIn(-128, 127).toByte()
                iq[2 * i + 1] = (amp * (x * d + y * c) + sigma * r.nextGaussian()).roundToInt().coerceIn(-128, 127).toByte()
            }
            front.feed(iq, iq.size)
        }
        dec.feed(FloatArray(12_000), FloatArray(12_000), 12_000)
        println("HFDL bursts of $n at 1800 bit/s and 10 dB, 20 ppm off: ${got.size}")
        assertTrue("${got.size}", count(got, n) >= 6)
    }

    /** Four minutes of noise, then other modems at HFDL's own speed on its own carrier, with its probes but not its start: no message. */
    @Test fun nothingElseIsRead() {
        val r = Random(4); val got = ArrayList<HfdlMessage>()
        val dec = HfdlDecoder(8942) { got += it }
        val x = FloatArray(12_000); val y = FloatArray(12_000)
        repeat(240) {
            for (i in x.indices) { x[i] = r.nextGaussian().toFloat(); y[i] = r.nextGaussian().toFloat() }
            dec.feed(x, y, x.size)
        }
        for (m in listOf(2, 4, 8)) repeat(10) {
            val s = DoubleArray(1830) { k -> if (k % 45 < 30) 2 * PI * r.nextInt(m) / m else if (Hfdl.T[k % 45 - 30] > 0) 0.0 else PI }
            val re = FloatArray(12_000); val im = FloatArray(12_000)
            for (i in re.indices) {
                val u = i * Hfdl.BAUD / HfAudioFront.RATE; val ph = 2 * PI * Hfdl.CARRIER_HZ * i / HfAudioFront.RATE
                var a = 0.0; var b = 0.0
                for (k in maxOf(0, u.toInt() - 5)..minOf(s.size - 1, u.toInt() + 6)) { val h = Hfdl.rrc(u - k); a += h * cos(s[k]); b += h * sin(s[k]) }
                re[i] = (a * cos(ph) - b * sin(ph) + 0.1 * r.nextGaussian()).toFloat(); im[i] = (a * sin(ph) + b * cos(ph) + 0.1 * r.nextGaussian()).toFloat()
            }
            dec.feed(re, im, re.size)
        }
        assertEquals("$got", 0, got.size)
    }
}
