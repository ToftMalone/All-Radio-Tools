package com.allnetworktools

import com.allnetworktools.data.sdr.AmbeDecoder
import com.allnetworktools.data.sdr.Dmr
import com.allnetworktools.data.sdr.Dpmr
import com.allnetworktools.data.sdr.Pmr446
import com.allnetworktools.data.sdr.Pmr446Receiver
import com.allnetworktools.data.sdr.PmrEvent
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.random.Random
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** DMR446, dPMR446 and an analogue walkie-talkie at once in one capture of the band. */
class Pmr446Test {
    private val lc = Dmr.Lc(0, 0, 0x00, 9, 2_081_234)

    @Test
    fun dmrCodes() {
        for (v in listOf(0, 0x5A, 0xFF)) assertEquals((v shr 4) to (v and 15), Dmr.slotType((v shl 12) or Dmr.golayParity(v)))
        assertEquals(1 to 1, Dmr.slotType(((0x11 shl 12) or Dmr.golayParity(0x11)) xor 0b1000_0000_0100_0000_0001))
        val info = Dmr.lcInfo(lc, false)
        val tx = Dmr.bptcEncode(info)
        // Three errors in different rows and columns of the product code (two in one column could defeat it).
        for (i in listOf(3, 6, 118)) tx[i] = tx[i] xor 1
        val back = Dmr.bptcDecode(tx)
        assertNotNull(back)
        assertEquals(lc, Dmr.lcDecode(back!!, false))
        // One octet hit: Reed-Solomon puts it back.
        val hit = info.copyOf().also { for (i in 40 until 48) it[i] = it[i] xor 1 }
        assertEquals(lc, Dmr.lcDecode(hit, false))
        val burst = Dmr.dataBurst(1, 1, tx, 3)
        val r = Dmr.readData(burst) as Dmr.Burst.Header
        assertEquals(1, r.cc)
        assertEquals(2_081_234, r.lc.src)
        assertEquals(9, r.lc.dst)
        assertTrue(r.lc.group)
    }

    @Test
    fun dpmrCodes() {
        val h = Dpmr.Header(0, 1, 12_345, 0, 1)
        val air = Dpmr.blockEncode(Dpmr.headerBits(h), 10)
        air[17] = air[17] xor 1
        assertEquals(h, Dpmr.headerParse(Dpmr.blockDecode(air, 10)!!))
        // Table 7.1: data X7 alone gives the parity 1110, X0 alone 0011; the scrambler (DSD-FME's) opens 111111111000001111011111.
        val pn = Dpmr.pn9(24)
        assertEquals("111111111000001111011111", pn.joinToString(""))
        fun word(byte: Int) = Dpmr.blockEncode(IntArray(8) { (byte shr (7 - it)) and 1 }, 1).mapIndexed { i, x -> x xor pn[i] }.joinToString("")
        assertEquals("100000001110", word(0x80))
        assertEquals("000000010011", word(0x01))
        // The end frame: 17 bits and a CRC-7, three words sent twice; a bit wrong in each copy still decodes.
        val end = Dpmr.End(1, true, 3, 17)
        val ea = Dpmr.endEncode(end)
        assertEquals(72, ea.size)
        ea[5] = ea[5] xor 1; ea[40] = ea[40] xor 1
        assertEquals(end, Dpmr.endDecode(ea))
        assertEquals(12, Dpmr.FS3.size)
        val cc = Dpmr.ccSymbols(37)
        assertEquals(37, Dpmr.ccDecode(FloatArray(12) { cc[it].toFloat() }, 0))
    }

    /** Frequency (Hz) of each sample at 2 MS/s for a 4FSK symbol stream, smoothed a little. */
    private fun fsk(symbols: IntArray, symRate: Double, unit: Double, rate: Double): DoubleArray {
        val sps = rate / symRate
        val n = (symbols.size * sps).roundToInt()
        val f = DoubleArray(n) { symbols[minOf(symbols.size - 1, (it / sps).toInt())] * unit }
        val w = (sps / 3).roundToInt()
        var acc = 0.0
        return DoubleArray(n) { i -> acc += f[i] - (if (i >= w) f[i - w] else 0.0); acc / minOf(i + 1, w) }
    }

    private fun symbolsOf(bits: IntArray) = IntArray(bits.size / 2) { Dmr.dibitToSymbol((bits[2 * it] shl 1) or bits[2 * it + 1]) }

    @Test
    fun hearsTheBand() {
        val rate = 2_000_000.0
        val total = (rate * 3.0).toInt()
        val rnd = Random(6)
        // DMR446 channel 1 (446.10625 MHz): voice headers, then terminators.
        val header = symbolsOf(Dmr.dataBurst(1, 1, Dmr.bptcEncode(Dmr.lcInfo(lc, false)), 3))
        val term = symbolsOf(Dmr.dataBurst(1, 2, Dmr.bptcEncode(Dmr.lcInfo(lc, true)), 3))
        val dmrSyms = IntArray(0).let { var a = it; repeat(12) { a += header }; repeat(6) { a += term }; a }
        val dmrF = fsk(dmrSyms, 4800.0, 648.0, rate)
        // dPMR446 channel 5: preamble, header frame with colour code 21, end frame.
        val h = Dpmr.Header(0, 0xFFFFFF, 4_711, 0, 0)
        val pre = IntArray(72) { if (it % 2 == 0) 3 else -3 }
        val hdr = Dpmr.FS1 + symbolsOf(Dpmr.blockEncode(Dpmr.headerBits(h), 10)) + Dpmr.ccSymbols(21) + symbolsOf(Dpmr.blockEncode(Dpmr.headerBits(h), 10))
        val end = Dpmr.FS3 + symbolsOf(Dpmr.endEncode(Dpmr.End(0, false, 0, 0)))
        val dpmrSyms = pre + hdr + IntArray(480) { rnd.nextInt(4).let { d -> Dmr.dibitToSymbol(d) } } + end
        val dpmrF = fsk(dpmrSyms, 2400.0, 350.0, rate)
        val out = ByteArray(2 * total)
        var p1 = 0.0; var p2 = 0.0; var p3 = 0.0
        val s1 = (rate * 0.4).toInt()
        val s2 = (rate * 0.9).toInt()
        val o1 = Pmr446.analogueHz(9) - Pmr446.CENTRE_HZ + 500_000.0
        val o2 = Pmr446.dpmrHz(5) - Pmr446.CENTRE_HZ + 500_000.0
        val o3 = Pmr446.analogueHz(3) - Pmr446.CENTRE_HZ + 500_000.0
        for (i in 0 until total) {
            var re = 0.0; var im = 0.0
            if (i in s1 until s1 + dmrF.size) { p1 += 2 * PI * (o1 + 300 + dmrF[i - s1]) / rate; re += cos(p1); im += sin(p1) }
            if (i in s2 until s2 + dpmrF.size) { p2 += 2 * PI * (o2 - 200 + dpmrF[i - s2]) / rate; re += cos(p2); im += sin(p2) }
            // Analogue channel 3 all along: a 1 kHz tone at 2 kHz deviation and CTCSS 88.5 Hz at 400 Hz.
            val tt = i / rate
            p3 += 2 * PI * (o3 + 2000 * sin(2 * PI * 1000 * tt) + 400 * sin(2 * PI * 88.5 * tt)) / rate
            re += cos(p3); im += sin(p3)
            out[2 * i] = (re * 30 + (rnd.nextDouble() - 0.5) * 10).roundToInt().toByte()
            out[2 * i + 1] = (im * 30 + (rnd.nextDouble() - 0.5) * 10).roundToInt().toByte()
        }
        val events = ArrayList<PmrEvent>()
        val rx = Pmr446Receiver { events += it }
        var o = 0
        while (o < out.size) { val k = minOf(131072, out.size - o); rx.feed(out.copyOfRange(o, o + k), k); o += k }
        val headers = events.filterIsInstance<PmrEvent.Dmr>().map { it.burst }.filterIsInstance<Dmr.Burst.Header>()
        assertTrue(headers.isNotEmpty())
        assertTrue(headers.all { it.lc == lc && it.cc == 1 })
        assertTrue(events.filterIsInstance<PmrEvent.Dmr>().any { it.burst is Dmr.Burst.Terminator && it.hz == Pmr446.analogueHz(9) })
        val dh = events.filterIsInstance<PmrEvent.DpmrHeader>()
        assertTrue(dh.isNotEmpty())
        assertEquals(21, dh[0].cc)
        assertEquals(4_711, dh[0].header.own)
        assertEquals(Pmr446.dpmrHz(5), dh[0].hz)
        assertTrue(events.filterIsInstance<PmrEvent.DpmrEnd>().any { it.hz == Pmr446.dpmrHz(5) && it.end.type == 0 })
        val ch3 = rx.chains[Pmr446.analogueHz(3)]
        assertNotNull(ch3)
        assertEquals(88.5, ch3!!.ctcss()!!, 0.01)
    }

    /** Bits of [n] AMBE+2 frames with pitch, voicing and gain changing from frame to frame. */
    private fun voiceFrames(n: Int, rnd: Random) = List(n) { AmbeFrames.frame(AmbeFrames.params(20 + rnd.nextInt(80), rnd.nextInt(8), 10 + rnd.nextInt(30), rnd)) }

    private fun reference(frames: List<IntArray>): List<FloatArray> {
        val dec = AmbeDecoder()
        return frames.map { f -> FloatArray(160).also { dec.decode(f, 0, it) } }
    }

    private fun bitsOf(v: Long, n: Int) = IntArray(n) { ((v shr (n - 1 - it)) and 1).toInt() }

    @Test
    fun decodesDigitalVoice() {
        val rate = 2_000_000.0
        val total = (rate * 2.4).toInt()
        val rnd = Random(9)
        fun noise(n: Int) = IntArray(n) { Dmr.dibitToSymbol(rnd.nextInt(4)) }
        // DMR446 channel 9: two voice headers, three superframes of six voice bursts (A with the voice sync, B to F
        // with embedded signalling), a terminator; one burst every 60 ms, the other slot idle.
        val dmrVoice = voiceFrames(54, rnd)
        val header = symbolsOf(Dmr.dataBurst(1, 1, Dmr.bptcEncode(Dmr.lcInfo(lc, false)), 3))
        val term = symbolsOf(Dmr.dataBurst(1, 2, Dmr.bptcEncode(Dmr.lcInfo(lc, true)), 3))
        var dmrSyms = IntArray(0)
        repeat(2) { dmrSyms += noise(12) + header + noise(144) }
        for (b in 0 until 18) {
            val vs = dmrVoice[3 * b] + dmrVoice[3 * b + 1] + dmrVoice[3 * b + 2]
            val centre = if (b % 6 == 0) bitsOf(Dmr.SYNC[0], 48) else IntArray(48) { rnd.nextInt(2) }
            dmrSyms += noise(12) + symbolsOf(vs.copyOfRange(0, 108) + centre + vs.copyOfRange(108, 216)) + noise(144)
        }
        dmrSyms += noise(12) + term + noise(144)
        val dmrF = fsk(dmrSyms, 4800.0, 648.0, rate)
        // dPMR446 channel 5: header, eight payload frames (sync FS2 or the colour code, control channel, four voice
        // frames scrambled), end.
        val dpmrVoice = voiceFrames(32, rnd)
        val h = Dpmr.Header(0, 0xFFFFFF, 4_711, 0, 0)
        val pre = IntArray(72) { if (it % 2 == 0) 3 else -3 }
        var dpmrSyms = pre + Dpmr.FS1 + symbolsOf(Dpmr.blockEncode(Dpmr.headerBits(h), 10)) + Dpmr.ccSymbols(21) + symbolsOf(Dpmr.blockEncode(Dpmr.headerBits(h), 10))
        for (k in 0 until 8) {
            // The voice frames go out as they are: TS 102 490 table 5.1a scrambles the control channel only.
            val tch = dpmrVoice[4 * k] + dpmrVoice[4 * k + 1] + dpmrVoice[4 * k + 2] + dpmrVoice[4 * k + 3]
            dpmrSyms += (if (k % 2 == 0) Dpmr.FS2 else Dpmr.ccSymbols(21)) + symbolsOf(Dpmr.blockEncode(Dpmr.cchBits(k % 4, 4_711 shr 12, 0, 1), 6)) + symbolsOf(tch)
        }
        dpmrSyms += Dpmr.FS3 + symbolsOf(Dpmr.endEncode(Dpmr.End(0, false, 0, 0))) + noise(60)
        val dpmrF = fsk(dpmrSyms, 2400.0, 350.0, rate)
        val out = ByteArray(2 * total)
        var p1 = 0.0; var p2 = 0.0
        val s1 = (rate * 0.3).toInt()
        val s2 = (rate * 1.0).toInt()
        val o1 = Pmr446.analogueHz(9) - Pmr446.CENTRE_HZ + 500_000.0
        val o2 = Pmr446.dpmrHz(5) - Pmr446.CENTRE_HZ + 500_000.0
        for (i in 0 until total) {
            var re = 0.0; var im = 0.0
            if (i in s1 until s1 + dmrF.size) { p1 += 2 * PI * (o1 + 300 + dmrF[i - s1]) / rate; re += cos(p1); im += sin(p1) }
            if (i in s2 until s2 + dpmrF.size) { p2 += 2 * PI * (o2 - 200 + dpmrF[i - s2]) / rate; re += cos(p2); im += sin(p2) }
            out[2 * i] = (re * 30 + (rnd.nextDouble() - 0.5) * 10).roundToInt().toByte()
            out[2 * i + 1] = (im * 30 + (rnd.nextDouble() - 0.5) * 10).roundToInt().toByte()
        }
        val events = ArrayList<PmrEvent>()
        val rx = Pmr446Receiver { events += it }
        var o = 0
        while (o < out.size) { val k = minOf(131072, out.size - o); rx.feed(out.copyOfRange(o, o + k), k); o += k }
        // Every frame read and decoded in order: the same sound as the frames decoded straight from their bits.
        val dmrGot = events.filterIsInstance<PmrEvent.Voice>().filter { it.hz == Pmr446.analogueHz(9) }.map { it.pcm }
        assertEquals(54, dmrGot.size)
        reference(dmrVoice).forEachIndexed { i, want -> assertArrayEquals("DMR frame $i", want, dmrGot[i], 0f) }
        val dpmrGot = events.filterIsInstance<PmrEvent.Voice>().filter { it.hz == Pmr446.dpmrHz(5) }.map { it.pcm }
        assertTrue("dPMR frames ${dpmrGot.size}", dpmrGot.size >= 32)
        reference(dpmrVoice).forEachIndexed { i, want -> assertArrayEquals("dPMR frame $i", want, dpmrGot[i], 0f) }
        assertTrue(dmrGot.any { p -> p.any { kotlin.math.abs(it) > 0.01f } })
    }

    /** Issue #20: the Listen tool's DMR/dPMR mode plays the AMBE voice of a call on any frequency. */
    @Test
    fun listenPlaysDigitalVoice() {
        val rate = 2_000_000.0
        val total = (rate * 1.6).toInt()
        val rnd = Random(12)
        fun noise(n: Int) = IntArray(n) { Dmr.dibitToSymbol(rnd.nextInt(4)) }
        val voice = voiceFrames(36, rnd)
        val header = symbolsOf(Dmr.dataBurst(1, 1, Dmr.bptcEncode(Dmr.lcInfo(lc, false)), 3))
        var syms = IntArray(0)
        repeat(2) { syms += noise(12) + header + noise(144) }
        for (b in 0 until 12) {
            val vs = voice[3 * b] + voice[3 * b + 1] + voice[3 * b + 2]
            val centre = if (b % 6 == 0) bitsOf(Dmr.SYNC[0], 48) else IntArray(48) { rnd.nextInt(2) }
            syms += noise(12) + symbolsOf(vs.copyOfRange(0, 108) + centre + vs.copyOfRange(108, 216)) + noise(144)
        }
        val f = fsk(syms, 4800.0, 648.0, rate)
        // The call 230 kHz above the radio's tuning, as Listen picks a channel inside its window.
        val off = 230_000.0
        val start = (rate * 0.2).toInt()
        val out = ByteArray(2 * total)
        var p = 0.0
        for (i in 0 until total) {
            var re = 0.0; var im = 0.0
            if (i in start until start + f.size) { p += 2 * PI * (off + 250 + f[i - start]) / rate; re = cos(p); im = sin(p) }
            out[2 * i] = (re * 30 + (rnd.nextDouble() - 0.5) * 10).roundToInt().toByte()
            out[2 * i + 1] = (im * 30 + (rnd.nextDouble() - 0.5) * 10).roundToInt().toByte()
        }
        var samples = 0
        var loud = 0
        val heard = ArrayList<PmrEvent>()
        val rx = com.allnetworktools.data.sdr.ListenReceiver { a, n -> samples += n; for (i in 0 until n) if (kotlin.math.abs(a[i]) > 0.01f) loud++ }
        rx.mode = com.allnetworktools.data.sdr.ListenMode.Dv
        rx.offsetHz = off
        rx.dvEvent = { heard += it }
        var o = 0
        while (o < out.size) { val k = minOf(131072, out.size - o); rx.feed(out.copyOfRange(o, o + k), k); o += k }
        val headers = heard.filterIsInstance<PmrEvent.Dmr>().map { it.burst }.filterIsInstance<Dmr.Burst.Header>()
        assertTrue("headers $heard", headers.isNotEmpty())
        assertEquals(lc, headers[0].lc)
        // The audio keeps pace with the radio (50 kS/s for 1.6 s), and the call's 36 voice frames (0.72 s) are heard.
        assertEquals(80_000.0, samples.toDouble(), 2_000.0)
        assertTrue("loud samples $loud", loud > 15_000)
    }

    /** Analogue channel [ch] at [cnrDb] in its 12.5 kHz (0: noise alone), radio [offHz] off, [seconds] long, as HackRF bytes. */
    private fun analogue(ch: Int, cnrDb: Double, offHz: Double, seconds: Double, rnd: java.util.Random, toneHz: Double = 1000.0): ByteArray {
        val rate = 2_000_000.0
        val total = (rate * seconds).toInt()
        val sigma = 6.0
        val amp = if (cnrDb <= -90) 0.0 else sigma * kotlin.math.sqrt(2 * 12_500.0 / rate * Math.pow(10.0, cnrDb / 10))
        val o = Pmr446.analogueHz(ch) - Pmr446.CENTRE_HZ + 500_000.0 + offHz
        val out = ByteArray(2 * total)
        var p = 0.0
        for (i in 0 until total) {
            val t = i / rate
            p += 2 * PI * (o + 2000 * sin(2 * PI * toneHz * t) + 400 * sin(2 * PI * 88.5 * t)) / rate
            out[2 * i] = (amp * cos(p) + rnd.nextGaussian() * sigma).roundToInt().coerceIn(-127, 127).toByte()
            out[2 * i + 1] = (amp * sin(p) + rnd.nextGaussian() * sigma).roundToInt().coerceIn(-127, 127).toByte()
        }
        return out
    }

    /** The radio 4 kHz off: learnt from the carrier, the walkie-talkie stays on its own channel, its tone read. */
    @Test fun radioErrorIsLearntAndTheChannelKept() {
        val rx = Pmr446Receiver { }
        val b = analogue(6, 30.0, 4_000.0, 3.0, java.util.Random(2))
        var o = 0
        while (o < b.size) { val k = minOf(131072, b.size - o); rx.feed(b.copyOfRange(o, o + k), k); o += k }
        assertEquals(4_000.0, rx.offsetHz, 400.0)
        assertTrue(rx.channelBusy(6))
        assertTrue("neighbours stay free", !rx.channelBusy(5) && !rx.channelBusy(7))
        assertEquals(88.5, rx.chains[Pmr446.analogueHz(6)]!!.ctcss()!!, 0.01)
    }

    /** Noise alone stays silent; a weak walkie-talkie (5 dB over the noise of its channel) opens the squelch. */
    @Test fun squelchOpensOnACarrierOnly() {
        for ((cnr, wantOpen) in listOf(-99.0 to false, 5.0 to true, 20.0 to true)) {
            val rx = Pmr446Receiver { }
            val v = com.allnetworktools.data.sdr.NfmVoice(25_000.0)
            val pcm = FloatArray(4096)
            var loud = 0.0
            var n = 0
            rx.ensure(Pmr446.analogueHz(4), false).audio = { x, k -> v.process(x, k, pcm); for (i in 0 until k) { loud += pcm[i] * pcm[i]; n++ } }
            val b = analogue(4, cnr, 0.0, 1.5, java.util.Random(3))
            var o = 0
            while (o < b.size) { val k = minOf(131072, b.size - o); rx.feed(b.copyOfRange(o, o + k), k); o += k }
            val rms = kotlin.math.sqrt(loud / n)
            if (wantOpen) assertTrue("cnr $cnr: rms $rms", v.open && rms > 0.05) else assertTrue("noise: rms $rms", !v.open && rms < 0.01)
        }
    }

    /** The voice stage keeps the voice and takes the CTCSS tone out. */
    @Test fun voiceStageFiltersTheTone() {
        val v = com.allnetworktools.data.sdr.NfmVoice(25_000.0)
        val n = 25_000
        fun level(f: Double): Double {
            val x = FloatArray(n) { (1000 * sin(2 * PI * f * it / 25_000.0)).toFloat() }
            val out = FloatArray(n)
            // Quiet above the voice band: the squelch is open, as under a carrier.
            v.process(x, n, out)
            var acc = 0.0
            for (i in n / 2 until n) acc += out[i] * out[i]
            return kotlin.math.sqrt(acc / (n / 2))
        }
        val voice = level(1_000.0)
        val tone = level(88.5)
        assertTrue("voice $voice", voice > 0.1)
        assertTrue("tone $tone against voice $voice", tone < voice / 30)
    }

    /** A walkie-talkie on channel [ch]: a 1 kHz tone at [devHz] and CTCSS 88.5 Hz at 300 Hz, [cnrDb] over the noise of its 12.5 kHz. */
    private fun toneTx(ch: Int, cnrDb: Double, devHz: Double, seconds: Double, rnd: java.util.Random, offHz: Double = 0.0): ByteArray {
        val rate = 2_000_000.0
        val total = (rate * seconds).toInt()
        val sigma = 6.0
        val amp = sigma * kotlin.math.sqrt(2 * 12_500.0 / rate * Math.pow(10.0, cnrDb / 10))
        val o = Pmr446.analogueHz(ch) - Pmr446.CENTRE_HZ + 500_000.0 + offHz
        val out = ByteArray(2 * total)
        var p = 0.0
        for (i in 0 until total) {
            val t = i / rate
            p += 2 * PI * (o + devHz * sin(2 * PI * 1000 * t) + 300 * sin(2 * PI * 88.5 * t)) / rate
            out[2 * i] = (amp * cos(p) + rnd.nextGaussian() * sigma).roundToInt().coerceIn(-127, 127).toByte()
            out[2 * i + 1] = (amp * sin(p) + rnd.nextGaussian() * sigma).roundToInt().coerceIn(-127, 127).toByte()
        }
        return out
    }

    /** SINAD of [x] (25 kS/s) for a 1 kHz tone, dB: everything over what is not the tone. */
    private fun sinadOf(x: FloatArray): Double {
        var ss = 0.0; var cc = 0.0; var sc = 0.0; var xs = 0.0; var xc = 0.0; var tot = 0.0
        for (i in x.indices) {
            val a = sin(2 * PI * 1000 * i / 25_000.0); val b = cos(2 * PI * 1000 * i / 25_000.0)
            ss += a * a; cc += b * b; sc += a * b; xs += x[i] * a; xc += x[i] * b; tot += x[i].toDouble() * x[i]
        }
        val det = ss * cc - sc * sc
        val ka = (xs * cc - xc * sc) / det; val kb = (xc * ss - xs * sc) / det
        var res = 0.0
        for (i in x.indices) { val e = x[i] - ka * sin(2 * PI * 1000 * i / 25_000.0) - kb * cos(2 * PI * 1000 * i / 25_000.0); res += e * e }
        return 10 * kotlin.math.log10(tot / res.coerceAtLeast(1e-12))
    }

    /** The audio of channel 4 through the new voice path, squelch held open, the last second. */
    private fun newAudio(b: ByteArray): FloatArray {
        val rx = Pmr446Receiver { }
        val v = com.allnetworktools.data.sdr.NfmVoice(25_000.0, squelch = false)
        val outs = ArrayList<Float>()
        val pcm = FloatArray(8192)
        rx.ensure(Pmr446.analogueHz(4), false).audio = { x, n -> v.process(x, n, pcm); for (i in 0 until n) outs += pcm[i] }
        var o = 0
        while (o < b.size) { val k = minOf(131072, b.size - o); rx.feed(b.copyOfRange(o, o + k), k); o += k }
        return outs.takeLast(25_000).toFloatArray()
    }

    /**
     * A distant walkie-talkie: its voice reads (12 dB SINAD) 6.5 dB over the noise of its 12.5 kHz channel, where 1.22.1
     * needed some 14.5 dB, even 3 kHz off before any error is learnt; and a strong one at full deviation is not distorted.
     */
    @Test fun weakVoiceReads() {
        for (off in listOf(0.0, 3_000.0)) {
            val sinad = sinadOf(newAudio(toneTx(4, 6.5, 1500.0, 2.0, java.util.Random(4), off)))
            assertTrue("off $off: SINAD $sinad", sinad >= 12.0)
        }
        val strong = sinadOf(newAudio(toneTx(4, 30.0, 2500.0, 2.0, java.util.Random(5))))
        assertTrue("strong: SINAD $strong", strong > 30.0)
    }
}
