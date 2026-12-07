package com.allnetworktools

import com.allnetworktools.data.sdr.AdsbDemodulator
import com.allnetworktools.data.sdr.ModeS
import java.util.Random
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Signals as they reach the radio, for measuring how weak a signal each receiver still decodes. */
object Air {
    /** A windowed-sinc low-pass (Blackman), [cutoff] in cycles per sample. */
    fun lowPass(taps: Int, cutoff: Double): DoubleArray {
        val h = DoubleArray(taps) { i ->
            val m = i - (taps - 1) / 2.0
            val s = if (m == 0.0) 2 * cutoff else sin(2 * PI * cutoff * m) / (PI * m)
            s * (0.42 - 0.5 * cos(2 * PI * i / (taps - 1)) + 0.08 * cos(4 * PI * i / (taps - 1)))
        }
        val sum = h.sum()
        return DoubleArray(taps) { h[it] / sum }
    }

    /** A fourth-order Butterworth low-pass at [fc], as a function of one sample. */
    fun butterworth4(fc: Double, fs: Double): (Double) -> Double {
        fun section(q: Double): (Double) -> Double {
            val w = 2 * PI * fc / fs
            val al = sin(w) / (2 * q)
            val c = cos(w)
            val a0 = 1 + al
            val b0 = (1 - c) / 2 / a0; val b1 = (1 - c) / a0; val b2 = b0; val a1 = -2 * c / a0; val a2 = (1 - al) / a0
            var x1 = 0.0; var x2 = 0.0; var y1 = 0.0; var y2 = 0.0
            return { x -> val y = b0 * x + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2; x2 = x1; x1 = x; y2 = y1; y1 = y; y }
        }
        val s1 = section(0.5412)
        val s2 = section(1.3066)
        return { x -> s2(s1(x)) }
    }

    /** Complex noise of [sigma] per component added to [re]/[im], then signed bytes. */
    /**
     * [re]/[im] plus noise of [sigma], as the radio's signed bytes. A radio's gain keeps its noise a few steps of its
     * converter high, whatever the signal: both are scaled so the noise stays at 20 steps at most, or a weak signal's
     * noise would clip at ±127.
     */
    fun bytes(re: DoubleArray, im: DoubleArray, sigma: Double, rnd: Random): ByteArray {
        val k = if (sigma > 20.0) 20.0 / sigma else 1.0
        return ByteArray(2 * re.size) { i ->
            val v = ((if (i % 2 == 0) re[i / 2] else im[i / 2]) + rnd.nextGaussian() * sigma) * k
            Math.round(v).toInt().coerceIn(-127, 127).toByte()
        }
    }

    /**
     * Frequency-shift keyed [bits] (1 → +[devHz]) at [baud], Gaussian-filtered with [bt] (0: plain FSK), as signed bytes at
     * [fs]: the carrier [offsetHz] from the middle, a random start between samples, [lead] quiet samples before and after, and
     * noise for [ebN0Db] (energy per bit over the noise density), amplitude [amp].
     */
    fun fsk(bits: IntArray, fs: Double, baud: Double, devHz: Double, bt: Double, offsetHz: Double, ebN0Db: Double, rnd: Random, lead: Int = 20_000, amp: Double = 40.0): ByteArray {
        val sps = fs / baud
        val n = (bits.size * sps).toInt() + 2 * lead
        val t0 = lead + rnd.nextDouble() * sps
        // The Gaussian pulse's spread in bits (the time-bandwidth product BT).
        val sigmaBits = if (bt > 0) sqrt(ln(2.0)) / (2 * PI * bt) else 0.0
        fun shaped(tBits: Double): Double {
            if (sigmaBits == 0.0) { val k = Math.floor(tBits).toInt(); return if (k in bits.indices) (2.0 * bits[k] - 1) else 0.0 }
            // NRZ convolved with a Gaussian: a sum of error functions over the neighbouring bits.
            val k0 = Math.floor(tBits).toInt()
            var v = 0.0
            for (k in k0 - 3..k0 + 3) {
                if (k !in bits.indices) continue
                val a = (tBits - k - 1) / (sigmaBits * sqrt(2.0))
                val b2 = (tBits - k) / (sigmaBits * sqrt(2.0))
                v += (2.0 * bits[k] - 1) * 0.5 * (erf(b2) - erf(a))
            }
            return v
        }
        val re = DoubleArray(n)
        val im = DoubleArray(n)
        var ph = rnd.nextDouble() * 2 * PI
        for (i in 0 until n) {
            val tb = (i - t0) / sps
            val on = tb >= -3 && tb < bits.size + 3
            val f = offsetHz + (if (on) devHz * shaped(tb) else 0.0)
            ph += 2 * PI * f / fs
            if (on) { re[i] = amp * cos(ph); im[i] = amp * sin(ph) }
        }
        val sigma = amp * sqrt(fs / (2 * baud * 10.0.pow(ebN0Db / 10)))
        return bytes(re, im, sigma, rnd)
    }

    /** The error function (Abramowitz and Stegun 7.1.26, to 1.5e-7). */
    fun erf(x: Double): Double {
        val t = 1 / (1 + 0.3275911 * Math.abs(x))
        val y = 1 - (((((1.061405429 * t - 1.453152027) * t) + 1.421413741) * t - 0.284496736) * t + 0.254829592) * t * Math.exp(-x * x)
        return if (x >= 0) y else -y
    }

    /** An HDLC frame on the line (AIS): bytes least significant bit first, CRC-16, stuffing, flags, a training sequence, NRZI. */
    fun hdlcLine(msgBits: IntArray, training: Int = 24): IntArray {
        val data = ArrayList(List(msgBits.size) { i -> msgBits[(i and 7.inv()) + 7 - (i and 7)] })
        var crc = 0xFFFF
        for (x in data) crc = if ((crc xor x) and 1 != 0) (crc ushr 1) xor 0x8408 else crc ushr 1
        crc = crc xor 0xFFFF
        for (i in 0 until 16) data += (crc shr i) and 1
        val out = ArrayList<Int>()
        repeat(training / 2) { out += 0; out += 1 }
        val flag = intArrayOf(0, 1, 1, 1, 1, 1, 1, 0)
        out += flag.toList()
        var ones = 0
        for (x in data) { out += x; if (x == 1) { if (++ones == 5) { out += 0; ones = 0 } } else ones = 0 }
        out += flag.toList()
        repeat(8) { out += 0 }
        var level = 0
        return IntArray(out.size) { if (out[it] == 0) level = 1 - level; level }
    }

    /** An AIS type 1 position report from [mmsi], random position: 168 message bits. */
    fun aisType1(mmsi: Int, rnd: Random): IntArray {
        val b = IntArray(168)
        var at = 0
        fun put(v: Long, n: Int) { for (k in n - 1 downTo 0) b[at++] = ((v shr k) and 1).toInt() }
        put(1, 6); put(0, 2); put(mmsi.toLong(), 30); put(0, 4); put(0, 8); put(rnd.nextInt(200).toLong(), 10); put(0, 1)
        put(((rnd.nextDouble() * 10 - 5) * 600_000).toLong() and 0xFFFFFFF, 28); put(((rnd.nextDouble() * 10 + 40) * 600_000).toLong() and 0x7FFFFFF, 27)
        put(rnd.nextInt(3600).toLong(), 12); put(rnd.nextInt(360).toLong(), 9); put(rnd.nextInt(60).toLong(), 6)
        return b
    }

    /** An AX.25 UI frame (APRS), without its CRC. */
    fun ax25(src: String, dst: String, info: String): ByteArray {
        fun addr(call: String, last: Boolean): List<Byte> {
            val (c, ssid) = if ('-' in call) call.substringBefore('-') to call.substringAfter('-').toInt() else call to 0
            return c.padEnd(6).map { (it.code shl 1).toByte() } + (0x60 or (ssid shl 1) or (if (last) 1 else 0)).toByte()
        }
        return (addr(dst, false) + addr(src, true) + listOf(0x03.toByte(), 0xF0.toByte()) + info.toByteArray(Charsets.ISO_8859_1).toList()).toByteArray()
    }

    /** AX.25 on the line: [flags] flags, the bytes least significant bit first with their CRC, stuffing, NRZI. */
    fun ax25Line(frame: ByteArray, flags: Int = 30): IntArray {
        val out = ArrayList<Int>()
        val flag = intArrayOf(0, 1, 1, 1, 1, 1, 1, 0)
        repeat(flags) { out += flag.toList() }
        val data = ArrayList<Int>()
        for (byte in frame) for (k in 0 until 8) data += (byte.toInt() shr k) and 1
        var crc = 0xFFFF
        for (x in data) crc = if ((crc xor x) and 1 != 0) (crc ushr 1) xor 0x8408 else crc ushr 1
        crc = crc xor 0xFFFF
        for (k in 0 until 16) data += (crc shr k) and 1
        var ones = 0
        for (x in data) { out += x; if (x == 1) { if (++ones == 5) { out += 0; ones = 0 } } else ones = 0 }
        repeat(4) { out += flag.toList() }
        var level = 1
        return IntArray(out.size) { if (out[it] == 0) level = 1 - level; level }
    }

    /**
     * Bell 202 AFSK (1200 Hz for a level 1, 2200 Hz for 0) at [baud] on FM of [devHz], as signed bytes at 2 MS/s, the
     * carrier [offsetHz] from the middle, with noise for [cn0DbHz] (carrier power over the noise density, dB-Hz).
     */
    fun afskFm(line: IntArray, offsetHz: Double, devHz: Double, cn0DbHz: Double, rnd: Random, baud: Double = 1_200.0, amp: Double = 40.0): ByteArray {
        val fs = 2_000_000.0
        val spb = fs / baud
        val lead = 20_000
        val t0 = lead + rnd.nextDouble() * spb
        val n = (line.size * spb).toInt() + 2 * lead
        val re = DoubleArray(n)
        val im = DoubleArray(n)
        var tone = rnd.nextDouble() * 2 * PI
        var ph = rnd.nextDouble() * 2 * PI
        for (i in 0 until n) {
            val b = Math.floor((i - t0) / spb).toInt()
            val on = b in line.indices
            if (on) tone += 2 * PI * (if (line[b] == 1) 1_200.0 else 2_200.0) / fs
            ph += 2 * PI * (offsetHz + if (on) devHz * sin(tone) else 0.0) / fs
            re[i] = amp * cos(ph); im[i] = amp * sin(ph)
        }
        val sigma = amp * sqrt(fs / (2 * 10.0.pow(cn0DbHz / 10)))
        return bytes(re, im, sigma, rnd)
    }

    /** A valid DF17 frame from [icao], random content. */
    fun df17(rnd: Random, icao: Int): ByteArray {
        val m = ByteArray(14)
        m[0] = ((17 shl 3) or 5).toByte()
        m[1] = (icao shr 16).toByte(); m[2] = (icao shr 8).toByte(); m[3] = icao.toByte()
        m[4] = ((11 shl 3) or rnd.nextInt(8)).toByte()
        for (i in 5 until 11) m[i] = rnd.nextInt(256).toByte()
        val c = ModeS.crc(m, 11)
        m[11] = (c shr 16).toByte(); m[12] = (c shr 8).toByte(); m[13] = c.toByte()
        return m
    }

    /**
     * Mode S frames at 2 MS/s as the HackRF hands them over: 0.5 µs pulses with 50 ns edges built at 20 MS/s, a carrier a
     * little off, the radio's 1.75 MHz filter, then every tenth sample from a random phase, noise for [snrDb] (pulse power
     * over the noise of one 2 MS/s sample), amplitude [amp].
     */
    val lastStarts = ArrayList<Int>()
    fun modeS(frames: List<ByteArray>, snrDb: Double, rnd: Random, amp: Double = 40.0): ByteArray {
        lastStarts.clear()
        val os = 10
        val gap = 600 * os
        val n = (frames.size + 2) * (120 * 20 + gap + 4_000)
        val env = DoubleArray(n)
        val starts = IntArray(frames.size)
        var at = 2000 * os / 10 + rnd.nextInt(os)
        frames.forEachIndexed { k, msg ->
            starts[k] = at
            lastStarts += at
            fun pulse(us: Double) {
                val s = at + (us * 20).toInt()
                for (j in 0 until 10) env[s + j] = 1.0
                env[s - 1] = maxOf(env[s - 1], 0.5); env[s + 10] = maxOf(env[s + 10], 0.5)
            }
            for (p in doubleArrayOf(0.0, 1.0, 3.5, 4.5)) pulse(p)
            for (bit in 0 until 112) {
                val one = (msg[bit / 8].toInt() shr (7 - bit % 8)) and 1 == 1
                pulse(8.0 + bit + if (one) 0.0 else 0.5)
            }
            at += 120 * 20 + gap + rnd.nextInt(4_000)
        }
        // The HackRF's baseband filter (MAX2837, 1.75 MHz): a fourth-order Butterworth at 0.875 MHz, two biquads.
        val ph0 = rnd.nextDouble() * 2 * PI
        val cfo = (rnd.nextDouble() - 0.5) * 400e3
        val fI = butterworth4(0.875e6, 20e6)
        val fQ = butterworth4(0.875e6, 20e6)
        val outN = n / os
        val re = DoubleArray(outN)
        val im = DoubleArray(outN)
        for (i in 0 until n) {
            val ph = ph0 + 2 * PI * cfo * i / 20e6
            val a = fI(env[i] * cos(ph))
            val b = fQ(env[i] * sin(ph))
            if (i % os == 0 && i / os < outN) { re[i / os] = a * amp; im[i / os] = b * amp }
        }
        val sigma = amp / sqrt(2 * 10.0.pow(snrDb / 10))
        return bytes(re, im, sigma, rnd)
    }
}

/**
 * How weak a signal each receiver still decodes, measured on signals as they reach the radio (noise for a given energy
 * per bit, the radio's frequency error, the sender's clock off, its filter): each test holds a receiver to the range it
 * reached, a few frames of margin under what it decodes today.
 */
class RangeTest {
    /** [iq] as the radio hands it over: 128 kB at a time. */
    private fun chunks(iq: ByteArray, feed: (ByteArray, Int) -> Unit) {
        var i = 0
        while (i < iq.size) { val k = minOf(131_072, iq.size - i); feed(iq.copyOfRange(i, i + k), k); i += k }
    }

    private fun adsb(snrDb: Double, count: Int = 300, seed: Long = 1): Pair<Int, Int> {
        val rnd = Random(seed)
        val fleet = IntArray(20) { 0x400000 + rnd.nextInt(0x3FFFFF) }
        val frames = List(count) { Air.df17(rnd, fleet[rnd.nextInt(fleet.size)]) }
        val iq = Air.modeS(frames, snrDb, rnd)
        val sent = frames.map { ModeS.hex(it) }.groupingBy { it }.eachCount().toMutableMap()
        var good = 0
        var bad = 0
        val d = AdsbDemodulator { msg, _ ->
            val h = ModeS.hex(msg)
            val left = sent[h] ?: 0
            if (left > 0) { good++; sent[h] = left - 1 } else bad++
        }
        var i = 0
        while (i < iq.size) { val k = minOf(131_072, iq.size - i); d.feed(iq.copyOfRange(i, i + k), k); i += k }
        return good to bad
    }

    /** AIS frames on channel A (25 kHz under the middle, which is fs/4 above the tuning), one at a time. */
    private fun ais(ebN0: Double, count: Int = 60, seed: Long = 2, radioOffHz: Double = 0.0): Int {
        val rnd = Random(seed)
        val got = HashSet<Int>()
        val rx = com.allnetworktools.data.sdr.AisReceiver { m, _ -> got += m.mmsi }
        val fs = com.allnetworktools.data.sdr.AisReceiver.SAMPLE_RATE
        repeat(count) { k ->
            val line = Air.hdlcLine(Air.aisType1(227_000_000 + k, rnd))
            val iq = Air.fsk(line, fs, 9_600.0, 2_400.0, 0.4, fs / 4 - 25_000 + radioOffHz + (rnd.nextDouble() - 0.5) * 1_000, ebN0, rnd, lead = 8_000)
            rx.feed(iq, iq.size)
        }
        return (0 until count).count { 227_000_000 + it in got }
    }

    /** APRS beacons one after the other into one receiver: how many come out. */
    private fun aprs(cn0: Double, count: Int = 40, seed: Long = 3, offHz: Double = 1_500.0, dev: Double = 3_000.0): Int {
        val rnd = Random(seed)
        val got = HashSet<String>()
        val rx = com.allnetworktools.data.sdr.AprsReceiver { got += it.comment ?: "" }
        repeat(count) { k ->
            val info = "!4903.50N/07201.75W>Beacon %03d".format(k)
            val line = Air.ax25Line(Air.ax25("F4ABC-9", "APRS", info))
            val iq = Air.afskFm(line, 500_000.0 + offHz, dev, cn0, rnd)
            chunks(iq) { b, n -> rx.feed(b, n) }
        }
        return (0 until count).count { "Beacon %03d".format(it) in got }
    }

    /** A sealed RS41 frame (status and GPS blocks, Reed-Solomon parity), frame number [nb]. */
    private fun rs41Frame(nb: Int): ByteArray {
        val R = com.allnetworktools.data.sdr.Rs41
        val f = ByteArray(R.STD_LEN)
        intArrayOf(0x86, 0x35, 0xf4, 0x40, 0x93, 0xdf, 0x1a, 0x60).forEachIndexed { i, b -> f[i] = b.toByte() }
        f[0x38] = 0x0F
        fun putBlock(pos: Int, id: Int, data: ByteArray): Int {
            f[pos] = id.toByte(); f[pos + 1] = data.size.toByte()
            data.copyInto(f, pos + 2)
            val crc = R.crc16(f, pos + 2, data.size)
            f[pos + 2 + data.size] = crc.toByte(); f[pos + 3 + data.size] = (crc shr 8).toByte()
            return pos + 4 + data.size
        }
        val status = ByteArray(40)
        status[0] = nb.toByte(); status[1] = (nb shr 8).toByte()
        "V3420117".toByteArray().copyInto(status, 2)
        status[10] = 29
        val p = putBlock(0x39, 0x79, status)
        val gps = ByteArray(21)
        fun put32(o: Int, v: Int) { for (k in 0 until 4) gps[o + k] = (v shr (8 * k)).toByte() }
        // About 48.8 N, 2.1 E at 15 km.
        put32(0, 419_500_000); put32(4, 15_400_000); put32(8, 479_300_000)
        gps[18] = 9
        putBlock(p + 0x2C, 0x7B, gps)
        val buf = f.copyOf(R.EXT_LEN)
        for (w in 0..1) {
            val par = R.rsParity(IntArray(231) { buf[0x38 + 2 * it + w].toInt() and 0xFF })
            for (i in 0 until 24) f[0x08 + 24 * w + i] = par[i].toByte()
        }
        return f
    }

    /** RS41 frames, one a second as the sonde sends them, through the sonde tool's chain. */
    private fun rs41(ebN0: Double, count: Int = 30, seed: Long = 4, offHz: Double = 1_300.0, narrow: Double = 0.0): Int {
        val rnd = Random(seed)
        val R = com.allnetworktools.data.sdr.Rs41
        val got = HashSet<Int>()
        val demod = com.allnetworktools.data.sdr.Rs41Demodulator(50_000.0) { f -> R.parse(f)?.let { got += it.frameNumber ?: -1 } }
        val d1 = com.allnetworktools.data.sdr.Decimator(4, 0.07, taps = 48)
        val d2 = com.allnetworktools.data.sdr.FloatDecimator(10, 0.024)
        val aRe = FloatArray(32768); val aIm = FloatArray(32768)
        val bRe = FloatArray(4096); val bIm = FloatArray(4096)
        val cRe = FloatArray(4096); val cIm = FloatArray(4096)
        val centre = if (narrow > 0) com.allnetworktools.data.sdr.CarrierCentre(50_000.0, narrow, bursty = false) else null
        repeat(count) { k ->
            val f = rs41Frame(100 + k)
            val bits = ArrayList<Int>()
            repeat(80) { bits += it % 2 }
            for (i in f.indices) { val raw = (f[i].toInt() and 0xFF) xor R.MASK[i % 64]; for (b in 0 until 8) bits += (raw shr b) and 1 }
            repeat(40) { bits += it % 2 }
            val iq = Air.fsk(bits.toIntArray(), 2_000_000.0, 4_800.0, 2_400.0, 0.5, 500_000.0 + offHz, ebN0, rnd, lead = 4_000)
            chunks(iq) { b, n ->
                val m = d1.process(b, n, aRe, aIm, 0)
                val q = d2.process(aRe, aIm, m, bRe, bIm)
                if (centre != null) { centre.process(bRe, bIm, q, cRe, cIm); demod.feed(cRe, cIm, q) } else demod.feed(bRe, bIm, q)
            }
        }
        return (0 until count).count { 100 + it in got }
    }

    /** FLARM packets alternating on both channels (868.2 / 868.4 MHz), ±50 kHz at 100 kchip/s, radio off by [offHz]. */
    private fun flarm(ebN0: Double, count: Int = 40, seed: Long = 6, offHz: Double = 0.0): Int {
        val rnd = Random(seed)
        val F = com.allnetworktools.data.sdr.Flarm
        val ts = (System.currentTimeMillis() / 1000).toInt()
        val sent = ArrayList<List<Int>>()
        val got = ArrayList<List<Int>>()
        val rx = com.allnetworktools.data.sdr.FlarmReceiver { got += it.bytes.take(F.PAYLOAD) }
        repeat(count) { k ->
            val (la, lo) = F.packPosition(45.3 + k * 1e-3, 5.9)
            val pkt = F.withVelocity(com.allnetworktools.data.sdr.Flarm.V6(0x100000 + k, lat19 = la, lon20 = lo, alt = 1850, aircraftType = 1, noTrack = false), 30.0, 135.0, 2.4)
            val payload = F.encodeV6(pkt, ts)
            sent += payload.take(F.PAYLOAD)
            val chips = F.chips(payload)
            // Energy per data bit: two chips.
            val iq = Air.fsk(chips, 2_000_000.0, 100_000.0, 50_000.0, 0.0, (if (k % 2 == 0) 400_000.0 else 600_000.0) + offHz, ebN0 - 3.0, rnd, lead = 6_000)
            chunks(iq) { b, n -> rx.feed(b, n) }
        }
        return sent.count { it in got }
    }

    /** M10 frames through the sonde tool's chain: symbols at 9615 Bd (two a bit), FSK ±[dev], the radio off by [offHz]. */
    private fun m10(ebN0: Double, count: Int = 30, seed: Long = 7, dev: Double = 4_300.0, offHz: Double = 3_000.0, bt: Double = 1.8): Int {
        val rnd = Random(seed)
        val M = com.allnetworktools.data.sdr.Meteomodem
        val sent = ArrayList<List<Byte>>()
        val got = ArrayList<List<Byte>>()
        val demod = com.allnetworktools.data.sdr.MeteomodemDemodulator(100_000.0) { got += it.toList() }
        val d1 = com.allnetworktools.data.sdr.Decimator(4, 0.07, taps = 48)
        val d3 = com.allnetworktools.data.sdr.FloatDecimator(5, 0.05)
        val aRe = FloatArray(32768); val aIm = FloatArray(32768)
        val cRe = FloatArray(8192); val cIm = FloatArray(8192)
        repeat(count) {
            val f = ByteArray(M.M10_LEN)
            f[0] = 0x64; f[1] = 0x9F.toByte(); f[2] = 0x20
            for (i in 3 until f.size - 2) f[i] = rnd.nextInt(256).toByte()
            val cs = M.check(f, f.size - 2)
            f[f.size - 2] = (cs shr 8).toByte(); f[f.size - 1] = cs.toByte()
            sent += f.toList()
            val bits = ArrayList<Int>()
            repeat(48) { bits += 0 }
            for (b in f) for (i in 7 downTo 0) bits += (b.toInt() shr i) and 1
            repeat(16) { bits += 0 }
            val sym = ArrayList<Int>()
            var level = 1
            for (bit in bits) { val s1 = -level; val s2 = if (bit == 1) -s1 else s1; sym += (s1 + 1) / 2; sym += (s2 + 1) / 2; level = s2 }
            // Energy per data bit: two symbols.
            val iq = Air.fsk(sym.toIntArray(), 2_000_000.0, M.M10_BAUD * (1 + 5e-5), dev, bt, 500_000.0 + offHz, ebN0 - 3.0, rnd, lead = 4_000)
            chunks(iq) { b, n ->
                val m = d1.process(b, n, aRe, aIm, 0)
                val q = d3.process(aRe, aIm, m, cRe, cIm)
                demod.feed(cRe, cIm, q)
            }
        }
        return sent.count { it in got }
    }

    /** DFM frames through the sonde tool's chain (50 kS/s): Manchester chips at 2500 Bd, FSK ±[dev], the radio off by [offHz]. */
    private fun dfm(ebN0: Double, count: Int = 30, seed: Long = 8, offHz: Double = 2_000.0, dev: Double = 2_400.0, bt: Double = 0.5): Int {
        val rnd = Random(seed)
        val D = com.allnetworktools.data.sdr.Dfm
        val sent = ArrayList<List<Int>>()
        val got = ArrayList<List<Int>>()
        val demod = com.allnetworktools.data.sdr.DfmDemodulator(50_000.0) { f ->
            val (c, a, b) = D.blocks(f)
            if (c != null && a != null && b != null) got += c.toList() + a.toList() + b.toList()
        }
        val d1 = com.allnetworktools.data.sdr.Decimator(4, 0.07, taps = 48)
        val d2 = com.allnetworktools.data.sdr.FloatDecimator(10, 0.024)
        val aRe = FloatArray(32768); val aIm = FloatArray(32768)
        val bRe = FloatArray(4096); val bIm = FloatArray(4096)
        repeat(count) { k ->
            val conf = intArrayOf(0xB, 0xC, rnd.nextInt(16), rnd.nextInt(16), rnd.nextInt(16), rnd.nextInt(16), k % 2)
            val a = IntArray(12) { rnd.nextInt(16) } + intArrayOf(k % 9)
            val b = IntArray(12) { rnd.nextInt(16) } + intArrayOf((k + 1) % 9)
            sent += D.nibbleBits(conf).toList() + D.nibbleBits(a).toList() + D.nibbleBits(b).toList()
            val chips = ArrayList<Int>()
            repeat(48) { chips += it % 2 }
            for (bit in D.frame(conf, a, b)) { if (bit == 1) { chips += 0; chips += 1 } else { chips += 1; chips += 0 } }
            repeat(8) { chips += it % 2 }
            // Energy per data bit: two chips.
            val iq = Air.fsk(chips.toIntArray(), 2_000_000.0, D.BAUD * (1 + 2e-4), dev, bt, 500_000.0 + offHz, ebN0 - 3.0, rnd, lead = 4_000)
            chunks(iq) { buf, n ->
                val m = d1.process(buf, n, aRe, aIm, 0)
                val q = d2.process(aRe, aIm, m, bRe, bIm)
                demod.feed(bRe, bIm, q)
            }
        }
        return sent.count { it in got }
    }

    /** A POCSAG alphanumeric page as a transmitter sends it: 576 preamble bits, then batches of a sync word and 16 codewords. */
    private fun pocsagLine(ric: Int, text: String): IntArray {
        val P = com.allnetworktools.data.sdr.Pocsag
        val chars = (text + "\u0004").flatMap { c -> (0 until 7).map { (c.code shr it) and 1 } }
        val payload = chars.chunked(20).map { ch -> var v = 0; for (k in 0 until 20) v = (v shl 1) or (if (k < ch.size) ch[k] else 0); v }
        val words = ArrayList<Int>()
        while (words.size % 16 != (ric and 7) * 2) words += P.IDLE
        words += P.encode((((ric ushr 3) and 0x3FFFF) shl 2) or 3)
        payload.forEach { words += P.encode((1 shl 20) or it) }
        words += P.IDLE
        while (words.size % 16 != 0) words += P.IDLE
        val bits = ArrayList<Int>()
        repeat(576) { bits += if (it % 2 == 0) 1 else 0 }
        fun word(w: Int) { for (k in 31 downTo 0) bits += (w ushr k) and 1 }
        words.chunked(16).forEach { batch -> word(P.SYNC); batch.forEach(::word) }
        repeat(64) { bits += if (it % 2 == 0) 1 else 0 }
        return bits.toIntArray()
    }

    /**
     * Pages at [baud] on the first French e*Message channel, one after the other, the radio off by [offHz]: a strong one
     * first, as a busy channel has, then [count] at [ebN0].
     */
    private fun pocsag(ebN0: Double, count: Int = 20, seed: Long = 9, baud: Int = 1200, offHz: Double = 1_500.0): Int {
        val rnd = Random(seed)
        val channels = com.allnetworktools.data.sdr.PocsagNetworks.France.channelsHz
        val got = HashSet<String>()
        val rx = com.allnetworktools.data.sdr.PocsagReceiver(channels) { got += it.text }
        val f = (channels[0] - rx.centerHz).toDouble() + offHz
        fun send(ric: Int, text: String, e: Double) {
            val iq = Air.fsk(pocsagLine(ric, text), 2_000_000.0, baud.toDouble(), 4_500.0, 0.0, f, e, rnd, lead = 20_000)
            chunks(iq) { b, n -> rx.feed(b, n) }
        }
        send(1_000_000, "Strong page", 30.0)
        repeat(count) { k -> send(1_234_560 + k, "Page %03d".format(k), ebN0) }
        return (0 until count).count { "Page %03d".format(it) in got }
    }

    // Each receiver at the edge of its range today, frames decoded out of those sent (what it decoded before this work
    // in brackets, on the same signals).

    /** ADS-B at 14 dB per sample (24 of 100 before): the pulses read sample by sample, ½-sample timing included. */
    @Test fun adsbWeakFrames() {
        val (good, bad) = adsb(14.0, 100)
        assertTrue("ADS-B at 14 dB: $good of 100", good >= 60)
        assertEquals("wrong frames", 0, bad)
    }

    /** AIS at 12 dB (none of 30 before), then 14 dB with the radio 3 kHz off. */
    @Test fun aisWeakBursts() {
        val weak = ais(12.0, 30)
        assertTrue("AIS at 12 dB: $weak of 30", weak >= 14)
        val off = ais(14.0, 30, radioOffHz = 3_000.0)
        assertTrue("AIS at 14 dB, 3 kHz off: $off of 30", off >= 20)
    }

    /** APRS at 50 dB-Hz (none before), the radio 2.5 kHz off. */
    @Test fun aprsWeakBeacons() {
        val n = aprs(50.0, 20, offHz = 2_500.0)
        assertTrue("APRS at 50 dB-Hz: $n of 20", n >= 16)
    }

    /** RS41 at 10 dB, through the sonde tool's chain (none before). */
    @Test fun rs41WeakFrames() {
        val n = rs41(10.0, 20, narrow = 6_000.0)
        assertTrue("RS41 at 10 dB: $n of 20", n >= 13)
    }

    /** FLARM at 10 dB per data bit (none before). */
    @Test fun flarmWeakPackets() {
        val n = flarm(10.0, 20)
        assertTrue("FLARM at 10 dB: $n of 20", n >= 13)
    }

    /** M10 at 11 dB with the radio 6 kHz off (none before: it read the symbols at twice their rate). */
    @Test fun m10WeakFrames() {
        val n = m10(11.0, 20, offHz = 6_000.0)
        assertTrue("M10 at 11 dB: $n of 20", n >= 13)
    }

    /** DFM at 10 dB with the radio 3 kHz off (none before: it read the chips at twice their rate). */
    @Test fun dfmWeakFrames() {
        val n = dfm(10.0, 20, offHz = 3_000.0, dev = 3_000.0)
        assertTrue("DFM at 10 dB: $n of 20", n >= 9)
    }

    /** POCSAG at 12 dB per bit, 1200 bit/s, the radio 2.5 kHz off (none before: the discriminator needed 18 dB). */
    @Test fun pocsagWeakPages() {
        val n = pocsag(12.0, 10, offHz = 2_500.0)
        assertTrue("POCSAG at 12 dB: $n of 10", n >= 7)
    }
}
