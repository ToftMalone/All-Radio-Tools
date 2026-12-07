package com.allnetworktools

import com.allnetworktools.data.sdr.ListenMode
import com.allnetworktools.data.sdr.ListenReceiver
import com.allnetworktools.data.sdr.RdsCode
import com.allnetworktools.data.sdr.RdsDecoder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/** RDS groups as a station sends them, and broadcast FM made from them, for the tests. */
object RdsGen {
    /** One cycle: the name in four 0A groups (with the alternative frequencies), a RadioText 2A group, and now and then 1A and 4A. */
    fun groups(pi: Int, pty: Int, ps: String, rt: String, afCodes: List<Int>, ecc: Int, mjd: Int, hour: Int, minute: Int, cycles: Int): List<IntArray> {
        val out = ArrayList<IntArray>()
        val text = (rt + "\r").padEnd(((rt.length + 1 + 3) / 4) * 4, ' ')
        val afList = listOf(224 + afCodes.size) + afCodes
        val afWords = afList.chunked(2).map { (it[0] shl 8) or (it.getOrNull(1) ?: 205) }
        var rtSeg = 0
        var afIdx = 0
        val common = (1 shl 10) or (pty shl 5)
        for (c in 0 until cycles) {
            for (seg in 0 until 4) {
                val b = common or (if (c % 7 == 3) 16 else 0) or 8 or seg
                val d = (ps[seg * 2].code shl 8) or ps[seg * 2 + 1].code
                out += intArrayOf(pi, b, afWords[afIdx++ % afWords.size], d)
            }
            val seg = rtSeg
            rtSeg = (rtSeg + 1) % (text.length / 4)
            out += intArrayOf(
                pi, 0x2000 or common or seg,
                (text[seg * 4].code shl 8) or text[seg * 4 + 1].code, (text[seg * 4 + 2].code shl 8) or text[seg * 4 + 3].code,
            )
            if (c % 5 == 2) out += intArrayOf(pi, 0x1000 or common, ecc, 0)
            if (c % 5 == 4) {
                out += intArrayOf(
                    pi, 0x4000 or common or ((mjd ushr 15) and 3), ((mjd and 0x7FFF) shl 1) or ((hour ushr 4) and 1),
                    ((hour and 15) shl 12) or (minute shl 6) or 2,
                )
            }
        }
        return out
    }

    /** The bits of the groups as the decoder takes them (after the differential decoding). */
    fun bits(groups: List<IntArray>): IntArray {
        val out = IntArray(groups.size * 104)
        var k = 0
        for (g in groups) {
            val offs = intArrayOf(RdsCode.A, RdsCode.B, if ((g[1] ushr 11) and 1 == 1) RdsCode.C2 else RdsCode.C, RdsCode.D)
            for (i in 0 until 4) {
                val w = RdsCode.block(g[i], offs[i])
                for (j in 25 downTo 0) out[k++] = (w ushr j) and 1
            }
        }
        return out
    }

    /** The symbols sent: the bits differentially encoded. */
    fun symbols(bits: IntArray): IntArray {
        var last = 0
        return IntArray(bits.size) { last = bits[it] xor last; last }
    }

    /**
     * [seconds] of 2 MS/s I/Q (signed bytes) of an FM station [offsetHz] from the middle: a [lHz] tone on the left and a [rHz]
     * one on the right, in stereo (with a 9 % pilot) or mono, and RDS at 4 % from [symbols] (in quadrature with the pilot's
     * third harmonic when [quadrature]), with noise for a carrier to noise ratio of [cnrDb] in 200 kHz.
     */
    fun station(
        seconds: Double, stereo: Boolean, symbols: IntArray?, cnrDb: Double, quadrature: Boolean = false,
        offsetHz: Double = 300_000.0, lHz: Double = 1_000.0, rHz: Double = 2_500.0, lAmp: Double = 0.5, rAmp: Double = 0.5, seed: Long = 1,
    ): ByteArray {
        val fs = 2_000_000.0
        val n = (seconds * fs).toInt()
        val out = ByteArray(2 * n)
        val rnd = java.util.Random(seed)
        val amp = 60.0
        val sigma = amp / sqrt(0.2 * 10.0.pow(cnrDb / 10))
        var carrier = 0.0
        for (i in 0 until n) {
            val t = i / fs
            val pil = 2 * PI * 19_000.0 * t
            val l = lAmp * sin(2 * PI * lHz * t)
            val r = rAmp * sin(2 * PI * rHz * t)
            var mpx = if (stereo) 0.45 * (l + r) + 0.45 * (l - r) * sin(2 * pil) + 0.09 * sin(pil) else 0.45 * (l + r)
            if (symbols != null) {
                val s = if (symbols[(t * 1_187.5).toInt() % symbols.size] == 1) 1.0 else -1.0
                mpx += 0.04 * s * sin(2 * PI * 1_187.5 * t) * cos(3 * pil + if (quadrature) PI / 2 else 0.0)
            }
            carrier += 2 * PI * (offsetHz + 75_000.0 * mpx) / fs
            if (carrier > PI) carrier -= 2 * PI
            out[2 * i] = (amp * cos(carrier) + sigma * rnd.nextGaussian()).toInt().coerceIn(-127, 127).toByte()
            out[2 * i + 1] = (amp * sin(carrier) + sigma * rnd.nextGaussian()).toInt().coerceIn(-127, 127).toByte()
        }
        return out
    }
}

class FmRdsTest {
    private val ps = "RADIO 42"
    private val rt = "Miles Davis - So What (1959)"
    private val pi = 0xF212
    private val afCodes = listOf(11, 76, 139) // 88.6, 95.1, 101.4 MHz

    private fun cycle(cycles: Int) = RdsGen.groups(pi, 24, ps, rt, afCodes, 0xE1, 60_000, 13, 37, cycles)

    @Test fun highCharacters() {
        val d = RdsDecoder()
        // A name with é (0x82) and ü (0x99) in it.
        val name = intArrayOf('C'.code, 'A'.code, 'F'.code, 0x82, ' '.code, 'M'.code, 0x99, 'S'.code)
        val g = (0 until 4).map { seg -> intArrayOf(0x1234, (5 shl 5) or seg, 0xCDCD, (name[seg * 2] shl 8) or name[seg * 2 + 1]) }
        for (k in 0 until 2) g.forEach { d.decodeGroup(it, intArrayOf(0, 0, 0, 0)) }
        assertEquals("CAFé MüS", d.info.ps)
    }

    @Test fun decodesTheStation() {
        val d = RdsDecoder()
        val bits = RdsGen.bits(cycle(30))
        // Starting in the middle of a block.
        for (i in 37 until bits.size) d.pushBit(bits[i])
        val info = d.info
        assertTrue(info.synced)
        assertEquals(pi, info.pi)
        assertEquals(ps, info.ps)
        assertEquals(rt, info.radioText)
        assertTrue(info.radioTextComplete)
        assertEquals(24, info.pty)
        assertTrue(info.tp)
        assertEquals(listOf(88.6, 95.1, 101.4), info.afMhz)
        assertEquals(0xE1, info.ecc)
        assertEquals("FR", info.country)
        // MJD 60000 is 25 February 2023; 13:37 UTC, one hour ahead locally.
        assertEquals(1_677_332_220L, info.clockUtcSec)
        assertEquals(60, info.clockOffsetMin)
    }

    /** A wrong symbol (two neighbouring bits after the differential decoding) in one block of five is put right. */
    @Test fun oneWrongSymbolIsPutRight() {
        val d = RdsDecoder()
        val bits = RdsGen.bits(cycle(40))
        val rnd = java.util.Random(4)
        var b = 0
        while (b + 26 <= bits.size) {
            if (b > 104 * 3 && rnd.nextInt(5) == 0) { val k = b + rnd.nextInt(25); bits[k] = bits[k] xor 1; bits[k + 1] = bits[k + 1] xor 1 }
            b += 26
        }
        for (x in bits) d.pushBit(x)
        assertEquals(ps, d.info.ps)
        assertEquals(rt, d.info.radioText)
    }

    /** Two weak wrong symbols in a block: put right from the reliabilities; never a wrong character either way. */
    @Test fun twoWeakSymbolsArePutRight() {
        val d = RdsDecoder()
        val bits = RdsGen.bits(cycle(40))
        val rel = FloatArray(bits.size) { 1f }
        val rnd = java.util.Random(8)
        var b = 0
        while (b + 26 <= bits.size) {
            if (b > 104 * 3 && rnd.nextInt(4) == 0) {
                val j1 = rnd.nextInt(12)
                val j2 = 13 + rnd.nextInt(12)
                for (j in intArrayOf(j1, j2)) { bits[b + j] = bits[b + j] xor 1; bits[b + j + 1] = bits[b + j + 1] xor 1; rel[b + j] = 0.1f }
            }
            b += 26
        }
        for (i in bits.indices) d.pushBit(bits[i], rel[i])
        assertEquals(ps, d.info.ps)
        assertEquals(rt, d.info.radioText)
    }

    @Test fun noiseShowsNothing() {
        val d = RdsDecoder()
        val rnd = java.util.Random(3)
        repeat(200_000) { d.pushBit(rnd.nextInt(2), rnd.nextFloat()) }
        assertEquals("", d.info.ps)
        assertEquals("", d.info.radioText)
    }

    private class Heard(val left: FloatArray, val right: FloatArray, val rx: ListenReceiver)

    private fun listen(iq: ByteArray, offsetHz: Double = 300_000.0): Heard {
        val l = ArrayList<Float>()
        val r = ArrayList<Float>()
        val rx = ListenReceiver { _, _ -> }
        rx.mode = ListenMode.Wfm
        rx.offsetHz = offsetHz
        rx.stereoOut = { b, n -> for (i in 0 until n) { l += b[2 * i]; r += b[2 * i + 1] } }
        var off = 0
        while (off < iq.size) {
            val k = minOf(131_072, iq.size - off)
            rx.feed(iq.copyOfRange(off, off + k), k)
            off += k
        }
        return Heard(l.toFloatArray(), r.toFloatArray(), rx)
    }

    /** Power of [hz] in the last [seconds] of [x] (50 kS/s), Goertzel. */
    private fun tone(x: FloatArray, hz: Double, seconds: Double = 1.0): Double {
        val n = (seconds * ListenReceiver.AUDIO_RATE).toInt()
        val w = 2 * PI * hz / ListenReceiver.AUDIO_RATE
        val k = 2 * cos(w)
        var s1 = 0.0
        var s2 = 0.0
        for (i in x.size - n until x.size) { val s0 = x[i] + k * s1 - s2; s2 = s1; s1 = s0 }
        return (s1 * s1 + s2 * s2 - k * s1 * s2) / n / n
    }

    private fun db(a: Double, b: Double) = 10 * log10(a / b)

    @Test fun stereoStationIsSeparatedWithItsRds() {
        val sym = RdsGen.symbols(RdsGen.bits(cycle(12)))
        val h = listen(RdsGen.station(3.0, stereo = true, symbols = sym, cnrDb = 40.0))
        assertTrue(h.rx.fm.pilotLocked)
        assertTrue("blend ${h.rx.fm.blend}", h.rx.fm.stereo)
        val sepL = db(tone(h.left, 1_000.0), tone(h.right, 1_000.0))
        val sepR = db(tone(h.right, 2_500.0), tone(h.left, 2_500.0))
        assertTrue("left $sepL dB", sepL > 30)
        assertTrue("right $sepR dB", sepR > 30)
        val info = h.rx.fm.rds.info
        assertEquals(ps, info.ps)
        assertEquals(pi, info.pi)
    }

    @Test fun rdsInQuadratureWithThePilot() {
        val sym = RdsGen.symbols(RdsGen.bits(cycle(12)))
        val h = listen(RdsGen.station(3.0, stereo = true, symbols = sym, cnrDb = 40.0, quadrature = true, seed = 5))
        assertEquals(ps, h.rx.fm.rds.info.ps)
        assertTrue(h.rx.fm.rds.info.okPct > 90)
    }

    /** No pilot: mono, the same on both sides, and RDS on its own 57 kHz oscillator. */
    @Test fun monoStationWithRds() {
        val sym = RdsGen.symbols(RdsGen.bits(cycle(12)))
        val h = listen(RdsGen.station(3.0, stereo = false, symbols = sym, cnrDb = 40.0, seed = 6))
        assertFalse(h.rx.fm.pilotLocked)
        assertFalse(h.rx.fm.stereo)
        for (i in h.left.size - 1_000 until h.left.size) assertEquals(h.left[i], h.right[i], 1e-6f)
        assertEquals(ps, h.rx.fm.rds.info.ps)
    }

    /** Another station: what the last one sent is forgotten. */
    @Test fun anotherStationStartsOver() {
        val sym = RdsGen.symbols(RdsGen.bits(cycle(12)))
        val h = listen(RdsGen.station(2.5, stereo = true, symbols = sym, cnrDb = 40.0))
        assertEquals(ps, h.rx.fm.rds.info.ps)
        h.rx.stationHz = 95_100_000L
        val quiet = ByteArray(20_000)
        h.rx.feed(quiet, quiet.size)
        assertEquals("", h.rx.fm.rds.info.ps)
        assertFalse(h.rx.fm.pilotLocked)
    }

    /** A weak station: the difference signal, which carries most of the hiss, is left out; the sound stays. */
    @Test fun weakStationGoesToMono() {
        val h = listen(RdsGen.station(3.0, stereo = true, symbols = null, cnrDb = 12.0, seed = 7))
        assertFalse("blend ${h.rx.fm.blend} at ${h.rx.fm.pilotSnrDb} dB", h.rx.fm.stereo)
        assertTrue(tone(h.left, 1_000.0) > 1e-3)
    }

    /** Stereo comes in with the signal: mono at 8 dB of carrier to noise, part of the difference at 16, all of it at 30. */
    @Test fun blendFollowsTheSignal() {
        for ((cnr, range) in listOf(8.0 to 0f..0.1f, 16.0 to 0.3f..0.8f, 30.0 to 0.9f..1f)) {
            val h = listen(RdsGen.station(1.5, stereo = true, symbols = null, cnrDb = cnr, seed = 9))
            assertTrue("blend ${h.rx.fm.blend} at $cnr dB (pilot ${h.rx.fm.pilotSnrDb} dB)", h.rx.fm.blend in range)
        }
    }
}
