package com.allnetworktools

import com.allnetworktools.data.sdr.Gsmr
import com.allnetworktools.data.sdr.GsmrCell
import com.allnetworktools.data.sdr.GsmrReceiver
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.SplittableRandom
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/** Ec/N0 is the energy of a bit over the noise's density: 12 dB more than the signal over the noise of the radio's whole band. */
class GsmrSensitivityTest {
    private val hz = 923.8e6
    private val rate = GsmrReceiver.SAMPLE_RATE.toDouble()

    private fun receiver() = GsmrReceiver(GsmrReceiver.CENTER_HZ, {}, background = false)

    /** What the radio gives of [wave] (16 samples a symbol), [ec] dB over the noise, its crystal [ppm] off. */
    private fun air(wave: Pair<FloatArray, FloatArray>, ec: Double, ppm: Double, seed: Long, n: Int = GsmrReceiver.CAPTURE, top: Double = 60.0): ByteArray {
        val (re, im) = wave
        val g = SplittableRandom(seed)
        // The noise is held to 20 steps of the converter, a strong signal to [top].
        val rel = sqrt(10.0.pow(ec / 10) / 8); val noise = minOf(20.0, top / rel); val a = noise * rel
        val own = rate * (1 + ppm * 1e-6); val w = 2 * PI * (hz - GsmrReceiver.CENTER_HZ * (1 + ppm * 1e-6)) / own
        val step = Gsmr.SYMBOL_RATE * 16 / own; val late = 2 + 5_000 * g.nextDouble()
        val b = ByteArray(2 * n)
        for (i in 0 until n) {
            val u = late + i * step; val k = u.toInt(); val x = u - k
            var r = 0.0; var q = 0.0
            if (k + 1 < re.size) { r = re[k] + (re[k + 1] - re[k]) * x; q = im[k] + (im[k + 1] - im[k]) * x }
            val c = a * cos(w * i); val s = a * sin(w * i)
            b[2 * i] = (r * c - q * s + noise * g.nextGaussian()).roundToInt().coerceIn(-128, 127).toByte()
            b[2 * i + 1] = (r * s + q * c + noise * g.nextGaussian()).roundToInt().coerceIn(-128, 127).toByte()
        }
        return b
    }

    private fun cell(bsic: Int, fn: Long, id: Int) = GsmrTest().carrier(bsic, fn, 132, id, 2_640_000)

    /** Right or absent, never wrong. */
    private fun check(got: List<GsmrCell>, bsic: Int, id: Int): GsmrCell? {
        val c = got.singleOrNull()
        assertTrue(got.toString(), got.size <= 1 && (c == null || c.bsic == bsic && c.arfcn == 968 && (c.cellId == null || c.cellId == id)))
        return c
    }

    /**
     * A cell seen in one capture of 0.6 s, its tones and then its synchronisation bursts added up: half the captures at
     * -11 dB, where each burst had to be read alone and half the captures took 10 dB. Here 2 dB over that half, none of
     * them was seen before; on tune and with the crystal 20 ppm off.
     */
    @Test fun cellsFarUnderTheNoise() {
        var seen = 0
        for (k in 0 until 9) {
            val ppm = (k % 3 - 1) * 20.0
            val c = check(receiver().process(air(cell(7 * k + 3, 51L * 1000 * k + 13 * k, 4321), -9.0, ppm, 100L + k)), 7 * k + 3, 4321)
            if (c != null) { seen++; assertEquals(hz - 923.0 * ppm, c.hz, 300.0) }
        }
        assertTrue("$seen of 9", seen >= 8)
    }

    /**
     * The identity, from a whole block in the capture: half the blocks at -0.5 dB, read through the channel that the
     * synchronisation bursts share; half took 11.5 dB when each burst had only its own training sequence.
     */
    @Test fun identityInOneCapture() {
        var named = 0
        for (k in 0 until 6) {
            val c = check(receiver().process(air(cell(21, 102L * (700 + 31 * k) + 90, 5000 + k), 2.0, 20.0 * (k % 3 - 1), 200L + k)), 21, 5000 + k)
            if (c?.cellId != null) { named++; assertEquals(Gsmr.Lai(208, 14, 2, 0x1234), c.lai) }
        }
        assertTrue("$named of 6", named >= 5)
    }

    /**
     * The network says the same every 1.9 s: a cell at -5 dB, whose blocks are never read alone, gives its identity once
     * five captures or so are added up, and what was added up serves only once.
     */
    @Test fun identityAddedUpOverTheCaptures() {
        val rx = receiver(); var read = 0; var first = 0
        // Every capture opens 12 frames before the type 3 block of the same place in the table.
        val one = 51L * 8 * 500 + 51 * 2 - 10
        for (k in 1..9) {
            val c = check(rx.process(air(cell(40, one + 51L * 8 * k, 777), -5.0, 20.0, 300L + k)), 40, 777)
            assertNotNull("capture $k", c)
            if (c!!.cellId != null) { read++; if (first == 0) first = k }
        }
        assertTrue("first at $first, $read times", first in 2..6 && read in 1..4)
    }

    /** The signal analyser's captures are as short as 0.15 s: three or four bursts of a strong cell are enough. */
    @Test fun shortCaptures() {
        for (k in 0 until 10) {
            val c = check(receiver().process(air(cell(30 + k, 51L * 300 + 5 * k, 1), 20.0, 0.0, 400L + k, (0.15 * rate).toInt())), 30 + k, 1)
            assertNotNull("from frame ${5 * k}", c)
        }
    }

    /** A cell that clips shows again on other channels, 923.8 on 924.6 MHz for one, where its bursts read too: it is given once. */
    @Test fun aCellThatClipsIsThereOnce() {
        for (k in 0 until 4) assertNotNull(check(receiver().process(air(cell(46, 51L * 500 + 9 * k, 1), 30.0, 0.0, 600L + k, top = 90.0 * (k + 1))), 46, 1))
    }

    /** Two cells of one site, on the same clock and with the same BSIC: none is taken for the other's ghost. */
    @Test fun twoCellsOfOneSite() {
        val a = cell(46, 51L * 500, 1); val b = cell(46, 51L * 500, 2)
        for (i in a.first.indices) {
            // The second one 600 kHz lower, 6 dB weaker.
            val w = -2 * PI * 600e3 * i / rate; val c = 0.5 * cos(w); val s = 0.5 * sin(w)
            a.first[i] += (b.first[i] * c - b.second[i] * s).toFloat(); a.second[i] += (b.first[i] * s + b.second[i] * c).toFloat()
        }
        assertEquals(listOf(968, 965), receiver().process(air(a, 20.0, 20.0, 700)).map { it.arfcn })
    }

    /** What the screen shows as a level keeps its scale: some 0.8 dB over Ec/N0 on a strong cell. */
    @Test fun levels() {
        for (ec in listOf(15.0, 30.0)) assertEquals(ec + 0.8, check(receiver().process(air(cell(9, 51L * 60 + 20, 1), ec, 0.0, 5)), 9, 1)!!.levelDb, 1.0)
    }

    /** Nothing in noise, nor in a strong carrier without a beacon: 36 captures, 22 s. */
    @Test fun nothingWithoutABeacon() {
        val rx = receiver(); val g = SplittableRandom(9); val b = ByteArray(2 * GsmrReceiver.CAPTURE)
        repeat(28) { for (i in b.indices) b[i] = (20 * g.nextGaussian()).roundToInt().coerceIn(-128, 127).toByte(); assertEquals(emptyList<GsmrCell>(), rx.process(b)) }
        val re = FloatArray(2_640_000); val im = FloatArray(re.size)
        for (k in 0 until 8 * 131) {
            val (r, q) = Gsmr.gmskBurst(Gsmr.normalBurst(IntArray(114) { g.nextInt(2) }, 5), 16)
            for (i in r.indices) { re[k * 2500 + i] += r[i]; im[k * 2500 + i] += q[i] }
        }
        for (k in 0 until 8) assertEquals(emptyList<GsmrCell>(), rx.process(air(re to im, 5.0 * k, 20.0 * (k % 3 - 1), 500L + k)))
    }
}
