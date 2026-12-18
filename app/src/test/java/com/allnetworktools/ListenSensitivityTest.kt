package com.allnetworktools

import com.allnetworktools.data.sdr.AirbandScanner
import com.allnetworktools.data.sdr.Biquad
import com.allnetworktools.data.sdr.ListenMode
import com.allnetworktools.data.sdr.ListenReceiver
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Weak analog signals through the listening chain, with Gaussian noise (fixed seeds): the sound's SINAD, the level the squelch
 * reads, and the airband scanner's carrier detection.
 */
class ListenSensitivityTest {
    private val fs = 2_000_000.0

    /** [sec] of 2 MS/s I/Q of [sig] (I and Q for sample n, out of 127) plus noise of [sigma] on each, through [rx]; the sound. */
    private fun run(rx: ListenReceiver, got: ArrayList<Float>, sec: Double, sigma: Double, seed: Long, sig: (Int) -> Pair<Double, Double>): FloatArray {
        val rnd = java.util.Random(seed)
        val n = (fs * sec).toInt()
        val buf = ByteArray(2 * 65536)
        var i = 0
        while (i < n) {
            val c = minOf(65536, n - i)
            for (k in 0 until c) {
                val (re, im) = sig(i + k)
                buf[2 * k] = (re + sigma * rnd.nextGaussian()).roundToInt().coerceIn(-127, 127).toByte()
                buf[2 * k + 1] = (im + sigma * rnd.nextGaussian()).roundToInt().coerceIn(-127, 127).toByte()
            }
            rx.feed(buf, 2 * c)
            i += c
        }
        return got.toFloatArray()
    }

    private fun receiver(mode: ListenMode, off: Double, got: ArrayList<Float>) =
        ListenReceiver { b, n -> for (i in 0 until n) got += b[i] }.also { it.mode = mode; it.offsetHz = off }

    /** The sound through a 300-3000 Hz band-pass: what is heard of the voice, the hiss above it left out. */
    private fun voiceBand(a0: FloatArray): FloatArray {
        val hp = Biquad.butterworth(50_000.0, 300.0, 4, true)
        val lp = Biquad.butterworth(50_000.0, 3_000.0, 8, false)
        return FloatArray(a0.size) { var x = a0[it]; for (b in hp) x = b.filter(x); for (b in lp) x = b.filter(x); x }
    }

    /** The tone at [f] against everything else in the sound (noise and distortion), dB. */
    private fun sinad(a: FloatArray, f: Double, skip: Int = 10_000): Double {
        var cr = 0.0; var ci = 0.0; var tot = 0.0
        for (k in skip until a.size) { val w = 2 * PI * f * k / 50_000; cr += a[k] * cos(w); ci += a[k] * sin(w); tot += a[k].toDouble() * a[k] }
        val n = (a.size - skip).toDouble()
        val tone = 2 * (cr * cr + ci * ci) / (n * n)
        return 10 * log10(tone / (tot / n - tone).coerceAtLeast(1e-15))
    }

    /** Noise of each of I and Q for a carrier of [amp] at [cnrDb] in [bwHz]. */
    private fun sigma(amp: Double, cnrDb: Double, bwHz: Double) = amp / sqrt(2 * bwHz / fs * 10.0.pow(cnrDb / 10))

    private fun nfm(mis: Double, dev: Double, tone: Double, cnrDb: Double?, sec: Double = 1.0): FloatArray {
        val off = 200_000.0
        var ph = 0.0
        val got = ArrayList<Float>()
        return run(receiver(ListenMode.Nfm, off, got), got, sec, cnrDb?.let { sigma(40.0, it, 16_000.0) } ?: 0.0, 1) { n ->
            ph += 2 * PI * (off + mis + dev * sin(2 * PI * tone * n / fs)) / fs
            40 * cos(ph) to 40 * sin(ph)
        }
    }

    /**
     * NFM, a 1 kHz tone at 3 kHz of deviation, 9 dB of carrier to noise in 16 kHz: the voice-band low-pass takes the
     * discriminator's hiss above 3.4 kHz out (2.9 dB of SINAD over the whole sound before, 15 dB now). Over 300-3000 Hz,
     * what the voice is heard against, it gains under 1 dB (17.0 to 17.8): more comfort, not more range.
     */
    @Test fun narrowFmHissAboveTheVoiceIsGone() {
        val a = nfm(0.0, 3000.0, 1000.0, 9.0)
        val s = sinad(a, 1000.0)
        assertTrue("NFM SINAD $s dB", s > 13)
        val v = sinad(voiceBand(a), 1000.0)
        assertTrue("NFM voice-band SINAD $v dB", v > 16.5)
    }

    /**
     * NFM has no AFC and the app no ppm correction: a strong station 3 to 6 kHz off tune (a dongle or HackRF 20-40 ppm off at
     * 156 or 446 MHz), at 5 kHz of deviation, stays clean (over 40 dB; it fell to 7 dB through a ±8 kHz channel filter).
     */
    @Test fun narrowFmMistunedStaysClean() {
        for (mis in listOf(3000.0, -4000.0, 5000.0, -6000.0)) {
            val s = sinad(voiceBand(nfm(mis, 5000.0, 1000.0, null, 0.6)), 1000.0)
            assertTrue("NFM ${mis / 1000} kHz off: SINAD $s dB", s > 40)
        }
    }

    /** A strong NFM signal on tune is not changed by it: the tone comes out clean. */
    @Test fun narrowFmStrongSignalUntouched() {
        val a = nfm(0.0, 4500.0, 2500.0, null, 0.6)
        assertTrue("NFM SINAD ${sinad(a, 2500.0)} dB", sinad(a, 2500.0) > 20)
    }

    /**
     * AM at 9 dB of carrier to noise in 10 kHz: 3.6 dB of SINAD over the whole sound before, 4.1 now (less noise beside the
     * channel); over 300-3000 Hz it stays at 7 dB. The channel filter is against the next channel, not for range.
     */
    @Test fun amWeakSignal() {
        val off = 200_000.0
        val got = ArrayList<Float>()
        val a = run(receiver(ListenMode.Am, off, got), got, 1.0, sigma(40.0, 9.0, 10_000.0), 2) { n ->
            val e = 40 * (1 + 0.6 * sin(2 * PI * 1000 * n / fs)); val p = 2 * PI * off * n / fs
            e * cos(p) to e * sin(p)
        }
        assertTrue("AM SINAD ${sinad(a, 1000.0)} dB", sinad(a, 1000.0) > 3.9)
        assertTrue("AM voice-band SINAD ${sinad(voiceBand(a), 1000.0)} dB", sinad(voiceBand(a), 1000.0) > 6.5)
    }

    /** AM a few kHz off tune, 1 kHz at 80 %: clean to 5 kHz off (13 dB of SINAD through a ±5 kHz channel filter). */
    @Test fun amMistunedStaysClean() {
        for (mis in listOf(4000.0, -5000.0)) {
            val off = 200_000.0
            val got = ArrayList<Float>()
            val a = run(receiver(ListenMode.Am, off, got), got, 0.6, 0.0, 2) { n ->
                val e = 40 * (1 + 0.8 * sin(2 * PI * 1000 * n / fs)); val p = 2 * PI * (off + mis) * n / fs
                e * cos(p) to e * sin(p)
            }
            val s = sinad(voiceBand(a), 1000.0)
            assertTrue("AM ${mis / 1000} kHz off: SINAD $s dB", s > 35)
        }
    }

    /**
     * Airband: the next 8.33 kHz channel, 10 dB stronger, is shut out. It came through the old filter and drowned the wanted
     * station (-8 dB of SINAD); now 35 dB.
     */
    @Test fun amShutsOutTheNextAirbandChannel() {
        val off = 200_000.0
        val got = ArrayList<Float>()
        val a = run(receiver(ListenMode.Am, off, got), got, 1.0, 1.0, 3) { n ->
            val p = 2 * PI * off * n / fs
            val q = 2 * PI * (off + 25_000.0 / 3) * n / fs
            val e = 10 * (1 + 0.6 * sin(2 * PI * 1000 * n / fs))
            val g = 31.6 * (1 + 0.6 * sin(2 * PI * 400 * n / fs))
            e * cos(p) + g * cos(q) to e * sin(p) + g * sin(q)
        }
        assertTrue("AM SINAD ${sinad(a, 1000.0)} dB", sinad(a, 1000.0) > 25)
    }

    /**
     * The level (and the squelch) of a narrow mode is the channel's, not the 200 kHz around it: a weak NFM carrier (12 dB over
     * the noise in 16 kHz) stood 3.8 dB over the noise alone before, lost in its swings; 12 dB now. A squelch set 5 dB over
     * the noise stays shut on noise and opens on it.
     */
    @Test fun squelchOpensOnAWeakNarrowSignal() {
        val off = 200_000.0
        fun level(amp: Double, squelch: Double?): Pair<Double, Float> {
            val got = ArrayList<Float>()
            val rx = receiver(ListenMode.Nfm, off, got)
            rx.squelchDb = squelch
            val a = run(rx, got, 0.4, 4.0, 4) { n -> val p = 2 * PI * off * n / fs; amp * cos(p) to amp * sin(p) }
            return rx.levelDb to a.drop(10_000).maxOf { kotlin.math.abs(it) }
        }
        val noise = level(0.0, null).first
        val weak = level(2.0, null).first
        assertTrue("noise $noise dB, signal $weak dB", weak - noise > 9)
        val sq = noise + 5
        assertEquals(0f, level(0.0, sq).second)
        assertTrue(level(2.0, sq).second > 0f)
    }

    private fun airband(amp: Double, seconds: Int, samples: Int, seed: Long, image: Double = 0.0, opens: MutableList<Long>? = null): Int {
        val centre = 120_700_000L
        val ch = 120_350_000L
        var now = 1_000L
        val sc = AirbandScanner(centre, onAudio = { _, _ -> }, clock = { now })
        var opened = 0
        sc.onOpen = { opened++; opens?.add(it) }
        val rnd = java.util.Random(seed)
        val buf = ByteArray(2 * samples)
        var t = 0L
        repeat((seconds * fs / samples).toInt()) {
            for (i in 0 until samples) {
                val tt = (t + i) / fs
                val env = amp * (1 + 0.6 * sin(2 * PI * 1000 * tt)); val ph = 2 * PI * (ch - centre) * tt
                // A zero-IF tuner's mirror image, [image] of the carrier, at the other side of the centre.
                val im = image * env
                buf[2 * i] = (rnd.nextGaussian() * 4.0 + env * cos(ph) + im * cos(ph)).roundToInt().coerceIn(-127, 127).toByte()
                buf[2 * i + 1] = (rnd.nextGaussian() * 4.0 + env * sin(ph) - im * sin(ph)).roundToInt().coerceIn(-127, 127).toByte()
            }
            sc.feed(buf, buf.size)
            t += samples
            now += samples * 1000L / 2_000_000
        }
        return opened
    }

    /**
     * The airband scanner opens on a carrier 4 dB weaker than before (0.5 out of 127 in noise of 4: about 9 dB over the noise
     * of an FFT bin; it took 0.8 before), its spectrum averaged over a quarter of the samples instead of 6 %.
     */
    @Test fun airbandOpensOnAWeakerCarrier() {
        assertEquals(1, airband(0.5, 3, 65_536, 7))
    }

    /** Noise alone opens nothing, with large buffers or small ones. */
    @Test fun airbandNoiseOpensNothing() {
        assertEquals(0, airband(0.0, 40, 65_536, 8))
        assertEquals(0, airband(0.0, 15, 8_192, 9))
    }

    /**
     * Every window centre sits on the raster, so a strong station's mirror image lands on another channel. 40 dB over the
     * noise of a bin with 30 dB of image rejection, it stands some 10 dB over the floor: it must not open a ghost channel.
     */
    @Test fun airbandMirrorImageOpensNothing() {
        val opens = ArrayList<Long>()
        assertEquals(1, airband(18.0, 3, 65_536, 10, image = 10.0.pow(-30.0 / 20), opens = opens))
        assertEquals(listOf(120_350_000L), opens)
    }
}
