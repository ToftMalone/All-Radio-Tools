package com.allnetworktools.data.sdr

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.sin

/** What an nRF24 device looks like from its packets. */
enum class Nrf24Kind { LogitechMouse, LogitechKeyboard, Logitech, Microsoft, Other }

/** One Enhanced ShockBurst packet: its address, payload, channel and level. */
class Nrf24Packet(val address: ByteArray, val payload: ByteArray, val channel: Int, val levelDb: Float) {
    val addressText: String get() = address.joinToString(":") { "%02X".format(it.toInt() and 0xFF) }
}

/**
 * Nordic nRF24 Enhanced ShockBurst, the 2.4 GHz link of many wireless mice, keyboards and presenters (Logitech
 * Unifying, Microsoft, and the cheap ones): preamble, a 3 to 5-byte address, a 9-bit control field (length, packet id,
 * no-ack), up to 32 bytes, CRC-16. Read without knowing the address, as MouseJack does: any preamble followed by bits
 * whose CRC holds. Detection only: which devices are around, of what kind, on which channels; keystrokes are not shown.
 * After the Mayhem firmware's nrf_rx.
 */
object Nrf24 {
    fun channelHz(ch: Int): Long = 2_400_000_000L + ch * 1_000_000L

    /** CRC-16-CCITT over [n] bits, from all ones. */
    fun crc16(bits: IntArray, from: Int, n: Int): Int {
        var crc = 0xFFFF
        for (i in 0 until n) {
            val b = bits[from + i]
            crc = crc xor (b shl 15)
            crc = if (crc and 0x8000 != 0) (crc shl 1) xor 0x1021 else crc shl 1
            crc = crc and 0xFFFF
        }
        return crc
    }

    /** A packet's bits on the air, preamble first (for the tests). */
    fun airBits(address: ByteArray, payload: ByteArray, pid: Int = 0): IntArray {
        val body = ArrayList<Int>()
        for (b in address) for (k in 7 downTo 0) body += (b.toInt() shr k) and 1
        for (k in 5 downTo 0) body += (payload.size shr k) and 1
        body += (pid shr 1) and 1; body += pid and 1; body += 0
        for (b in payload) for (k in 7 downTo 0) body += (b.toInt() shr k) and 1
        val crc = crc16(body.toIntArray(), 0, body.size)
        for (k in 15 downTo 0) body += (crc shr k) and 1
        val first = body[0]
        return p8(first) + body.toIntArray()
    }

    /** The preamble before an address starting with [first]: alternating, its last bit unlike the address's first. */
    private fun p8(first: Int) = IntArray(8) { i -> if (i % 2 == 0) first else 1 - first }.let { p -> if (p[7] == first) IntArray(8) { 1 - p[it] } else p }

    /**
     * The packet in [bits] (from just after a preamble), trying 5, 4 and 3-byte addresses: the one whose CRC holds.
     */
    fun parse(bits: IntArray, n: Int, channel: Int, levelDb: Float): Nrf24Packet? {
        for (alen in intArrayOf(5, 4, 3)) {
            val a = alen * 8
            if (n < a + 9 + 16) continue
            var len = 0
            for (k in 0 until 6) len = (len shl 1) or bits[a + k]
            if (len > 32) continue
            val total = a + 9 + len * 8
            if (n < total + 16) continue
            var crc = 0
            for (k in 0 until 16) crc = (crc shl 1) or bits[total + k]
            if (crc16(bits, 0, total) != crc) continue
            val addr = ByteArray(alen) { i -> var v = 0; for (k in 0 until 8) v = (v shl 1) or bits[i * 8 + k]; v.toByte() }
            // An address of all zeros or all ones is noise that happened to pass.
            if (addr.all { it.toInt() == 0 } || addr.all { it.toInt() == -1 }) continue
            val pay = ByteArray(len) { i -> var v = 0; for (k in 0 until 8) v = (v shl 1) or bits[a + 9 + i * 8 + k]; v.toByte() }
            return Nrf24Packet(addr, pay, channel, levelDb)
        }
        return null
    }

    /** What a device is, from one of its payloads. */
    fun kind(p: ByteArray): Nrf24Kind {
        if (p.isEmpty()) return Nrf24Kind.Other
        // Logitech Unifying: the last byte makes the sum zero.
        if (p.size >= 5 && p.sumOf { it.toInt() and 0xFF } and 0xFF == 0) {
            return when (p[1].toInt() and 0xFF) {
                0xC2 -> Nrf24Kind.LogitechMouse
                0xD3, 0xC1, 0x4B -> Nrf24Kind.LogitechKeyboard
                else -> Nrf24Kind.Logitech
            }
        }
        // Microsoft: a device type byte, then 0x78 (keyboard) or 0x38.
        if (p.size >= 16 && (p[1].toInt() and 0xFF) in intArrayOf(0x78, 0x38)) return Nrf24Kind.Microsoft
        return Nrf24Kind.Other
    }

    /** Logitech mouse frames are not encrypted: a receiver takes forged ones (MouseJack). */
    fun unencryptedMouse(kind: Nrf24Kind) = kind == Nrf24Kind.LogitechMouse

    /** GFSK at [sps] samples a bit, 2 Mbit/s with ±320 kHz (for the tests). */
    fun modulate(bits: IntArray, sps: Int = 4, devHz: Double = 320_000.0, rate: Double = 8e6, leadBits: Int = 40): Pair<FloatArray, FloatArray> {
        val n = (bits.size + 2 * leadBits) * sps
        val re = FloatArray(n); val im = FloatArray(n)
        var ph = 0.0
        var f = 0.0
        for (k in 0 until n) {
            val b = (k / sps) - leadBits
            val target = if (b in bits.indices) (if (bits[b] == 1) devHz else -devHz) else 0.0
            f += (target - f) * 0.5
            ph += 2 * PI * f / rate
            val on = b in -8 until bits.size + 8
            re[k] = if (on) cos(ph).toFloat() else 0f; im[k] = if (on) sin(ph).toFloat() else 0f
        }
        return re to im
    }
}

/**
 * Enhanced ShockBurst at 2 Mbit/s from 8 MS/s with the channel centred. With no address known there is nothing to look for but a rise of the
 * power, which shows a packet 2 dB over the noise already; nothing else is done while the channel is quiet. Then:
 * - where the burst starts and ends comes from its power, its carrier from the alternating preamble, and its timing from reading its first
 *   80 bits at each eighth of a bit: the preamble's phase swings too little to tell it. The same bits give the sender's deviation and a finer carrier;
 * - [CpmReader] reads the whole burst by following its phase, [Nrf24.parse] finds the address's length by the CRC, and a packet that fails it is
 *   mended with the rows of bits that came closest.
 *
 * Half of the 10-byte packets are read at 7.5 dB Eb/N0, where a discriminator needs 14.7. The CRC-16 is then asked a few hundred times about
 * a burst, so a packet that needed help counts only once its address was read twice: the same wrong bits do not come twice.
 */
class Nrf24Demod(private val onPacket: (Nrf24Packet) -> Unit) {
    /** The channel listened to: what was heard on another is dropped with its noise and offset, or its last packet would be counted on the new one. */
    var channel = 0
        set(value) {
            if (value != field) { tape.clear(); waiting = 0; up = false; quiet = 0; risen = -1000; until = 0 }
            field = value
        }
    private val tape = GfskTape(REACH + 200)
    private var sum = 0f
    private var up = false
    private var quiet = 0
    private var risen = -1000L
    private val before = FloatArray(AGO)
    /** Rises of the power whose longest packet is still to come in: one of the noise just before a packet must not hide it. */
    private val rises = LongArray(16)
    private var waiting = 0
    /** Samples before this one belong to a burst already looked at. */
    private var until = 0L
    private var credit = CREDIT * READ_EVERY

    private val narrow = CpmReader(SHAPE, hold = 10.0, clock = 0f)
    /** For the many compatible chips that send an index of 0.5. */
    private val broad = CpmReader(CpmShape.gaussian(0.5, 0.5), hold = 10.0, clock = 0f)
    private var reader = narrow
    private val soft = FloatArray(LEAD + LONGEST + TAIL)
    private val bits = IntArray(soft.size)
    /** The preamble and the first bit of the address, which goes on alternating, drawn at every quarter of a sample; the other preamble is its mirror image. */
    private val preRe = Array(4) { FloatArray(PRE * SPS) }
    private val preIm = Array(4) { FloatArray(PRE * SPS) }
    private val zRe = FloatArray(PRE); private val zIm = FloatArray(PRE)
    private val mRe = FloatArray(PRE); private val mIm = FloatArray(PRE)
    /** For each eighth of a bit, the best carrier (rad a bit) and how well the preamble fits with it. */
    private val turns = DoubleArray(8)
    private val fits = FloatArray(8)

    /** Addresses only read with help so far, the oldest given up first, and those counted on. */
    private val doubtful = ArrayDeque<Nrf24Packet>()
    private val sure = LinkedHashSet<String>()

    init {
        for (f in 0 until 4) for (i in 0 until PRE * SPS) {
            var p = 0.0
            for (b in 0 until PRE) p += (if (b % 2 == 0) PI else -PI) * INDEX * SHAPE.share((i + f / 4.0) / SPS - b - 0.5)
            preRe[f][i] = cos(p).toFloat(); preIm[f][i] = sin(p).toFloat()
        }
    }

    fun feed(re: FloatArray, im: FloatArray, n: Int) {
        var i = 0
        while (i < n) {
            val m = minOf(GfskTape.BLOCK, n - i)
            tape.put(re, im, i, m)
            watch(m)
            i += m
        }
    }

    /** The newest [count] samples: the power over [WIDE] of them against the noise's. */
    private fun watch(count: Int) {
        credit = minOf(CREDIT * READ_EVERY, credit + count)
        val x = tape.re; val y = tape.im
        val first = maxOf(WIDE, tape.size - count)
        if (first >= tape.size) return
        // Anew each time: what is added and taken away leaves its rounding behind.
        sum = tape.power(first - WIDE, first) * WIDE
        val loud = RISE * WIDE * tape.floor
        for (o in first until tape.size) {
            sum += x[o] * x[o] + y[o] * y[o] - x[o - WIDE] * x[o - WIDE] - y[o - WIDE] * y[o - WIDE]
            val k = tape.base + o
            val ago = (k % AGO).toInt()
            val old = before[ago]; before[ago] = sum
            if (sum > loud) {
                // Over the noise, or three times what it was 48 samples before: what a strong packet leaves behind must not hide the next.
                if (!up || (sum > 3 * old && k - risen > 80)) { up = true; risen = k; if (waiting < rises.size) rises[waiting++] = k - WIDE + 1 }
                quiet = 0
            } else if (up && ++quiet > 24) up = false
            while (waiting > 0 && k - rises[0] >= REACH) {
                val at = rises[0]
                waiting--
                for (j in 0 until waiting) rises[j] = rises[j + 1]
                if (at + 48 >= until) until = maxOf(until, tape.base + burst((at - tape.base).toInt()))
            }
        }
    }

    /** The burst whose power rose about place [near]: read if it is a packet. Returns where it ends, 0 if it was none: what rose behind it has its own look. */
    private fun burst(near: Int): Int {
        // Its first and last samples: where the sum of the power, less what lies halfway from the noise to it, is the lowest and the highest.
        val x = tape.re; val y = tape.im
        val level = tape.power(near + 8, near + 72)
        val middle = (level + tape.floor) / 2
        var s = 0f; var least = 0f
        var start = maxOf(1, near - 40)
        for (i in start until near + 48) { s += x[i] * x[i] + y[i] * y[i] - middle; if (s < least) { least = s; start = i + 1 } }
        var most = 0f; var end = start
        s = 0f
        for (i in start until minOf(start + (LONGEST + 10) * SPS, tape.size)) {
            s += x[i] * x[i] + y[i] * y[i] - middle
            if (s > most) { most = s; end = i + 1 } else if (s < most - 40 * middle) break
        }
        val long = (end - start) / SPS
        if (long < SHORTEST || long > LONGEST) return 0
        // A slice of Wi-Fi turns from a sample to the next as noise does, by 0.64 of its power after the filter; a packet at 6 dB by 0.86.
        var r = 0f; var q = 0f; var p = 0f
        for (i in start + 2 until end - 2) {
            r += x[i] * x[i - 1] + y[i] * y[i - 1]; q += y[i] * x[i - 1] - x[i] * y[i - 1]; p += x[i] * x[i] + y[i] * y[i]
        }
        if (r * r + q * q < NARROW * NARROW * p * p) return 0
        // A channel full of Bluetooth: at a third of a millisecond here for each, the phone could not follow.
        if (credit < READ_EVERY) return 0
        credit -= READ_EVERY
        carriers(start)
        reader = narrow
        val probe = minOf(long, 80)
        var fit = 0f; var at = 0.0; var rough = 0.0; var turn = 0.0; var wider = 0f
        for (e in 0 until 8) {
            read(place(start, e), turns[e], probe, 0f, PRE)
            if (reader.fit > fit) { fit = reader.fit; at = place(start, e); rough = turns[e]; turn = reader.endTurn * SPS }
        }
        for (w in WIDER) { read(at, rough, probe, w, PRE); if (reader.fit > fit) { fit = reader.fit; wider = w; turn = reader.endTurn * SPS } }
        // The widest fits best, or none explains what stands over the noise: perhaps a sender half as wide again, whose timing the narrow shape does not tell.
        if (wider == WIDER.last() || fit < OTHER * (1 - tape.floor / level)) {
            reader = broad
            // Half as long again, given back if it was worth it.
            credit -= READ_EVERY / 2
            var other = 0f
            for (e in 0 until 8) {
                read(place(start, e), turns[e], probe, 0f, PRE)
                if (reader.fit > fit && reader.fit > other) { other = reader.fit; at = place(start, e); wider = 0f; turn = reader.endTurn * SPS }
            }
            if (other > 0f) {
                fit = other
                read(at, turn, probe, BROADER, PRE)
                if (reader.fit > fit) { fit = reader.fit; wider = BROADER; turn = reader.endTurn * SPS }
            } else reader = narrow
        }
        if (fit < LIKE) return 0
        val from = at - LEAD * SPS
        val count = LEAD + long + TAIL
        val last = LEAD + (end - at) / SPS
        read(from, turn, count, wider, probe)
        var got = parse(count, last, level)
        val straight = got != null && plain
        if (got == null) reader.mend(LEAD + 2, minOf(count, last.toInt() + 3), TRIES) { got = parse(count, last, level); got != null }
        hand(got ?: return 0, straight)
        if (reader === broad) credit += READ_EVERY / 2
        return end
    }

    /** The start of a bit at the eighth [e] of one nearest to the burst's own [start]. */
    private fun place(start: Int, e: Int) = 4 * Math.round((start + 4 - e / 2.0 - 0.125) / 4) + e / 2.0 + 0.125

    /** [count] bits from the one that starts at sample [at], the carrier turning by [turn] rad a bit as measured over [trust] of them. */
    private fun read(at: Double, turn: Double, count: Int, wider: Float, trust: Int) {
        reader.read(tape.re, tape.im, tape.size, at + SPS / 2, SPS.toDouble(), turn / SPS, count, soft, trust = trust, wider = wider)
    }

    /** The preamble, either way, around place [start] and with any carrier within 190 kHz: the best carrier for each eighth of a bit. */
    private fun carriers(start: Int) {
        val x = tape.re; val y = tape.im
        fits.fill(-1f)
        for (i in maxOf(0, start - 10)..start + 10) for (f in 0 until 4) {
            val a = preRe[f]; val b = preIm[f]
            for (k in 0 until PRE) {
                var r = 0f; var q = 0f; var r2 = 0f; var q2 = 0f
                for (j in k * SPS until (k + 1) * SPS) {
                    val xa = x[i + j] * a[j]; val yb = y[i + j] * b[j]; val ya = y[i + j] * a[j]; val xb = x[i + j] * b[j]
                    r += xa + yb; q += ya - xb; r2 += xa - yb; q2 += ya + xb
                }
                zRe[k] = r; zIm[k] = q; mRe[k] = r2; mIm[k] = q2
            }
            // A start far from the burst's edge counts a little less.
            val off = (i - start) / 4f
            val near = 1 - 0.01f * off * off
            val eighth = Math.floorMod(4 * i - f, 16) / 2
            for (w in -6..6) {
                val turn = w * PI / 36
                val m = maxOf(along(zRe, zIm, turn), along(mRe, mIm, turn)) * near
                if (m > fits[eighth]) { fits[eighth] = m; turns[eighth] = turn }
            }
        }
    }

    private fun along(re: FloatArray, im: FloatArray, turn: Double): Float {
        val c = cos(turn).toFloat(); val s = -sin(turn).toFloat()
        var cr = 1f; var ci = 0f; var r = 0f; var q = 0f
        for (k in 0 until PRE) {
            r += re[k] * cr - im[k] * ci; q += re[k] * ci + im[k] * cr
            val t = cr * c - ci * s; ci = cr * s + ci * c; cr = t
        }
        return r * r + q * q
    }

    /** Whether the packet [parse] gave started where the power rose, give or take a bit. */
    private var plain = false

    /**
     * The packet in the [count] bits read, whose power ends at bit [last]. A preamble moved by a bit looks like the opposite one, and a sender may be
     * heard a few bits before it starts: several starts are tried, each with a preamble alternating before it and the burst's own end behind.
     */
    private fun parse(count: Int, last: Double, level: Float): Nrf24Packet? {
        for (shift in SHIFTS) {
            val from = LEAD + 8 + shift
            val n = count - from
            if (n < 24 + 9 + 16) continue
            var changes = 0
            for (j in 0..6) if (reader.symbols[from - j] != reader.symbols[from - j - 1]) changes++
            if (changes < 6) continue
            for (i in 0 until n) bits[i] = reader.symbols[from + i].toInt()
            val p = Nrf24.parse(bits, n, channel, (10 * log10(maxOf(level, 1e-12f)))) ?: continue
            val end = from + 8 * p.address.size + 9 + 8 * p.payload.size + 16
            if (abs(end - last) > (if (shift > 9) 20 else if (shift > 3) 10 else 5)) continue
            plain = abs(shift) <= 1
            return p
        }
        return null
    }

    private fun hand(p: Nrf24Packet, straight: Boolean) {
        val name = p.addressText
        if (name !in sure) {
            val twin = doubtful.firstOrNull { it.address.contentEquals(p.address) }
            if (!straight && twin == null) {
                if (doubtful.size == DOUBTFUL) doubtful.removeFirst()
                doubtful.addLast(p)
                return
            }
            if (twin != null) { doubtful.remove(twin); SdrHealth.good(); onPacket(twin) }
            if (sure.size == SURE) sure.remove(sure.first())
            sure += name
        }
        SdrHealth.good()
        onPacket(p)
    }

    /** Signed 8-bit IQ pairs. */
    fun feed(buf: ByteArray, len: Int, re: FloatArray, im: FloatArray) {
        var off = 0
        while (off + 1 < len) {
            val m = minOf(re.size, (len - off) / 2)
            for (i in 0 until m) { re[i] = buf[off + 2 * i] / 128f; im[i] = buf[off + 2 * i + 1] / 128f }
            feed(re, im, m)
            off += 2 * m
        }
    }

    companion object {
        const val SPS = GfskTape.SPS
        const val SAMPLE_RATE = 8_000_000
        /** 5-byte address, control field, 32 bytes, CRC. */
        const val MAX_BITS = 40 + 9 + 256 + 16
        /** +/-160 kHz a Mbit/s, by the data sheet, which the parts only come near: others are tried, as what a bit turns beyond this one. */
        private const val INDEX = 0.32
        private val SHAPE = CpmShape.gaussian(INDEX, 0.5)
        private val WIDER = floatArrayOf((PI * (0.28 - INDEX)).toFloat(), (PI * (0.37 - INDEX)).toFloat(), (PI * (0.43 - INDEX)).toFloat())
        /** The same beyond an index of 0.5, for 0.6. */
        private const val BROADER = (0.1 * PI).toFloat()
        /** Alternating bits the carrier is measured on: the preamble and the one it runs into. */
        private const val PRE = 9
        /** Bits read before the preamble and after the burst; bits of the longest burst (the carrier may be there some bits before and after) and of the shortest. */
        private const val LEAD = 4
        private const val TAIL = 5
        private const val LONGEST = 8 + MAX_BITS + 20
        private const val SHORTEST = 8 + 24 + 9 + 16 - 1
        /** Samples waited for after a rise. */
        private const val REACH = (LONGEST + 14) * SPS
        /** A rise: this many times the noise's power over that many samples. 2.2 to 3.5 find as many packets. */
        private const val RISE = 2.6f
        private const val WIDE = 8 * SPS
        private const val AGO = 48
        private const val NARROW = 0.74f
        /** The share of the power an nRF24 packet explains, at the least. */
        private const val LIKE = 0.42f
        /** Under this share of what stands over the noise, a burst was read with the wrong deviation. */
        private const val OTHER = 0.94f
        private val SHIFTS = intArrayOf(0, 1, -1, 2, -2, 3, -3) + IntArray(17) { it + 4 }
        private const val TRIES = 8
        /** Bursts read: 60 in a row, then one every 4 ms. */
        private const val READ_EVERY = 32_000
        private const val CREDIT = 60
        private const val DOUBTFUL = 32
        private const val SURE = 256
    }
}
