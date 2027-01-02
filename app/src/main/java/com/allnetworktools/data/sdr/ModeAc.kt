// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Kristijonas Adomaitis and OnAir contributors
// Ported to Kotlin from OnAir SDR (https://on-air.dev) and changed for All Radio Tools, 2026.

package com.allnetworktools.data.sdr

import kotlin.math.log10
import kotlin.math.roundToInt
import kotlin.math.sqrt

/*
 * Mode A/C, the old secondary-radar replies most transponders still send beside Mode S on 1090 MHz: the squawk (four
 * octal digits) and the pressure altitude (Gillham code, 100 ft steps). Ported from OnAir (core/src/modeac, GPL-3.0-or-later).
 * A reply is 15 pulse positions 1.45 µs apart, 0.45 µs wide: F1, C1 A1 C2 A2 C4 A4 X B1 D1 B2 D2 B4 D4, F2; the ident
 * (SPI) pulse follows F2 by 4.35 µs.
 */
object ModeAc {
    const val SLOT_US = 1.45
    const val SPAN_US = 20.3

    /** Slot → octal digit (0 A, 1 B, 2 C, 3 D) and weight; slot 7 is X. */
    private val digit = intArrayOf(-1, 2, 0, 2, 0, 2, 0, -1, 1, 3, 1, 3, 1, 3)
    private val weight = intArrayOf(0, 1, 1, 2, 2, 4, 4, 0, 1, 1, 2, 2, 4, 4)

    fun slotBit(bits: Int, slot: Int) = (bits shr (13 - slot)) and 1 == 1
    fun setSlot(bits: Int, slot: Int) = bits or (1 shl (13 - slot))

    fun squawkOf(bits: Int): Int {
        val d = IntArray(4)
        for (s in 1..13) if (digit[s] >= 0 && slotBit(bits, s)) d[digit[s]] += weight[s]
        return d[0] * 1000 + d[1] * 100 + d[2] * 10 + d[3]
    }

    fun bitsOfSquawk(squawk: Int): Int {
        val d = intArrayOf(squawk / 1000 % 10, squawk / 100 % 10, squawk / 10 % 10, squawk % 10)
        var b = 0
        for (s in 1..13) if (digit[s] >= 0 && d[digit[s]] and weight[s] != 0) b = setSlot(b, s)
        return b
    }

    /** D1 D2 D4 A1 A2 A4 B1 B2 B4: the Gray-coded 500 ft part, most significant first. */
    private val graySlots = intArrayOf(9, 11, 13, 2, 4, 6, 8, 10, 12)
    /** C1 C2 C4 for the 100 ft steps 1 to 5. */
    private val stepC = arrayOf(intArrayOf(0, 0, 0), intArrayOf(0, 0, 1), intArrayOf(0, 1, 1), intArrayOf(0, 1, 0), intArrayOf(1, 1, 0), intArrayOf(1, 0, 0))

    /** Pressure altitude in feet, or null when the pattern cannot be one. */
    fun altitudeOf(bits: Int): Int? {
        if (slotBit(bits, 7)) return null
        val c = intArrayOf(if (slotBit(bits, 1)) 1 else 0, if (slotBit(bits, 3)) 1 else 0, if (slotBit(bits, 5)) 1 else 0)
        var step = (1..5).firstOrNull { s -> stepC[s].contentEquals(c) } ?: return null
        var gray = 0
        for (s in graySlots) gray = (gray shl 1) or (if (slotBit(bits, s)) 1 else 0)
        var n = 0
        var g = gray
        while (g != 0) { n = n xor g; g = g shr 1 }
        if (n and 1 == 1) step = 6 - step
        val ft = n * 500 + step * 100 - 1300
        return ft.takeIf { it in -1200..126_700 }
    }

    fun bitsOfAltitude(feet: Int): Int {
        val i = ((feet + 1200) / 100.0).roundToInt().coerceIn(0, 1279)
        val n = i / 5
        var step = i % 5 + 1
        if (n and 1 == 1) step = 6 - step
        val gray = n xor (n shr 1)
        var b = 0
        for (k in 0 until 9) if ((gray shr (8 - k)) and 1 == 1) b = setSlot(b, graySlots[k])
        if (stepC[step][0] == 1) b = setSlot(b, 1)
        if (stepC[step][1] == 1) b = setSlot(b, 3)
        if (stepC[step][2] == 1) b = setSlot(b, 5)
        return b
    }

    fun isEmergency(squawk: Int) = squawk == 7500 || squawk == 7600 || squawk == 7700
}

/** One reply: its 13 code bits, whether the ident pulse followed, and its level. */
data class ModeAcReply(val bits: Int, val spi: Boolean, val levelDb: Double)

/**
 * Finds replies among the pulses of [pulses] (or of the I/Q given to [feed], at a rate of its own): two framing pulses
 * 20.3 µs apart, then the 13 positions between them, each through a filter matched to a 0.45 µs pulse.
 *
 * - Half the replies are read at 13.5 dB of pulse energy over N0 at 4 MS/s, where the mean power of the samples under
 *   each pulse, at 2 MS/s, needed 17.1.
 * - Each position is measured against the level of the framing pulses, with two limits: a pulse over [ON] of it, none
 *   under [OFF], and a reply with one in between is left out, rather than given with a wrong code.
 * - A Mode S message is full of pulses 20.3 µs apart: X, the gaps between the positions and the microseconds around the
 *   reply must be empty. None came out of 8 s with 1200 Mode S messages a second.
 */
class ModeAcDemodulator(private val pulses: PulseGrid, private val onReply: (ModeAcReply) -> Unit) {
    constructor(rate: Double = 2_000_000.0, onReply: (ModeAcReply) -> Unit) : this(PulseGrid(rate), onReply)

    private val us = pulses.rate * 1e-6
    private val slot = ModeAc.SLOT_US * us
    private val filter = PulseFilter(pulses.rate, WIDTH_S)
    private val zr = FloatArray(SLOTS)
    private val zi = FloatArray(SLOTS)
    /** The power at each position, from the one before the first framing pulse on, over the noise. */
    private val slots = FloatArray(SLOTS)
    private val gaps = FloatArray(14)
    /** The next step to look at, on the clock of [pulses]. */
    private var next = 0L

    var replies = 0
        private set

    /** Takes [len] bytes, for a demodulator that has its [PulseGrid] to itself. */
    fun feed(buf: ByteArray, len: Int) = pulses.feed(buf, len) { scan() }

    /** Reads the replies in what [pulses] took since the last time. */
    fun scan() {
        if (pulses.noise == 0f) return
        val p = pulses.power
        // The grid may fall an eighth of a microsecond beside the pulses.
        val threshold = 0.6f * THRESHOLD * pulses.noise
        val end = pulses.size - AHEAD
        var i = maxOf(BEHIND, (next - pulses.first).toInt())
        while (i < end) {
            if (p[i] > threshold && p[i + SPAN] > threshold && p[i] >= p[i - 1] && p[i] > p[i + 1]) {
                val r = test(i)
                if (r != null) {
                    replies++
                    onReply(r)
                    i += 21 * PulseGrid.US
                    continue
                }
            }
            i++
        }
        next = pulses.first + i
    }

    /** The power over the noise of [n] pulses [apart] samples from each other, the first centred on sample [x]. */
    private fun measure(x: Double, apart: Double, n: Int, out: FloatArray) {
        filter.read(pulses.re, pulses.im, x, apart, n, zr, zi)
        for (k in 0 until n) out[k] = (zr[k] * zr[k] + zi[k] * zi[k]) / pulses.noise
    }

    /** The mean power between two steps, over the noise. */
    private fun mean(from: Int, to: Int): Float {
        var s = 0f
        for (k in from..to) s += pulses.power[k]
        return s / (to - from + 1) / pulses.noise
    }

    private fun test(i: Int): ModeAcReply? {
        // Timing: the place that makes the weaker framing pulse strongest.
        var weaker = -1f
        var at = 0.0
        for (k in -4..4) {
            val x = pulses.sampleAt(i.toDouble()) + k * 0.05 * us
            measure(x, ModeAc.SPAN_US * us, 2, slots)
            val v = minOf(slots[0], slots[1])
            if (v > weaker) { weaker = v; at = x }
        }
        if (weaker < THRESHOLD) return null
        measure(at - slot, slot, SLOTS, slots)
        val first = slots[1]
        val last = slots[15]
        if (maxOf(first, last) > 4 * weaker) return null // both framing pulses from one transmitter
        val m = (sqrt(first) + sqrt(last)) / 2
        val level = m * m - 0.5f
        // Nothing right before the reply, at X nor between F2 and the ident pulse.
        val empty = 0.3f * level
        if (slots[0] > empty || slots[8] > empty || slots[16] > empty || slots[17] > empty) return null
        // Nor for 3 µs before it and 8 after, the ident pulse left out: it is not a piece of a Mode S message.
        val quiet = 1 + 0.12f * level
        if (mean(i - 16, i - 4) > quiet || mean(i + 85, i + 96) > quiet || mean(i + 102, i + 113) > quiet) return null
        // Little energy between the pulses.
        measure(at + slot / 2, slot, 14, gaps)
        if (gaps.sum() / 14 > 1 + 0.12f * weaker || gaps.max() > 0.5f * weaker + 2) return null
        var bits = 0
        for (s in 1..13) {
            if (s == 7) continue
            val v = slots[s + 1]
            if (v > ON * level) bits = ModeAc.setSlot(bits, s) else if (v > OFF * level) return null
        }
        val full = level * pulses.noise / (pulses.rate * WIDTH_S) / (128 * 128)
        return ModeAcReply(bits, slots[18] > ON * level, 10 * log10(full.coerceAtLeast(1e-12)))
    }

    companion object {
        private const val WIDTH_S = 0.45e-6
        /** The framing pulses over the noise (10.4 dB): of those at 10 times, one in noise came out in 40 s. */
        private const val THRESHOLD = 11f
        /**
         * A pulse, in shares of the framing pulses' level: over the first there is one, under the second none. With one limit at
         * 0.4, an aircraft heard 300 times at each of eleven levels gave 29 wrong codes twice or more; with these, one.
         */
        private const val ON = 0.35f
        private const val OFF = 0.2f
        /** Positions measured: the one before F1, the fifteen of the reply, two empty ones and the ident pulse. */
        private const val SLOTS = 19
        /** Between the framing pulses, and what is needed before the first one and after it, in steps. */
        private const val SPAN = 81
        private const val BEHIND = 5 * PulseGrid.US
        private const val AHEAD = 32 * PulseGrid.US
    }
}

/** A code seen at least twice, with what it may be: a squawk, an altitude, and the Mode S aircraft it matches. */
class ModeAcCode(val bits: Int) {
    var count = 0
    var spi = false
    var lastSeenMs = 0L
    var levelDb = -99.0
    val squawk get() = ModeAc.squawkOf(bits)
    val altitudeFt get() = ModeAc.altitudeOf(bits)
}

class ModeAcTracker {
    val codes = HashMap<Int, ModeAcCode>()

    fun update(r: ModeAcReply, nowMs: Long) {
        val c = codes.getOrPut(r.bits) { ModeAcCode(r.bits) }
        c.count++; c.spi = r.spi; c.lastSeenMs = nowMs; c.levelDb = r.levelDb
    }

    /** Codes silent for a minute are dropped; one reply alone is never shown. */
    fun prune(nowMs: Long) { codes.values.removeAll { nowMs - it.lastSeenMs > 60_000 } }

    fun confirmed() = codes.values.filter { it.count >= 2 }
}
