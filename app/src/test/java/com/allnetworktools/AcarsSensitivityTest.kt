package com.allnetworktools

import com.allnetworktools.data.sdr.Acars
import com.allnetworktools.data.sdr.AcarsDecoder
import com.allnetworktools.data.sdr.AcarsMessage
import com.allnetworktools.data.sdr.AcarsReceiver
import java.util.Random
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** ACARS in noise: the soft mending of several bad characters, and noise that never reads as a message. */
class AcarsSensitivityTest {
    private fun bits(frame: ByteArray): IntArray {
        val out = ArrayList<Int>()
        repeat(40) { out += 1 }
        for (b in frame) for (i in 0 until 8) out += (b.toInt() shr i) and 1
        repeat(16) { out += 1 }
        return out.toIntArray()
    }

    /** MSK audio at 48 kHz, 2400 Hz when a bit repeats the previous one, 1200 Hz when it inverts it, with noise. */
    private fun audio(bits: IntArray, noise: Double, rnd: Random): FloatArray {
        val fs = 48_000.0
        val spb = fs / 2400
        val start = 1000 + rnd.nextInt(20)
        val out = FloatArray(((bits.size + 10) * spb).toInt() + 4000)
        var phase = rnd.nextDouble() * 2 * PI
        var prev = 1
        var t = start
        bits.forEachIndexed { k, b ->
            val f = if (b == prev) 2400.0 else 1200.0
            prev = b
            val end = start + (k + 1) * spb
            while (t < end) { out[t] = sin(phase).toFloat(); phase += 2 * PI * f / fs; t++ }
        }
        for (i in out.indices) out[i] += (rnd.nextGaussian() * noise).toFloat()
        return out
    }

    private fun decode(a: FloatArray): List<AcarsMessage> {
        val got = ArrayList<AcarsMessage>()
        val d = AcarsDecoder(48_000.0, 131.725) { got += it }
        var i = 0
        while (i < a.size) { val n = minOf(4096, a.size - i); d.feed(a.copyOfRange(i, i + n), n); i += n }
        return got
    }

    private val text = "M02AAF1234/POS N4812.3 E00245.6 FL350 SPD 452 ETA 1423 FOB 0123 WIND 270/045"
    private val frame = Acars.frame('2', ".F-HPJA", 'N', "H1", '5', text)

    private fun decoded(noise: Double, trials: Int, seed: Long): Int {
        val rnd = Random(seed)
        var ok = 0
        repeat(trials) {
            val got = decode(audio(bits(frame), noise, rnd))
            got.forEach { assertEquals("never a wrong message", text.substring(10), it.text) }
            if (got.isNotEmpty()) ok++
        }
        return ok
    }

    /** Hard mending alone read 31, 9 and 0 of 40 at noise 1.0, 1.1 and 1.2. */
    @Test fun weakMessagesInNoise() {
        val got = listOf(0.9, 1.0, 1.1, 1.2).associateWith { decoded(it, 40, 7) }
        println("ACARS messages of 40 by noise: $got")
        assertTrue("$got", got.getValue(1.1) >= 24)
        assertTrue("$got", got.getValue(1.2) >= 6)
    }

    /** Three to six characters with one wrong bit each, on their least clear bit: mended from the soft decisions. */
    @Test fun softMendsSeveralCharacters() {
        val body = frame.copyOfRange(5, frame.size - 1)
        for (n in 3..Acars.MAX_SOFT) {
            val buf = body.copyOf()
            val conf = FloatArray(buf.size * 8) { 1f + (it % 5) * 0.1f }
            val end = buf.size - 2
            for (k in 0 until n) {
                val at = 13 + 9 * k
                val bit = (k * 3) % 8
                buf[at] = (buf[at].toInt() xor (1 shl bit)).toByte()
                conf[8 * at + bit] = 0.1f
            }
            assertTrue("$n characters", Acars.mendSoft(buf, end, conf))
            assertTrue(buf.contentEquals(body))
        }
    }

    /**
     * A random frame of [len] characters with good parity, the 12 header characters printable when [header], then
     * [bad] characters (after the header when [header]) with their parity broken, a random BCS and soft decisions.
     */
    private fun randomFrame(rnd: Random, len: Int, bad: Int, header: Boolean): Pair<ByteArray, FloatArray> {
        val buf = ByteArray(len + 2) { rnd.nextInt(256).toByte() }
        for (i in 0 until len - 1) {
            val c = if (header && i < 12) 0x20 + rnd.nextInt(0x5F) else rnd.nextInt(128)
            buf[i] = Acars.withParity(c).toByte()
        }
        buf[len - 1] = Acars.withParity(Acars.ETX).toByte()
        val from = if (header) 12 else 0
        val at = (from until len - 1).shuffled(rnd).take(bad)
        for (i in at) buf[i] = (buf[i].toInt() xor (1 shl rnd.nextInt(8))).toByte()
        return buf to FloatArray(buf.size * 8) { rnd.nextFloat() }
    }

    /**
     * Random frames with three to six bad characters, the ones the soft mending takes on. With a printable header (the
     * bad characters in the text) a frame passes about 64 times in 65536, the most combinations tried; with a random
     * header the printable check turns away all but about one in 27 of those.
     */
    @Test fun softMendingOfRandomFrames() {
        val rnd = Random(4)
        val n = 100_000
        var printable = 0
        var random = 0
        repeat(n) {
            val (b1, c1) = randomFrame(rnd, 19 + rnd.nextInt(20), 3 + rnd.nextInt(4), header = true)
            if (Acars.mendSoft(b1, b1.size - 2, c1)) printable++
            val (b2, c2) = randomFrame(rnd, 19 + rnd.nextInt(20), 3 + rnd.nextInt(4), header = false)
            if (Acars.mendSoft(b2, b2.size - 2, c2)) random++
        }
        // Up to 64 combinations (fewer for 3 to 5 characters: 8 to 32), each passing one time in 65536.
        val most = n * 64.0 / 65536
        println("ACARS random frames soft-mended of $n: printable header $printable, random header $random (at most ${most.toInt()} tried)")
        assertTrue("$printable", printable in 10..(most * 1.5).toInt())
        assertTrue("$random", random <= most * 0.1)
    }

    /** Noise read by the decoder gives no message. */
    @Test fun noiseNeverMended() {
        val rnd = Random(4)
        val a = FloatArray(48_000 * 60) { (rnd.nextGaussian() * 0.5).toFloat() }
        assertTrue(decode(a).isEmpty())
    }

    /**
     * Messages sent one after the other on the three channels through the whole receiver, from the radio's bytes, each
     * carrier [cn0] dB-Hz over the noise and the radio [ppm] off: how many of [count] were read, never a wrong one nor one twice.
     */
    private fun heard(cn0: Double, count: Int, seed: Long, ppm: Double = 0.0): Int {
        val rnd = Random(seed)
        val fs = AcarsReceiver.SAMPLE_RATE.toDouble()
        val sigma = minOf(12.0, 50 / sqrt(10.0.pow(cn0 / 10) / fs * 2))
        val amp = sigma * sqrt(10.0.pow(cn0 / 10) / fs * 2)
        val sent = HashSet<String>()
        val got = ArrayList<AcarsMessage>()
        val rx = AcarsReceiver { got += it }
        val letters = "ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789 /.,-"
        repeat(count) { k ->
            val txt = "M%02dAAF1234/%s".format(k, String(CharArray(20 + rnd.nextInt(80)) { letters[rnd.nextInt(letters.length)] }) + "Z")
            sent += txt.substring(10)
            val b = bits(Acars.frame('2', ".F-HPJA", 'N', "H1", '5', txt))
            val hz = Acars.EuropeHz[k % 3]
            val w = 2 * PI * ((hz - Acars.CenterHz) + hz * ppm * 1e-6) / fs
            val lead = 80_000 + rnd.nextInt(1000)
            val iq = ByteArray(2 * (lead + b.size * 1000 + 120_000))
            var audio = 0.0
            var ph = rnd.nextDouble() * 2 * PI
            for (i in 0 until iq.size / 2) {
                val at = i - lead
                val on = at > -24_000 && at < b.size * 1000 // keyed 10 ms before
                if (at in 0 until b.size * 1000) { val q = at / 1000; audio += 2 * PI * (if (b[q] == (if (q > 0) b[q - 1] else 1)) 2400 else 1200) / fs }
                ph += w
                val a = if (on) amp * (1 + 0.85 * sin(audio)) else 0.0
                iq[2 * i] = (a * cos(ph) + sigma * rnd.nextGaussian()).roundToInt().coerceIn(-127, 127).toByte()
                iq[2 * i + 1] = (a * sin(ph) + sigma * rnd.nextGaussian()).roundToInt().coerceIn(-127, 127).toByte()
            }
            var o = 0
            while (o < iq.size) { val n = minOf(131072, iq.size - o); rx.feed(iq.copyOfRange(o, o + n), n); o += n }
        }
        got.forEach { assertTrue("never a wrong message: ${it.text}", it.text in sent) }
        assertEquals("each only once", got.size, got.map { it.text }.toSet().size)
        return got.size
    }

    /** From the envelope alone, none of 24 came out, with the radio on tune or 20 ppm off. */
    @Test fun weakBurstsThroughTheReceiver() {
        val got = heard(43.0, 24, 5) to heard(43.0, 24, 6, ppm = 20.0)
        println("ACARS messages of 24 at 43 dB-Hz, on tune and 20 ppm off: $got")
        assertTrue("$got", got.first >= 18 && got.second >= 18)
    }

    /** Where hardly any is read the check alone, tried 250 times, let wrong texts through: the odds asked for do not. */
    @Test fun tooWeakIsSilentRatherThanWrong() {
        val got = heard(40.5, 12, 7)
        assertTrue("$got", got <= 6)
    }

    /** A strong message is read as it comes, and the reading of its whole burst does not give it again. */
    @Test fun strongBurstsOnce() = assertEquals(9, heard(65.0, 9, 8, ppm = -10.0))

    /** Noise, then a station talking on the channel, its carrier always on: nothing. */
    @Test fun noiseAndVoiceGiveNoMessage() {
        val rnd = Random(9)
        val fs = AcarsReceiver.SAMPLE_RATE.toDouble()
        val noise = FloatArray(1 shl 16) { (rnd.nextGaussian() * 12).toFloat() }
        val got = ArrayList<AcarsMessage>()
        val rx = AcarsReceiver { got += it }
        val b = ByteArray(131072)
        val w = 2 * PI * (Acars.EuropeHz[1] - Acars.CenterHz + 500.0) / fs
        for (block in 0 until 440) { // 12 s
            for (i in 0 until b.size / 2) {
                val t = block.toLong() * (b.size / 2) + i
                val a = if (block < 220) 0.0 else 12 * (1 + 0.8 * voice(t / 300))
                val r = rnd.nextInt()
                b[2 * i] = (a * cos(w * t) + noise[r and 0xFFFF]).roundToInt().coerceIn(-127, 127).toByte()
                b[2 * i + 1] = (a * sin(w * t) + noise[r ushr 16]).roundToInt().coerceIn(-127, 127).toByte()
            }
            rx.feed(b, b.size)
        }
        assertEquals(emptyList<AcarsMessage>(), got)
    }

    /** One second of something like a voice at 8 kHz, over and over. */
    private val spoken = FloatArray(8000) { SignalLab.voice(it / 8000.0).toFloat() }
    private fun voice(at: Long) = spoken[(at % spoken.size).toInt()]
}
