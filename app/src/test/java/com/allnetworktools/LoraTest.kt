package com.allnetworktools

import com.allnetworktools.data.sdr.Decimator
import com.allnetworktools.data.sdr.LoraFrame
import com.allnetworktools.data.sdr.LoraPhy
import com.allnetworktools.data.sdr.LoraReceiver
import java.util.Random
import kotlin.math.roundToInt
import kotlin.math.sqrt
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LoraTest {
    /**
     * gr-lora_sdr's interleaver output for "ABC" at SF11, CR 4/5, CRC on; the modulated symbol is its inverse Gray
     * code plus one (gray_demap_impl.cc).
     */
    private val grLoraInterleaved = intArrayOf(0x55a, 0x2ec, 0xa0, 0xf0, 0x22, 0x584, 0x1e, 0x162, 0x23, 0x40f, 0x201, 0x303, 0x102)
    private val grLoraAbc = IntArray(grLoraInterleaved.size) { i ->
        val v = grLoraInterleaved[i]
        var g = v
        for (j in 1 until 11) g = g xor (v shr j)
        (g + 1) % 2048
    }

    @Test fun testTransmitterMatchesGrLoraSdr() {
        assertArrayEquals(grLoraAbc, LoraTx.symbols("ABC".toByteArray(), sf = 11, cr = 1))
    }

    @Test fun bitLayerDecodesGrLoraSdrSymbols() {
        val d = LoraPhy.decode(grLoraAbc.toList(), sf = 11, ldro = false)
        assertNotNull(d)
        assertEquals("ABC", d!!.payload.toString(Charsets.US_ASCII))
        assertTrue(d.crcOk)
        assertEquals(1, d.header.cr)
    }

    @Test fun bitLayerRoundTripsEveryCodingRateAndLdro() {
        val rnd = Random(3)
        for (sf in 7..12) for (cr in 1..4) for (ldro in listOf(false, true)) {
            val p = ByteArray(1 + rnd.nextInt(80)).also(rnd::nextBytes)
            val d = LoraPhy.decode(LoraTx.symbols(p, sf, cr, ldro = ldro).toList(), sf, ldro)
            assertNotNull("sf$sf cr$cr ldro$ldro", d)
            assertArrayEquals("sf$sf cr$cr ldro$ldro", p, d!!.payload)
            assertTrue(d.crcOk)
        }
    }

    private fun receive(
        payload: ByteArray, sf: Int = 11, bw: Double = 250_000.0, cr: Int = 1, ppm: Double = 0.0, extraCfoHz: Double = 0.0,
        delayChips: Double = 1234.37, snrDb: Double? = null, seed: Long = 1, centerHz: Double = 869.525e6, syncWord: Int = 0x2B,
        preamble: Int = 16,
    ): List<LoraFrame> {
        val ldro = LoraPhy.lowDataRate(sf, bw)
        val sym = LoraTx.symbols(payload, sf, cr, ldro = ldro)
        val cfo = ppm * 1e-6 * centerHz + extraCfoHz
        val (re, im) = LoraTx.waveform(sym, sf, bw, LoraReceiver.OS * bw, syncWord = syncWord, preamble = preamble, delayChips = delayChips, cfoHz = cfo, ppm = ppm)
        val rnd = Random(seed)
        val sigma = snrDb?.let { sqrt(Math.pow(10.0, -it / 10) / 2) } ?: 0.0
        val got = ArrayList<LoraFrame>()
        val rx = LoraReceiver(sf, bw, centerHz) { got += it }
        val fr = FloatArray(re.size) { (re[it] + sigma * rnd.nextGaussian()).toFloat() }
        val fi = FloatArray(im.size) { (im[it] + sigma * rnd.nextGaussian()).toFloat() }
        // Fed in USB-sized chunks, as the HackRF delivers them.
        var i = 0
        while (i < fr.size) {
            val k = minOf(16384, fr.size - i)
            rx.feed(fr.copyOfRange(i, i + k), fi.copyOfRange(i, i + k), k)
            i += k
        }
        return got
    }

    private val meshLike = ByteArray(60) { (it * 37 + 11).toByte() }

    @Test fun decodesCleanLongFast() {
        val f = receive(meshLike).single()
        assertTrue(f.crcOk)
        assertArrayEquals(meshLike, f.payload)
        assertEquals(0x2B, f.syncWord)
    }

    @Test fun decodesWithCrystalErrorsBothWays() {
        // ±20 ppm at 869 MHz is ±17 kHz, about ±143 bins at SF11/250 kHz, with the chip clock drifting accordingly.
        for (ppm in listOf(-20.0, -7.3, 4.1, 20.0)) {
            for (delay in listOf(0.0, 517.25, 1800.6)) {
                val f = receive(meshLike, ppm = ppm, delayChips = delay)
                assertEquals("ppm $ppm delay $delay", 1, f.size)
                assertTrue("ppm $ppm delay $delay", f[0].crcOk)
                assertEquals(ppm * 869.525, f[0].cfoHz, 60.0)
            }
        }
    }

    @Test fun decodesLongFrameWithDrift() {
        val p = ByteArray(230) { (it * 13).toByte() }
        val f = receive(p, ppm = 18.0).single()
        assertTrue(f.crcOk)
        assertArrayEquals(p, f.payload)
    }

    @Test fun decodesOtherPresets() {
        // ShortFast, MediumSlow, LongModerate (LDRO, CR 4/8), LongSlow (LDRO), ShortTurbo.
        for ((sf, bw, cr) in listOf(Triple(7, 250_000.0, 1), Triple(10, 250_000.0, 1), Triple(11, 125_000.0, 4), Triple(12, 125_000.0, 4), Triple(7, 500_000.0, 1))) {
            val f = receive(meshLike, sf = sf, bw = bw, cr = cr, ppm = -9.0)
            assertEquals("sf$sf bw$bw", 1, f.size)
            assertTrue("sf$sf bw$bw", f[0].crcOk)
        }
    }

    @Test fun decodesBelowTheNoise() {
        // −10 dB in the 500 kHz sampled band, i.e. about −7 dB in the LoRa channel: a weak but usual signal.
        var ok = 0
        for (seed in 1L..6L) if (receive(meshLike, ppm = 6.0, snrDb = -10.0, seed = seed).any { it.crcOk }) ok++
        assertEquals(6, ok)
    }

    @Test fun staysQuietOnNoise() {
        val rnd = Random(9)
        val got = ArrayList<LoraFrame>()
        val rx = LoraReceiver(11, 250_000.0, 869.525e6) { got += it }
        val k = 500_000
        repeat(6) { rx.feed(FloatArray(k) { rnd.nextGaussian().toFloat() }, FloatArray(k) { rnd.nextGaussian().toFloat() }, k) }
        assertTrue(got.isEmpty())
        assertEquals(0, rx.preambles)
    }

    @Test fun decodesThroughTheHackRfChain() {
        // 2 MS/s 8-bit I/Q with the channel 500 kHz above the tuned frequency, through the app's channel filter.
        val bw = 250_000.0
        val rate = 2_000_000.0
        val sym = LoraTx.symbols(meshLike, 11, 1)
        val (re, im) = LoraTx.waveform(sym, 11, bw, rate, delayChips = 777.7, cfoHz = 9_000.0, ppm = 9_000.0 / 869.525e6 * 1e6, mixHz = 500_000.0, amplitude = 40.0)
        val rnd = Random(5)
        val bytes = ByteArray(2 * re.size)
        for (i in re.indices) {
            bytes[2 * i] = (re[i] + 6 * rnd.nextGaussian()).roundToInt().coerceIn(-127, 127).toByte()
            bytes[2 * i + 1] = (im[i] + 6 * rnd.nextGaussian()).roundToInt().coerceIn(-127, 127).toByte()
        }
        val decim = (rate / (LoraReceiver.OS * bw)).toInt()
        val dec = Decimator(decim, 0.62 * bw / rate, taps = 24 * decim)
        val got = ArrayList<LoraFrame>()
        val rx = LoraReceiver(11, bw, 869.525e6) { got += it }
        val outRe = FloatArray(131072)
        val outIm = FloatArray(131072)
        var i = 0
        while (i < bytes.size) {
            val len = minOf(131072, bytes.size - i)
            val k = dec.process(bytes.copyOfRange(i, i + len), len, outRe, outIm, 0)
            rx.feed(outRe, outIm, k)
            i += len
        }
        assertEquals(1, got.size)
        assertTrue(got[0].crcOk)
        assertArrayEquals(meshLike, got[0].payload)
    }

    /** Frames with a good CRC and the right payload out of [trials] at [snrDb]; a wrong payload fails the test. */
    private fun goodAt(sf: Int, snrDb: Double, trials: Int): Int {
        var ok = 0
        for (seed in 1L..trials.toLong()) {
            val f = receive(meshLike, sf = sf, snrDb = snrDb, seed = seed, ppm = 3.0).filter { it.crcOk }
            f.forEach { assertArrayEquals(meshLike, it.payload) }
            if (f.isNotEmpty()) ok++
        }
        return ok
    }

    /**
     * Near the threshold, mending runner-up symbols wins frames whose payload CRC failed; never a wrong one. Soft
     * decisions now win most of those first, so mending is measured with them off. (At −10 dB, where this was measured
     * before the symbols were read through a centred low-pass, 28 of 30 now pass with nothing to mend.)
     */
    @Test fun softMendingWinsFramesNeverForgesOne() {
        LoraReceiver.softDecisions = false
        try {
            SoftGain.measure("LoRa SF7 -12 dB", 3) { goodAt(7, -12.0, 30) }
        } finally {
            LoraReceiver.softDecisions = true
        }
        // With soft decisions too, mending still never forges a frame.
        goodAt(7, -12.0, 30)
    }

    /** Good frames out of [trials] with soft decisions on and off, mending on. */
    private fun softGain(sf: Int, bw: Double, cr: Int, snrDb: Double, trials: Int): Pair<Int, Int> {
        LoraReceiver.softDecisions = false
        val hard = try { goodSpread(sf, bw, cr, snrDb, trials) } finally { LoraReceiver.softDecisions = true }
        val soft = goodSpread(sf, bw, cr, snrDb, trials)
        println("SOFT sf$sf cr$cr $snrDb dB: $hard hard, $soft soft of $trials")
        return hard to soft
    }

    /**
     * Soft decisions: each codeword chosen by maximum likelihood from the bit reliabilities that the dechirped spectrum
     * gives (max-log, non-coherent ln I₀ metric), as gr-lora_sdr's soft decoding does. CR 4/5, which hard decisions
     * cannot correct at all, gains most: SF7 at −12 dB goes from 11 to 16 frames of 30 (mending included).
     */
    @Test fun softDecisionsWinWeakFrames() {
        val (hard7, soft7) = softGain(7, 250_000.0, 1, -12.0, 30)
        assertTrue("SF7 CR4/5 $hard7 → $soft7", soft7 >= hard7 + 4)
        val (hard11, soft11) = softGain(11, 250_000.0, 1, -21.0, 30)
        assertTrue("SF11 CR4/5 $hard11 → $soft11", soft11 >= hard11)
    }

    /** Noise alone through a receiver that soft-decodes: no frame, no preamble. */
    @Test fun softDecisionsStayQuietOnNoise() {
        for (sf in listOf(7, 12)) {
            val rnd = Random(40L + sf)
            val got = ArrayList<LoraFrame>()
            val rx = LoraReceiver(sf, 125_000.0, 869.525e6) { got += it }
            val k = 400_000
            repeat(5) { rx.feed(FloatArray(k) { rnd.nextGaussian().toFloat() }, FloatArray(k) { rnd.nextGaussian().toFloat() }, k) }
            assertTrue(got.none { it.crcOk })
            assertEquals(0, rx.framesSoft)
        }
    }

    /** The start of frame found on two agreeing downchirps: at -8.5 dB (−5.5 dB in the channel) nearly every frame. */
    @Test fun weakFramesStillSynchronise() {
        assertTrue(goodAt(7, -8.5, 30) >= 25)
    }

    /** Bins of [sym] with data bit 0 of payload nibble [t] flipped (SF7, CR 4/5, no LDRO: 7 nibbles per 5-symbol block). */
    private fun flipNibbleBit0(sym: IntArray, t: Int): IntArray {
        val sf = 7
        val n = 1 shl sf
        val out = sym.copyOf()
        val i = 8 + 5 * (t / 7) // column 0 of the block: the codeword's first bit, the nibble's bit 0
        val r = t % 7
        val j = Math.floorMod(0 - r - 1, sf)
        val v = LoraPhy.binToValue(out[i], sf, reduced = false) xor (1 shl (sf - 1 - j))
        var g = v
        for (k in 1 until sf) g = g xor (v shr k)
        out[i] = Math.floorMod(g + 1, n)
        return out
    }

    /**
     * LoRa's CRC is XORed with the last two payload bytes: the same error in the last byte and in the CRC goes unseen.
     * The Hamming parity sees both, so such a frame is refused; seen at SF7 −9 dB about once in 300 frames before.
     */
    @Test fun crcBlindSpotIsNotTakenForAGoodFrame() {
        val p = ByteArray(20) { (it * 29 + 3).toByte() }
        val sym = LoraTx.symbols(p, 7, 1)
        val len = p.size
        // p[n-1] low nibble (2·len − 2) and the CRC's low nibble (2·len).
        val forged = flipNibbleBit0(flipNibbleBit0(sym, 2 * len - 2), 2 * len)
        val d = LoraPhy.decode(forged.toList(), 7, ldro = false)!!
        assertEquals((p[len - 1].toInt() xor 1).toByte(), d.payload[len - 1])
        // The raw CRC matches: the forgery is real.
        val crcField = LoraPhy.payloadCrc(p) xor 1
        assertEquals(crcField, LoraPhy.payloadCrc(d.payload))
        assertFalse(d.crcOk)
        // A single seen error in the CRC alone is not that pattern: still refused by the CRC itself, not by the guard.
        val one = LoraPhy.decode(flipNibbleBit0(sym, 2 * len).toList(), 7, ldro = false)!!
        assertFalse(one.crcOk)
        // And a frame read cleanly passes.
        assertTrue(LoraPhy.decode(sym.toList(), 7, ldro = false)!!.crcOk)
    }

    @Test fun hammingEncoderInvertsTheDecoder() {
        for (cr in 1..4) for (x in 0 until 16) {
            val cw = LoraPhy.hammingEncode(x, cr)
            assertEquals(x, LoraPhy.hammingDecode(cw, cr))
            assertTrue(LoraPhy.hammingClean(cw, x, cr))
        }
    }

    /** Good frames out of [trials], the crystal error, delay and noise changing with the seed; a wrong frame fails. */
    private fun goodSpread(sf: Int, bw: Double, cr: Int, snrDb: Double, trials: Int): Int {
        var ok = 0
        for (seed in 1L..trials.toLong()) {
            val ppm = -10.0 + seed * 0.93
            val f = receive(meshLike, sf = sf, bw = bw, cr = cr, ppm = ppm, delayChips = 1234.37 + seed * 17.3, snrDb = snrDb, seed = seed)
                .filter { it.crcOk }
            f.forEach { assertArrayEquals(meshLike, it.payload) }
            if (f.isNotEmpty()) ok++
        }
        return ok
    }

    /**
     * At high spreading factors the start of frame was what failed first: one of the two downchirps peaking below
     * the noise. Judged as a pair (and added up when neither stands out alone), SF11 at −19 dB went from 23 to 30
     * frames out of 30, SF12 (LongSlow) at −22.5 dB from 18 to 27.
     */
    @Test fun weakHighSpreadingFactorsFindTheirStartOfFrame() {
        val sf11 = goodSpread(11, 250_000.0, 1, -19.0, 30)
        val sf12 = goodSpread(12, 125_000.0, 4, -22.5, 30)
        println("SFD SF11 -19 dB: $sf11/30, SF12 -22.5 dB: $sf12/30")
        assertTrue("SF11 $sf11", sf11 >= 28)
        assertTrue("SF12 $sf12", sf12 >= 25)
    }

    /**
     * The added-up pair threshold: two spectra of pure noise pass it about as often as asked, no more: one slot in 10³ in
     * the receiver, and as solved for one in 10⁵.
     */
    @Test fun downchirpPairThresholdHoldsOnNoise() {
        val rnd = Random(21)
        for (sf in listOf(7, 9)) {
            val n = 1 shl sf
            val t = LoraReceiver.sfdPairThreshold(n, 1e-5)
            val used = LoraReceiver.sfdPairThreshold(n)
            var pass = 0
            var passUsed = 0
            val trials = 200_000 shr (sf - 7)
            val prev = DoubleArray(n)
            val cur = DoubleArray(n)
            repeat(trials) {
                for (k in 0 until n) { prev[k] = -kotlin.math.ln(1 - rnd.nextDouble()); cur[k] = -kotlin.math.ln(1 - rnd.nextDouble()) }
                var best = -1.0
                var sum = 0.0
                for (k in 0 until n) {
                    val s = cur[k] + maxOf(prev[k], prev[(k + 1) and (n - 1)], prev[(k - 1) and (n - 1)])
                    sum += s
                    if (s > best) best = s
                }
                if (best / ((sum - best) / (n - 1)) > t) pass++
                if (best / ((sum - best) / (n - 1)) > used) passUsed++
            }
            assertTrue("sf$sf: $passUsed of $trials", passUsed <= 1.3e-3 * trials)
            // 10⁻⁵ expected: 2 out of 200 000 at SF7.
            assertTrue("sf$sf: $pass of $trials", pass <= 8)
        }
    }

    /** A preamble with no start of frame after it (only noise): the search gives up, nothing is decoded. */
    @Test fun preambleWithoutDownchirpsGivesNoFrame() {
        val sf = 11
        val bw = 250_000.0
        for (seed in 1L..6L) {
            val sym = LoraTx.symbols(meshLike, sf, 1)
            val (re, im) = LoraTx.waveform(sym, sf, bw, LoraReceiver.OS * bw, delayChips = 900.0 + seed * 31, ppm = 4.0, cfoHz = 4.0 * 869.525)
            val n = 1 shl sf
            // Silence from the end of the sync word on.
            val cut = ((900.0 + seed * 31 + 18 * n) * LoraReceiver.OS).toInt()
            val rnd = Random(seed)
            val sigma = sqrt(Math.pow(10.0, 12.0 / 10) / 2) // −12 dB
            val fr = FloatArray(re.size) { ((if (it < cut) re[it] else 0.0) + sigma * rnd.nextGaussian()).toFloat() }
            val fi = FloatArray(im.size) { ((if (it < cut) im[it] else 0.0) + sigma * rnd.nextGaussian()).toFloat() }
            val got = ArrayList<LoraFrame>()
            val rx = LoraReceiver(sf, bw, 869.525e6) { got += it }
            rx.feed(fr, fi, fr.size)
            assertTrue("seed $seed", got.isEmpty())
            assertEquals("seed $seed", rx.preambles, rx.sfdLost)
            assertTrue("seed $seed", rx.preambles >= 1)
        }
    }

    /**
     * MeshCore and Meshtastic trackers drop a frame whose sync word reads wrong, CRC or not. The sync symbols are read
     * among their 16 possible bins only, and again a slot off when the header was found a slot off: of the frames
     * with a good CRC here (SF7, SF9, SF11 near their limit, two sync words), 7 of 92 had a wrong sync word before, 2 now.
     */
    @Test fun weakFramesKeepTheirSyncWord() {
        var good = 0
        var wrong = 0
        for ((sf, snr) in listOf(7 to -10.0, 9 to -15.0, 11 to -20.0)) for (sw in listOf(0x2B, 0x12)) for (seed in 1L..20L) {
            val ppm = -10.0 + seed * 0.93
            for (f in receive(meshLike, sf = sf, ppm = ppm, delayChips = 1234.37 + seed * 17.3, snrDb = snr, seed = seed, syncWord = sw)) {
                if (!f.crcOk) continue
                assertArrayEquals(meshLike, f.payload)
                if (f.syncWord == sw) good++ else wrong++
            }
        }
        println("SYNC $good right, $wrong wrong")
        assertTrue("$good right, $wrong wrong", wrong <= good / 30)
    }

    /**
     * LoRaWAN sends 8 preamble symbols: too few at low SNR for five windows in a row to peak on their own. The last
     * four windows' spectra added up find the preamble there: SF12 at −23.5 dB went from 17 to 22 frames of 30.
     */
    @Test fun shortPreamblesAreFoundOnFourWindowsAddedUp() {
        var ok = 0
        for (seed in 1L..30L) {
            val ppm = -10.0 + seed * 0.63
            val f = receive(meshLike, sf = 12, bw = 125_000.0, cr = 1, ppm = ppm, delayChips = 1234.37 + seed * 17.3, snrDb = -23.5, seed = seed, preamble = 8)
                .filter { it.crcOk }
            f.forEach { assertArrayEquals(meshLike, it.payload) }
            if (f.isNotEmpty()) ok++
        }
        println("ACC SF12 8-symbol preamble -23.5 dB: $ok/30")
        assertTrue("$ok", ok >= 19)
    }

    /** The added-up threshold: four spectra of pure noise pass it, in the four ways a window is read, about once in 10⁶ windows. */
    @Test fun accumulatedThresholdHoldsOnNoise() {
        val rnd = Random(33)
        val n = 128
        val t = LoraReceiver.accumulatedThreshold(n)
        var pass = 0
        val trials = 400_000
        val sum = DoubleArray(n)
        repeat(trials) {
            java.util.Arrays.fill(sum, 0.0)
            repeat(4) { for (k in 0 until n) sum[k] += -kotlin.math.ln(1 - rnd.nextDouble()) }
            var best = 0.0
            var tot = 0.0
            for (k in 0 until n) { tot += sum[k]; if (sum[k] > best) best = sum[k] }
            if (best / ((tot - best) / (n - 1)) > t) pass++
        }
        // 2.5·10⁻⁷ for each way expected: 0.1 out of 400 000.
        assertTrue("$pass of $trials", pass <= 1)
    }

    /** Long stretches of noise at SF7 (31 000 windows): no preamble is ever found. */
    @Test fun noPreambleInLongNoise() {
        val rnd = Random(77)
        val got = ArrayList<LoraFrame>()
        val rx = LoraReceiver(7, 250_000.0, 869.525e6) { got += it }
        val k = 500_000
        repeat(16) { rx.feed(FloatArray(k) { rnd.nextGaussian().toFloat() }, FloatArray(k) { rnd.nextGaussian().toFloat() }, k) }
        assertEquals(0, rx.preambles)
        assertTrue(got.isEmpty())
    }

    /**
     * A frame's payload alone (heard after a header failure, or joined late): strong data symbols, each on its own bin,
     * are no preamble. One strong window alone must not carry the four windows' sum over its threshold.
     */
    @Test fun payloadSymbolsAreNoPreamble() {
        for (seed in 1..3) for ((sf, bw) in listOf(7 to 250_000.0, 11 to 250_000.0, 12 to 125_000.0)) for (snrDb in listOf(20.0, 0.0, -5.0)) {
            val payload = ByteArray(200) { (it * 53 + 7 * seed).toByte() }
            val ldro = LoraPhy.lowDataRate(sf, bw)
            val n = 1 shl sf
            val sym = LoraTx.symbols(payload, sf, 1, ldro = ldro)
            val delay = 1234.37 + seed * 41.3
            val ppm = -6.0 + 4 * seed
            val (re, im) = LoraTx.waveform(sym, sf, bw, LoraReceiver.OS * bw, delayChips = delay, ppm = ppm, cfoHz = ppm * 1e-6 * 869.525e6)
            // Preamble, sync word and downchirps cut off: only the payload (and the tail of silence) is fed.
            val from = ((delay + (16 + 4.25) * n) * LoraReceiver.OS).toInt() + 3
            val rnd = Random(seed * 1000L + sf * 100L + snrDb.toLong())
            val sigma = sqrt(Math.pow(10.0, -snrDb / 10) / 2)
            val fr = FloatArray(re.size - from) { (re[from + it] + sigma * rnd.nextGaussian()).toFloat() }
            val fi = FloatArray(im.size - from) { (im[from + it] + sigma * rnd.nextGaussian()).toFloat() }
            val got = ArrayList<LoraFrame>()
            val rx = LoraReceiver(sf, bw, 869.525e6) { got += it }
            var i = 0
            while (i < fr.size) { val k = minOf(16384, fr.size - i); rx.feed(fr.copyOfRange(i, i + k), fi.copyOfRange(i, i + k), k); i += k }
            println("PAYLOAD ONLY seed $seed SF$sf ${snrDb} dB: ${sym.size} symbols, ${rx.preambles} preambles, ${rx.sfdLost} sfdLost")
            assertEquals("seed $seed SF$sf $snrDb dB", 0, rx.preambles)
            assertTrue(got.isEmpty())
        }
    }
}
