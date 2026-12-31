package com.allnetworktools

import com.allnetworktools.data.sdr.Fft
import com.allnetworktools.data.sdr.Ofdm
import com.allnetworktools.data.sdr.OfdmFrame
import com.allnetworktools.data.sdr.OfdmReceiver
import com.allnetworktools.data.sdr.PadButton
import com.allnetworktools.data.sdr.Viterbi7
import com.allnetworktools.data.sdr.Wifi80211
import com.allnetworktools.data.sdr.XboxRadio
import com.allnetworktools.data.sdr.XboxWatch
import java.util.Random
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** An 802.11a/g transmitter and the Xbox frames, for the tests. */
internal object OfdmAir {
    private const val N = 64

    private fun time(car: Map<Int, Pair<Float, Float>>): Pair<FloatArray, FloatArray> {
        // Inverse transform through the forward one: conjugate in, conjugate out.
        val r = FloatArray(N); val i = FloatArray(N)
        car.forEach { (k, v) -> r[k and 63] = v.first; i[k and 63] = -v.second }
        Fft(N).forward(r, i)
        val g = 1 / sqrt(52f)
        for (n in 0 until N) { r[n] *= g; i[n] *= -g }
        return r to i
    }

    /** The frame at 20 MS/s, mean power 1. */
    fun frame(mpdu: ByteArray, mbps: Int, seed: Int = 0x5D, ht: Int? = null, short: Boolean = false, aggregated: Boolean = false): Pair<FloatArray, FloatArray> {
        val re = ArrayList<Float>(); val im = ArrayList<Float>()
        fun put(t: Pair<FloatArray, FloatArray>, from: Int, n: Int) { for (k in 0 until n) { re += t.first[(from + k) and 63]; im += t.second[(from + k) and 63] } }
        val a = sqrt(13f / 6f)
        val plus = setOf(-24, -16, -4, 12, 16, 20, 24)
        put(time((-24..24 step 4).filter { it != 0 }.associateWith { if (it in plus) a to a else -a to -a }), 0, 160)
        val lt = time((-26..26).associateWith { Ofdm.LONG[it + 26].toFloat() to 0f })
        put(lt, 32, 160)
        var n = 0
        fun symbol(coded: ByteArray, m: com.allnetworktools.data.sdr.OfdmMode, quarter: Boolean = false, gi: Int = 16) {
            val x = ByteArray(coded.size)
            for (k in coded.indices) x[m.map[k]] = coded[k]
            val car = HashMap<Int, Pair<Float, Float>>()
            // Gray: the first bit is the side, the next ones how far.
            fun level(at: Int): Float = when (m.bpsc) {
                4 -> floatArrayOf(-3f, -1f, 3f, 1f)[2 * x[at] + x[at + 1]] / sqrt(10f)
                else -> floatArrayOf(-7f, -5f, -1f, -3f, 7f, 5f, 1f, 3f)[4 * x[at] + 2 * x[at + 1] + x[at + 2]] / sqrt(42f)
            }
            for (d in m.carriers.indices) {
                val b = d * m.bpsc
                car[m.carriers[d]] = when (m.bpsc) {
                    1 -> (2f * x[b] - 1).let { if (quarter) 0f to it else it to 0f }
                    2 -> (2f * x[b] - 1) / sqrt(2f) to (2f * x[b + 1] - 1) / sqrt(2f)
                    else -> level(b) to level(b + m.bpsc / 2)
                }
            }
            for (j in 0 until 4) car[Ofdm.PILOTS[j]] = (Ofdm.POLARITY[n % 127] * Ofdm.PILOT_SIGN[if (m.ht) (n - 3 + j) % 4 else j]).toFloat() to 0f
            n++
            put(time(car), 64 - gi, 64 + gi)
        }
        val slow = Ofdm.RATES.getValue(0b1101)
        val m = if (ht != null) Ofdm.HT[ht] else Ofdm.RATES.values.first { it.mbps == mbps }
        val total = 16 + 8 * mpdu.size + 6
        val count = (total + m.data - 1) / m.data
        val v = Viterbi7(Viterbi7.WIFI)
        fun number(b: ByteArray, at: Int, bits: Int, x: Int) { for (i in 0 until bits) b[at + i] = ((x shr i) and 1).toByte() }
        val sig = ByteArray(24)
        val rate = if (ht != null) 0b1101 else Ofdm.RATES.entries.first { it.value === m }.key
        for (i in 0 until 4) sig[i] = ((rate shr (3 - i)) and 1).toByte()
        // An 802.11n frame announces the time it takes, as if at 6 Mbit/s.
        number(sig, 5, 12, if (ht != null) (320 + count * (if (short) 72 else 80) + 79) / 80 * 3 - 3 else mpdu.size)
        sig[17] = (sig.sum() and 1).toByte()
        symbol(v.encode(sig).copyOf(48), slow)
        if (ht != null) {
            val h = ByteArray(48)
            number(h, 0, 7, ht); number(h, 8, 16, mpdu.size)
            h[24] = 1; h[25] = 1; h[26] = 1
            if (aggregated) h[27] = 1
            if (short) h[31] = 1
            val c = Ofdm.htCrc(h)
            for (i in 0 until 8) h[34 + i] = ((c shr (7 - i)) and 1).toByte()
            val coded = v.encode(h)
            symbol(coded.copyOf(48), slow, quarter = true); symbol(coded.copyOfRange(48, 96), slow, quarter = true)
            put(time((-24..24 step 4).filter { it != 0 }.associateWith { if (it in plus) a to a else -a to -a }), 48, 80)
            put(time((-28..28).associateWith { Ofdm.HT_LONG[it + 28].toFloat() to 0f }), 48, 80)
        }
        val bits = ByteArray(count * m.data)
        for (i in 0 until 8 * mpdu.size) bits[16 + i] = ((mpdu[i / 8].toInt() shr (i % 8)) and 1).toByte()
        val s = Ofdm.scramble(IntArray(7) { (seed shr it) and 1 }, bits.size)
        for (i in bits.indices) bits[i] = (bits[i].toInt() xor s[i]).toByte()
        for (i in total - 6 until total) bits[i] = 0
        val coded = v.encode(bits).filterIndexed { i, _ -> m.kept[i % m.kept.size] }.toByteArray()
        for (k in 0 until count) symbol(coded.copyOfRange(m.coded * k, m.coded * (k + 1)), m, gi = if (short) 8 else 16)
        return re.toFloatArray() to im.toFloatArray()
    }

    fun withFcs(b: ByteArray): ByteArray { val c = Wifi80211.crc32(b, 0, b.size); return b + ByteArray(4) { (c ushr (8 * it)).toByte() } }

    private fun mac(a: Long) = ByteArray(6) { (a ushr (8 * (5 - it))).toByte() }

    fun mpdu(fc: Int, a1: Long, a2: Long, a3: Long, body: ByteArray, qos: Boolean = false): ByteArray =
        withFcs(byteArrayOf(fc.toByte(), (fc shr 8).toByte(), 0, 0) + mac(a1) + mac(a2) + mac(a3) + byteArrayOf(0x10, 0) + (if (qos) ByteArray(2) else ByteArray(0)) + body)

    fun beacon(console: Long, pairing: Boolean) = mpdu(
        0x0080, Wifi80211.BROADCAST, console, console,
        ByteArray(8) + byteArrayOf(100, 0, 0x31, 0xC6.toByte(), 0, 0, 0xDD.toByte(), 0x10, 0, 0x50, 0xF2.toByte(), 0x11, 1, 0x10, if (pairing) 1 else 0, 0xA5.toByte(), 0x30, 0x99.toByte(), 0, 0, 0, 0, 0, 0),
    )

    /** A controller's report; [buttons] as GIP lays them out. */
    fun report(pad: Long, console: Long, buttons: Int, protected: Boolean, lx: Int = 0, ly: Int = 0, rt: Int = 0): ByteArray {
        fun le(v: Int) = byteArrayOf(v.toByte(), (v shr 8).toByte())
        val gip = byteArrayOf(0x20, 0, 7, 14) + le(buttons) + le(0) + le(rt) + le(lx) + le(ly) + le(0) + le(0)
        return mpdu(if (protected) 0x4188 else 0x0188, console, pad, console, if (protected) ByteArray(38) { (it * 73 + 11).toByte() } else gip, qos = true)
    }

    fun pairRequest(pad: Long) = mpdu(0x0070, Wifi80211.BROADCAST, pad, Wifi80211.BROADCAST, byteArrayOf(0x70, 1, 0, 0, 0, 0))

    /** The [frames], [gap] samples apart, received with noise [snr] dB down, a carrier offset, clocks [ppm] apart and an echo. */
    fun air(frames: List<Pair<FloatArray, FloatArray>>, snr: Double, cfoHz: Double, ppm: Double, echo: Float, gap: Int = 700, seed: Long = 1): Pair<FloatArray, FloatArray> {
        val total = frames.sumOf { it.first.size + gap } + 3000
        val r = FloatArray(total); val q = FloatArray(total)
        var at = 500
        for (f in frames) { f.first.copyInto(r, at); f.second.copyInto(q, at); at += f.first.size + gap }
        val rnd = Random(seed)
        val sd = sqrt(10.0.pow(-snr / 10) / 2)
        val n = total - 40
        val oR = FloatArray(n); val oI = FloatArray(n)
        val step = 1 + ppm * 1e-6
        for (i in 0 until n) {
            val x = i * step
            val j = x.toInt(); val f = x - j
            // Windowed sinc, eight points a side.
            var a = 0.0; var b = 0.0
            for (m in -7..8) {
                if (j + m !in 0 until total) continue
                val t = m - f
                val w = (if (t == 0.0) 1.0 else sin(PI * t) / (PI * t)) * (0.5 + 0.5 * cos(PI * t / 9))
                a += r[j + m] * w; b += q[j + m] * w
                if (echo != 0f && j + m - 5 >= 0) { a -= echo * q[j + m - 5] * w; b += echo * r[j + m - 5] * w }
            }
            val p = 2 * PI * cfoHz * i / Ofdm.SAMPLE_RATE + 0.7
            oR[i] = (0.1 * (a * cos(p) - b * sin(p) + sd * rnd.nextGaussian())).toFloat()
            oI[i] = (0.1 * (a * sin(p) + b * cos(p) + sd * rnd.nextGaussian())).toFloat()
        }
        return oR to oI
    }
}

class WifiOfdmTest {
    private val pad = 0x7EED8A112233L
    private val console = 0x62455A998877L

    private fun receive(x: Pair<FloatArray, FloatArray>, filter: (Int, ByteArray) -> Boolean = { _, _ -> true }, rx: (OfdmFrame) -> Unit = {}): List<OfdmFrame> {
        val out = ArrayList<OfdmFrame>()
        val r = OfdmReceiver(filter) { out += it; rx(it) }
        r.feed(x.first, x.second, x.first.size)
        println("at ${out.map { it.atSample }.take(3)} preambles ${r.preambles} headers ${r.headers} frames ${r.frames}")
        return out
    }

    /** The annex of the standard gives these: the first polarities, and where the first coded bits of 16-QAM go. */
    @Test
    fun standardTables() {
        assertArrayEquals(intArrayOf(1, 1, 1, 1, -1, -1, -1, 1, -1, -1, -1, -1, 1, 1, -1, 1, -1, -1, 1, 1), Ofdm.POLARITY.copyOf(20))
        assertArrayEquals(intArrayOf(0, 3, 6, 9, 12, 15, 18, 21, 24, 27, 30, 33, 36, 39, 42, 45, 1), Ofdm.interleaver(1).copyOf(17))
        assertEquals(listOf(0, 13, 24, 37), Ofdm.interleaver(4).take(4))
        for (b in listOf(1, 2, 4)) assertEquals(48 * b, Ofdm.interleaver(b).toSet().size)
    }

    @Test
    fun everyRateWithOffsetsAndAnEcho() {
        val rnd = Random(3)
        for ((mbps, snr) in listOf(6 to 8.0, 12 to 11.0, 24 to 19.0)) {
            val sent = List(40) { OfdmAir.withFcs(ByteArray(26 + rnd.nextInt(200)).also(rnd::nextBytes)) }
            for (sign in listOf(1, -1)) {
                val got = receive(OfdmAir.air(sent.mapIndexed { i, m -> OfdmAir.frame(m, mbps, 1 + i) }, snr, sign * 200_000.0, sign * 40.0, 0.3f, seed = 5L + mbps))
                println("$mbps Mbit/s at $snr dB: ${got.size}/${sent.size}, cfo ${got.map { it.cfoHz }.average()}, snr ${got.map { it.snrDb }.average()}")
                assertTrue("$mbps: ${got.size}", got.size >= 38)
                assertTrue(got.all { g -> sent.any { it.contentEquals(g.mpdu) } && g.rateMbps == mbps })
                assertEquals(sign * 200_000.0, got.map { it.cfoHz.toDouble() }.average(), 3_000.0)
            }
        }
    }

    /** Everything 802.11n sends on one stream; the receiver was also run on published recordings of real devices. */
    @Test
    fun everyRateOf80211n() {
        val rnd = Random(4)
        val snr = listOf(8.0, 11.0, 14.0, 18.0, 21.0, 26.0, 27.0, 29.0)
        for (mcs in 0..7) for (short in listOf(false, true)) {
            val sent = List(20) { OfdmAir.withFcs(ByteArray(26 + rnd.nextInt(200)).also(rnd::nextBytes)) }
            val got = receive(OfdmAir.air(sent.mapIndexed { i, m -> OfdmAir.frame(m, 0, 1 + i, ht = mcs, short = short) }, snr[mcs], 150_000.0, -30.0, if (mcs < 5) 0.3f else 0f, seed = 5L + mcs))
            assertTrue("$mcs $short: ${got.size}", got.size >= 18 && got.all { g -> sent.any { it.contentEquals(g.mpdu) } && g.rateMbps == Ofdm.HT[mcs].mbps })
        }
        // Frames sent together, each after its delimiter.
        val sent = List(3) { OfdmAir.withFcs(ByteArray(40 + 3 * it).also(rnd::nextBytes)) }
        val all = sent.map { m -> byteArrayOf((m.size shl 4).toByte(), (m.size shr 4).toByte(), 0, 0x4E) + m + ByteArray((4 - m.size % 4) % 4) }.reduce { x, y -> x + y }
        val got = receive(OfdmAir.air(listOf(OfdmAir.frame(all, 0, ht = 0, aggregated = true)), 15.0, 0.0, 0.0, 0f))
        assertEquals(sent.map { it.toList() }, got.map { it.mpdu.toList() })
    }

    @Test
    fun aControllerIsKnownWithoutItsConsole() {
        // Its frames as captured: empty ones, 802.11n at 6.5 Mbit/s, to an adapter whose beacon was missed.
        val adapter = 0x6245B4F44151L
        val w = XboxWatch()
        var t = 1_000L
        val idle = OfdmAir.mpdu(0x01C8, adapter, 0x7EED801F6D53L, adapter, ByteArray(0), qos = true)
        val got = receive(OfdmAir.air(List(5) { OfdmAir.frame(idle, 0, 1 + it, ht = 0) }, 10.0, -90_000.0, 10.0, 0.2f), XboxRadio::mayMatter) {
            assertTrue(w.frame(Wifi80211.parse(it.mpdu)!!, it.levelDb, 44, t++))
        }
        assertEquals(5, got.size)
        val p = w.pads(t).single()
        assertEquals(0x7EED801F6D53L, p.address); assertEquals(adapter, p.console); assertEquals(44, p.channel); assertEquals(5, p.packets); assertNull(p.encrypted)
        // The console alone, answering a controller too faint to be heard.
        val v = XboxWatch()
        assertTrue(v.frame(Wifi80211.parse(OfdmAir.mpdu(0x02C8, 0x7EED801F6D53L, console, console, ByteArray(0), qos = true))!!, -40f, 36, 0))
        assertEquals(listOf(console), v.consoles().map { it.address })
        assertTrue(v.pads(0).single().let { it.levelDb.isNaN() && it.console == console })
        assertTrue(v.frame(Wifi80211.parse(idle)!!, -60f, 36, 1))
        assertEquals(-60f, v.pads(1).single().levelDb, 0f)
    }

    /** Eight-bit samples, as the radio gives them, with its own offset on zero. */
    @Test
    fun fromTheRadiosBytes() {
        val sent = List(20) { OfdmAir.report(pad, console, 1 shl 4, protected = true) }
        val x = OfdmAir.air(sent.map { OfdmAir.frame(it, 6) }, 15.0, -60_000.0, 10.0, 0f)
        val b = ByteArray(2 * x.first.size) { i -> ((if (i % 2 == 0) x.first else x.second)[i / 2] * 200 + 3).toInt().coerceIn(-128, 127).toByte() }
        var n = 0
        val r = OfdmReceiver { n++ }
        var at = 0
        while (at < b.size) { val m = minOf(65_536, b.size - at); r.feed(b.copyOfRange(at, at + m), m); at += m }
        assertTrue("$n", n >= 19)
    }

    @Test
    fun noiseGivesNothing() {
        val rnd = Random(9)
        var n = 0
        val r = OfdmReceiver { n++ }
        val a = FloatArray(1_000_000); val b = FloatArray(a.size)
        repeat(10) {
            for (i in a.indices) { a[i] = 0.05f * rnd.nextGaussian().toFloat(); b[i] = 0.05f * rnd.nextGaussian().toFloat() }
            r.feed(a, b, a.size)
        }
        println("noise: preambles ${r.preambles} headers ${r.headers}")
        assertEquals(0, n)
        assertTrue("${r.preambles}", r.preambles < 20)
    }

    @Test
    fun xboxFrames() {
        val w = XboxWatch()
        val sent = listOf(
            OfdmAir.beacon(console, true), OfdmAir.pairRequest(pad),
            OfdmAir.report(pad, console, (1 shl 4) or (1 shl 10), protected = false, lx = 16_384, ly = 32_767, rt = 1023),
        )
        var t = 1_000L
        val read = ArrayList<com.allnetworktools.data.sdr.PadState?>()
        receive(OfdmAir.air(sent.map { OfdmAir.frame(it, 6) }, 14.0, 90_000.0, -20.0, 0.2f), XboxRadio::mayMatter) {
            assertTrue(w.frame(Wifi80211.parse(it.mpdu)!!, it.levelDb, 40, t++))
            read += w.pads(t).firstOrNull()?.state
        }
        assertEquals(listOf(true), w.consoles().map { it.pairing })
        val p = w.pads(t).single()
        assertEquals(pad, p.address); assertEquals(console, p.console); assertEquals(2, p.packets); assertEquals(false, p.encrypted)
        val s = read.last()!!
        assertEquals(setOf(PadButton.South, PadButton.Left, PadButton.R2), s.buttons)
        assertEquals(0.5f, s.leftX, 0.01f); assertEquals(-1f, s.leftY, 0.01f); assertEquals(1f, s.rightTrigger, 0.01f)
        // Once encrypted, the buttons are gone, and said to be.
        w.frame(Wifi80211.parse(OfdmAir.report(pad, console, 0, protected = true))!!, -40f, 40, t)
        assertEquals(true, w.pads(t).single().encrypted); assertNull(w.pads(t).single().state)
    }

    /** Ordinary Wi-Fi names no Xbox. */
    @Test
    fun otherWifiIsLeftAlone() {
        val w = XboxWatch()
        val ap = 0x001122334455L
        val beacon = OfdmAir.mpdu(0x0080, Wifi80211.BROADCAST, ap, ap, ByteArray(12) + byteArrayOf(0, 4, 'h'.code.toByte(), 'o'.code.toByte(), 'm'.code.toByte(), 'e'.code.toByte(), 0xDD.toByte(), 7, 0, 0x50, 0xF2.toByte(), 2, 1, 1, 0))
        assertNotNull(Wifi80211.parse(beacon))
        assertFalse(w.frame(Wifi80211.parse(beacon)!!, -40f, 6, 0))
        assertFalse(w.frame(Wifi80211.parse(OfdmAir.report(0x7E1D8A112233L, ap, 0x10, protected = true))!!, -40f, 6, 0))
        // A hidden hotspot that tells what it costs, in Microsoft's element of the same number.
        val hotspot = OfdmAir.mpdu(0x0080, Wifi80211.BROADCAST, ap, ap, ByteArray(12) + byteArrayOf(0, 0, 0xDD.toByte(), 8, 0, 0x50, 0xF2.toByte(), 0x11, 2, 0, 2, 0))
        assertTrue(XboxRadio.mayMatter(hotspot.size, hotspot))
        assertFalse(w.frame(Wifi80211.parse(hotspot)!!, -40f, 6, 0))
        assertTrue(w.consoles().isEmpty() && w.pads(0).isEmpty())
    }

    /** This thread's own time: the machine may be shared. */
    private fun cpu() = java.lang.management.ManagementFactory.getThreadMXBean().currentThreadCpuTime

    @Test
    fun speed() {
        val rnd = Random(2)
        val f = List(60) { OfdmAir.frame(OfdmAir.withFcs(ByteArray(300).also(rnd::nextBytes)), 6) }
        val busy = OfdmAir.air(f, 20.0, 1e4, 5.0, 0f, gap = 500)
        val noise = OfdmAir.air(emptyList(), 0.0, 0.0, 0.0, 0f, gap = 0).first
        for ((name, r, q) in listOf(Triple("others' frames", busy.first, busy.second), Triple("busy", busy.first, busy.second), Triple("noise", FloatArray(200_000) { noise[it % 2900] * (1 + it % 7) }, FloatArray(200_000) { noise[(it * 7) % 2900] }))) {
            var ns = Long.MAX_VALUE
            val rx = OfdmReceiver({ _, _ -> name == "busy" }) {}
            repeat(40) { val t = cpu(); rx.feed(r, q, r.size); ns = minOf(ns, cpu() - t) }
            println("OFDM $name: ${"%.1f".format(r.size / 20e6 / (ns / 1e9))} x real time")
        }
    }
}
