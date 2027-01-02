package com.allnetworktools

import com.allnetworktools.data.sdr.PhaseTrack
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

class PhaseTrackTest {
    /** Symbols of two signs (or four phases) on a carrier [hz] turns a symbol off whose phase wanders, [snrDb] each: how far off the phase found is, rms, over [blocks], the first left out. */
    private fun error(four: Boolean, snrDb: Double, hz: Double, seed: Long, blocks: Int = 40): Double {
        val r = Random(seed)
        val t = if (four) PhaseTrack(128, 64, 12, true, 5f) else PhaseTrack(400, 64, 24, false, 4f)
        val n = t.block * blocks + t.ahead
        val s = sqrt(0.5 * 10.0.pow(-snrDb / 10))
        val truth = DoubleArray(n)
        var p = 1.0
        for (k in 0 until n) { p += 2 * PI * hz + 0.01 * r.nextGaussian(); truth[k] = p }
        val re = FloatArray(n); val im = FloatArray(n)
        for (k in 0 until n) {
            val a = truth[k] + (if (four) PI / 2 * r.nextInt(4) + PI / 4 else PI * r.nextInt(2))
            re[k] = (cos(a) + s * r.nextGaussian()).toFloat(); im[k] = (sin(a) + s * r.nextGaussian()).toFloat()
        }
        val turn = if (four) PI / 2 else PI
        var sum = 0.0; var slopes = 0.0
        var off = 0.0
        for (b in 0 until blocks) {
            val at = b * t.block
            slopes += t.follow(re.copyOfRange(at, at + t.block + t.ahead), im.copyOfRange(at, at + t.block + t.ahead), (1 / (s * s)).toFloat())
            // A phase for two signs, or four, is known but for a multiple of half a turn, or a quarter, which must then stay the same.
            if (b == 1) off = turn * Math.round((t.phase[0] - truth[at]) / turn)
            if (b > 0) for (k in 0 until t.block) { val e = Math.IEEEremainder(t.phase[k] - truth[at + k] - off, 2 * PI); sum += e * e }
        }
        assertEquals(2 * PI * hz, slopes / blocks, 8e-4)
        return sqrt(sum / (blocks - 1) / t.block)
    }

    /** Two signs at -1 dB and four phases at 5 dB, on a carrier two ten-thousandths of a turn a symbol off: the phase is never lost. */
    @Test fun holdsWeakCarriers() {
        for (seed in 1L..4L) for (hz in listOf(0.0, 2e-4, -2e-4)) {
            val two = error(false, -1.0, hz, seed); val four = error(true, 5.0, hz, seed)
            assertTrue("$two", two < 0.13)
            assertTrue("$four", four < 0.11)
        }
    }

    @Test fun startsAfresh() {
        val t = PhaseTrack(8, 4, 12, true, 5f)
        val one = FloatArray(12) { 1f }; val none = FloatArray(12)
        t.follow(one, one, 10f)
        // Four phases lie on the diagonals of the one found.
        assertEquals(0.0, Math.IEEEremainder(t.phase[7], PI / 2), 0.05)
        t.reset()
        t.follow(one, none, 10f)
        assertEquals(0.0, Math.IEEEremainder(t.phase[0] - PI / 4, PI / 2), 0.05)
        assertEquals(0.0, t.follow(none, none, 10f), 1e-9)
    }
}
