package com.allnetworktools

import com.allnetworktools.data.sdr.Dmr
import com.allnetworktools.data.sdr.ListenMode
import com.allnetworktools.data.sdr.ListenReceiver
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

/** Issue #26 follow-up: how much of a repeater call Listen decodes as the signal sinks into the noise. */
class DmrSensitivityTest {
    private val rate = 2_000_000.0
    private fun symbolsOf(bits: IntArray) = IntArray(bits.size / 2) { Dmr.dibitToSymbol((bits[2 * it] shl 1) or bits[2 * it + 1]) }
    private fun bitsOf(v: Long, n: Int) = IntArray(n) { ((v shr (n - 1 - it)) and 1).toInt() }

    /** Fraction of the call's voice frames decoded clean, with a carrier of amplitude [amp] over complex noise of rms 1 per sample. */
    internal fun cleanShare(amp: Double, seed: Int, seconds: Double = 6.0, cut: Double? = null, errHz: Double = 150.0, afc: Boolean = true, rrcShape: Boolean = true): Double {
        val rnd = Random(seed)
        val bursts = (seconds / 0.030).toInt()
        val syms = ArrayList<Int>()
        val idle = symbolsOf(Dmr.dataBurst(1, 9, Dmr.bptcEncode(IntArray(96)), 1))
        var voiceBursts = 0
        for (b in 0 until bursts) {
            repeat(12) { syms += Dmr.dibitToSymbol(rnd.nextInt(4)) }
            if (b % 2 == 1) { syms.addAll(idle.toList()); continue }
            val f = List(3) { AmbeFrames.frame(AmbeFrames.params(20 + rnd.nextInt(80), rnd.nextInt(8), 10 + rnd.nextInt(30), rnd)) }
            val vs = f[0] + f[1] + f[2]
            val centre = if (voiceBursts % 6 == 0) bitsOf(Dmr.SYNC[0], 48) else IntArray(48) { rnd.nextInt(2) }
            voiceBursts++
            syms.addAll(symbolsOf(vs.copyOfRange(0, 108) + centre + vs.copyOfRange(108, 216)).toList())
        }
        val sps = rate / 4800
        val total = (syms.size * sps).toInt()
        // As a DMR transmitter shapes it: root raised cosine (roll-off 0.2) at 10 samples a symbol, then brought to
        // 2 MS/s by linear interpolation.
        val up = 10
        val rrc = DoubleArray(8 * up + 1) { i ->
            val t = (i - 4.0 * up) / up
            val a = 0.2
            when {
                t == 0.0 -> 1 - a + 4 * a / PI
                kotlin.math.abs(kotlin.math.abs(t) - 1 / (4 * a)) < 1e-9 -> a / kotlin.math.sqrt(2.0) * ((1 + 2 / PI) * sin(PI / (4 * a)) + (1 - 2 / PI) * cos(PI / (4 * a)))
                else -> (sin(PI * t * (1 - a)) + 4 * a * t * cos(PI * t * (1 + a))) / (PI * t * (1 - (4 * a * t) * (4 * a * t)))
            }
        }
        val norm = rrc.sum() / up
        val shaped = DoubleArray(syms.size * up)
        for (k in syms.indices) for (j in rrc.indices) { val at = k * up + j - 4 * up; if (at in shaped.indices) shaped[at] += syms[k] * rrc[j] / norm }
        fun freqAt(n: Int): Double {
            val x = n / sps * up
            val i = x.toInt().coerceAtMost(shaped.size - 2)
            val fr = x - i
            return 648.0 * (shaped[i] * (1 - fr) + shaped[i + 1] * fr)
        }
        val off = 120_000.0
        var phase = 0.0
        var smooth = 0.0
        val rx = ListenReceiver { _, _ -> }
        rx.mode = ListenMode.Dv
        rx.offsetHz = off
        cut?.let { rx.dvCutHz = it }
        rx.dvAfcOn = afc
        val buf = ByteArray(131072)
        var i = 0
        val g = java.util.Random(seed.toLong())
        while (i < total) {
            val c = minOf(buf.size / 2, total - i)
            for (k in 0 until c) {
                val n = i + k
                phase += 2 * PI * (off + errHz + if (rrcShape) freqAt(n) else { smooth += (syms[minOf(syms.size - 1, (n / sps).toInt())] * 648.0 - smooth) * 0.08; smooth }) / rate
                // Noise of rms 1 per component, scaled up so the 8-bit samples keep it.
                buf[2 * k] = (12 * (amp * cos(phase) + g.nextGaussian())).toInt().coerceIn(-127, 127).toByte()
                buf[2 * k + 1] = (12 * (amp * sin(phase) + g.nextGaussian())).toInt().coerceIn(-127, 127).toByte()
            }
            rx.feed(buf, 2 * c)
            i += c
        }
        return rx.dvCleanFrames.toDouble() / (3 * voiceBursts)
    }

    /**
     * Before (1.18.1), half the frames came out clean around 13.5 dB of C/N in 12.5 kHz; now around 8 dB: the narrow
     * channel filter with AFC, and the symbols averaged over nearly their whole length.
     */
    @Test fun weakSignals() {
        val at9 = (1..2).map { cleanShare(0.32, it) }.average()
        println("SENS 9 dB: %.0f %%".format(100 * at9))
        assertTrue("9 dB C/N: ${100 * at9} % clean", at9 > 0.6)
        val at13 = cleanShare(0.5, 3)
        assertTrue("13 dB C/N: ${100 * at13} % clean", at13 > 0.85)
    }

    /** A radio 4 kHz off the tuned frequency (a usual crystal error at 446 MHz): the AFC brings it in. */
    @Test fun offTuneRadio() {
        for (err in listOf(4_000.0, -4_500.0)) {
            val share = cleanShare(0.5, 4, errHz = err)
            println("SENS off by $err Hz: %.0f %%".format(100 * share))
            assertTrue("off by $err Hz: ${100 * share} % clean", share > 0.8)
        }
    }
}
