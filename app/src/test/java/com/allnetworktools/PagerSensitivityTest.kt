package com.allnetworktools

import com.allnetworktools.data.sdr.Flex
import com.allnetworktools.data.sdr.PagerCarrier
import com.allnetworktools.data.sdr.PocsagMessage
import com.allnetworktools.data.sdr.PocsagReceiver
import com.allnetworktools.data.sdr.PocsagScanner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/** Weak POCSAG and FLEX pages from the radio's bytes: on tune, with a crystal 20 ppm off at 466 MHz, in the scan. */
class PagerSensitivityTest {
    private val rate = PocsagReceiver.SAMPLE_RATE.toDouble()
    private val channel = 466_050_000L
    private val text = "Intervention 12 rue des Lilas, 2e etage"

    /** Gaussian noise drawn once, then picked from at random: a draw a sample would take most of the tests' time. */
    private val gauss = java.util.Random(1).let { rnd -> FloatArray(1 shl 18) { (12 * rnd.nextGaussian()).toFloat() } }

    /** Bytes of [n] samples in noise of 12 steps a component; the carrier's frequency by sample, NaN when it is off. */
    private fun bytes(n: Int, cn0: Double, rnd: java.util.Random, hz: (Int) -> Double): ByteArray {
        val amp = 12 * sqrt(2 * 10.0.pow(cn0 / 10) / rate)
        val out = ByteArray(2 * n)
        var ph = rnd.nextDouble() * 2 * PI
        var x = rnd.nextLong() or 1
        for (i in 0 until n) {
            val f = hz(i)
            x = x xor (x shl 13); x = x xor (x ushr 7); x = x xor (x shl 17)
            val on = !f.isNaN()
            if (on) ph += 2 * PI * f / rate
            out[2 * i] = ((if (on) amp * cos(ph) else 0.0) + gauss[(x ushr 46).toInt()]).roundToInt().coerceIn(-127, 127).toByte()
            out[2 * i + 1] = ((if (on) amp * sin(ph) else 0.0) + gauss[(x ushr 28).toInt() and 0x3FFFF]).roundToInt().coerceIn(-127, 127).toByte()
        }
        return out
    }

    private fun feed(b: ByteArray, sink: (ByteArray, Int) -> Unit) {
        var i = 0
        while (i < b.size) { val k = minOf(131_072, b.size - i); sink(b.copyOfRange(i, i + k), k); i += k }
    }

    /** One text page at [baud], [offHz] from [centreHz] + its channel: 0.3 s of noise, the page, 0.15 s of noise. */
    private fun page(baud: Int, ebN0: Double, hz: Double, ric: Int, rnd: java.util.Random, deviation: Double = 4_500.0, clock: Double = 1.0): ByteArray {
        val bits = PocsagTest().run { transmission(listOf(Triple(ric, 3, pages[0].third))) }
        val spb = rate / baud / clock
        val lead = 600_000 + rnd.nextInt(4000)
        val n = (bits.size * spb).toInt()
        return bytes(lead + n + 300_000, ebN0 + 10 * log10(baud.toDouble()), rnd) { i ->
            if (i < lead || i >= lead + n) Double.NaN else hz + if (bits[((i - lead) / spb).toInt().coerceAtMost(bits.size - 1)]) -deviation else deviation
        }
    }

    /** How many of [trials] pages are read whole, and how many go to no one. */
    private fun pocsag(baud: Int, ebN0: Double, offHz: Double, trials: Int, seed: Long, deviation: Double = 4_500.0, clock: Double = 1.0): Pair<Int, Int> {
        val rnd = java.util.Random(seed)
        var whole = 0
        var wrong = 0
        repeat(trials) { t ->
            val got = ArrayList<PocsagMessage>()
            val rx = PocsagReceiver(listOf(channel)) { got += it }
            feed(page(baud, ebN0, channel - rx.centerHz + offHz, 1_234_567 + 8 * t, rnd, deviation, clock), rx::feed)
            if (got.any { it.ric == 1_234_567 + 8 * t && it.text == text && it.baud == baud }) whole++
            wrong += got.count { it.ric != 1_234_567 + 8 * t }
        }
        return whole to wrong
    }

    private fun flex(mode: Flex.Mode, ebN0: Double, offHz: Double, trials: Int, seed: Long): Pair<Int, Int> {
        val rnd = java.util.Random(seed)
        var whole = 0
        var wrong = 0
        repeat(trials) { t ->
            val sent = List(mode.phases) { Triple(1_000_000L + 10 * t + it, PocsagMessage.Kind.Alpha, text) }
            val (head, data) = Flex.frameSymbols(mode, 3, 17, sent.map { Flex.phaseBits(listOf(it)) })
            val got = ArrayList<PocsagMessage>()
            val rx = PocsagReceiver(listOf(channel)) { got += it }
            val lead = 600_000 + rnd.nextInt(4000)
            val h = (head.size * rate / 1600).toInt()
            val n = h + (data.size * rate / mode.baud).toInt()
            val f = channel - rx.centerHz + offHz
            feed(bytes(lead + n + 150_000, ebN0 + 10 * log10(mode.bitRate.toDouble()), rnd) { i ->
                val k = i - lead
                if (k < 0 || k >= n) Double.NaN
                else f + 1600.0 * if (k < h) head[(k / (rate / 1600)).toInt()] else data[((k - h) / (rate / mode.baud)).toInt().coerceAtMost(data.size - 1)]
            }, rx::feed)
            whole += sent.count { s -> got.any { it.flex && it.ric == s.first.toInt() && it.text == s.third } }
            wrong += got.count { m -> sent.none { it.first.toInt() == m.ric } }
        }
        return whole to wrong
    }

    @Test fun pocsagPagesOnTuneAndOff() {
        for ((baud, off) in listOf(1200 to 300.0, 1200 to -9_320.0, 2400 to 9_320.0, 512 to -9_320.0)) {
            val (n, wrong) = pocsag(baud, 9.0, off, 8, 31L + baud)
            println("POCSAG $baud Bd, $off Hz off, 9 dB a bit: $n of 8 pages, $wrong to no one")
            assertTrue("$baud Bd, $off Hz off: $n of 8", n >= 7)
            assertEquals(0, wrong)
        }
    }

    @Test fun flexFramesOfEverySpeedOff() {
        for ((k, level) in listOf(0 to 9.5, 1 to 9.5, 2 to 7.5, 3 to 7.5)) {
            val mode = Flex.MODES[k]
            val (n, wrong) = flex(mode, level, 9_320.0, 3, 17L + k)
            println("FLEX ${mode.bitRate}/${mode.levels}, 9320 Hz off, $level dB a bit: $n of ${3 * mode.phases} pages, $wrong to no one")
            assertTrue("${mode.bitRate}/${mode.levels}: $n of ${3 * mode.phases}", n >= 3 * mode.phases - 1)
            assertEquals(0, wrong)
        }
    }

    /**
     * Transmitters that keep to neither 4.5 kHz of deviation nor the clock are read all the same, strong or 12 dB a
     * bit: of 20 pages there, tones taken to be 4.5 kHz away gave none at ±2.5 and ±6 kHz.
     */
    @Test fun otherDeviationsAndClocks() {
        for ((baud, deviation) in listOf(1200 to 2_500.0, 2400 to 3_500.0, 512 to 4_950.0, 512 to 5_500.0, 1200 to 6_000.0)) for (level in listOf(30.0, 12.0)) {
            val (n, wrong) = pocsag(baud, level, 300.0, 2, 41L + baud, deviation, clock = 1.0015)
            println("POCSAG $baud Bd at ±$deviation Hz, clock 0.15 % off, $level dB a bit: $n of 2 pages")
            assertEquals("$baud Bd at ±$deviation Hz, $level dB", 2 to 0, n to wrong)
        }
    }

    /** A strong page of several batches whose signal drops by 12 dB over one of them is read to its end. */
    @Test fun fadeWithinAPage() {
        val long = text.repeat(4)
        val ones = (long + "\u0004").flatMap { c -> (0 until 7).map { (c.code shr it) and 1 } }
        val payload = ones.chunked(20).map { w -> (0 until 20).fold(0) { v, k -> (v shl 1) or w.getOrElse(k) { 0 } } }
        val bits = PocsagTest().run { transmission(listOf(Triple(1_234_567, 3, payload))) }
        val spb = rate / 1200
        val got = ArrayList<PocsagMessage>()
        val rx = PocsagReceiver(listOf(channel)) { got += it }
        val n = (bits.size * spb).toInt()
        val strong = bytes(n + 600_000, 65.0, java.util.Random(3)) { i ->
            if (i >= n) Double.NaN else channel - rx.centerHz + if (bits[(i / spb).toInt().coerceAtMost(bits.size - 1)]) -4_500.0 else 4_500.0
        }
        // The second sync word and the batch after it, a quarter as high: the noise falls too, and is far below still.
        for (i in 2 * ((576 + 500) * spb).toInt() until 2 * ((576 + 1180) * spb).toInt()) strong[i] = (strong[i] / 4.0).roundToInt().toByte()
        feed(strong, rx::feed)
        assertEquals(listOf(long), got.map { it.text })
    }

    /** Frames full to the end from a sender 100 ppm off: over half a symbol at 3200 baud by then. */
    @Test fun flexSenderWithAnotherClock() {
        for (k in listOf(1, 3)) for (clock in listOf(0.9999, 1.0001)) {
            val mode = Flex.MODES[k]
            val sent = List(mode.phases) { p -> List(5) { Triple(1_000_000L + 10 * p + it, PocsagMessage.Kind.Alpha, "$text $it") } }
            val (head, data) = Flex.frameSymbols(mode, 3, 17, sent.map { Flex.phaseBits(it) })
            val got = ArrayList<PocsagMessage>()
            val rx = PocsagReceiver(listOf(channel)) { got += it }
            val h = head.size * rate / 1600 / clock
            val sps = rate / mode.baud / clock
            val n = (h + data.size * sps).toInt()
            feed(bytes(n + 300_000, 25 + 10 * log10(mode.bitRate.toDouble()), java.util.Random(9L + k)) { i ->
                if (i >= n) Double.NaN
                else channel - rx.centerHz + 1600.0 * if (i < h) head[(i * 1600 * clock / rate).toInt().coerceAtMost(head.size - 1)] else data[((i - h) / sps).toInt().coerceAtMost(data.size - 1)]
            }, rx::feed)
            assertEquals("${mode.bitRate}/${mode.levels}, clock $clock", sent.flatten().map { it.first.toInt() to it.third }, got.map { it.ric to it.text })
        }
    }

    /** Speech and keying that are no pages, and noise: nothing comes out. */
    @Test fun noPageOutOfOtherSignals() {
        val rnd = java.util.Random(5)
        val got = ArrayList<PocsagMessage>()
        val rx = PocsagReceiver(listOf(channel)) { got += it }
        val f = (channel - rx.centerHz).toDouble()
        for (kind in 0..3) for (cn0 in listOf(48.0, 55.0, 65.0)) {
            var a = 0.0; var b = 0.0; var symbol = 0.0; var next = 0.0
            val baud = listOf(1200, 1200, 2400, 4800)[kind]
            feed(bytes(2_400_000, cn0, rnd) { i ->
                if (i >= 2_000_000) Double.NaN else {
                    if (kind == 0) {
                        // Noise through a resonance at 900 Hz, as loud as speech: up to 5 kHz of deviation.
                        if (i % 35 == 0) { val w = 2 * PI * 900 * 35 / rate; a += w * (rnd.nextGaussian() * 8 - b - 1.2 * a); b += w * a }
                        f + (b * 3000).coerceIn(-5000.0, 5000.0)
                    } else {
                        if (i >= next) { symbol = if (kind == 3) (2 * rnd.nextInt(4) - 3) * 1600.0 else if (rnd.nextBoolean()) 4500.0 else -4500.0; next += rate / baud }
                        f + symbol
                    }
                }
            }, rx::feed)
        }
        assertEquals(got.toString(), 0, got.size)
    }

    /** Three pages on a carrier the scan was not told of, two seconds apart: (read whole, carriers listed). */
    private fun scan(ebN0: Double, offHz: Double, seed: Long): Pair<Int, List<Long>> {
        val centre = 466_000_000L
        val rnd = java.util.Random(seed)
        var samples = 0L
        val got = ArrayList<PocsagMessage>()
        var carriers = emptyList<PagerCarrier>()
        val scanner = PocsagScanner(centre, { got += it }, { carriers = it }, clock = { samples / 2000 })
        repeat(3) { t -> feed(page(1200, ebN0, 300_000.0 + offHz, 1_234_567 + 8 * t, rnd)) { b, n -> samples += n / 2; scanner.feed(b, n) } }
        samples += 4_000_000
        scanner.feed(ByteArray(131_072), 131_072)
        assertTrue(got.toString(), got.all { it.text == text && it.freqMhz == 466.3 })
        return got.size to carriers.map { it.hz }
    }

    @Test fun scanReadsTheFirstPageOfAWeakCarrier() {
        var pages = 0
        for (t in 0 until 3) {
            val (n, hz) = scan(10.0, 2_500.0 * (t - 1), 71L + t)
            pages += n
            assertEquals(listOf(466_300_000L), hz)
        }
        println("POCSAG scan, 10 dB a bit: $pages of 9 pages")
        assertTrue("$pages of 9", pages >= 8)
    }
}
