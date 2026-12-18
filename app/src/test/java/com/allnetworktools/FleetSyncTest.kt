package com.allnetworktools

import com.allnetworktools.data.sdr.FfskDemodulator
import com.allnetworktools.data.sdr.FleetSync
import com.allnetworktools.data.sdr.FleetSyncFramer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.sin

class FleetSyncTest {
    private fun frameOf(burst: IntArray) = burst.copyOfRange(32 + 16, burst.size)

    @Test fun identityRoundTripsInBothFormats() {
        for ((fleet, unit) in listOf(99 to 999, 107 to 1772, 200 to 3000, 354 to 5094)) {
            for (fs2 in listOf(false, true)) {
                val m = FleetSync.decode(frameOf(FleetSync.burst(fleet, unit, fs2)).let { if (fs2) it else it + IntArray(FleetSync.FRAME_BITS - it.size) })
                assertEquals("$fleet/$unit fs2=$fs2", Triple(fleet, unit, fs2), m?.let { Triple(it.fleet, it.unit, it.fs2) })
            }
        }
    }

    @Test fun fleetSyncTwoMendsOneBitPerCodeWord() {
        val frame = frameOf(FleetSync.burst(107, 1772, true))
        // One wrong bit in each 15-bit code word: all mended.
        for (k in 0 until 16) frame[4 + k * 16 + 3] = frame[4 + k * 16 + 3] xor 1
        assertEquals(1772, FleetSync.decode(frame)?.unit)
        // FleetSync I has no correction: one wrong bit fails the block check.
        val one = frameOf(FleetSync.burst(107, 1772, false))
        one[20] = one[20] xor 1
        assertNull(FleetSync.decode(one))
    }

    /** The tones as an FM discriminator gives them (Hz of deviation), through the demodulator and the framer. */
    @Test fun ffskBurstThroughTheDemodulator() {
        for (invert in listOf(false, true)) {
            val got = ArrayList<FleetSync.Message>()
            val framer = FleetSyncFramer { got += it }
            val demod = FfskDemodulator(50_000.0) { framer.bit(it) }
            val bits = FleetSync.burst(130, 2468, true)
            val rate = 50_000.0
            var ph = 0.0
            val rnd = java.util.Random(3)
            // Voice-like noise before and after, a clock 0.5 % off.
            repeat(20_000) { demod.push((rnd.nextGaussian() * 800).toFloat()) }
            val spb = rate / (1200 * 1.005)
            for (i in 0 until (bits.size * spb).toInt()) {
                val b = bits[(i / spb).toInt()] xor (if (invert) 1 else 0)
                ph += 2 * PI * (if (b == 1) 1200.0 else 1800.0) / rate
                demod.push((3000 * sin(ph) + rnd.nextGaussian() * 300).toFloat())
            }
            repeat(20_000) { demod.push((rnd.nextGaussian() * 800).toFloat()) }
            assertEquals("invert=$invert", listOf(Triple(130, 2468, true)), got.map { Triple(it.fleet, it.unit, it.fs2) })
        }
    }

    @Test fun noiseGivesNothing() {
        val got = ArrayList<FleetSync.Message>()
        val framer = FleetSyncFramer { got += it }
        val demod = FfskDemodulator(50_000.0) { framer.bit(it) }
        val rnd = java.util.Random(1)
        repeat(3_000_000) { demod.push((rnd.nextGaussian() * 2000).toFloat()) }
        assertTrue(got.toString(), got.isEmpty())
    }

    /** Two real Kenwood captures (GopherTrunk's fixtures): FM-demodulated here, then the same chain. */
    @Test fun realKenwoodBursts() {
        for ((file, fs2) in listOf("fleetsync1_fleet107_unit1772_48k.cs16" to false, "fleetsync2_fleet107_unit1772_48k.cs16" to true)) {
            val bytes = javaClass.classLoader!!.getResourceAsStream("fleetsync/$file")!!.readBytes()
            val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            val got = ArrayList<FleetSync.Message>()
            val framer = FleetSyncFramer { got += it }
            val demod = FfskDemodulator(48_000.0) { framer.bit(it) }
            var pr = 1f
            var pi = 0f
            while (bb.remaining() >= 4) {
                val re = bb.short / 32768f
                val im = bb.short / 32768f
                val f = atan2(im * pr - re * pi, re * pr + im * pi) * 48_000f / (2 * PI.toFloat())
                pr = re; pi = im
                demod.push(f)
            }
            assertTrue("$file: ${got.size} bursts", got.size >= 2)
            assertTrue(got.toString(), got.all { it.fleet == 107 && it.unit == 1772 && it.fs2 == fs2 })
        }
    }

    /**
     * Weak bursts (FleetSync I and II, clock 0.2 % off): the gentler clock pull loses fewer of them to a slipped bit.
     * A slip in the bits before the data shifts the frame by one, and the block check, being cyclic, can pass the
     * shifted frame: a wrong fleet and unit. Fewer slips, fewer of those too.
     */
    @Test fun weakBurstsThroughTheDemodulator() {
        fun count(gain: Double, noise: Double, fs2: Boolean): Pair<Int, Int> {
            val rnd = java.util.Random(17)
            var ok = 0
            var wrong = 0
            repeat(60) { trial ->
                val got = ArrayList<FleetSync.Message>()
                val framer = FleetSyncFramer { got += it }
                val demod = FfskDemodulator(50_000.0) { framer.bit(it) }
                demod.gain = gain
                val unit = 1000 + trial
                val bits = FleetSync.burst(120, unit, fs2)
                val rate = 50_000.0
                var ph = rnd.nextDouble() * 2 * PI
                repeat(5_000) { demod.push((rnd.nextGaussian() * noise).toFloat()) }
                val spb = rate / (1200 * 1.002)
                for (i in 0 until (bits.size * spb).toInt()) {
                    ph += 2 * PI * (if (bits[(i / spb).toInt()] == 1) 1200.0 else 1800.0) / rate
                    demod.push((3000 * sin(ph) + rnd.nextGaussian() * noise).toFloat())
                }
                repeat(5_000) { demod.push((rnd.nextGaussian() * noise).toFloat()) }
                if (got.any { it.fleet == 120 && it.unit == unit }) ok++
                wrong += got.count { it.fleet != 120 || it.unit != unit }
            }
            return ok to wrong
        }
        var old = 0
        var new = 0
        var oldWrong = 0
        var newWrong = 0
        for (fs2 in listOf(false, true)) for (noise in listOf(1_600.0, 2_000.0, 2_400.0)) {
            val o = count(0.3, noise, fs2)
            val n = count(0.12, noise, fs2)
            println("FleetSync ${if (fs2) "II" else "I"} noise $noise: ${o.first}/60 (${o.second} wrong) with the clock pulled by 0.3, ${n.first}/60 (${n.second} wrong) by 0.12")
            old += o.first; new += n.first; oldWrong += o.second; newWrong += n.second
        }
        assertTrue("old=$old new=$new", new >= old + 20)
        assertTrue("wrong: old=$oldWrong new=$newWrong", newWrong <= oldWrong)
    }

    /** Random tones in noise: the bit clock's flicker pulls make it slip; the gentler pull slips far less. */
    @Test fun gentlerClockSlipsLess() {
        fun slips(gain: Double): Pair<Int, Int> {
            val rnd = java.util.Random(3)
            var slips = 0
            var errors = 0
            repeat(30) {
                val out = ArrayList<Int>()
                val demod = FfskDemodulator(50_000.0) { out += it }
                demod.gain = gain
                val tones = IntArray(400) { rnd.nextInt(2) }
                val rate = 50_000.0
                var ph = rnd.nextDouble() * 2 * PI
                repeat(5_000) { demod.push((rnd.nextGaussian() * 2_000).toFloat()) }
                val pre = out.size
                val spb = rate / 1200
                for (i in 0 until (tones.size * spb).toInt()) {
                    ph += 2 * PI * (if (tones[(i / spb).toInt()] == 1) 1200.0 else 1800.0) / rate
                    demod.push((3000 * sin(ph) + rnd.nextGaussian() * 2_000).toFloat())
                }
                // The best alignment of each 50-bit stretch: a change from one to the next is a slipped bit.
                var lastOff = Int.MIN_VALUE
                for (seg in 1 until 7) {
                    var best = Int.MAX_VALUE
                    var bestOff = 0
                    for (off in -6..6) {
                        var e = 0
                        for (k in seg * 50 until seg * 50 + 50) { val j = pre + k + off; if (j !in out.indices || out[j] != tones[k]) e++ }
                        if (e < best) { best = e; bestOff = off }
                    }
                    if (lastOff != Int.MIN_VALUE && bestOff != lastOff) slips++
                    lastOff = bestOff
                    errors += best
                }
            }
            return slips to errors
        }
        val old = slips(0.3)
        val new = slips(0.12)
        println("FFSK at noise 2000, 30 runs of 300 bits: ${old.first} slips and ${old.second} wrong bits pulled by 0.3, ${new.first} and ${new.second} by 0.12")
        assertTrue("$old $new", new.first * 4 <= old.first && new.second < old.second)
    }
}
