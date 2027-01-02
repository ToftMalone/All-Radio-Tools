package com.allnetworktools

import com.allnetworktools.data.sdr.DrawingPace
import com.allnetworktools.data.sdr.RowSpectrum
import com.allnetworktools.data.sdr.SignalMod
import com.allnetworktools.data.sdr.SignalProof
import com.allnetworktools.data.sdr.SignalScope
import com.allnetworktools.data.sdr.SpectrumAnalyzer
import com.allnetworktools.data.sdr.SweepLook
import com.allnetworktools.data.sdr.SweepSpectrum
import java.util.Random
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The weakest signals that the spectrum analyser, Listen's spectrum, Looking Glass and the magnifier show, and that they show nothing on noise.
 * Levels are the carrier's against the noise in 1 Hz (dB-Hz).
 */
class ScopeSensitivityTest {
    // --- The analyser's rows ---

    private val rate = 2e6
    private val samples = 65_536

    /** [count] transfers of noise with a carrier [hz] off the middle, [cn0] dB-Hz, on from sample [from] to [to]. */
    private fun transfers(count: Int, rnd: Random, cn0: Double? = null, hz: Double = 0.0, from: Int = 0, to: Int = Int.MAX_VALUE): List<ByteArray> {
        val sigma = 9.0
        val a = if (cn0 == null) 0.0 else sqrt(10.0.pow(cn0 / 10) * 2 * sigma * sigma / rate)
        return List(count) { t ->
            ByteArray(2 * samples).also { b ->
                for (i in 0 until samples) {
                    val n = t * samples + i
                    val s = if (n in from until to) a else 0.0
                    val ph = 2 * PI * ((hz / rate * n) % 1.0)
                    b[2 * i] = (sigma * rnd.nextGaussian() + s * cos(ph)).roundToInt().coerceIn(-128, 127).toByte()
                    b[2 * i + 1] = (sigma * rnd.nextGaussian() + s * sin(ph)).roundToInt().coerceIn(-128, 127).toByte()
                }
            }
        }
    }

    private fun row(t: List<ByteArray>): FloatArray = RowSpectrum(1024).let { s -> t.forEach { s.accumulate(it, it.size, s.count(samples, 1.0)) }; s.frame()!! }

    /** As the rows were: four FFTs of 1 024 points a transfer. */
    private fun oldRow(t: List<ByteArray>): FloatArray = SpectrumAnalyzer(1024).let { s -> t.forEach { s.accumulate(it, it.size) }; s.frame()!! }

    private fun strongest(db: FloatArray) = db.indices.filter { abs(it - 512) > 3 }.maxBy { db[it] }

    /**
     * One row, 98 ms at 2 MS/s: half of the steady carriers are its strongest point at 28.5 dB-Hz, where it took 37.2.
     * Here 2.5 dB over that.
     */
    @Test fun aRowShowsAWeakCarrier() {
        var new = 0; var old = 0
        repeat(20) { k ->
            val rnd = Random(k + 1L)
            val hz = (100e3 + 700e3 * rnd.nextDouble()) * if (k % 2 == 0) 1 else -1
            val t = transfers(3, rnd, 31.0, hz)
            val at = 512 + hz / rate * 1024
            if (abs(strongest(row(t)) - at) <= 1) new++
            if (abs(strongest(oldRow(t)) - at) <= 1) old++
        }
        assertTrue("$new of 20, $old before", new >= 18 && old <= 5)
    }

    /** A call of 10 ms somewhere in the row, at 42 dB-Hz: averaged over the row it was 10 dB weaker. */
    @Test fun aRowShowsAShortBurst() {
        var new = 0; var old = 0
        repeat(20) { k ->
            val rnd = Random(k + 50L)
            val hz = (100e3 + 700e3 * rnd.nextDouble()) * if (k % 2 == 0) 1 else -1
            val from = rnd.nextInt(3 * samples - 20_000)
            val t = transfers(3, rnd, 42.0, hz, from, from + 20_000)
            val at = 512 + hz / rate * 1024
            if (abs(strongest(row(t)) - at) <= 1) new++
            if (abs(strongest(oldRow(t)) - at) <= 1) old++
        }
        assertTrue("$new of 20, $old before", new >= 18 && old <= 5)
    }

    /**
     * Noise alone stays flat: a burst shown by itself stands 6 dB over the middle point, and the noise makes one of them in some
     * thousand rows (1 in 2 500 measured): at most one here in 150.
     */
    @Test fun noiseDrawsNoBurst() {
        val rnd = Random(8)
        val s = RowSpectrum(1024)
        // The same noise cut in three rows: fewer FFTs in each, the same groups.
        val bursts = (1..50).sumOf {
            transfers(3, rnd).count { b -> s.accumulate(b, b.size, s.count(samples, 1.0)); val r = s.frame()!!; r.max() - r.sorted()[512] > 5f }
        }
        assertTrue("$bursts rows", bursts <= 1)
    }

    /** What is strong keeps its place and its level, zoomed in or not, at every number of FFTs. */
    @Test fun strongCarriersKeepTheirLevel() {
        for (points in intArrayOf(1024, 2048, 8192, 16_384)) for (bin in intArrayOf(-300, 77, 411)) {
            val b = ByteArray(2 * samples) { i -> val ph = 2 * PI * (bin / 1024.0 * (i / 2) % 1.0); (64 * if (i % 2 == 0) cos(ph) else sin(ph)).roundToInt().toByte() }
            val s = RowSpectrum(points)
            s.accumulate(b, b.size, s.count(samples, 0.125))
            val db = s.frame()!!
            val at = points / 2 + bin * points / 1024
            assertEquals(at, db.indices.maxBy { db[it] })
            assertEquals(-6.0, db[at].toDouble(), 0.3)
            assertEquals(points, db.size)
        }
    }

    // --- Looking Glass ---

    private fun look(cn0: Double?, sweeps: Int, seed: Long, hz: Long = 2_444_300_000L, wide: Map<Long, Double> = emptyMap()): SweepLook {
        val sigma = 6.0
        val a = if (cn0 == null) 0.0 else sqrt(10.0.pow(cn0 / 10) * 2 * sigma * sigma / 20e6)
        val data = SweepSpectrum.blocks(2400, 2500, (if (cn0 == null) emptyMap() else mapOf(hz to a)) + wide, sweeps, noise = sigma, seed = seed)
        val s = SweepSpectrum(2400, 2500)
        s.feed(data, data.size) { }
        return s.look()!!
    }

    /** One sweep of 13 ms: half of the carriers are listed at 56.1 dB-Hz instead of 62.6; here at 58. */
    @Test fun aSweepListsAWeakCarrier() {
        val n = (1L..20L).count { s -> look(58.0, 1, s, 2_401_300_000L + s * 4_700_000).peaks.any { abs(it.hz - (2_401_300_000L + s * 4_700_000)) < 40_000 } }
        assertTrue("$n of 20", n >= 18)
    }

    /** The sweeps between two looks count together: 8 of them, 50 dB-Hz. */
    @Test fun sweepsAddUp() {
        val n = (1L..10L).count { s -> look(50.0, 8, s).peaks.any { abs(it.hz - 2_444_300_000L) < 40_000 } }
        assertTrue("$n of 10", n >= 9)
    }

    /** Noise alone, in one sweep or in several: nothing listed in 130 looks. */
    @Test fun noiseListsNothing() {
        for (s in 1L..100L) assertEquals(emptyList<Any>(), look(null, 1, s).peaks)
        for (s in 1L..30L) assertEquals(emptyList<Any>(), look(null, 5, s).peaks)
    }

    /** A strong carrier's image, on the other side of where the radio sat, is not listed as a signal; a real neighbour as weak is. */
    @Test fun imagesAreNotSignals() {
        // The block at 2440 MHz is received from 2447.5: 2441.0 comes back at 2454.0.
        val peaks = look(90.0, 2, 3, 2_441_000_000L, mapOf(2_454_000_000L to 1.5, 2_466_000_000L to 1.5)).peaks.map { it.hz / 1e6 }
        assertEquals(2441.0, peaks.first(), 0.04)
        assertTrue("$peaks", peaks.none { abs(it - 2454) < 0.3 } && peaks.any { abs(it - 2466) < 0.04 })
    }

    /** Weaker is not false: a station 40 dB under another is listed, wherever it is in the same 20 MHz but at an echo's place. */
    @Test fun aWeakStationBesideAStrongOneIsListed() {
        val weak = listOf(2_436_000_000L, 2_445_700_000L, 2_449_200_000L)
        val peaks = look(90.0, 16, 5, 2_441_000_000L, weak.associateWith { 0.7 }).peaks
        for (hz in weak) assertTrue("$hz in $peaks", peaks.any { abs(it.hz - hz) < 40_000 })
    }

    /** A phone that cannot follow takes fewer FFTs, and gets them back once it has had time to spare; it does not hesitate between two. */
    @Test fun aSlowPhoneDrawsLess() {
        val p = DrawingPace(4)
        fun second(full: Double, rest: Double = 0.0) = repeat(40) { p.spent((full / (1 shl p.cut) * 25e6).toLong(), 50_000, 2_000_000, (rest * 25e6).toLong()) }
        second(0.5)
        assertEquals(0, p.cut)
        repeat(3) { second(2.0) }
        assertEquals(2, p.cut)
        repeat(30) { second(2.0) }
        assertEquals(2, p.cut)
        repeat(12) { second(0.3) }
        assertEquals(0, p.cut)
        // Three FFTs halved leave one: a third of the work, and the three must not come back only to go again.
        val q = DrawingPace(1)
        var changes = 0
        repeat(60) { val was = q.cut; repeat(40) { q.spent(((if (q.cut == 0) 0.66 else 0.22) * 25e6).toLong(), 50_000, 2_000_000) }; if (q.cut != was) changes++ }
        assertEquals(1, changes)
        // The sound alone fills the thread: the drawing goes as low as it can.
        repeat(6) { second(0.1, rest = 0.8) }
        assertEquals(4, p.cut)
    }

    // --- The magnifier ---

    /** What the magnifier makes of the samples with nothing seen on the spectrum, at the marker 230 kHz off the middle. */
    private fun magnify(w: SignalLab.Wave, width: Double, snr: Double, seconds: Double, seed: Long, centreHz: Double) =
        SignalLab.air(w, rate, seconds, 230e3, snr, width, centreHz, seed).let { cap ->
            val t = SignalScope.examine(cap, centreHz + 230e3, null)
            t to if (t.present) SignalProof.prove(cap, t) else null
        }

    /** LoRaWAN is read far under the noise: at 3 dB in its 125 kHz the magnifier sees it now, and a receiver reads it; it took 6 dB (none of 6 at 5 dB). */
    @Test fun aWeakSignalIsMagnified() {
        val (re, im) = LoraTx.waveform(LoraTx.symbols(ByteArray(30) { (it * 37).toByte() }, 9, 1), 9, 125e3, rate, syncWord = 0x34)
        val w = SignalLab.Wave { t -> val k = ((t - 0.02) * rate).roundToInt(); if (k in re.indices) re[k] to im[k] else 0.0 to 0.0 }
        for (seed in 1L..4L) {
            val (t, proof) = magnify(w, 125e3, 3.0, 0.4, seed, 868.1e6 - 230e3)
            assertTrue("seed $seed: ${t.snrDb} dB", t.present)
            assertEquals("seed $seed", SignalMod.Chirp, t.mod)
            assertEquals("lorawan", proof?.key)
        }
    }

    /** So little over the noise must be a hump: neither noise alone nor the slope beside a strong station is a signal. */
    @Test fun aSlopeIsNotMagnified() {
        for (seed in 1L..12L) assertTrue("noise $seed", !magnify({ 0.0 to 0.0 }, 10e3, 0.0, 0.4, seed, 430e6).first.present)
        // Noise 300 kHz wide from 80 kHz above the marker on, its skirt reaching the marker.
        val station = SignalLab.hiss(300e3, 0.35, 3)
        for (away in listOf(230e3, 260e3, 300e3)) {
            val w = SignalLab.Wave { t -> val (r, q) = station.at(t); val a = 2 * PI * ((away * t) % 1.0); (r * cos(a) - q * sin(a)) to (r * sin(a) + q * cos(a)) }
            assertTrue("$away", !magnify(w, 300e3, 25.0, 0.3, 9, 430e6).first.present)
        }
    }
}
