package com.allnetworktools.data.sdr

import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.log10

/** A peak of a wide sweep: its frequency and level. */
data class SweepPeak(val hz: Long, val db: Float)

/**
 * The spectrum of a HackRF hardware sweep (as hackrf_sweep, and Mayhem's Looking Glass): 16 KiB blocks, each headed
 * by the step's frequency f; FFTs of the block's samples, of which the two clean quarters are kept: f…f+5 MHz and
 * f+10…f+15 MHz (the radio sits at f+7.5 MHz, its DC spike and band edges left out). A sweep is complete when the
 * first step comes round again.
 */
class SweepSpectrum(val startMhz: Int, val stopMhz: Int, private val fftN: Int = 256, private val ffts: Int = 4) {
    val startHz: Long = startMhz * 1_000_000L
    val stopHz: Long = stopMhz * 1_000_000L
    val binHz: Double = HackRf.SWEEP_STEP_HZ.toDouble() / fftN
    val bins: Int = ((stopHz - startHz) / binHz).toInt()
    private val power = FloatArray(bins) { Float.NaN }
    private val fft = Fft(fftN)
    private val re = FloatArray(fftN); private val im = FloatArray(fftN)
    private val acc = DoubleArray(fftN)
    private val win = FloatArray(fftN) { (0.5 - 0.5 * cos(2 * PI * it / (fftN - 1))).toFloat() }
    private val gain = win.sumOf { it.toDouble() }.let { it * it }
    private var started = false
    var sweeps = 0
        private set

    /** Blocks of the sweep, as they come; [onSweep] gets each complete one (dB per bin, low to high). */
    fun feed(buf: ByteArray, len: Int, onSweep: (FloatArray) -> Unit) {
        var off = 0
        while (off + HackRf.SWEEP_BLOCK <= len) {
            block(buf, off, onSweep)
            off += HackRf.SWEEP_BLOCK
        }
    }

    private fun block(b: ByteArray, at: Int, onSweep: (FloatArray) -> Unit) {
        if (b[at] != 0x7F.toByte() || b[at + 1] != 0x7F.toByte()) return
        var f = 0L
        for (k in 7 downTo 0) f = (f shl 8) or (b[at + 2 + k].toLong() and 0xFF)
        if (f == startHz) {
            if (started) { sweeps++; onSweep(power.copyOf()) }
            started = true
        }
        if (!started || f < startHz || f >= stopHz) return
        acc.fill(0.0)
        // The last samples of the block: the furthest from the retune.
        val samples = (HackRf.SWEEP_BLOCK - 16) / 2
        val first = at + HackRf.SWEEP_BLOCK - 2 * fftN * ffts
        if (fftN * ffts > samples) return
        for (t in 0 until ffts) {
            val o = first + 2 * fftN * t
            for (k in 0 until fftN) { re[k] = b[o + 2 * k] / 128f * win[k]; im[k] = b[o + 2 * k + 1] / 128f * win[k] }
            fft.forward(re, im)
            for (k in 0 until fftN) acc[k] += (re[k] * re[k] + im[k] * im[k]).toDouble()
        }
        val q = fftN / 4
        // f…f+5 MHz: bins 1 + 5N/8 on; f+10…f+15 MHz: bins 1 + N/8 on.
        put(f, 1 + 5 * fftN / 8, q)
        put(f + HackRf.SWEEP_STEP_HZ / 2, 1 + fftN / 8, q)
    }

    private fun put(fromHz: Long, bin: Int, n: Int) {
        val base = ((fromHz - startHz) / binHz).toInt()
        for (i in 0 until n) {
            val j = base + i
            if (j in 0 until bins) power[j] = (10 * log10(acc[bin + i] / ffts / gain + 1e-14)).toFloat()
        }
    }

    /** The frequency of bin [i]. */
    fun hzOf(i: Int): Long = startHz + ((i + 0.5) * binHz).toLong()

    companion object {
        /** The ranges as the firmware wants them: whole MHz, each a multiple of 20 MHz long, at most 6 GHz. */
        fun plan(loMhz: Int, hiMhz: Int): Pair<Int, Int> {
            val lo = loMhz.coerceIn(0, 5_980)
            val steps = 1 + (maxOf(hiMhz, lo + 1) - lo - 1) / (HackRf.SWEEP_STEP_HZ / 1_000_000)
            return lo to minOf(7_250, lo + steps * (HackRf.SWEEP_STEP_HZ / 1_000_000))
        }

        /**
         * The part of [loMhz]..[hiMhz] the HackRF reaches behind a converter that adds [converterHz], in real MHz; null when it is all
         * out of its 0 to 6 GHz.
         */
        fun reach(loMhz: Int, hiMhz: Int, converterHz: Long): Pair<Int, Int>? {
            val shift = converterHz / 1e6
            val lo = maxOf(loMhz, ceil(-shift).toInt())
            val hi = minOf(hiMhz, floor(6_000 - shift).toInt())
            return if (hi > lo) lo to hi else null
        }

        /** What the firmware sweeps for that: the range as the radio sees it, the converter's offset added ([plan]). */
        fun hardwarePlan(loMhz: Int, hiMhz: Int, converterHz: Long): Pair<Int, Int> =
            plan(floor(loMhz + converterHz / 1e6).toInt(), ceil(hiMhz + converterHz / 1e6).toInt())

        /** [db] shrunk to [n] points, each the strongest of its bins (a narrow carrier is not averaged away). */
        fun shrink(db: FloatArray, n: Int): FloatArray = FloatArray(n) { p ->
            val a = (p.toLong() * db.size / n).toInt(); val b = maxOf(a + 1, ((p + 1).toLong() * db.size / n).toInt())
            var m = Float.NEGATIVE_INFINITY
            for (i in a until minOf(b, db.size)) if (!db[i].isNaN() && db[i] > m) m = db[i]
            if (m == Float.NEGATIVE_INFINITY) -120f else m
        }

        /** The strongest peaks, [minDb] over the median, at least [apartHz] apart. */
        fun peaks(db: FloatArray, hzOf: (Int) -> Long, minDb: Float = 12f, apartHz: Long = 300_000, max: Int = 8): List<SweepPeak> {
            val v = db.filter { !it.isNaN() }.sorted()
            if (v.isEmpty()) return emptyList()
            val floor = v[v.size / 2]
            val cand = (1 until db.size - 1).filter { i -> !db[i].isNaN() && db[i] > floor + minDb && db[i] >= (db[i - 1].takeIf { !it.isNaN() } ?: -200f) && db[i] >= (db[i + 1].takeIf { !it.isNaN() } ?: -200f) }
                .sortedByDescending { db[it] }
            val out = ArrayList<SweepPeak>()
            for (i in cand) {
                val hz = hzOf(i)
                if (out.none { kotlin.math.abs(it.hz - hz) < apartHz }) out += SweepPeak(hz, db[i])
                if (out.size == max) break
            }
            return out
        }

        /** Blocks of a sweep over [startMhz]…[stopMhz] with tones (Hz to amplitude), as the firmware sends them (for the tests). */
        fun blocks(startMhz: Int, stopMhz: Int, tones: Map<Long, Double>, sweeps: Int, noise: Double = 1.0, seed: Long = 1): ByteArray {
            val out = java.io.ByteArrayOutputStream()
            val rnd = java.util.Random(seed)
            val step = HackRf.SWEEP_STEP_HZ.toLong()
            repeat(sweeps + 1) {
                var f = startMhz * 1_000_000L
                var odd = true
                while (true) {
                    val blk = ByteArray(HackRf.SWEEP_BLOCK)
                    blk[0] = 0x7F; blk[1] = 0x7F
                    for (k in 0 until 8) blk[2 + k] = (f shr (8 * k)).toByte()
                    val lo = f + HackRf.SWEEP_OFFSET_HZ
                    for (n in 5 until HackRf.SWEEP_BLOCK / 2) {
                        var i = noise * rnd.nextGaussian(); var q = noise * rnd.nextGaussian()
                        for ((hz, a) in tones) { if (kotlin.math.abs(hz - lo) > 7_500_000) continue; val w = 2 * PI * (hz - lo) / step * n; i += a * cos(w); q += a * kotlin.math.sin(w) }
                        blk[2 * n] = i.toInt().coerceIn(-127, 127).toByte(); blk[2 * n + 1] = q.toInt().coerceIn(-127, 127).toByte()
                    }
                    out.write(blk)
                    if (!odd && f + step >= stopMhz * 1_000_000L) break
                    f += if (odd) step / 4 else 3 * step / 4
                    odd = !odd
                }
            }
            return out.toByteArray()
        }
    }
}
