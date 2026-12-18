package com.allnetworktools

import com.allnetworktools.data.sdr.Ism
import com.allnetworktools.data.sdr.IsmPulse
import com.allnetworktools.data.sdr.IsmReading
import com.allnetworktools.data.sdr.IsmReceiver
import java.util.Random
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class IsmSensitivityTest {
    private fun bits(bytes: IntArray, n: Int = bytes.size * 8) = (0 until n).map { (bytes[it / 8] shr (7 - it % 8)) and 1 }

    private fun nexusSegs(): List<Pair<Float, Int>> {
        val frame = bits(intArrayOf(0x5A, 0x90, 0xD7, 0xF3, 0x70), 36)
        val p = ArrayList<Pair<Float, Int>>()
        repeat(4) { r ->
            frame.forEach { b -> p += 500f to 1; p += (if (b == 1) 2000f else 1000f) to 0 }
            p += 500f to 1; p += (if (r == 3) 20_000f else 3900f) to 0
        }
        return p
    }

    private fun tx29Segs(): List<Pair<Float, Int>> {
        val id = 0x2B
        val b = intArrayOf(0x90 or (id shr 2), ((id and 3) shl 6) or 6, 0x13, 0x37, 0)
        b[4] = Ism.crc8(b, 4, 0x31, 0)
        return (bits(intArrayOf(0xAA, 0xAA, 0xAA, 0x2D, 0xD4)) + bits(b) + bits(intArrayOf(0x00))).map { 55f to it }
    }

    private fun capture(segments: List<Pair<Float, Int>>, fsk: Boolean, amp: Double, sigma: Double, seed: Long, offHz: Double = 30_000.0): ByteArray {
        val rate = 2e6
        val lead = 60_000
        val total = lead * 2 + segments.sumOf { (it.first * 2).roundToInt() }
        val out = ByteArray(total * 2)
        val rnd = Random(seed)
        var ph = rnd.nextDouble() * 6.28
        var i = 0
        fun put(level: Int, n: Int, on: Boolean) {
            repeat(n) {
                val f = rate / 4 + offHz + if (fsk) (if (level == 1) 35_000.0 else -35_000.0) else 0.0
                ph += 2 * PI * f / rate
                val a = if (on) amp else 0.0
                out[2 * i] = (a * cos(ph) + rnd.nextGaussian() * sigma).roundToInt().coerceIn(-127, 127).toByte()
                out[2 * i + 1] = (a * sin(ph) + rnd.nextGaussian() * sigma).roundToInt().coerceIn(-127, 127).toByte()
                i++
            }
        }
        put(0, lead, false)
        for ((us, level) in segments) put(level, (us * 2).roundToInt(), fsk || level == 1)
        put(0, total - i, false)
        return out
    }

    private fun receive(bytes: ByteArray): List<IsmReading> {
        val got = ArrayList<IsmReading>()
        val rx = IsmReceiver({ r, _ -> got += r })
        var i = 0
        while (i < bytes.size) { val k = minOf(131_072, bytes.size - i); rx.feed(bytes.copyOfRange(i, i + k), k); i += k }
        return got
    }

    private fun rate(segs: List<Pair<Float, Int>>, fsk: Boolean, model: String, amp: Double, trials: Int = 12): Int =
        (0 until trials).count { t -> receive(capture(segs, fsk, amp, 8.0, 100L + t)).any { it.model == model } }

    /*
     * Gaussian noise of 8 LSB a component at 2 MS/s. Before the longer filters and the lower squelch, both sensors
     * needed an amplitude of 16 to 20 (the squelch, 13 dB over the floor, opened on nothing weaker): 0 of 20 were
     * heard at 14, all at 20. Now half come in at about 4.7, some 11 dB weaker.
     */
    @Test fun weakOokSensorIsHeard() {
        val n = rate(nexusSegs(), false, "Nexus-TH", 5.5)
        assertTrue("Nexus at 5.5: $n of 12", n >= 10)
    }

    @Test fun weakFskSensorIsHeard() {
        val n = rate(tx29Segs(), true, "LaCrosse-TX29IT", 6.0)
        assertTrue("TX29 at 6: $n of 12", n >= 10)
    }

    @Test fun strongSensorsStillHeard() {
        assertEquals(12, rate(nexusSegs(), false, "Nexus-TH", 40.0))
        assertEquals(12, rate(tx29Segs(), true, "LaCrosse-TX29IT", 40.0))
    }

    /** 20 s of noise: the squelch stays shut, and nothing is read. */
    @Test fun noiseAloneGivesNothing() {
        val got = ArrayList<IsmReading>()
        val rx = IsmReceiver({ r, _ -> got += r })
        val rnd = Random(77)
        val b = ByteArray(262_144)
        repeat(20 * 4_000_000 / b.size) {
            for (k in b.indices) b[k] = (rnd.nextGaussian() * 8.0).roundToInt().coerceIn(-127, 127).toByte()
            rx.feed(b, b.size)
        }
        assertTrue(got.toString(), got.isEmpty())
        assertTrue("${rx.bursts} bursts", rx.bursts <= 2)
    }

    /** Noise bursts, as loud as the weak sensors, through every pass: none is read as a sensor. */
    @Test fun noiseBurstsGiveNothing() {
        val rnd = Random(5)
        for (t in 0 until 10) {
            val segs = List(200) { (rnd.nextInt(30, 2500).toFloat()) to (it and 1) }
            val got = receive(capture(segs, t % 2 == 1, 6.0, 8.0, 500L + t))
            assertTrue(got.toString(), got.isEmpty())
        }
    }

    /**
     * Strong remotes of no known make, a random row repeated 4 times as PPM or PWM: the extra passes, which would
     * re-slice every repeat alike and could so pass a repeat-only check (Nexus, Auriol), are not tried on them.
     */
    @Test fun strongRepeatedUnknownRowsGiveNothing() {
        val rnd = Random(9)
        for (t in 0 until 16) {
            val short = rnd.nextInt(150, 600).toFloat()
            val long = short * (2 + rnd.nextInt(3))
            val ppm = t % 2 == 0
            val row = List(rnd.nextInt(24, 64)) { rnd.nextInt(2) }
            val segs = ArrayList<Pair<Float, Int>>()
            repeat(4) { r ->
                row.forEach { b ->
                    if (ppm) { segs += short to 1; segs += (if (b == 1) long * 2 else long) to 0 }
                    else { segs += (if (b == 1) long else short) to 1; segs += (if (b == 1) short else long) to 0 }
                }
                segs += short to 1; segs += (if (r == 3) 20_000f else long * 4) to 0
            }
            for (amp in doubleArrayOf(25.0, 60.0)) {
                val got = receive(capture(segs, false, amp, 8.0, 900L + t))
                assertTrue("$t at $amp: $got", got.isEmpty())
            }
        }
    }
}
