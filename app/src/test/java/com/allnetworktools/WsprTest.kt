package com.allnetworktools

import com.allnetworktools.data.sdr.Wspr
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

class WsprTest {
    /** Two minutes at 375 S/s with signals at [freq] Hz from the window's centre, starting [start] s in. */
    private fun slot(signals: List<Triple<ByteArray, Double, Double>>, snrDb: Double, seed: Long): Pair<FloatArray, FloatArray> {
        val n = 116 * Wspr.RATE
        val rnd = Random(seed)
        // Unit noise power over 375 Hz; the 2500 Hz reference band would hold 2500/375 of that density.
        val re = FloatArray(n) { (rnd.nextGaussian() * sqrt(0.5)).toFloat() }
        val im = FloatArray(n) { (rnd.nextGaussian() * sqrt(0.5)).toFloat() }
        val amp = sqrt((2500.0 / Wspr.RATE) * Math.pow(10.0, snrDb / 10))
        for ((data, freq, start) in signals) {
            val sym = Wspr.symbols(data)
            var ph = 0.0
            val s0 = (start * Wspr.RATE).toInt()
            for (k in 0 until Wspr.SYMBOLS) for (j in 0 until Wspr.SYMBOL_SAMPLES) {
                ph += 2 * PI * (freq + (sym[k] - 1.5) * Wspr.TONE_HZ) / Wspr.RATE
                val i = s0 + k * Wspr.SYMBOL_SAMPLES + j
                if (i < n) { re[i] += (amp * cos(ph)).toFloat(); im[i] += (amp * sin(ph)).toFloat() }
            }
        }
        return re to im
    }

    @Test fun messagesRoundTrip() {
        for ((c, g, p) in listOf(Triple("K1ABC", "FN42", 37), Triple("F4ABC", "JN18", 30), Triple("G4XYZ", "IO91", 23), Triple("W1AW", "FN31", 0), Triple("9A1A", "JN75", 60))) {
            val s = Wspr.unpack(Wspr.pack(c, g, p)!!)!!
            assertEquals("$c $g $p", s.text)
        }
        assertNull(Wspr.pack("PJ4/K1ABC", "FN42", 37))
        assertNull(Wspr.pack("K1ABC", "ZZ99", 37))
        assertEquals(5.0, Wspr.unpack(Wspr.pack("K1ABC", "FN42", 37)!!)!!.watts, 0.02)
    }

    @Test fun channelSymbols() {
        val s = Wspr.symbols(Wspr.pack("K1ABC", "FN42", 37)!!)
        assertEquals(162, s.size)
        // The low bit is the sync vector.
        for (k in s.indices) assertEquals(Wspr.SYNC[k], s[k] and 1)
        // The interleaver is a permutation of the 162 positions.
        assertEquals((0 until 162).toSet(), Wspr.INTERLEAVE.toSet())
        assertEquals(0, Wspr.INTERLEAVE[0]); assertEquals(128, Wspr.INTERLEAVE[1]); assertEquals(64, Wspr.INTERLEAVE[2])
    }

    @Test fun sequentialDecoderMendsErrors() {
        val d = Wspr.pack("F4ABC", "JN18", 30)!!
        val sym = Wspr.symbols(d)
        val llr = FloatArray(176)
        for (q in 0 until 162) llr[q] = if ((sym[Wspr.INTERLEAVE[q]] shr 1) == 1) 2f else -2f
        // Twelve symbols flipped.
        for (q in listOf(5, 17, 30, 44, 61, 73, 88, 99, 110, 125, 140, 155)) llr[q] = -llr[q]
        assertEquals("F4ABC JN18 30", Wspr.unpack(Wspr.sequentialDecode(llr)!!)!!.text)
    }

    /** Fano's decoder searching its whole budget on soft bits of noise alone, at the scale [Wspr.decode] gives them. */
    @Test fun sequentialDecoderFindsNothingInNoise() {
        for (t in 0 until 50) {
            val r = Random(700L + t)
            val rms = if (t % 2 == 0) 3.5f else 2f
            val llr = FloatArray(176)
            for (q in 0 until 162) llr[q] = r.nextGaussian().toFloat() * rms
            val data = Wspr.sequentialDecode(llr)
            assertTrue("noise $t gave ${data?.let { Wspr.unpack(it)?.text }}", data == null)
        }
    }

    @Test fun decodesSignalsInNoise() {
        val (re, im) = slot(listOf(Triple(Wspr.pack("F4ABC", "JN18", 30)!!, -42.0, 1.0), Triple(Wspr.pack("K1ABC", "FN42", 37)!!, 61.3, 2.0)), snrDb = -24.0, seed = 3)
        val got = Wspr.decode(re, im)
        assertEquals(setOf("F4ABC JN18 30", "K1ABC FN42 37"), got.map { it.text }.toSet())
        val a = got.first { it.call == "F4ABC" }
        assertEquals(1500f - 42f, a.freqHz, 0.5f)
        assertEquals(0f, a.dtS, 0.2f)
        assertTrue("snr ${a.snrDb}", a.snrDb in -30..-18)
    }

    @Test fun noiseAloneDecodesNothing() {
        val (re, im) = slot(emptyList(), 0.0, 9)
        assertTrue(Wspr.decode(re, im).isEmpty())
    }

    /** The WSJT-X sample recording: real stations, real callsigns. */
    @Test fun decodesTheWsjtxSample() {
        val b = javaClass.getResourceAsStream("/wspr/150426_0918.iq")!!.readBytes()
        val n = b.size / 4
        val re = FloatArray(n) { (((b[4 * it].toInt() and 0xFF) or (b[4 * it + 1].toInt() shl 8)) / 32768f) }
        val im = FloatArray(n) { (((b[4 * it + 2].toInt() and 0xFF) or (b[4 * it + 3].toInt() shl 8)) / 32768f) }
        val got = Wspr.decode(re, im)
        println("WSJT-X sample: " + got.joinToString { "${it.text} ${it.snrDb} dB ${"%.1f".format(it.freqHz)} Hz dt ${"%.1f".format(it.dtS)}" })
        // The stations WSJT-X decodes in this sample.
        val calls = got.map { it.call }.toSet()
        for (c in listOf("W3HH", "WD4LHT", "ND6P", "W5BIT", "KI7CI")) assertTrue("$c missing from $calls", c in calls)
        assertEquals("EL89", got.first { it.call == "W3HH" }.grid)
    }

    private val calls = listOf(Triple("F4ABC", "JN18", 30), Triple("K1ABC", "FN42", 37), Triple("G4XYZ", "IO91", 23), Triple("W1AW", "FN31", 0))

    /**
     * −29.5 dB at random frequencies and start times: Fano's decoder searching longer, and candidates taken from 1.3
     * times the noise, decode 10 of these 16 (the stack decoder with its 60 000 nodes and the 1.5 gate, 6).
     */
    @Test fun decodesNearTheLimit() {
        var ok = 0
        for (t in 0 until 16) {
            val r = Random(600L + t); val c = calls[t % 4]
            val (re, im) = slot(listOf(Triple(Wspr.pack(c.first, c.second, c.third)!!, -80.0 + r.nextDouble() * 160.0, 0.5 + r.nextDouble() * 1.5)), -29.5, 9000L + t)
            val got = Wspr.decode(re, im)
            assertTrue("false ${got.map { it.text }}", got.all { it.call == c.first })
            if (got.isNotEmpty()) ok++
        }
        println("WSPR at -29.5 dB: $ok of 16")
        assertTrue("$ok of 16", ok >= 9)
    }

    /** Below the limit (−31 to −33 dB) the candidates are searched to the end and give up: nothing false comes out. */
    @Test fun tooWeakGivesNothingFalse() {
        for (t in 0 until 12) {
            val r = Random(500L + t); val c = calls[t % 4]
            val (re, im) = slot(listOf(Triple(Wspr.pack(c.first, c.second, c.third)!!, -80.0 + r.nextDouble() * 160.0, 0.5 + r.nextDouble() * 1.5)), -31.0 - t % 3, 8000L + t)
            val got = Wspr.decode(re, im)
            assertTrue("false ${got.map { it.text }}", got.all { it.call == c.first })
        }
        for (seed in 20L..31L) assertTrue(Wspr.decode(slot(emptyList(), 0.0, seed).first, slot(emptyList(), 0.0, seed).second).isEmpty())
    }
}
