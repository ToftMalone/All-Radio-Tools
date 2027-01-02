package com.allnetworktools

import com.allnetworktools.data.sdr.*
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * Every receiver fed what no decoder expects: noise, then strong random FSK and on-off keying at many symbol rates,
 * which get past the sync searches by chance far more often than noise does. None may throw, nor stall on a buffer
 * (issue #26 was an exception in a voice decoder, deep under a receiver: frame fuzzing alone did not reach it).
 */
class ReceiverStressTest {
    private val rnd = java.util.Random(26)

    /** [seconds] of I/Q at 2 MS/s: random symbols, FSK of [dev] Hz or on-off keying, at [baud], over a little noise. */
    private fun garbage(seconds: Double, baud: Double, dev: Double, ook: Boolean, levels: Int): ByteArray {
        val n = (2_000_000 * seconds).toInt()
        val out = ByteArray(2 * n)
        val sps = 2_000_000 / baud
        var phase = 0.0
        var sym = 0
        var until = 0.0
        for (i in 0 until n) {
            if (i >= until) { sym = rnd.nextInt(levels); until += sps }
            val v = if (levels == 2) 2.0 * sym - 1 else (2.0 * sym - (levels - 1)) / (levels - 1)
            phase += 2 * PI * (if (ook) 0.0 else dev * v) / 2_000_000
            val amp = if (ook) (if (sym > 0) 60.0 else 0.0) else 60.0
            out[2 * i] = (amp * cos(phase) + rnd.nextGaussian() * 4).toInt().coerceIn(-127, 127).toByte()
            out[2 * i + 1] = (amp * sin(phase) + rnd.nextGaussian() * 4).toInt().coerceIn(-127, 127).toByte()
        }
        return out
    }

    private val inputs: List<Pair<String, ByteArray>> by lazy {
        listOf(
            "noise" to ByteArray(2 * 1_000_000).also { b -> for (i in b.indices) b[i] = (rnd.nextGaussian() * 30).toInt().coerceIn(-127, 127).toByte() },
            "fsk 1200" to garbage(0.6, 1_200.0, 2_500.0, false, 2),
            "fsk 2400 4-level" to garbage(0.5, 2_400.0, 1_050.0, false, 4),
            "fsk 4800 4-level" to garbage(0.5, 4_800.0, 1_944.0, false, 4),
            "fsk 9600" to garbage(0.4, 9_600.0, 4_800.0, false, 2),
            "fsk 19200" to garbage(0.3, 19_200.0, 9_600.0, false, 2),
            "fsk 100k" to garbage(0.2, 100_000.0, 50_000.0, false, 2),
            "ook 1k" to garbage(0.5, 1_000.0, 0.0, true, 2),
            "ook 4k" to garbage(0.3, 4_000.0, 0.0, true, 2),
            "ook 20k" to garbage(0.2, 20_000.0, 0.0, true, 2),
        )
    }

    private fun run(name: String, feed: (ByteArray, Int) -> Unit, failures: MutableList<String>) {
        for ((what, data) in inputs) {
            var off = 0
            val buf = ByteArray(131072)
            try {
                while (off < data.size) {
                    val k = minOf(buf.size, data.size - off)
                    System.arraycopy(data, off, buf, 0, k)
                    val t0 = System.nanoTime()
                    feed(buf, k)
                    val ms = (System.nanoTime() - t0) / 1_000_000
                    // A buffer is 33 ms of signal: seconds on one is a stall.
                    if (ms > 4_000) { failures += "$name on $what: a buffer took $ms ms"; break }
                    off += k
                }
            } catch (e: Throwable) {
                failures += "$name on $what: ${e.javaClass.simpleName}: ${e.message} at ${e.stackTrace.firstOrNull { it.className.startsWith("com.allnetworktools.data") }}"
            }
        }
    }

    /** For the receivers that take floats (their tool decimates first): the same samples, as they are. */
    private fun floats(feed: (FloatArray, FloatArray, Int) -> Unit): (ByteArray, Int) -> Unit = { b, len ->
        val n = len / 2
        feed(FloatArray(n) { b[2 * it] / 128f }, FloatArray(n) { b[2 * it + 1] / 128f }, n)
    }

    @Test fun receiversTakeAnything() {
        val f = ArrayList<String>()
        run("Zwave", floats(ZwaveReceiver { }::feed), f)
        run("Sarsat", floats(SarsatReceiver(2_000_000.0) { }::feed), f)
        run("Pocsag", PocsagReceiver(listOf(466_025_000L, 466_050_000L, 466_075_000L)) { }::feed, f)
        run("Lpwan", LpwanReceiver { }::feed, f)
        run("Dect", DectReceiver { }::feed, f)
        run("Dect, weak bursts", DectReceiver(weak = true, background = false) { }::feed, f)
        run("Ant", floats(AntReceiver { }::feed), f)
        run("Ais", AisReceiver { _, _ -> }::feed, f)
        run("Vdl2", Vdl2Receiver { }::feed, f)
        run("Zigbee", floats(ZigbeeReceiver(15) { }::feed), f)
        run("Horus", floats(HorusReceiver { }::feed), f)
        run("Tpms", TpmsReceiver { }::feed, f)
        val atOnce = java.util.concurrent.Executor { it.run() }
        run("Tpms, weak", TpmsReceiver(atOnce) { }::feed, f)
        run("Ism, weak", IsmReceiver({ _, _ -> }, weak = atOnce)::feed, f)
        run("ProtoView, weak", PulseReceiver(433_920_000L, weak = atOnce) { }::feed, f)
        run("Wmbus", WmbusReceiver { }::feed, f)
        run("Pmr446", Pmr446Receiver { }::feed, f)
        run("Aprs", AprsReceiver { }::feed, f)
        run("Dsc", DscReceiver { }::feed, f)
        run("Acars", AcarsReceiver { }::feed, f)
        run("Flarm", FlarmReceiver { }::feed, f)
        run("Sonde", SondeReceiver { }.let { rx -> { b, n -> rx.read(rx.take(b, n)) } }, f)
        run("Cubesat", CubesatReceiver(Cubesat.Mode.G3ruh9600) { }::feed, f)
        for (m in ListenMode.entries) run("Listen ${m.name}", ListenReceiver { _, _ -> }.also { it.mode = m }::feed, f)
        assertTrue(f.joinToString("\n", "\n"), f.isEmpty())
    }
}
