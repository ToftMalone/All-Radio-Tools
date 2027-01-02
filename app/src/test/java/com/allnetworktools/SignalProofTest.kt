package com.allnetworktools

import com.allnetworktools.data.sdr.AisReceiver
import com.allnetworktools.data.sdr.IqCapture
import com.allnetworktools.data.sdr.LoraReceiver
import com.allnetworktools.data.sdr.ModeS
import com.allnetworktools.data.sdr.SignalId
import com.allnetworktools.data.sdr.SignalProof
import com.allnetworktools.data.sdr.SignalScope
import com.allnetworktools.data.sdr.Tetrapol
import com.allnetworktools.data.sdr.TetrapolReceiver
import com.allnetworktools.data.sdr.Zigbee
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** From the samples around the marker to a name: real frames on the air are read and named, noise proves nothing. */
class SignalProofTest {
    private class Verdict(val best: SignalId.Guess, val all: List<SignalId.Guess>, val proof: SignalProof.Proof?, val label: String)

    private fun verdict(cap: IqCapture, hz: Double): Verdict {
        val m = SignalId.measure(SignalLab.view(cap), ((hz - (cap.centreHz - cap.rate / 2)) / cap.rate).toFloat(), cap.centreHz, cap.rate)
        val t = SignalScope.examine(cap, m.hz.toDouble(), m.bwHz, 3 * m.resolutionHz)
        val p = if (t.present) SignalProof.prove(cap, t) else null
        val g = SignalId.identify(m, 3, t, p)
        return Verdict(g.first(), g, p, t.label())
    }

    /** The samples [re], [im] at [from] per second, as a wave (linear between them: they are well oversampled or at the air's rate). */
    private fun wave(re: FloatArray, im: FloatArray, from: Double, gain: Double = 1.0) = SignalLab.Wave { t ->
        val u = t * from; val k = u.toInt(); val f = u - k
        if (k + 1 >= re.size) 0.0 to 0.0 else gain * (re[k] * (1 - f) + re[k + 1] * f) to gain * (im[k] * (1 - f) + im[k + 1] * f)
    }

    private fun check(key: String, w: SignalLab.Wave, hz: Double, width: Double, seconds: Double, rate: Double = 2e6, snr: Double = 16.0, off: Double = 230e3, detail: String = "") {
        val v = verdict(SignalLab.air(w, rate, seconds, off, snr, width, hz - off), hz)
        assertNotNull(v.label, v.proof); assertEquals(key, v.best.kind.key); assertEquals(1.0, v.best.confidence, 0.0)
        assertTrue(v.proof!!.detail, detail in v.proof.detail)
    }

    @Test fun dmr() {
        val s = DmrStressTest().repeater(1.6, kotlin.random.Random(3), 0.0)
        check("dmr", symbols(s, 4800.0, 648.0), 439.5e6, 9e3, 1.5)
    }

    /** Four-level symbols (±1, ±3) of [unit] Hz each. */
    private fun symbols(s: IntArray, baud: Double, unit: Double): SignalLab.Wave {
        val os = 40
        val n = s.size * os
        val ph = DoubleArray(n + 1)
        for (i in 0 until n) {
            val u = i.toDouble() / os; val k = u.toInt(); val x = u - k
            val w = if (x < 0.4 && k > 0) 0.5 - 0.5 * kotlin.math.cos(Math.PI * x / 0.4) else 1.0
            ph[i + 1] = ph[i] + 2 * Math.PI * unit * (s[k] * w + s[maxOf(0, k - 1)] * (1 - w)) / baud / os
        }
        return SignalLab.Wave { t -> val u = (t * baud * os).coerceIn(0.0, n - 1.0); val k = u.toInt(); val p = ph[k] + (ph[k + 1] - ph[k]) * (u - k); kotlin.math.cos(p) to kotlin.math.sin(p) }
    }

    @Test fun tetra() {
        val (re, im) = TetraTest().stream(90)
        check("tetra", up(re, im, 72_000.0), 392.5e6, 25e3, 1.1, detail = "208-")
    }

    /**
     * A fifth of a second with one synchronisation burst, 8 dB over the noise: read from its first slots on. (Nothing
     * was proved under some 12 dB before.)
     */
    @Test fun tetraFromAShortWeakCapture() {
        val (re, im) = TetraTest().stream(24)
        check("tetra", up(re, im, 72_000.0), 392.5e6, 25e3, 0.2, snr = 8.0, detail = "208-1234")
    }

    @Test fun tetrapol() {
        // A group call every other frame. A wide capture holds a third of a second only, less than the usual look for the carrier.
        fun frames(n: Int): ByteArray {
            val t = Tetrapol.buildGroupActivation(2345, 120, 61, 0x21)
            val call = Tetrapol.blockFrames(Tetrapol.buildHdlc(0, 0, 0, Tetrapol.CMD_UI, Tetrapol.uiInfo(t, 16), 16), 73)
            return (0 until n).fold(ByteArray(0)) { a, i -> a + Tetrapol.encodeData(call[i % 2], Tetrapol.UHF) }
        }
        for (s in doubleArrayOf(0.33, 1.5)) {
            val (re, im) = TetrapolReceiver.modulate(frames((s * 50).toInt() + 2))
            check("tetrapol", up(re, im, 64_000.0), 392.5e6, 8e3, s)
        }
    }

    /** Band-limited samples brought to a rate where straight lines join them. */
    private fun up(re: FloatArray, im: FloatArray, rate: Double): SignalLab.Wave {
        val k = 16; val half = 12
        val a = FloatArray(re.size * k); val b = FloatArray(a.size)
        val h = Array(k) { p -> FloatArray(2 * half) { j -> val x = j - (half - 1) - p.toDouble() / k; ((if (kotlin.math.abs(x) < 1e-9) 1.0 else kotlin.math.sin(Math.PI * x) / (Math.PI * x)) * (0.5 + 0.5 * kotlin.math.cos(Math.PI * x / half))).toFloat() } }
        for (i in a.indices) { val c = i / k; val t = h[i % k]; var r = 0f; var q = 0f; for (j in t.indices) { val at = c + j - (half - 1); if (at in re.indices) { r += t[j] * re[at]; q += t[j] * im[at] } }; a[i] = r; b[i] = q }
        return wave(a, b, rate * k)
    }

    @Test fun gsm() {
        val (re, im) = GsmrTest().carrier(21, 51L * 100 + 40, 131, 4321, 2_600_000)
        check("gsmr", wave(re, im, 4_333_333.0), 921.8e6, 200e3, 0.59, detail = "BSIC 21")
        check("gsm", wave(re, im, 4_333_333.0), 942.8e6, 200e3, 0.59, detail = "BSIC 21")
    }

    @Test fun pager() {
        val t = PocsagTest()
        val bits = t.transmission(t.pages)
        check("pocsag", symbols(IntArray(bits.size) { if (bits[it]) -1 else 1 }, 1200.0, 4500.0), 466.075e6, 12e3, 1.4, detail = "1200 Bd")
    }

    @Test fun aircraft() {
        val msgs = List(12) { listOf("8D4840D6202CC371C32CE0576098", "8D40621D58C382D690C8AC2863A7")[it % 2] }.map { ModeS.fromHex(it) }
        val b = AdsbTest().waveform(msgs, 60.0, 6.0, 35_000.0, 4)
        val v = verdict(IqCapture(b, b.size, 2e6, 1090e6), 1090e6)
        assertEquals("adsb", v.best.kind.key); assertNotNull(v.proof)
    }

    @Test fun ais() {
        val a = AisTest()
        val bits = a.frameBits(a.type1(227123456, 48.3830, -4.4950, 12.3, 87.5, 90))
        val b = a.waveform(bits, bits, noise = 8.0, seed = 5)
        // The capture is tuned a quarter of the rate under 162 MHz, as the generator has it.
        val v = verdict(IqCapture(b, b.size, AisReceiver.SAMPLE_RATE, 162e6 - AisReceiver.SAMPLE_RATE / 4), 161.975e6)
        assertEquals("ais", v.best.kind.key); assertTrue(v.proof?.detail.orEmpty(), "227123456" in v.proof?.detail.orEmpty())
    }

    @Test fun loraNetworks() {
        for ((sync, key, hz) in listOf(Triple(0x2B, "meshtastic", 869.525e6), Triple(0x34, "lorawan", 868.1e6), Triple(0x12, "lora_aprs", 433.775e6))) {
            val bw = if (key == "meshtastic") 250e3 else 125e3
            val (re, im) = LoraTx.waveform(LoraTx.symbols(ByteArray(30) { (it * 37).toByte() }, 9, 1), 9, bw, 2e6, syncWord = sync)
            check(key, { t -> val i = Math.round((t - 0.05) * 2e6).toInt(); if (i in re.indices) re[i] to im[i] else 0.0 to 0.0 }, hz, bw, re.size / 2e6 + 0.1, snr = 8.0)
        }
        assertEquals(2, LoraReceiver.OS)
    }

    @Test fun zigbee() {
        val data = Zigbee.buildMac(Zigbee.DATA, 9, 0x1A62, 0x0000, 0x4321, byteArrayOf(0x08, 0x02, 0, 0, 0x21, 0x43, 0x1E, 0x05, 0x28, 1, 2, 3, 4, 5, 6, 7, 8, 9))
        val (re, im) = ZigbeeTest().modulate(data, 20e6, 20e3, 0)
        check("zigbee", { t -> val i = Math.round((t % 0.005) * 20e6).toInt(); if (i in re.indices) re[i] to im[i] else 0.0 to 0.0 }, 2425e6, 2e6, 0.05, rate = 10e6, off = 1.5e6)
    }

    @Test fun dab() {
        val (re, im) = DabTest().air(6)
        check("dab", up(re, im, 2.048e6), 220.352e6, 1.54e6, 0.5, rate = 5e6, snr = 14.0)
    }

    /** Noise, plain voice and carriers, all over the bands: nothing is read in them. */
    @Test fun nothingIsProvedByNoise() {
        val places = listOf(145.5e6 to 12e3, 392.5e6 to 25e3, 433.92e6 to 100e3, 446.1e6 to 9e3, 868.3e6 to 120e3, 466.1e6 to 12e3, 131.525e6 to 8e3, 403e6 to 10e3, 942.8e6 to 200e3, 162.025e6 to 12e3)
        for ((i, p) in places.withIndex()) {
            val v = verdict(SignalLab.air(SignalLab.hiss(p.second, 0.8, i + 1L), 2e6, 0.7, 230e3, 14.0, p.second, p.first - 230e3), p.first)
            assertNull("${p.first}", v.proof)
        }
        val v = verdict(SignalLab.air(SignalLab.fm(3500.0, 1.3) { SignalLab.voice(it) }, 2e6, 1.2, 230e3, 16.0, 11e3, 446.1e6 - 230e3), 446.1e6)
        assertNull(v.proof); assertEquals("pmr446", v.best.kind.key)
    }

    /** What cannot be read is still told by how it is made: the same channel of the 2 m band, three different signals. */
    @Test fun theModulationDecides() {
        fun at(w: SignalLab.Wave, hz: Double, width: Double, rate: Double = 2e6, s: Double = 1.0) = verdict(SignalLab.air(w, rate, s, 230e3, 16.0, width, hz - 230e3), hz)
        assertEquals("ham2m", at(SignalLab.fm(3500.0, 1.1) { SignalLab.voice(it) }, 145.5e6, 11e3).best.kind.key)
        assertEquals("dmr", at(SignalLab.fsk(4800.0, 1944.0, 4, 1.1), 170.3e6, 9e3).best.kind.key)
        assertEquals("nfm", at(SignalLab.fm(3500.0, 1.1) { SignalLab.voice(it) }, 170.3e6, 11e3).best.kind.key)
        val vor = at(SignalLab.am { t -> 0.3 * kotlin.math.sin(2 * Math.PI * 30 * t) + 0.3 * kotlin.math.sin(2 * Math.PI * 9960 * t + 16 * kotlin.math.sin(2 * Math.PI * 30 * t)) }, 113.3e6, 25e3)
        assertEquals("vor", vor.best.kind.key); assertTrue(vor.best.confidence > 0.8)
        assertEquals("fm", at(SignalLab.fm(75000.0, 1.1) { t -> 0.75 * SignalLab.voice(t) + 0.09 * kotlin.math.sin(2 * Math.PI * 19000 * t) }, 99.5e6, 180e3).best.kind.key)
        assertEquals("lte", at(SignalLab.ofdm(300, 1 / 15e3, 4.7e-6, 10e6, 0.06), 806e6, 4.5e6, 10e6, 0.06).all.first { it.kind.key == "lte" }.kind.key)
    }
}
