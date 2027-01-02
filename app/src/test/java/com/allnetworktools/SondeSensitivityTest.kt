package com.allnetworktools

import java.util.Random
import org.junit.Assert.assertTrue
import org.junit.Test

/** Radiosondes (RS41, M10, DFM) through the sonde tool's chain at the radio: how weak a signal still decodes. */
object SondeAir {
    fun chunks(iq: ByteArray, feed: (ByteArray, Int) -> Unit) {
        var i = 0
        while (i < iq.size) { val k = minOf(131_072, iq.size - i); feed(iq.copyOfRange(i, i + k), k); i += k }
    }
    fun rs41Frame(nb: Int): ByteArray {
        val R = com.allnetworktools.data.sdr.Rs41
        val f = ByteArray(R.STD_LEN)
        intArrayOf(0x86, 0x35, 0xf4, 0x40, 0x93, 0xdf, 0x1a, 0x60).forEachIndexed { i, b -> f[i] = b.toByte() }
        f[0x38] = 0x0F
        fun putBlock(pos: Int, id: Int, data: ByteArray): Int {
            f[pos] = id.toByte(); f[pos + 1] = data.size.toByte()
            data.copyInto(f, pos + 2)
            val crc = R.crc16(f, pos + 2, data.size)
            f[pos + 2 + data.size] = crc.toByte(); f[pos + 3 + data.size] = (crc shr 8).toByte()
            return pos + 4 + data.size
        }
        val status = ByteArray(40)
        status[0] = nb.toByte(); status[1] = (nb shr 8).toByte()
        "V3420117".toByteArray().copyInto(status, 2)
        status[10] = 29
        val p = putBlock(0x39, 0x79, status)
        val gps = ByteArray(21)
        fun put32(o: Int, v: Int) { for (k in 0 until 4) gps[o + k] = (v shr (8 * k)).toByte() }
        put32(0, 419_500_000); put32(4, 15_400_000); put32(8, 479_300_000)
        gps[18] = 9
        putBlock(p + 0x2C, 0x7B, gps)
        val buf = f.copyOf(R.EXT_LEN)
        for (w in 0..1) {
            val par = R.rsParity(IntArray(231) { buf[0x38 + 2 * it + w].toInt() and 0xFF })
            for (i in 0 until 24) f[0x08 + 24 * w + i] = par[i].toByte()
        }
        return f
    }
    fun rs41(ebN0: Double, count: Int, seed: Long = 4, offHz: Double = 1_300.0, baudErr: Double = 0.0, dev: Double = 2_400.0): Int {
        val rnd = Random(seed)
        val R = com.allnetworktools.data.sdr.Rs41
        val got = HashSet<Int>()
        val cb: (ByteArray) -> Unit = { f -> R.parse(f)?.let { if (it.lat != null && it.serial != null) got += it.frameNumber ?: -1 } }
        val demod = com.allnetworktools.data.sdr.Rs41Demodulator(50_000.0, cb)
        val d1 = com.allnetworktools.data.sdr.Decimator(4, 0.07, taps = 48)
        val d2 = com.allnetworktools.data.sdr.FloatDecimator(10, 0.032, 320)
        val aRe = FloatArray(32768); val aIm = FloatArray(32768)
        val bRe = FloatArray(4096); val bIm = FloatArray(4096)
        repeat(count) { k ->
            val f = rs41Frame(100 + k)
            val bits = ArrayList<Int>()
            repeat(80) { bits += it % 2 }
            for (i in f.indices) { val raw = (f[i].toInt() and 0xFF) xor R.MASK[i % 64]; for (b in 0 until 8) bits += (raw shr b) and 1 }
            repeat(40) { bits += it % 2 }
            val iq = Air.fsk(bits.toIntArray(), 2_000_000.0, 4_800.0 * (1 + baudErr), dev, 0.5, 500_000.0 + offHz, ebN0, rnd, lead = 4_000)
            chunks(iq) { b, n ->
                val m = d1.process(b, n, aRe, aIm, 0)
                demod.feed(bRe, bIm, d2.process(aRe, aIm, m, bRe, bIm))
            }
        }
        return (0 until count).count { 100 + it in got }
    }
    fun m10(ebN0: Double, count: Int, seed: Long = 7, dev: Double = 4_300.0, offHz: Double = 3_000.0, bt: Double = 1.8): Int {
        val rnd = Random(seed)
        val M = com.allnetworktools.data.sdr.Meteomodem
        val sent = ArrayList<List<Byte>>()
        val got = ArrayList<List<Byte>>()
        val demod = com.allnetworktools.data.sdr.MeteomodemDemodulator(100_000.0) { got += it.toList() }
        val d1 = com.allnetworktools.data.sdr.Decimator(4, 0.07, taps = 48)
        val d3 = com.allnetworktools.data.sdr.FloatDecimator(5, 0.05)
        val aRe = FloatArray(32768); val aIm = FloatArray(32768)
        val cRe = FloatArray(8192); val cIm = FloatArray(8192)
        repeat(count) {
            val f = ByteArray(M.M10_LEN)
            f[0] = 0x64; f[1] = 0x9F.toByte(); f[2] = 0x20
            for (i in 3 until f.size - 2) f[i] = rnd.nextInt(256).toByte()
            val cs = M.check(f, f.size - 2)
            f[f.size - 2] = (cs shr 8).toByte(); f[f.size - 1] = cs.toByte()
            sent += f.toList()
            val bits = ArrayList<Int>()
            repeat(48) { bits += 0 }
            for (b in f) for (i in 7 downTo 0) bits += (b.toInt() shr i) and 1
            repeat(16) { bits += 0 }
            val sym = ArrayList<Int>()
            var level = 1
            for (bit in bits) { val s1 = -level; val s2 = if (bit == 1) -s1 else s1; sym += (s1 + 1) / 2; sym += (s2 + 1) / 2; level = s2 }
            val iq = Air.fsk(sym.toIntArray(), 2_000_000.0, M.M10_BAUD * (1 + 5e-5), dev, bt, 500_000.0 + offHz, ebN0 - 3.0, rnd, lead = 4_000)
            chunks(iq) { b, n ->
                val m = d1.process(b, n, aRe, aIm, 0)
                val q = d3.process(aRe, aIm, m, cRe, cIm)
                demod.feed(cRe, cIm, q)
            }
        }
        return sent.count { it in got }
    }
    /** Returns blocks decoded right, blocks decoded wrong, of 3*count. */
    fun dfm(ebN0: Double, count: Int, seed: Long = 8, offHz: Double = 2_000.0, dev: Double = 2_400.0, bt: Double = 0.5): Pair<Int, Int> {
        val rnd = Random(seed)
        val D = com.allnetworktools.data.sdr.Dfm
        val sent = ArrayList<List<List<Int>>>()
        val got = ArrayList<IntArray>()
        val demod = com.allnetworktools.data.sdr.DfmDemodulator(50_000.0) { f -> got += f }
        val d1 = com.allnetworktools.data.sdr.Decimator(4, 0.07, taps = 48)
        val d2 = com.allnetworktools.data.sdr.FloatDecimator(10, 0.032, 320)
        val aRe = FloatArray(32768); val aIm = FloatArray(32768)
        val bRe = FloatArray(4096); val bIm = FloatArray(4096)
        repeat(count) { k ->
            val conf = intArrayOf(0xB, 0xC, rnd.nextInt(16), rnd.nextInt(16), rnd.nextInt(16), rnd.nextInt(16), k % 2)
            val a = IntArray(12) { rnd.nextInt(16) } + intArrayOf(k % 9)
            val b = IntArray(12) { rnd.nextInt(16) } + intArrayOf((k + 1) % 9)
            sent += listOf(D.nibbleBits(conf).toList(), D.nibbleBits(a).toList(), D.nibbleBits(b).toList())
            val chips = ArrayList<Int>()
            repeat(48) { chips += it % 2 }
            for (bit in D.frame(conf, a, b)) { if (bit == 1) { chips += 0; chips += 1 } else { chips += 1; chips += 0 } }
            repeat(8) { chips += it % 2 }
            val iq = Air.fsk(chips.toIntArray(), 2_000_000.0, D.BAUD * (1 + 2e-4), dev, bt, 500_000.0 + offHz, ebN0 - 3.0, rnd, lead = 4_000)
            chunks(iq) { buf, n ->
                val m = d1.process(buf, n, aRe, aIm, 0)
                val q = d2.process(aRe, aIm, m, bRe, bIm)
                demod.feed(bRe, bIm, q)
            }
        }
        demod.end()
        val all = sent.flatten().toSet()
        var right = 0; var wrong = 0
        for (f in got) {
            val (c, x, y) = D.blocks(f)
            for (blk in listOf(c, x, y)) if (blk != null) { if (blk.toList() in all) right++ else wrong++ }
        }
        return right to wrong
    }

    /** A DFM as it is on the air, its frames one behind another without a pause: blocks decoded right, and wrong, of 3*count. */
    fun dfmSteady(ebN0: Double, count: Int, offHz: Double, dev: Double = 3_000.0, seed: Long = 9): Pair<Int, Int> {
        val rnd = Random(seed)
        val D = com.allnetworktools.data.sdr.Dfm
        val sent = HashSet<List<Int>>()
        val got = ArrayList<List<Int>>()
        val chips = ArrayList<Int>()
        repeat(count) { k ->
            val conf = intArrayOf(0xB, 0xC, rnd.nextInt(16), rnd.nextInt(16), rnd.nextInt(16), rnd.nextInt(16), k % 2)
            val a = IntArray(12) { rnd.nextInt(16) } + intArrayOf(k % 9)
            val b = IntArray(12) { rnd.nextInt(16) } + intArrayOf((k + 1) % 9)
            for (x in listOf(conf, a, b)) sent += D.nibbleBits(x).toList()
            for (bit in D.frame(conf, a, b)) { chips += 1 - bit; chips += bit }
        }
        val demod = com.allnetworktools.data.sdr.DfmDemodulator(50_000.0) { f -> D.blocks(f).toList().forEach { if (it != null) got += it.toList() } }
        val d1 = com.allnetworktools.data.sdr.Decimator(4, 0.07, taps = 48)
        val d2 = com.allnetworktools.data.sdr.FloatDecimator(10, 0.032, 320)
        val aRe = FloatArray(32768); val aIm = FloatArray(32768)
        val bRe = FloatArray(4096); val bIm = FloatArray(4096)
        chunks(Air.fsk(chips.toIntArray(), 2_000_000.0, D.BAUD * (1 + 2e-5), dev, 0.5, 500_000.0 + offHz, ebN0 - 3.0, rnd, lead = 4_000)) { buf, n ->
            demod.feed(bRe, bIm, d2.process(aRe, aIm, d1.process(buf, n, aRe, aIm, 0), bRe, bIm))
        }
        demod.end()
        return got.count { it in sent } to got.count { it !in sent }
    }
}

class SondeSensitivityTest {
    /** RS41 with the sonde's bit clock 100 ppm off (the radio's error included): the bit clock is followed. */
    @Test fun rs41FollowsTheSondeClock() {
        val fast = SondeAir.rs41(9.5, 40, baudErr = 1e-4)
        val slow = SondeAir.rs41(9.5, 40, baudErr = -1e-4)
        // Before, read at the nominal rate: 14 of 40 (slow); the end of each frame had drifted a quarter of a bit.
        assertTrue("RS41 at 9.5 dB, clock 100 ppm fast: $fast of 40", fast >= 34)
        assertTrue("RS41 at 9.5 dB, clock 100 ppm slow: $slow of 40", slow >= 34)
    }

    /** RS41 in the tool's ±4.5 kHz channel: at 9.5 dB per bit 10 of 40 came through the ±6 kHz one (38 now). */
    @Test fun rs41NarrowChannel() {
        val n = SondeAir.rs41(9.5, 40)
        assertTrue("RS41 at 9.5 dB: $n of 40", n >= 34)
        // A sonde with a wider shift, 3 kHz off once the radio is tuned: 4 of 40 before.
        val wide = SondeAir.rs41(9.5, 40, dev = 2_800.0, offHz = 3_000.0)
        assertTrue("RS41 ±2.8 kHz at 9.5 dB: $wide of 40", wide >= 34)
        // And a narrower one: 2 of 40 before.
        val narrow = SondeAir.rs41(9.5, 40, dev = 2_000.0)
        assertTrue("RS41 ±2.0 kHz at 9.5 dB: $narrow of 40", narrow >= 28)
    }

    /** DFM in its ±4.5 kHz channel (±6 kHz before), at 8.5 dB per bit: blocks decoded of 180. */
    @Test fun dfmNarrowChannel() {
        // Before: 51 (and 9 wrong ones), 82, 50.
        val (wide, wideBad) = SondeAir.dfm(8.5, 60, dev = 3_000.0, offHz = 3_000.0)
        assertTrue("DFM ±3 kHz 3 kHz off at 8.5 dB: $wide blocks of 180 ($wideBad wrong)", wide >= 75 && wideBad <= 6)
        val (wider, _) = SondeAir.dfm(8.5, 60, dev = 3_500.0, offHz = -1_000.0)
        assertTrue("DFM ±3.5 kHz at 8.5 dB: $wider blocks of 180", wider >= 85)
        val (std, _) = SondeAir.dfm(8.5, 60)
        assertTrue("DFM ±2.4 kHz at 8.5 dB: $std blocks of 180", std >= 52)
    }

    /** M10 in its ±10 kHz channel (±12 kHz before), at 11 dB per bit: frames of 60. */
    @Test fun m10NarrowChannel() {
        // Before: 43, 32 and 12.
        val n = SondeAir.m10(11.0, 60)
        assertTrue("M10 at 11 dB: $n of 60", n >= 49)
        val wide = SondeAir.m10(11.0, 60, dev = 5_800.0, offHz = 6_000.0)
        assertTrue("M10 ±5.8 kHz 6 kHz off at 11 dB: $wide of 60", wide >= 33)
        val narrow = SondeAir.m10(11.0, 60, dev = 3_500.0)
        assertTrue("M10 ±3.5 kHz at 11 dB: $narrow of 60", narrow >= 18)
    }

    /** DFM code words decided on the soft values: more blocks, fewer wrong ones, of 180 at 8 dB per bit. */
    @Test fun dfmSoftDecisions() {
        // The hard decision (one wrong bit mended, two refused): 32 blocks and 5 wrong; 59 and 6.
        val (n, bad) = SondeAir.dfm(8.0, 60)
        // Soft values scaled by the bits around each (a fade after the header must not refuse every word): 39 and 3; 78 and 1.
        assertTrue("DFM at 8 dB: $n blocks of 180, $bad wrong", n >= 37 && bad <= 4)
        val (off, offBad) = SondeAir.dfm(8.0, 60, dev = 3_000.0, offHz = 3_000.0)
        assertTrue("DFM ±3 kHz 3 kHz off at 8 dB: $off blocks of 180, $offBad wrong", off >= 74 && offBad <= 4)
    }

    /** Two minutes of noise: no DFM block comes out of it. */
    @Test fun dfmNoiseDecodesNothing() {
        val rnd = Random(21)
        var blocks = 0
        val demod = com.allnetworktools.data.sdr.DfmDemodulator(50_000.0) { f ->
            val (c, a, b) = com.allnetworktools.data.sdr.Dfm.blocks(f)
            blocks += listOf(c, a, b).count { it != null }
        }
        val re = FloatArray(50_000)
        val im = FloatArray(50_000)
        repeat(120) {
            for (i in re.indices) { re[i] = rnd.nextGaussian().toFloat(); im[i] = rnd.nextGaussian().toFloat() }
            demod.feed(re, im, re.size)
        }
        assertTrue("$blocks blocks from noise", blocks == 0)
    }

    /**
     * RS41 read by following its phase, on tune and with the radio's crystal 20 ppm off: at 7.5 dB per bit, or 6 dB with the ±1.9 kHz
     * some sondes send, the discriminator behind a centred channel read none of 30 frames.
     */
    @Test fun rs41ByItsPhase() {
        val n = SondeAir.rs41(7.5, 15)
        assertTrue("RS41 at 7.5 dB: $n of 15", n >= 12)
        val off = SondeAir.rs41(7.5, 15, offHz = -8_000.0)
        assertTrue("RS41 at 7.5 dB, 8 kHz off: $off of 15", off >= 12)
        val small = SondeAir.rs41(6.0, 15, offHz = 8_000.0, dev = 1_900.0)
        assertTrue("RS41 ±1.9 kHz at 6 dB, 8 kHz off: $small of 15", small >= 12)
    }

    /** M10 read a whole level (two symbols) at a time, by its phase, at 9.8 dB per bit: 3 and, 8 kHz off, 4 of 30 before. */
    @Test fun m10ByItsPhase() {
        val n = SondeAir.m10(9.8, 30, dev = 4_800.0)
        assertTrue("M10 at 9.8 dB: $n of 30", n >= 20)
        val off = SondeAir.m10(9.8, 30, dev = 4_800.0, offHz = 8_000.0)
        assertTrue("M10 at 9.8 dB, 8 kHz off: $off of 30", off >= 20)
    }

    /** DFM read by its steady lines and its phase, at 5 dB per bit: not one block of 180 before, on tune or off. */
    @Test fun dfmByItsLines() {
        for (off in doubleArrayOf(0.0, 8_000.0)) {
            val (n, bad) = SondeAir.dfmSteady(5.0, 30, off)
            assertTrue("DFM at 5 dB, $off Hz off: $n blocks of 90, $bad wrong", n >= 54 && bad <= 1)
        }
    }

    /** Two minutes of noise, then strong signals of other kinds on the sondes' channel: nothing comes out of either. */
    @Test fun nothingOutOfNoiseNorOfOtherSignals() {
        val rnd = Random(33)
        var out = 0
        val rs41 = com.allnetworktools.data.sdr.Rs41Demodulator(50_000.0) { out++ }
        val dfm = com.allnetworktools.data.sdr.DfmDemodulator(50_000.0) { f -> out += com.allnetworktools.data.sdr.Dfm.blocks(f).toList().count { it != null } }
        val m10 = com.allnetworktools.data.sdr.MeteomodemDemodulator(100_000.0) { out++ }
        val re = FloatArray(50_000); val im = FloatArray(50_000)
        repeat(120) {
            for (i in re.indices) { re[i] = rnd.nextGaussian().toFloat(); im[i] = rnd.nextGaussian().toFloat() }
            rs41.feed(re, im, re.size); m10.feed(re, im, re.size)
        }
        assertTrue("$out from noise", out == 0)
        // Random bits at the rates and shifts of the three sondes and of a pager, 15 dB over the noise, 20 s at each channel's rate.
        for ((baud, dev) in listOf(4_800.0 to 2_400.0, 2_500.0 to 2_400.0, 9_600.0 to 4_800.0, 1_200.0 to 4_500.0)) {
            for (rate in doubleArrayOf(50_000.0, 100_000.0)) {
                var ph = 0.0; var bit = 0.0; var level = 1
                repeat((20 * rate / re.size).toInt()) {
                    for (i in re.indices) {
                        bit += baud / rate
                        if (bit >= 1) { bit -= 1; level = if (rnd.nextBoolean()) 1 else -1 }
                        ph += 2 * Math.PI * (level * dev + 1_000.0) / rate
                        re[i] = (Math.cos(ph) + 0.13 * rnd.nextGaussian()).toFloat(); im[i] = (Math.sin(ph) + 0.13 * rnd.nextGaussian()).toFloat()
                    }
                    if (rate < 60_000) { rs41.feed(re, im, re.size); dfm.feed(re, im, re.size) } else m10.feed(re, im, re.size)
                }
            }
            dfm.end()
            assertTrue("$out from random bits at $baud Bd", out == 0)
        }
    }

    /** Rows found wherever they fall on the ring of samples kept, its seam included, where the search stepped out of it. */
    @Test fun rowsOnTheSeamOfTheSamplesKept() {
        val rnd = Random(12)
        var found = 0
        val sync = com.allnetworktools.data.sdr.FarSync(50_000.0, 4_800.0, 0.5, doubleArrayOf(1.0), listOf(ByteArray(12) { rnd.nextInt(2).toByte() }), 12_000.0, 0.3f, 0.02, 14) { found++; 0 }
        val re = FloatArray(50_000); val im = FloatArray(50_000)
        repeat(40) {
            for (i in re.indices) { re[i] = rnd.nextGaussian().toFloat(); im[i] = rnd.nextGaussian().toFloat() }
            sync.feed(re, im, re.size)
        }
        assertTrue("$found rows tried", found > 2_000)
    }

    /** A false start, read as noise, with one block that checks by chance (one find in some ten thousand): not a frame, whose place it would take. */
    @Test fun rs41GarbageIsNoFrame() {
        val rnd = Random(3)
        val f = ByteArray(com.allnetworktools.data.sdr.Rs41.STD_LEN)
        var passed = 0
        // A block of no known kind, in a frame of noise, that checks.
        repeat(200) {
            rnd.nextBytes(f)
            f[0x38] = 0x0F; f[0x39] = 210.toByte(); f[0x3A] = 14
            val crc = com.allnetworktools.data.sdr.Rs41.crc16(f, 0x3B, 14)
            f[0x3B + 14] = crc.toByte(); f[0x3C + 14] = (crc shr 8).toByte()
            if (com.allnetworktools.data.sdr.Rs41.sound(f)) passed++
        }
        assertTrue("$passed of 200 taken for frames", passed == 0)
        assertTrue(com.allnetworktools.data.sdr.Rs41.sound(SondeAir.rs41Frame(7)))
    }
}
