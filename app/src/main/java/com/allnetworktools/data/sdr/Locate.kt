package com.allnetworktools.data.sdr

import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/** One reading taken while walking: where, how sure the position is, how strong the signal was (dB, any reference). */
data class LocateSample(val timeMs: Long, val lat: Double, val lon: Double, val accuracyM: Float, val levelDb: Float, val noiseDb: Float) {
    /** Heard clearly enough to count: 3 dB or more over the noise. */
    val heard: Boolean get() = levelDb >= noiseDb + 3f
}

/** A bearing taken with a directional antenna: from where, towards which azimuth (degrees from north), how sharp. */
data class LocateBearing(val lat: Double, val lon: Double, val azimuthDeg: Double, val spreadDeg: Double, val timeMs: Long)

/** Where the transmitter probably is, and how far off that may be. */
data class LocateEstimate(
    val lat: Double,
    val lon: Double,
    val radiusM: Double,
    val method: Method,
    /** Path-loss exponent found by the fit (2 in the open, 3 to 4 among buildings). */
    val exponent: Double? = null,
    /** The best point is on the edge of what was searched: the transmitter is further that way. */
    val beyond: Boolean = false,
) {
    enum class Method { PathLoss, Centroid, Bearings }
}

/**
 * Finding a transmitter from readings taken on the move. Positions are handled in metres east and north of a
 * reference point, close enough to flat over a few kilometres.
 */
object Locate {
    private const val EARTH = 6_371_000.0

    fun east(refLat: Double, refLon: Double, lon: Double) = Math.toRadians(lon - refLon) * EARTH * cos(Math.toRadians(refLat))
    fun north(refLat: Double, lat: Double) = Math.toRadians(lat - refLat) * EARTH
    fun lat(refLat: Double, y: Double) = refLat + Math.toDegrees(y / EARTH)
    fun lon(refLat: Double, refLon: Double, x: Double) = refLon + Math.toDegrees(x / (EARTH * cos(Math.toRadians(refLat))))

    fun distanceM(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double =
        hypot(east(lat1, lon1, lon2), north(lat1, lat2))

    /** Azimuth from the first point to the second, degrees from north, clockwise. */
    fun azimuthDeg(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double =
        (Math.toDegrees(atan2(east(lat1, lon1, lon2), north(lat1, lat2))) + 360) % 360

    /** A spot: the readings taken within [CELL_M] of each other, averaged, so standing still does not weigh more. */
    private class Spot(val x: Double, val y: Double, val level: Double, val count: Int)

    private const val CELL_M = 4.0
    /** How far outside the area walked an estimate may lie before it only says "further that way". */
    private const val OUTSIDE_M = 15.0

    private fun spots(samples: List<LocateSample>, refLat: Double, refLon: Double): List<Spot> {
        val cells = LinkedHashMap<Long, MutableList<LocateSample>>()
        for (s in samples) {
            if (!s.heard) continue
            val x = east(refLat, refLon, s.lon)
            val y = north(refLat, s.lat)
            val k = (Math.round(x / CELL_M) shl 32) xor (Math.round(y / CELL_M) and 0xFFFFFFFFL)
            cells.getOrPut(k) { ArrayList() } += s
        }
        return cells.values.map { list ->
            // Averaged as power, so a deep fade does not drag the spot down.
            val p = list.sumOf { 10.0.pow(it.levelDb / 10.0) } / list.size
            Spot(list.sumOf { east(refLat, refLon, it.lon) } / list.size, list.sumOf { north(refLat, it.lat) } / list.size, 10 * log10(p), list.size)
        }
    }

    /** The middle of the strongest spots, each weighted by its power: a first idea with few readings. */
    fun centroid(samples: List<LocateSample>): LocateEstimate? {
        val heard = samples.filter { it.heard }
        if (heard.isEmpty()) return null
        val refLat = heard.first().lat
        val refLon = heard.first().lon
        val sp = spots(heard, refLat, refLon)
        val top = sp.maxOf { it.level }
        val strong = sp.filter { it.level >= top - 6 }
        var w = 0.0
        var x = 0.0
        var y = 0.0
        for (s in strong) { val k = 10.0.pow((s.level - top) / 10); w += k; x += k * s.x; y += k * s.y }
        x /= w; y /= w
        val spread = sqrt(strong.sumOf { (it.x - x).let { d -> d * d } + (it.y - y).let { d -> d * d } } / strong.size)
        return LocateEstimate(lat(refLat, y), lon(refLat, refLon, x), max(15.0, spread * 2), LocateEstimate.Method.Centroid)
    }

    /**
     * The transmitter position that best explains the levels with the log-distance model L = A − 10·n·log10(d):
     * for each candidate point, A and n follow by least squares (n kept between 1.5 and 4.5); the point with the
     * smallest residual wins, searched on a grid then refined. Its uncertainty is the reach of the points whose
     * residual is not significantly worse. Null with too few spots or spots too close together.
     */
    fun fit(samples: List<LocateSample>): LocateEstimate? {
        val heard = samples.filter { it.heard }
        if (heard.size < 6) return null
        val refLat = heard.sumOf { it.lat } / heard.size
        val refLon = heard.sumOf { it.lon } / heard.size
        val sp = spots(heard, refLat, refLon)
        if (sp.size < 6) return null
        val minX = sp.minOf { it.x }; val maxX = sp.maxOf { it.x }
        val minY = sp.minOf { it.y }; val maxY = sp.maxOf { it.y }
        val extent = max(maxX - minX, maxY - minY)
        if (extent < 15) return null
        val margin = max(100.0, extent)
        val x0 = minX - margin; val x1 = maxX + margin
        val y0 = minY - margin; val y1 = maxY + margin
        val steps = 60
        val step = max(x1 - x0, y1 - y0) / steps
        val xs = DoubleArray(sp.size) { sp[it].x }
        val ys = DoubleArray(sp.size) { sp[it].y }
        val ls = DoubleArray(sp.size) { sp[it].level }
        val ws = DoubleArray(sp.size) { sqrt(sp[it].count.toDouble()) }
        val u = DoubleArray(sp.size)
        var bestR = Double.MAX_VALUE
        var bx = 0.0
        var by = 0.0
        var bn = 2.0
        val grid = ArrayList<DoubleArray>()
        var gy = y0
        while (gy <= y1) {
            var gx = x0
            while (gx <= x1) {
                val (r, n) = residual(gx, gy, xs, ys, ls, ws, u)
                grid += doubleArrayOf(gx, gy, r)
                if (r < bestR) { bestR = r; bx = gx; by = gy; bn = n }
                gx += step
            }
            gy += step
        }
        // Finer search around the best point.
        var fx = bx
        var fy = by
        val fine = step / 8
        for (i in -8..8) for (j in -8..8) {
            val gx = bx + i * fine
            val gy2 = by + j * fine
            val (r, n) = residual(gx, gy2, xs, ys, ls, ws, u)
            if (r < bestR) { bestR = r; fx = gx; fy = gy2; bn = n }
        }
        // Points not significantly worse: RSS within a factor (1 + p/(m−p)·F), F ≈ 2.4 for 4 parameters at 90 %.
        val m = sp.size
        val limit = bestR * (1 + 4.0 / max(1, m - 4) * 2.4) + 1e-9
        var reach = 0.0
        for (g in grid) if (g[2] <= limit) reach = max(reach, hypot(g[0] - fx, g[1] - fy))
        reach = max(reach, step)
        // At the edge of the search, or outside the area walked: the level was still rising where the walk stopped,
        // and the distance along that way is not known.
        val edge = fx <= x0 + step || fx >= x1 - step || fy <= y0 + step || fy >= y1 - step ||
            fx < minX - OUTSIDE_M || fx > maxX + OUTSIDE_M || fy < minY - OUTSIDE_M || fy > maxY + OUTSIDE_M
        return LocateEstimate(lat(refLat, fy), lon(refLat, refLon, fx), min(reach, 2_000.0), LocateEstimate.Method.PathLoss, bn, edge)
    }

    /** Residual sum of squares at (x, y) with the best A and n, and that n. */
    private fun residual(x: Double, y: Double, xs: DoubleArray, ys: DoubleArray, ls: DoubleArray, ws: DoubleArray, u: DoubleArray): Pair<Double, Double> {
        var sw = 0.0; var su = 0.0; var sl = 0.0
        for (i in xs.indices) {
            // The antenna is a couple of metres up: no reading is ever at zero distance.
            val d = sqrt((xs[i] - x) * (xs[i] - x) + (ys[i] - y) * (ys[i] - y) + 9.0)
            u[i] = log10(d)
            sw += ws[i]; su += ws[i] * u[i]; sl += ws[i] * ls[i]
        }
        val mu = su / sw
        val ml = sl / sw
        var cov = 0.0
        var varU = 0.0
        for (i in xs.indices) { cov += ws[i] * (u[i] - mu) * (ls[i] - ml); varU += ws[i] * (u[i] - mu) * (u[i] - mu) }
        // L = A − B·u: B = −cov/var, kept between 15 and 45 (n from 1.5 to 4.5).
        val b = (if (varU > 1e-12) -cov / varU else 20.0).coerceIn(15.0, 45.0)
        val a = ml + b * mu
        var r = 0.0
        for (i in xs.indices) { val e = ls[i] - (a - b * u[i]); r += ws[i] * e * e }
        return r to b / 10
    }

    /**
     * The direction of a transmitter from levels read while turning on the spot with a directional antenna:
     * (azimuth in degrees, level in dB) pairs. The circular mean of the azimuths within 6 dB of the strongest,
     * weighted by power; null when the turn did not cover at least three quarters of the circle.
     */
    fun bearing(readings: List<Pair<Double, Float>>): Pair<Double, Double>? {
        if (readings.size < 8) return null
        // Coverage of the turn, in 10° sectors.
        val sectors = readings.map { ((it.first % 360 + 360) % 360 / 10).toInt() }.toSet()
        if (sectors.size < 27) return null
        val top = readings.maxOf { it.second }
        var sx = 0.0
        var sy = 0.0
        var sw = 0.0
        for ((az, l) in readings) {
            if (l < top - 6) continue
            val w = 10.0.pow((l - top) / 10.0)
            sx += w * sin(Math.toRadians(az)); sy += w * cos(Math.toRadians(az)); sw += w
        }
        val mean = (Math.toDegrees(atan2(sx, sy)) + 360) % 360
        val r = (hypot(sx, sy) / sw).coerceIn(1e-6, 1.0)
        // Circular standard deviation.
        val spread = Math.toDegrees(sqrt(-2 * ln(r)))
        return mean to spread
    }

    /**
     * Where the bearing lines cross, by least squares on the distances to the lines (each weighted by its
     * sharpness); null with fewer than two bearings or lines too close to parallel.
     */
    fun triangulate(bearings: List<LocateBearing>): LocateEstimate? {
        if (bearings.size < 2) return null
        val refLat = bearings.first().lat
        val refLon = bearings.first().lon
        var a11 = 0.0; var a12 = 0.0; var a22 = 0.0; var b1 = 0.0; var b2 = 0.0
        val lines = bearings.map { b ->
            val px = east(refLat, refLon, b.lon)
            val py = north(refLat, b.lat)
            val t = Math.toRadians(b.azimuthDeg)
            // Normal to the line: (cos t, −sin t) for a direction (sin t, cos t).
            val nx = cos(t)
            val ny = -sin(t)
            val w = 1.0 / (max(3.0, b.spreadDeg) * max(3.0, b.spreadDeg))
            a11 += w * nx * nx; a12 += w * nx * ny; a22 += w * ny * ny
            val c = nx * px + ny * py
            b1 += w * nx * c; b2 += w * ny * c
            doubleArrayOf(px, py, sin(t), cos(t), b.spreadDeg)
        }
        val det = a11 * a22 - a12 * a12
        // Nearly parallel lines (under about 15° apart) cross too far to trust.
        if (det < 0.06 * (a11 + a22) * (a11 + a22) / 4) return null
        val x = (b1 * a22 - b2 * a12) / det
        val y = (a11 * b2 - a12 * b1) / det
        // The crossing must lie ahead of every bearing, not behind it.
        if (lines.any { l -> (x - l[0]) * l[2] + (y - l[1]) * l[3] < 0 }) return null
        // Uncertainty: each line's angular spread at its distance from the crossing.
        val radius = lines.maxOf { l -> hypot(x - l[0], y - l[1]) * sin(Math.toRadians(min(45.0, max(2.0, l[4])))) }
        return LocateEstimate(lat(refLat, y), lon(refLat, refLon, x), max(10.0, radius), LocateEstimate.Method.Bearings)
    }

    /** The heading change, in degrees, between two azimuths (−180 to 180). */
    fun turn(fromDeg: Double, toDeg: Double): Double = ((toDeg - fromDeg + 540) % 360) - 180

    /** "NE", "SW"…: the compass point of an azimuth, eight of them. */
    fun compassPoint(az: Double): Int = (((az % 360 + 360) % 360 + 22.5) / 45).toInt() % 8
}

/**
 * What the meter reports about ten times a second, in dB of full scale: the channel's peak and mean, and the noise
 * floor in the same terms as the peak (what the peak of an empty channel of that width reads), so that nothing
 * heard reads 0 dB over the noise; and in the same terms as the mean ([meanNoiseDb], what the mean of an empty channel
 * reads).
 */
data class LocateLevel(val peakDb: Float, val meanDb: Float, val noiseDb: Float, val clipped: Boolean, val meanNoiseDb: Float = Float.NaN) {
    /**
     * How far the channel stands over the noise: by its peak (a burst), or by its mean (a steady carrier, whose mean
     * is read much more steadily than any peak, and so stands out of the noise a couple of dB weaker).
     */
    val overDb: Float get() = if (meanNoiseDb.isNaN()) peakDb - noiseDb else maxOf(peakDb - noiseDb, meanDb - meanNoiseDb)

    /**
     * The noise floor the kept level stands on: the floor of the mean ([meanNoiseDb]), or of the peak when the mean
     * floor is not known. Samples keep this as their noise, so that level minus noise is still [overDb].
     */
    val floorDb: Float get() = if (meanNoiseDb.isNaN()) noiseDb else meanNoiseDb

    /**
     * The level to keep (samples, CSV export, fit, heat map): [overDb] over [floorDb], one scale whichever of peak or
     * mean wins. A steady carrier reads its measured mean; a burst its peak lowered by the floor's peak-to-mean gap
     * (some 5 to 8 dB), so it never reads above the channel's own peak nor above full scale.
     */
    val levelDb: Float get() = floorDb + overDb
}

/**
 * The level of one channel in signed 8-bit I/Q: the power of the FFT bins within [bandwidthHz] of [offsetHz] from the
 * tuned frequency, its peak and mean over each report. The noise floor is read the same way on bands of the same
 * width elsewhere in the spectrum: the median of their peaks, which other signals do not move as long as most of the
 * spectrum is quiet; the same median of their means is the floor for the channel's mean. Every other block of [FFT]
 * samples is analysed: a burst of a few tens of milliseconds is still caught.
 */
class LocateMeter(private val sampleRate: Int, offsetHz: Int, bandwidthHz: Int, private val onLevel: (LocateLevel) -> Unit) {
    private val fft = Fft(FFT)
    private val re = FloatArray(FFT)
    private val im = FloatArray(FFT)
    private val power = FloatArray(FFT)
    private val window = FloatArray(FFT) { (0.5 - 0.5 * cos(2 * Math.PI * it / (FFT - 1))).toFloat() }
    private val gain = window.sumOf { (it * it).toDouble() }.toFloat() * FFT
    private val bins: IntArray
    /** First bin of each reference band (same width as the channel), clear of it, of 0 Hz and of the edges. */
    private val refs: IntArray
    private val refPeak: FloatArray
    private val refSum: DoubleArray
    private val sortBuf: FloatArray
    private var fill = 0
    private var skip = false
    private var peak = 0f
    private var sum = 0.0
    private var frames = 0
    private var clip = 0
    private var samples = 0
    private val reportEvery = sampleRate / 10

    init {
        val binHz = sampleRate.toDouble() / FFT
        val lo = kotlin.math.floor((offsetHz - bandwidthHz / 2.0) / binHz).toInt()
        val hi = kotlin.math.ceil((offsetHz + bandwidthHz / 2.0) / binHz).toInt()
        bins = (lo..hi).map { Math.floorMod(it, FFT) }.distinct().toIntArray()
        val width = bins.size
        val used = bins.toSet()
        // Bins as frequencies from −fs/2 to fs/2: the outer tenth on each side is the radio's filter roll-off.
        val out = ArrayList<Int>()
        var f = -FFT / 2 + FFT / 10
        while (f + width <= FFT / 2 - FFT / 10) {
            val band = (f until f + width).map { Math.floorMod(it, FFT) }
            val nearDc = (f until f + width).any { kotlin.math.abs(it) <= 2 }
            if (!nearDc && band.none { it in used }) out += f
            f += width
        }
        refs = out.toIntArray()
        refPeak = FloatArray(refs.size)
        refSum = DoubleArray(refs.size)
        sortBuf = FloatArray(refs.size)
    }

    fun feed(buf: ByteArray, len: Int) {
        var i = 0
        while (i + 1 < len) {
            val a = buf[i].toInt()
            val b = buf[i + 1].toInt()
            if (a == 127 || a == -128 || b == 127 || b == -128) clip++
            re[fill] = a / 128f * window[fill]
            im[fill] = b / 128f * window[fill]
            fill++
            if (fill == FFT) {
                fill = 0
                if (!skip) analyse()
                skip = !skip
            }
            samples++
            if (samples >= reportEvery) { report(); samples = 0 }
            i += 2
        }
    }

    private fun analyse() {
        fft.forward(re, im)
        for (k in 0 until FFT) power[k] = (re[k] * re[k] + im[k] * im[k]) / gain
        var band = 0f
        for (k in bins) band += power[k]
        if (band > peak) peak = band
        sum += band
        val width = bins.size
        for (r in refs.indices) {
            var p = 0f
            val f = refs[r]
            for (j in 0 until width) p += power[Math.floorMod(f + j, FFT)]
            if (p > refPeak[r]) refPeak[r] = p
            refSum[r] += p
        }
        frames++
    }

    private fun report() {
        if (frames == 0) return
        fun db(p: Double) = (10 * log10(p.coerceAtLeast(1e-14))).toFloat()
        val noise = if (refs.isEmpty()) peak else {
            System.arraycopy(refPeak, 0, sortBuf, 0, refs.size)
            sortBuf.sort()
            sortBuf[refs.size / 2]
        }
        val meanNoise = if (refs.isEmpty()) Float.NaN else {
            for (r in refs.indices) sortBuf[r] = (refSum[r] / frames).toFloat()
            sortBuf.sort()
            db(sortBuf[refs.size / 2].toDouble())
        }
        onLevel(LocateLevel(db(peak.toDouble()), db(sum / frames), db(noise.toDouble()), clip > reportEvery / 200, meanNoise))
        peak = 0f; sum = 0.0; frames = 0; clip = 0
        refPeak.fill(0f)
        refSum.fill(0.0)
    }

    companion object {
        const val FFT = 1024
    }
}
