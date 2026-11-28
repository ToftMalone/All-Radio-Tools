package com.allnetworktools.data.sdr

import kotlin.math.log10

/** A transmitter that was not there when the band was learnt, and stayed on the air. */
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
 * Finds new continuous transmitters across a sweep, as a bug or tracker search does: the first [learnSweeps] sweeps
 * learn what every 25 kHz cell holds (its highest level); afterwards a cell [riseDb] above what it held and
 * [floorDb] above the noise of its step, in [confirmSweeps] sweeps in a row, is a new carrier. Neighbouring cells are
 * one transmitter, reported at its peak. Bursts that come and go between sweeps are not flagged.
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
    private val floor = FloatArray(cells) { Float.NEGATIVE_INFINITY }
    private val hits = IntArray(cells)
    private val tracked = LinkedHashMap<Int, HuntEmitter>()

    var sweepsDone = 0; private set
    val learning: Boolean get() = sweepsDone < learnSweeps

    fun cellOf(hz: Long): Int = ((hz - startHz) / cellHz).toInt()

    /**
     * One tuning step measured: [powerDb] per FFT bin, low to high, centred on [centerHz], [binHz] apart. The DC bin
     * and the edges outside [usableHz] are skipped.
     */
    fun step(centerHz: Long, binHz: Double, powerDb: FloatArray, usableHz: Long) {
        val n = powerDb.size
        val sorted = powerDb.copyOf().also { it.sort() }
        val noise = sorted[n / 2]
        for (k in 0 until n) {
            if (k in n / 2 - 1..n / 2 + 1) continue
            val off = (k - n / 2) * binHz
            if (kotlin.math.abs(off) > usableHz / 2) continue
            val hz = centerHz + off.toLong()
            if (hz < startHz || hz > stopHz) continue
            val c = cellOf(hz)
            if (powerDb[k] > current[c]) current[c] = powerDb[k]
            floor[c] = noise
        }
    }

    /** A sweep is over: learn, or compare. Returns the transmitters known now (newest first). */
    fun endSweep(): List<HuntEmitter> {
        val now = clock()
        if (learning) {
            for (c in 0 until cells) if (current[c] > baseline[c]) baseline[c] = current[c]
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
            for ((k, v) in tracked.entries.toList()) if (k !in seen && !v.gone) tracked[k] = v.copy(gone = true)
        }
        sweepsDone++
        current.fill(Float.NEGATIVE_INFINITY)
        return emitters()
    }

    fun emitters(): List<HuntEmitter> = tracked.values.sortedWith(compareBy<HuntEmitter> { it.gone }.thenByDescending { it.firstSeenMs }.thenByDescending { it.riseDb })

    /** Learn the band again (after moving, or to accept what is on the air now). */
    fun relearn() {
        baseline.fill(Float.NEGATIVE_INFINITY)
        hits.fill(0)
        tracked.clear()
        sweepsDone = 0
    }

    companion object {
        /** Power per bin, dB, of [frames] averaged FFTs of [fft]'s size over 8-bit I/Q, shifted so the centre is in the middle. */
        fun spectrum(buf: ByteArray, len: Int, fft: Fft, out: FloatArray): Int {
            val n = fft.n
            val re = FloatArray(n)
            val im = FloatArray(n)
            val acc = DoubleArray(n)
            var frames = 0
            var off = 0
            val win = FloatArray(n) { (0.5 - 0.5 * kotlin.math.cos(2 * Math.PI * it / n)).toFloat() }
            while (off + 2 * n <= len) {
                for (k in 0 until n) { re[k] = buf[off + 2 * k] / 128f * win[k]; im[k] = buf[off + 2 * k + 1] / 128f * win[k] }
                fft.forward(re, im)
                for (k in 0 until n) acc[k] += (re[k] * re[k] + im[k] * im[k]).toDouble()
                frames++
                off += 2 * n
            }
            if (frames == 0) return 0
            for (k in 0 until n) out[(k + n / 2) % n] = (10 * log10(acc[k] / frames / (n * n) + 1e-14)).toFloat()
            return frames
        }
    }
}
