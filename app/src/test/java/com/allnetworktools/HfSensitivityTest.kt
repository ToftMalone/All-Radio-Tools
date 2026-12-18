package com.allnetworktools

import com.allnetworktools.data.sdr.CwDecoder
import com.allnetworktools.data.sdr.Psk31Decoder
import com.allnetworktools.data.sdr.RttyDecoder
import com.allnetworktools.data.sdr.RttyMode
import com.allnetworktools.data.sdr.WefaxSignal
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The HF text modes in noise: each decoder copies at a signal-to-noise ratio (in 3 kHz) where it used to lose the
 * text, and noise alone gives nothing. Signal amplitude 1 (power 1), noise of [sd] per component over 12 kHz complex.
 */
class HfSensitivityTest {
    private fun run(feed: (FloatArray, FloatArray, Int) -> Unit, re: FloatArray, im: FloatArray) {
        var off = 0
        while (off < re.size) { val n = minOf(4096, re.size - off); feed(re.copyOfRange(off, off + n), im.copyOfRange(off, off + n), n); off += n }
    }

    /** Edit distance: the characters lost, added or changed. */
    private fun errors(a: String, b: String): Int {
        val d = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            var prev = d[0]; d[0] = i
            for (j in 1..b.length) { val t = d[j]; d[j] = minOf(d[j] + 1, d[j - 1] + 1, prev + if (a[i - 1] == b[j - 1]) 0 else 1); prev = t }
        }
        return d[b.length]
    }

    private fun noiseOnly(seconds: Int, sd: Float, seed: Long): Pair<FloatArray, FloatArray> {
        val re = FloatArray(seconds * 12_000); val im = FloatArray(re.size)
        WefaxSignal.noisy(re, im, sd, seed)
        return re to im
    }

    /** −6.5 dB in 3 kHz (+13 dB in the 31 Hz of the signal): the matched filter and the Gardner clock copy it all. */
    @Test fun psk31CopiesAtMinus6Db() {
        val text = "CQ CQ de F4ABC pse k "
        for (seed in 1L..3L) {
            val want = text.repeat(4)
            val (re, im) = Psk31Decoder.modulate(want, 1_237.3)
            WefaxSignal.noisy(re, im, 3.0f, seed)
            val out = StringBuilder()
            val d = Psk31Decoder { out.append(it) }
            run(d::feed, re, im)
            // The first characters may go by while the carrier is found.
            val e = errors(out.toString().trim(), want.trim())
            assertTrue("seed $seed: $e errors in [$out]", e <= 4)
            assertTrue(out.contains("CQ CQ de F4ABC pse k CQ CQ de F4ABC pse k"))
        }
    }

    @Test fun psk31NoiseGivesNoText() {
        for (sd in listOf(0.3f, 1f, 3f)) {
            val (re, im) = noiseOnly(60, sd, 5)
            val out = StringBuilder()
            run(Psk31Decoder { out.append(it) }::feed, re, im)
            assertTrue("noise $sd gave [$out]", out.isBlank())
        }
    }

    /**
     * −5.9 dB in 3 kHz: the tones' filters matched to a bit keep the character errors under 10 % (the FM discriminator
     * lost about half the text of 45 Bd and four fifths of 50 Bd there).
     */
    @Test fun rttyCopiesAtMinus6Db() {
        val text = "WX FORECAST GERMAN BIGHT 5 TO 6 CQ DE DDK9 "
        for (mode in listOf(RttyMode.Ham, RttyMode.Weather)) {
            var e = 0; var total = 0
            for (seed in 1L..3L) {
                val want = text.repeat(4)
                val (re, im) = RttyDecoder.modulate(want, mode, 1_500.0, idleBits = 60)
                WefaxSignal.noisy(re, im, 2.8f, seed)
                val out = StringBuilder()
                run(RttyDecoder(mode) { out.append(it) }::feed, re, im)
                e += errors(out.toString().trim(), want.trim()); total += want.length
            }
            assertTrue("$mode: $e errors in $total", e < total / 10)
        }
    }

    @Test fun rttyNoiseGivesNoText() {
        for (mode in RttyMode.values()) for (sd in listOf(0.3f, 1f, 3f)) {
            val (re, im) = noiseOnly(60, sd, 7)
            val out = StringBuilder()
            run(RttyDecoder(mode) { out.append(it) }::feed, re, im)
            assertTrue("$mode noise $sd gave [$out]", out.isEmpty())
        }
    }

    /**
     * −8.6 dB in 3 kHz (a keyed tone of power ½): the half-dot sum before the envelope copies 15 and 25 wpm with a few
     * errors at most, where the envelope of the wide decimator lost all of it (below −5 dB already).
     */
    @Test fun cwCopiesAtMinus8Db() {
        val text = "CQ CQ DE F4ABC F4ABC K"
        for (wpm in listOf(15.0, 25.0)) {
            var e = 0; var total = 0
            for (seed in 1L..3L) {
                val want = "$text $text $text"
                val (re, im) = CwDecoder.modulate("VVV $want", wpm, 650.0)
                WefaxSignal.noisy(re, im, 2.7f, seed)
                val out = StringBuilder()
                val d = CwDecoder { out.append(it) }
                run(d::feed, re, im)
                val o = out.toString().trim().let { t -> t.indexOf("CQ").let { if (it < 0) t else t.substring(it) } }
                e += minOf(errors(o, want), want.length); total += want.length
            }
            assertTrue("$wpm wpm: $e errors in $total", e <= total / 20)
        }
    }

    /** A minute of noise used to print some 200 random letters; now nothing comes out until a tone is found. */
    @Test fun cwNoiseGivesNoText() {
        for (sd in listOf(0.1f, 1f, 3f)) for (seed in 1L..2L) {
            val (re, im) = noiseOnly(60, sd, seed)
            val out = StringBuilder()
            run(CwDecoder { out.append(it) }::feed, re, im)
            assertTrue("noise $sd gave [$out]", out.isEmpty())
        }
    }
}
