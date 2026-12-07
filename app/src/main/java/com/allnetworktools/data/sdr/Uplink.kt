// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Kristijonas Adomaitis and OnAir contributors
// Ported to Kotlin from OnAir SDR (https://on-air.dev) and changed for All Radio Tools, 2026.

package com.allnetworktools.data.sdr

import kotlin.math.ceil
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.pow

/** A cellular uplink band: what phones transmit on (the FDD uplink halves only). */
data class UplinkBand(val name: String, val loHz: Long, val hiHz: Long)

/** What one band showed over its last pass. */
data class UplinkBandStat(
    val band: UplinkBand,
    /** Bursts per second of listening, on the band's steps. */
    val burstsPerSec: Double,
    /** Share of the time inside bursts, in percent. */
    val dutyPct: Double,
    /** The loudest burst over its quiet floor, in dB (null: no burst). */
    val peakOverFloorDb: Float?,
    /** Where the loudest burst was heard: the centre of that step. */
    val peakHz: Long?,
    /** The busy share of each pass, oldest first, the last 60. */
    val history: List<Float>,
    /** Passes measured so far. */
    val passes: Int,
)

/**
 * Phones and other cellular devices transmitting nearby, found by their uplink. Ported from OnAir's cellular uplink activity
 * meter (core/src/specx/uplink_activity.cpp, GPL-3.0-or-later): energy and bursts only. The power is measured every 50 µs;
 * a stretch that stands [RISE_DB] over the quiet floor for [MIN_US] or more is a burst (a GSM burst lasts 577 µs), gaps
 * shorter than [GAP_US] bridged. Nothing is demodulated or decoded: it shows that something transmitted in the band, not who
 * or what. The radios on a phone see a few MHz at a time, so each band is swept in steps.
 */
object Uplink {
    const val RISE_DB = 6f
    const val MIN_US = 200.0
    const val GAP_US = 100.0
    const val SLOT_US = 50.0

    val bands = listOf(
        UplinkBand("LTE 700 (B28)", 703_000_000, 748_000_000),
        UplinkBand("LTE 800 (B20)", 832_000_000, 862_000_000),
        UplinkBand("LTE 850 (B5)", 824_000_000, 849_000_000),
        UplinkBand("GSM / LTE 900", 880_000_000, 915_000_000),
        UplinkBand("GSM / LTE 1800", 1_710_000_000, 1_785_000_000),
        UplinkBand("PCS 1900 (B2)", 1_850_000_000, 1_910_000_000),
        UplinkBand("3G / LTE 2100 (B1)", 1_920_000_000, 1_980_000_000),
        UplinkBand("LTE 2600 (B7)", 2_500_000_000, 2_570_000_000),
    )

    /** The bands of the Americas, on by default there only (the 850 band overlaps the 800 one used elsewhere). */
    val americasOnly = setOf("LTE 850 (B5)", "PCS 1900 (B2)")

    class Stats(val bursts: Int, val activeSlots: Int, val dutyPct: Double, val peakDb: Float?, val avgDb: Float?)

    /** The bursts in [n] slot levels (dB, one per [slotUs]) against a quiet floor of [floorDb]. */
    fun analyse(db: FloatArray, n: Int, slotUs: Double, floorDb: Float): Stats {
        if (n <= 0 || slotUs <= 0) return Stats(0, 0, 0.0, null, null)
        val thr = floorDb + RISE_DB
        val gap = max(1, ceil(GAP_US / slotUs).toInt())
        val minLen = max(1, ceil(MIN_US / slotUs).toInt())
        var bursts = 0
        var active = 0
        var sumPow = 0.0
        var peak = Float.NEGATIVE_INFINITY
        var i = 0
        while (i < n) {
            if (db[i] <= thr) { i++; continue }
            var last = i
            var quiet = 0
            var j = i + 1
            while (j < n) {
                if (db[j] > thr) { last = j; quiet = 0 } else if (++quiet >= gap) break
                j++
            }
            val len = last - i + 1
            if (len >= minLen) {
                bursts++
                active += len
                for (k in i..last) { sumPow += 10.0.pow(db[k] / 10.0); peak = maxOf(peak, db[k]) }
            }
            i = last + 1
        }
        return Stats(bursts, active, 100.0 * active / n, if (bursts > 0) peak else null, if (bursts > 0) (10 * log10(sumPow / active)).toFloat() else null)
    }

    /** The 10th percentile of [n] levels: the quiet floor of a stretch that is mostly quiet. */
    fun floorOf(db: FloatArray, n: Int): Float {
        val c = db.copyOf(n)
        c.sort()
        return c[n / 10]
    }
}

/**
 * The sweep: each band the radio reaches is covered in steps of [rate] × 0.8 (the edges of the span roll off), each listened
 * to for [dwellMs]. Fed interleaved signed 8-bit I/Q at [rate], once the radio has settled on the step; [feed] returns where
 * to tune next when a step is done. A band's figures are those of its busiest step: a phone in a call sits on one channel.
 * Not thread-safe: fed and read on the DSP thread.
 */
class UplinkSweep(
    private val rate: Int,
    bands: List<UplinkBand>,
    minHz: Long,
    maxHz: Long,
    dwellMs: Int = 200,
) {
    class Step(val band: Int, val centerHz: Long)

    val bands: List<UplinkBand>
    val steps: List<Step>

    private val slotSamples = max(1, (rate * Uplink.SLOT_US / 1e6).toInt())
    private val slotUs = slotSamples * 1e6 / rate
    private val slotsPerDwell = max(10, (dwellMs * 1000 / slotUs).toInt())
    private val levels = FloatArray(slotsPerDwell)
    private var nLevels = 0
    private var acc = 0.0
    private var inSlot = 0
    private var dcI = 0.0
    private var dcQ = 0.0
    private val dcAlpha = 1.0 / (rate * 0.01)
    var current = 0
        private set

    /** Per step: the quiet floor learned over the passes, and its last result. */
    private val floors = ArrayList<Float?>()
    private val results = HashMap<Int, Pair<Uplink.Stats, Float>>()
    private val passesDone: IntArray
    private val history: Array<ArrayDeque<Float>>

    init {
        val usable = (rate * 0.8).toLong()
        val kept = ArrayList<UplinkBand>()
        val plan = ArrayList<Step>()
        for (b in bands) {
            val lo = maxOf(b.loHz, minHz)
            val hi = minOf(b.hiHz, maxHz)
            if (hi - lo < usable / 4) continue
            val index = kept.size
            kept += b
            val width = hi - lo
            if (width <= usable) { plan += Step(index, (lo + hi) / 2); continue }
            val count = ceil(width.toDouble() / usable).toInt()
            for (i in 0 until count) plan += Step(index, lo + usable / 2 + i * (width - usable) / (count - 1))
        }
        this.bands = kept
        steps = plan
        repeat(plan.size) { floors += null }
        passesDone = IntArray(kept.size)
        history = Array(kept.size) { ArrayDeque() }
    }

    /** Where to tune first. */
    val firstHz: Long? get() = steps.firstOrNull()?.centerHz

    /** The gain changed: the floors learned at the old one no longer hold. */
    fun resetFloors() { for (i in floors.indices) floors[i] = null }

    /** Takes [len] bytes; returns the next tuning when the step in progress is done, else null. */
    fun feed(buf: ByteArray, len: Int): Long? {
        if (steps.isEmpty()) return null
        var i = 0
        var next: Long? = null
        while (i + 1 < len) {
            val x = buf[i].toDouble()
            val y = buf[i + 1].toDouble()
            i += 2
            // A slow DC tracker (10 ms): the converter's offset goes, a 577 µs burst stays.
            dcI += (x - dcI) * dcAlpha
            dcQ += (y - dcQ) * dcAlpha
            val a = x - dcI
            val b = y - dcQ
            acc += a * a + b * b
            if (++inSlot < slotSamples) continue
            levels[nLevels++] = (10 * log10(acc / slotSamples + 1e-12)).toFloat()
            acc = 0.0
            inSlot = 0
            if (nLevels == slotsPerDwell) {
                next = endDwell()
                break // the rest of the buffer is from before the retune
            }
        }
        return next
    }

    private fun endDwell(): Long {
        val p10 = Uplink.floorOf(levels, nLevels)
        // The floor falls at once and rises by half a dB a pass: a busy dwell does not lift it.
        val floor = floors[current]?.let { minOf(p10, it + 0.5f) } ?: p10
        floors[current] = floor
        results[current] = Uplink.analyse(levels, nLevels, slotUs, floor) to floor
        val band = steps[current].band
        val nextStep = (current + 1) % steps.size
        if (steps[nextStep].band != band || nextStep == 0 || steps.size == 1) {
            // The band's pass is over: its busy share goes into the history.
            passesDone[band]++
            val h = history[band]
            h.addLast(stat(band).dutyPct.toFloat())
            while (h.size > 60) h.removeFirst()
        }
        current = nextStep
        nLevels = 0
        acc = 0.0
        inSlot = 0
        return steps[current].centerHz
    }

    /** The band's figures: those of its busiest step, from the last result of each step. */
    fun stat(band: Int): UplinkBandStat {
        val seconds = slotsPerDwell * slotUs / 1e6
        var rate = 0.0
        var duty = 0.0
        var peak: Float? = null
        var peakHz: Long? = null
        steps.forEachIndexed { k, s ->
            if (s.band != band) return@forEachIndexed
            val (r, floor) = results[k] ?: return@forEachIndexed
            rate = maxOf(rate, r.bursts / seconds)
            duty = maxOf(duty, r.dutyPct)
            val over = r.peakDb?.let { it - floor } ?: return@forEachIndexed
            if (peak == null || over > peak!!) { peak = over; peakHz = s.centerHz }
        }
        return UplinkBandStat(bands[band], rate, duty, peak, peakHz, history[band].toList(), passesDone[band])
    }

    fun snapshot(): List<UplinkBandStat> = bands.indices.map(::stat)

    /** The band and frequency being listened to. */
    val currentBand: UplinkBand? get() = steps.getOrNull(current)?.let { bands[it.band] }
    val currentHz: Long? get() = steps.getOrNull(current)?.centerHz
}
