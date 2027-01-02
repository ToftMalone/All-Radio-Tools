package com.allnetworktools

import com.allnetworktools.data.sdr.CallHashes
import com.allnetworktools.data.sdr.Ft8
import com.allnetworktools.data.sdr.Ft8Code
import com.allnetworktools.data.sdr.Ft8Slot
import com.allnetworktools.data.sdr.MixedFft
import com.allnetworktools.data.sdr.Osd
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.exp
import kotlin.math.sin
import kotlin.math.sqrt

/** A slot of FT8 as a receiver gets it: complex 12 kS/s, continuous-phase tones, white noise. */
internal object Ft8Synth {
    private const val SPS = 1920
    /** What one symbol adds to the frequency, from one before it to one after: a Gaussian filter of BT 2, as WSJT-X shapes it. */
    private val PULSE = DoubleArray(3 * SPS).also { p ->
        val sigma = SPS * sqrt(ln(2.0)) / (2 * PI * 2)
        for (i in 0 until SPS) for (d in -500..500) p[SPS + i + d] += exp(-0.5 * (d / sigma) * (d / sigma))
        val sum = (-500..500).sumOf { exp(-0.5 * (it / sigma) * (it / sigma)) }
        for (i in p.indices) p[i] /= sum
    }

    /** Messages at their audio frequency and start (s), each [snrDb] in 2.5 kHz (or as [levels] says), in noise. */
    fun slot(signals: List<Triple<String, Float, Float>>, snrDb: Float, seed: Long = 1, seconds: Float = 15f, levels: List<Float>? = null): Pair<FloatArray, FloatArray> {
        val n = (seconds * Ft8.SAMPLE_RATE).toInt()
        val re = FloatArray(n)
        val im = FloatArray(n)
        val rnd = Random(seed)
        // Noise of unit power over the 12 kHz; the 2.5 kHz reference band holds 2500/12000 of it.
        for (i in 0 until n) { re[i] = (rnd.nextGaussian() * sqrt(0.5)).toFloat(); im[i] = (rnd.nextGaussian() * sqrt(0.5)).toFloat() }
        for ((m, signal) in signals.withIndex()) {
            val (text, freq, start) = signal
            val amp = sqrt((2500.0 / 12000.0) * Math.pow(10.0, (levels?.get(m) ?: snrDb) / 10.0))
            val tones = Ft8.tones(Ft8.pack(text)!!)
            var phase = 0.0
            val s0 = (start * Ft8.SAMPLE_RATE).toInt()
            for (k in 0 until Ft8.NN) for (j in 0 until SPS) {
                val i = s0 + k * SPS + j
                var tone = 0.0
                for (d in -1..1) tone += tones[(k + d).coerceIn(0, Ft8.NN - 1)] * PULSE[SPS + j - d * SPS]
                phase += 2 * PI * (freq + tone * Ft8.TONE_HZ) / Ft8.SAMPLE_RATE
                if (i in 0 until n) { re[i] += (amp * cos(phase)).toFloat(); im[i] += (amp * sin(phase)).toFloat() }
            }
        }
        return re to im
    }
}

class Ft8Test {
    @Test fun mixedFftMatchesTheDefinition() {
        for (n in intArrayOf(6, 15, 60, 3840)) {
            val f = MixedFft(n)
            val rnd = Random(n.toLong())
            val xr = FloatArray(n) { rnd.nextFloat() - 0.5f }
            val xi = FloatArray(n) { rnd.nextFloat() - 0.5f }
            val re = xr.copyOf(); val im = xi.copyOf()
            f.forward(re, im)
            for (k in listOf(0, 1, n / 3, n - 1)) {
                var sr = 0.0; var si = 0.0
                for (t in 0 until n) { val a = -2 * PI * k * t / n; sr += xr[t] * cos(a) - xi[t] * sin(a); si += xr[t] * sin(a) + xi[t] * cos(a) }
                assertEquals("n=$n k=$k", sr, re[k].toDouble(), 1e-2 * sqrt(n.toDouble()))
                assertEquals(si, im[k].toDouble(), 1e-2 * sqrt(n.toDouble()))
            }
        }
    }

    @Test fun messagesRoundTrip() {
        for (m in listOf("CQ F4ABC JN18", "F4ABC K1ABC FN42", "K1ABC F4ABC -12", "F4ABC K1ABC R-05", "K1ABC F4ABC RR73", "F4ABC K1ABC 73",
            "K1ABC F4ABC RRR", "CQ 9A1A JN75", "W9XYZ K1ABC R EN37", "F4ABC/P K1ABC JN18", "HELLO WORLD", "TNX 73 GL")) {
            assertEquals(m, Ft8.unpack(Ft8.pack(m)!!))
        }
        assertNull(Ft8.pack("THIS MESSAGE IS FAR TOO LONG"))
    }

    @Test fun codewordsSatisfyTheParityChecks() {
        val p = Ft8.pack("CQ F4ABC JN18")!!
        val cw = Ft8.ldpcEncode(Ft8.withCrc(p))
        val bits = IntArray(174) { (cw[it shr 3].toInt() shr (7 - (it and 7))) and 1 }
        for (c in Ft8.CODE.checks) assertEquals(0, c.sumOf { bits[it] } % 2)
        assertTrue(Ft8.payloadIfValid(bits)!!.contentEquals(p))
        // A few bits wrong are mended.
        val noisy = FloatArray(174) { if (bits[it] == 1) 2f else -2f }
        for (i in listOf(3, 40, 77, 120, 160)) noisy[i] = -noisy[i] / 2
        val plain = IntArray(174)
        Osd(174, Ft8.CODE.words).decode(noisy, plain)
        assertTrue(plain.contentEquals(bits))
        // The CRC catches a change.
        val bad = bits.copyOf().also { it[10] = 1 - it[10] }
        assertNull(Ft8.payloadIfValid(bad))
        // The tones: Costas arrays where they belong.
        val t = Ft8.tones(p)
        for (k in 0 until 7) { assertEquals(Ft8.COSTAS[k], t[k]); assertEquals(Ft8.COSTAS[k], t[36 + k]); assertEquals(Ft8.COSTAS[k], t[72 + k]) }
        assertTrue(t.all { it in 0..7 })
    }

    @Test fun hashedCallsAreNamedOnceHeard() {
        val h = CallHashes()
        // WSJT-X's 22-bit hash of a callsign (stable, and different for different calls).
        assertEquals(Ft8.hash22("K1ABC"), Ft8.hash22("K1ABC"))
        assertTrue(Ft8.hash22("K1ABC") != Ft8.hash22("K1ABD"))
        assertTrue(Ft8.hash22("K1ABC")!! in 0 until (1 shl 22))
        // A type 4 message: <PJ4/K1ABC> sent in full, the other call hashed on 12 bits.
        val p = ByteArray(10)
        fun put(from: Int, len: Int, v: Long) { for (k in 0 until len) if ((v shr (len - 1 - k)) and 1L == 1L) p[(from + k) shr 3] = (p[(from + k) shr 3].toInt() or (0x80 shr ((from + k) and 7))).toByte() }
        val chars = " 0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ/"
        var n58 = 0L
        for (c in "PJ4/K1ABC".padStart(11)) n58 = n58 * 38 + chars.indexOf(c)
        put(0, 12, (Ft8.hash22("F4ABC")!! shr 10).toLong()); put(12, 58, n58); put(70, 1, 1); put(71, 2, 2); put(74, 3, 4)
        assertEquals("PJ4/K1ABC <…> RR73", Ft8.unpack(p, h))
        Ft8.unpack(Ft8.pack("CQ F4ABC JN18")!!, h)
        assertEquals("PJ4/K1ABC <F4ABC> RR73", Ft8.unpack(p, h))
    }

    @Test fun decodesSignalsInNoise() {
        val (re, im) = Ft8Synth.slot(
            listOf(Triple("CQ F4ABC JN18", 1000f, 0.5f), Triple("K1ABC F4ABC -12", 1512.5f, 0.8f), Triple("F4XYZ K1ABC RR73", 2200f, 0.3f)),
            snrDb = -14f,
        )
        val got = Ft8.decode(re, im, re.size, CallHashes())
        val byText = got.associateBy { it.text }
        assertEquals(setOf("CQ F4ABC JN18", "K1ABC F4ABC -12", "F4XYZ K1ABC RR73"), byText.keys)
        val a = byText.getValue("CQ F4ABC JN18")
        assertEquals(1000f, a.freqHz, 3.2f)
        assertEquals(0f, a.dtS, 0.1f)
        assertTrue("snr ${a.snrDb}", abs(a.snrDb + 14) <= 6)
        assertEquals(0.3f, byText.getValue("K1ABC F4ABC -12").dtS, 0.1f)
    }

    @Test fun weakSignalsAtTheUsualLimit() {
        val (re, im) = Ft8Synth.slot(listOf(Triple("CQ 9A1A JN75", 1300f, 0.5f)), snrDb = -19f, seed = 7)
        assertEquals(listOf("CQ 9A1A JN75"), Ft8.decode(re, im, re.size).map { it.text })
    }

    /** Stations WSJT-X did not list, real all the same: their countries and squares agree, or others in the recording answer them. */
    private val beyond = setOf(
        "OE3MLC G3ZQQ 73", "JO1COV PA0CAH JO21", "CQ R7NO KN98", "<…> E77VM R-11", "CQ OZ5VO JO45", "TA3AHJ IZ5ILK R+02", "9A9A OK1AWC JO70",
        "PD0CIF/PHOTO", "CQ AP2HA MM63",
    )

    /** WSJT-X's own decodes of over-the-air recordings (ft8_lib's test set): all of them are found, and nothing false. */
    private fun reference(name: String): Pair<Set<String>, List<com.allnetworktools.data.sdr.Ft8Decode>> {
        val wav = javaClass.getResourceAsStream("/ft8/$name.wav")!!.readBytes()
        // 16-bit mono PCM after a 44-byte header (the "data" chunk found by name, to be safe).
        var off = 12
        while (String(wav, off, 4) != "data") off += 8 + (wav[off + 4].toInt() and 0xFF or ((wav[off + 5].toInt() and 0xFF) shl 8) or ((wav[off + 6].toInt() and 0xFF) shl 16))
        val n = minOf((wav.size - off - 8) / 2, 15 * 12_000)
        val re = FloatArray(n) { i -> ((wav[off + 8 + 2 * i].toInt() and 0xFF) or (wav[off + 9 + 2 * i].toInt() shl 8)) / 32768f }
        val got = Ft8.decode(re, FloatArray(n), n, CallHashes())
        val want = javaClass.getResourceAsStream("/ft8/$name.txt")!!.bufferedReader().readLines().filter { it.isNotBlank() }
            .map { it.substringAfter("~").trim().replace(Regex("\\s{2,}.*$"), "") }.toSet()
        return want to got
    }

    private fun same(a: String, b: String) = a == b || a.replace(Regex("<[^>]*>"), "<…>") == b.replace(Regex("<[^>]*>"), "<…>")

    @Test fun decodesRealRecordingsLikeWsjtx() {
        for (name in listOf("test_01", "191111_110130")) {
            val (want, got) = reference(name)
            val found = want.count { w -> got.any { same(it.text, w) } }
            val strangers = got.filter { g -> want.none { same(g.text, it) } }
            println("$name: ${found}/${want.size} found; extra ${strangers.map { it.text }}; missed ${want.filter { w -> got.none { same(it.text, w) } }}")
            assertEquals(name, want.size, found)
            assertTrue("$name: unexpected $strangers", strangers.all { it.text in beyond })
        }
    }

    @Test fun noiseAloneDecodesNothing() {
        for (seed in 1L..3L) {
            val (re, im) = Ft8Synth.slot(emptyList(), 0f, seed)
            assertTrue(Ft8.decode(re, im, re.size).isEmpty())
        }
    }

    @Test fun aShortBufferIsNotDecoded() {
        assertNotNull(Ft8.decode(FloatArray(100), FloatArray(100), 100))
        assertTrue(Ft8.decode(FloatArray(100), FloatArray(100), 100).isEmpty())
    }

    /** Random frequencies and start times at −21.5 dB: 10 of these 12 are read, where belief propagation on the tones' sizes reads none. */
    @Test fun decodesAtMinus21Point5Db() {
        val msgs = listOf("CQ F4ABC JN18", "K1ABC F4ABC -12", "F4XYZ K1ABC RR73", "CQ 9A1A JN75", "W9XYZ K1ABC R EN37")
        val r = Random(42)
        var ok = 0
        repeat(12) { t ->
            val m = msgs[t % msgs.size]
            val f = 400f + r.nextFloat() * 2000f
            val dt = 0.2f + r.nextFloat() * 1.2f
            val (re, im) = Ft8Synth.slot(listOf(Triple(m, f, dt)), -21.5f, seed = 3000L + t)
            val got = Ft8.decode(re, im, re.size)
            assertTrue("false decode ${got.map { it.text }}", got.all { it.text == m })
            if (got.isNotEmpty()) {
                ok++
                assertEquals(f, got[0].freqHz, 0.5f)
                assertEquals(dt - 0.5f, got[0].dtS, 0.02f)
                assertEquals(-21.5f, got[0].snrDb.toFloat(), 3.5f)
            }
        }
        println("FT8 at -21.5 dB: $ok of 12")
        assertTrue("$ok of 12", ok >= 9)
    }

    /** A station 20 dB under another one, on almost the same frequency: heard once the strong one is taken off. */
    @Test fun strongStationsHideNoWeakOnes() {
        var ok = 0
        repeat(6) { t ->
            val (re, im) = Ft8Synth.slot(
                listOf(Triple("CQ F4ABC JN18", 1000f, 0.5f), Triple("K1ABC G4XYZ -12", 1009f + 5 * t, 0.7f)), 0f, seed = 50L + t, levels = listOf(3f, -17f),
            )
            val got = Ft8.decode(re, im, re.size).map { it.text }
            assertTrue("$got", "CQ F4ABC JN18" in got && got.all { it == "CQ F4ABC JN18" || it == "K1ABC G4XYZ -12" })
            if (got.size == 2) ok++
        }
        println("FT8 under a strong one: $ok of 6")
        assertTrue("$ok of 6", ok >= 5)
    }

    /** −24 dB, too weak for one slot: a call repeated every other slot is read from what the slots before left, with a strong station in the band too. */
    @Test fun repeatsAddUp() {
        val calls = listOf("CQ F4ABC JN18", "CQ 9A1A JN75", "CQ G4XYZ IO91", "CQ DL2ABC JO62", "CQ K1ABC FN42", "CQ EA3XYZ JN11")
        val other = "K1ABC G4XYZ -12"
        var alone = 0; var together = 0
        for ((t, m) in calls.withIndex()) {
            val reader = Ft8Slot(Ft8.CODE)
            var once = false; var summed = false
            for (k in 0 until 4) {
                val (re, im) = Ft8Synth.slot(listOf(Triple(m, 700f + 300 * t, 0.6f), Triple(other, 400f, 0.5f)), -24f, seed = 900L + 10 * t + k, levels = listOf(-24f, 5f))
                val got = Ft8.decode(re, im, re.size, reader = reader, slot = 2L * k).map { it.text }
                assertTrue("false decode $got", got.all { it == m || it == other })
                if (m in got) summed = true
                if (Ft8.decode(re, im, re.size).any { it.text == m }) once = true
            }
            if (once) alone++
            if (summed) together++
        }
        println("FT8 at -24 dB in four calls: $alone alone, $together together")
        assertTrue("$together of 6", together >= 5 && together > alone)
    }

    /** With any CRC taken as right, what the code makes of noise, and of messages cut by a clock 5 s out, still falls short of the evidence. */
    @Test fun whatFitsByChanceIsNoMessage() {
        val any = Ft8.CODE.run { Ft8Slot(Ft8Code(costas, gray, checks, words, cq) { true }) }
        for (seed in 1L..6L) {
            val late = List(8) { Triple("K1ABC F4ABC -${10 + it}", 300f + 320 * it, 5.4f + 0.03f * it) }
            val (re, im) = Ft8Synth.slot(if (seed > 2) late else emptyList(), 0f, seed, levels = List(8) { -18f + 3 * it })
            val got = any.decode(re, im, re.size, 100.0, 3_000.0, 20 * seed)
            assertTrue("slot $seed: ${got.map { it.freqHz }}", got.isEmpty())
        }
    }

    /** A message that began 1.5 s before the slot: read, and as strong as it is. */
    @Test fun aCutMessageKeepsItsStrength() {
        val (re, im) = Ft8Synth.slot(listOf(Triple("CQ F4ABC JN18", 1200f, -1.5f)), -5f, seed = 21)
        val d = Ft8.decode(re, im, re.size).single()
        assertEquals("CQ F4ABC JN18", d.text)
        assertEquals(-2f, d.dtS, 0.02f)
        assertEquals(-5f, d.snrDb.toFloat(), 1f)
    }

    /** One reader for all: what it keeps from slot to slot must not add up to a message either. */
    @Test fun moreNoiseDecodesNothing() {
        val reader = Ft8Slot(Ft8.CODE)
        for (seed in 200L..211L) {
            val (re, im) = Ft8Synth.slot(emptyList(), 0f, seed)
            assertTrue(Ft8.decode(re, im, re.size, reader = reader, slot = seed).isEmpty())
        }
    }
}
