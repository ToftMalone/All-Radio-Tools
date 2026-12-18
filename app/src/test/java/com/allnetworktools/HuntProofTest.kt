package com.allnetworktools

import com.allnetworktools.data.sdr.Dmr
import com.allnetworktools.data.sdr.HuntChannel
import com.allnetworktools.data.sdr.HuntKind
import com.allnetworktools.data.sdr.HuntProof
import com.allnetworktools.data.sdr.Tetra
import com.allnetworktools.data.sdr.TetraDemod
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.random.Random

class HuntProofTest {
    private val rate = 2_400_000

    /** 8-bit I/Q at [rate]: a DMR base station (idle bursts) at [off], and a carrier [spurDb] stronger [spurOff] beside it. */
    private fun dmrBytes(off: Double, spurOff: Double?, seconds: Double, seed: Int): ByteArray {
        val rnd = Random(seed)
        val idle = Dmr.dataBurst(1, 9, Dmr.bptcEncode(IntArray(96)), 1).let { b -> IntArray(b.size / 2) { Dmr.dibitToSymbol((b[2 * it] shl 1) or b[2 * it + 1]) } }
        val syms = ArrayList<Int>()
        repeat((seconds / 0.030).toInt() + 1) { repeat(12) { syms += Dmr.dibitToSymbol(rnd.nextInt(4)) }; idle.forEach { syms += it } }
        val total = (seconds * rate).toInt()
        val out = ByteArray(2 * total)
        val sps = rate / 4800.0
        var ph = 0.0; var sm = 0.0; var sp = 0.0
        for (n in 0 until total) {
            sm += (syms[(n / sps).toInt()] * 648.0 - sm) * 0.02
            ph += 2 * PI * (off + sm) / rate
            var i = 6 * cos(ph); var q = 6 * sin(ph)
            if (spurOff != null) { sp += 2 * PI * (off + spurOff) / rate; i += 60 * cos(sp); q += 60 * sin(sp) }
            out[2 * n] = (i + rnd.nextDouble(-2.0, 2.0)).roundToInt().coerceIn(-127, 127).toByte()
            out[2 * n + 1] = (q + rnd.nextDouble(-2.0, 2.0)).roundToInt().coerceIn(-127, 127).toByte()
        }
        return out
    }

    private fun channel(bytes: ByteArray, off: Double): HuntChannel {
        val ch = HuntChannel(rate, off, HuntProof.SAMPLES)
        ch.feed(bytes, bytes.size)
        return ch
    }

    @Test fun dmrIsProvenOffItsCellCentreAndBesideAStrongCarrier() {
        // The hunt knows the carrier to its 25 kHz cell: 9 kHz off here; a carrier 20 dB stronger 31 kHz away.
        val b = dmrBytes(309_000.0, 31_000.0, 0.16, 1)
        val ch = channel(b, 300_000.0)
        assertEquals(HuntKind.Dmr, HuntProof.prove(ch.re, ch.im, ch.size))
    }

    @Test fun tetraIsProven() {
        val sc = Tetra.cellScrambling(208, 1, 5)
        val bits = (0 until 12).flatMap { Tetra.normalSlot(sc, null, null, java.util.Random(it.toLong())).toList() }.toIntArray()
        val (re, im) = Tetra.modulate(bits, TetraDemod.SPS, 6_000.0)
        val r = Random(3)
        for (i in re.indices) { re[i] += 0.1f * r.nextFloat(); im[i] += 0.1f * r.nextFloat() }
        assertEquals(HuntKind.Tetra, HuntProof.prove(re, im, minOf(re.size, HuntProof.SAMPLES)))
    }

    @Test fun noiseAndACarrierAreNothing() {
        val r = Random(5)
        val n = HuntProof.SAMPLES
        assertNull(HuntProof.prove(FloatArray(n) { r.nextFloat() - 0.5f }, FloatArray(n) { r.nextFloat() - 0.5f }, n))
        assertNull(HuntProof.prove(FloatArray(n) { cos(0.3 * it).toFloat() + 0.05f * r.nextFloat() }, FloatArray(n) { sin(0.3 * it).toFloat() }, n))
    }

    /** A DMR base station at 5 kHz off the cell centre, [snrDb] over Gaussian noise in its 12.5 kHz. */
    private fun weakDmr(snrDb: Double, seed: Int): HuntChannel {
        val rnd = Random(seed)
        val g = java.util.Random(seed.toLong())
        val noise = 8.0
        val amp = kotlin.math.sqrt(2 * noise * noise * 12_500 / rate * Math.pow(10.0, snrDb / 10))
        val idle = Dmr.dataBurst(1, 9, Dmr.bptcEncode(IntArray(96)), 1).let { b -> IntArray(b.size / 2) { Dmr.dibitToSymbol((b[2 * it] shl 1) or b[2 * it + 1]) } }
        val syms = ArrayList<Int>()
        repeat(7) { repeat(12) { syms += Dmr.dibitToSymbol(rnd.nextInt(4)) }; idle.forEach { syms += it } }
        val total = (0.16 * rate).toInt()
        val out = ByteArray(2 * total)
        val sps = rate / 4800.0
        var ph = 0.0; var sm = 0.0
        for (n in 0 until total) {
            sm += (syms[(n / sps).toInt()] * 648.0 - sm) * 0.02
            ph += 2 * PI * (305_000.0 + sm) / rate
            out[2 * n] = (amp * cos(ph) + noise * g.nextGaussian()).roundToInt().coerceIn(-127, 127).toByte()
            out[2 * n + 1] = (amp * sin(ph) + noise * g.nextGaussian()).roundToInt().coerceIn(-127, 127).toByte()
        }
        return channel(out, 300_000.0)
    }

    @Test fun weakDmrIsProvenBySymbolAveragedSyncs() {
        // 4 dB in the channel: the discriminator's own output (as before) proved none of 10, measured; averaged over
        // each symbol, 9 of 10 (half proven at about 7 dB before, 3 dB now).
        val proven = (0 until 6).count { s -> weakDmr(4.0, s).let { HuntProof.prove(it.re, it.im, it.size) } == HuntKind.Dmr }
        assertTrue("proven $proven of 6", proven >= 5)
    }

    @Test fun noiseIsNeverDmr() {
        val n = HuntProof.SAMPLES
        for (s in 0 until 120) {
            val r = java.util.Random(1000L + s)
            val re = FloatArray(n) { r.nextGaussian().toFloat() }
            val im = FloatArray(n) { r.nextGaussian().toFloat() }
            assertTrue("noise $s", !HuntProof.dmr(re, im, n))
        }
        // Nor a noisy TETRA carrier.
        for (s in 0 until 8) {
            val sc = Tetra.cellScrambling(208, 1, 5)
            val bits = (0 until 12).flatMap { Tetra.normalSlot(sc, null, null, java.util.Random(it.toLong() + 100 * s)).toList() }.toIntArray()
            val (re, im) = Tetra.modulate(bits, TetraDemod.SPS, 6_000.0)
            val g = java.util.Random(s.toLong())
            for (i in re.indices) { re[i] += (0.5 * g.nextGaussian()).toFloat(); im[i] += (0.5 * g.nextGaussian()).toFloat() }
            assertTrue("tetra $s", !HuntProof.dmr(re, im, minOf(re.size, n)))
        }
    }
}
