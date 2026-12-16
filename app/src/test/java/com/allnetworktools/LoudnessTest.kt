package com.allnetworktools

import com.allnetworktools.data.sdr.ListenMode
import com.allnetworktools.data.sdr.ListenReceiver
import com.allnetworktools.data.sdr.Loudness
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The Listen tool's loudness boost (issue #39): louder without bending the waveform, never past full scale. */
class LoudnessTest {
    private val rate = ListenReceiver.AUDIO_RATE

    private fun sine(amp: Double, hz: Double, n: Int) = FloatArray(n) { (amp * sin(2 * PI * hz * it / rate)).toFloat() }

    /** Mono through the limiter, left channel out. */
    private fun through(x: FloatArray, db: Float, l: Loudness = Loudness(rate)) = FloatArray(x.size) { l.process(x[it], x[it], db); l.left }

    /** Amplitude of the [hz] component and the distortion (what is left once it is taken out, over it), from [from] on. */
    private fun fit(y: FloatArray, hz: Double, from: Int): Pair<Double, Double> {
        var c = 0.0; var s = 0.0
        val n = y.size - from
        for (i in from until y.size) { val w = 2 * PI * hz * i / rate; c += y[i] * cos(w); s += y[i] * sin(w) }
        c *= 2.0 / n; s *= 2.0 / n
        var res = 0.0
        for (i in from until y.size) { val w = 2 * PI * hz * i / rate; val e = y[i] - (c * cos(w) + s * sin(w)); res += e * e }
        val amp = sqrt(c * c + s * s)
        return amp to sqrt(res / n) / (amp / sqrt(2.0))
    }

    @Test fun fullScaleSineAt24DbStaysCleanAndUnderFullScale() {
        // A whole period count over the measure, so the fit is exact for a clean sine.
        val y = through(sine(1.0, 1_000.0, rate), 24f)
        assertTrue("peak ${y.maxOf { abs(it) }}", y.all { abs(it) <= Loudness.CEILING + 1e-4f })
        val (amp, thd) = fit(y, 1_000.0, rate / 2)
        assertTrue("THD $thd", thd < 0.01)
        assertEquals(Loudness.CEILING.toDouble(), amp, 0.02)
    }

    @Test fun quietSineComesOut12DbLouderUndistorted() {
        val a = Math.pow(10.0, -30.0 / 20)
        val y = through(sine(a, 1_000.0, rate), 12f)
        val (amp, thd) = fit(y, 1_000.0, rate / 2)
        assertEquals(12.0, 20 * log10(amp / a), 0.1)
        assertTrue("THD $thd", thd < 1e-3)
    }

    @Test fun zeroBoostLeavesTheSamplesAlone() {
        val x = sine(1.0, 997.0, 20_000)
        val l = Loudness(rate)
        assertArrayEquals(x, through(x, 0f, l), 0f)
        // On, then off again: straight through once more, nothing left over from the boosted part.
        through(x, 18f, l)
        assertArrayEquals(x, through(x, 0f, l), 0f)
    }

    @Test fun aSuddenLoudBurstIsCaughtBeforeItPasses() {
        // Quiet, then full scale at once, with the boost up: the look-ahead turns the gain down in time.
        val x = FloatArray(rate) { i -> (if (i < rate / 2) 0.01 else 1.0).toFloat() * sin(2 * PI * 440.0 * i / rate).toFloat() }
        val y = through(x, 24f)
        assertTrue("peak ${y.maxOf { abs(it) }}", y.all { abs(it) <= Loudness.CEILING + 1e-4f })
    }

    @Test fun stereoSidesShareOneGain() {
        val l = Loudness(rate)
        val left = FloatArray(rate); val right = FloatArray(rate)
        for (i in 0 until rate) {
            val v = sin(2 * PI * 1_000.0 * i / rate).toFloat()
            l.process(v, 0.25f * v, 24f)
            left[i] = l.left; right[i] = l.right
        }
        // The loud left side sets the gain; the right one keeps its quarter of it, the image does not move.
        for (i in rate / 2 until rate) if (abs(left[i]) > 0.1f) assertEquals(0.25, (right[i] / left[i]).toDouble(), 1e-4)
    }

    @Test fun receiverWithoutBoostIsUnchanged() {
        fun run(boost: Float?): FloatArray {
            val got = ArrayList<Float>()
            val rx = ListenReceiver { b, n -> for (i in 0 until n) got += b[i] }
            rx.mode = ListenMode.Nfm
            if (boost != null) rx.boostDb = boost
            // A 1 kHz tone at 2 kHz of deviation (index 2), for half a second.
            val buf = ByteArray(2 * 1_000_000)
            for (k in 0 until 1_000_000) {
                val ph = 2.0 * sin(2 * PI * 1_000.0 * k / 2_000_000.0)
                buf[2 * k] = (100 * cos(ph)).toInt().toByte()
                buf[2 * k + 1] = (100 * sin(ph)).toInt().toByte()
            }
            rx.feed(buf, buf.size)
            return got.toFloatArray()
        }
        val plain = run(null)
        assertTrue(plain.isNotEmpty())
        assertArrayEquals(plain, run(0f), 0f)
        // With the boost, the sound is louder (12 dB, as long as it stays under the ceiling) and never above it.
        val loud = run(12f)
        assertTrue(loud.all { abs(it) <= Loudness.CEILING + 1e-4f })
        val p = plain.takeLast(5_000).maxOf { abs(it) }
        val l = loud.takeLast(5_000).maxOf { abs(it) }
        assertTrue("$p -> $l", p < 0.3f && l > p * 2.5f)
    }
}
