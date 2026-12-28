package com.allnetworktools

import com.allnetworktools.data.sdr.IqCapture
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/** Signals made up for the analyser's magnifier: complex envelopes as functions of time, put on the air with noise. */
object SignalLab {
    /** A signal's complex envelope at time t, its power near 1 while it is sent. */
    fun interface Wave { fun at(t: Double): Pair<Double, Double> }

    /** [wave] at [offsetHz] from the radio's frequency, [snrDb] over the noise in [widthHz], as signed bytes. */
    fun air(wave: Wave, rate: Double, seconds: Double, offsetHz: Double, snrDb: Double, widthHz: Double, centreHz: Double, seed: Long = 5): IqCapture {
        val n = (rate * seconds).toInt()
        val g = java.util.Random(seed)
        // The whole of it, noise over all the band included, held within the converter's scale.
        val rel = 10.0.pow(-snrDb / 20) * sqrt(rate / widthHz / 2)
        val amp = minOf(60.0, 32.0 / rel)
        val sigma = amp * rel
        val b = ByteArray(2 * n)
        for (i in 0 until n) {
            val t = i / rate
            val (r, q) = wave.at(t)
            val a = 2 * PI * ((offsetHz * t) % 1.0)
            b[2 * i] = (amp * (r * cos(a) - q * sin(a)) + sigma * g.nextGaussian()).roundToInt().coerceIn(-127, 127).toByte()
            b[2 * i + 1] = (amp * (r * sin(a) + q * cos(a)) + sigma * g.nextGaussian()).roundToInt().coerceIn(-127, 127).toByte()
        }
        return IqCapture(b, b.size, rate, centreHz)
    }

    private fun rrc(x: Double, a: Double): Double = when {
        abs(x) < 1e-9 -> 1 - a + 4 * a / PI
        abs(abs(x) - 1 / (4 * a)) < 1e-9 -> a / sqrt(2.0) * ((1 + 2 / PI) * sin(PI / (4 * a)) + (1 - 2 / PI) * cos(PI / (4 * a)))
        else -> (sin(PI * x * (1 - a)) + 4 * a * x * cos(PI * x * (1 + a))) / (PI * x * (1 - (4 * a * x) * (4 * a * x)))
    }

    /** Frequency-shift keying: [levels] tones, the outer ones [dev] Hz away, softened over [smooth] of a symbol. */
    fun fsk(baud: Double, dev: Double, levels: Int, seconds: Double, smooth: Double = 0.5, seed: Long = 1): Wave {
        val g = java.util.Random(seed)
        val n = (baud * seconds).toInt() + 4
        val s = DoubleArray(n) { if (levels == 2) (if (g.nextBoolean()) 1.0 else -1.0) else (g.nextInt(4) * 2 - 3) / 3.0 }
        val os = 32
        val phase = DoubleArray(n * os + 1)
        for (i in 0 until n * os) {
            val u = i.toDouble() / os
            val k = u.toInt()
            val x = u - k
            // A raised-cosine passage from the symbol before.
            val w = if (x < smooth && k > 0) 0.5 - 0.5 * cos(PI * x / smooth) else 1.0
            phase[i + 1] = phase[i] + 2 * PI * dev * (s[k] * w + s[maxOf(0, k - 1)] * (1 - w)) / baud / os
        }
        return Wave { t ->
            val u = (t * baud * os).coerceIn(0.0, phase.size - 1.001); val k = u.toInt()
            val p = phase[k] + (phase[k + 1] - phase[k]) * (u - k)
            cos(p) to sin(p)
        }
    }

    /** π/4-DQPSK or QPSK with a root raised cosine of roll-off [a]. */
    fun psk(baud: Double, a: Double, seconds: Double, seed: Long = 2): Wave {
        val g = java.util.Random(seed)
        val n = (baud * seconds).toInt() + 20
        var p = 0.0
        val c = DoubleArray(n); val d = DoubleArray(n)
        for (i in 0 until n) { p += PI / 4 * (2 * g.nextInt(4) + 1); c[i] = cos(p); d[i] = sin(p) }
        return Wave { t ->
            val u = t * baud + 8
            val k = floor(u).toInt()
            var r = 0.0; var q = 0.0
            for (j in k - 6..k + 7) if (j in 0 until n) { val h = rrc(u - j, a); r += h * c[j]; q += h * d[j] }
            r to q
        }
    }

    /** Noise [width] Hz wide. */
    fun hiss(width: Double, seconds: Double, seed: Long): Wave {
        val g = java.util.Random(seed)
        val r0 = width * 1.6
        val n = (seconds * r0).toInt() + 40
        val a = DoubleArray(n) { g.nextGaussian() * 0.8 }; val b = DoubleArray(n) { g.nextGaussian() * 0.8 }
        return Wave { t ->
            val u = t * r0 + 16; val k = floor(u).toInt()
            var r = 0.0; var q = 0.0
            for (j in k - 11..k + 12) if (j in 0 until n) {
                val x = u - j
                val h = (if (abs(x) < 1e-9) 1.0 else sin(PI * x * 0.625) / (PI * x * 0.625)) * 0.625 * (0.5 + 0.5 * cos(PI * x / 12))
                r += h * a[j]; q += h * b[j]
            }
            r to q
        }
    }

    /** OFDM: [carriers] of random phases, the useful symbol [useful] s, a guard interval of [guard] s. Slow for many carriers: made once at [rate]. */
    fun ofdm(carriers: Int, useful: Double, guard: Double, rate: Double, seconds: Double, seed: Long = 3): Wave {
        val g = java.util.Random(seed)
        val n = (rate * seconds).toInt() + 2
        val re = FloatArray(n); val im = FloatArray(n)
        val k = sqrt(1.0 / carriers)
        val sym = useful + guard
        var s = 0
        while (s * sym * rate < n) {
            val from = Math.ceil(s * sym * rate).toInt(); val to = minOf(n, Math.ceil((s + 1) * sym * rate).toInt())
            for (c in 0 until carriers) {
                val f = (c - carriers / 2) / useful
                if (c == carriers / 2) continue
                val ph = PI / 2 * g.nextInt(4)
                var a = 2 * PI * ((f * (from / rate - s * sym - guard)) % 1.0) + ph
                val w = 2 * PI * f / rate
                var cr = cos(a); var ci = sin(a); val sr = cos(w); val si = sin(w)
                for (i in from until to) { re[i] += (k * cr).toFloat(); im[i] += (k * ci).toFloat(); val t = cr * sr - ci * si; ci = cr * si + ci * sr; cr = t }
                a += 0
            }
            s++
        }
        return Wave { t -> val i = (t * rate).toInt().coerceIn(0, n - 1); re[i].toDouble() to im[i].toDouble() }
    }

    /** Something like a voice: a few harmonics that come and go, between -1 and 1. */
    fun voice(t: Double): Double {
        val f = 140 + 25 * sin(2 * PI * 1.3 * t)
        val e = (0.5 + 0.5 * sin(2 * PI * 3.1 * t)) * (if (sin(2 * PI * 0.8 * t) > -0.6) 1.0 else 0.0)
        var s = 0.0
        for (h in 1..14) s += sin(2 * PI * h * 140 * t + h * 25 / 1.3 * -cos(2 * PI * 1.3 * t) + h) * (1.0 / h) * (1 + 0.8 * sin(2 * PI * (0.7 + 0.13 * h) * t))
        return (e * s * 0.45 + 0 * f).coerceIn(-1.0, 1.0)
    }

    /** Frequency modulation by [audio] (−1 to 1), [dev] Hz at most. */
    fun fm(dev: Double, seconds: Double, step: Double = 1.0 / 400_000, audio: (Double) -> Double): Wave {
        val n = (seconds / step).toInt() + 2
        val p = DoubleArray(n + 1)
        for (i in 0 until n) p[i + 1] = p[i] + 2 * PI * dev * audio(i * step) * step
        return Wave { t -> val u = (t / step).coerceIn(0.0, n - 1.0); val k = u.toInt(); val a = p[k] + (p[k + 1] - p[k]) * (u - k); cos(a) to sin(a) }
    }

    fun am(audio: (Double) -> Double) = Wave { t -> (0.8 * (1 + audio(t))) to 0.0 }

    /** [w] sent [on] s every [every] s. */
    fun bursts(w: Wave, on: Double, every: Double, start: Double = 0.0) = Wave { t -> val x = (t - start) % every; if (t >= start && x < on) w.at(t) else 0.0 to 0.0 }

    /** The spectrum view the analyser would show of [cap], [n] points. */
    fun view(cap: IqCapture, n: Int = 1024): FloatArray {
        val fft = com.allnetworktools.data.sdr.Fft(n)
        val acc = DoubleArray(n)
        val re = FloatArray(n); val im = FloatArray(n)
        var at = 0
        while (at + n <= cap.samples) {
            for (i in 0 until n) { val w = (0.5 - 0.5 * cos(2 * PI * i / n)).toFloat(); re[i] = cap.iq[2 * (at + i)] * w; im[i] = cap.iq[2 * (at + i) + 1] * w }
            fft.forward(re, im)
            for (i in 0 until n) { val j = (i + n / 2) % n; acc[i] += (re[j] * re[j] + im[j] * im[j]).toDouble() }
            at += maxOf(n, cap.samples / 400)
        }
        return FloatArray(n) { (10 * log10(acc[it] + 1e-6)).toFloat() }
    }
}
