package com.allnetworktools.data.sdr

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.min

/**
 * Where to tune the radio so that the channel listened to stays off its own DC residue: the line at 0 Hz of the I/Q (the
 * converter's offset, the oscillator leaking in). Taking the DC out of the samples would not do: an AM or CW carrier
 * tuned exactly there is at 0 Hz too, and would go with it. All in hertz, as the tools show them: a converter in front of
 * the radio is counted in the range given.
 */
object OffCentre {
    /** How far from the residue Listen puts its channel. */
    const val LISTEN_HZ = 250_000L
    /** The narrow modes' filters let nothing through this far from the carrier (a CW decoder looks 2 kHz around). */
    private const val NARROW_HZ = 25_000L
    /** [ListenReceiver]'s first stage brings the samples down to this rate: what it lets through folds around it. */
    private const val STAGE_HZ = 250_000L
    /** Points of the analyser's spectrum: moves are whole points, so nothing on screen shifts by a fraction of one. */
    private const val POINTS = 1024

    /** From this far on, the receiver's first filter alone keeps the residue out (its 96 taps cut less sharply at a high rate). */
    private fun stopHz(mode: ListenMode, rate: Int): Long =
        if (mode == ListenMode.Wfm) 110_000L + rate / 50 else 100_000L + rate * 27L / 1000

    /** Whether a channel [offsetHz] away from the radio's centre is heard without the residue; [margin] asks for more room. */
    fun clear(mode: ListenMode, offsetHz: Long, rate: Int, margin: Double = 1.0): Boolean {
        val d = abs(offsetHz)
        if (d >= stopHz(mode, rate) * margin) return true
        if (mode == ListenMode.Wfm) return false
        // Nearer, the residue goes through the first stage and folds: near a multiple of its rate it lands on the channel.
        val folded = abs(d - (d + STAGE_HZ / 2) / STAGE_HZ * STAGE_HZ)
        return folded >= NARROW_HZ * margin
    }

    /** How far to the side the analyser tunes the radio: enough for the channel and some moves of the marker, no more. */
    fun sideHz(mode: ListenMode, rate: Int): Long {
        val want = if (mode == ListenMode.Wfm) stopHz(mode, rate) + 100_000L else min(125_000L, rate / 16L)
        val point = rate / POINTS.toDouble()
        return Math.round(ceil(want / point) * point)
    }

    /**
     * Where the analyser tunes the radio to show [viewHz] in the middle and play [markerHz]: on [viewHz] itself when the
     * channel is clear of it, else to the side. [nowHz], where the radio is, is kept as long as it does: a marker moved a
     * little retunes nothing. [range]: what the radio reaches, null when unknown.
     */
    fun place(viewHz: Long, markerHz: Long, mode: ListenMode, rate: Int, nowHz: Long = viewHz, range: LongRange? = null): Long {
        if (clear(mode, markerHz - viewHz, rate, margin = 1.5)) return viewHz
        val reach = if (mode == ListenMode.Wfm) 110_000L else 15_000L
        fun good(hz: Long) = clear(mode, markerHz - hz, rate) && (range == null || hz in range) &&
            // Off the edges of the band sampled, where the radio's filter falls.
            abs(markerHz - hz) + reach <= rate * 46L / 100
        val side = sideHz(mode, rate)
        if (abs(nowHz - viewHz) == side && good(nowHz)) return nowHz
        if (clear(mode, markerHz - viewHz, rate)) return viewHz
        // On the other side of the middle than the marker: it can then move away from the middle freely.
        val first = if (markerHz >= viewHz) viewHz - side else viewHz + side
        val second = 2 * viewHz - first
        return if (good(first)) first else if (good(second)) second else viewHz
    }

    /** Where Listen tunes the radio for a channel on [hz]: [LISTEN_HZ] under it, or over it when not [below] or out of [range]. */
    fun listenCentre(hz: Long, below: Boolean, range: LongRange? = null): Long {
        val first = if (below) hz - LISTEN_HZ else hz + LISTEN_HZ
        val second = 2 * hz - first
        return if (range == null || first in range || second !in range) first else second
    }

    /**
     * The [points] points of the view from a spectrum [raw] of the whole band ([rate] wide, a multiple of [points] long),
     * for a view centred [offsetHz] above the radio's own centre. The strip the radio does not receive is a flat line at
     * the level of the noise, so that neither the scale nor the measures take it for a signal or a hole.
     */
    fun cut(raw: FloatArray, points: Int, offsetHz: Long, rate: Int): FloatArray {
        val off = shiftOf(offsetHz, raw.size, rate)
        if (off == 0 && raw.size == points) return raw
        val from = (raw.size - points) / 2 + off
        val lo = from.coerceIn(0, raw.size)
        val hi = (from + points).coerceIn(0, raw.size)
        if (hi - lo == points) return raw.copyOfRange(lo, hi)
        if (hi <= lo) return FloatArray(points) { -100f }
        val real = raw.copyOfRange(lo, hi)
        val out = FloatArray(points)
        real.copyInto(out, lo - from)
        real.sort()
        val noise = real[real.size / 2]
        out.fill(noise, 0, (lo - from).coerceIn(0, points))
        out.fill(noise, (hi - from).coerceIn(0, points), points)
        return out
    }

    /** [offsetHz] in points of a spectrum of [size] points across [rate]. */
    fun shiftOf(offsetHz: Long, size: Int, rate: Int): Int = Math.round(offsetHz.toDouble() * size / rate).toInt()
}
