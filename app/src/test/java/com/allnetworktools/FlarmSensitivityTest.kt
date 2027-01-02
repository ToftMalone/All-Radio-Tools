package com.allnetworktools

import com.allnetworktools.data.sdr.Flarm
import com.allnetworktools.data.sdr.FlarmReceiver
import java.util.Random
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** FLARM frames near the noise through the whole receiver, from the radio's bytes. Eb is the energy of a data bit (two chips, 20 µs). */
class FlarmSensitivityTest {
    private val rate = 2_000_000.0
    private val chip = 20
    private val noiseRms = 11.0

    /** The frequency of each sample of [chips] in units of the deviation, rounded by a Gaussian (BT 0.5, as an nRF905 sends) when [round]. */
    private fun shape(chips: IntArray, round: Boolean): DoubleArray {
        val raw = DoubleArray(chips.size * chip) { if (chips[it / chip] == 1) 1.0 else -1.0 }
        if (!round) return raw
        val sd = 0.375 * chip // the square root of ln 2, over 2π BT, in chips
        val g = DoubleArray(6 * chip + 1) { val u = (it - 3 * chip) / sd; exp(-u * u / 2) }
        val sum = g.sum()
        return DoubleArray(raw.size) { i ->
            var s = 0.0
            for (j in g.indices) s += g[j] * raw[(i + j - 3 * chip).coerceIn(0, raw.size - 1)]
            s / sum
        }
    }

    /**
     * Payloads read of [count] different ones sent on both channels in turn, [offHz] off tune, the carrier moving by [driftHz]
     * from the frame's first bit to its last. Any other payload heard fails the test.
     */
    private fun heard(ebN0: Double, count: Int, seed: Long, round: Boolean, offHz: Double = 0.0, driftHz: Double = 0.0): Int {
        val rnd = Random(seed)
        // Strong signals are kept within the converter's scale, as the radio's gain would.
        val sigma = minOf(noiseRms, 60 / sqrt(10.0.pow(ebN0 / 10) / chip))
        val amp = sigma * sqrt(10.0.pow(ebN0 / 10) / chip)
        val sent = HashSet<List<Int>>()
        val got = ArrayList<List<Int>>()
        val rx = FlarmReceiver { got += it.bytes.take(Flarm.PAYLOAD) }
        repeat(count) { k ->
            val payload = IntArray(Flarm.PAYLOAD) { rnd.nextInt(256) }
            sent += payload.toList()
            val f = shape(IntArray(16) { it and 1 } + Flarm.chips(payload), round)
            val lead = 4000 + rnd.nextInt(200)
            val b = ByteArray(2 * (lead + f.size + 4000))
            var ph = rnd.nextDouble() * 2 * PI
            val centre = (if (k % 2 == 0) 400_000.0 else 600_000.0) + offHz
            for (i in 0 until b.size / 2) {
                val j = i - lead
                val on = if (j in f.indices) amp else 0.0
                if (j in f.indices) ph += 2 * PI * (centre + 50_000.0 * f[j] + driftHz * (j.toDouble() / f.size - 0.5)) / rate
                b[2 * i] = (on * cos(ph) + sigma * rnd.nextGaussian()).roundToInt().coerceIn(-127, 127).toByte()
                b[2 * i + 1] = (on * sin(ph) + sigma * rnd.nextGaussian()).roundToInt().coerceIn(-127, 127).toByte()
            }
            rx.feed(b, b.size)
        }
        rx.feed(ByteArray(32768), 32768)
        assertTrue("a wrong frame", sent.containsAll(got))
        assertEquals("the same frame twice", got.toSet().size, got.size)
        return got.size
    }

    /** Read chip by chip, without the signal's phase, 2 of 40 came out. */
    @Test fun weakFrames() {
        val n = heard(8.5, 40, 3, round = false)
        println("FLARM frames of 40 at 8.5 dB Eb/N0: $n")
        assertTrue("$n", n >= 22)
    }

    /** As real devices send, to a radio 20 ppm off: the same, through the old narrow filters, read none of 40. */
    @Test fun weakRoundedFramesOffTune() {
        val n = heard(7.5, 40, 4, round = true, offHz = 17_366.0)
        println("FLARM rounded frames of 40 at 7.5 dB Eb/N0, 20 ppm off: $n")
        assertTrue("$n", n >= 22)
    }

    /** A carrier that runs by 6 kHz within the frame has no steady phase to read by: the energies of its chips still do. */
    @Test fun wanderingCarrier() {
        val n = heard(15.0, 20, 5, round = true, driftHz = 6_000.0)
        assertTrue("$n", n >= 18)
    }

    @Test fun strongFrames() {
        assertEquals(10, heard(40.0, 10, 6, round = false, offHz = -17_366.0))
        assertEquals(10, heard(40.0, 10, 7, round = true))
    }

    /**
     * Noise matches the sync but for four of its bits some ten times a second and channel, without a carrier behind it.
     * Nor do chirps swept across the channel as LoRa's give a frame, nor keyed data at FLARM's own rate without its sync.
     */
    @Test fun noiseAndOtherSignalsAreNotFrames() {
        val rnd = Random(8)
        var got = 0
        val rx = FlarmReceiver { got++ }
        val b = ByteArray(131072)
        val table = FloatArray(1 shl 16) { (rnd.nextGaussian() * noiseRms).toFloat() }
        var ph = 0.0
        var bit = 1.0
        for (block in 0 until 600) { // 20 s
            val kind = block / 200
            for (i in 0 until b.size / 2) {
                val t = block.toLong() * (b.size / 2) + i
                val f = when (kind) {
                    1 -> 400_000.0 + 125_000.0 * ((t / 2048.0).let { it - floor(it) } - 0.5)
                    2 -> { if (t % chip == 0L) bit = if (rnd.nextBoolean()) 1.0 else -1.0; 600_000.0 + 50_000.0 * bit }
                    else -> 0.0
                }
                ph = (ph + 2 * PI * f / rate) % (2 * PI)
                val a = if (kind == 0) 0.0 else 25.0
                val r = rnd.nextInt()
                b[2 * i] = (a * cos(ph) + table[r and 0xFFFF]).roundToInt().coerceIn(-127, 127).toByte()
                b[2 * i + 1] = (a * sin(ph) + table[r ushr 16]).roundToInt().coerceIn(-127, 127).toByte()
            }
            rx.feed(b, b.size)
            if (block == 199) assertEquals("syncs in noise", 0, rx.demod.syncs)
        }
        assertEquals(0, got)
    }
}
