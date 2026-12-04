package com.allnetworktools.data

import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.sqrt

/** One GNSS altitude (m above sea level) with the pressure read at the same moment (hPa), if there is a barometer. */
data class AltitudeSample(val tMs: Long, val gnssM: Double, val pressureHpa: Double?)

/**
 * Altitude from the satellites and from the barometer.
 *
 * GNSS altitude is right on average but wanders by metres from one second to the next (every satellite is above
 * the phone, none below, so height is its weakest axis). The barometer follows a climb of a few tens of centimetres,
 * but its altitude depends on the weather: the same pressure means a different height when a low comes in. The
 * pressure at sea level is therefore worked out from the GNSS altitudes of the last minutes, weighted by their
 * accuracy, which pins the barometer to the satellites while keeping its steadiness.
 */
class AltitudeCheck(private val windowMs: Long = 10 * 60_000L) {
    private class Pin(val tMs: Long, val seaLevelHpa: Double, val weight: Double)

    private val pins = ArrayDeque<Pin>()
    private val samples = ArrayDeque<AltitudeSample>()
    private var lastPressureMs = 0L
    private var stepRef: Double? = null

    /** The barometer, smoothed over about two seconds. */
    var pressureHpa: Double? = null
        private set

    /** The pressure at sea level that puts the barometer on the GNSS altitudes; null before a usable fix. */
    var seaLevelHpa: Double? = null
        private set

    /** Total climb and descent since the start, from the barometer (steps under [StepM] are ignored as noise). */
    var ascentM = 0.0
        private set
    var descentM = 0.0
        private set

    /** The last [windowMs] of GNSS fixes, oldest first. */
    val history: List<AltitudeSample> get() = samples.toList()

    fun reset() {
        pins.clear(); samples.clear()
        pressureHpa = null; seaLevelHpa = null; lastPressureMs = 0L
        stepRef = null; ascentM = 0.0; descentM = 0.0
    }

    /** A barometer reading. */
    fun pressure(tMs: Long, hPa: Double) {
        if (hPa !in 300.0..1100.0) return
        val last = pressureHpa
        pressureHpa = if (last == null || tMs <= lastPressureMs) hPa else last + (hPa - last) * (1 - exp(-(tMs - lastPressureMs) / SmoothMs))
        lastPressureMs = tMs
        // Climb from the barometer alone: a change of height hardly depends on the sea-level pressure chosen.
        val h = altitude(StandardHpa, pressureHpa!!)
        val ref = stepRef
        when {
            ref == null -> stepRef = h
            h - ref >= StepM -> { ascentM += h - ref; stepRef = h }
            ref - h >= StepM -> { descentM += ref - h; stepRef = h }
        }
    }

    /**
     * A GNSS fix: altitude above sea level and its vertical accuracy (m, 68 %) when known. Fixes vaguer than
     * [MaxPinAccuracyM] still show, but do not move the barometer.
     */
    fun fix(tMs: Long, altM: Double, verticalAccuracyM: Double?) {
        if (samples.isNotEmpty() && tMs <= samples.last().tMs) return
        val p = pressureHpa
        if (p != null && (verticalAccuracyM == null || verticalAccuracyM <= MaxPinAccuracyM)) {
            val sigma = (verticalAccuracyM ?: 10.0).coerceAtLeast(2.0)
            pins.addLast(Pin(tMs, seaLevel(p, altM), 1 / (sigma * sigma)))
        }
        while (pins.isNotEmpty() && tMs - pins.first().tMs > windowMs) pins.removeFirst()
        seaLevelHpa = if (pins.isEmpty()) seaLevelHpa else pins.sumOf { it.seaLevelHpa * it.weight } / pins.sumOf { it.weight }
        samples.addLast(AltitudeSample(tMs, altM, p))
        while (samples.isNotEmpty() && tMs - samples.first().tMs > windowMs) samples.removeFirst()
    }

    /** Altitude from the barometer, pinned to the satellites; null without a barometer or before the first fix. */
    fun baroAltitude(pressure: Double? = pressureHpa): Double? {
        val p0 = seaLevelHpa ?: return null
        return altitude(p0, pressure ?: return null)
    }

    /**
     * How far the GNSS strays from the barometer over the window, m: the last gap and the spread of all of them
     * (standard deviation). Null with fewer than [MinSamples] fixes beside a barometer.
     */
    fun gap(): Pair<Double, Double>? {
        val d = samples.mapNotNull { s -> baroAltitude(s.pressureHpa ?: return@mapNotNull null)?.let { s.gnssM - it } }
        if (d.size < MinSamples) return null
        val mean = d.average()
        return d.last() to sqrt(d.sumOf { (it - mean).pow(2) } / d.size)
    }

    companion object {
        const val StandardHpa = 1013.25
        const val StepM = 1.5
        const val MaxPinAccuracyM = 25.0
        const val MinSamples = 5
        private const val SmoothMs = 2000.0

        /** International barometric formula: height (m) at pressure [p] when the sea-level pressure is [p0] (hPa). */
        fun altitude(p0: Double, p: Double): Double = 44_330.0 * (1 - (p / p0).pow(1 / 5.255))

        /** The sea-level pressure (hPa) that gives height [h] (m) at pressure [p]. */
        fun seaLevel(p: Double, h: Double): Double = p / (1 - h / 44_330.0).pow(5.255)
    }
}
