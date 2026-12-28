package com.allnetworktools

import com.allnetworktools.data.sdr.Dmr
import com.allnetworktools.data.sdr.ListenMode
import com.allnetworktools.data.sdr.ListenReceiver
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.random.Random

/** Issue #26: a repeater on the air for a long call, with impairments; Listen must keep up the whole time. */
class DmrStressTest {
    private val rate = 2_000_000.0

    private fun symbolsOf(bits: IntArray) = IntArray(bits.size / 2) { Dmr.dibitToSymbol((bits[2 * it] shl 1) or bits[2 * it + 1]) }
    private fun bitsOf(v: Long, n: Int) = IntArray(n) { ((v shr (n - 1 - it)) and 1).toInt() }

    /** A repeater: slot 1 a voice call, slot 2 idle, back to back (CACH 12 symbols + burst 132 symbols each 30 ms). */
    internal fun repeater(seconds: Double, rnd: Random, errRate: Double): IntArray {
        val bursts = (seconds / 0.030).toInt()
        val out = IntArray(bursts * 144)
        val idle = symbolsOf(Dmr.dataBurst(1, 9, Dmr.bptcEncode(IntArray(96)), 1))
        var p = 0
        var sf = 0
        for (b in 0 until bursts) {
            repeat(12) { out[p++] = Dmr.dibitToSymbol(rnd.nextInt(4)) }
            val burst = if (b % 2 == 1) idle else {
                val f = List(3) { AmbeFrames.frame(AmbeFrames.params(20 + rnd.nextInt(80), rnd.nextInt(8), 10 + rnd.nextInt(30), rnd)) }
                val vs = f[0] + f[1] + f[2]
                val centre = if (sf % 6 == 0) bitsOf(Dmr.SYNC[0], 48) else IntArray(48) { rnd.nextInt(2) }
                sf++
                symbolsOf(vs.copyOfRange(0, 108) + centre + vs.copyOfRange(108, 216))
            }
            for (s in burst) out[p++] = if (rnd.nextDouble() < errRate) Dmr.dibitToSymbol(rnd.nextInt(4)) else s
        }
        return out
    }

    private fun run(seed: Int, seconds: Double, errRate: Double, drift: Boolean, fades: Boolean): Pair<Long, Int> {
        val rnd = Random(seed)
        val syms = repeater(seconds, rnd, errRate)
        val sps = rate / 4800
        val total = (syms.size * sps).toInt()
        val off = 120_000.0
        var phase = 0.0
        var smooth = 0.0
        var worst = 0L
        var loud = 0
        val rx = ListenReceiver { a, n -> for (i in 0 until n) if (kotlin.math.abs(a[i]) > 0.01f) loud++ }
        rx.mode = ListenMode.Dv
        rx.offsetHz = off
        val buf = ByteArray(131072)
        var i = 0
        while (i < total) {
            val c = minOf(buf.size / 2, total - i)
            for (k in 0 until c) {
                val n = i + k
                val target = syms[minOf(syms.size - 1, (n / sps).toInt())] * 648.0
                smooth += (target - smooth) * 0.08
                val t = n / rate
                val df = if (drift) 400 * sin(2 * PI * t / 7) else 0.0
                phase += 2 * PI * (off + df + smooth) / rate
                val env = if (fades) 0.25 + 0.75 * kotlin.math.abs(sin(2 * PI * t * 0.7)) else 1.0
                buf[2 * k] = (env * 40 * cos(phase) + (rnd.nextDouble() - 0.5) * 12).roundToInt().coerceIn(-127, 127).toByte()
                buf[2 * k + 1] = (env * 40 * sin(phase) + (rnd.nextDouble() - 0.5) * 12).roundToInt().coerceIn(-127, 127).toByte()
            }
            val t0 = System.nanoTime()
            rx.feed(buf, 2 * c)
            worst = maxOf(worst, (System.nanoTime() - t0) / 1_000_000)
            i += c
        }
        return worst to loud
    }

    /**
     * Any 72 bits into the AMBE+2 decoder, frame after frame (its state carries over): never an exception. Before the
     * fix, a frame after one with 56 harmonics read one past the decoder's arrays, and every voice frame after it
     * failed, which took the whole Listen receiver down (issue #26).
     */
    @Test fun ambeTakesAnyBits() {
        val rnd = Random(26)
        val dec = com.allnetworktools.data.sdr.AmbeDecoder()
        val pcm = FloatArray(160)
        repeat(200_000) { dec.decode(IntArray(72) { rnd.nextInt(2) }, 0, pcm) }
        // The case itself: a frame with the most harmonics (56), then frames with fewer.
        val most = AmbeFrames.frame(AmbeFrames.params(119, 0, 20, rnd))
        repeat(50) { dec.decode(most, 0, pcm); dec.decode(AmbeFrames.frame(AmbeFrames.params(rnd.nextInt(119), rnd.nextInt(8), 10 + rnd.nextInt(30), rnd)), 0, pcm) }
    }

    @Test fun longRepeaterCallKeepsUp() {
        for ((seed, err) in listOf(1 to 0.0, 2 to 0.02, 3 to 0.08, 4 to 0.2, 5 to 0.3)) {
            val (worst, loud) = run(seed, 20.0, err, drift = seed % 2 == 0, fades = seed > 2)
            println("seed $seed err $err: worst buffer $worst ms, loud samples $loud")
            // A buffer is 32 ms of signal: far more than a second on one means the receiver got stuck.
            assertTrue("seed $seed: a buffer took $worst ms", worst < 1_000)
            // Voice kept coming out to the end of the call, at least half of it on a clean channel.
            if (err == 0.0) assertTrue("seed $seed: $loud loud samples", loud > 20 * 50_000 / 2)
        }
    }
}
