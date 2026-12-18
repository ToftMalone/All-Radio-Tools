// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Kristijonas Adomaitis and OnAir contributors
// The target state decoding is ported to Kotlin from OnAir SDR (https://on-air.dev) and changed for All Radio Tools, 2026.

package com.allnetworktools.data.sdr

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.log10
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

    /** The syndrome of each single-bit error of a 112-bit message, to the bit. */
    private val single: Map<Int, Int> = HashMap<Int, Int>().also { t ->
        val m = ByteArray(14)
        for (i in 0 until 112) {
            m[i / 8] = (0x80 ushr (i % 8)).toByte()
            t[syndrome(m)] = i
            m[i / 8] = 0
        }
    }

    /** The bit whose error alone gives [syndrome], or null. */
    fun singleBit(syndrome: Int): Int? = single[syndrome]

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
 * PPM demodulator for interleaved signed 8-bit I/Q at 2 MS/s (two samples per bit): finds the four-pulse
 * preamble on the magnitude, slices 112 bits by comparing each bit's two half-samples, and keeps messages whose
 * CRC is valid. When the CRC fails, one wrong bit anywhere is found from the CRC syndrome (as dump1090 does) and two
 * among the least certain bits are tried (at 2 MS/s a pulse edge can fall on a sample and leave a few bits uncertain).
 * A message mended this way is kept for an aircraft already heard without mending, or once a second mended message
 * agrees on a new address, so noise cannot invent one.
 */
class AdsbDemodulator(private val onMessage: (ByteArray, Double) -> Unit) {
    // Magnitude look-up for every (I, Q) byte pair, DC is removed beforehand.
    private val mags = FloatArray(MAX + 300)
    private var carry = 0
    private var dcI = 0f
    private var dcQ = 0f
    /** Samples read so far, the clock for [clean]. */
    private var clock = 0L
    /** Aircraft heard in a message that needed no mending, and when (in samples). */
    private val clean = HashMap<Int, Long>()
    /** Addresses read only in a mended message so far, and when (in samples). */
    private val pending = HashMap<Int, Long>()
    private val conf = FloatArray(112)
    private val order = IntArray(112)

    var decoded = 0
        private set
    var mended = 0
        private set

    fun feed(buf: ByteArray, len: Int) {
        val n = len / 2
        var i = 0
        while (i < n) {
            val chunk = minOf(MAX - carry, n - i)
            var si = 0f
            var sq = 0f
            for (k in 0 until chunk) {
                val re = buf[2 * (i + k)].toFloat()
                val im = buf[2 * (i + k) + 1].toFloat()
                si += re; sq += im
                val a = re - dcI
                val b = im - dcQ
                mags[carry + k] = sqrt(a * a + b * b)
            }
            // Slow DC tracking: the HackRF's offset sits exactly on 1090 MHz when tuned there.
            dcI += (si / chunk - dcI) * 0.5f
            dcQ += (sq / chunk - dcQ) * 0.5f
            scan(carry + chunk)
            clock += chunk
            i += chunk
        }
    }

    // The mean magnitude of the noise, followed from chunk to chunk (frames take a small share of the time).
    private var noise = 0f

    private fun scan(total: Int) {
        val m = mags
        val last = total - FRAME
        var sum = 0.0
        for (k in 0 until total) sum += m[k]
        val mean = (sum / total).toFloat()
        noise = if (noise == 0f) mean else noise + (mean - noise) * 0.3f
        val threshold = DETECT * noise
        var prev = Float.NEGATIVE_INFINITY
        var p = 0
        while (p < last) {
            // Preamble: pulses at 0, 1, 3.5 and 4.5 µs (samples 0, 2, 7, 9), quiet at 4, 5 and 11 to 14. A pulse that falls
            // between two samples spills into the next one (1, 3, 8, 10): their sum holds the pulse whatever its phase.
            val on = m[p] + m[p + 2] + m[p + 7] + m[p + 9]
            val spill = m[p + 1] + m[p + 3] + m[p + 8] + m[p + 10]
            val quiet = (m[p + 4] + m[p + 5] + m[p + 11] + m[p + 12] + m[p + 13] + m[p + 14]) / 6
            val score = (on + spill) / 8 - quiet
            val next = (m[p + 1] + m[p + 3] + m[p + 8] + m[p + 10] + m[p + 2] + m[p + 4] + m[p + 9] + m[p + 11]) / 8 -
                (m[p + 5] + m[p + 6] + m[p + 12] + m[p + 13] + m[p + 14] + m[p + 15]) / 6
            // The best alignment only: a frame is read once, from where its preamble stands out most.
            if (score > threshold && score >= prev && score > next) {
                // Where in the sample period the pulses fall (the share that spills into the next sample), and their height.
                val phase = (spill / (on + spill)).coerceIn(0f, 1f)
                val amp = ((on + spill) / 4 - quiet).coerceAtLeast(1e-3f)
                val msg = slice(p + 16, amp, phase, score > COMM_B_DETECT * noise)
                if (msg != null) {
                    decoded++
                    SdrHealth.good()
                    onMessage(msg, 20 * log10(((on + spill) / 4 / 128.0).coerceAtLeast(1e-6)))
                    prev = Float.NEGATIVE_INFINITY
                    p += FRAME
                    continue
                }
            }
            prev = score
            p++
        }
        // Keep the tail: a frame may straddle two USB transfers.
        val keep = minOf(FRAME, total)
        System.arraycopy(m, total - keep, m, 0, keep)
        carry = keep
    }

    private val back0 = BooleanArray(112)
    private val back1 = BooleanArray(112)
    private val bits = BooleanArray(112)

    /** The bits up to [last] along the best path that ends at [last] in state [end]. */
    private fun trace(last: Int, end: Boolean) {
        var state = end
        for (k in last downTo 0) {
            bits[k] = state
            state = if (state) back1[k] else back0[k]
        }
    }

    /**
     * The 112 bits from [start], as the most likely sequence of half-bit pulses (a Viterbi search over the previous bit).
     * At 2 MS/s each sample is half a bit; a pulse of height [amp] spills [phase] of itself into the next sample, so a
     * sample mixes two halves, and half way between samples (phase 1/2) the two halves of a bit read the same: only the
     * bit before tells them apart.
     */
    private fun slice(start: Int, amp: Float, phase: Float, strong: Boolean): ByteArray? {
        val own = amp * (1 - phase)
        val spill = amp * phase
        val nz = noise * noise
        // A sample's expected magnitude: the pulse level over the noise's own.
        fun level(x: Float) = sqrt(x * x + nz)
        val l0 = level(0f)
        val lOwn = level(own)
        val lSpill = level(spill)
        val lBoth = level(own + spill)
        // Path costs by the previous bit; before the first one, the preamble's last samples are quiet (as after a 1).
        var c0 = 1e30f
        var c1 = 0f
        for (k in 0 until 112) {
            val x = start + 2 * k
            val s0 = mags[x]
            val s1 = mags[x + 1]
            // After a 0 (its second half on) the first sample of this bit also holds that half's spill.
            fun sq(v: Float) = v * v
            val oneAfter0 = sq(s0 - lBoth) + sq(s1 - lSpill)
            val oneAfter1 = sq(s0 - lOwn) + sq(s1 - lSpill)
            val zeroAfter0 = sq(s0 - lSpill) + sq(s1 - lOwn)
            val zeroAfter1 = sq(s0 - l0) + sq(s1 - lOwn)
            val n1a = c0 + oneAfter0
            val n1b = c1 + oneAfter1
            val n0a = c0 + zeroAfter0
            val n0b = c1 + zeroAfter1
            back1[k] = n1b <= n1a
            back0[k] = n0b <= n0a
            val new1 = minOf(n1a, n1b)
            val new0 = minOf(n0a, n0b)
            // How much a bit's own samples prefer one value, for the mending of the weakest ones.
            val alt1 = if (c1 <= c0) oneAfter1 else oneAfter0
            val alt0 = if (c1 <= c0) zeroAfter1 else zeroAfter0
            conf[k] = abs(alt0 - alt1) / (alt0 + alt1 + 1e-3f)
            c1 = new1; c0 = new0
            if (k % 16 == 15) { val m = minOf(c0, c1); c0 -= m; c1 -= m }
            // Most preambles found in noise have no frame after them: once a few bits past the downlink format are read,
            // the format alone turns most of them away before the costlier rest.
            if (k == DF_LOOKAHEAD) {
                trace(k, c1 <= c0)
                var df = 0
                for (i in 0 until 5) df = (df shl 1) or (if (bits[i]) 1 else 0)
                if (df != 17 && df != 18 && (!strong || (df != 20 && df != 21))) return null
            }
        }
        trace(111, c1 <= c0)
        val msg = ByteArray(14)
        for (bit in 0 until 112) if (bits[bit]) msg[bit / 8] = (msg[bit / 8].toInt() or (0x80 ushr (bit % 8))).toByte()
        val df = (msg[0].toInt() and 0xFF) shr 3
        if (df != 17 && df != 18 && df != 20 && df != 21) return null
        // A Comm-B reply (DF20 / DF21) carries its address in the parity: it is kept when that address is an aircraft heard
        // cleanly within the last minute. It is never mended: nothing else would vouch for the flipped bits. With no CRC of
        // its own, it is only read behind a preamble over [COMM_B_DETECT]: the lower [DETECT] would find some 23 times more
        // preambles in noise, and as many random frames whose parity happens to name a known aircraft.
        if (ModeS.df(msg) >= 20) {
            if (!strong) return null
            val at = clean[ModeS.apAddress(msg)] ?: return null
            return if (clock - at <= KNOWN) msg else null
        }
        val syndrome = ModeS.syndrome(msg)
        if (syndrome == 0) {
            heardClean(ModeS.icao(msg))
            return msg
        }
        fun flip(i: Int) { msg[i / 8] = (msg[i / 8].toInt() xor (0x80 ushr (i % 8))).toByte() }
        // One wrong bit anywhere after the downlink format: its syndrome says which (the code tells every one-bit and
        // two-bit error apart, so this never picks a wrong bit for a frame with one or two errors).
        ModeS.singleBit(syndrome)?.takeIf { it >= 5 }?.let { i ->
            flip(i)
            if (trusted(msg)) return msg
            flip(i)
        }
        // Two wrong bits: the pairs among the least certain bits after the downlink format.
        var k = 0
        for (i in 5 until 112) order[k++] = i
        val weak = order.copyOf(k).sortedBy { conf[it] }.take(WEAK)
        for (x in weak.indices) {
            flip(weak[x])
            for (y in x + 1 until weak.size) {
                flip(weak[y])
                if (ModeS.parityOk(msg) && trusted(msg)) return msg
                flip(weak[y])
            }
            flip(weak[x])
        }
        return null
    }

    private fun heardClean(icao: Int) {
        clean[icao] = clock
        if (clean.size > 2000) clean.entries.removeAll { clock - it.value > KNOWN }
        pending.remove(icao)
    }

    /**
     * Whether a mended message can be kept: its aircraft was heard cleanly within the last minute, or an earlier mended
     * message gave the same address within [CONFIRM] (two wrong mendings agreeing on one address of 2^24 does not
     * happen), which then counts the aircraft as heard. A first mended message from a new address is held back.
     */
    private fun trusted(msg: ByteArray): Boolean {
        val icao = ModeS.icao(msg)
        val at = clean[icao]
        if (at != null && clock - at <= KNOWN) {
            mended++
            return true
        }
        val first = pending[icao]
        if (first != null && clock - first <= CONFIRM) {
            heardClean(icao)
            mended++
            return true
        }
        pending[icao] = clock
        if (pending.size > 2000) pending.entries.removeAll { clock - it.value > CONFIRM }
        return false
    }

    companion object {
        private const val MAX = 65536
        /** Preamble (16 samples) and 112 bits (224 samples). */
        private const val FRAME = 16 + 224 + 2
        private const val WEAK = 10
        /** Bits read before the downlink format is judged: five, and three more for the Viterbi to settle them. */
        private const val DF_LOOKAHEAD = 7
        /**
         * A preamble's pulses must stand this far over the quiet samples, in units of the noise's mean magnitude. The
         * CRC decides what is kept for DF17 / DF18 (Comm-B, with no CRC, has [COMM_B_DETECT]), so this only bounds the
         * work: from 0.9 down to 0.6 about 40 % more frames come out near the noise, for some 25 times more preambles
         * found in noise, most turned away by their downlink format.
         */
        private const val DETECT = 0.6f
        /** The preamble a Comm-B reply (DF20 / DF21) needs, which no CRC of its own checks: the earlier 0.9. */
        private const val COMM_B_DETECT = 0.9f
        /** A mended message is kept for an aircraft heard cleanly within the last minute. */
        private const val KNOWN = 60L * 2_000_000
        /** Two mended messages from a new address make it known when they come within this (10 s). */
        private const val CONFIRM = 10L * 2_000_000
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

/** Builds the aircraft table from decoded messages; a position needs an even and an odd frame less than 10 s apart. */
class AdsbTracker {
    val aircraft = HashMap<Int, Aircraft>()

    fun update(msg: ByteArray, levelDb: Double, nowMs: Long): Aircraft {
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
            is AdsbInfo.Identification -> if (info.callsign.isNotEmpty()) a.callsign = info.callsign
            is AdsbInfo.Velocity -> {
                info.speedKt?.let { a.speedKt = it }
                info.headingDeg?.let { a.headingDeg = it }
                info.verticalFtMin?.let { a.verticalFtMin = it }
            }
            is AdsbInfo.Position -> {
                info.altitudeFt?.let { a.altitudeFt = it }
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
