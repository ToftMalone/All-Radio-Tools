// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Kristijonas Adomaitis and OnAir contributors
// The target state decoding is ported to Kotlin from OnAir SDR (https://on-air.dev) and changed for All Radio Tools, 2026.

package com.allnetworktools.data.sdr

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Mode S / ADS-B on 1090 MHz (ICAO Annex 10 vol. IV; decoding as described in "The 1090 MHz Riddle", J. Sun,
 * TU Delft): pulse-position modulation at 1 Mbit/s, 8 µs preamble, 56- or 112-bit frames with a 24-bit CRC.
 */
object ModeS {
    private val crcTable = IntArray(256).also { t ->
        for (i in 0 until 256) {
            var c = i shl 16
            repeat(8) { c = if (c and 0x800000 != 0) (c shl 1) xor 0xFFF409 else c shl 1 }
            t[i] = c and 0xFFFFFF
        }
    }

    /** CRC-24 (generator 0x1FFF409) of the first [bytes] bytes. */
    fun crc(msg: ByteArray, bytes: Int): Int {
        var c = 0
        for (i in 0 until bytes) c = ((c shl 8) xor crcTable[((c shr 16) xor (msg[i].toInt() and 0xFF)) and 0xFF]) and 0xFFFFFF
        return c
    }

    /** Parity check of an extended squitter (DF17/18): CRC of the first 88 bits equals the last 24. */
    fun parityOk(msg: ByteArray): Boolean {
        if (msg.size < 14) return false
        val pi = ((msg[11].toInt() and 0xFF) shl 16) or ((msg[12].toInt() and 0xFF) shl 8) or (msg[13].toInt() and 0xFF)
        return crc(msg, 11) == pi
    }

    /** CRC of the first 88 bits XOR the parity field: 0 for a good extended squitter, else the error's fingerprint. */
    fun syndrome(msg: ByteArray): Int =
        crc(msg, 11) xor (((msg[11].toInt() and 0xFF) shl 16) or ((msg[12].toInt() and 0xFF) shl 8) or (msg[13].toInt() and 0xFF))

    /** The syndrome of an error on each bit of a 112-bit message alone. */
    private val single = IntArray(112).also { t ->
        val m = ByteArray(14)
        for (i in 0 until 112) { m[i / 8] = (0x80 ushr (i % 8)).toByte(); t[i] = syndrome(m); m[i / 8] = 0 }
    }

    fun syndromeOf(bit: Int): Int = single[bit]

    /** The bit whose error alone gives [syndrome], or null. */
    fun singleBit(syndrome: Int): Int? = single.indexOf(syndrome).takeIf { it >= 0 }

    fun df(msg: ByteArray) = (msg[0].toInt() and 0xFF) shr 3

    fun icao(msg: ByteArray) = ((msg[1].toInt() and 0xFF) shl 16) or ((msg[2].toInt() and 0xFF) shl 8) or (msg[3].toInt() and 0xFF)

    /** DF20 / DF21: the address the parity is overlaid with (the CRC of the first 88 bits XOR the last 24). */
    fun apAddress(msg: ByteArray) = crc(msg, 11) xor (((msg[11].toInt() and 0xFF) shl 16) or ((msg[12].toInt() and 0xFF) shl 8) or (msg[13].toInt() and 0xFF))

    fun hex(msg: ByteArray) = msg.joinToString("") { "%02X".format(it) }

    fun fromHex(s: String) = ByteArray(s.length / 2) { s.substring(2 * it, 2 * it + 2).toInt(16).toByte() }
}

/** What one extended squitter carries. */
sealed interface AdsbInfo {
    data class Identification(val callsign: String, val category: Int) : AdsbInfo
    data class Position(val altitudeFt: Int?, val odd: Boolean, val latCpr: Int, val lonCpr: Int) : AdsbInfo
    data class Velocity(val speedKt: Double?, val headingDeg: Double?, val verticalFtMin: Int?, val airspeed: Boolean) : AdsbInfo
    /**
     * TC 29 target state and status: what the crew set. [selAltFt] from the MCP / FCU or the FMS ([selAltFms]), the
     * barometric setting, the selected heading, and the engaged autopilot modes (null when the aircraft does not say).
     */
    data class TargetState(val selAltFt: Int?, val selAltFms: Boolean, val qnhHpa: Double?, val selHeadingDeg: Double?, val modes: Set<String>?) : AdsbInfo
    data class Other(val typeCode: Int) : AdsbInfo
}

object AdsbDecode {
    private const val CHARS = "#ABCDEFGHIJKLMNOPQRSTUVWXYZ##### ###############0123456789######"

    /** Bits [from, from+len) of the 112-bit message, MSB first. */
    private fun bits(m: ByteArray, from: Int, len: Int): Int {
        var v = 0
        for (i in from until from + len) v = (v shl 1) or ((m[i / 8].toInt() shr (7 - i % 8)) and 1)
        return v
    }

    /** Decodes a DF17/18 message that passed its parity check. */
    fun decode(m: ByteArray): AdsbInfo {
        val tc = bits(m, 32, 5)
        return when (tc) {
            in 1..4 -> {
                val cs = (0 until 8).map { CHARS[bits(m, 40 + 6 * it, 6)] }.joinToString("").replace("#", "").trim()
                AdsbInfo.Identification(cs, bits(m, 37, 3))
            }
            in 9..18, in 20..22 -> {
                val alt = if (tc <= 18) baroAltitude(bits(m, 40, 12)) else null
                AdsbInfo.Position(alt, bits(m, 53, 1) == 1, bits(m, 54, 17), bits(m, 71, 17))
            }
            19 -> velocity(m)
            29 -> targetState(m)
            else -> AdsbInfo.Other(tc)
        }
    }

    /** DO-260B target state and status, subtype 1 (the field positions of readsb's decodeESTargetState, as OnAir reads them). */
    private fun targetState(m: ByteArray): AdsbInfo {
        if (bits(m, 37, 2) != 1) return AdsbInfo.Other(29)
        val sa = bits(m, 41, 11)
        val bp = bits(m, 52, 9)
        val heading = if (bits(m, 61, 1) == 1) (bits(m, 62, 9) * 180.0 / 256.0) % 360 else null
        val modes = if (bits(m, 78, 1) == 1) buildSet<String> {
            if (bits(m, 79, 1) == 1) add("AP")
            if (bits(m, 85, 1) == 1) add("LNAV")
            if (bits(m, 80, 1) == 1) add("VNAV")
            if (bits(m, 81, 1) == 1) add("ALT HOLD")
            if (bits(m, 83, 1) == 1) add("APP")
        } else null
        return AdsbInfo.TargetState(if (sa != 0) (sa - 1) * 32 else null, bits(m, 40, 1) == 1, if (bp != 0) 800 + (bp - 1) * 0.8 else null, heading, modes)
    }

    /** 12-bit altitude with the Q bit (25 ft steps); Gillham-coded altitudes (Q = 0) are not decoded. */
    fun baroAltitude(a: Int): Int? {
        if (a == 0) return null
        if ((a shr 4) and 1 == 0) return null
        val n = ((a shr 5) shl 4) or (a and 0x0F)
        return n * 25 - 1000
    }

    private fun velocity(m: ByteArray): AdsbInfo {
        val st = bits(m, 37, 3)
        val vrRaw = bits(m, 69, 9)
        val vr = if (vrRaw == 0) null else (vrRaw - 1) * 64 * (if (bits(m, 68, 1) == 1) -1 else 1)
        return when (st) {
            1, 2 -> {
                val f = if (st == 2) 4 else 1
                val ew = bits(m, 46, 10)
                val ns = bits(m, 57, 10)
                if (ew == 0 || ns == 0) return AdsbInfo.Velocity(null, null, vr, false)
                val vew = (ew - 1) * f * (if (bits(m, 45, 1) == 1) -1 else 1)
                val vns = (ns - 1) * f * (if (bits(m, 56, 1) == 1) -1 else 1)
                val hdg = (Math.toDegrees(atan2(vew.toDouble(), vns.toDouble())) + 360) % 360
                AdsbInfo.Velocity(hypot(vew.toDouble(), vns.toDouble()), hdg, vr, false)
            }
            3, 4 -> {
                val hdg = if (bits(m, 45, 1) == 1) bits(m, 46, 10) * 360.0 / 1024 else null
                val asRaw = bits(m, 57, 10)
                val speed = if (asRaw == 0) null else ((asRaw - 1) * (if (st == 4) 4 else 1)).toDouble()
                AdsbInfo.Velocity(speed, hdg, vr, true)
            }
            else -> AdsbInfo.Other(19)
        }
    }
}

/** Compact Position Reporting: global airborne decoding from an even and an odd frame. */
object Cpr {
    /** Number of longitude zones at a latitude. */
    fun nl(lat: Double): Int {
        val a = abs(lat)
        if (a < 1e-9) return 59
        if (abs(a - 87) < 1e-9) return 2
        if (a > 87) return 1
        val nz = 15.0
        val x = 1 - (1 - cos(PI / (2 * nz))) / (cos(PI * a / 180) * cos(PI * a / 180))
        return floor(2 * PI / acos(x)).toInt()
    }

    private fun mod(a: Double, b: Double) = a - b * floor(a / b)

    /** Position from both frames; [oddNewer] picks which one the result refers to. Null if they straddle a zone edge. */
    fun global(latEven: Int, lonEven: Int, latOdd: Int, lonOdd: Int, oddNewer: Boolean): Pair<Double, Double>? {
        val le = latEven / 131072.0
        val ne = lonEven / 131072.0
        val lo = latOdd / 131072.0
        val no = lonOdd / 131072.0
        val j = floor(59 * le - 60 * lo + 0.5)
        var latE = 360.0 / 60 * (mod(j, 60.0) + le)
        var latO = 360.0 / 59 * (mod(j, 59.0) + lo)
        if (latE >= 270) latE -= 360
        if (latO >= 270) latO -= 360
        if (nl(latE) != nl(latO)) return null
        val lat = if (oddNewer) latO else latE
        val nlLat = nl(lat)
        val ni = maxOf(if (oddNewer) nlLat - 1 else nlLat, 1)
        val m = floor(ne * (nlLat - 1) - no * nlLat + 0.5)
        var lon = 360.0 / ni * (mod(m, ni.toDouble()) + if (oddNewer) no else ne)
        if (lon >= 180) lon -= 360
        return lat to lon
    }
}

/**
 * Reads the long messages of Mode S among the pulses of [pulses] (or of the I/Q given to [feed], at a rate of its own):
 * the squitters of ADS-B (DF17 and 18) and the Comm-B replies to the radars (DF20 and 21).
 *
 * - A message is found by its 112 bits. Each has a pulse in one of its halves and none in the other: the sum of these
 *   differences stands out of the noise at a level where the four pulses of the preamble do not yet, and the preamble
 *   only tells which microsecond it starts on.
 * - Most transmitters hold their phase from a pulse to the next. Pulses there or not as the bits go are then half a
 *   carrier, whose line in the spectrum of the message gives the phase: worth 2 dB. Without that line the bits are read
 *   from the amplitudes.
 * - A message that fails its CRC is mended from its least clear bits ([ModeSMend]), when chance would hardly do as well:
 *   at once for an aircraft heard in the last minute, when a second message names the same address within 10 s otherwise.
 *
 * Half the messages of an aircraft heard before are read at 5.8 dB of pulse energy over N0 at 4 MS/s, 6.6 at 2.4 and 8.3 at 2,
 * where the magnitudes of the samples at 2 MS/s asked for 12.5 to 13.5.
 *
 * [onMessage] gets each message, its level (the pulses, in dB under full scale) and whether it was mended.
 */
class AdsbDemodulator(private val pulses: PulseGrid, private val onMessage: (msg: ByteArray, levelDb: Double, mended: Boolean) -> Unit) {
    constructor(rate: Double = 2_000_000.0, onMessage: (ByteArray, Double) -> Unit) : this(PulseGrid(rate), { msg, level, _ -> onMessage(msg, level) })

    private val power = pulses.power
    /** For each step, the contrast of the bits that end there and every microsecond before it. */
    private val sums = DoubleArray(power.size)
    /** What speaks for a message on each step, and the highest of it in each [TILE] steps: most searches stop at these. */
    private val scores = FloatArray(power.size)
    private val tops = FloatArray(power.size / TILE + 2)
    private var noise = 0f
    /** The next start to look at, on the clock of [pulses], and the end of those of this time. */
    private var next = 0L
    private var last = 0
    /** Where the last message read began, and its score. */
    private var readAt = 0L
    private var readScore = 0f
    /** The last message handed over, and where it began. */
    private var given = ByteArray(0)
    private var givenAt = 0L
    /** Starts already read, out of turn. */
    private val early = LongArray(32) { -1 }
    private var earlyN = 0

    /** Half a bit in samples, and the filter that reads one wherever it falls. */
    private val half = pulses.rate * PulseGrid.HALF_US
    private val filter = PulseFilter(pulses.rate, PulseGrid.HALF_US)
    private val zr = FloatArray(SLOTS)
    private val zi = FloatArray(SLOTS)
    private val fft = Fft(SLOTS)
    private val fr = FloatArray(SLOTS)
    private val fi = FloatArray(SLOTS)
    /** The energy of a pulse of the message, and for each half bit how much likelier a pulse is there than none. */
    private var energy = 0f
    /** Whether the message has a carrier, and so a phase. */
    private var steady = false
    /** Whether that phase may turn on the way, and the energy of a pulse as the amplitudes give it. */
    private var drifting = false
    private var loud = 0f
    private val pulse = FloatArray(SLOTS)
    /** The same for a one against a zero in each bit, and how many bits look like neither. */
    private val soft = FloatArray(BITS)
    private var spoilt = 0
    /**
     * Under 4 MS/s a sample is nearly as long as a pulse, which then also shows in the half bits beside its own: by how much
     * in the next one, for each half bit. Half of it when the pulses fall midway between the samples of 2 MS/s.
     */
    private val leaky = pulses.rate < 3.9e6
    private val leak = FloatArray(SLOTS)

    private val mender = ModeSMend()
    private val heard = ModeSHeard()

    var decoded = 0
        private set
    var mended = 0
        private set

    /** Takes [len] bytes, for a demodulator that has its [PulseGrid] to itself. */
    fun feed(buf: ByteArray, len: Int) = pulses.feed(buf, len) { scan() }

    /** Reads the messages in what [pulses] took since the last time, those that began at least 232 µs before its end. */
    fun scan() {
        noise = pulses.noise
        if (noise == 0f) return
        val starts = pulses.size - HALF - END
        last = starts - REACH
        val from = maxOf(REACH, (next - pulses.first).toInt())
        if (from >= last) return
        next = pulses.first + last
        val p = power
        val s = sums
        for (k in 0 until US) s[k] = abs(p[k] - p[k + HALF]).toDouble()
        for (k in US until starts + END) s[k] = s[k - US] + abs(p[k] - p[k + HALF])
        var i = 0
        while (i < starts) {
            val tile = i / TILE
            val end = minOf(i + TILE, starts)
            var top = 0f
            while (i < end) {
                val c = contrast(i)
                val v = if (c < FLOOR * noise) 0f else score(i, c)
                scores[i++] = v
                if (v > top) top = v
            }
            tops[tile] = top
        }
        for (k in from until last) if (scores[k] > START * noise) look(k)
    }

    /** The differences between the halves of the 112 bits of a message that starts on step [i], all together. */
    private fun contrast(i: Int) = (sums[i + END] - sums[i + BEGIN]).toFloat()

    /** What speaks for a message that starts on step [i], given the contrast [c] of its bits: 0 without a preamble. */
    private fun score(i: Int, c: Float): Float {
        val p = power
        // Pulses at 0, 1, 3.5 and 4.5 µs, nothing in the twelve other halves of the 8 µs.
        val on = p[i] + p[i + 4] + p[i + 14] + p[i + 18]
        val off = p[i + 2] + p[i + 6] + p[i + 8] + p[i + 10] + p[i + 12] + p[i + 16] +
            p[i + 20] + p[i + 22] + p[i + 24] + p[i + 26] + p[i + 28] + p[i + 30]
        // Asked for as far as the level of the bits lets one tell it from the noise.
        if (on - off < 1.6f * (c / BITS - noise) - 17 * noise) return 0f
        return c + on - off - format(i)
    }

    /** What the first five bits say against a downlink format of 17, 18, 20 or 21: 0 when they read as one of these. */
    private fun format(i: Int): Float {
        val p = power
        val b0 = p[i + 32] - p[i + 34]
        val b1 = p[i + 36] - p[i + 38]
        val b2 = p[i + 40] - p[i + 42]
        val b3 = p[i + 44] - p[i + 46]
        val b4 = p[i + 48] - p[i + 50]
        val best = b0 - b1 + maxOf(b4 - b2 - b3, b3 - b2 - b4, b2 - b3 + abs(b4))
        return abs(b0) + abs(b1) + abs(b2) + abs(b3) + abs(b4) - best
    }

    /** Whether the first bits of step [i], of score [v], leave a chance to one of the formats read here. */
    private fun known(i: Int, v: Float) = format(i) <= 1.2f * v / BITS + 8 * noise

    private fun look(i: Int) {
        val v = scores[i]
        for (k in 1..HALF) if (scores[i - k] >= v || scores[i + k] > v) return
        // Half a microsecond beside a message, half its bits still show: the better start is there.
        val c = contrast(i)
        if (contrast(i - HALF) > c || contrast(i + HALF) > c) return
        if (covered(i, v) || !even(i) || shadow(i, v) || !known(i, v)) return
        val at = pulses.first + i
        if (at in early) return
        // A clearly stronger message that starts under this one is read first: most of what comes before it is its shadow.
        val j = stronger(i, v)
        if (j > 0) {
            early[earlyN++ and 31] = pulses.first + j
            take(j)
            if (covered(i, v)) return
        }
        take(i)
    }

    private fun take(i: Int) {
        if (read(i)) { readAt = pulses.first + i; readScore = scores[i] }
    }

    /** Whether more than 20 bits of a message on step [i] are under one already read, unless this one is clearly stronger. */
    private fun covered(i: Int, v: Float): Boolean {
        val after = pulses.first + i - readAt
        return v < STRONGER * readScore && after < LENGTH && after > 20 * US - LENGTH
    }

    /**
     * Whether each quarter of the message has its share of the contrast. One has not under a short reply, a Mode A/C one, or
     * what sticks out of a stronger message.
     */
    private fun even(i: Int): Boolean {
        val least = 12 * noise + 0.3f * 28 * (contrast(i) / BITS - noise)
        for (q in 0 until 4) {
            val from = i + BEGIN + 28 * US * q
            if (sums[from + 28 * US] - sums[from] < least) return false
        }
        return true
    }

    /**
     * Whether step [i] only shows a part of another message: whole microseconds away from its start, all the bits under it
     * stand out, and the score climbs up to it. What that one does not cover here is then noise.
     */
    private fun shadow(i: Int, v: Float): Boolean {
        var best = v
        var by = 0
        for (from in 1 until BITS step 8) {
            val to = minOf(from + 7, BITS - 1)
            if (over(i - US * to - 1, i - US * from + 1, best)) for (n in from..to) { val x = near(i - US * n); if (x > best) { best = x; by = -n } }
            if (over(i + US * from - 1, i + US * to + 1, best)) for (n in from..to) { val x = near(i + US * n); if (x > best) { best = x; by = n } }
        }
        if (by == 0) return false
        // Of a later one, the preamble too is under this one's bits.
        val bits = if (by < 0) -by else by - 8
        if (bits < 4) return true
        val out = if (by < 0) sums[i + END] - sums[i + END - US * bits] else sums[i + BEGIN + US * bits] - sums[i + BEGIN]
        return out < noise * (bits + 5 * sqrt(bits.toFloat()) + 4)
    }

    private fun near(i: Int) = maxOf(scores[i - 1], scores[i], scores[i + 1])
    private fun over(from: Int, to: Int, v: Float): Boolean { for (t in from / TILE..to / TILE) if (tops[t] > v) return true; return false }

    /** The start of a message clearly stronger than the one on step [i], of score [v], and that begins under it: 0 when there is none. */
    private fun stronger(i: Int, v: Float): Int {
        var best = STRONGER * v
        var at = 0
        var k = i + HALF + 1
        val end = minOf(i + BITS * US, last)
        while (k < end) {
            val to = minOf((k / TILE + 1) * TILE, end)
            if (tops[k / TILE] > best) while (k < to) { if (scores[k] > best) { best = scores[k]; at = k }; k++ }
            k = to
        }
        // Not when it still climbs at the end of what was looked at.
        if (at == 0 || scores[at + 1] > best || scores[at + HALF] > best || pulses.first + at in early) return 0
        return if (even(at) && known(at, best)) at else 0
    }

    /** Reads the message that starts about step [i], and hands it over; returns whether it did. */
    private fun read(i: Int): Boolean {
        val at = place(i) + (PREAMBLE - BEFORE) * half
        filter.read(pulses.re, pulses.im, at, half, SLOTS, zr, zi)
        if (leaky) filter.leak(at, half, SLOTS, leak)
        if (!weigh()) return false
        val now = pulses.first + i
        if (judge(now, slice())) return true
        // A phase that turns during the message still makes a line, but reads some of the pulses wrong: their amplitudes do
        // not. Under another signal the line is as weak: nothing is taken from a second reading with a sign of one.
        if (!drifting) return false
        loudness(loud)
        val df = slice()
        return spoilt == 0 && judge(now, df, whole = true)
    }

    /** Fills [soft] with the bits of the message in [pulse], and returns its downlink format. */
    private fun slice(): Int {
        // The microsecond, by the likelihood of a preamble, one of the four formats and 107 bits.
        var best = Float.NEGATIVE_INFINITY
        var start = 0
        var df = 0
        val g = pulse
        for (o in BEFORE - 2 * SHIFT..BEFORE + 2 * SHIFT step 2) {
            val df17 = g[o + 5] + g[o + 7] + g[o + 8]
            val df18 = g[o + 5] + g[o + 6] + g[o + 9]
            val df20 = g[o + 4] + g[o + 7] + g[o + 9]
            val df21 = g[o + 4] + g[o + 7] + g[o + 8]
            val format = maxOf(maxOf(df17, df18), maxOf(df20, df21))
            var v = g[o - 16] + g[o - 14] + g[o - 9] + g[o - 7] + g[o] + g[o + 3] + format
            for (h in o + 10 until o + DATA step 2) v += maxOf(g[h], g[h + 1])
            if (v > best) { best = v; start = o; df = when (format) { df17 -> 17; df18 -> 18; df20 -> 20; else -> 21 } }
        }
        decide(start)
        return df
    }

    /** Where the first pulse of the message on step [i] is centred, in samples: where its contrast peaks, on the grid, then through the filter. */
    private fun place(i: Int): Double {
        val at = pulses.sampleAt(i + peak(contrast(i - 1), contrast(i), contrast(i + 1), 0.5))
        val by = 0.06e-6 * pulses.rate
        return at + by * peak(sharpness(at - by), sharpness(at), sharpness(at + by), 1.0)
    }

    /** The contrast of every other bit, enough to place the message, through the filter and with its first pulse centred on sample [at]. */
    private fun sharpness(at: Double): Float {
        val n = BITS / 2
        filter.read(pulses.re, pulses.im, at + PREAMBLE * half, 4 * half, n, zr, zi)
        filter.read(pulses.re, pulses.im, at + (PREAMBLE + 1) * half, 4 * half, n, fr, fi)
        var s = 0f
        for (k in 0 until n) s += abs(zr[k] * zr[k] + zi[k] * zi[k] - fr[k] * fr[k] - fi[k] * fi[k])
        return s
    }

    /** The top of the parabola through three points one apart, from the middle one and within [reach]. */
    private fun peak(a: Float, b: Float, c: Float, reach: Double): Double {
        val d = a - 2 * b + c
        return if (d < 0) (0.5 * (a - c) / d).coerceIn(-reach, reach) else if (a > c) -reach else reach
    }

    /** Fills [energy] and [pulse] from what the filter read, with its phase when the message has a carrier; false when there is nothing. */
    private fun weigh(): Boolean {
        var sum = 0f
        for (h in 0 until DATA) { val a = zr[BEFORE + h]; val b = zi[BEFORE + h]; fr[h] = a; fi[h] = b; sum += a * a + b * b }
        java.util.Arrays.fill(fr, DATA, SLOTS, 0f)
        java.util.Arrays.fill(fi, DATA, SLOTS, 0f)
        fft.forward(fr, fi)
        var top = 0
        for (k in 1 until SLOTS) if (bin(k) > bin(top)) top = k
        // The line to half a bin: the two places beside the highest bin are summed directly.
        var at = 2 * top
        var line = bin(top)
        var before = 0f
        var after = 0f
        if (line > 7 * DATA * noise) {
            val a = between(at - 1)
            val b = between(at + 1)
            if (b > line && b >= a) { at++; before = line; line = b; after = bin(top + 1) } else if (a > line) { at--; after = line; line = a; before = bin(top - 1) } else { before = a; after = b }
        }
        val mean = sum / BITS - 2 * noise
        // Over the noise, and what the carrier of a transmitter that holds its phase would be at this level: not a chance line.
        steady = line > 14 * DATA * noise && line > 0.3f * BITS * BITS * mean
        loud = mean
        // A steady phase makes nearly the whole line; only from this level on do the amplitudes read a message as well.
        drifting = steady && mean > 6 * noise && line < 0.8f * BITS * BITS * mean
        if (steady) {
            turn(-PI / SLOTS * (at + peak(sqrt(before), sqrt(line), sqrt(after), 0.5)))
            return true
        }
        if (mean < 1.5f * noise) return false
        loudness(mean)
        return true
    }

    /** Fills [energy] and [pulse] for pulses of energy [mean] from their amplitudes alone. */
    private fun loudness(mean: Float) {
        steady = false
        energy = mean
        val scale = 2 * sqrt(energy) / noise
        for (h in 0 until SLOTS) pulse[h] = LoraPhy.lnI0((sqrt(zr[h] * zr[h] + zi[h] * zi[h]) * scale).toDouble()).toFloat() - energy / noise
    }

    private fun bin(k: Int): Float { val j = k and (SLOTS - 1); return fr[j] * fr[j] + fi[j] * fi[j] }

    /** The power of the data at [k] halves of a bin. */
    private fun between(k: Int): Float {
        val cosine = cos(PI * k / SLOTS).toFloat()
        val sine = -sin(PI * k / SLOTS).toFloat()
        var c = 1f
        var s = 0f
        var a = 0f
        var b = 0f
        for (h in BEFORE until BEFORE + DATA) {
            a += zr[h] * c - zi[h] * s
            b += zr[h] * s + zi[h] * c
            val t = c * cosine - s * sine
            s = c * sine + s * cosine
            c = t
        }
        return a * a + b * b
    }

    /** Takes the carrier's turn out, [angle] a half bit: what is left of it is the amplitude and the phase of the pulses. */
    private fun turn(angle: Double) {
        val cosine = cos(angle)
        val sine = sin(angle)
        var c = cos(-BEFORE * angle)
        var s = sin(-BEFORE * angle)
        var a = 0.0
        var b = 0.0
        for (h in 0 until SLOTS) {
            val x = zr[h] * c - zi[h] * s
            val y = zr[h] * s + zi[h] * c
            zr[h] = x.toFloat()
            zi[h] = y.toFloat()
            if (h >= BEFORE && h < BEFORE + DATA) { a += x; b += y }
            val t = c * cosine - s * sine
            s = c * sine + s * cosine
            c = t
        }
        // Each of the 112 pulses, and what it leaves in the half bits beside it.
        var shown = BITS.toFloat()
        if (leaky) for (h in BEFORE until BEFORE + DATA) shown += leak[h]
        a /= shown
        b /= shown
        energy = (a * a + b * b).toFloat()
        val kr = (2 * a / noise).toFloat()
        val ki = (2 * b / noise).toFloat()
        for (h in 0 until SLOTS) pulse[h] = zr[h] * kr + zi[h] * ki - energy / noise
    }

    /**
     * The bits of the message whose first one is at half bit [o], into [soft]. Each is measured against what a one and a zero
     * of this level look like: a bit far from both is under another signal ([spoilt] counts them) and then says next to
     * nothing, where it would else speak the loudest.
     */
    private fun decide(o: Int) {
        if (leaky && steady) return follow(o)
        val far = -(12 + (if (leaky) 0.4f else 0.1f) * energy / noise)
        // Nor may one bit weigh much more than a right one does.
        val most = 3.2f * energy / noise
        spoilt = 0
        for (k in 0 until BITS) {
            val h = o + 2 * k
            val both = (zr[h] * zr[h] + zi[h] * zi[h] + zr[h + 1] * zr[h + 1] + zi[h + 1] * zi[h + 1]) / noise
            val one = pulse[h] - both
            val zero = pulse[h + 1] - both
            if (one < far && zero < far) spoilt++
            soft[k] = (maxOf(one, far) - maxOf(zero, far) + 0.02f * (one - zero)).coerceIn(-most, most)
        }
    }

    /**
     * The same where the pulses run into each other. The halves of a bit are then told apart by the bits beside it: in a run of
     * ones midway between the samples, each half reads the same. Only a one after a zero has its pulse right behind another,
     * so the likeliest sequence takes one number from bit to bit, forward and then backward. At 2 MS/s half the messages come
     * out 1.5 dB lower than bit by bit, and nearly all of the strong ones, where one in seven was lost at 18 dB.
     */
    private fun follow(o: Int) {
        val level = energy / noise
        // A one against a zero, by this bit and those before it. Before the first there is no pulse: as after a one.
        var lead = 1e6f
        for (k in 0 until BITS) {
            val h = o + 2 * k
            lead = pulse[h] - pulse[h + 1] + maxOf(lead, -2 * leak[h - 1] * level) - maxOf(lead, 0f)
            soft[k] = lead
        }
        // And by those after it.
        lead = 0f
        for (k in BITS - 1 downTo 0) {
            val h = o + 2 * k
            val own = pulse[h] - pulse[h + 1] + lead
            soft[k] += lead
            lead = maxOf(own, 0f) - maxOf(own - 2 * leak[h - 1] * level, 0f)
        }
        val most = 3.2f * level
        spoilt = 0
        var behind = false // a pulse in the half bit before
        for (k in 0 until BITS) {
            val h = o + 2 * k
            val one = soft[k] > 0
            val ahead = k + 1 < BITS && soft[k + 1] > 0
            val x = (if (one) 1f else leak[h]) + (if (behind) leak[h - 1] else 0f)
            val y = (if (one) leak[h] else 1f) + (if (ahead) leak[h + 1] else 0f)
            val both = (zr[h] * zr[h] + zi[h] * zi[h] + zr[h + 1] * zr[h + 1] + zi[h + 1] * zi[h + 1]) / noise
            val off = both - x * (pulse[h] + level) - y * (pulse[h + 1] + level) + (x * x + y * y) * level
            soft[k] = if (off > 12 + 0.1f * level) { spoilt++; 0.02f * soft[k] } else soft[k].coerceIn(-most, most)
            behind = !one
        }
    }

    /**
     * Hands over the message in [soft], read at [now] with downlink format [df], when it is right or can be mended; with
     * [whole], not when another signal seems to be on a part of it.
     */
    private fun judge(now: Long, df: Int, whole: Boolean = false): Boolean {
        if (df >= 20) return commB(now, df)
        val read = ByteArray(14)
        for (k in 0 until BITS) if (soft[k] > 0) read[k / 8] = (read[k / 8].toInt() or (0x80 ushr (k % 8))).toByte()
        if (ModeS.df(read) in 17..18 && ModeS.parityOk(read)) {
            heard.add(ModeS.icao(read), now, read[0])
            return give(read, now, false)
        }
        val msg = mender.mend(soft, df)
        val chance = mender.chance()
        val margin = mender.second - mender.cost
        // Noise does not make a message of this level that wrong: another signal is on a part of it. Its address may then
        // be right and the rest not, so that an aircraft heard proves nothing: only the few ways of changing it do. One
        // changed bit, however clear, is one of 112 ways, two of 6216 if they are as clear as the rest.
        val few = when (mender.flips) { 0, 1 -> 6.8f; 2 -> minOf(chance, 12.6f); else -> chance }
        if ((mender.cost > usual() || spoilt > 0) && (whole || few > GARBLED)) return false
        val icao = ModeS.icao(msg)
        if (heard.has(icao, now)) {
            // With the format and the capability of its messages that needed no mending.
            val first = heard.first(icao)
            return (first == 0.toByte() || first == msg[0]) && chance <= KNOWN && margin >= 6 && give(msg, now, true)
        }
        if ((chance > NEW && mender.flips > 1) || margin < 4 || mender.format > 5 || !heard.again(icao, now)) return false
        heard.add(icao, now)
        return give(msg, now, true)
    }

    /** A Comm-B reply has no CRC of its own, only its aircraft's address mixed with the parity: it is taken for an aircraft heard. */
    private fun commB(now: Long, df: Int): Boolean {
        val msg = mender.name(soft, df, heard, now) ?: return false
        // Another aircraft heard must be clearly less likely: one wrong bit there gives the reply to its neighbour. And nothing
        // is changed under another signal, where the wrong bits need not be the least clear.
        if (mender.second - mender.cost < 7) return false
        if (mender.cost > 0 && (spoilt > 0 || mender.chance() + ln(heard.count(now).toFloat()) / ln(2f) > COMM_B)) return false
        return give(msg, now, mender.flips > 0)
    }

    private fun give(msg: ByteArray, now: Long, changed: Boolean): Boolean {
        // The same message from a start beside the first one: one reading does not confirm the other.
        if (abs(now - givenAt) < LENGTH && msg.contentEquals(given)) return true
        given = msg
        givenAt = now
        decoded++
        if (changed) mended++
        SdrHealth.good()
        onMessage(msg, 10 * log10(energy / half / (128 * 128)), changed)
        return true
    }

    /** The most that noise alone makes a right message of this level cost. */
    private fun usual(): Float = Usual[minOf(Usual.size - 1, (4 * energy / noise * if (steady) 0.77f else 0.51f).toInt())]

    companion object {
        private const val BITS = 112
        private const val US = PulseGrid.US
        private const val HALF = PulseGrid.HALF
        /** [sums] at the start of a message plus these: the contrast of its bits only. */
        private const val BEGIN = 7 * US
        private const val END = BEGIN + BITS * US
        /** How far a better start is looked for on each side, and how long a message covers the next ones. */
        private const val REACH = (BITS + 1) * US
        private const val LENGTH = 118 * US
        private const val TILE = 32
        /**
         * The contrast from which a start is scored, and the score from which it is looked at, in units of the noise. Noise
         * alone makes a contrast of 112, give or take 11.
         */
        private const val FLOOR = 150f
        private const val START = 165f
        /** How much higher the score of a message must be to be read first, or through the one before it: 1 dB. */
        private const val STRONGER = 1.3f

        /** In half bits: the preamble and the data, what is read before the data (and after, to fill the FFT). */
        private const val PREAMBLE = 16
        private const val DATA = 2 * BITS
        private const val BEFORE = 24
        private const val SLOTS = 256
        /** Microseconds tried on each side of the start found. */
        private const val SHIFT = 4

        /**
         * How easily chance may mend a message as well, as a power of two over 2^24: for an aircraft heard, for an address
         * that a second message must name too, and for a message that another signal covers in part. For an aircraft heard,
         * with the next message 6 less likely: of 22000 mended, most at 4 to 6 dB, one was wrong, and ten with a margin of 5.
         */
        private const val KNOWN = 24f
        private const val NEW = 18f
        private const val GARBLED = 9f
        /** The same for a changed Comm-B reply, with as many chances as there are aircraft heard. */
        private const val COMM_B = 6f

        /**
         * By quarters of pulse energy over noise: the cost of the bits that noise alone turns in a right message, its mean,
         * four standard deviations, and 4. A bit read x deviations from the limit costs 2x for each deviation past it.
         */
        private val Usual = FloatArray(400) { i ->
            val x = sqrt((i + 0.5) / 4)
            var mean = 0.0
            var square = 0.0
            for (k in 0 until 400) {
                val past = (k + 0.5) * 0.02
                val share = exp(-(x + past) * (x + past) / 2) / sqrt(2 * PI) * 0.02
                mean += past * share
                square += past * past * share
            }
            (2 * x * (BITS * mean + 4 * sqrt(BITS * square)) + 4).toFloat()
        }
    }
}

/** One aircraft as built from its messages. */
class Aircraft(val icao: Int) {
    var callsign: String? = null
    var altitudeFt: Int? = null
    var speedKt: Double? = null
    var headingDeg: Double? = null
    var verticalFtMin: Int? = null
    var lat: Double? = null
    var lon: Double? = null
    var lastSeenMs = 0L
    var lastPositionMs = 0L
    var messages = 0
    var levelDb = -99.0
    internal var even: Triple<Int, Int, Long>? = null
    internal var odd: Triple<Int, Int, Long>? = null
    /** When the altitude was last heard, and what only one mended message said so far against what was heard. */
    internal var altitudeMs = 0L
    internal var doubtfulFt: Int? = null
    internal var doubtfulCallsign: String? = null

    // What the crew set (TC 29, or the Comm-B register 4,0), and when it was last heard.
    var selectedAltFt: Int? = null
    var qnhHpa: Double? = null
    var selectedHeadingDeg: Double? = null
    var autopilot: Set<String>? = null
    var crewMs = 0L
    // Comm-B, answering the radars: 5,0 track and turn, 6,0 heading and speed, 4,4 weather.
    var rollDeg: Double? = null
    var tasKt: Int? = null
    var turnMs = 0L
    var iasKt: Int? = null
    var mach: Double? = null
    var magHeadingDeg: Double? = null
    var speedsMs = 0L
    var windKt: Int? = null
    var windFromDeg: Double? = null
    var satC: Double? = null
    var weatherMs = 0L

    val hex: String get() = "%06X".format(icao)

    /** A Comm-B reply's register, heard at [nowMs]. */
    fun apply(c: CommB, nowMs: Long) {
        when (c.bds) {
            0x20 -> if (callsign == null && !c.callsign.isNullOrEmpty()) callsign = c.callsign
            0x40 -> {
                (c.selAltMcpFt ?: c.selAltFmsFt)?.let { selectedAltFt = it }
                c.baroHpa?.let { qnhHpa = it }
                crewMs = nowMs
            }
            0x50 -> { c.rollDeg?.let { rollDeg = it }; c.tasKt?.let { tasKt = it }; turnMs = nowMs }
            0x60 -> { c.iasKt?.let { iasKt = it }; c.mach?.let { mach = it }; c.headingDeg?.let { magHeadingDeg = it }; speedsMs = nowMs }
            0x44 -> { windKt = c.windKt; windFromDeg = c.windFromDeg; satC = c.satC; weatherMs = nowMs }
        }
    }
}

/**
 * Builds the aircraft table from decoded messages; a position needs an even and an odd frame less than 10 s apart.
 *
 * A mended message is wrong once in thousands. One that gives an aircraft another callsign, or puts it more than
 * [LEAP_FT] from where it was less than 10 s ago, waits for a second message that says the same.
 */
class AdsbTracker {
    val aircraft = HashMap<Int, Aircraft>()

    fun update(msg: ByteArray, levelDb: Double, nowMs: Long, mended: Boolean = false): Aircraft {
        val df = ModeS.df(msg)
        val icao = if (df >= 20) ModeS.apAddress(msg) else ModeS.icao(msg)
        val a = aircraft.getOrPut(icao) { Aircraft(icao) }
        a.lastSeenMs = nowMs
        a.messages++
        a.levelDb = levelDb
        if (df >= 20) {
            // The MB field, and for DF20 the altitude of the reply (the weather registers are only taken with it).
            val alt = if (df == 20) CommBDecode.altitude13(((msg[2].toInt() and 0x1F) shl 8) or (msg[3].toInt() and 0xFF)) else null
            CommBDecode.infer(IntArray(7) { msg[4 + it].toInt() and 0xFF }, alt)?.let { a.apply(it, nowMs) }
            return a
        }
        when (val info = AdsbDecode.decode(msg)) {
            is AdsbInfo.Identification -> if (info.callsign.isNotEmpty()) {
                val doubtful = mended && a.callsign != null && info.callsign != a.callsign && info.callsign != a.doubtfulCallsign
                a.doubtfulCallsign = if (doubtful) info.callsign else null
                if (!doubtful) a.callsign = info.callsign
            }
            is AdsbInfo.Velocity -> {
                info.speedKt?.let { a.speedKt = it }
                info.headingDeg?.let { a.headingDeg = it }
                info.verticalFtMin?.let { a.verticalFtMin = it }
            }
            is AdsbInfo.Position -> {
                info.altitudeFt?.let {
                    fun far(from: Int?, by: Int) = from == null || abs(it - from) > by
                    val doubtful = mended && a.altitudeFt != null && nowMs - a.altitudeMs < 10_000 && far(a.altitudeFt, LEAP_FT) && far(a.doubtfulFt, SAME_FT)
                    a.doubtfulFt = if (doubtful) it else null
                    if (doubtful) return a
                    a.altitudeFt = it
                    a.altitudeMs = nowMs
                }
                val frame = Triple(info.latCpr, info.lonCpr, nowMs)
                if (info.odd) a.odd = frame else a.even = frame
                val e = a.even
                val o = a.odd
                if (e != null && o != null && abs(e.third - o.third) <= 10_000) {
                    Cpr.global(e.first, e.second, o.first, o.second, oddNewer = info.odd)?.let { (lat, lon) ->
                        // Reject a jump no airliner can make between two fixes: likely a CPR zone mix-up.
                        val ok = a.lat == null || nowMs - a.lastPositionMs > 30_000 ||
                            haversineKm(a.lat!!, a.lon!!, lat, lon) < 20
                        if (ok) { a.lat = lat; a.lon = lon; a.lastPositionMs = nowMs }
                    }
                }
            }
            is AdsbInfo.TargetState -> {
                info.selAltFt?.let { a.selectedAltFt = it }
                info.qnhHpa?.let { a.qnhHpa = it }
                info.selHeadingDeg?.let { a.selectedHeadingDeg = it }
                info.modes?.let { a.autopilot = it }
                a.crewMs = nowMs
            }
            is AdsbInfo.Other -> Unit
        }
        return a
    }

    /** Drops aircraft not heard for [maxAgeMs]. */
    fun prune(nowMs: Long, maxAgeMs: Long = 60_000) {
        aircraft.values.removeAll { nowMs - it.lastSeenMs > maxAgeMs }
    }

    companion object {
        private const val LEAP_FT = 2_500
        private const val SAME_FT = 500

        fun haversineKm(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
            val r = 6371.0
            val dLat = Math.toRadians(lat2 - lat1)
            val dLon = Math.toRadians(lon2 - lon1)
            val h = kotlin.math.sin(dLat / 2).let { it * it } +
                cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) * kotlin.math.sin(dLon / 2).let { it * it }
            return 2 * r * kotlin.math.asin(sqrt(h))
        }
    }
}
