package com.allnetworktools

import com.allnetworktools.data.sdr.Sigfox
import com.allnetworktools.data.sdr.SigfoxReceiver
import java.util.Random
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Faint Sigfox uplinks straight into the receiver at 200 kS/s, each frame on its own frequency within ±90 kHz. */
class SigfoxSensitivityTest {
    private val fs = 200_000.0
    private val cosine = FloatArray(65536) { cos(2 * PI * it / 65536).toFloat() }

    /** [amp] times the phase [turns], in noise of 1 a component, handed to [rx] as it comes. */
    private inner class Air(seed: Long, val rx: SigfoxReceiver) {
        val rnd = Random(seed)
        private val re = FloatArray(16384)
        private val im = FloatArray(16384)
        private var n = 0
        fun put(amp: Float, turns: Double) {
            val k = (turns * 65536).toLong().toInt()
            re[n] = amp * cosine[k and 65535] + rnd.nextGaussian().toFloat()
            im[n] = amp * cosine[(k - 16384) and 65535] + rnd.nextGaussian().toFloat()
            if (++n == re.size) { rx.feed(re, im, n); n = 0 }
        }
        fun silence(s: Double) = repeat((s * fs).toInt()) { put(0f, 0.0) }

        fun frame(bits: IntArray, hz: Double, cn0: Double) {
            val amp = sqrt(2 * 10.0.pow(cn0 / 10) / fs).toFloat()
            var half = rnd.nextDouble()
            for (b in 0..bits.size) {
                if (b > 0 && bits[b - 1] == 0) half += 0.5
                for (i in 0 until 2000) put(amp, half + hz * (b * 2000 + i) / fs + 2)
            }
        }
    }

    /** Messages read, of [count] sent in frames of [ranks] at [cn0] dB-Hz; fails on any wrong one. */
    private fun read(cn0: Double, count: Int, ranks: IntArray, frames: ArrayList<Sigfox.Uplink> = ArrayList()): Int {
        val air = Air(11, SigfoxReceiver(fs) { u, _ -> frames += u })
        val sent = List(count) { t ->
            val id = air.rnd.nextInt()
            val payload = ByteArray(intArrayOf(0, 4, 8, 12)[t % 4]) { air.rnd.nextInt().toByte() }
            for (r in ranks) {
                air.silence(0.3 + 0.3 * air.rnd.nextDouble())
                air.frame(Sigfox.buildFrame(id, t, payload, r), -90e3 + 180e3 * air.rnd.nextDouble(), cn0)
            }
            air.silence(0.6)
            Triple(id, t, payload.toList())
        }
        for (u in frames) assertTrue("a wrong uplink: $u", sent.any { it.first == u.id && it.second == u.counter && it.third == u.payload.toList() })
        return sent.count { s -> frames.any { it.id == s.first } }
    }

    /**
     * The three frames of a message, 24.5 dB-Hz: 24 of 24 are read, none when each frame was read by itself. Half are
     * read at 23 dB-Hz, 27 then.
     */
    @Test
    fun threeFaintFramesMakeAMessage() {
        val n = read(24.5, 24, intArrayOf(1, 2, 3))
        println("Sigfox, three frames at 24.5 dB-Hz: $n/24")
        assertTrue("$n", n >= 19)
    }

    /** One frame alone, of any rank, 27.5 dB-Hz: 41 of 48 are read, 25 before. */
    @Test
    fun aFaintFrameAlone() {
        val n = (1..3).map { read(27.5, 16, intArrayOf(it)) }
        println("Sigfox, a frame alone at 27.5 dB-Hz: $n of 16 for each rank")
        assertTrue("$n", n.sum() >= 34)
    }

    /** Clear frames, as loud as the radio allows: each is given once, with its own rank, whatever its side lobes. */
    @Test
    fun clearFramesAreGivenOnceEach() {
        for (cn0 in listOf(40.0, 60.0, 85.0)) {
            val got = ArrayList<Sigfox.Uplink>()
            assertEquals(4, read(cn0, 4, intArrayOf(1, 2, 3), got))
            assertEquals("$cn0 dB-Hz", List(4) { listOf(1, 2, 3) }.flatten(), got.map { it.rank })
        }
    }

    /** Very loud carriers leave nothing behind on their line once gone: faint frames sent there afterwards are read. */
    @Test
    fun loudCarriersLeaveTheirLineAsItWas() {
        val got = ArrayList<Sigfox.Uplink>()
        val air = Air(9, SigfoxReceiver(fs) { u, _ -> got += u })
        val hz = 300 * fs / 2048
        repeat(30) {
            air.frame(IntArray(150) { 1 }, hz, 95.0)
            air.silence(1.0)
        }
        for (c in 0 until 6) {
            air.silence(1.0)
            air.frame(Sigfox.buildFrame(77, c, ByteArray(8), 1), hz, 32.0)
        }
        air.silence(1.0)
        assertEquals((0 until 6).toList(), got.map { it.counter })
    }

    /** Nothing is made up from noise, nor from tones, keyed carriers and 100 bit/s D-BPSK that says something else. */
    @Test
    fun nothingFromNoiseAndStrangers() {
        val got = ArrayList<Sigfox.Uplink>()
        val air = Air(5, SigfoxReceiver(fs) { u, _ -> got += u })
        air.silence(40.0)
        for (t in 0 until 30) {
            val len = 112 + air.rnd.nextInt(97)
            val bits = when (t % 3) {
                0 -> IntArray(len) { 1 }
                1 -> IntArray(len) { air.rnd.nextInt(2) }
                // A true preamble and frame type, the rest of it noise.
                else -> Sigfox.buildFrame(t, t, ByteArray(12), 1 + t / 3 % 3).also { for (i in 32 until it.size) it[i] = air.rnd.nextInt(2) }
            }
            air.silence(0.4)
            air.frame(bits, -90e3 + 180e3 * air.rnd.nextDouble(), doubleArrayOf(26.0, 32.0, 50.0)[t / 3 % 3])
        }
        air.silence(1.0)
        assertEquals(emptyList<Sigfox.Uplink>(), got)
    }
}
