package com.allnetworktools

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Continuous-phase signals as their senders make them, drawn finely (64 points a symbol) from the whole of their pulse: for the
 * tests of the receivers that follow the phase. [h] is the modulation index, [levels] 2 or 4; symbols are 0 until [levels]
 * from the lowest tone to the highest.
 */
class CpmAir private constructor(private val h: Double, private val levels: Int, private val half: Double, pulse: (Double) -> Double) {
    private val share = DoubleArray((2 * half * FINE).toInt() + 1).also { a ->
        for (i in 1 until a.size) a[i] = a[i - 1] + pulse((i - 0.5) / FINE - half)
        val all = a[a.size - 1]
        for (i in a.indices) a[i] /= all
    }

    /**
     * [symbols] of amplitude [amp] in [n] samples, [sps] a symbol, the first one's middle at sample [at]; the carrier turns by [turn]
     * rad a sample from phase [phase], and is there before and after the symbols too unless [keyed].
     */
    fun draw(symbols: ByteArray, sps: Double, at: Double, n: Int, turn: Double = 0.0, phase: Double = 0.0, amp: Double = 1.0, keyed: Boolean = false): Pair<FloatArray, FloatArray> {
        val fine = DoubleArray(((symbols.size + 2 * half + 2) * FINE).toInt() + 1)
        val whole = DoubleArray(fine.size + 1)
        for (k in symbols.indices) {
            val a = PI * h * (2 * symbols[k] - (levels - 1))
            val from = k * FINE
            for (j in share.indices) if (from + j < fine.size) fine[from + j] += a * share[j]
            if (from + share.size < whole.size) whole[from + share.size] += a
        }
        var sum = 0.0
        for (i in fine.indices) { sum += whole[i]; fine[i] += sum }
        val re = FloatArray(n); val im = FloatArray(n)
        for (i in 0 until n) {
            val t = (i - at) / sps
            if (keyed && (t < -0.5 || t > symbols.size - 0.5)) continue
            val u = ((t + half) * FINE).coerceIn(0.0, fine.size - 1.001)
            val j = u.toInt()
            val p = fine[j] + (fine[j + 1] - fine[j]) * (u - j) + turn * i + phase
            re[i] = (amp * cos(p)).toFloat(); im[i] = (amp * sin(p)).toFloat()
        }
        return re to im
    }

    companion object {
        private const val FINE = 64

        fun gaussian(h: Double, bt: Double? = null, levels: Int = 2): CpmAir {
            if (bt == null) return CpmAir(h, levels, 0.5) { 1.0 }
            val s = sqrt(ln(2.0)) / (2 * PI * bt)
            return CpmAir(h, levels, 3.0) { t -> below((t + 0.5) / s) - below((t - 0.5) / s) }
        }

        fun rrc(h: Double, a: Double, levels: Int = 4) = CpmAir(h, levels, 8.0) { t ->
            when {
                abs(t) < 1e-9 -> 1 - a + 4 * a / PI
                abs(abs(t) - 1 / (4 * a)) < 1e-9 -> a / sqrt(2.0) * ((1 + 2 / PI) * sin(PI / (4 * a)) + (1 - 2 / PI) * cos(PI / (4 * a)))
                else -> (sin(PI * t * (1 - a)) + 4 * a * t * cos(PI * t * (1 + a))) / (PI * t * (1 - (4 * a * t) * (4 * a * t)))
            }
        }

        /** Noise over all the sampled band, for [ebN0] dB at [sps] samples and [bits] bits a symbol of amplitude [amp]. */
        fun noise(re: FloatArray, im: FloatArray, ebN0: Double, sps: Double, bits: Int, rnd: java.util.Random, amp: Double = 1.0) {
            val sd = amp * sqrt(sps / (10.0.pow(ebN0 / 10) * bits) / 2)
            for (i in re.indices) { re[i] += (rnd.nextGaussian() * sd).toFloat(); im[i] += (rnd.nextGaussian() * sd).toFloat() }
        }

        private fun below(x: Double): Double {
            val z = abs(x) / sqrt(2.0); val t = 1 / (1 + 0.3275911 * z)
            val e = t * (0.254829592 + t * (-0.284496736 + t * (1.421413741 + t * (-1.453152027 + t * 1.061405429)))) * exp(-z * z)
            return if (x >= 0) 1 - e / 2 else e / 2
        }
    }
}
