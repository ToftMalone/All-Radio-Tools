package com.allnetworktools

import com.allnetworktools.data.sdr.kaiserLowPass
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 4FSK (or 2FSK) symbols on the air as the Listen tool's digital voice path hears them: a carrier at 50 kS/s
 * frequency-modulated by the levels (±1/±3 × [unitHz]), root raised cosine shaped (roll-off 0.2), [errHz] off tune, of
 * amplitude [amp] over complex Gaussian noise of rms 1 per component; cut to ±[cutHz], then the FM discriminator (Hz).
 */
object FskAir {
    fun hz(sym: IntArray, symRate: Double, unitHz: Double, amp: Double, seed: Long, errHz: Double = 200.0, cutHz: Double = 4_500.0, lead: Int = 4000, rrc: Boolean = true): FloatArray {
        val rate = 50_000.0
        val sps = rate / symRate
        val up = 10
        val shaped = DoubleArray(sym.size * up + 8 * up)
        if (rrc) {
            val taps = DoubleArray(8 * up + 1) { i ->
                val t = (i - 4.0 * up) / up
                val a = 0.2
                when {
                    t == 0.0 -> 1 - a + 4 * a / PI
                    abs(abs(t) - 1 / (4 * a)) < 1e-9 -> a / sqrt(2.0) * ((1 + 2 / PI) * sin(PI / (4 * a)) + (1 - 2 / PI) * cos(PI / (4 * a)))
                    else -> (sin(PI * t * (1 - a)) + 4 * a * t * cos(PI * t * (1 + a))) / (PI * t * (1 - (4 * a * t) * (4 * a * t)))
                }
            }
            val norm = taps.sum() / up
            for (k in sym.indices) for (j in taps.indices) { val at = k * up + j; shaped[at] += sym[k] * taps[j] / norm }
        } else for (k in sym.indices) for (j in 0 until up) shaped[k * up + j + 4 * up] = sym[k].toDouble()
        val n = lead + (sym.size * sps).toInt() + lead
        val g = java.util.Random(seed)
        val h = kaiserLowPass(63, cutHz / rate)
        val br = FloatArray(2 * h.size); val bi = FloatArray(2 * h.size)
        var pos = 0
        var ph = 0.0
        var pr = 0f; var pi = 0f
        val out = FloatArray(n)
        for (i in 0 until n) {
            val x = (i - lead) / sps * up + 4 * up
            val f = if (i < lead || x >= shaped.size - 1) 0.0 else { val k = x.toInt(); val fr = x - k; shaped[k] * (1 - fr) + shaped[k + 1] * fr }
            ph += 2 * PI * (errHz + unitHz * f) / rate
            val on = i >= lead && i < n - lead
            val a = if (on) amp else 0.0
            val zr = (a * cos(ph) + g.nextGaussian()).toFloat()
            val zi = (a * sin(ph) + g.nextGaussian()).toFloat()
            br[pos] = zr; br[pos + h.size] = zr; bi[pos] = zi; bi[pos + h.size] = zi
            if (++pos == h.size) pos = 0
            var cr = 0f; var ci = 0f
            for (k in h.indices) { cr += h[k] * br[pos + k]; ci += h[k] * bi[pos + k] }
            val dr = cr * pr + ci * pi
            val di = ci * pr - cr * pi
            pr = cr; pi = ci
            out[i] = (atan2(di, dr) * rate / (2 * PI)).toFloat()
        }
        return out
    }
}
