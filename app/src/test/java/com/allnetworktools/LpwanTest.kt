package com.allnetworktools

import com.allnetworktools.data.sdr.LoraWan
import com.allnetworktools.data.sdr.LpwanEvent
import com.allnetworktools.data.sdr.LpwanReceiver
import com.allnetworktools.data.sdr.Sigfox
import java.util.Random
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** A LoRaWAN uplink and a Sigfox uplink in one capture of the 868 MHz band. */
class LpwanTest {
    // Unconfirmed data up from 26011234 (The Things Network), ADR, FCnt 42, port 1, four encrypted bytes, MIC.
    private val up = byteArrayOf(0x40, 0x34, 0x12, 0x01, 0x26, 0x80.toByte(), 0x2A, 0x00, 0x01, 0x11, 0x22, 0x33, 0x44, 0x5A, 0x6B, 0x7C, 0x0D)

    @Test
    fun lorawanFields() {
        val f = LoraWan.parse(up)!!
        assertEquals(LoraWan.Type.UnconfirmedUp, f.type)
        assertEquals(0x26011234, f.devAddr)
        assertEquals(42, f.fCnt)
        assertEquals(1, f.fPort)
        assertEquals(4, f.payloadLen)
        assertTrue(f.adr)
        assertEquals("The Things Network", LoraWan.network(f.devAddr!!))
        // From the LoRa Alliance's NetID table: Orange 1E000000/7, Bouygues Telecom 0E000000/7 (NetID 7, not 0x0B,
        // which is Everynet), a type 6 NetID (C00058, FC016000/22), and an unassigned range.
        assertEquals("Orange", LoraWan.network(0x1F123456))
        assertEquals("Bouygues Telecom", LoraWan.network(0x0E654321))
        assertEquals("Everynet", LoraWan.network(0x16000001))
        assertEquals("The Things Network", LoraWan.network(0xFC0161AB.toInt()))
        assertNull(LoraWan.network(0x0A000000))
        val join = ByteArray(23) { it.toByte() }
        val j = LoraWan.parse(join)!!
        assertEquals(LoraWan.Type.JoinRequest, j.type)
        assertEquals("100F0E0D0C0B0A09", j.devEui)
        assertNull(LoraWan.parse(byteArrayOf(0x41) + ByteArray(15)))
    }

    @Test
    fun sigfoxFrames() {
        for (rank in 1..3) for (len in listOf(0, 1, 4, 8, 12)) {
            val p = ByteArray(len) { (it * 7 + 1).toByte() }
            val bits = Sigfox.buildFrame(0x1A2B3C, 77, p, rank)
            val u = Sigfox.parse(bits, Sigfox.PREAMBLE)
            assertNotNull("rank $rank len $len", u)
            assertEquals(0x1A2B3C, u!!.id)
            assertEquals(77, u.counter)
            assertArrayEquals(p, u.payload)
            assertEquals(rank, u.rank)
        }
    }

    @Test
    fun hearsBoth() {
        val rate = 1_000_000.0
        val total = (rate * 3.2).toInt()
        val sym = LoraTx.symbols(up, 9, 1, hasCrc = true)
        val (lr, li) = LoraTx.waveform(sym, 9, 125_000.0, rate, syncWord = 0x34, preamble = 8, delayChips = 40_000.0, cfoHz = 2_000.0, mixHz = 200_000.0, tailChips = 0.0, amplitude = 1.0)
        val sig = Sigfox.buildFrame(0x00C0FFEE, 1234, byteArrayOf(0x12, 0x34, 0x56, 0x78), 1)
        // D-BPSK at 100 bit/s: a phase inversion for each 0 bit, on 868.150 MHz.
        val s = IntArray(sig.size + 1) { 1 }
        for (i in sig.indices) s[i + 1] = if (sig[i] == 1) s[i] else -s[i]
        val sStart = (rate * 0.8).toInt()
        val spb = rate / 100
        val rnd = Random(3)
        val re = FloatArray(total)
        val im = FloatArray(total)
        for (i in 0 until total) {
            var a = 0.0; var b = 0.0
            if (i < lr.size) { a += lr[i]; b += li[i] }
            val k = i - sStart
            if (k >= 0 && k < s.size * spb) {
                val ph = 2 * PI * (-150_000.0) * i / rate
                val v = 0.5 * s[(k / spb).toInt()]
                a += v * cos(ph); b += v * sin(ph)
            }
            re[i] = (a + 0.1 * rnd.nextGaussian()).toFloat(); im[i] = (b + 0.1 * rnd.nextGaussian()).toFloat()
        }
        val ev = ArrayList<LpwanEvent>()
        val rx = LpwanReceiver { ev += it }
        rx.feedComplex(re, im, total)
        val lora = ev.filterIsInstance<LpwanEvent.Lora>()
        assertEquals(1, lora.size)
        assertEquals(868_500_000L, lora[0].hz)
        assertEquals(9, lora[0].sf)
        assertEquals(0x34, lora[0].frame.syncWord)
        assertEquals(0x26011234, lora[0].lorawan?.devAddr)
        val sf = ev.filterIsInstance<LpwanEvent.SigfoxUp>()
        assertEquals(1, sf.size)
        assertEquals("00C0FFEE", sf[0].up.idHex)
        assertEquals(1234, sf[0].up.counter)
        assertEquals(868_150_000.0, sf[0].hz, 50.0)
    }

    @Test
    fun macCommandsAndDownlinks() {
        // uplink with DevStatusAns (battery 127, margin -5) and LinkCheckReq in FOpts
        val upMac = byteArrayOf(0x40, 0x34, 0x12, 0x01, 0x26, 0x04, 0x07, 0x00, 0x06, 0x7F, 0x3B, 0x02, 0x01, 0x11, 0x22, 0x33, 0x44, 0x55)
        val w = LoraWan.parse(upMac)!!
        assertEquals(listOf("DevStatusAns", "LinkCheckReq"), w.mac.map { it.name })
        assertEquals(127, w.mac[0].battery)
        assertEquals(-5, w.mac[0].margin)
        // a downlink with LinkCheckAns (margin 20 dB, 3 gateways), sent with inverted chirps and no payload CRC
        val down = byteArrayOf(0x60, 0x34, 0x12, 0x01, 0x26, 0x03, 0x05, 0x00, 0x02, 0x14, 0x03, 0x1A, 0x2B, 0x3C, 0x4D)
        assertEquals(3, LoraWan.parse(down)!!.mac[0].gateways)
        val rate = 1_000_000.0
        val total = (rate * 1.2).toInt()
        val sym = LoraTx.symbols(down, 8, 1, hasCrc = false)
        val (lr, li) = LoraTx.waveform(sym, 8, 125_000.0, rate, syncWord = 0x34, preamble = 8, delayChips = 20_000.0, cfoHz = 1_000.0, mixHz = -200_000.0, tailChips = 0.0, amplitude = 1.0)
        val rnd = Random(5)
        val re = FloatArray(total); val im = FloatArray(total)
        for (i in 0 until total) {
            val a = if (i < lr.size) lr[i].toDouble() else 0.0; val b = if (i < li.size) li[i].toDouble() else 0.0
            // the chirps the other way: the conjugate around the channel, which is 200 kHz below the centre
            val ph = 2 * PI * (-200_000.0) * i / rate
            val br = a * cos(-ph) - b * sin(-ph); val bi = a * sin(-ph) + b * cos(-ph)
            val cr = br; val cj = -bi
            re[i] = (cr * cos(ph) - cj * sin(ph) + 0.05 * rnd.nextGaussian()).toFloat()
            im[i] = (cr * sin(ph) + cj * cos(ph) + 0.05 * rnd.nextGaussian()).toFloat()
        }
        for (on in listOf(false, true)) {
            val ev = ArrayList<LpwanEvent>()
            val rx = LpwanReceiver(downlinks = on) { ev += it }
            rx.feedComplex(re, im, total)
            val got = ev.filterIsInstance<LpwanEvent.Lora>().filter { it.downlink }
            if (!on) assertTrue(got.isEmpty()) else {
                assertEquals(1, got.size)
                assertEquals(868_100_000L, got[0].hz)
                assertEquals(0x26011234, got[0].lorawan?.devAddr)
                assertEquals("LinkCheckAns", got[0].lorawan?.mac?.single()?.name)
            }
        }
    }

    /** The wide mode: 2 MS/s HackRF bytes centred on 867.8 MHz, LoRa on 867.3 and 868.5 MHz, Sigfox on 868.150 MHz. */
    @Test
    fun wideModeHearsTheEightChannels() {
        val rate = 2_000_000.0
        val total = (rate * 2.4).toInt()
        val sym = LoraTx.symbols(up, 9, 1, hasCrc = true)
        val (ar, ai) = LoraTx.waveform(sym, 9, 125_000.0, rate, syncWord = 0x34, preamble = 8, delayChips = 10_000.0, cfoHz = 1_500.0, mixHz = -500_000.0, tailChips = 0.0)
        val (br, bi) = LoraTx.waveform(sym, 9, 125_000.0, rate, syncWord = 0x34, preamble = 8, delayChips = 60_000.0, cfoHz = -2_000.0, mixHz = 700_000.0, tailChips = 0.0)
        val sig = Sigfox.buildFrame(0x00C0FFEE, 1234, byteArrayOf(0x12, 0x34, 0x56, 0x78), 1)
        val s = IntArray(sig.size + 1) { 1 }
        for (i in sig.indices) s[i + 1] = if (sig[i] == 1) s[i] else -s[i]
        val sStart = (rate * 0.6).toInt()
        val spb = rate / 100
        val rnd = Random(5)
        val bytes = ByteArray(2 * total)
        for (i in 0 until total) {
            var a = 0.0; var b = 0.0
            if (i < ar.size) { a += ar[i]; b += ai[i] }
            if (i < br.size) { a += br[i]; b += bi[i] }
            val k = i - sStart
            if (k >= 0 && k < s.size * spb) {
                val ph = 2 * PI * 350_000.0 * i / rate
                val v = 0.5 * s[(k / spb).toInt()]
                a += v * cos(ph); b += v * sin(ph)
            }
            bytes[2 * i] = (30 * a + 3 * rnd.nextGaussian()).toInt().coerceIn(-127, 127).toByte()
            bytes[2 * i + 1] = (30 * b + 3 * rnd.nextGaussian()).toInt().coerceIn(-127, 127).toByte()
        }
        val ev = ArrayList<LpwanEvent>()
        val rx = LpwanReceiver(wide = true) { ev += it }
        assertEquals(8, rx.channelsHz.size)
        var o = 0
        while (o < bytes.size) { val k = minOf(262_144, bytes.size - o); rx.feed(bytes.copyOfRange(o, o + k), k); o += k }
        rx.close()
        val lora = ev.filterIsInstance<LpwanEvent.Lora>().filter { it.frame.crcOk }
        assertEquals(listOf(867_300_000L, 868_500_000L), lora.map { it.hz }.sorted())
        assertTrue(lora.all { it.lorawan?.devAddr == 0x26011234 })
        val sf = ev.filterIsInstance<LpwanEvent.SigfoxUp>()
        assertEquals(1, sf.size)
        assertEquals("00C0FFEE", sf[0].up.idHex)
        assertEquals(868_150_000.0, sf[0].hz, 50.0)
    }

    /** Sigfox uplinks straight into the receiver at 200 kS/s, 2 kHz off centre, signal 1 and noise [noise] per sample. */
    private fun sigfoxHeard(noise: Double, trials: Int, rank: Int): Int {
        val fs = 200_000.0
        var ok = 0
        for (t in 1..trials) {
            val rnd = Random(t.toLong())
            val sig = Sigfox.buildFrame(0x00C0FFEE, t, byteArrayOf(0x12, 0x34, 0x56, 0x78), rank)
            val s = IntArray(sig.size + 1) { 1 }
            for (i in sig.indices) s[i + 1] = if (sig[i] == 1) s[i] else -s[i]
            val spb = fs / 100
            val lead = (fs * 0.3).toInt()
            val total = lead + (s.size * spb).toInt() + (fs * 0.5).toInt()
            val re = FloatArray(total); val im = FloatArray(total)
            val ph0 = rnd.nextDouble() * 2 * PI
            for (i in 0 until total) {
                val k = i - lead
                var a = 0.0; var b = 0.0
                if (k >= 0 && k < s.size * spb) { val ph = ph0 + 2 * PI * 2_000.0 * i / fs; a = s[(k / spb).toInt()] * cos(ph); b = s[(k / spb).toInt()] * sin(ph) }
                re[i] = (a + noise * rnd.nextGaussian()).toFloat(); im[i] = (b + noise * rnd.nextGaussian()).toFloat()
            }
            val got = ArrayList<Sigfox.Uplink>()
            val rx = com.allnetworktools.data.sdr.SigfoxReceiver(fs) { u, _ -> got += u }
            var o = 0
            while (o < total) { val n = minOf(16384, total - o); rx.feed(re.copyOfRange(o, o + n), im.copyOfRange(o, o + n), n); o += n }
            got.forEach { assertTrue("a wrong uplink", it.idHex == "00C0FFEE" && it.counter == t) }
            if (got.isNotEmpty()) ok++
        }
        return ok
    }

    /** Near the threshold, mending never loses an uplink nor forges one (Sigfox is mostly lost earlier, to detection). */
    @Test
    fun softMendingNeverForgesAnUplink() {
        SoftGain.measure("Sigfox", 0) { sigfoxHeard(13.0, 20, 1) }
    }
}
