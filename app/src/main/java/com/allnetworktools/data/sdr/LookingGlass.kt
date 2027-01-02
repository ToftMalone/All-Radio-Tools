package com.allnetworktools.data.sdr

import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor

/** A peak of a wide sweep: its frequency and level. */
data class SweepPeak(val hz: Long, val db: Float)

/** What the sweeps since the last look show together: their levels (dB per bin, low to high) and the strongest carriers. */
class SweepLook(val db: FloatArray, val peaks: List<SweepPeak>)

/**
 * The spectrum of a HackRF hardware sweep (as hackrf_sweep, and Mayhem's Looking Glass): 16 KiB blocks, each headed
 * by the step's frequency f; FFTs of the block's samples, of which the two clean quarters are kept: f…f+5 MHz and
 * f+10…f+15 MHz (the radio sits at f+7.5 MHz, its DC spike and band edges left out). A sweep is complete when the
 * first step comes round again.
 *
 * The sweeps between two [look]s are added up, and a carrier is told from the noise by how steady that sum is, not by a
 * fixed height: [LEAST_SIGMAS] over the floor of its own 5 MHz.
 */
class SweepSpectrum(val startMhz: Int, val stopMhz: Int, private val fftN: Int = 1024, ffts: Int = FFTS) {
    val startHz: Long = startMhz * 1_000_000L
    val stopHz: Long = stopMhz * 1_000_000L
    val binHz: Double = HackRf.SWEEP_STEP_HZ.toDouble() / fftN
    val bins: Int = ((stopHz - startHz) / binHz).toInt()
    /** The FFTs of a block, spread over it; fewer when the phone cannot follow ([DrawingPace]). */
    var ffts: Int = ffts.coerceIn(1, (SAMPLES - 2) / fftN)
        set(v) { field = v.coerceIn(1, (SAMPLES - 2) / fftN) }
    private val last = FloatArray(bins) { Float.NaN }
    private val fft = PowerFft(fftN)
    private val re = FloatArray(fftN); private val im = FloatArray(fftN)
    private val acc = FloatArray(fftN)
    private val win = FloatArray(fftN) { (0.5 - 0.5 * cos(2 * PI * it / fftN)).toFloat() / 128f }
    private val gain = win.sumOf { 128.0 * it }.let { it * it }
    /** Where the kept quarters are in [acc]: f…f+5 MHz is from bin 5N/8 on, f+10…f+15 MHz from bin N/8 on. */
    private val lowQuarter = quarter(5 * fftN / 8)
    private val highQuarter = quarter(fftN / 8)
    private var started = false
    var sweeps = 0
        private set

    // Since the last look: the powers added up, the strongest sweep of each bin and of each stretch of WIDE bins (signals too
    // short to last in the sum), and for each piece of 5 MHz (a kept quarter) how many FFTs are in the sum, and the fewest in a sweep.
    private val piece = fftN / 4
    private val sum = FloatArray(bins)
    private val best = FloatArray(bins)
    private val bestWide = FloatArray(bins / HALF_WIDE)
    private val taken = IntArray(bins / piece)
    private val fewest = IntArray(bins / piece)

    private fun quarter(from: Int): IntArray {
        val at = IntArray(fftN)
        for (p in 0 until fftN) at[fft.bin[p]] = p
        return at.copyOfRange(from, from + fftN / 4)
    }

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
            if (started) { sweeps++; onSweep(last.copyOf()) }
            started = true
        }
        if (!started || f < startHz || f >= stopHz) return
        acc.fill(0f)
        // Up to the last sample of the block, the furthest from the retune.
        val count = ffts
        val hop = if (count > 1) minOf((SAMPLES - fftN) / (count - 1), 2 * fftN) else 0
        val first = at + HackRf.SWEEP_BLOCK - 2 * (fftN + (count - 1) * hop)
        for (t in 0 until count) {
            val o = first + 2 * hop * t
            for (k in 0 until fftN) { re[k] = b[o + 2 * k] * win[k]; im[k] = b[o + 2 * k + 1] * win[k] }
            fft.add(re, im, acc)
        }
        put(f, lowQuarter, count)
        put(f + HackRf.SWEEP_STEP_HZ / 2, highQuarter, count)
    }

    private fun put(fromHz: Long, from: IntArray, count: Int) {
        val base = Math.round((fromHz - startHz) / binHz).toInt()
        if (base < 0 || base + piece > bins) return
        val one = (1 / (gain * count)).toFloat()
        var before = 0f
        for (i in 0 until piece step HALF_WIDE) {
            var half = 0f
            for (k in i until i + HALF_WIDE) {
                val j = base + k
                val p = acc[from[k]] * one
                last[j] = decibels(p)
                sum[j] += p * count
                best[j] = maxOf(best[j], p)
                half += p
            }
            // Every stretch of WIDE bins, half over the one before.
            val w = (base + i) / HALF_WIDE
            if (i > 0) bestWide[w] = maxOf(bestWide[w], (before + half) / WIDE)
            before = half
        }
        val s = base / piece
        fewest[s] = if (taken[s] == 0) count else minOf(fewest[s], count)
        taken[s] += count
    }

    /**
     * The sweeps since the last look put together, which starts a new sum. Each bin is the mean of its sweeps, or its strongest
     * one when that one stands out of the noise by itself: a short transmission is not averaged away. The [max] strongest
     * peaks, at least [apartHz] apart, are what passes [LEAST_SIGMAS]: a bin or [WIDE] bins together (FSK, LoRa), in the sum or
     * in one sweep. Null when nothing was swept.
     */
    fun look(hzOf: (Int) -> Long = this::hzOf, apartHz: Long = 300_000, max: Int = 8): SweepLook? {
        val floors = FloatArray(taken.size)
        val sorted = FloatArray(piece)
        for (s in taken.indices) if (taken[s] > 0) {
            for (i in 0 until piece) { sum[s * piece + i] /= taken[s]; sorted[i] = sum[s * piece + i] }
            sorted.sort()
            floors[s] = sorted[piece / 2] / noiseMedian(taken[s].toDouble())
        }
        val swept = floors.filter { it > 0f }.sorted()
        if (swept.isEmpty()) return null
        // A wide signal may fill its whole 5 MHz and pass for its floor: 12 dB over the floor of the range is enough too.
        val strong = swept[swept.size / 2] * STRONG
        val found = ArrayList<Int>()
        val level = FloatArray(bins)
        for (s in taken.indices) if (taken[s] > 0) {
            val n = taken[s].toDouble(); val one = fewest[s].toDouble()
            // Neighbouring bins are not independent under the Hann window: WIDE of them are worth WIDE_LOOKS.
            val need = minOf(strong, floors[s] * noiseTop(n, LEAST_SIGMAS))
            val topOne = noiseTop(one, LEAST_SIGMAS)
            val needWide = minOf(strong, floors[s] * noiseTop(n * WIDE_LOOKS, LEAST_SIGMAS))
            val needOneWide = floors[s] * noiseTop(one * WIDE_LOOKS, LEAST_SIGMAS)
            var wide = 0f
            for (i in 0 until piece) {
                val j = s * piece + i
                wide += sum[j]
                if (i >= WIDE) wide -= sum[j - WIDE]
                if (i >= WIDE - 1) {
                    val mean = wide / WIDE
                    val burst = if (i % HALF_WIDE == HALF_WIDE - 1) bestWide[j / HALF_WIDE] else 0f
                    val v = if (burst > needOneWide) maxOf(burst, mean) else if (mean > needWide) mean else 0f
                    val c = j - WIDE / 2
                    if (v > level[c]) level[c] = v
                }
            }
            for (i in 0 until piece) {
                val j = s * piece + i
                if (standsAlone(best[j], sum[j], fewest[s], taken[s], floors[s], topOne)) sum[j] = best[j]
                if (sum[j] > need && sum[j] > level[j]) level[j] = sum[j]
            }
        }
        for (j in 0 until bins) if (level[j] > 0f && level[j] >= level[maxOf(0, j - 1)] && level[j] >= level[minOf(bins - 1, j + 1)]) found += j
        found.sortByDescending { level[it] }
        val peaks = ArrayList<SweepPeak>()
        val kept = ArrayList<Int>()
        for (j in found) {
            val hz = hzOf(j)
            if (peaks.any { kotlin.math.abs(it.hz - hz) < apartHz } || kept.any { ghost(j, it, level[it] / level[j]) }) continue
            peaks += SweepPeak(hz, decibels(level[j]))
            kept += j
            if (peaks.size == max) break
        }
        for (j in 0 until bins) sum[j] = if (taken[j / piece] > 0) decibels(sum[j]) else Float.NaN
        val db = sum.copyOf()
        sum.fill(0f); best.fill(0f); bestWide.fill(0f); taken.fill(0)
        return SweepLook(db, peaks)
    }

    /**
     * Whether bin [j] is only the radio's own echo of a signal [times] stronger on bin [of]: its image (I and Q are never quite
     * alike) on the other side of where the radio sat, in the other quarter of the same block; or one of its harmonics, when it
     * is so strong that the samples clip. Only at the very places where these fall: elsewhere a weak station beside a strong one is real.
     */
    private fun ghost(j: Int, of: Int, times: Float): Boolean {
        if (times < IMAGE) return false
        val s = j / piece
        // Both as seen from where the radio sat for the block [j] comes from.
        val middle = (s / 4 * 4 + s % 2) * piece + 3 * piece / 2
        val echo = j - middle; val source = of - middle
        if (kotlin.math.abs(echo + source) <= WIDE) return true
        return times > HARMONIC && kotlin.math.abs(source) < fftN / 2 &&
            HARMONICS.any { k -> kotlin.math.abs(Math.floorMod(echo - k * source + fftN / 2, fftN) - fftN / 2) <= HALF_WIDE }
    }

    /** The frequency of bin [i]. */
    fun hzOf(i: Int): Long = startHz + (i * binHz).toLong()

    companion object {
        /** FFTs of 1 024 points for each block of the sweep: what a phone has time for at 20 MS/s. Each doubling wins 1.5 to 2 dB. */
        const val FFTS = 2
        /** The samples of a block behind its header. */
        private const val SAMPLES = (HackRf.SWEEP_BLOCK - 16) / 2
        /** How far over the noise, in its own spread, a peak stands: none on white noise in 800 looks. */
        private const val LEAST_SIGMAS = 6.0
        /** 12 dB. */
        private const val STRONG = 16f
        /** Bins put together for wider signals: 156 kHz. */
        private const val WIDE = 8
        private const val HALF_WIDE = WIDE / 2
        private const val WIDE_LOOKS = 4.2
        /** 25 dB: what the two sides of a direct conversion radio are apart at the least. */
        private const val IMAGE = 316f
        /** 30 dB: what the third harmonic of a carrier 10 % over the samples' range is under it. */
        private const val HARMONIC = 1_000f
        /** Those of a clipped carrier (I and Q clip each on their own: the third falls on the other side), and the second. */
        private val HARMONICS = intArrayOf(-3, 5, 2, -2)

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
            for (i in a until minOf(b, db.size)) { val v = db[i]; if (!v.isNaN()) m = maxOf(m, v) }
            if (m == Float.NEGATIVE_INFINITY) -120f else m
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
                        blk[2 * n] = Math.round(i).toInt().coerceIn(-127, 127).toByte(); blk[2 * n + 1] = Math.round(q).toInt().coerceIn(-127, 127).toByte()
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
