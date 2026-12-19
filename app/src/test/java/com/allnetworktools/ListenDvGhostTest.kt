package com.allnetworktools

import com.allnetworktools.data.sdr.DStar
import com.allnetworktools.data.sdr.M17
import com.allnetworktools.data.sdr.Nxdn
import com.allnetworktools.data.sdr.NxdnEvent
import com.allnetworktools.data.sdr.NxdnReader
import com.allnetworktools.data.sdr.P25
import com.allnetworktools.data.sdr.Ysf
import com.allnetworktools.data.sdr.PmrChannel
import com.allnetworktools.data.sdr.PmrEvent
import com.allnetworktools.data.sdr.kaiserLowPass
import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/** An FM carrier of amplitude [amp] over complex noise of rms 1, its deviation (Hz) [dev] at sample n, as Listen's DV path demodulates it at 50 kS/s. */
internal object FmAir {
    fun hz(n: Int, amp: Double, seed: Long, cutHz: Double = 6_500.0, dev: (Int) -> Double): FloatArray {
        val rate = 50_000.0
        val g = java.util.Random(seed)
        val h = kaiserLowPass(63, cutHz / rate)
        val br = FloatArray(2 * h.size); val bi = FloatArray(2 * h.size)
        var pos = 0
        var ph = 0.0
        var pr = 0f; var pi = 0f
        val out = FloatArray(n)
        for (i in 0 until n) {
            ph += 2 * PI * dev(i) / rate
            val zr = (amp * cos(ph) + g.nextGaussian()).toFloat()
            val zi = (amp * sin(ph) + g.nextGaussian()).toFloat()
            br[pos] = zr; br[pos + h.size] = zr; bi[pos] = zi; bi[pos + h.size] = zi
            if (++pos == h.size) pos = 0
            var cr = 0f; var ci = 0f
            for (k in h.indices) { cr += h[k] * br[pos + k]; ci += h[k] * bi[pos + k] }
            val dr = cr * pr + ci * pi
            val di = ci * pr - cr * pi
            pr = cr; pi = ci
            out[i] = (atan2(di, dr) * rate / (2 * PI)).toFloat()
        }
        return out
    }

    /** Speech-like: a pitch gliding 90-250 Hz and its harmonics falling off, in syllables, at up to [peak] Hz, with a CTCSS tone. */
    fun speech(seed: Long, peak: Double = 2_500.0, ctcss: Double = 88.5): (Int) -> Double {
        val r = java.util.Random(seed)
        var pitchPh = 0.0
        var pitch = 140.0
        var target = 140.0
        var env = 0.0
        var envTarget = 0.0
        val phases = DoubleArray(20)
        return { i ->
            if (i % 2_500 == 0) { target = 90 + 160 * r.nextDouble(); envTarget = if (r.nextDouble() < 0.75) 0.3 + 0.7 * r.nextDouble() else 0.0 }
            pitch += (target - pitch) * 0.0005
            env += (envTarget - env) * 0.002
            pitchPh += 2 * PI * pitch / 50_000
            var s = 0.0
            for (k in 1..20) { if (k * pitch > 3_400) break; s += sin(k * pitchPh + phases[k - 1]) / k }
            peak * env * s / 1.6 + 300 * sin(2 * PI * ctcss * i / 50_000)
        }
    }
}

/**
 * Issue #40: Listen's DV mode played sounds with no digital voice on the air. Long stretches of noise, analogue FM
 * (speech, tones) and other digital systems through the DV path (every decoder it runs: DMR, dPMR, NXDN 48 and 96, YSF,
 * P25, D-STAR, M17): the voice frames that came out. Before: 18 and 27 frames in a minute of noise (a DMR voice sync
 * found by chance, its superframe of noise played), 18 in 30 s of analogue speech and 28 in 30 s of other 4FSK (an
 * NXDN SACCH passing its 6-bit CRC by chance opened eight frames); now none.
 */
class ListenDvGhostTest {
    private fun dv(x: FloatArray): Pair<Int, Int> {
        var frames = 0
        var audible = 0
        val ch = PmrChannel(0L, 0.0, false, allDigital = true) { e ->
            if (e is PmrEvent.Voice) { frames++; if (sqrt(e.pcm.map { it * it }.average()) > 1e-3) audible++ }
        }
        for (v in x) ch.pushFm(v)
        return frames to audible
    }

    private val sec = 50_000

    private fun none(what: String, x: FloatArray) {
        val (frames, audible) = dv(x)
        println("DV ghost $what: $frames frames, $audible audible")
        assertEquals(what, 0, frames)
    }

    @Test fun noiseGivesNoVoice() {
        none("noise, 6.5 kHz channel, 60 s", FmAir.hz(60 * sec, 0.0, 1) { 0.0 })
        none("noise, 4.5 kHz channel, 60 s", FmAir.hz(60 * sec, 0.0, 2, 4_500.0) { 0.0 })
        none("weak carrier, 30 s", FmAir.hz(30 * sec, 0.8, 3) { 0.0 })
        none("carrier, 30 s", FmAir.hz(30 * sec, 1.5, 4) { 0.0 })
    }

    @Test fun analogueGivesNoVoice() {
        for (amp in listOf(0.7, 1.5, 5.0)) none("speech at $amp, 30 s", FmAir.hz(30 * sec, amp, 5) { FmAir.speech(6)(it) })
        none("1 kHz tone, 20 s", FmAir.hz(20 * sec, 4.0, 7) { 3_000 * sin(2 * PI * 1_000 * it / 50_000) })
        none("sweep, 20 s", FmAir.hz(20 * sec, 4.0, 8) { val t = (it % sec) / 50_000.0; 3_000 * sin(2 * PI * (300 * t + 1_350 * t * t)) })
    }

    @Test fun otherDigitalGivesNoVoice() {
        val rnd = java.util.Random(9)
        none("random 4FSK at 4800, 30 s", FskAir.hz(IntArray(4800 * 30) { intArrayOf(-3, -1, 1, 3)[rnd.nextInt(4)] }, 4800.0, 600.0, 3.0, 10, cutHz = 6_500.0))
        none("random 4FSK at 2400, 30 s", FskAir.hz(IntArray(2400 * 30) { intArrayOf(-3, -1, 1, 3)[rnd.nextInt(4)] }, 2400.0, 350.0, 3.0, 11, cutHz = 6_500.0))
        val ds = DStar.transmission(DStar.Header(intArrayOf(0, 0, 0), "DIRECT  ", "DIRECT  ", "CQCQCQ", "F4ABC", "ID51"), "Hello", 300)
        none("D-STAR", FskAir.hz(IntArray(ds.size) { if (ds[it] == 1) 1 else -1 }, 4800.0, 1_200.0, 3.0, 12, cutHz = 6_500.0, rrc = false))
        none("M17", FskAir.hz(M17.streamSymbols(M17.Lsf("@ALL", "F4ABC", M17.makeType(true, 2, 0, 0, 3), IntArray(14)), 150), 4800.0, 800.0, 3.0, 13, cutHz = 6_500.0))
    }

    /** Each system's call through the whole DV path: its own frames, none more from the other decoders. */
    @Test fun eachCallGivesItsOwnFramesOnly() {
        val ysf = ArrayList<Int>()
        ysf += Ysf.headerFrame(0, "ALL", "F4ABC").toList()
        for (fn in 0 until 6) ysf += Ysf.vd2Frame(fn, ByteArray(10)) { i -> IntArray(49) { (it + i + fn) % 2 } }.toList()
        ysf += Ysf.headerFrame(2, "ALL", "F4ABC").toList()
        assertEquals(30, dv(FskAir.hz(ysf.toIntArray(), 4800.0, 900.0, 4.0, 20, cutHz = 6_500.0)).first)
        val steady = ImbeFrames.frame(ImbeFrames.params(60, 1, 30, kotlin.random.Random(1)))
        val lc = P25.Lc(P25.LC_GROUP, 0, 0x00, 101, 7001)
        val p25 = ArrayList<Int>()
        for (k in 0 until 6) p25 += (if (k % 2 == 0) P25Air.ldu(0x293, P25.LDU1, P25Air.lcHex(lc), List(9) { steady }) else P25Air.ldu(0x293, P25.LDU2, P25Air.esHex(0x80, 0), List(9) { steady })).toList()
        p25 += P25Air.tdu(0x293).toList()
        assertEquals(54, dv(FskAir.hz(p25.toIntArray(), 4800.0, 600.0, 4.0, 21, cutHz = 6_500.0)).first)
        for (rate in intArrayOf(2400, 4800)) {
            val nx = Nxdn.callSymbols(Nxdn.Msg(Nxdn.VCALL, callType = 1, src = 1001, dst = 200), 5, 3) { f -> IntArray(72) { (f * 7 + it * 13) % 2 } }
            assertEquals("NXDN at $rate", 48, dv(FskAir.hz(nx, rate.toDouble(), NxdnReader.outerHz(rate) / 3, 4.0, 22L + rate, cutHz = 6_500.0)).first)
        }
    }

    /**
     * An NXDN call joined late (no header): its first SACCH is held until a second one confirms it, and the voice of
     * the frames between is played then, not lost.
     */
    @Test fun lateNxdnCallKeepsItsVoice() {
        for (rate in intArrayOf(2400, 4800)) {
            val all = Nxdn.callSymbols(Nxdn.Msg(Nxdn.VCALL, callType = 1, src = 1001, dst = 200), 5, 3) { f -> IntArray(72) { (f * 7 + it * 13) % 2 } }
            val sym = all.copyOfRange(24 + Nxdn.FRAME, all.size - Nxdn.FRAME)
            var voice = 0
            val rx = NxdnReader { if (it is NxdnEvent.Voice) voice++ }
            for (x in FskAir.hz(sym, rate.toDouble(), NxdnReader.outerHz(rate) / 3, 4.0, 30L + rate)) rx.push(x)
            assertEquals("rate $rate", 48, voice)
        }
    }
}
