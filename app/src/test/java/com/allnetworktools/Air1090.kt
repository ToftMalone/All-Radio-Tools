package com.allnetworktools

import com.allnetworktools.data.sdr.ModeS
import java.util.Random
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 1090 MHz as a radio hands it over: pulses that start anywhere between two samples, each averaged over the samples it
 * covers, from transmitters with their own level, carrier offset and phase, over white noise, as signed 8-bit I/Q.
 * Levels are the energy of a 0.5 µs pulse over N0, in dB.
 */
class Air1090(private val rate: Double, private val seconds: Double, seed: Long) {
    val rnd = Random(seed)
    private val re = DoubleArray((rate * seconds).toInt())
    private val im = DoubleArray(re.size)

    /**
     * Pulses [width] µs long at [pulses] µs after [at] (µs), [offsetHz] off tune; [steady] when the phase holds from one to the next, but for
     * [drift] radians of chance.
     */
    fun add(at: Double, pulses: DoubleArray, db: Double, width: Double = 0.5, offsetHz: Double = 0.0, steady: Boolean = true, drift: Double = 0.0) {
        val amp = sqrt(10.0.pow(db / 10) * 2 * NOISE * NOISE / (rate * 0.5e-6))
        var phase = rnd.nextDouble() * 2 * PI
        for (p in pulses) {
            if (!steady) phase = rnd.nextDouble() * 2 * PI
            if (drift > 0) phase += rnd.nextGaussian() * drift
            val a = (at + p) * 1e-6 * rate
            val b = a + width * 1e-6 * rate
            for (k in floor(a).toInt()..floor(b).toInt()) {
                if (k !in re.indices) continue
                val share = minOf(b, k + 1.0) - maxOf(a, k.toDouble())
                val w = phase + 2 * PI * offsetHz * k / rate
                re[k] += amp * share * cos(w)
                im[k] += amp * share * sin(w)
            }
        }
    }

    /** A Mode S message of [bits] bits. */
    fun add(at: Double, msg: ByteArray, db: Double, offsetHz: Double = 0.0, steady: Boolean = true, bits: Int = 112) = add(at, modeS(msg, bits), db, offsetHz = offsetHz, steady = steady)

    /** The samples, in buffers of 131072 bytes as the tool gets them. */
    fun feed(to: (ByteArray, Int) -> Unit) {
        val buf = ByteArray(131_072)
        var n = 0
        for (k in re.indices) {
            buf[n++] = Math.round(re[k] + rnd.nextGaussian() * NOISE + 1.3).toInt().coerceIn(-128, 127).toByte()
            buf[n++] = Math.round(im[k] + rnd.nextGaussian() * NOISE - 0.7).toInt().coerceIn(-128, 127).toByte()
            if (n == buf.size) { to(buf, n); n = 0 }
        }
        to(buf, n)
    }

    companion object {
        private const val NOISE = 5.0

        /** When the pulses of [msg] start: the preamble, then one in the first or in the second half of each bit. */
        fun modeS(msg: ByteArray, bits: Int): DoubleArray = doubleArrayOf(0.0, 1.0, 3.5, 4.5) +
            DoubleArray(bits) { 8.0 + it + if ((msg[it / 8].toInt() shr (7 - it % 8)) and 1 == 1) 0.0 else 0.5 }

        /** A message whose first byte is [first], random but for its address: in the clear (DF11, 17), or only in the parity. */
        fun message(first: Int, icao: Int, rnd: Random): ByteArray {
            val m = ByteArray(14).also(rnd::nextBytes)
            m[0] = first.toByte()
            val df = first shr 3
            val open = df == 11 || df == 17 || df == 18
            if (open) { m[1] = (icao shr 16).toByte(); m[2] = (icao shr 8).toByte(); m[3] = icao.toByte() }
            val body = if (df >= 16) 11 else 4
            val p = ModeS.crc(m, body) xor if (open) 0 else icao
            m[body] = (p shr 16).toByte(); m[body + 1] = (p shr 8).toByte(); m[body + 2] = p.toByte()
            return m
        }
    }
}
