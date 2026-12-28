package com.allnetworktools

import com.allnetworktools.data.sdr.Pocsag
import com.allnetworktools.data.sdr.PocsagBitClock
import com.allnetworktools.data.sdr.PocsagFramer
import com.allnetworktools.data.sdr.PocsagMessage
import com.allnetworktools.data.sdr.PocsagNetworks
import com.allnetworktools.data.sdr.PocsagReceiver
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PocsagTest {
    /** A page as a POCSAG transmitter sends it: 576 preamble bits, then batches of a sync word and 16 codewords. */
    internal fun transmission(pages: List<Triple<Int, Int, List<Int>>>): List<Boolean> {
        val words = ArrayList<Int>()
        for ((ric, function, payload) in pages) {
            // The address goes in its own frame: two codewords per frame.
            while (words.size % 16 != (ric and 7) * 2) words += Pocsag.IDLE
            words += Pocsag.encode((((ric ushr 3) and 0x3FFFF) shl 2) or function)
            payload.forEach { words += Pocsag.encode((1 shl 20) or it) }
        }
        words += Pocsag.IDLE
        while (words.size % 16 != 0) words += Pocsag.IDLE
        val bits = ArrayList<Boolean>()
        repeat(576) { bits += it % 2 == 0 }
        fun word(w: Int) { for (k in 31 downTo 0) bits += (w ushr k) and 1 == 1 }
        words.chunked(16).forEach { batch -> word(Pocsag.SYNC); batch.forEach(::word) }
        repeat(64) { bits += it % 2 == 0 }
        return bits
    }

    /** Payload codewords: the bits of [text] packed 20 to a codeword, first sent first. */
    private fun pack(bits: List<Boolean>): List<Int> = bits.chunked(20).map { chunk ->
        var v = 0
        for (k in 0 until 20) v = (v shl 1) or (if (k < chunk.size && chunk[k]) 1 else 0)
        v
    }

    private fun alphaBits(text: String) = (text + "\u0004").flatMap { c -> (0 until 7).map { (c.code shr it) and 1 == 1 } }

    private fun numericBits(digits: String) = digits.flatMap { c ->
        val v = "0123456789.U -][".indexOf(c)
        (0 until 4).map { (v shr it) and 1 == 1 }
    }

    internal val pages = listOf(
        Triple(1_234_567, 3, pack(alphaBits("Intervention 12 rue des Lilas, 2e etage"))),
        Triple(204_808, 0, pack(numericBits("0612345678"))),
        Triple(999_999, 1, emptyList()),
    )

    private fun check(got: List<PocsagMessage>) {
        assertEquals(got.toString(), 3, got.size)
        assertEquals(1_234_567, got[0].ric)
        assertEquals('D', got[0].functionLetter)
        assertEquals(PocsagMessage.Kind.Alpha, got[0].kind)
        assertEquals("Intervention 12 rue des Lilas, 2e etage", got[0].text)
        assertEquals(204_808, got[1].ric)
        assertEquals(PocsagMessage.Kind.Numeric, got[1].kind)
        assertEquals("0612345678", got[1].text)
        assertEquals(999_999, got[2].ric)
        assertEquals(PocsagMessage.Kind.Tone, got[2].kind)
    }

    @Test fun bchFixesTwoBitErrors() {
        val cw = Pocsag.encode(0x12345)
        assertEquals(0, Pocsag.syndrome(cw))
        assertEquals(cw to 0, Pocsag.correct(cw))
        assertEquals(cw to 1, Pocsag.correct(cw xor (1 shl 17)))
        assertEquals(cw to 2, Pocsag.correct(cw xor (1 shl 3) xor (1 shl 30)))
        assertEquals(cw to 1, Pocsag.correct(cw xor 1))
        assertNull(Pocsag.correct(cw xor 0b111 shl 9))
        assertEquals(0, Pocsag.syndrome(Pocsag.SYNC))
        assertEquals(0, Pocsag.syndrome(Pocsag.IDLE))
    }

    @Test fun framerReadsMessagesWithErrorsAndEitherPolarity() {
        for (invert in listOf(false, true)) {
            val got = ArrayList<PocsagMessage>()
            val framer = PocsagFramer(1200, 466.075) { got += it }
            val bits = transmission(pages).toMutableList()
            // Two errors in some codewords, one in the sync word.
            for (i in listOf(600, 640, 700, 1000, 1010, 1300)) bits[i] = !bits[i]
            bits.forEach { framer.bit(it != invert) }
            check(got)
            assertTrue(got[0].corrected > 0)
        }
    }

    @Test fun lostCodewordKeepsTheTextAligned() {
        val got = ArrayList<PocsagMessage>()
        val framer = PocsagFramer(1200, 466.075) { got += it }
        val bits = transmission(pages).toMutableList()
        // Three bit errors in the alpha page's fourth text codeword: beyond repair, and the parity bit tells.
        val address = 576 + 32 + 32 * 14 // RIC 1 234 567 sits in frame 7: codeword 14 of the first batch
        val fourth = address + 32 * 5 // text codewords 0 and 1 end the batch, then a sync word, then 2 and 3
        for (k in listOf(2, 12, 25)) bits[fourth + k] = !bits[fourth + k]
        bits.forEach { framer.bit(it) }
        val text = got.first { it.ric == 1_234_567 }.text
        val want = "Intervention 12 rue des Lilas, 2e etage"
        assertEquals(want.length, text.length)
        // Bits 60 to 79 of the text lost: characters 8 to 11 (bits 56 to 83) unreadable, everything after in place.
        assertEquals(want.substring(0, 8), text.substring(0, 8))
        assertEquals("····", text.substring(8, 12))
        assertEquals(want.substring(12), text.substring(12))
    }

    /** The carrier drops after the last batch: the noise that follows must still clock bits, or the page waits. */
    @Test fun messageComesOutWhenTheCarrierDrops() {
        val rate = 25_000.0
        for (baud in PocsagReceiver.BAUDS) {
            val bits = transmission(pages).dropLast(64)
            val spb = rate / baud
            val n = (bits.size * spb).roundToInt()
            val rnd = Random(baud + 1)
            val fm = FloatArray(n + 12_500) { i ->
                if (i < n) ((if (bits[(i / spb).toInt()]) 4500.0 else -4500.0) * 2 * PI / rate).toFloat() + (rnd.nextFloat() - 0.5f) * 0.4f
                else (rnd.nextFloat() - 0.5f) * 2 * PI.toFloat() // an FM discriminator on noise: any angle
            }
            val got = ArrayList<PocsagMessage>()
            val framer = PocsagFramer(baud, 466.075) { got += it }
            val clock = PocsagBitClock(rate, baud) { framer.bit(it) }
            var i = 0
            while (i < fm.size) { val k = minOf(1000, fm.size - i); clock.feed(fm.copyOfRange(i, i + k), k); i += k }
            check(got)
        }
    }

    @Test fun numericTableAsInTheStandard() {
        // ITU-R M.584: 0xA spare, 0xB urgency, 0xC space, 0xD hyphen, 0xE and 0xF brackets; four bits LSB first.
        val bits = listOf(0xA, 0xB, 0xC, 0xD, 0xE, 0xF, 0x9).flatMap { v -> (0 until 4).map { (v shr it) and 1 == 1 } }
        assertEquals(".U -][9", Pocsag.numeric(bits))
    }

    @Test fun chanceSyncInNoiseGivesNothing() {
        val got = ArrayList<PocsagMessage>()
        val framer = PocsagFramer(1200, 466.075) { got += it }
        val rnd = Random(11)
        repeat(2_000_000) { framer.bit(rnd.nextBoolean()) }
        assertTrue(got.toString(), got.isEmpty())
    }

    /** FSK ±4.5 kHz through an FM discriminator at 25 kS/s, at every bit rate. */
    @Test fun bitClockAtEveryBaud() {
        for (baud in PocsagReceiver.BAUDS) {
            val rate = 25_000.0
            val bits = transmission(pages)
            val spb = rate / baud
            val n = (bits.size * spb).roundToInt()
            val rnd = Random(baud)
            // A small frequency error and some noise; the clock is 0.1 % off too.
            val fm = FloatArray(n) { i ->
                val b = bits[((i * 1.001) / spb).toInt().coerceAtMost(bits.size - 1)]
                ((if (b) 4500.0 else -4500.0) + 700.0).toFloat() * (2 * PI / rate).toFloat() + (rnd.nextFloat() - 0.5f) * 0.6f
            }
            val got = ArrayList<PocsagMessage>()
            val framer = PocsagFramer(baud, 466.075) { got += it }
            val clock = PocsagBitClock(rate, baud) { framer.bit(it) }
            var i = 0
            while (i < n) { val k = minOf(1000, n - i); clock.feed(fm.copyOfRange(i, i + k), k); i += k }
            check(got)
        }
    }

    /** Two channels of e*Message France at once, from HackRF bytes, one page on each. */
    @Test fun receiverHearsSeveralChannels() {
        val channels = PocsagNetworks.France.channelsHz
        val rx = ArrayList<PocsagMessage>()
        val receiver = PocsagReceiver(channels) { rx += it }
        val rate = PocsagReceiver.SAMPLE_RATE.toDouble()
        val a = transmission(listOf(pages[0]))
        val b = transmission(listOf(pages[1]))
        val baud = 1200
        val spb = rate / baud
        val n = (maxOf(a.size, b.size) * spb).roundToInt() + 20_000
        val fa = (channels[0] - receiver.centerHz).toDouble()
        val fb = (channels[2] - receiver.centerHz).toDouble()
        val rnd = Random(5)
        val bytes = ByteArray(n * 2)
        var pa = 0.0
        var pb = 0.0
        for (i in 0 until n) {
            val ia = (i / spb).toInt()
            pa += 2 * PI * (fa + if (ia < a.size && a[ia]) 4500.0 else -4500.0) / rate
            pb += 2 * PI * (fb + if (ia < b.size && b[ia]) 4500.0 else -4500.0) / rate
            val sa = if (ia < a.size) 30.0 else 0.0
            val sb = if (ia < b.size) 30.0 else 0.0
            bytes[2 * i] = (sa * cos(pa) + sb * cos(pb) + rnd.nextInt(-4, 5)).roundToInt().toByte()
            bytes[2 * i + 1] = (sa * sin(pa) + sb * sin(pb) + rnd.nextInt(-4, 5)).roundToInt().toByte()
        }
        var i = 0
        while (i < bytes.size) { val k = minOf(131072, bytes.size - i); receiver.feed(bytes.copyOfRange(i, i + k), k); i += k }
        assertEquals(rx.toString(), 2, rx.size)
        val byFreq = rx.associateBy { it.freqMhz }
        assertEquals("Intervention 12 rue des Lilas, 2e etage", byFreq[466.025]!!.text)
        assertEquals("0612345678", byFreq[466.075]!!.text)
        assertTrue(rx.all { it.baud == 1200 })
    }

    @Test fun networksFitOneCapture() {
        PocsagNetworks.all.forEach { net ->
            val c = PocsagReceiver.centre(net.channelsHz)
            assertTrue(net.channelsHz.all { kotlin.math.abs(it - c) in 100_000..PocsagReceiver.MAX_SPAN_HZ / 2 })
        }
    }
    /** The scan finds two pagers on frequencies it was not told, and says each one's bit rate. */
    @Test fun scanFindsCarriersAndTheirRate() {
        val centre = 466_200_000L
        val f1 = 466_025_000L
        val f2 = 466_450_000L
        var now = 0L
        val rx = ArrayList<PocsagMessage>()
        var carriers = emptyList<com.allnetworktools.data.sdr.PagerCarrier>()
        val scanner = com.allnetworktools.data.sdr.PocsagScanner(centre, { rx += it }, { carriers = it }, clock = { now })
        val rate = PocsagReceiver.SAMPLE_RATE.toDouble()
        // Each network says its page twice, as paging networks do; the scan needs a moment to see the carrier.
        val a = transmission(listOf(pages[0])).let { it + it }
        val b = transmission(listOf(pages[1])).let { it + it }
        val spbA = rate / 1200
        val spbB = rate / 512
        val n = (maxOf(a.size * spbA, b.size * spbB)).roundToInt() + 40_000
        val rnd = Random(9)
        val bytes = ByteArray(n * 2)
        var pa = 0.0
        var pb = 0.0
        for (i in 0 until n) {
            val ia = (i / spbA).toInt()
            val ib = (i / spbB).toInt()
            pa += 2 * PI * ((f1 - centre) + if (ia < a.size && a[ia]) 4500.0 else -4500.0) / rate
            pb += 2 * PI * ((f2 - centre) + if (ib < b.size && b[ib]) 4500.0 else -4500.0) / rate
            val sa = if (ia < a.size) 30.0 else 0.0
            val sb = if (ib < b.size) 30.0 else 0.0
            bytes[2 * i] = (sa * cos(pa) + sb * cos(pb) + rnd.nextInt(-4, 5)).roundToInt().toByte()
            bytes[2 * i + 1] = (sa * sin(pa) + sb * sin(pb) + rnd.nextInt(-4, 5)).roundToInt().toByte()
        }
        var i = 0
        while (i < bytes.size) {
            val k = minOf(131072, bytes.size - i)
            scanner.feed(bytes.copyOfRange(i, i + k), k)
            now += (k / 2 * 1000L / PocsagReceiver.SAMPLE_RATE)
            i += k
        }
        now += 2_000
        scanner.feed(ByteArray(131072), 131072)
        assertEquals(carriers.toString(), listOf(f1, f2), carriers.map { it.hz })
        assertEquals(1200, carriers[0].bestBaud)
        assertEquals(512, carriers[1].bestBaud)
        assertEquals(rx.toString(), setOf("Intervention 12 rue des Lilas, 2e etage", "0612345678"), rx.map { it.text }.toSet())
    }

    @Test fun scanSeesAnFskCarrierAsOne() {
        val db = FloatArray(1024) { -90f }
        // Two tones 9 kHz apart (about 4.6 bins): one pager.
        val centre = 466_000_000L
        val bin = { hz: Long -> ((hz - centre) / (2_000_000.0 / 1024) + 512).roundToInt() }
        db[bin(466_300_000L - 4_500)] = -50f; db[bin(466_300_000L + 4_500)] = -50f
        for (k in bin(466_300_000L - 4_500) + 1 until bin(466_300_000L + 4_500)) db[k] = -70f
        assertEquals(listOf(466_300_000L), com.allnetworktools.data.sdr.PocsagScanner.carriers(db, centre))
        // A 200 kHz wide broadcast is not a pager; the DC spike is ignored.
        for (k in bin(465_500_000L) until bin(465_700_000L)) db[k] = -40f
        db[512] = -20f
        assertEquals(listOf(466_300_000L), com.allnetworktools.data.sdr.PocsagScanner.carriers(db, centre))
    }

    /** Pages through a channel making random bit errors, the framer's sync tolerances given: (pages read whole, wrong). */
    private fun pagesAtBer(ber: Double, syncErrors: Int, nextSyncErrors: Int, trials: Int = 300, guard: Boolean = true): Pair<Int, Int> {
        val rnd = java.util.Random(21)
        val clean = transmission(pages)
        var whole = 0
        var wrong = 0
        repeat(trials) {
            val got = ArrayList<PocsagMessage>()
            val framer = PocsagFramer(1200, 466.075) { got += it }
            framer.syncErrors = syncErrors
            framer.nextSyncErrors = nextSyncErrors
            framer.idleGuard = guard
            // Noise before, so the sync hunt runs on a clean register.
            repeat(200) { framer.bit(rnd.nextBoolean()) }
            clean.forEach { framer.bit(it != rnd.nextDouble() < ber) }
            repeat(200) { framer.bit(rnd.nextBoolean()) }
            val texts = listOf("Intervention 12 rue des Lilas, 2e etage", "0612345678", "")
            for ((k, page) in pages.withIndex()) {
                if (got.any { it.ric == page.first && it.function == page.second && it.text == texts[k] }) whole++
            }
            wrong += got.count { m -> pages.none { it.first == m.ric } }
        }
        return whole to wrong
    }

    /** Idle with three or four wrong bits was read as a tone page to a pager no one sent to; now as idle. */
    @Test fun idleWithWrongBitsIsNoPage() {
        for (ber in listOf(0.03, 0.04)) {
            val (o, ow) = pagesAtBer(ber, 1, 3, guard = false)
            val (n, nw) = pagesAtBer(ber, 1, 3)
            println("POCSAG at BER $ber: $o/900 pages whole and $ow to no one before, $n/900 and $nw with idle kept idle")
            assertTrue("ber=$ber wrong $ow -> $nw", nw * 3 <= ow)
            assertTrue("ber=$ber whole $o -> $n", n >= o)
        }
    }

    /** Two wrong bits allowed in the sync word that opens a transmission, instead of one. */
    @Test fun syncToleranceAtFallingSignal() {
        for (ber in listOf(0.02, 0.03, 0.04, 0.05)) {
            val (o, ow) = pagesAtBer(ber, 1, 3)
            val (n, nw) = pagesAtBer(ber, 2, 3)
            println("POCSAG at BER $ber: $o/900 pages whole ($ow to no one) before, $n/900 ($nw) now")
            assertTrue("ber=$ber whole $o -> $n", n >= o + if (ber >= 0.03) 30 else 10)
            // More transmissions read, so a few more misread: never more for each page read.
            assertTrue("ber=$ber wrong $ow -> $nw", nw.toDouble() / n <= ow.toDouble() / o * 1.15 + 0.002)
        }
    }

    /** The preamble running into the sync word never matches it one bit early or late, even with two wrong bits allowed. */
    @Test fun preambleNeverLocksTheSyncOffByAFewBits() {
        val bits = ArrayList<Boolean>()
        repeat(64) { bits += it % 2 == 0 }
        for (k in 31 downTo 0) bits += (Pocsag.SYNC ushr k) and 1 == 1
        for (phase in 0..1) {
            val b = if (phase == 0) bits else bits.drop(1)
            var reg = 0
            for (i in b.indices) {
                reg = (reg shl 1) or (if (b[i]) 1 else 0)
                if (i < 31 || i == b.size - 1) continue
                assertTrue("at $i", minOf(Integer.bitCount(reg xor Pocsag.SYNC), Integer.bitCount(reg.inv() xor Pocsag.SYNC)) > 4)
            }
        }
    }

    /** Pages read whole by the whole receiver (HackRF bytes, one channel, 1200 bit/s) at signal level [amp] in noise. */
    private fun receiverPagesWhole(amp: Double, trials: Int, seed: Int, clockGain: Double? = null): Pair<Int, Int> {
        val channel = PocsagNetworks.France.channelsHz[2]
        val texts = listOf("Intervention 12 rue des Lilas, 2e etage", "0612345678", "")
        val rnd = java.util.Random(seed.toLong())
        var whole = 0
        var wrong = 0
        repeat(trials) {
            val rx = ArrayList<PocsagMessage>()
            val receiver = PocsagReceiver(listOf(channel), PocsagReceiver.centre(listOf(channel))) { rx += it }
            clockGain?.let { receiver.setClockGain(it) }
            val rate = PocsagReceiver.SAMPLE_RATE.toDouble()
            val f = (channel - receiver.centerHz).toDouble() + 800.0
            val bits = transmission(pages)
            val spb = rate / 1200
            val lead = 100_000
            val n = (bits.size * spb).roundToInt() + 2 * lead
            val bytes = ByteArray(n * 2)
            var ph = rnd.nextDouble() * 2 * PI
            for (i in 0 until n) {
                val k = ((i - lead) / spb).toInt()
                val on = i >= lead && k < bits.size
                if (on) ph += 2 * PI * (f + if (bits[k]) 4500.0 else -4500.0) / rate
                val a = if (on) amp else 0.0
                bytes[2 * i] = (a * cos(ph) + rnd.nextGaussian() * 12).roundToInt().coerceIn(-127, 127).toByte()
                bytes[2 * i + 1] = (a * sin(ph) + rnd.nextGaussian() * 12).roundToInt().coerceIn(-127, 127).toByte()
            }
            var i = 0
            while (i < bytes.size) { val k = minOf(131072, bytes.size - i); receiver.feed(bytes.copyOfRange(i, i + k), k); i += k }
            for ((k, page) in pages.withIndex()) if (rx.any { it.ric == page.first && it.text == texts[k] && !it.flex }) whole++
            wrong += rx.count { m -> pages.none { it.first == m.ric } }
        }
        return whole to wrong
    }

    /**
     * Weak pages through the whole receiver: the clock pulled gently to each transition no longer slips, so pages read
     * whole where they did not, and the shifted codewords a slip left (pages to no one) are gone.
     */
    @Test fun gentleClockReadsWeakPages() {
        val (o, ow) = receiverPagesWhole(1.2, 25, 5, clockGain = 0.25)
        val (n, nw) = receiverPagesWhole(1.2, 25, 5)
        println("POCSAG receiver, weak pages: $o/75 whole and $ow to no one with the clock pulled by 0.25, $n/75 and $nw by 0.05")
        assertTrue("whole $o -> $n", n >= o + 25)
        assertTrue("to no one $ow -> $nw", nw * 3 <= ow)
    }

    /**
     * A scan of one weak pager (Gaussian noise, as the receiver tests): (carriers found, pages read whole). [busy]
     * carriers that are no pager (noise FM, voice-like, some 10 kHz wide) of amplitude [busyAmp] share the span, 50 kHz
     * apart, keyed up [lead] samples before the pager.
     */
    private fun scanWeak(
        amp: Double, minSnrDb: Float, seed: Int, noiseOnly: Boolean = false, seconds: Double = 0.0,
        busy: Int = 0, busyAmp: Double = 3.5, lead: Int = 0,
    ): Pair<List<Long>, Int> {
        val centre = 466_200_000L
        val f1 = 466_025_000L
        var now = 0L
        val rx = ArrayList<PocsagMessage>()
        var carriers = emptyList<com.allnetworktools.data.sdr.PagerCarrier>()
        val scanner = com.allnetworktools.data.sdr.PocsagScanner(centre, { rx += it }, { carriers = it }, clock = { now })
        scanner.minSnrDb = minSnrDb
        val rate = PocsagReceiver.SAMPLE_RATE.toDouble()
        val a = if (noiseOnly) emptyList() else transmission(pages).let { it + it + it }
        val spb = rate / 1200
        val n = if (noiseOnly) (seconds * rate).toInt() else (a.size * spb).roundToInt() + 40_000 + lead
        val rnd = java.util.Random(seed.toLong())
        var ph = 0.0
        val busyHz = DoubleArray(busy) { (466_075_000L + 50_000L * it - centre).toDouble() }
        val busyAmps = DoubleArray(busy) { busyAmp + if (it % 2 == 0) -0.5 else 0.5 }
        val busyDev = DoubleArray(busy)
        val busyPh = DoubleArray(busy)
        val chunk = 65_536
        val bytes = ByteArray(chunk * 2)
        var i = 0
        while (i < n) {
            val k = minOf(chunk, n - i)
            for (j in 0 until k) {
                val ia = ((i + j - lead) / spb).toInt()
                val on = i + j >= lead && ia < a.size
                if (on) ph += 2 * PI * ((f1 - centre) + if (a[ia]) 4500.0 else -4500.0) / rate
                val s = if (on) amp else 0.0
                var bi = 0.0
                var bq = 0.0
                for (c in 0 until busy) {
                    // Noise frequency modulation, low-passed to a few kHz of deviation.
                    busyDev[c] += (rnd.nextGaussian() * 40_000 - busyDev[c]) * 0.01
                    busyPh[c] += 2 * PI * (busyHz[c] + busyDev[c]) / rate
                    bi += busyAmps[c] * cos(busyPh[c]); bq += busyAmps[c] * sin(busyPh[c])
                }
                bytes[2 * j] = (s * cos(ph) + bi + rnd.nextGaussian() * 12).roundToInt().coerceIn(-127, 127).toByte()
                bytes[2 * j + 1] = (s * sin(ph) + bq + rnd.nextGaussian() * 12).roundToInt().coerceIn(-127, 127).toByte()
            }
            scanner.feed(bytes, 2 * k)
            now += k * 1000L / PocsagReceiver.SAMPLE_RATE
            i += k
        }
        now += 2_000
        scanner.feed(ByteArray(131072), 131072)
        val texts = listOf("Intervention 12 rue des Lilas, 2e etage", "0612345678")
        return carriers.map { it.hz } to rx.map { it.text }.toSet().count { it in texts }
    }

    /**
     * A weak pager on a scan: its two tones, seen apart, make one carrier on its channel (not two 4.5 kHz off it,
     * whose decoders heard nothing), and 6 dB over the floor finds it where 12 dB did not.
     */
    @Test fun scanFindsWeakPagers() {
        val (old, oldPages) = scanWeak(3.0, 12f, 3)
        val (now, pages) = scanWeak(3.0, com.allnetworktools.data.sdr.PocsagScanner.MIN_SNR_DB, 3)
        println("POCSAG scan, weak pager: $old ($oldPages pages) at 12 dB, $now ($pages pages) now")
        assertEquals(listOf(466_025_000L), now)
        assertEquals(2, pages)
        assertTrue(old.isEmpty())
    }

    /** Noise alone, 40 s of it: no carrier, even 2 dB under the threshold. */
    @Test fun scanOfNoiseFindsNothing() {
        val (c, _) = scanWeak(0.0, com.allnetworktools.data.sdr.PocsagScanner.MIN_SNR_DB - 2, 4, noiseOnly = true, seconds = 40.0)
        assertTrue(c.toString(), c.isEmpty())
    }

    /** One tone alone (a carrier, or half of a pager too weak to show both) is not a pager: none is listed. */
    @Test fun scanIgnoresALoneTone() {
        val db = FloatArray(1024) { -90f }
        db[300] = -60f
        db[301] = -66f
        assertEquals(emptyList<Long>(), com.allnetworktools.data.sdr.PocsagScanner.carriers(db, 466_000_000L))
        // Two such tones 9 kHz apart, the floor between them: one pager midway.
        val centre = 466_000_000L
        val bin = { hz: Long -> ((hz - centre) / (2_000_000.0 / 1024) + 512).roundToInt() }
        val db2 = FloatArray(1024) { -90f }
        db2[bin(466_300_000L - 4_500)] = -80f; db2[bin(466_300_000L - 4_500) - 1] = -83f
        db2[bin(466_300_000L + 4_500)] = -80f; db2[bin(466_300_000L + 4_500) + 1] = -83f
        assertEquals(listOf(466_300_000L), com.allnetworktools.data.sdr.PocsagScanner.carriers(db2, centre))
    }

    /**
     * A strong pager in a busy span: twelve weak carriers that are no pager, keyed up first, are over the threshold
     * too, more of them than there are decoders. They hold the decoders for a while, not for ever: the pager, much
     * stronger, takes one from the weakest, and a decoder just attached is not given up the next quarter of a second
     * to another carrier, so each keeps it long enough to read.
     */
    @Test fun scanReadsAPagerAmongManyCarriers() {
        for (busyAmp in listOf(3.5, 6.0)) for (lead in listOf(0, 1_000_000)) {
            val (c, pages) = scanWeak(20.0, com.allnetworktools.data.sdr.PocsagScanner.MIN_SNR_DB, 6, busy = 12, busyAmp = busyAmp, lead = lead)
            println("POCSAG scan, a pager among 12 carriers of amplitude $busyAmp (lead $lead): ${c.size} listed, $pages pages")
            assertTrue(c.toString(), 466_025_000L in c)
            assertEquals(2, pages)
        }
    }

    /** A spur near a weak pager's lower tone does not take that tone from its pair: the pager is found on its channel. */
    @Test fun scanPairsAPagersOwnTones() {
        val centre = 466_000_000L
        val bin = { hz: Long -> ((hz - centre) / (2_000_000.0 / 1024) + 512).roundToInt() }
        val lo = bin(466_300_000L - 4_500)
        val hi = bin(466_300_000L + 4_500)
        // A spur of the same power 7.8 kHz under the lower tone: the tones, 9.8 kHz apart, are the better pair.
        val db = FloatArray(1024) { -90f }
        db[lo] = -80f; db[hi] = -80f; db[lo - 4] = -80f
        assertEquals(listOf(466_300_000L), com.allnetworktools.data.sdr.PocsagScanner.carriers(db, centre))
        // A spur 20 dB stronger, as far under the lower tone as the upper one is over it: no tone of the pager.
        val db2 = FloatArray(1024) { -90f }
        db2[lo] = -80f; db2[hi] = -80f; db2[lo - (hi - lo)] = -60f
        assertEquals(listOf(466_300_000L), com.allnetworktools.data.sdr.PocsagScanner.carriers(db2, centre))
    }
}
