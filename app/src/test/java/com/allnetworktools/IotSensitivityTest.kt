package com.allnetworktools

import com.allnetworktools.data.sdr.Nrf24
import com.allnetworktools.data.sdr.Nrf24Demod
import com.allnetworktools.data.sdr.Nrf24Packet
import com.allnetworktools.data.sdr.Wisun
import com.allnetworktools.data.sdr.WisunHeard
import com.allnetworktools.data.sdr.WisunReceiver
import com.allnetworktools.data.sdr.Zigbee
import com.allnetworktools.data.sdr.Zwave
import com.allnetworktools.data.sdr.ZwaveHeard
import com.allnetworktools.data.sdr.ZwaveReceiver
import com.allnetworktools.data.sdr.ZigbeeHeard
import com.allnetworktools.data.sdr.ZigbeeReceiver
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/** How far the 2.4 GHz and sub-GHz IoT receivers hear: packets decoded as the signal sinks into the noise. */
class IotSensitivityTest {
    private val addr = byteArrayOf(0x7B, 0x1A, 0x5C, 0x33, 0x07)

    private fun mouse(k: Int): ByteArray {
        val p = byteArrayOf(0x00, 0xC2.toByte(), k.toByte(), 0, 0x10, 0xF0.toByte(), 0x01, 0, 0, 0)
        p[9] = ((-p.sumOf { it.toInt() and 0xFF }) and 0xFF).toByte()
        return p
    }

    /** nRF24 packets of unit amplitude decoded out of [count], over complex noise of [sigma] per component at 8 MS/s, offset by [cfoHz]. */
    private fun nrfHeard(sigma: Double, cfoHz: Double, count: Int, seed: Long): Int {
        val rnd = java.util.Random(seed)
        val got = ArrayList<Nrf24Packet>()
        val d = Nrf24Demod { got += it }
        for (k in 0 until count) {
            val (re, im) = Nrf24.modulate(Nrf24.airBits(addr, mouse(k), pid = k and 3), leadBits = 300 + rnd.nextInt(40))
            for (i in re.indices) {
                val ph = 2 * PI * cfoHz * i / 8e6
                val c = cos(ph); val s = sin(ph)
                val r = re[i] * c - im[i] * s; val q = re[i] * s + im[i] * c
                re[i] = (r + sigma * rnd.nextGaussian()).toFloat(); im[i] = (q + sigma * rnd.nextGaussian()).toFloat()
            }
            d.feed(re, im, re.size)
        }
        got.forEach { g -> assertTrue("a wrong packet ${g.addressText} ${g.payload.joinToString(",")} at sigma $sigma", g.addressText == "7B:1A:5C:33:07" && (0 until count).any { mouse(it).contentEquals(g.payload) }) }
        return got.size
    }

    /**
     * Measured before the channel filter and the carrier offset tracking: 1/40 at sigma 0.25 (in-band SNR about 10 dB)
     * with no offset, 3/40 at sigma 0.2 with 60 kHz; now 29/40 and 40/40.
     */
    @Test fun nrf24HearsFurther() {
        val a = nrfHeard(0.25, 0.0, 40, 5)
        val b = nrfHeard(0.2, 60_000.0, 40, 5)
        val c = nrfHeard(0.25, 60_000.0, 40, 5)
        println("NRF sigma 0.25: $a/40, sigma 0.2 at 60 kHz: $b/40, sigma 0.25 at 60 kHz: $c/40")
        assertTrue("$a", a >= 24)
        assertTrue("$b", b >= 36)
        assertTrue("$c", c >= 26)
    }

    /** Packets drowned in noise (the old demodulator once took a wrong one out of these) and noise alone give nothing wrong. */
    @Test fun nrf24NoWrongPacketInNoise() {
        for (s in doubleArrayOf(0.5, 0.6, 0.7, 0.8, 1.0)) nrfHeard(s, 30_000.0, 60, 7 + (s * 10).toLong())
        val got = ArrayList<Nrf24Packet>()
        val d = Nrf24Demod { got += it }
        val rnd = java.util.Random(3)
        val n = 1 shl 16
        val re = FloatArray(n); val im = FloatArray(n)
        for (round in 0 until 240) {
            // Steady noise, and now and then a louder stretch as when a Wi-Fi burst goes by.
            val sd = if (round % 8 == 7) 0.6f else 0.05f + 0.01f * (round % 5)
            for (i in 0 until n) { re[i] = rnd.nextGaussian().toFloat() * sd; im[i] = rnd.nextGaussian().toFloat() * sd }
            d.feed(re, im, n)
        }
        assertEquals(0, got.size)
    }

    /** Two packets [gap] bits apart, strong, decoded. */
    private fun nrfPair(p1: ByteArray, gap: Int, p2: ByteArray, seed: Long): Int {
        val rnd = java.util.Random(seed)
        var got = 0
        val d = Nrf24Demod { got++ }
        val (r1, i1) = Nrf24.modulate(Nrf24.airBits(addr, p1, 1), leadBits = 0)
        val (r2, i2) = Nrf24.modulate(Nrf24.airBits(addr, p2, 2), leadBits = 0)
        val lead = 4 * 600; val g = 4 * gap
        val n = lead + r1.size + g + r2.size + 4 * 800
        val re = FloatArray(n); val im = FloatArray(n)
        for (i in r1.indices) { re[lead + i] = r1[i]; im[lead + i] = i1[i] }
        for (i in r2.indices) { re[lead + r1.size + g + i] = r2[i]; im[lead + r1.size + g + i] = i2[i] }
        for (i in 0 until n) { re[i] += (0.05 * rnd.nextGaussian()).toFloat(); im[i] += (0.05 * rnd.nextGaussian()).toFloat() }
        d.feed(re, im, n)
        return got
    }

    /** An ACK 130 us (260 bits) after a packet, or closer, and a packet after one with alternating bytes, are both heard. */
    @Test fun nrf24HearsTheAck() {
        val short = byteArrayOf(1, 2, 3, 4)
        val long = ByteArray(32) { (it * 13 + 1).toByte() }
        for (gap in intArrayOf(100, 260, 300)) {
            assertEquals("short, gap $gap", 2, nrfPair(short, gap, ByteArray(0), gap.toLong()))
            assertEquals("32 bytes, gap $gap", 2, nrfPair(long, gap, ByteArray(0), gap.toLong()))
            assertEquals("0x55, gap $gap", 2, nrfPair(ByteArray(10) { 0x55 }, gap, short, gap.toLong()))
            assertEquals("0xAA, gap $gap", 2, nrfPair(ByteArray(32) { 0xAA.toByte() }, gap, short, gap.toLong()))
        }
    }

    /** O-QPSK as IEEE 802.15.4 defines it: even chips on I, odd chips on Q one chip later, half-sine pulses two chips long. */
    private fun oqpsk(psdu: ByteArray, cfoHz: Double, delay: Int): Pair<DoubleArray, DoubleArray> {
        val fs = 4_000_000.0
        val bytes = byteArrayOf(0, 0, 0, 0, 0xA7.toByte(), psdu.size.toByte()) + psdu
        val syms = bytes.flatMap { listOf(it.toInt() and 15, (it.toInt() shr 4) and 15) }
        val chips = syms.flatMap { s -> (0 until 32).map { n -> if ((Zigbee.CHIPS[s] ushr (31 - n)) and 1 == 1) 1.0 else -1.0 } }
        val tc = fs / 2_000_000.0
        val n = ((chips.size + 4) * tc).toInt() + delay + 2000
        val re = DoubleArray(n); val im = DoubleArray(n)
        for (i in delay until n) {
            val t = (i - delay) / tc
            var a = 0.0; var b = 0.0
            val m = t.toInt()
            for (c in maxOf(0, m - 2)..minOf(chips.size - 1, m)) {
                val u = t - c
                if (u in 0.0..2.0) { val p = sin(PI * u / 2); if (c % 2 == 0) a += chips[c] * p else b += chips[c] * p }
            }
            val ph = 2 * PI * cfoHz * i / fs
            re[i] = a * cos(ph) - b * sin(ph); im[i] = a * sin(ph) + b * cos(ph)
        }
        return re to im
    }

    /** Zigbee frames of 30 bytes decoded out of [count]: amplitude 40 in HackRF bytes over noise of [noise] per component. */
    private fun zigbeeHeard(noise: Double, cfoHz: Double, count: Int, seed: Long): Int {
        val rnd = java.util.Random(seed)
        val got = ArrayList<ZigbeeHeard>()
        val rx = ZigbeeReceiver(15) { got += it }
        val sent = (0 until count).map { k -> Zigbee.buildMac(Zigbee.DATA, k, 0x1A62, 0x0000, 0x4321, ByteArray(30) { (it * 7 + k).toByte() }) }
        val fr = FloatArray(65536); val fi = FloatArray(65536)
        for (psdu in sent) {
            val (re, im) = oqpsk(psdu, cfoHz, 700 + rnd.nextInt(50))
            val buf = ByteArray(2 * re.size)
            for (i in re.indices) {
                buf[2 * i] = (40 * re[i] + noise * rnd.nextGaussian()).toInt().coerceIn(-127, 127).toByte()
                buf[2 * i + 1] = (40 * im[i] + noise * rnd.nextGaussian()).toInt().coerceIn(-127, 127).toByte()
            }
            rx.feedBytes(buf, buf.size, fr, fi)
        }
        got.forEach { g -> assertTrue("a wrong frame", sent.any { it.contentEquals(g.raw) }) }
        return got.size
    }

    /**
     * Measured before the channel filter and the soft chip correlation (noise 38 per component, amplitude 40, 20 kHz
     * off): 0/30; 50 % of frames were lost at noise 25. Now 50 % at about 40: 4 dB.
     */
    @Test fun zigbeeHearsFurther() {
        val a = zigbeeHeard(34.0, 20_000.0, 30, 3)
        val b = zigbeeHeard(38.0, 20_000.0, 30, 3)
        val c = zigbeeHeard(34.0, 100_000.0, 30, 3)
        println("ZB noise 34: $a/30, noise 38: $b/30, noise 34 at 100 kHz: $c/30")
        assertTrue("$a", a >= 28)
        assertTrue("$b", b >= 18)
        assertTrue("$c", c >= 22)
    }

    /** Ten seconds of noise at several levels, as HackRF bytes, give no frame. */
    @Test fun zigbeeNoiseGivesNothing() {
        var got = 0
        val rx = ZigbeeReceiver(15) { got++ }
        val rnd = java.util.Random(21)
        val n = 1 shl 16
        val buf = ByteArray(2 * n)
        val fr = FloatArray(n); val fi = FloatArray(n)
        for (round in 0 until 600) {
            val sd = 4.0 + 6 * (round % 7)
            for (i in buf.indices) buf[i] = (sd * rnd.nextGaussian()).toInt().coerceIn(-127, 127).toByte()
            rx.feedBytes(buf, buf.size, fr, fi)
        }
        assertEquals(0, got)
    }

    /**
     * Wi-SUN PAN advertisements decoded out of [count]: 2-FSK at [bitRate] with modulation index [h], amplitude 0.5,
     * 300 kHz above 868 MHz and [cfoHz] off, over complex noise of [sigma] per component at 2 MS/s.
     */
    private fun wisunHeard(sigma: Double, bitRate: Int, count: Int, seed: Long, h: Double = 0.5, cfoHz: Double = 0.0): Int {
        val rnd = java.util.Random(seed)
        val got = ArrayList<WisunHeard>()
        val rx = WisunReceiver(868_000_000L) { got += it }
        val rate = 2_000_000.0
        val sps = rate / bitRate
        val dev = bitRate * h / 2
        var ph = 0.0
        val names = (0 until count).map { "Lumieres-%03d".format(it) }
        for (k in 0 until count) {
            val bits = Wisun.ppduBits(Wisun.panAdvert(0x0011223344556677L + k, 0xBEEF, names[k], 42, 128))
            val lead = 30_000 + rnd.nextInt(1000)
            val n = lead + (bits.size * sps).toInt() + 30_000
            val re = FloatArray(n); val im = FloatArray(n)
            for (i in 0 until n) {
                val b = ((i - lead) / sps).toInt()
                val on = i >= lead && b < bits.size
                ph += 2 * PI * (300_000.0 + cfoHz + if (on) (if (bits[b] == 1) dev else -dev) else 0.0) / rate
                val a = if (on) 0.5 else 0.0
                re[i] = (a * cos(ph) + sigma * rnd.nextGaussian()).toFloat(); im[i] = (a * sin(ph) + sigma * rnd.nextGaussian()).toFloat()
            }
            rx.feedComplex(re, im, n)
        }
        got.forEach { g -> assertTrue("a wrong frame", g.frame.netName in names) }
        return got.size
    }

    /**
     * Measured before the per-rate filters and the mending: 100 kbit/s at sigma 0.5, 1/20; 50 kbit/s with index 1 and
     * 15 kHz off at sigma 0.5, 1/20; 50 kbit/s with index 0.5 at sigma 0.8, 2/20. Now 17, 19 and 10.
     */
    @Test fun wisunHearsFurther() {
        val a = wisunHeard(0.5, 100_000, 20, 4)
        val b = wisunHeard(0.5, 50_000, 20, 4, 1.0, 15_000.0)
        val c = wisunHeard(0.8, 50_000, 20, 4)
        println("WS 100k sigma 0.5: $a/20, 50k index 1 sigma 0.5: $b/20, 50k sigma 0.8: $c/20")
        assertTrue("$a", a >= 14)
        assertTrue("$b", b >= 16)
        assertTrue("$c", c >= 7)
    }

    /** Noise, with louder stretches that open bursts on every channel, gives no frame. */
    @Test fun wisunNoiseGivesNothing() {
        var got = 0
        val rx = WisunReceiver(868_000_000L) { got++ }
        val rnd = java.util.Random(8)
        val n = 1 shl 16
        val re = FloatArray(n); val im = FloatArray(n)
        for (round in 0 until 120) {
            for (i in 0 until n) {
                // Every 4 ms or so, 1 ms 12 dB louder.
                val sd = if ((i / 2000) % 4 == 3) 0.4f else 0.1f
                re[i] = rnd.nextGaussian().toFloat() * sd; im[i] = rnd.nextGaussian().toFloat() * sd
            }
            rx.feedComplex(re, im, n)
        }
        assertEquals(0, got)
    }

    /** Z-Wave frames at [rate] decoded out of [count]: amplitude 40 in HackRF bytes at 2 MS/s over noise of [noise] per component. */
    private fun zwaveHeard(rate: Int, noise: Double, count: Int, seed: Long): Int {
        val fs = 2_000_000.0
        val rnd = java.util.Random(seed)
        val got = ArrayList<ZwaveHeard>()
        val rx = ZwaveReceiver { got += it }
        val re = FloatArray(65536); val im = FloatArray(65536)
        var phase = 0.0
        val sent = (0 until count).map { k -> Zwave.build(0x0A0B0C0DL, 9 + k, 1, byteArrayOf(0x25, 0x03, k.toByte(), 1, 2, 3, 4, 5, 6, 7), rate) }
        for (mpdu in sent) {
            val sig = ArrayList<Double>()
            repeat((0.012 * fs).toInt() + rnd.nextInt(500)) { sig += 0.0; sig += 0.0 }
            val bytes = ByteArray(if (rate == 3) 24 else 10) { 0x55 } + byteArrayOf(Zwave.sof(rate).toByte()) + mpdu
            val bits = bytes.flatMap { b -> (7 downTo 0).map { (b.toInt() shr it) and 1 } }
            val chips = if (rate == 1) bits.flatMap { if (it == 1) listOf(1, 0) else listOf(0, 1) } else bits
            val spc = fs / (Zwave.chipRate(rate) * (1 + 30e-6))
            val hz = when (rate) { 1 -> 868_420_000L; 2 -> 868_400_000L; else -> 869_850_000L }
            val off = (hz - Zwave.EU_CENTRE_HZ).toDouble() + 5_000.0
            val dev = if (rate == 3) 29_000.0 else 20_000.0
            val n = ((chips.size + 2) * spc).toInt()
            for (i in 0 until n) {
                val c = chips[minOf((i / spc).toInt(), chips.size - 1)]
                phase += 2 * PI * (off + dev * (if (c == 1) 1 else -1)) / fs
                sig += 40 * cos(phase); sig += 40 * sin(phase)
            }
            repeat((0.012 * fs).toInt()) { sig += 0.0; sig += 0.0 }
            val buf = ByteArray(sig.size) { (sig[it] + noise * rnd.nextGaussian()).toInt().coerceIn(-127, 127).toByte() }
            rx.feedBytes(buf, buf.size, re, im)
        }
        got.forEach { g -> assertTrue("a wrong frame", g.frame.src in 9 until 9 + count && g.frame.homeId == 0x0A0B0C0DL) }
        return got.count { it.rate == rate }
    }

    /**
     * Measured before the tone detector, the soft Manchester bits and the slow burst detector: R1 at noise 70, 0/20
     * (50 % at about 47); R2 at noise 60, 0/20 (50 % at about 45). Now R1 20/20 at 70 (50 % at about 88: 5 dB) and R2
     * 14/20 at 60 (50 % at about 63: 3 dB). R3 (100 kbit/s, ±29 kHz, read by the discriminator) is unchanged.
     */
    @Test fun zwaveHearsFurther() {
        val r1 = zwaveHeard(1, 70.0, 20, 6)
        val r1b = zwaveHeard(1, 80.0, 20, 6)
        val r2 = zwaveHeard(2, 60.0, 20, 6)
        val r3 = zwaveHeard(3, 40.0, 20, 6)
        println("ZW R1 noise 70: $r1/20, 80: $r1b/20, R2 noise 60: $r2/20, R3 noise 40: $r3/20")
        assertTrue("$r1", r1 >= 18)
        assertTrue("$r1b", r1b >= 14)
        assertTrue("$r2", r2 >= 10)
        assertTrue("$r3", r3 >= 18)
    }

    /** Frames at the edge (where most fail their 8-bit checksum) give no wrong one; nor does noise. */
    @Test fun zwaveNoWrongFrame() {
        for (r in 1..2) for (s in doubleArrayOf(80.0, 90.0, 100.0)) zwaveHeard(r, s, 30, 20 + s.toLong())
        zwaveNoise()
    }

    /** False bursts that 10 s of noise opens; no frame may come out of them. */
    private fun zwaveNoise(): Int {
        var got = 0
        val rx = ZwaveReceiver { got++ }
        val rnd = java.util.Random(12)
        val n = 1 shl 17
        val buf = ByteArray(2 * n)
        val re = FloatArray(65536); val im = FloatArray(65536)
        for (round in 0 until 150) {
            val sd = 10.0 + 20 * (round / 30)
            for (i in buf.indices) buf[i] = (sd * rnd.nextGaussian()).toInt().coerceIn(-127, 127).toByte()
            rx.feedBytes(buf, buf.size, re, im)
        }
        assertEquals(0, got)
        return rx.bursts
    }

    /** Two frames at [rate], the second 10 dB weaker, [gapMs] apart with little noise: the frames decoded. */
    private fun zwaveTwo(rate: Int, amp: Double, gapMs: Double, seed: Long): Int {
        val fs = 2_000_000.0
        val rnd = java.util.Random(seed)
        var got = 0
        val rx = ZwaveReceiver { if (it.rate == rate) got++ }
        val re = FloatArray(65536); val im = FloatArray(65536)
        var phase = 0.0
        val sig = ArrayList<Double>()
        repeat((0.012 * fs).toInt()) { sig += 0.0; sig += 0.0 }
        for ((idx, a) in listOf(amp, amp / 3.162).withIndex()) {
            val mpdu = Zwave.build(0x0A0B0C0DL, 9 + idx, 1, byteArrayOf(0x25, 0x03, idx.toByte(), 1, 2, 3, 4, 5, 6, 7), rate)
            val bytes = ByteArray(if (rate == 3) 24 else 10) { 0x55 } + byteArrayOf(Zwave.sof(rate).toByte()) + mpdu
            val bits = bytes.flatMap { b -> (7 downTo 0).map { (b.toInt() shr it) and 1 } }
            val chips = if (rate == 1) bits.flatMap { if (it == 1) listOf(1, 0) else listOf(0, 1) } else bits
            val spc = fs / Zwave.chipRate(rate)
            val hz = when (rate) { 1 -> 868_420_000L; 2 -> 868_400_000L; else -> 869_850_000L }
            val off = (hz - Zwave.EU_CENTRE_HZ).toDouble() + 5_000.0
            val dev = if (rate == 3) 29_000.0 else 20_000.0
            val n = ((chips.size + 2) * spc).toInt()
            for (i in 0 until n) {
                val c = chips[minOf((i / spc).toInt(), chips.size - 1)]
                phase += 2 * PI * (off + dev * (if (c == 1) 1 else -1)) / fs
                sig += a * cos(phase); sig += a * sin(phase)
            }
            repeat((if (idx == 0) gapMs * 1e-3 * fs else 0.012 * fs).toInt()) { sig += 0.0; sig += 0.0 }
        }
        val buf = ByteArray(sig.size) { (sig[it] + 2 * rnd.nextGaussian()).toInt().coerceIn(-127, 127).toByte() }
        rx.feedBytes(buf, buf.size, re, im)
        return got
    }

    /** A frame and a quick weaker reply 1 to 1.5 ms later land in two bursts, both decoded. */
    @Test fun zwaveHearsTheReply() {
        for (r in 1..3) for (amp in doubleArrayOf(40.0, 110.0)) for (g in doubleArrayOf(1.0, 1.5)) assertEquals("R$r amp $amp gap $g ms", 2, zwaveTwo(r, amp, g, 1))
    }
}
