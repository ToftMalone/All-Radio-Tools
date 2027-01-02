package com.allnetworktools

import com.allnetworktools.data.sdr.BleLink
import com.allnetworktools.data.sdr.OfdmReceiver
import com.allnetworktools.data.sdr.XboxRadio
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * How weak a frame of the Xbox radio is still read, from the radio's 8-bit samples at 20 MS/s with the sender's crystal off (carrier
 * and clock alike). Levels are over the 20 MHz of the channel.
 */
class WifiOfdmSensitivityTest {
    /** What came out of a run: the frames read, each once, and how many were taken for frames of newer Wi-Fi that cannot be read. */
    private class Heard(val read: Int, val misled: Int)

    /** [x], noise and all, in the radio's steps: [scale] of them for 1, and its own offset on zero. */
    private fun bytes(x: Pair<FloatArray, FloatArray>, scale: Double) = ByteArray(2 * x.first.size) { i ->
        (if (i and 1 == 0) scale * x.first[i / 2] + 2 else scale * x.second[i / 2] - 1).roundToInt().coerceIn(-128, 127).toByte()
    }

    private fun OfdmReceiver.hear(b: ByteArray) { for (at in b.indices step 65_536) minOf(65_536, b.size - at).let { feed(b.copyOfRange(at, at + it), it) } }

    /** [count] frames of [size] bytes at [snr] dB on noise of [noise] steps, at [mbps] or in 802.11n at [ht]; none may come out wrong nor twice. */
    private fun hear(
        snr: Double, cfoHz: Double, size: Int, count: Int, seed: Long, mbps: Int = 6, ht: Int? = null, short: Boolean = false, echo: Float = 0f, noise: Double = 4.0,
        late: Int = 0, strength: Float = 0.5f,
    ): Heard {
        val rnd = Random(seed)
        val sent = List(count) { OfdmAir.withFcs(ByteArray(size - 4).also(rnd::nextBytes)) }
        val frames = sent.mapIndexed { i, m ->
            val f = OfdmAir.frame(m, mbps, 1 + i % 127, ht, short)
            if (late == 0) f else {
                // One more echo, of that [strength], [late] samples behind.
                fun plus(a: FloatArray) = FloatArray(a.size + late) { k -> (if (k < a.size) a[k] else 0f) + (if (k >= late) strength * a[k - late] else 0f) }
                plus(f.first) to plus(f.second)
            }
        }
        val x = OfdmAir.air(frames, snr, cfoHz, cfoHz / 2440, echo, seed = seed)
        val got = ArrayList<List<Byte>>()
        val rx = OfdmReceiver { got += it.mpdu.toList() }
        // OfdmAir gives a tenth of full scale to a frame, and noise as much under it as asked.
        rx.hear(bytes(x, noise * 10 * sqrt(2.0) * 10.0.pow(snr / 20)))
        assertTrue("a wrong frame", sent.map { it.toList() }.containsAll(got))
        assertEquals("a frame twice", got.size, got.toSet().size)
        return Heard(got.size, rx.skipped.values.sum())
    }

    /**
     * Half of the short frames are read at -1.3 to -1.5 dB, at 6 Mbit/s as the consoles send and in 802.11n as the controllers do. The
     * channel as the training gives it, noise and all, and each symbol's phase from its own pilots took 0.9 to 1.9 dB.
     */
    @Test fun hearsTwoToThreeDecibelsFurther() {
        val read = listOf(hear(1.0, 0.0, 30, 100, 1), hear(1.0, 48e3, 60, 100, 2), hear(1.0, 0.0, 34, 100, 3, ht = 0), hear(1.0, -48e3, 34, 100, 4, ht = 0)).map { it.read }
        println("at 1 dB, of 100: 6 Mbit/s $read 802.11n")
        assertTrue("$read", read.all { it >= 85 })
    }

    /** A weak frame at 6 Mbit/s was taken for 802.11n one time in eight, its carrier's last error turning it, and lost. */
    @Test fun aPlainFrameIsNotTakenFor80211n() {
        val h = hear(2.0, 24e3, 30, 300, 5)
        println("at 2 dB: ${h.read} of 300 read, ${h.misled} taken for 802.11n")
        assertTrue("${h.misled}", h.misled <= 6)
        assertTrue("${h.read}", h.read >= 285)
    }

    /** A header misread in a weak frame announces up to five milliseconds: the frames that follow must not be stepped over with it. */
    @Test fun aMisreadHeaderCostsOneFrame() {
        val read = (0 until 8).map { hear(1.0, 48e3, 30, 100, 20L + it).read }
        println("at 1 dB, eight times 100: $read")
        assertTrue("$read", read.all { it >= 88 })
    }

    /**
     * The same when what the header announces starts with nothing the tool looks for: it was stepped over like a frame of others.
     * Here every other frame breaks off behind its header.
     */
    @Test fun aFrameOfNoInterestHidesNoneWhileWeak() {
        val rnd = Random(31)
        val sent = List(60) { OfdmAir.report(0x7EED80000001L + it, 0x7EED80112233L, rnd.nextInt(1 shl 16), protected = false) }
        // Its first bytes are those of a control frame.
        val others = List(60) { OfdmAir.withFcs(ByteArray(500).also(rnd::nextBytes).also { b -> b[0] = 0x84.toByte() }) }
        val frames = sent.flatMapIndexed { i, m -> listOf(OfdmAir.frame(others[i], 6, 1 + i).let { it.first.copyOf(600) to it.second.copyOf(600) }, OfdmAir.frame(m, 6, 1 + i)) }
        val x = OfdmAir.air(frames, 5.0, 24e3, 10.0, 0f, seed = 31)
        val got = ArrayList<List<Byte>>()
        OfdmReceiver(XboxRadio::mayMatter) { got += it.mpdu.toList() }.hear(bytes(x, 4 * 10 * sqrt(2.0) * 10.0.pow(5.0 / 20)))
        println("behind a broken frame: ${got.size} of 60")
        assertTrue("a wrong frame", sent.map { it.toList() }.containsAll(got))
        assertTrue("${got.size}", got.size >= 50)
    }

    /** An echo as strong as the signal, 200 ns late, makes the training field look a little like a narrow signal: not enough to be left out. */
    @Test fun aStrongEchoIsNoNarrowSignal() {
        val read = listOf(hear(20.0, 24e3, 30, 100, 41, late = 4, strength = -1f), hear(20.0, 24e3, 34, 100, 42, ht = 0, late = 4, strength = -1f)).map { it.read }
        println("with an echo as strong, of 100: $read")
        assertTrue("$read", read.all { it >= 97 })
    }

    /**
     * Frames far past the 8 bits in a noise of one step: what they leave of the radio's offset was noticed as a training field just
     * before the next one, whose own was then missed, one time in seven.
     */
    @Test fun framesPastTheConverterInAFaintNoiseStayRead() {
        val read = listOf(hear(48.0, 48e3, 30, 100, 51, noise = 1.0), hear(50.0, 48e3, 34, 100, 52, ht = 0, noise = 1.0)).map { it.read }
        println("past the converter, of 100: $read")
        assertTrue("$read", read.all { it >= 95 })
    }

    /** Past the 8 bits, and with fast rates, whose many levels need the channel as it is: an echo 600 ns late is not smoothed away. */
    @Test fun strongFramesStayRead() {
        for (snr in listOf(30.0, 40.0, 50.0)) {
            val read = listOf(hear(snr, 48e3, 40, 40, 8).read, hear(snr, -48e3, 40, 40, 9, ht = 0).read)
            assertTrue("at $snr dB: $read", read.all { it >= 38 })
        }
        val late = hear(26.0, 24e3, 100, 40, 6, mbps = 54, noise = 1.0, late = 12).read
        val fast = hear(28.0, 24e3, 100, 40, 7, ht = 7, short = true, noise = 1.0).read
        assertTrue("$late $fast", late >= 38 && fast >= 38)
    }

    /** [count] BLE adverts of 30 steps on noise of 4, anywhere in the 20 MHz. */
    private fun bluetooth(count: Int, rnd: Random): ByteArray {
        val out = ArrayList<FloatArray>()
        repeat(count) {
            val bits = BleLink.airBits(BleLink.pdu(0, ByteArray(6 + rnd.nextInt(32)).also(rnd::nextBytes), txRandom = true), 39)
            val offset = (rnd.nextDouble() - 0.5) * (if (it % 2 == 0) 200e3 else 18e6)
            val lead = 1000 + rnd.nextInt(1000)
            val x = FloatArray(2 * (lead + 20 * bits.size))
            var p = rnd.nextDouble() * 2 * PI
            var f = 0.0
            for (i in 0 until 20 * bits.size) {
                // The turn goes over from one bit to the next in about 300 ns.
                f += ((if (bits[i / 20].toInt() == 1) 250e3 else -250e3) - f) / 4
                p += 2 * PI * (f + offset) / 20e6
                x[2 * (lead + i)] = (30 * cos(p)).toFloat(); x[2 * (lead + i) + 1] = (30 * sin(p)).toFloat()
            }
            out += x
        }
        return ByteArray(out.sumOf { it.size }).also { b -> var at = 0; for (x in out) for (v in x) b[at++] = (v + 4 * rnd.nextGaussian()).roundToInt().coerceIn(-128, 127).toByte() }
    }

    private fun cpu() = java.lang.management.ManagementFactory.getThreadMXBean().currentThreadCpuTime

    /** The weaker training fields now looked at give no frame out of noise nor of Bluetooth, which costs little more than noise. */
    @Test fun othersGiveNothingAndCostLittle() {
        val rnd = Random(11)
        var n = 0
        val rx = OfdmReceiver { n++ }
        val ble = bluetooth(150, rnd)
        val noise = ByteArray(ble.size) { (4 * rnd.nextGaussian()).roundToInt().toByte() }
        fun cost(b: ByteArray): Long { var best = Long.MAX_VALUE; repeat(8) { rx.reset(); val t = cpu(); rx.hear(b); best = minOf(best, cpu() - t) }; return best }
        cost(noise)
        val quiet = cost(noise)
        val busy = cost(ble)
        println("a second of noise costs %.0f ms, of Bluetooth %.0f ms; %d preambles".format(quiet / 1e6 / (noise.size / 40e6), busy / 1e6 / (ble.size / 40e6), rx.preambles))
        assertEquals(0, n)
        // About twice as much; 8 to 18 times while each burst was searched all along for a long training field.
        assertTrue("$busy against $quiet", busy < 5 * quiet)
    }
}
