package com.allnetworktools

import com.allnetworktools.data.sdr.Dab
import com.allnetworktools.data.sdr.DabAacFormat
import com.allnetworktools.data.sdr.DabAudioSink
import com.allnetworktools.data.sdr.DabEnsemble
import com.allnetworktools.data.sdr.DabFic
import com.allnetworktools.data.sdr.DabListener
import com.allnetworktools.data.sdr.DabPad
import com.allnetworktools.data.sdr.DabReceiver
import com.allnetworktools.data.sdr.DabRs
import com.allnetworktools.data.sdr.DabSlide
import com.allnetworktools.data.sdr.DabSubchannel
import com.allnetworktools.data.sdr.DabSubchannelDecoder
import com.allnetworktools.data.sdr.Viterbi7
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DabTest {
    private fun row(v: Int) = Dab.puncture(v).joinToString("") { if (it) "1" else "0" }

    @Test
    fun punctureVectorsAreTheStandardsTable() {
        assertEquals("11001000100010001000100010001000", row(1))
        assertEquals("11001000110010001100100010001000", row(3))
        assertEquals("11001100110011001100110011001100", row(8))
        assertEquals("11101100111011001110110011001100", row(11))
        assertEquals("11101110111011101110111011101100", row(15))
        assertEquals("11111110111111101111111011101110", row(19))
        assertEquals("11111111111111111111111111111110", row(23))
        for (v in 1..24) assertEquals(v + 8, Dab.puncture(v).count { it })
    }

    @Test
    fun interleaverAndPhaseReference() {
        val carriers = Dab.CARRIER_OF.toSet()
        assertEquals(Dab.K, carriers.size)
        assertTrue(carriers.all { it in -768..768 && it != 0 })
        // The first values of the mode I permutation: 0, 511, 1010+… less the ones outside the band.
        assertEquals(-513, Dab.CARRIER_OF[0])
        // φ = π/2·(h[i][k−k'] + n): k = −768 → h0[0] + 1; k = 97 → h1[0] + 1 (the row welle.io had wrong until 2014).
        assertEquals(1, Dab.prsQuarters(-768))
        assertEquals(1, Dab.prsQuarters(97))
        assertEquals((3 + 1) and 3, Dab.prsQuarters(98))
        assertEquals(1, Dab.prsQuarters(768))
    }

    @Test
    fun crcsMatchTheirCheckValues() {
        // CRC-16/GENIBUS: initial and final inversion of CCITT.
        assertEquals(0xD64E, Dab.crc16("123456789".toByteArray(), 0, 9))
        val d = ByteArray(11) { (it * 37 + 5).toByte() }
        val f = Dab.fireCode(d, 2, 9)
        d[0] = (f ushr 8).toByte(); d[1] = f.toByte()
        assertEquals(f, Dab.fireCode(d, 2, 9))
        assertEquals(Dab.fireCode(d, 2, 9), ((d[0].toInt() and 0xFF) shl 8) or (d[1].toInt() and 0xFF))
    }

    @Test
    fun viterbiTakesOutNoiseAndPuncturing() {
        val rnd = Random(4)
        val v = Viterbi7(Viterbi7.DAB)
        val bits = ByteArray(500) { if (it >= 494) 0 else rnd.nextInt(2).toByte() }
        val coded = v.encode(bits)
        val soft = FloatArray(coded.size) { (1 - 2 * coded[it]) + rnd.nextGaussian(0.8) }
        // Puncture a third of them as PI_16 would.
        val pi = Dab.puncture(16)
        for (i in soft.indices) if (!pi[i and 31]) soft[i] = 0f
        val out = ByteArray(bits.size)
        v.decode(soft, 0, bits.size, out)
        assertArrayEquals(bits, out)
    }

    private fun Random.nextGaussian(sigma: Double): Float {
        val u = nextDouble().coerceAtLeast(1e-12)
        return (sigma * sqrt(-2 * kotlin.math.ln(u)) * cos(2 * PI * nextDouble())).toFloat()
    }

    @Test
    fun reedSolomonPutsRightFiveBytes() {
        val rnd = Random(9)
        val data = ByteArray(110) { rnd.nextInt(256).toByte() }
        val cw = (data + DabRs.encode(data)).map { it.toInt() and 0xFF }.toIntArray()
        val clean = cw.copyOf()
        assertEquals(0, DabRs.decode(cw.copyOf()))
        for (p in listOf(0, 17, 55, 109, 119)) cw[p] = cw[p] xor (1 + rnd.nextInt(255))
        assertEquals(5, DabRs.decode(cw))
        assertArrayEquals(clean, cw)
        val worse = clean.copyOf()
        for (p in 0 until 6) worse[p * 20] = worse[p * 20] xor 0x5A
        assertEquals(-1, DabRs.decode(worse))
    }

    // ---- A little ensemble ----

    private val eid = 0xF0A1
    private val sid = 0xF2C3
    private val subId = 3
    private val bitrate = 48
    private val start = 18
    private val size = 6 * (bitrate / 8)

    private fun ficFibs(): List<ByteArray> {
        val fig00 = DabTx.fig0(0, byteArrayOf((eid ushr 8).toByte(), eid.toByte(), 0x00, 0x00))
        val fig01 = DabTx.fig0(1, DabTx.subchannel(subId, start, size, 3, false))
        val fig02 = DabTx.fig0(2, DabTx.service(sid, subId))
        val fig013 = DabTx.fig0(13, byteArrayOf((sid ushr 8).toByte(), sid.toByte(), 0x01, 0x00, (0x02 shl 5 or 2).toByte(), 12, 0x00))
        val fibs = listOf(
            DabTx.fib(fig00 + fig01 + fig02),
            DabTx.fib(DabTx.fig1Label(0, eid, "Test Ensémble".replace('é', 'e'))),
            DabTx.fib(DabTx.fig1Label(1, sid, "Radio Essai", 0xF800)),
            DabTx.fib(fig013),
        )
        return List(12) { fibs.getOrElse(it) { DabTx.fib(ByteArray(0)) } }
    }

    @Test
    fun ficDescribesTheEnsemble() {
        val fic = DabFic()
        val fibs = ficFibs()
        val soft = FloatArray(4 * Dab.FIC_BLOCK)
        val rnd = Random(2)
        for (b in 0 until 4) {
            val coded = DabTx.ficBlock(fibs.subList(b * 3, b * 3 + 3))
            for (i in coded.indices) soft[b * Dab.FIC_BLOCK + i] = (1 - 2 * coded[i]) + rnd.nextGaussian(0.6)
        }
        fic.frame(soft)
        assertEquals(12, fic.good)
        val e = fic.ensemble()
        assertEquals(eid, e.eid)
        assertEquals("Test Ensemble", e.label)
        val s = e.services.single()
        assertEquals("Radio Essai", s.label)
        assertEquals("Radio", s.shortLabel)
        assertEquals(subId, s.subchannel)
        assertTrue(s.dabPlus)
        assertEquals(12, s.slideshowApp)
        val sc = e.subchannels.getValue(subId)
        assertEquals(DabSubchannel(subId, start, size, true, 3, false, bitrate), sc)
        assertEquals("EEP 3-A", sc.protection)
    }

    // ---- Superframes, access units and PAD ----

    private val header = 0x40 or 0x20 or 0x08 // 48 kHz, SBR, PS: three AUs a superframe

    private val picture = ByteArray(150) { if (it == 0) 0xFF.toByte() else if (it == 1) 0xD8.toByte() else (it * 7).toByte() }
    private val label = "Now playing: a very long title"

    /** The X-PADs to send, one an access unit, over and over: the label's two segments, then the picture. */
    private fun padCycle(): List<ByteArray> {
        val out = ArrayList<ByteArray>()
        DabTx.labelGroups(label, toggle = false).forEach { g ->
            out += DabTx.xpad(listOf(2 to g))
        }
        DabTx.motGroups(picture, false, "slide.jpg", 0x1234).forEach { g ->
            val dgli = DabTx.withCrc(byteArrayOf((g.size ushr 8).toByte(), g.size.toByte()))
            val parts = g.toList().chunked(48).map { it.toByteArray() }
            require(parts.size <= 2)
            val subs = mutableListOf(1 to dgli, 12 to parts[0])
            if (parts.size > 1) subs += 13 to parts[1]
            out += DabTx.xpad(subs)
        }
        return out
    }

    /** Endless superframes of three AUs, each with the next X-PAD of the cycle and numbered audio bytes. */
    private class Program(val frameBytes: Int, val header: Int, val pads: List<ByteArray>) {
        var au = 0
        val sent = ArrayList<ByteArray>()
        private val frames = ArrayDeque<ByteArray>()
        fun nextFrame(): ByteArray {
            if (frames.isEmpty()) {
                val aus = List(3) {
                    val pad = pads[au % pads.size]
                    val audio = ByteArray(40) { j -> (au * 3 + j).toByte() }
                    au++
                    DabTx.auWithPad(pad, 0x20, 0x02, audio)
                }
                sent.addAll(aus)
                val sf = DabTx.superframe(frameBytes, header, aus)
                for (f in 0 until 5) frames.addLast(sf.copyOfRange(f * frameBytes, (f + 1) * frameBytes))
            }
            return frames.removeFirst()
        }
    }

    private class Collect : DabListener, DabAudioSink {
        val aus = ArrayList<ByteArray>()
        val labels = ArrayList<String>()
        val slides = ArrayList<DabSlide>()
        var ensemble: DabEnsemble? = null
        var format: DabAacFormat? = null
        val pad = DabPad({ labels += it }, { slides += it })
        override fun ensemble(e: DabEnsemble) { ensemble = e }
        override fun au(data: ByteArray, off: Int, len: Int, format: DabAacFormat) { aus += data.copyOfRange(off, off + len); this.format = format }
        override fun label(text: String) { labels += text }
        override fun slide(slide: DabSlide) { slides += slide }
        override fun pad(xpad: ByteArray, off: Int, len: Int, fpad0: Int, fpad1: Int) = pad.process(xpad, off, len, fpad0, fpad1)
    }

    @Test
    fun subchannelGivesAccessUnitsTextAndPictures() {
        val sub = DabSubchannel(subId, start, size, true, 3, false, bitrate)
        val got = Collect()
        val dec = DabSubchannelDecoder(sub, got)
        val prog = Program(3 * bitrate, header, padCycle())
        val il = DabTx.Interleaver(size * Dab.CU_BITS)
        val rnd = Random(5)
        repeat(16 + 5 * 12) {
            val coded = il.next(DabTx.eepFrame(prog.nextFrame(), bitrate, 3, false))
            val soft = FloatArray(coded.size) { i -> (1 - 2 * coded[i]) + rnd.nextGaussian(0.7) }
            dec.cif(soft, 0)
        }
        assertTrue("superframes ${dec.superframes}", dec.superframes >= 10)
        assertEquals(0, dec.ausBad)
        assertNotNull(got.format)
        val f = got.format!!
        assertEquals("HE-AAC v2", f.codec)
        assertEquals(2, f.channels)
        // The AUs come out as sent, PAD included, from the first whole superframe (with the superframe's zero padding).
        fun same(sent: ByteArray, au: ByteArray) = au.size >= sent.size && au.copyOf(sent.size).contentEquals(sent) && (sent.size until au.size).all { au[it].toInt() == 0 }
        val firstSent = prog.sent.indexOfFirst { same(it, got.aus.first()) }
        assertTrue(firstSent >= 0)
        for (i in got.aus.indices) assertTrue(same(prog.sent[firstSent + i], got.aus[i]))
        assertEquals(label, got.labels.last())
        val slide = got.slides.firstOrNull()
        assertNotNull(slide)
        assertArrayEquals(picture, slide!!.data)
        assertEquals("slide.jpg", slide.name)
    }

    @Test
    fun audioSpecificConfigSignalsThe960Frame() {
        // HE-AAC v2 at 48 kHz: AAC LC core at 24 kHz mono, 960 transform, then SBR (48 kHz) and PS.
        assertArrayEquals(byteArrayOf(0x13, 0x0C, 0x56, 0xE5.toByte(), 0x9D.toByte(), 0x48, 0x80.toByte()), DabAacFormat.of(0x68).audioSpecificConfig())
        // AAC LC 32 kHz stereo.
        assertArrayEquals(byteArrayOf(0x12, 0x94.toByte()), DabAacFormat.of(0x10).audioSpecificConfig())
    }

    // ---- Over the air ----

    /** Builds [frames] transmission frames of the little ensemble with its DAB+ programme. */
    internal fun air(frames: Int): Pair<FloatArray, FloatArray> {
        val fibs = ficFibs()
        val ficBits = ByteArray(Dab.FIC_SYMBOLS * Dab.BITS_PER_SYMBOL)
        for (b in 0 until 4) DabTx.ficBlock(fibs.subList(b * 3, b * 3 + 3)).copyInto(ficBits, b * Dab.FIC_BLOCK)
        val prog = Program(3 * bitrate, header, padCycle())
        val il = DabTx.Interleaver(size * Dab.CU_BITS)
        val rnd = Random(11)
        val mod = DabTx.Modulator()
        val re = FloatArray(frames * Dab.FRAME)
        val im = FloatArray(frames * Dab.FRAME)
        repeat(frames) { fr ->
            val bits = ByteArray(75 * Dab.BITS_PER_SYMBOL) { rnd.nextInt(2).toByte() }
            ficBits.copyInto(bits, 0)
            for (c in 0 until 4) {
                val coded = il.next(DabTx.eepFrame(prog.nextFrame(), bitrate, 3, false))
                coded.copyInto(bits, ficBits.size + c * Dab.CIF_BITS + start * Dab.CU_BITS)
            }
            val (r, i) = mod.frame(bits)
            r.copyInto(re, fr * Dab.FRAME); i.copyInto(im, fr * Dab.FRAME)
        }
        return re to im
    }

    /** Frequency error, noise, a late start and a sample clock [ppm] off, as a cheap stick would add. */
    /** [echo]: a weaker path arriving that many samples before the main one, with that amplitude (a nearer SFN transmitter). */
    private fun channel(sig: Pair<FloatArray, FloatArray>, hz: Double, snrDb: Double, lead: Int, ppm: Double, echo: Pair<Int, Double>? = null): Pair<FloatArray, FloatArray> {
        val (sr, si) = sig
        val rnd = Random(21)
        val n = sr.size + lead
        val outR = FloatArray(n)
        val outI = FloatArray(n)
        val sigma = sqrt(0.5 / Math.pow(10.0, snrDb / 10))
        val ratio = 1 + ppm * 1e-6
        val taps = 8
        val at = DoubleArray(2)
        fun interp(t: Double) {
            at[0] = 0.0; at[1] = 0.0
            if (t < 0) return
            val c = t.toInt()
            val frac = t - c
            for (j in -taps + 1..taps) {
                val idx = c + j
                if (idx < 0 || idx >= sr.size) continue
                val x = j - frac
                val w = if (x == 0.0) 1.0 else sin(PI * x) / (PI * x) * (0.5 + 0.5 * cos(PI * x / taps))
                at[0] += sr[idx] * w; at[1] += si[idx] * w
            }
        }
        for (m in 0 until n) {
            val t = (m - lead) * ratio
            interp(t - (echo?.first ?: 0))
            var r = at[0]
            var q = at[1]
            if (echo != null) {
                interp(t)
                // The early path, turned by 0.7 rad.
                val g = echo.second
                r += g * (at[0] * cos(0.7) - at[1] * sin(0.7))
                q += g * (at[0] * sin(0.7) + at[1] * cos(0.7))
            }
            val ph = 2 * PI * hz * m / Dab.SAMPLE_RATE
            val c = cos(ph); val s = sin(ph)
            outR[m] = (r * c - q * s + rnd.nextGaussian(sigma)).toFloat()
            outI[m] = (r * s + q * c + rnd.nextGaussian(sigma)).toFloat()
        }
        return outR to outI
    }

    private fun receive(sig: Pair<FloatArray, FloatArray>, play: Int?): Pair<Collect, DabReceiver> {
        val got = Collect()
        val rx = DabReceiver(got)
        rx.play(play)
        val (r, i) = sig
        var p = 0
        while (p < r.size) {
            val n = minOf(65_536, r.size - p)
            rx.feed(r.copyOfRange(p, p + n), i.copyOfRange(p, p + n), n)
            p += n
        }
        return got to rx
    }

    @Test
    fun receivesTheEnsembleAndPlaysOverTheAir() {
        val sig = channel(air(24), hz = 12_345.0, snrDb = 12.0, lead = 7_777, ppm = 25.0)
        val (got, rx) = receive(sig, sid)
        assertNotNull(got.ensemble)
        val e = got.ensemble!!
        assertEquals("Test Ensemble", e.label)
        assertEquals("Radio Essai", e.audio.single().label)
        val st = rx.stats()
        assertTrue(st.locked)
        assertEquals(12_345.0, st.offsetHz, 30.0)
        assertTrue("quality ${st.quality}", st.quality > 0.5)
        assertTrue("aus ${got.aus.size}", got.aus.size >= 30)
        assertEquals(0, st.ausBad)
        assertEquals(label, got.labels.lastOrNull())
        assertTrue(got.slides.isNotEmpty())
    }

    /** A single-frequency network: a slightly weaker transmitter heard 420 samples (205 µs) before the strong one. */
    @Test
    fun earlierWeakerEchoOfAnSfnStaysInTheGuard() {
        val sig = channel(air(14), hz = 4_100.0, snrDb = 18.0, lead = 3_000, ppm = 5.0, echo = 420 to 0.85)
        val (got, rx) = receive(sig, sid)
        assertEquals("Test Ensemble", got.ensemble?.label)
        assertTrue("quality ${rx.stats().quality}", rx.stats().quality > 0.5)
        assertTrue("aus ${got.aus.size}", got.aus.size >= 12)
        assertEquals(0, rx.stats().ausBad)
    }

    @Test
    fun scanningDecodesTheFicAlone() {
        val sig = channel(air(6), hz = -21_000.0, snrDb = 8.0, lead = 50_000, ppm = -10.0)
        val (got, rx) = receive(sig, null)
        assertEquals("Test Ensemble", got.ensemble?.label)
        assertTrue(got.aus.isEmpty())
        assertTrue(rx.stats().locked)
    }

    @Test
    fun noiseAloneLocksOnNothing() {
        val rnd = Random(3)
        val n = 4 * Dab.FRAME
        val (got, rx) = receive(FloatArray(n) { rnd.nextGaussian(0.7) } to FloatArray(n) { rnd.nextGaussian(0.7) }, sid)
        assertEquals(null, got.ensemble?.label)
        assertTrue(!rx.stats().locked || got.ensemble == null)
    }
}
