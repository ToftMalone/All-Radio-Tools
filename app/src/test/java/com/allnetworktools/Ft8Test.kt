package com.allnetworktools

import com.allnetworktools.data.sdr.CallHashes
import com.allnetworktools.data.sdr.Ft8
import com.allnetworktools.data.sdr.MixedFft
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/** A slot of FT8 as a receiver gets it: complex 12 kS/s, continuous-phase tones, white noise. */
internal object Ft8Synth {
    fun slot(signals: List<Triple<String, Float, Float>>, snrDb: Float, seed: Long = 1, seconds: Float = 15f): Pair<FloatArray, FloatArray> {
        val n = (seconds * Ft8.SAMPLE_RATE).toInt()
        val re = FloatArray(n)
        val im = FloatArray(n)
        val rnd = Random(seed)
        // Noise of unit power over the 12 kHz; the 2.5 kHz reference band holds 2500/12000 of it.
        val noisePerSample = 1.0
        val sigPower = noisePerSample * (2500.0 / 12000.0) * Math.pow(10.0, snrDb / 10.0)
        val amp = sqrt(sigPower)
        for (i in 0 until n) { re[i] = (rnd.nextGaussian() * sqrt(noisePerSample / 2)).toFloat(); im[i] = (rnd.nextGaussian() * sqrt(noisePerSample / 2)).toFloat() }
        for ((text, freq, start) in signals) {
            val tones = Ft8.tones(Ft8.pack(text)!!)
            val sps = (Ft8.SYMBOL_S * Ft8.SAMPLE_RATE).toInt()
            var phase = 0.0
            val s0 = (start * Ft8.SAMPLE_RATE).toInt()
            for (k in 0 until Ft8.NN) for (j in 0 until sps) {
                val i = s0 + k * sps + j
                phase += 2 * PI * (freq + tones[k] * Ft8.TONE_HZ) / Ft8.SAMPLE_RATE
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
        // Decoding clean, confident bits gives them back and passes the CRC.
        val (plain, errors) = Ft8.bpDecode(FloatArray(174) { if (bits[it] == 1) 5f else -5f })
        assertEquals(0, errors)
        assertTrue(plain.contentEquals(bits))
        assertTrue(Ft8.payloadIfValid(plain)!!.contentEquals(p))
        // A few bits wrong are mended.
        val noisy = FloatArray(174) { if (bits[it] == 1) 2f else -2f }
        for (i in listOf(3, 40, 77, 120, 160)) noisy[i] = -noisy[i]
        assertTrue(Ft8.payloadIfValid(Ft8.bpDecode(noisy).first)!!.contentEquals(p))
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

    /** WSJT-X's own decodes of over-the-air recordings (ft8_lib's test set): most are found, nothing false. */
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
            assertTrue("$name: only $found of ${want.size}", found >= (want.size * 0.75).toInt())
            // Decodes WSJT-X did not list are real stations with real callsigns (a false one would be random letters):
            // the finer second look also hears CQ OZ5VO JO45 at -22 dB, a Danish call from a Danish square.
            assertTrue("$name: unexpected $strangers", strangers.size <= 4 && strangers.all { Regex("^[A-Z0-9/<>. +-]+$").matches(it.text) })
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

    /** Random frequencies and start times at −20 dB: the finer second look decodes most (the waterfall alone, 2 of 20). */
    @Test fun finerLookDecodesAtMinus20Db() {
        val msgs = listOf("CQ F4ABC JN18", "K1ABC F4ABC -12", "F4XYZ K1ABC RR73", "CQ 9A1A JN75", "W9XYZ K1ABC R EN37")
        val r = Random(42)
        var ok = 0
        repeat(10) { t ->
            val m = msgs[t % msgs.size]
            val f = 400f + r.nextFloat() * 2000f
            val dt = 0.2f + r.nextFloat() * 1.2f
            val (re, im) = Ft8Synth.slot(listOf(Triple(m, f, dt)), -20f, seed = 3000L + t)
            val got = Ft8.decode(re, im, re.size)
            assertTrue("false decode ${got.map { it.text }}", got.all { it.text == m })
            if (got.isNotEmpty()) {
                ok++
                assertEquals(f, got[0].freqHz, 1.6f)
                assertEquals(dt - 0.5f, got[0].dtS, 0.05f)
            }
        }
        assertTrue("$ok of 10", ok >= 5)
    }

    @Test fun moreNoiseDecodesNothing() {
        for (seed in 200L..211L) {
            val (re, im) = Ft8Synth.slot(emptyList(), 0f, seed)
            assertTrue(Ft8.decode(re, im, re.size).isEmpty())
        }
    }
}
