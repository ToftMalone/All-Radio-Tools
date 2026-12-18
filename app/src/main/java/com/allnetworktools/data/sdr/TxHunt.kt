package com.allnetworktools.data.sdr

import kotlin.math.log10

/**
 * A transmitter that was not there when the band was learnt: a carrier that stayed on the air, or one heard in
 * [bursts] ([bursty]: a remote, a walkie-talkie, a tracker's packets), which may well be off between sweeps.
 */
data class HuntEmitter(
    /** Peak frequency, Hz. */
    val hz: Long,
    /** Its level now (or when last seen), dB of full scale per FFT bin. */
    val levelDb: Float,
    /** What that frequency held while the band was learnt. */
    val baselineDb: Float,
    val firstSeenMs: Long,
    val lastSeenMs: Long,
    /** Sweeps it has been seen in, in a row. */
    val sweeps: Int,
    /** Missing from the last sweep: it went off. */
    val gone: Boolean,
    /** Only ever caught in bursts, not as a steady carrier. */
    val bursty: Boolean = false,
    /** Sweeps a burst was caught in. */
    val bursts: Int = 0,
) {
    val riseDb: Float get() = levelDb - baselineDb
}

/** The tuning steps covering [startHz]…[stopHz], each using the middle [usable] of the radio's [rate]. */
class SweepPlan(val startHz: Long, val stopHz: Long, val rate: Int, val usable: Double = 0.75) {
    val stepHz: Long = (rate * usable).toLong()
    /** Centre frequencies, low to high. */
    val centers: List<Long> = buildList {
        var c = startHz + stepHz / 2
        while (c - stepHz / 2 < stopHz) { add(c); c += stepHz }
    }
}

/**
 * Finds new transmitters across a sweep, as a bug or tracker search does. Each step listens long enough for a burst
 * (tens of milliseconds), and gives both the mean level of every bin and its peak over the step. The first
 * [learnSweeps] sweeps learn what every 25 kHz cell holds (the highest of each). Afterwards:
 * - a cell whose mean is [riseDb] above what it held and [floorDb] above the noise of its step, in [confirmSweeps]
 *   sweeps in a row, is a new carrier;
 * - a cell whose peak is [riseDb] above the peaks it held, and [floorDb] above the noise, is a burst, flagged at once
 *   (a remote pressed, a walkie-talkie keyed up), and counted each sweep it is caught in again. The same test runs on
 *   the burst level too (the peak of [BURST_FRAMES] FFTs in a row averaged, when given): noise's own peak stands some
 *   4 dB lower there, so a burst of a millisecond or more is caught 3 to 4 dB weaker.
 * Neighbouring cells are one transmitter, reported at its peak.
 */
class CarrierHunter(
    val startHz: Long,
    val stopHz: Long,
    val learnSweeps: Int = 3,
    val riseDb: Float = 10f,
    val floorDb: Float = 12f,
    val confirmSweeps: Int = 2,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    val cellHz = 25_000L
    private val cells = ((stopHz - startHz) / cellHz + 1).toInt()
    private val baseline = FloatArray(cells) { Float.NEGATIVE_INFINITY }
    private val current = FloatArray(cells) { Float.NEGATIVE_INFINITY }
    private val peakBase = FloatArray(cells) { Float.NEGATIVE_INFINITY }
    private val peak = FloatArray(cells) { Float.NEGATIVE_INFINITY }
    private val floor = FloatArray(cells) { Float.NEGATIVE_INFINITY }
    private val burstBase = FloatArray(cells) { Float.NEGATIVE_INFINITY }
    private val burstNow = FloatArray(cells) { Float.NEGATIVE_INFINITY }
    private val hits = IntArray(cells)
    private val tracked = LinkedHashMap<Int, HuntEmitter>()

    var sweepsDone = 0; private set
    val learning: Boolean get() = sweepsDone < learnSweeps

    fun cellOf(hz: Long): Int = ((hz - startHz) / cellHz).toInt()

    /**
     * One tuning step measured: [powerDb] (the mean) and [peakDb] (the highest over the step, when known) per FFT bin,
     * low to high, centred on [centerHz], [binHz] apart, and [burstDb] (the burst level, see [spectra]) when known. The
     * DC bin and the edges outside [usableHz] are skipped.
     */
    fun step(centerHz: Long, binHz: Double, powerDb: FloatArray, usableHz: Long, peakDb: FloatArray? = null, burstDb: FloatArray? = null) {
        val n = powerDb.size
        val sorted = powerDb.copyOf().also { it.sort() }
        // The floor is the quietest quarter, not the middle: a steady wide signal (LTE, DVB-T, a busy TETRA span) over
        // half the step no longer passes for the noise, which hid what keyed up on top of it.
        val noise = sorted[n / 4]
        for (k in 0 until n) {
            if (k in n / 2 - 1..n / 2 + 1) continue
            val off = (k - n / 2) * binHz
            if (kotlin.math.abs(off) > usableHz / 2) continue
            val hz = centerHz + off.toLong()
            if (hz < startHz || hz > stopHz) continue
            val c = cellOf(hz)
            if (powerDb[k] > current[c]) current[c] = powerDb[k]
            if (peakDb != null && peakDb[k] > peak[c]) peak[c] = peakDb[k]
            if (burstDb != null && burstDb[k] > burstNow[c]) burstNow[c] = burstDb[k]
            floor[c] = noise
        }
    }

    /** A sweep is over: learn, or compare. Returns the transmitters known now (newest first). */
    fun endSweep(): List<HuntEmitter> {
        val now = clock()
        if (learning) {
            for (c in 0 until cells) {
                if (current[c] > baseline[c]) baseline[c] = current[c]
                if (peak[c] > peakBase[c]) peakBase[c] = peak[c]
                if (burstNow[c] > burstBase[c]) burstBase[c] = burstNow[c]
            }
        } else {
            val hot = BooleanArray(cells)
            for (c in 0 until cells) {
                val v = current[c]
                if (v == Float.NEGATIVE_INFINITY) continue
                val base = if (baseline[c] == Float.NEGATIVE_INFINITY) floor[c] else baseline[c]
                hot[c] = v - base >= riseDb && v - floor[c] >= floorDb
                hits[c] = if (hot[c]) hits[c] + 1 else 0
            }
            // Groups of neighbouring hot cells: one transmitter each, at its strongest cell.
            val seen = HashSet<Int>()
            var c = 0
            while (c < cells) {
                if (!hot[c]) { c++; continue }
                var peak = c
                var e = c
                while (e + 1 < cells && hot[e + 1]) { e++; if (current[e] > current[peak]) peak = e }
                if (hits[peak] >= confirmSweeps || (c..e).any { hits[it] >= confirmSweeps }) {
                    // The same transmitter as before if its peak is in the group or next to it.
                    val key = tracked.keys.firstOrNull { it in c - 1..e + 1 } ?: peak
                    val old = tracked.remove(key)
                    val base = if (baseline[peak] == Float.NEGATIVE_INFINITY) floor[peak] else baseline[peak]
                    tracked[peak] = HuntEmitter(
                        startHz + peak * cellHz + cellHz / 2, current[peak], base, old?.firstSeenMs ?: now, now, (old?.sweeps ?: (hits[peak] - 1)) + 1, false,
                    )
                    seen += peak
                }
                c = e + 1
            }
            // Bursts: a peak well over the peaks this cell had, caught once is enough; or a burst level well over the burst
            // levels it had (then that is what the rise is told against).
            val burst = BooleanArray(cells)
            val byLevel = BooleanArray(cells)
            for (c in 0 until cells) {
                if (floor[c] == Float.NEGATIVE_INFINITY) continue
                val v = peak[c]
                if (v != Float.NEGATIVE_INFINITY) {
                    val base = if (peakBase[c] == Float.NEGATIVE_INFINITY) floor[c] + NOISE_PEAK_DB else peakBase[c]
                    burst[c] = v - base >= riseDb && v - floor[c] >= floorDb
                }
                val b = burstNow[c]
                // Not when the mean is up as well: a steady carrier lifts its mean and its burst level alike, and is
                // told by the carrier test (in confirmSweeps sweeps), not flagged as a burst in the first.
                if (!burst[c] && !hot[c] && v != Float.NEGATIVE_INFINITY && b != Float.NEGATIVE_INFINITY) {
                    val base = if (burstBase[c] == Float.NEGATIVE_INFINITY) floor[c] + NOISE_BURST_DB else burstBase[c]
                    byLevel[c] = b - base >= riseDb && b - floor[c] >= floorDb
                    burst[c] = byLevel[c]
                }
            }
            c = 0
            while (c < cells) {
                if (!burst[c]) { c++; continue }
                var top = c
                var e = c
                while (e + 1 < cells && burst[e + 1]) { e++; if (peak[e] > peak[top]) top = e }
                // Already a carrier found in this sweep: nothing more to say.
                if ((c - 1..e + 1).none { it in seen }) {
                    val key = tracked.keys.firstOrNull { it in c - 1..e + 1 } ?: top
                    val old = tracked.remove(key)
                    val level: Float
                    val base: Float
                    if (byLevel[top]) {
                        level = burstNow[top]
                        base = if (burstBase[top] == Float.NEGATIVE_INFINITY) floor[top] + NOISE_BURST_DB else burstBase[top]
                    } else {
                        level = peak[top]
                        base = if (peakBase[top] == Float.NEGATIVE_INFINITY) floor[top] + NOISE_PEAK_DB else peakBase[top]
                    }
                    tracked[top] = if (old != null && !old.bursty) {
                        old.copy(lastSeenMs = now, gone = false, bursts = old.bursts + 1)
                    } else {
                        HuntEmitter(
                            startHz + top * cellHz + cellHz / 2, level, base, old?.firstSeenMs ?: now, now, old?.sweeps ?: 0, false,
                            bursty = true, bursts = (old?.bursts ?: 0) + 1,
                        )
                    }
                    seen += top
                }
                c = e + 1
            }
            for ((k, v) in tracked.entries.toList()) if (k !in seen && !v.gone) tracked[k] = v.copy(gone = true)
        }
        sweepsDone++
        current.fill(Float.NEGATIVE_INFINITY)
        peak.fill(Float.NEGATIVE_INFINITY)
        burstNow.fill(Float.NEGATIVE_INFINITY)
        return emitters()
    }

    fun emitters(): List<HuntEmitter> = tracked.values.sortedWith(compareBy<HuntEmitter> { it.gone }.thenByDescending { it.firstSeenMs }.thenByDescending { it.riseDb })

    /** Learn the band again (after moving, or to accept what is on the air now). */
    fun relearn() {
        baseline.fill(Float.NEGATIVE_INFINITY)
        peakBase.fill(Float.NEGATIVE_INFINITY)
        burstBase.fill(Float.NEGATIVE_INFINITY)
        hits.fill(0)
        tracked.clear()
        sweepsDone = 0
    }

    companion object {
        /**
         * How far noise's own peak over a step stands above its mean (the highest of a few hundred FFTs of each bin),
         * for cells whose peaks were not learnt.
         */
        const val NOISE_PEAK_DB = 9f

        /** The same for the burst level: [BURST_FRAMES] FFTs averaged, noise peaks some 5 dB over its mean. */
        const val NOISE_BURST_DB = 5f

        /** FFTs in a row averaged for the burst level. */
        const val BURST_FRAMES = 4

        /** Power per bin, dB, of the FFTs of [fft]'s size over 8-bit I/Q, averaged, shifted so the centre is in the middle. */
        fun spectrum(buf: ByteArray, len: Int, fft: Fft, out: FloatArray): Int = spectra(buf, len, fft, out, null, 2 * fft.n)

        /**
         * The mean power per bin, dB, into [mean], and the highest over the FFTs, into [peak], of FFTs taken every
         * [stride] bytes over 8-bit I/Q (a burst a few FFTs long between two of them is missed), shifted so the centre is
         * in the middle; and into [burst], the burst level: the highest mean of [BURST_FRAMES] FFTs in a row (a burst
         * that long stands as high there, noise much less). Returns how many FFTs were taken.
         */
        fun spectra(buf: ByteArray, len: Int, fft: Fft, mean: FloatArray, peak: FloatArray?, stride: Int, burst: FloatArray? = null): Int {
            val n = fft.n
            val re = FloatArray(n)
            val im = FloatArray(n)
            val acc = DoubleArray(n)
            val top = FloatArray(n)
            var frames = 0
            var off = 0
            val win = FloatArray(n) { (0.5 - 0.5 * kotlin.math.cos(2 * Math.PI * it / n)).toFloat() }
            val step = maxOf(stride, 2 * n)
            // The last BURST_FRAMES FFTs' power per bin, and their sum.
            val ring = if (burst != null) Array(BURST_FRAMES) { FloatArray(n) } else null
            val run = if (burst != null) DoubleArray(n) else null
            val runTop = if (burst != null) DoubleArray(n) else null
            while (off + 2 * n <= len) {
                for (k in 0 until n) { re[k] = buf[off + 2 * k] / 128f * win[k]; im[k] = buf[off + 2 * k + 1] / 128f * win[k] }
                fft.forward(re, im)
                for (k in 0 until n) {
                    val p = re[k] * re[k] + im[k] * im[k]
                    acc[k] += p.toDouble()
                    if (p > top[k]) top[k] = p
                }
                if (ring != null && run != null && runTop != null) {
                    val slot = ring[frames % BURST_FRAMES]
                    for (k in 0 until n) {
                        val p = re[k] * re[k] + im[k] * im[k]
                        run[k] += p - slot[k]
                        slot[k] = p
                        if (frames >= BURST_FRAMES - 1 && run[k] > runTop[k]) runTop[k] = run[k]
                    }
                }
                frames++
                off += step
            }
            if (frames == 0) return 0
            for (k in 0 until n) {
                mean[(k + n / 2) % n] = (10 * log10(acc[k] / frames / (n * n) + 1e-14)).toFloat()
                if (peak != null) peak[(k + n / 2) % n] = (10 * log10(top[k].toDouble() / (n * n) + 1e-14)).toFloat()
                if (burst != null && runTop != null) {
                    // Fewer FFTs than that: their mean.
                    val v = if (frames >= BURST_FRAMES) runTop[k] / BURST_FRAMES else acc[k] / frames
                    burst[(k + n / 2) % n] = (10 * log10(maxOf(0.0, v) / (n * n) + 1e-14)).toFloat()
                }
            }
            return frames
        }
    }
}
