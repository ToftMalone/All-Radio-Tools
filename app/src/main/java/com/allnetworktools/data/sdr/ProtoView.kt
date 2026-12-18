package com.allnetworktools.data.sdr

import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** How a burst's pulses carry bits, as far as their lengths tell. */
enum class PulseCoding(val label: String) {
    /** Pulse width: the high pulses come in two lengths, each bit one high and one low of about the same total. */
    Pwm("PWM"),
    /** Pulse position: the highs all alike, the gaps in two lengths. */
    Ppm("PPM"),
    /** Manchester: every high and low one or two half-bits long. */
    Manchester("Manchester"),
    /** Plain levels: every high and low a whole number of bits. */
    Nrz("NRZ"),
    Unknown("?"),
}

/**
 * One burst of an on-off keyed transmitter (a remote, a doorbell, a sensor): its [pulses] in microseconds, high and
 * low in turn from a high, and what they look like: the coding guessed, the base unit, the bits and how many times the
 * same frame came in the burst.
 */
data class PulseBurst(
    val timeMs: Long,
    val hz: Long,
    val pulses: IntArray,
    val levelDb: Double,
    val coding: PulseCoding,
    val unitUs: Int,
    val bits: String,
    val repeats: Int,
) {
    val durationUs: Int get() = pulses.sum()
    val hex: String get() = bits.chunked(4).joinToString("") { c -> Integer.toHexString(c.padEnd(4, '0').toInt(2)).uppercase() }
    override fun equals(other: Any?) = other is PulseBurst && other.timeMs == timeMs && other.pulses.contentEquals(pulses)
    override fun hashCode() = timeMs.hashCode() * 31 + pulses.contentHashCode()
}

/** Reads a burst's pulses: the coding, the base unit and the bits. */
object PulseAnalysis {
    /** Two lengths (short, long) the durations fall in, when they fall in two well apart; null otherwise. */
    fun twoLengths(d: List<Int>): Pair<Int, Int>? {
        if (d.size < 4) return null
        val s = d.sorted()
        // The widest relative gap between neighbours splits them.
        var cut = -1; var best = 0.0
        for (i in 0 until s.size - 1) { val g = s[i + 1].toDouble() / maxOf(1, s[i]); if (g > best) { best = g; cut = i } }
        if (best < 1.5) return null
        val lo = s.subList(0, cut + 1); val hi = s.subList(cut + 1, s.size)
        // Each group tight: within 35 % of its middle.
        fun tight(g: List<Int>) = g.last() <= g.first() * 1.7
        if (!tight(lo) || !tight(hi)) return null
        return lo[lo.size / 2] to hi[hi.size / 2]
    }

    private fun alike(d: List<Int>): Boolean = d.isNotEmpty() && d.max() <= d.min() * 1.5

    /**
     * The frame without its lead-in and trailing gap: a long sync gap (over 4 times the median) cuts frames, the
     * first complete one is read.
     */
    fun frames(p: IntArray): List<IntArray> {
        if (p.size < 2) return listOf(p)
        val med = p.sorted()[p.size / 2]
        val out = ArrayList<IntArray>()
        var start = 0
        for (i in p.indices) {
            if (i % 2 == 1 && p[i] > 4 * med && i - start >= 8) { out += p.copyOfRange(start, i); start = i + 1 }
        }
        if (p.size - start >= 8) out += p.copyOfRange(start, p.size)
        return out.ifEmpty { listOf(p) }
    }

    fun analyse(p: IntArray): Triple<PulseCoding, Int, String> {
        val fr = frames(p)
        val f = fr.maxBy { it.size }
        val highs = f.indices.filter { it % 2 == 0 }.map { f[it] }
        // The last low of a frame is its trailing gap: not a bit's.
        val lows = f.indices.filter { it % 2 == 1 }.map { f[it] }
        val hl = twoLengths(highs)
        val ll = twoLengths(lows)
        // PWM: two high lengths, each pair high + low about the same.
        if (hl != null && (ll != null || alike(lows))) {
            val periods = (0 until minOf(highs.size, lows.size)).map { highs[it] + lows[it] }
            if (alike(periods)) {
                val cut = (hl.first + hl.second) / 2
                return Triple(PulseCoding.Pwm, hl.first, highs.joinToString("") { if (it > cut) "1" else "0" })
            }
        }
        // PPM: highs alike, two gap lengths.
        if (alike(highs) && ll != null) {
            val cut = (ll.first + ll.second) / 2
            return Triple(PulseCoding.Ppm, highs[highs.size / 2], lows.joinToString("") { if (it > cut) "1" else "0" })
        }
        // Manchester or NRZ: every length a whole number of one unit.
        val all = f.toList()
        val unit = unit(all) ?: return Triple(PulseCoding.Unknown, 0, "")
        val multiples = all.map { (it.toDouble() / unit).roundToInt().coerceAtLeast(1) }
        val fit = all.indices.all { abs(all[it] - multiples[it] * unit) <= unit * 0.35 }
        if (!fit) return Triple(PulseCoding.Unknown, unit, "")
        val levels = StringBuilder()
        multiples.forEachIndexed { i, m -> repeat(m) { levels.append(if (i % 2 == 0) '1' else '0') } }
        if (multiples.all { it <= 2 }) {
            // Half-bits: a pair 10 is a 1 (IEEE 802.3), read from the first full pair.
            val s = levels.toString()
            for (start in 0..1) {
                val b = StringBuilder()
                var ok = true
                var i = start
                while (i + 1 < s.length) { val pair = s.substring(i, i + 2); if (pair == "10") b.append('1') else if (pair == "01") b.append('0') else { ok = false; break }; i += 2 }
                if (ok && b.length >= 4) return Triple(PulseCoding.Manchester, unit * 2, b.toString())
            }
        }
        return Triple(PulseCoding.Nrz, unit, levels.toString())
    }

    /** The shortest length every pulse is close to a whole number of: from the shortest pulses. */
    fun unit(d: List<Int>): Int? {
        if (d.isEmpty()) return null
        val s = d.sorted()
        val shortest = s.subList(0, maxOf(1, s.size / 5))
        val u = shortest[shortest.size / 2]
        return if (u > 0) u else null
    }

    /** How many times the burst's first frame comes in it. */
    fun repeats(p: IntArray): Int {
        val fr = frames(p)
        if (fr.size < 2) return 1
        val ref = analyse(fr[0]).third
        return fr.count { analyse(it).third == ref && ref.isNotEmpty() }.coerceAtLeast(1)
    }
}

/**
 * Pulses of an on-off keyed transmitter from the radio's bytes: 2 MS/s tuned a quarter below, the channel narrowed to
 * 250 kS/s (4 µs a sample), its power over 64 µs against a threshold 4.8 dB over the noise; a burst ends after 20 ms quiet.
 */
class PulseReceiver(private val hz: Long, private val clock: () -> Long = System::currentTimeMillis, private val onBurst: (PulseBurst) -> Unit) {
    private val dec = Decimator(8, 120_000.0 / SAMPLE_RATE, 48)
    private val r = FloatArray(32_768); private val i = FloatArray(r.size)
    private var floor = 1e-6
    private var high = false
    private var run = 0
    private val pulses = ArrayList<Int>()
    private var peak = 0.0
    private var quiet = 0
    private var seen = 0L
    private val smooth = DoubleArray(SMOOTH)
    private var smoothAt = 0
    private var smoothSum = 0.0

    fun feed(buf: ByteArray, len: Int) {
        var off = 0
        while (off < len) {
            val m = minOf(len - off, 2 * 8 * (r.size - 8))
            val n = dec.process(if (off == 0 && m == len) buf else buf.copyOfRange(off, off + m), m, r, i, 0)
            samples(r, i, n)
            off += m
        }
    }

    /** Complex samples at 250 kS/s. */
    fun samples(re: FloatArray, im: FloatArray, n: Int) {
        for (k in 0 until n) {
            // The power over 16 samples (64 µs): noise alone then never crosses the threshold.
            val p1 = (re[k] * re[k] + im[k] * im[k]).toDouble()
            smoothSum += p1 - smooth[smoothAt]; smooth[smoothAt] = p1; smoothAt = (smoothAt + 1) % smooth.size
            val p = maxOf(0.0, smoothSum / smooth.size)
            // The floor: the mean of the first samples, then the mean of the quiet, never while a burst is on.
            if (seen < LEARN) { floor = if (seen == 0L) p + 1e-12 else floor + (p - floor) / (seen + 1); seen++; continue }
            if (pulses.isEmpty() && !high) floor += (p - floor) * 2e-4
            val on = if (high) p > floor * OFF_RATIO else p > floor * ON_RATIO
            if (on != high) {
                if (high || pulses.isNotEmpty()) pulses += (run * US).roundToInt()
                high = on; run = 0
            }
            run++
            if (on) { peak = maxOf(peak, p); quiet = 0 } else if (pulses.isNotEmpty()) {
                quiet++
                if (quiet * US > END_GAP_US) end()
            }
        }
    }

    private fun end() {
        // Drop the trailing gap that is being counted, keep the last high.
        val p = pulses.toIntArray()
        pulses.clear(); quiet = 0; run = 0
        val ratio = peak / floor
        val db = 10 * log10(ratio)
        peak = 0.0
        if (p.size < MIN_PULSES) return
        // The averaged power ramps up and down over SMOOTH samples at each edge: it crosses the on threshold early in the
        // ramp and falls under the off one late, so every high comes out longer by the part of the ramp above both, and
        // every low shorter by as much. Put back from the burst's own level (a strong signal: nearly the whole ramp).
        val stretch = (SMOOTH * US * (1 - (ON_RATIO - 1) / (ratio - 1) - (OFF_RATIO - 1) / (ratio - 1))).coerceAtLeast(0.0).roundToInt()
        if (stretch > 0) for (k in p.indices) p[k] = if (k % 2 == 0) maxOf(US.toInt(), p[k] - stretch) else p[k] + stretch
        val (coding, unit, bits) = PulseAnalysis.analyse(p)
        onBurst(PulseBurst(clock(), hz, p, db, coding, unit, bits, PulseAnalysis.repeats(p)))
    }

    companion object {
        const val SAMPLE_RATE = 2_000_000
        const val US = 4.0
        /** Samples the power is averaged over (64 µs). */
        const val SMOOTH = 16
        /** 4.8 dB over the floor turns the carrier on, 2.6 dB keeps it on: averaged over 64 µs, noise alone never gets there. */
        const val ON_RATIO = 3.0
        const val OFF_RATIO = 1.8
        const val END_GAP_US = 20_000
        const val MIN_PULSES = 12
        /** Samples the floor is first learnt over (4 ms). */
        const val LEARN = 1_000L

        /** Complex 250 kS/s of a burst from its pulses (for the tests). */
        fun burst(pulses: IntArray, amp: Float, leadUs: Int = 30_000): Pair<FloatArray, FloatArray> {
            val total = (leadUs + pulses.sum() + 40_000) / US.toInt()
            val re = FloatArray(total); val im = FloatArray(total)
            var t = leadUs / US.toInt()
            pulses.forEachIndexed { k, d ->
                val n = (d / US).roundToInt()
                if (k % 2 == 0) for (j in 0 until n) if (t + j < total) re[t + j] = amp
                t += n
            }
            return re to im
        }

        fun rms(a: FloatArray) = sqrt(a.sumOf { (it * it).toDouble() } / a.size)
    }
}
