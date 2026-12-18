package com.allnetworktools

import com.allnetworktools.data.sdr.AdsbDemodulator
import com.allnetworktools.data.sdr.ModeS
import java.util.Random
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** ADS-B in noise: how far the demodulator reads, and that it never invents a frame. */
class AdsbSensitivityTest {
    /** A DF17 frame from [icao] with a random ME field and its parity. */
    private fun df17(icao: Int, rnd: Random): ByteArray {
        val m = ByteArray(14)
        m[0] = (17 shl 3 or 5).toByte()
        m[1] = (icao shr 16).toByte(); m[2] = (icao shr 8).toByte(); m[3] = icao.toByte()
        for (i in 4 until 11) m[i] = rnd.nextInt(256).toByte()
        val pi = ModeS.crc(m, 11)
        m[11] = (pi shr 16).toByte(); m[12] = (pi shr 8).toByte(); m[13] = pi.toByte()
        return m
    }

    /** PPM at 2 MS/s, each frame at its own amplitude, random carrier phase and a fractional pulse timing, as bytes. */
    private fun waveform(msgs: List<Pair<ByteArray, Double>>, noise: Double, rnd: Random): ByteArray {
        val total = 4000 + msgs.size * 700
        val envI = DoubleArray(total)
        val envQ = DoubleArray(total)
        var at = 1000.0 + 13
        for ((msg, amp) in msgs) {
            val ph = rnd.nextDouble() * 2 * PI
            val frac = rnd.nextDouble()
            fun pulse(half: Int) {
                // A 0.5 µs pulse starting [frac] of a sample late: it covers the sample by (1 - frac) and the next by frac.
                val s = (at + half).toInt()
                envI[s] += amp * (1 - frac) * cos(ph); envQ[s] += amp * (1 - frac) * sin(ph)
                envI[s + 1] += amp * frac * cos(ph); envQ[s + 1] += amp * frac * sin(ph)
            }
            for (p in intArrayOf(0, 2, 7, 9)) pulse(p)
            for (bit in 0 until 112) {
                val one = (msg[bit / 8].toInt() shr (7 - bit % 8)) and 1 == 1
                pulse(16 + 2 * bit + if (one) 0 else 1)
            }
            at += 600 + rnd.nextInt(80) + frac
        }
        return ByteArray(total * 2) { i ->
            val n = i / 2
            val s = (if (i % 2 == 0) envI[n] else envQ[n]) + rnd.nextGaussian() * noise
            Math.round(s).toInt().coerceIn(-128, 127).toByte()
        }
    }

    /**
     * [n] frames from one aircraft at [amp] over noise 10 (one strong frame first when [known]): how many come out, all
     * checked to be what was sent.
     */
    /**
     * [n] frames from one aircraft at [amp] over noise of deviation 10 (one strong frame first when [known]), with the bits
     * of [errors] sent wrong in every weak frame: how many weak frames come out, every one checked to be one that was sent.
     */
    private fun heard(amp: Double, n: Int, known: Boolean, seed: Long, errors: (Random) -> List<Int> = { emptyList() }): Int {
        val rnd = Random(seed)
        val icao = 0x3C0000 or rnd.nextInt(0xFFFF)
        val sent = ArrayList<Pair<ByteArray, Double>>()
        val strong = df17(icao, rnd)
        if (known) sent += strong to 80.0
        val want = HashSet<String>()
        repeat(n) {
            val m = df17(icao, rnd)
            want += ModeS.hex(m)
            val air = m.copyOf()
            for (i in errors(rnd)) air[i / 8] = (air[i / 8].toInt() xor (0x80 ushr (i % 8))).toByte()
            sent += air to amp
        }
        val iq = waveform(sent, 10.0, rnd)
        val got = ArrayList<String>()
        val d = AdsbDemodulator { msg, _ -> got += ModeS.hex(msg) }
        var i = 0
        while (i < iq.size) { val len = minOf(65536, iq.size - i); d.feed(iq.copyOfRange(i, i + len), len); i += len }
        val weak = got.filter { it != ModeS.hex(strong) }
        weak.forEach { assertTrue("a frame that was not sent: $it", it in want) }
        return weak.size
    }

    /** Every error of one or two bits has its own syndrome: mending one bit from it cannot take a frame elsewhere. */
    @Test fun oneAndTwoBitErrorsHaveDistinctSyndromes() {
        val seen = HashMap<Int, String>()
        val m = ByteArray(14)
        fun flip(i: Int) { m[i / 8] = (m[i / 8].toInt() xor (0x80 ushr (i % 8))).toByte() }
        for (i in 0 until 112) {
            flip(i)
            assertTrue(seen.put(ModeS.syndrome(m), "$i") == null)
            for (j in i + 1 until 112) {
                flip(j)
                val s = ModeS.syndrome(m)
                assertTrue("$i,$j vs ${seen[s]}", s != 0 && seen.put(s, "$i,$j") == null)
                flip(j)
            }
            flip(i)
        }
        for (i in 0 until 112) { flip(i); assertEquals(i, ModeS.singleBit(ModeS.syndrome(m))); flip(i) }
    }

    /**
     * A distant aircraft whose every frame arrives with one bit wrong (a clear wrong bit, where interference fell): the
     * syndrome mends it, and two such frames agreeing on the address make the aircraft known. Before, a frame was only
     * mended for an aircraft already heard cleanly, and only among its ten least certain bits: none came out.
     */
    @Test fun newAircraftHeardThroughOneBitErrors() {
        var got = 0
        for (seed in 1L..5L) got += heard(100.0, 20, known = false, seed = seed) { r -> listOf(5 + r.nextInt(107)) }
        println("ADSB one wrong bit per frame, new aircraft: $got/100")
        // The first frame of each aircraft waits for a second one; the rest come through (some lost to the noise).
        assertTrue("$got/100", got >= 70)
    }

    /** One mended frame alone never shows an aircraft. */
    @Test fun oneMendedFrameAloneIsHeldBack() {
        for (seed in 1L..5L) assertEquals(0, heard(70.0, 1, known = false, seed = seed) { r -> listOf(5 + r.nextInt(107)) })
    }

    /** Weak frames over noise: the curve where frames start to come out, never a wrong one. */
    @Test fun weakFramesInNoise() {
        val got = listOf(40.0, 45.0, 50.0, 60.0).associateWith { amp -> (1..10L).sumOf { heard(amp, 40, it % 2 == 0L, it) } }
        println("ADSB weak frames in noise (of 400): $got")
        assertTrue("$got", got.getValue(45.0) >= 55)
        assertTrue("$got", got.getValue(50.0) >= 105)
    }

    /** Seconds of noise at several levels give no message, though weaker preambles are now read. */
    @Test fun noiseDecodesNothing() {
        for ((seed, sigma) in listOf(1L to 3.0, 2L to 10.0, 3L to 30.0)) {
            val rnd = Random(seed)
            val d = AdsbDemodulator { msg, _ -> throw AssertionError("noise gave ${ModeS.hex(msg)}") }
            val buf = ByteArray(1 shl 20)
            repeat(4) {
                for (i in buf.indices) buf[i] = Math.round(rnd.nextGaussian() * sigma).toInt().coerceIn(-128, 127).toByte()
                d.feed(buf, buf.size)
            }
            assertEquals(0, d.decoded)
        }
    }

    /**
     * A Comm-B reply (DF20 / DF21) has no CRC of its own: it is kept when its parity names an aircraft heard cleanly, so
     * noise gives one now and then, more with more aircraft known. With 20000 known (to make it countable), 16 s of noise
     * give about one, as before preambles were read down to 0.6 of the noise; read there for Comm-B too, they gave five.
     */
    @Test fun noiseGivesNoCommBForKnownAircraft() {
        val rnd = Random(7)
        val known = (0 until 20000).map { df17(0x100000 + it * 37, rnd) to 80.0 }
        var commB = 0
        var clean = 0
        val d = AdsbDemodulator { msg, _ -> if (ModeS.df(msg) >= 20) commB++ else clean++ }
        val iq = waveform(known, 10.0, rnd)
        var i = 0
        while (i < iq.size) { val len = minOf(65536, iq.size - i); d.feed(iq.copyOfRange(i, i + len), len); i += len }
        assertTrue("$clean clean frames", clean >= 10000)
        val buf = ByteArray(1 shl 20)
        repeat(64) {
            for (k in buf.indices) buf[k] = Math.round(rnd.nextGaussian() * 10.0).toInt().coerceIn(-128, 127).toByte()
            d.feed(buf, buf.size)
        }
        println("ADSB Comm-B from 16 s of noise, 20000 known: $commB"); assertTrue("$commB", commB <= 2)
    }
}
