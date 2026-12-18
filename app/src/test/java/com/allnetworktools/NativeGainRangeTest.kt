package com.allnetworktools

import com.allnetworktools.data.sdr.Airspy
import com.allnetworktools.data.sdr.AutoGain
import com.allnetworktools.data.sdr.Fft
import com.allnetworktools.data.sdr.GainProfile
import com.allnetworktools.data.sdr.PlutoSdr
import com.allnetworktools.data.sdr.R82xx
import com.allnetworktools.data.sdr.RtlSdr
import java.util.Random
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The automatic gain on the radios with their own gain scale (RTL-SDR, Airspy, PlutoSDR): its LNA + VGA range must
 * cover the radio's whole range, amplifier flag or not. It used to be spread out of 116 dB (LNA + VGA + the HackRF's
 * amplifier), so a tool that leaves the amplifier off (ADS-B, radiosondes, APRS, the spectrum) stopped short of the
 * radio's highest gain.
 */
class NativeGainRangeTest {
    /** The mapping as it was: (LNA + VGA + 14 with the amplifier) out of 116. */
    private fun oldRtl(lna: Int, vga: Int, amp: Boolean): Int {
        val steps = R82xx.GAINS
        val total = lna + vga + (if (amp) 14 else 0)
        val wanted = (steps.first() + total * (steps.last() - steps.first()) / 116).coerceIn(steps.first(), steps.last())
        return steps.minBy { Math.abs(it - wanted) }
    }

    @Test fun theTopOfTheLoopIsTheTopOfTheRadio() {
        val (lna, vga) = AutoGain.split(102, 40)
        // Before: the amplifier flag, hidden on these radios, decided whether the top was reachable.
        assertEquals(434, oldRtl(lna, vga, amp = false))
        assertEquals(496, oldRtl(lna, vga, amp = true))
        assertEquals(496, RtlSdr.gainStep(R82xx.GAINS, lna, vga))
        assertEquals(21, Airspy.presetFor(lna, vga))
        assertEquals(73, PlutoSdr.gainDb(lna, vga))
        // And the bottom is the bottom.
        assertEquals(0, RtlSdr.gainStep(R82xx.GAINS, 0, 0))
        assertEquals(0, Airspy.presetFor(0, 0))
        assertEquals(0, PlutoSdr.gainDb(0, 0))
    }

    @Test fun thePlutoStaysWithinTheBandHighestGain() {
        val (lna, vga) = AutoGain.split(102, 40)
        assertEquals(73, PlutoSdr.maxGainDb(433_000_000))
        assertEquals(73, PlutoSdr.maxGainDb(1_299_999_999))
        assertEquals(71, PlutoSdr.maxGainDb(1_300_000_000))
        assertEquals(71, PlutoSdr.maxGainDb(2_400_000_000))
        assertEquals(62, PlutoSdr.maxGainDb(5_800_000_000))
        for (hz in longArrayOf(100_000_000, 2_400_000_000, 5_800_000_000)) {
            val max = PlutoSdr.maxGainDb(hz)
            assertEquals(max, PlutoSdr.gainDb(lna, vga, max))
            for (t in 0..102 step 2) {
                val (l, v) = AutoGain.split(t, 40)
                assertTrue("$hz $t", PlutoSdr.gainDb(l, v, max) in 0..max)
            }
        }
    }

    @Test fun theMappingRisesWithTheGain() {
        var last = -1
        for (t in 0..102 step 2) {
            val (l, v) = AutoGain.split(t, 40)
            val g = RtlSdr.gainStep(R82xx.GAINS, l, v)
            assertTrue("$t: $g after $last", g >= last)
            last = g
        }
    }

    /**
     * A model RTL-SDR, not a measured one: the tuner's gain [g] (tenths of a dB) in front of an 8-bit converter,
     * receiver noise whose figure improves as the gain rises, a weak tone. At 49.6 dB the noise stands about 2.5 steps
     * of the converter. It shows that the loop now reaches the top gain, not how many dB a real stick gains from it.
     */
    private class FakeRtl(seed: Long) {
        var g = 300
        var noiseDbm = -111.0
        val tones = ArrayList<Pair<Double, Double>>()
        private val rnd = Random(seed)
        private var n = 0L

        fun db() = g / 10.0
        fun nf() = 4 + 0.25 * (49.6 - db())
        private fun toDbfs() = db() + 23.4

        fun buffer(samples: Int = 4096): ByteArray {
            val sigma = 10.0.pow((noiseDbm + nf() + toDbfs()) / 20) / sqrt(2.0) * 128
            val amps = tones.map { (dbm, f) -> 10.0.pow((dbm + toDbfs()) / 20) * 128 to f }
            val out = ByteArray(2 * samples)
            for (k in 0 until samples) {
                var i = sigma * rnd.nextGaussian() - 0.5
                var q = sigma * rnd.nextGaussian() - 0.5
                for ((a, f) in amps) { val ph = 2 * PI * f * n; i += a * cos(ph); q += a * sin(ph) }
                out[2 * k] = Math.round(i).toInt().coerceIn(-128, 127).toByte()
                out[2 * k + 1] = Math.round(q).toInt().coerceIn(-128, 127).toByte()
                n++
            }
            return out
        }

        fun snr(f: Double): Double {
            val size = 4096
            val fft = Fft(size)
            val acc = DoubleArray(size)
            repeat(16) {
                val b = buffer(size)
                val w = { k: Int -> (0.5 - 0.5 * cos(2 * PI * k / size)).toFloat() }
                val re = FloatArray(size) { b[2 * it].toFloat() * w(it) }
                val im = FloatArray(size) { b[2 * it + 1].toFloat() * w(it) }
                fft.forward(re, im)
                for (k in 0 until size) acc[k] += re[k].toDouble() * re[k] + im[k].toDouble() * im[k]
            }
            val bin = Math.round(f * size).toInt()
            val sig = (bin - 1..bin + 1).maxOf { acc[Math.floorMod(it, size)] }
            val noise = acc.filterIndexed { k, _ -> kotlin.math.abs(k - bin) > 8 && k in 8 until size - 8 }.sorted().let { it[it.size / 2] }
            return 10 * log10(sig / noise)
        }

        fun clipShare(): Double { val b = buffer(16384); return b.count { it >= 127 || it <= -128 }.toDouble() / b.size }
    }

    /** Runs the automatic gain for [seconds] against [fe], turning its LNA / VGA into a tuner step with [map]. */
    private fun run(fe: FakeRtl, g: AutoGain, seconds: Double, map: (Int, Int) -> Int) {
        var t = 0.0
        while (t < seconds) {
            val step = g.feed(fe.buffer(), 8192, (t * 1e9).toLong())
            if (step != null) fe.g = map(step.first, step.second)
            t += 0.05
        }
    }

    @Test fun aWeakSignalGetsTheStickHighestGain() {
        val tone = -122.0 to 0.1
        val before = FakeRtl(3).apply { tones += tone }
        run(before, AutoGain(GainProfile.Narrow, 32, 30), 25.0) { l, v -> oldRtl(l, v, amp = false) }
        val after = FakeRtl(3).apply { tones += tone }
        run(after, AutoGain(GainProfile.Narrow, 32, 30), 25.0) { l, v -> RtlSdr.gainStep(R82xx.GAINS, l, v) }
        val snrBefore = before.snr(tone.second)
        val snrAfter = after.snr(tone.second)
        println("RTL-SDR auto gain, weak tone: ${before.g / 10.0} dB -> SNR %.1f dB before, ${after.g / 10.0} dB -> SNR %.1f dB now".format(snrBefore, snrAfter))
        assertTrue("old mapping stopped at ${before.g}", before.g <= 434)
        assertTrue("now at ${after.g}", after.g > 434)
        assertTrue("SNR $snrBefore -> $snrAfter", snrAfter >= snrBefore + 1.0)
        assertTrue(after.clipShare() < 0.0005)
    }

    @Test fun aStrongSignalStillComesDown() {
        val fe = FakeRtl(5).apply { tones += -40.0 to 0.12 }
        run(fe, AutoGain(GainProfile.Narrow, 40, 62), 20.0) { l, v -> RtlSdr.gainStep(R82xx.GAINS, l, v) }
        assertTrue("gain ${fe.g}, clip ${fe.clipShare()}", fe.clipShare() < 0.0005)
        assertTrue("gain ${fe.g}", fe.g < 400)
    }
}
