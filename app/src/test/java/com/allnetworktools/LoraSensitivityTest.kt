package com.allnetworktools

import com.allnetworktools.data.sdr.LoraPhy
import com.allnetworktools.data.sdr.LoraReceiver
import com.allnetworktools.data.sdr.MeshBand
import com.allnetworktools.data.sdr.MeshChannel
import com.allnetworktools.data.sdr.MeshFrame
import com.allnetworktools.data.sdr.MeshRadio
import java.util.Random
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Faint LoRa frames from senders (or a radio) whose crystal is off: the carrier falls between bins, the clock drifts. */
class LoraSensitivityTest {
    private val centre = 869.525e6

    /**
     * A preamble whose carrier falls anywhere between two bins, SF10 at −20 dB a chip: 36 of 40 seen, 11 when the
     * preamble was looked for on whole bins only.
     */
    @Test
    fun preamblesBetweenTwoBinsAreSeen() {
        val n = 1024
        val bw = 125_000.0
        val sigma = sqrt(10.0.pow(2.0) / 2)
        var seen = 0
        for (t in 0 until 40) {
            val rnd = Random(t.toLong())
            val cfo = (20 + 0.5 + 0.1 * (t % 5 - 2)) * bw / n
            val (re, im) = LoraTx.waveform(IntArray(0), 10, bw, LoraReceiver.OS * bw, preamble = 8, delayChips = 3 * n * (1 + rnd.nextDouble()), cfoHz = cfo, ppm = cfo / centre * 1e6)
            val rx = LoraReceiver(10, bw, centre) { }
            val len = re.size + 4 * LoraReceiver.OS * n
            rx.feed(
                FloatArray(len) { ((if (it < re.size) re[it] else 0.0) + sigma * rnd.nextGaussian()).toFloat() },
                FloatArray(len) { ((if (it < im.size) im[it] else 0.0) + sigma * rnd.nextGaussian()).toFloat() }, len,
            )
            if (rx.preambles > 0) seen++
        }
        println("LoRa SF10 -20 dB, preambles between two bins: $seen/40")
        assertTrue("$seen", seen >= 30)
    }

    /** Frames of 20 bytes through the mesh tools' radio, as 8-bit samples at 2 MS/s: how many of [count] are read. */
    private fun read(sf: Int, bw: Double, preamble: Int, snrDb: Double, ppm: Double, count: Int): Int {
        val got = ArrayList<MeshFrame>()
        val rx = MeshRadio(MeshBand(869_025_000, false, listOf(MeshChannel(869_525_000, bw, listOf(sf))))) { got += it }
        val rnd = Random(sf * 100L)
        val rate = 2e6
        val noise = 16.0
        val amp = noise * sqrt(2 * 10.0.pow(snrDb / 10) * bw / rate)
        val ldro = LoraPhy.lowDataRate(sf, bw)
        val sent = List(count) {
            val p = ByteArray(20) { rnd.nextInt().toByte() }
            val (re, im) = LoraTx.waveform(
                LoraTx.symbols(p, sf, 1, ldro = ldro), sf, bw, rate, preamble = preamble, delayChips = (1 shl sf) * (3 + 3 * rnd.nextDouble()),
                cfoHz = ppm * 1e-6 * centre, ppm = ppm, mixHz = 500_000.0, tailChips = 3.0 * (1 shl sf), amplitude = amp,
            )
            val b = ByteArray(2 * re.size)
            for (i in re.indices) {
                b[2 * i] = (re[i] + noise * rnd.nextGaussian()).roundToInt().coerceIn(-127, 127).toByte()
                b[2 * i + 1] = (im[i] + noise * rnd.nextGaussian()).roundToInt().coerceIn(-127, 127).toByte()
            }
            for (o in b.indices step 131072) { val k = minOf(131072, b.size - o); rx.feed(b.copyOfRange(o, o + k), k) }
            p.toList()
        }
        rx.close()
        for (f in got) if (f.frame.crcOk && f.frame.hasCrc) assertTrue("a wrong frame", f.frame.payload.toList() in sent)
        return sent.count { p -> got.any { it.frame.crcOk && it.frame.payload.toList() == p } }
    }

    /**
     * Meshtastic's LongFast from a radio 20 ppm off, −20.2 dB in the channel: 19 of 24, 9 before (half the frames were
     * read at −19.5 dB, now at −21).
     */
    @Test
    fun faintFramesFromACrystal20ppmOff() {
        val n = read(11, 250_000.0, 16, -20.2, 20.0, 24)
        println("LoRa SF11/250k -20.2 dB, 20 ppm: $n/24")
        assertTrue("$n", n >= 15)
    }

    /** Clear frames, wherever the carrier falls between the bins and the frame between the windows: none is lost. */
    @Test
    fun clearFramesAreAllRead() {
        val bw = 125_000.0
        for (sf in 7..9) {
            val rnd = Random(sf * 7L)
            var ok = 0
            repeat(60) {
                val p = ByteArray(20) { rnd.nextInt().toByte() }
                val ppm = 40 * rnd.nextDouble() - 20
                val (re, im) = LoraTx.waveform(
                    LoraTx.symbols(p, sf, 1), sf, bw, LoraReceiver.OS * bw, delayChips = (1 shl sf) * (2 + 2 * rnd.nextDouble()),
                    cfoHz = ppm * 1e-6 * centre, ppm = ppm, tailChips = 2.0 * (1 shl sf),
                )
                val rx = LoraReceiver(sf, bw, centre) { if (it.crcOk && it.payload.contentEquals(p)) ok++ }
                rx.feed(FloatArray(re.size) { (re[it] + 0.13 * rnd.nextGaussian()).toFloat() }, FloatArray(im.size) { (im[it] + 0.13 * rnd.nextGaussian()).toFloat() }, re.size)
            }
            assertEquals("SF$sf", 60, ok)
        }
    }

    /** Strong frames of other spreading factors and bandwidths, which the preamble and downchirp searches hear, are no frames. */
    @Test
    fun otherLoraSignalsGiveNothing() {
        val rnd = Random(8)
        var good = 0
        val receivers = listOf(7, 9, 11).map { sf -> sf to LoraReceiver(sf, 125_000.0, centre) { if (it.crcOk) good++ } }
        for (sf in 7..12) for (bw in listOf(62_500.0, 125_000.0, 250_000.0)) for (snr in listOf(-8.0, 10.0)) {
            val p = ByteArray(30) { rnd.nextInt().toByte() }
            val sigma = sqrt(10.0.pow(-snr / 10))
            val (re, im) = LoraTx.waveform(LoraTx.symbols(p, sf, 1, ldro = LoraPhy.lowDataRate(sf, bw)), sf, bw, 250_000.0, delayChips = 500.0, cfoHz = 3_000.0, ppm = 3.4)
            val fr = FloatArray(re.size) { (re[it] + sigma * rnd.nextGaussian()).toFloat() }
            val fi = FloatArray(im.size) { (im[it] + sigma * rnd.nextGaussian()).toFloat() }
            for ((own, rx) in receivers) if (own != sf || bw != 125_000.0) rx.feed(fr, fi, fr.size)
        }
        assertEquals(0, good)
    }

    /**
     * Twenty faint frames a second, one over the other: headers are misread there, and one in 32 passes its checksum. None
     * may announce a frame without a payload CRC, which nothing would check after that (3 did with the soft header unread).
     */
    @Test
    fun crowdedFramesMakeNoneWithoutCrc() {
        val rnd = Random(22)
        val fs = 250_000.0
        val hz = 868.1e6
        val len = (60 * fs).toInt()
        val re = FloatArray(len) { rnd.nextGaussian().toFloat() }
        val im = FloatArray(len) { rnd.nextGaussian().toFloat() }
        val sent = HashSet<List<Byte>>()
        repeat(1200) {
            val sf = 7 + rnd.nextInt(6)
            val p = ByteArray(12 + rnd.nextInt(20)) { rnd.nextInt().toByte() }
            val snr = -14 + 6 * rnd.nextDouble() - 2.5 * (sf - 7)
            val ppm = 40 * rnd.nextDouble() - 20
            val (x, y) = LoraTx.waveform(
                LoraTx.symbols(p, sf, 1, ldro = sf > 10), sf, 125_000.0, fs, syncWord = 0x34, preamble = 8, delayChips = rnd.nextDouble(),
                cfoHz = ppm * 1e-6 * hz, ppm = ppm, tailChips = 0.0, amplitude = sqrt(2 * 10.0.pow(snr / 10)),
            )
            val at = (rnd.nextDouble() * (len - x.size)).toInt()
            for (i in x.indices) { re[at + i] += x[i].toFloat(); im[at + i] += y[i].toFloat() }
            sent += p.toList()
        }
        var good = 0
        var unchecked = 0
        for (sf in 7..12) LoraReceiver(sf, 125_000.0, hz) {
            if (!it.hasCrc) unchecked++ else if (it.crcOk && it.payload.toList() in sent) good++
        }.feed(re, im, len)
        println("LoRa, crowded: $good of 1200 read, $unchecked without a CRC")
        assertEquals(0, unchecked)
        assertTrue("$good", good >= 300)
    }
}
