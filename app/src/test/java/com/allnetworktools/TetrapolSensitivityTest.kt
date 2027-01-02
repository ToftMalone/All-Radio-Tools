package com.allnetworktools

import com.allnetworktools.data.sdr.Tetrapol
import com.allnetworktools.data.sdr.TetrapolEvent
import com.allnetworktools.data.sdr.TetrapolReceiver
import java.util.SplittableRandom
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * TETRAPOL from the bytes a HackRF gives, over its noise: GMSK (BT 0.25) at 8 kbit/s, the radio's crystal off for its tuning and its samples alike.
 * Levels are Eb/N0 in the 8 kHz of the bits. Half of the group calls are read at 0 dB in UHF and at -0.5 in VHF, wherever the crystal is; a
 * discriminator and bits decided one by one needed 9.5 dB, 21 with the crystal 20 ppm off, and 22 in VHF.
 */
class TetrapolSensitivityTest {
    private fun block(tsdu: ByteArray): ByteArray { val n = Tetrapol.uiBlockBytes(tsdu.size); return Tetrapol.buildHdlc(0, 0, 0, Tetrapol.CMD_UI, Tetrapol.uiInfo(tsdu, n), n) }

    private val cell = Tetrapol.SysInfo(country = 33, systemId = 2, locArea = 5, bnId = 1, bsId = 9, rswId = 2, uScramble = 50, cellConfig = 0)

    /** A control channel from the start of a superframe on: the cell in frames 0 to 3 of each hundred, then group calls numbered from 1, or only one when it is at [rest]. Returns the bits and the calls. */
    private fun control(frames: Int, band: Int, scr: Int, rest: Boolean = false): Pair<ByteArray, Int> {
        val out = ArrayList<ByteArray>()
        val fill = Tetrapol.blockFrames(ByteArray(8), scr)
        var calls = 0
        while (out.size < frames) {
            val m = out.size % 100
            val busy = m == 98 || m == 99 || m % 25 == 14 || (m + 1) % 25 == 14
            val fr = when {
                m == 0 -> Tetrapol.blockFrames(block(Tetrapol.buildSysInfo(cell.copy(bch = out.size / 100 % 2))), scr)
                busy || rest && m != 20 || frames - out.size < 2 -> fill
                else -> Tetrapol.blockFrames(block(Tetrapol.buildGroupActivation(++calls, 120, 61, 0x21)), scr)
            }
            for (f in fr) out += Tetrapol.encodeData(f, band)
        }
        return out.fold(ByteArray(0)) { a, b -> a + b } to calls
    }

    private fun voice(frames: Int, scr: Int, rnd: SplittableRandom) = (0 until frames).fold(ByteArray(0)) { a, _ ->
        val v = Tetrapol.VoiceFrame(scramble = scr)
        for (i in v.codec.indices) v.codec[i] = rnd.nextInt(2).toByte()
        a + Tetrapol.encodeVoice(v, Tetrapol.UHF)
    }

    /** Headers where they should be, and bits that are no frame's between them. */
    private fun foreign(frames: Int, rnd: SplittableRandom) = ByteArray(frames * 160) { if (it % 160 < 8) ((Tetrapol.HDR shr (it % 160)) and 1).toByte() else rnd.nextInt(2).toByte() }

    /** [bits] on the air, a quarter of the rate above the tuned frequency but for the crystal, [ebN0] dB over the noise; null for the noise alone. [h]: the modulation index, 0.5 for a deviation of 2 kHz. */
    private fun air(bits: ByteArray, hz: Double, ppm: Double, ebN0: Double?, seed: Long, fadeHz: Double = 0.0, h: Double = 0.5): ByteArray {
        val coded = bits.copyOf()
        Tetrapol.diffEncode(coded, 0)
        // The phase, 16 steps a bit: each bit through the Gaussian, over five bits.
        val os = 16
        val sigma = sqrt(ln(2.0)) / (2 * PI * 0.25)
        val g = DoubleArray(5 * os) { i -> (0 until os).sumOf { val t = (i + it + 1.0 - os / 2) / os - 2.5; exp(-t * t / (2 * sigma * sigma)) } }
        val sum = g.sum()
        val turn = DoubleArray(coded.size * os + 6 * os)
        for (k in coded.indices) for (i in g.indices) turn[k * os + i] += (if (coded[k].toInt() == 0) -1 else 1) * PI * h * g[i] / sum
        for (i in 1 until turn.size) turn[i] += turn[i - 1]
        val rnd = SplittableRandom(seed)
        val fs = TetrapolReceiver.SAMPLE_RATE * (1 + ppm * 1e-6)
        val off = hz - (hz - TetrapolReceiver.SAMPLE_RATE / 4) * (1 + ppm * 1e-6)
        val n = (turn.size / os / 8000.0 * fs).toInt()
        val noise = if (ebN0 != null && ebN0 > 15) 4.0 else 20.0
        val amp = if (ebN0 == null) 0.0 else noise * sqrt(2 * 10.0.pow(ebN0 / 10) * 8000 / TetrapolReceiver.SAMPLE_RATE)
        val out = ByteArray(2 * n)
        val start = rnd.nextDouble()
        // Waves from all around, the radio moving: their sum fades and turns.
        val waves = if (fadeHz > 0) Array(16) { doubleArrayOf(2 * PI * fadeHz * cos(2 * PI * (it + rnd.nextDouble()) / 16) / fs, 2 * PI * rnd.nextDouble()) } else emptyArray()
        var fr = 1.0; var fi = 0.0
        for (i in 0 until n) {
            if (waves.isNotEmpty() && i % 256 == 0) { fr = waves.sumOf { cos(it[0] * i + it[1]) } / 4; fi = waves.sumOf { sin(it[0] * i + it[1]) } / 4 }
            val u = (i / fs * 8000 + start) * os; val k = u.toInt()
            val p = (if (k + 1 < turn.size) turn[k] + (turn[k + 1] - turn[k]) * (u - k) else turn.last()) + 2 * PI * ((off / fs * i) % 1.0) + 2 * PI * start
            val c = cos(p); val s = sin(p)
            out[2 * i] = (amp * (c * fr - s * fi) + noise * rnd.nextGaussian()).roundToInt().coerceIn(-128, 127).toByte()
            out[2 * i + 1] = (amp * (c * fi + s * fr) + noise * rnd.nextGaussian()).roundToInt().coerceIn(-128, 127).toByte()
        }
        return out
    }

    private class Heard(val events: List<TetrapolEvent>, val rx: TetrapolReceiver) {
        val calls = events.filterIsInstance<TetrapolEvent.Group>().map { it.groupId }.toSet()
        val cells = events.filterIsInstance<TetrapolEvent.Cell>()
        val voice = events.filterIsInstance<TetrapolEvent.Voice>().sumOf { it.frames }
    }

    private fun listen(bytes: ByteArray): Heard {
        val got = ArrayList<TetrapolEvent>()
        val rx = TetrapolReceiver { got += it }
        for (at in bytes.indices step 131_072) { val n = minOf(131_072, bytes.size - at); rx.feed(bytes.copyOfRange(at, at + n), n) }
        return Heard(got, rx)
    }

    @Test fun weakCallsWhereverTheCrystalIs() {
        for ((ppm, seed) in listOf(0.0 to 1L, 20.0 to 2L, -20.0 to 3L)) {
            val (bits, calls) = control(150, Tetrapol.UHF, 73)
            val h = listen(air(bits, 392e6, ppm, 2.0, seed))
            // 98 % are read at 2 dB (none before, whatever the crystal).
            assertTrue("$ppm ppm: ${h.calls.size} of $calls", h.calls.size >= 0.85 * calls && h.calls.all { it in 1..calls })
            assertTrue(h.cells.isNotEmpty() && h.cells.all { it.info.bsId == 9 && it.info.country == 33 })
        }
    }

    @Test fun weakCallsInVhf() {
        val (bits, calls) = control(150, Tetrapol.VHF, 31)
        val h = listen(air(bits, 82e6, 20.0, 1.5, 4))
        // 95 % are read at 1.5 dB (none before under 18).
        assertTrue("${h.calls.size} of $calls", h.calls.size >= 0.8 * calls && h.calls.all { it in 1..calls })
    }

    @Test fun aDeviationThatIsOffIsFollowed() {
        // 10 % less or more than the 2 kHz it should be: the phase then wanders with the bits. In VHF one turn too many in a frame is enough to lose it.
        for (band in intArrayOf(Tetrapol.UHF, Tetrapol.VHF)) for (h in doubleArrayOf(0.45, 0.5, 0.55)) {
            val (bits, calls) = control(150, band, 73)
            val x = listen(air(bits, 82e6, 0.0, 25.0, 12, h = h))
            assertTrue("$band $h: ${x.calls.size} of $calls", x.calls.size >= calls - 2 && x.calls.all { it in 1..calls })
        }
    }

    @Test fun anotherStationIsReadFromItsStart() {
        // On another carrier, with another coding and its frames elsewhere: the first one's are waited for in vain during more than a second, then that time is gone through again.
        val (bits, calls) = control(110, Tetrapol.UHF, 73)
        val h = listen(air(bits, 392e6, 5.0, 12.0, 13) + air(ByteArray(777), 392e6, 0.0, null, 14) + air(control(110, Tetrapol.UHF, 12).first, 392e6, -10.0, 12.0, 15))
        assertEquals(listOf(73, 12), h.events.filterIsInstance<TetrapolEvent.Locked>().map { it.scramble })
        val groups = h.events.filterIsInstance<TetrapolEvent.Group>().size
        assertTrue("$groups of ${2 * calls}", groups >= 2 * calls - 3)
    }

    @Test fun aChannelAtRestIsReadToo() {
        // The same frame again and again looks like a header in several places, and tells no more in ten frames than in one. Nothing was read at 3 dB before.
        for (ebN0 in doubleArrayOf(3.0, 30.0)) for (ppm in doubleArrayOf(-20.0, 0.0)) {
            val h = listen(air(control(130, Tetrapol.UHF, 12, rest = true).first, 392e6, ppm, ebN0, 5))
            assertTrue("$ebN0 dB, $ppm ppm", h.cells.isNotEmpty() && 1 in h.calls)
            assertEquals(12, h.events.filterIsInstance<TetrapolEvent.Locked>().single().scramble)
        }
    }

    @Test fun readOnTheMove() {
        // 83 km/h at 392 MHz, 20 dB on average: a deep fade turns the phase by half a turn in the middle of a frame. 99 % are read, 70 before.
        // Then twice as fast at 30 dB, where the phase must be followed closely: 99 %, 97 before.
        for ((hz, ebN0) in listOf(30.0 to 20.0, 60.0 to 30.0)) {
            val (bits, calls) = control(200, Tetrapol.UHF, 73)
            val h = listen(air(bits, 392e6, 0.0, ebN0, 11, fadeHz = hz))
            assertTrue("$hz Hz: ${h.calls.size} of $calls", h.calls.size >= 0.9 * calls && h.calls.all { it in 1..calls })
        }
    }

    @Test fun weakVoiceIsCounted() {
        val h = listen(air(voice(150, 40, SplittableRandom(6)), 392e6, 20.0, 3.0, 6))
        // 97 % are read at 3 dB (none before); what is left of fifty at the end is not told.
        assertTrue("${h.voice}", h.voice >= 100)
        assertEquals(145.0, h.rx.framesOk.toDouble(), 8.0)
    }

    @Test fun nothingIsMadeUp() {
        // 20 s of noise, 10 s of headers with other bits between them, loud and weak.
        assertEquals(emptyList<TetrapolEvent>(), listen(air(ByteArray(160_000), 392e6, 0.0, null, 7)).events)
        val rnd = SplittableRandom(8)
        for (ebN0 in doubleArrayOf(3.0, 30.0)) assertEquals(emptyList<TetrapolEvent>(), listen(air(foreign(250, rnd), 392e6, 0.0, ebN0, 8)).events)
    }

    @Test fun whatFollowsAChannelIsNotTakenForVoice() {
        // Its frames gone and only the headers left, the coding still known: one in a hundred passes for voice, and must not be counted.
        val (bits, calls) = control(60, Tetrapol.UHF, 73)
        val h = listen(air(bits + foreign(300, SplittableRandom(9)), 392e6, 0.0, 12.0, 9))
        assertEquals(0, h.voice); assertEquals(calls, h.calls.size)
        assertEquals(1, h.events.count { it == TetrapolEvent.Lost })
    }

    @Test fun theLevelIsTheCarriers() {
        // A carrier of 40 against a full scale of 128 is at -10.1 dB. With the crystal 20 ppm off the tool showed 8 less.
        val h = listen(air(control(60, Tetrapol.UHF, 73).first, 392e6, 20.0, 41.1, 10))
        assertEquals(-10.1, h.rx.takePowerDb(), 1.0)
    }
}
