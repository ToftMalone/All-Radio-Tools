package com.allnetworktools

import com.allnetworktools.data.sdr.AprsReceiver
import com.allnetworktools.data.sdr.AprsReport
import com.allnetworktools.data.sdr.AprsTx
import com.allnetworktools.data.sdr.Ax25Frame
import com.allnetworktools.data.sdr.Cubesat
import com.allnetworktools.data.sdr.CubesatReceiver
import com.allnetworktools.data.sdr.Dsc
import com.allnetworktools.data.sdr.DscCall
import com.allnetworktools.data.sdr.DscReceiver
import java.util.Random
import kotlin.math.PI
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 1200 Bd tones on FM (APRS, DSC on VHF, the beacons of small satellites) as the radio's bytes at 2 MS/s, a quarter of the rate off, with
 * noise of 12 steps. Levels are in dB-Hz: the carrier's power over the noise's in one hertz.
 */
class AfskSensitivityTest {
    /** How a sender sounds: the deviation of each tone, its clock and its tones off by a share, and where it stands. */
    private class Sender(val mark: Double = 3000.0, val space: Double = 3000.0, val clock: Double = 0.0, val tones: Double = 0.0, val offHz: Double = 0.0, val dsc: Boolean = false)

    private val rnd = Random(77)
    private val noise = FloatArray(1 shl 20) { (12 * rnd.nextGaussian()).toFloat() }
    private val sine = FloatArray(65536) { sin(2 * PI * it / 65536).toFloat() }

    private fun noisy(n: Int) = FloatArray(2 * n).also { var k = 0; while (k < 2 * n) { val m = minOf(2 * n - k, 50_000 + rnd.nextInt(50_000)); System.arraycopy(noise, rnd.nextInt(noise.size - m), it, k, m); k += m } }

    private fun bytes(x: FloatArray) = ByteArray(x.size) { Math.round(x[it]).coerceIn(-127, 127).toByte() }

    /** [line] (1: the mark) from [s] at [dbHz], with 0.1 s of noise before and 0.15 s after. */
    private fun air(line: IntArray, s: Sender, dbHz: Double): ByteArray {
        val spb = RATE / (1200 * (1 + s.clock))
        val sent = (line.size * spb).toInt()
        val x = noisy(200_000 + sent + 300_000)
        val amp = (12 * sqrt(2 * 10.0.pow(dbHz / 10) / RATE)).toFloat()
        val fm = (if (s.dsc) 1300 else 1200) * (1 + s.tones) / RATE; val fs = (if (s.dsc) 2100 else 2200) * (1 + s.tones) / RATE
        var tone = rnd.nextDouble(); var carrier = rnd.nextDouble()
        for (i in 0 until sent) {
            val mark = line[minOf((i / spb).toInt(), line.size - 1)] == 1
            tone += if (mark) fm else fs; if (tone >= 1) tone -= 1
            carrier += 0.25 + (s.offHz + (if (mark) s.mark else s.space) * sine[(tone * 65536).toInt() and 65535]) / RATE; carrier -= Math.floor(carrier)
            val a = (carrier * 65536).toInt()
            x[2 * (200_000 + i)] += amp * sine[(a + 16384) and 65535]; x[2 * (200_000 + i) + 1] += amp * sine[a and 65535]
        }
        return bytes(x)
    }

    private fun feed(b: ByteArray, sink: (ByteArray, Int) -> Unit) { for (i in b.indices step PIECE) { val n = minOf(PIECE, b.size - i); sink(b.copyOfRange(i, i + n), n) } }

    private fun beacon(k: Int) = Cubesat.nrzi(Cubesat.hdlcBits(listOf(AprsTx.frame("F4ABC-$k", AprsTx.positionInfo(48.8566, 2.3522, "/[", "On the road, number $k", 35.0))), 30))

    /** How many of [trials] beacons are read, each at most once and none wrong. */
    private fun aprs(s: Sender, dbHz: Double, trials: Int): Int {
        val got = ArrayList<AprsReport>()
        val rx = AprsReceiver { got += it }
        feed(bytes(noisy(400_000)), rx::feed)
        for (k in 0 until trials) feed(air(beacon(k % 15 + 1), s, dbHz), rx::feed)
        assertTrue("wrong or twice: ${got.map { it.src }}", got.size <= trials && got.all { it.src.startsWith("F4ABC-") && it.comment!!.endsWith("number ${it.src.substringAfter('-')}") })
        return got.size
    }

    private fun satellite(s: Sender, dbHz: Double, trials: Int): Int {
        val got = ArrayList<Ax25Frame>()
        val rx = CubesatReceiver(Cubesat.Mode.Afsk1200) { got += it }
        feed(bytes(noisy(400_000)), rx::feed)
        for (k in 0 until trials) feed(air(beacon(k % 15 + 1), s, dbHz), rx::feed)
        assertTrue("wrong or twice: ${got.map { it.src }}", got.size <= trials && got.all { it.src.startsWith("F4ABC-") })
        return got.size
    }

    private fun dsc(s: Sender, dbHz: Double, trials: Int): Int {
        val got = ArrayList<DscCall>()
        val rx = DscReceiver { got += it }
        feed(bytes(noisy(400_000)), rx::feed)
        var ok = 0
        for (k in 0 until trials) {
            got.clear()
            val from = "%09d".format(227_000_000 + rnd.nextInt(1_000_000))
            val (body, eos) = if (k % 2 == 0) Dsc.allShips(from, 108, 100, 16) to Dsc.EOS_OTHER else Dsc.individual("244660001", 100, from, 100, 126, 72) to Dsc.EOS_ACK_RQ
            feed(air(Dsc.frameBits(body, eos), s, dbHz), rx::feed)
            assertTrue("sent $body, read ${got.map { it.symbols }}", got.size <= 1 && got.all { it.symbols == body })
            ok += got.size
        }
        return ok
    }

    /**
     * Half the beacons were read at 48.7 dB-Hz through the FM discriminator alone and none at 42; 38 is enough for the whole waveform read
     * bit by bit, whatever the sender's deviation, clock and tones, and 20 ppm off tune.
     */
    @Test fun aprsTenDecibelsBelowTheDiscriminator() {
        val flat = aprs(Sender(), 41.0, 10)
        assertTrue("$flat of 10", flat >= 8)
        val off = aprs(Sender(mark = 1636.0, clock = -0.002, offHz = 2900.0), 41.0, 10)
        assertTrue("$off of 10 from a pre-emphasised sender off tune", off >= 8)
        val sloppy = aprs(Sender(clock = 0.004, tones = 0.01, offHz = -1400.0), 41.5, 10)
        assertTrue("$sloppy of 10 from a sender off on everything", sloppy >= 7)
    }

    /** The same for a satellite's beacon with the whole Doppler shift and the radio's error on it: read at 50.4 dB-Hz at best before. */
    @Test fun satelliteBeaconsWithTheirWholeDoppler() {
        val n = satellite(Sender(offHz = 6_300.0), 41.0, 10) + satellite(Sender(mark = 1636.0, offHz = -6_300.0), 41.0, 10)
        assertTrue("$n of 20", n >= 17)
    }

    /** DSC calls, both copies of each symbol and the check character together: half at 46.8 dB-Hz before, at 34 now. */
    @Test fun dscCallsTwelveDecibelsBelowTheDiscriminator() {
        val standard = dsc(Sender(2600.0, 4200.0, dsc = true), 37.0, 10)
        assertTrue("$standard of 10", standard >= 8)
        val off = dsc(Sender(clock = 0.001, offHz = -3100.0, dsc = true), 38.0, 10)
        assertTrue("$off of 10 with the same deviation on both tones, off tune", off >= 8)
    }

    /** Where half are missed, what is read must still be right ([dsc] checks it). */
    @Test fun dscCallsAtTheLimitAreNeverWrong() {
        dsc(Sender(2600.0, 4200.0, dsc = true), 34.0, 12)
        dsc(Sender(offHz = 3100.0, dsc = true), 35.0, 12)
    }

    /** A distress alert goes out five times in a row, without a gap: read once at least, and never as one long call. */
    @Test fun distressAlertSentFiveTimes() {
        val body = Dsc.distressAlert("227123450", 105, 43.5, 5.25, 12, 34)
        val once = Dsc.frameBits(body, Dsc.EOS_OTHER)
        val got = ArrayList<DscCall>()
        val rx = DscReceiver { got += it }
        feed(bytes(noisy(400_000)), rx::feed)
        feed(air((1..5).map { once }.reduce { a, b -> a + b }, Sender(2600.0, 4200.0, dsc = true), 38.0), rx::feed)
        assertTrue("${got.map { it.symbols }}", got.isNotEmpty() && got.all { it.symbols == body })
    }

    /** Calls whose check character is wrong, or that another call takes over in the middle: no symbol is made up to please the check character. */
    @Test fun brokenDscCallsAreNotMended() {
        val got = ArrayList<DscCall>()
        val rx = DscReceiver { got += it }
        feed(bytes(noisy(400_000)), rx::feed)
        for (k in 0 until 12) {
            val one = Dsc.frameBits(Dsc.allShips("%09d".format(227_000_000 + rnd.nextInt(1_000_000)), 108, 100, 16), Dsc.EOS_OTHER)
            val other = Dsc.frameBits(Dsc.individual("244660001", 100, "%09d".format(503_000_000 + rnd.nextInt(1_000_000)), 118, 126, 72), Dsc.EOS_ACK_RQ)
            // From a symbol between the format and the sender's number on.
            val at = 20 + 10 * (20 + rnd.nextInt(8))
            feed(air(one.copyOf(at) + other.copyOfRange(at, other.size), Sender(2600.0, 4200.0, dsc = true), 42.0), rx::feed)
        }
        assertEquals(emptyList<List<Int>>(), got.map { it.symbols })
    }

    /** What the discriminator reads is not handed over again, in a burst alone as in one longer than what is read at a time. */
    @Test fun strongBeaconsComeOnce() {
        assertEquals(4, aprs(Sender(), 56.0, 4))
        assertEquals(4, aprs(Sender(), 50.0, 4))
        for (dbHz in listOf(56.0, 43.0)) {
            val got = ArrayList<AprsReport>()
            val rx = AprsReceiver { got += it }
            feed(bytes(noisy(400_000)), rx::feed)
            feed(air((1..8).map { beacon(it) }.reduce { a, b -> a + b }, Sender(), dbHz), rx::feed)
            assertEquals("$dbHz dB-Hz", (1..8).map { "F4ABC-$it" }, got.map { it.src })
        }
    }

    /** As in the tools: the reading done on its own thread, its message handed over on the thread that feeds. */
    @Test fun readInTheBackground() {
        val here = Thread.currentThread()
        var got = 0
        val rx = AprsReceiver(background = true) { assertEquals(here, Thread.currentThread()); got++ }
        feed(bytes(noisy(400_000)), rx::feed)
        feed(air(beacon(1), Sender(), 43.0), rx::feed)
        val quiet = bytes(noisy(40_000))
        val end = System.nanoTime() + 20_000_000_000
        while (got == 0 && System.nanoTime() < end) { rx.feed(quiet, quiet.size); Thread.sleep(20) }
        assertEquals(1, got)
    }

    /** Bursts of noise and of other signals, 1.5 s in all of each, and each system's calls given to the other's receiver. */
    @Test fun nothingFromOtherSignals() {
        val got = ArrayList<String>()
        val rxs = listOf(AprsReceiver { got += it.src }::feed, DscReceiver { got += "${it.symbols}" }::feed, CubesatReceiver(Cubesat.Mode.Afsk1200) { got += it.src }::feed)
        fun all(b: ByteArray) = rxs.forEach { feed(b, it) }
        all(bytes(noisy(400_000)))
        for (k in 0 until 3) {
            all(bytes(noisy(1_600_000).also { for (i in 600_000 until 1_600_000) it[i] *= 1.3f }))
            all(air(IntArray(600) { rnd.nextInt(2) }, Sender(), 42.0))
            all(air(IntArray(600) { rnd.nextInt(2) }, Sender(dsc = true), 42.0))
            all(air(IntArray(600) { 1 }, Sender(mark = 0.0), 42.0))
        }
        feed(air(beacon(1), Sender(), 42.0), rxs[1])
        feed(air(Dsc.frameBits(Dsc.allShips("227123450", 108, 100, 16), Dsc.EOS_OTHER), Sender(dsc = true), 42.0), rxs[0])
        assertEquals(emptyList<String>(), got)
    }

    private companion object {
        const val RATE = 2_000_000.0
        const val PIECE = 131_072
    }
}
