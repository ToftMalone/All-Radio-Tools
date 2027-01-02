package com.allnetworktools.data.sdr

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/*
 * Weak on/off keyed bursts, read as whole messages. Cutting pulses one by one needs each of them well over the noise; here the
 * energies of a burst are compared with every row of pulses a family of devices could have sent, and the likeliest row is
 * found as a whole (a semi-Markov Viterbi search). A sensor that repeats its row is added up over the repeats first.
 */

/** Carrier on for [on] µs, then off for [off]; it may follow a symbol that left the path in the state [from], and leaves it in [to]. */
internal class OokSymbol(val on: Double, val off: Double, val from: Int = 0, val to: Int = 0)

/** One way of keying: its [symbols], and the shortest and longest gap that may end a row after any pulse (none: 0). */
internal class OokFamily(val symbols: List<OokSymbol>, val rowFrom: Double = 0.0, val rowTo: Double = 0.0) {
    val states = symbols.maxOf { max(it.from, it.to) } + 1
    /** The pulse lengths there are. */
    val widths = symbols.map { it.on }.distinct().toDoubleArray()
    val widthOf = IntArray(symbols.size) { s -> widths.indexOfFirst { it == symbols[s].on } }

    /** How many steps of [stepUs] the energy is taken over: the longest window that fits the shortest pulse. */
    fun window(stepUs: Double): Int = (widths.min() * 0.94 / stepUs).let { if (it >= 16) 16 else if (it >= 12) 12 else 8 }

    companion object {
        fun ppm(pulse: Double, short: Double, long: Double, rowFrom: Double, rowTo: Double) = OokFamily(listOf(OokSymbol(pulse, short), OokSymbol(pulse, long)), rowFrom, rowTo)

        /** Two pulse lengths in one period, and [sync] µs on and off before a row. */
        fun pwm(a: Double, b: Double, period: Double, sync: Double = 0.0, rowFrom: Double = 0.0, rowTo: Double = 0.0) =
            OokFamily(listOfNotNull(OokSymbol(a, period - a), OokSymbol(b, period - b), if (sync > 0) OokSymbol(sync, sync) else null), rowFrom, rowTo)

        /** A transition in the middle of every bit: a carrier that rises at a bit's start (state 0) lasts half a bit. */
        fun manchester(half: Double, rowFrom: Double = 0.0, rowTo: Double = 0.0) = OokFamily(
            listOf(
                OokSymbol(half, half, 0, 0), OokSymbol(half, 2 * half, 0, 1), OokSymbol(half, half, 1, 1),
                OokSymbol(2 * half, half, 1, 0), OokSymbol(2 * half, 2 * half, 1, 1),
            ),
            rowFrom, rowTo,
        )

        /** The timings of the on/off keyed devices of [Ism] that send long enough to be heard from afar. */
        val SENSORS = listOf(
            ppm(500.0, 1000.0, 2000.0, 3000.0, 10500.0),
            ppm(500.0, 2000.0, 4000.0, 7000.0, 17000.0),
            ppm(500.0, 2500.0, 5000.0, 8000.0, 12500.0),
            ppm(500.0, 500.0, 1500.0, 2500.0, 5000.0),
            OokFamily(listOf(OokSymbol(275.0, 275.0), OokSymbol(275.0, 1225.0), OokSymbol(275.0, 2675.0)), 8000.0, 12500.0), // Chacon DIO
            pwm(417.0, 208.0, 625.0, 833.0),
            pwm(408.0, 220.0, 620.0, 620.0),
            pwm(500.0, 250.0, 750.0, 750.0),
            pwm(252.0, 612.0, 864.0, 860.0),
            OokFamily(listOf(OokSymbol(500.0, 1000.0), OokSymbol(1500.0, 1000.0))), // Fine Offset
            pwm(464.0, 1392.0, 1856.0, 0.0, 5000.0, 16000.0),
            pwm(420.0, 960.0, 1380.0, 0.0, 5000.0, 12000.0),
            pwm(500.0, 1500.0, 2000.0, 0.0, 5000.0, 12000.0),
            pwm(400.0, 800.0, 1200.0, 0.0, 3000.0, 12000.0),
            pwm(500.0, 1000.0, 1500.0, 0.0, 3000.0, 12000.0),
            manchester(488.0, 5000.0, 14000.0),
        )

        /** Schrader's tyre valves, for a reader of 8 µs steps. */
        val TYRES = listOf(manchester(120.0))
    }
}

/**
 * The likeliest message of a burst: its [pulses] with the family's own lengths, the rows kept one after the other.
 * [margin]: how much likelier than the next best message (a natural logarithm); [ends]: how sure it is that the rows have
 * neither one pulse less nor one more at their start, on the same scale; [repeated]: whether the burst repeated itself, so
 * that the rows are all one, added up; [manchester]: whether its family is that kind of keying.
 */
internal class OokMessage(val pulses: List<IsmPulse>, val margin: Float, val ends: Float, val repeated: Boolean, val manchester: Boolean) {
    companion object {
        /** The [margin] asked where a checksum covers the message: in 1300 weak bursts nothing wrong passed it but models told from others by their length alone. */
        const val LIKELY = 1.5f
        /** The one asked where nothing or next to nothing does. */
        const val SURE = 7f
    }
}

/** A burst's energy over a window of [q] steps from each step on ([x], 1 for noise alone), how likely that makes a carrier ([l]), and how strong one is ([s]). */
internal class OokLook(val q: Int, val x: FloatArray, val l: FloatArray, val s: Float)

/** What the readers of weak on/off keyed bursts share: energies, and the time after which a sender repeats itself. */
internal object OokEnergy {
    fun look(b: NarrowBurst, decimation: Int, q: Int): OokLook {
        val n = b.n
        val x = FloatArray(n)
        val g = decimation / (b.noise * q)
        var ar = 0.0; var ai = 0.0
        // How strong a pulse is, from the mean and the spread of the energy: with the carrier on for a share d of the time,
        // E x = 1 + d s and E x² = 2 + 4 d s + d s².
        var m1 = 0.0; var m2 = 0.0
        for (k in 0 until n + q - 1) {
            if (k < n) { ar += b.re[k]; ai += b.im[k] }
            if (k >= q) { ar -= b.re[k - q]; ai -= b.im[k - q] }
            val t = k - q + 1
            if (t < 0) continue
            val v = (ar * ar + ai * ai) * g
            x[t] = v.toFloat(); m1 += v; m2 += v * v
        }
        m1 /= n; m2 /= n
        val ds = max(1e-3, m1 - 1)
        val s = ((m2 - 2 - 4 * ds) / ds).coerceIn(1.0, 400.0).toFloat()
        return OokLook(q, x, FloatArray(n) { lnI0(2 * sqrt(s * x[it])) - s }, s)
    }

    /** The logarithm of the modified Bessel function I0: how likely an energy is with a carrier of unknown phase. */
    private fun lnI0(y: Float): Float =
        if (y < 2.5f) { val u = y * y / 4; ln(1 + u * (1 + u * (0.25f + u * (0.02778f + u * 0.00174f)))) } else y - 0.5f * ln(2 * PI.toFloat() * y) + 0.125f / y

    /** The time after which [l] repeats itself, in steps of [stepUs]; 0 when it does not. */
    fun period(l: FloatArray, n: Int, stepUs: Double): Double {
        val n4 = n / 4
        val lo = (MIN_ROW_US / (4 * stepUs)).toInt()
        val hi = min((MAX_ROW_US / (4 * stepUs)).toInt(), n4 - lo)
        if (hi <= lo) return 0.0
        var size = 1
        while (size < 2 * n4) size *= 2
        // The autocorrelation, from the power spectrum, in steps four times longer.
        val a = FloatArray(size)
        val b = FloatArray(size)
        var mean = 0f
        for (i in 0 until n4) { a[i] = (l[4 * i] + l[4 * i + 1] + l[4 * i + 2] + l[4 * i + 3]) / 4; mean += a[i] }
        mean /= n4
        var e = 0.0
        for (i in 0 until n4) { a[i] -= mean; e += a[i] * a[i] }
        if (e <= 0) return 0.0
        val fft = Fft(size)
        fft.forward(a, b)
        for (k in 0 until size) { a[k] = a[k] * a[k] + b[k] * b[k]; b[k] = 0f }
        fft.forward(a, b)
        // Every multiple of the row's length adds its share, where noise alone gives a spread of sd·√(pairs). The period is the one
        // whose multiples agree best on average (a bit's length repeats itself too, but less), in quarters of a step: the repeats of a
        // long burst would slide away otherwise.
        val sd = e / n4
        val each = FloatArray(4 * hi)
        var best = 0f; var at = 0
        for (d4 in 4 * lo until 4 * hi) {
            val d = d4 / 4.0
            var s = 0.0; var pairs = 0.0; var k = 1
            while (true) { val m = (k * d).roundToInt(); if (m >= n4 - lo) break; s += a[m] / size; pairs += n4 - m; k++ }
            if (pairs == 0.0) break
            if (s / (sd * sqrt(pairs)) <= PERIOD_MIN) continue
            each[d4] = (s / pairs - 2.5 * sd / sqrt(pairs)).toFloat()
            if (each[d4] > best) { best = each[d4]; at = d4 }
        }
        if (at == 0) return 0.0
        // Twice the period agrees as well: the shortest that does.
        for (m in 6 downTo 2) {
            if (at < m * 4 * lo) continue
            var p = 0
            for (d in max(4 * lo, at / m - 4)..min(4 * hi - 1, at / m + 4)) if (each[d] > 0.8f * best && (p == 0 || each[d] > each[p])) p = d
            if (p > 0) { at = p; break }
        }
        // To a quarter of a step, from all the multiples (a quarter of a long step is one of ours).
        var exact = at.toDouble(); var top = Double.NEGATIVE_INFINITY
        for (q in -8..8) {
            val p = at + q / 4.0
            var s = 0.0; var m = 1
            while (m * p < n - 4 * lo) {
                val o = (m * p).roundToInt()
                var v = 0f
                for (i in 0 until n - o step 3) v += (l[i] - mean) * (l[i + o] - mean)
                s += v; m++
            }
            if (s > top) { top = s; exact = p }
        }
        return exact
    }

    /** The turns of [period] steps that look like the others: where the sender spoke. */
    fun alike(l: FloatArray, n: Int, period: Double): List<Int> {
        val w = period.roundToInt()
        val turns = ceil(n / period).toInt()
        val one = FloatArray(w)
        for (r in 0 until turns) { val o = (r * period).roundToInt(); for (i in 0 until min(w, n - o)) one[i] += l[o + i] }
        val mean = one.average().toFloat()
        val alike = FloatArray(turns) { r ->
            val o = (r * period).roundToInt()
            var s = 0f
            for (i in 0 until min(w, n - o)) { val x = l[o + i] - mean / turns; s += x * (one[i] - mean - x) }
            s
        }
        val top = alike.sortedDescending()[(turns - 1) / 3]
        return alike.indices.filter { alike[it] > 0.3f * top }
    }

    /** The rows looked for: the longest is that of Oregon Scientific v2.1, 199 ms with its gap, on a slow clock. */
    private const val MIN_ROW_US = 15_000.0
    private const val MAX_ROW_US = 215_000.0
    /** How many times over its own spread the correlation of a repeated row must stand. */
    private const val PERIOD_MIN = 7.0
}

/**
 * Reads [NarrowBurst]s of one sample every [stepUs], each from [decimation] received ones, as messages of [families].
 * [repeats]: whether they may come as equal rows to add up; [sameUs]: how far a pulse may move without being another message.
 * Not for two threads at once.
 */
internal class OokWeak(
    private val stepUs: Double,
    private val decimation: Int,
    private val families: List<OokFamily>,
    private val repeats: Boolean = true,
    sameUs: Double = 128.0,
) {
    private val sameAt = (sameUs / stepUs).toInt()

    fun read(b: NarrowBurst): OokMessage? {
        val looks = families.map { it.window(stepUs) }.distinct().associateWith { OokEnergy.look(b, decimation, it) }
        val l8 = looks[8] ?: OokEnergy.look(b, decimation, 8)
        val period = if (repeats) OokEnergy.period(l8.l, b.n, stepUs) else 0.0
        return (if (period > 0) repeated(looks, l8, b.n, period) else null) ?: once(looks, l8, b.n)
    }

    /** One row, or rows that differ: the best path through the burst as it came. */
    private fun once(looks: Map<Int, OokLook>, l8: OokLook, n: Int): OokMessage? {
        // The family is chosen on the loudest stretch.
        val cut = min(n, LONGEST_LOOK)
        var from = 0
        if (n > cut) {
            var e = 0.0; var top = Double.NEGATIVE_INFINITY
            for (i in 0 until n) {
                e += l8.l[i]
                if (i >= cut) e -= l8.l[i - cut]
                if (i >= cut - 1 && e > top) { top = e; from = i - cut + 1 }
            }
        }
        var p = search(looks.mapValues { it.value.l.copyOfRange(from, from + cut) }, cut) ?: return null
        val look = looks.getValue(p.q)
        if (cut < n) p = best(look.l, n, p.q, p.family, p.clock) ?: return null
        // Rows, without those where nothing was sent after all.
        val rows = ArrayList<IntRange>()
        var a = 0
        for (i in p.at.indices) if (i == p.at.lastIndex || p.symbol[i] < 0) { rows += a..i; a = i + 1 }
        val own = rows.map { r -> var v = 0f; for (i in r) v += pulse(look.l, n, look.q, p.at[i], steps(p, i)); v }
        val usual = rows.indices.map { own[it] / rows[it].count() }.sorted().let { it[it.size * 3 / 4] }
        val kept = rows.indices.filter { own[it] > 0 && own[it] >= HEARD * usual * rows[it].count() }
        val train = ArrayList<IsmPulse>()
        val rest = Rest()
        var score = 0f
        var ends = Float.MAX_VALUE
        for (j in kept) {
            score += own[j]
            ends = min(ends, ends(look.l, n, p, rows[j].first))
            for (i in rows[j]) {
                val gap = if (p.symbol[i] >= 0) p.family.symbols[p.symbol[i]].off else if (i < p.at.lastIndex) (p.at[i + 1] - p.at[i]) * stepUs / p.clock - p.on[i] else END_GAP
                train += IsmPulse(p.on[i].toFloat(), gap.toFloat())
                rest.add(look, n, p.at[i], steps(p, i), if (i < rows[j].last) p.at[i + 1] else -1)
            }
        }
        if (score < MIN_SCORE || !rest.quiet()) return null
        train[train.lastIndex] = IsmPulse(train.last().pulseUs, END_GAP.toFloat())
        return OokMessage(train, margin(p, n, 0, n), ends, false, p.family.states > 1)
    }

    /** The length of the path's [i]-th pulse, in steps of the sender's clock. */
    private fun steps(p: Path, i: Int) = p.on[i] * p.clock / stepUs

    /** What [l] gives a pulse of [w] steps at [u]: the sum over the places of the window in it, as if each part of the pulse counted once. */
    private fun pulse(l: FloatArray, n: Int, q: Int, u: Int, w: Double): Float {
        val places = max(1, w.roundToInt() - q + 1)
        var a = 0f
        for (i in max(0, u) until min(n, u + places)) a += l[i]
        return a * (w / q / places).toFloat()
    }

    /** How sure the row that begins with the pulse [a] of [p] begins there: the smaller of what that pulse gives and what one before it would cost. */
    private fun ends(l: FloatArray, n: Int, p: Path, a: Int): Float {
        var before = Float.NEGATIVE_INFINITY
        for (s in p.family.symbols) {
            val u = p.at[a] - ((s.on + s.off) * p.clock / stepUs).roundToInt()
            for (o in -2..2) before = max(before, pulse(l, n, p.q, u + o, s.on * p.clock / stepUs))
        }
        return min(pulse(l, n, p.q, p.at[a], steps(p, a)) - PULSE_COST, PULSE_COST - before)
    }

    /**
     * The mean energy in the pulses and in the gaps between them. A message leaves the gaps empty; that of another make,
     * forced into this family's lengths, often leaves more than a seventh there.
     */
    private class Rest {
        private var on = 0.0; private var onN = 0; private var off = 0.0; private var offN = 0
        fun add(k: OokLook, n: Int, u: Int, w: Double, next: Int) {
            val e = u + w.roundToInt()
            var i = max(0, u)
            while (i + k.q <= min(n, e)) { on += k.x[i]; onN++; i += k.q }
            if (next < 0) return
            // Not right behind the pulse when the gap has room: it may last a little longer than its family's.
            i = max(0, e + ((next - e - k.q) / 2).coerceIn(0, 4))
            while (i + k.q <= min(n, next)) { off += k.x[i]; offN++; i += k.q }
        }
        fun quiet() = off / max(1, offN) - 1 <= 0.15 * (on / max(1, onN) - 1) + 3 / sqrt(max(1, offN).toDouble())
    }

    // ---------------------------------------------------------------- a sender that repeats itself

    /** The burst's turns of [period] steps added up, a row read in the sum. */
    private fun repeated(looks: Map<Int, OokLook>, l8: OokLook, n: Int, period: Double): OokMessage? {
        val w = period.roundToInt()
        val heard = OokEnergy.alike(l8.l, n, period)
        if (heard.size < 2) return null
        val first = search(looks.mapValues { (_, k) -> sum(k.l, n, w, heard.map { (it * period).roundToInt() }) }, 3 * w, 2 * w) ?: return null
        val look = looks.getValue(first.q)
        val a0 = rowStart(first, w)
        if (a0 < 0) return null
        // The turns again, each from just before the row's start now that it is known, and only those where it is heard: what came
        // before the first row and after the last one is out of the sum.
        val lead = min(64, (first.family.rowFrom * first.clock / stepUs / 2).toInt())
        val b0 = first.at.indexOfFirst { it >= first.at[a0] + w - 3 }.let { if (it < 0) first.at.size else it }
        val turns = turns(look, n, period, first, a0 until b0)
        if (turns.size < 2) return null
        val sum = sum(look.l, n, w, turns.map { it - lead })
        val p = best(sum, 3 * w, first.q, first.family, first.clock) ?: return null
        val a = rowStart(p, w)
        if (a < 0) return null
        var b = a
        while (b < p.at.size && p.at[b] < p.at[a] + w - 3) b++
        if (b - a < 8 || b >= p.at.size) return null
        // Where the row begins in the burst: the turn's start, less the lead, and its place in the sum.
        val shift = (p.at[a] % w - lead).let { if (it > w / 2) it - w else it }
        val train = ArrayList<IsmPulse>()
        val rest = Rest()
        var score = 0f
        for (t in turns) for (i in a until b) {
            val u = t + shift + p.at[i] - p.at[a]
            score += pulse(look.l, n, look.q, u, steps(p, i))
            train += IsmPulse(p.on[i].toFloat(), (if (p.symbol[i] >= 0) p.family.symbols[p.symbol[i]].off else (p.at[i + 1] - p.at[i]) * stepUs / p.clock - p.on[i]).toFloat())
            rest.add(look, n, u, steps(p, i), if (p.symbol[i] >= 0) u + p.at[i + 1] - p.at[i] else -1)
        }
        if (score < MIN_SCORE || !rest.quiet()) return null
        train[train.lastIndex] = IsmPulse(train.last().pulseUs, END_GAP.toFloat())
        return OokMessage(train, margin(p, 3 * w, p.at[a], p.at[a] + w), ends(sum, 3 * w, p, a), true, p.family.states > 1)
    }

    /** The turns from [starts] on, [w] steps each, added up, and three of this sum in a row. */
    private fun sum(l: FloatArray, n: Int, w: Int, starts: List<Int>): FloatArray {
        val one = FloatArray(w)
        for (o in starts) for (i in max(0, -o) until min(w, n - o)) one[i] += l[o + i]
        return FloatArray(3 * w) { one[it % w] }
    }

    /** The first pulse of a row in the second of three turns, or any pulse there when rows follow each other without a gap. */
    private fun rowStart(p: Path, w: Int): Int {
        val a = p.at.indexOfFirst { it >= w / 2 }
        if (a < 0) return -1
        for (i in max(1, a) until p.at.size) { if (p.at[i] >= w / 2 + w) break; if (p.symbol[i - 1] < 0) return i }
        return a
    }

    /** Where the turns start in which the [row] of [p] is heard, each by itself. */
    private fun turns(look: OokLook, n: Int, period: Double, p: Path, row: IntRange): List<Int> {
        val w = period.roundToInt()
        val at = ArrayList<Int>()
        val own = ArrayList<Float>()
        var r = -2
        while (true) {
            val o = p.at[row.first] + (r++ * period).roundToInt()
            if (o >= n - w / 8) break
            if (o + w < 0) continue
            var v = 0f
            for (i in row) { val u = o + p.at[i] - p.at[row.first]; if (u in 0 until n) v += pulse(look.l, n, look.q, u, steps(p, i)) }
            at += o; own += v
        }
        if (at.isEmpty()) return at
        val usual = own.sorted()[own.size * 3 / 4]
        return at.filterIndexed { i, _ -> own[i] > 0 && own[i] >= HEARD * usual }
    }

    // ---------------------------------------------------------------- the best path

    /** Pulses [at] (steps) for [on] µs, each with the [symbol] of [family] it belongs to (-1: the last of a row), on a clock [clock] times slower. */
    private class Path(val score: Float, val at: IntArray, val symbol: IntArray, val on: DoubleArray, val costs: Costs) {
        val family get() = costs.f
        val clock get() = costs.clock
        val q get() = costs.q
    }

    /** What every pulse of a family gives at every step of [y], and its symbols' lengths in steps. */
    private inner class Costs(y: FloatArray, n: Int, val q: Int, val f: OokFamily, val clock: Double) {
        private val sums = DoubleArray(n + 1).also { c -> for (i in 0 until n) c[i + 1] = c[i] + y[i] }
        val pulse = Array(f.widths.size) { i ->
            val w = f.widths[i] * clock / stepUs
            val places = max(1, w.roundToInt() - q + 1)
            val g = (w / q / places).toFloat()
            FloatArray(n) { u -> if (u + places <= n) ((sums[u + places] - sums[u]) * g).toFloat() - PULSE_COST else NEVER }
        }
        val length = IntArray(f.symbols.size) { ((f.symbols[it].on + f.symbols[it].off) * clock / stepUs).roundToInt() }
        /** How far a symbol may be off: 1.5 %. */
        val slack = IntArray(f.symbols.size) { max(1, (length[it] * 0.015).roundToInt()) }
        /** The best pulse of any length, as the last of a row. */
        val last = FloatArray(n) { u -> var v = NEVER; for (p in pulse) v = max(v, p[u]); v }
        val rowFrom = ((f.widths.min() + f.rowFrom) * clock / stepUs).roundToInt()
        val rowTo = ((f.widths.max() + f.rowTo) * clock / stepUs).roundToInt()
        fun lastWidth(u: Int) = pulse.indices.maxBy { pulse[it][u] }
    }

    /** The family and the clock that explain [y] (by window) best, and the path: all of them by a quick look at the first [n2] steps, three in full. */
    private fun search(y: Map<Int, FloatArray>, n: Int, n2: Int = n): Path? {
        val half = y.mapValues { (_, v) -> FloatArray(n2 / 2) { (v[2 * it] + v[2 * it + 1]) / 2 } }
        val all = ArrayList<Triple<OokFamily, Double, Float>>()
        for (f in families) for (k in CLOCKS) { val q = f.window(stepUs); all += Triple(f, k, quick(half.getValue(q), n2 / 2, q / 2, f, k)) }
        all.sortByDescending { it.third }
        var top: Path? = null
        for ((f, k) in all.take(3)) { val q = f.window(stepUs); val p = best(y.getValue(q), n, q, f, k) ?: continue; if (top == null || p.score > top.score) top = p }
        // A sender half way between two of the clocks runs away from both over a row: 1 % either side.
        val p = top ?: return null
        for (d in FINER) { val x = best(y.getValue(p.q), n, p.q, p.family, p.clock * d) ?: continue; if (x.score > top!!.score) top = x }
        return top
    }

    private val sums = DoubleArray(MAX_QUICK + 1)
    private val pulses = Array(families.maxOf { it.widths.size }) { FloatArray(MAX_QUICK) }
    private val upTo = Array(2) { FloatArray(MAX_QUICK) }
    private val key = FloatArray(MAX_QUICK)
    private val queue = IntArray(MAX_QUICK)

    /** The score of the best path alone, in steps twice as long. */
    private fun quick(y: FloatArray, n: Int, q: Int, f: OokFamily, clock: Double): Float {
        val step = 2 * stepUs
        sums[0] = 0.0
        for (i in 0 until n) sums[i + 1] = sums[i] + y[i]
        for (j in f.widths.indices) {
            val w = f.widths[j] * clock / step
            val places = max(1, w.roundToInt() - q + 1)
            val g = (w / q / places).toFloat()
            for (u in 0 until n) pulses[j][u] = if (u + places <= n) ((sums[u + places] - sums[u]) * g).toFloat() - PULSE_COST else NEVER
        }
        val length = IntArray(f.symbols.size) { ((f.symbols[it].on + f.symbols[it].off) * clock / step).roundToInt() }
        val rowFrom = ((f.widths.min() + f.rowFrom) * clock / step).roundToInt()
        val rowTo = ((f.widths.max() + f.rowTo) * clock / step).roundToInt()
        var head = 0; var tail = 0
        var top = 0f
        for (t in 0 until n) {
            for (s in 0 until f.states) upTo[s][t] = 0f
            for (i in length.indices) {
                val u = t - length[i]
                if (u < 1) continue
                val sy = f.symbols[i]; val a = pulses[f.widthOf[i]]; val m = upTo[sy.from]
                val v = max(m[u] + a[u], max(m[u - 1] + a[u - 1], m[u + 1] + a[u + 1]))
                if (v > upTo[sy.to][t]) upTo[sy.to][t] = v
            }
            if (f.rowTo > 0) {
                val e = t - rowFrom
                if (e >= 0) { while (tail > head && key[queue[tail - 1]] <= key[e]) tail--; queue[tail++] = e }
                while (head < tail && queue[head] < t - rowTo) head++
                if (head < tail) { val v = key[queue[head]] - ROW_COST; for (s in 0 until f.states) upTo[s][t] = max(upTo[s][t], v) }
            }
            var m = upTo[0][t]
            for (s in 1 until f.states) m = max(m, upTo[s][t])
            var l = NEVER
            for (j in f.widths.indices) l = max(l, pulses[j][t])
            key[t] = m + l
            top = max(top, key[t])
        }
        return top
    }

    private fun best(y: FloatArray, n: Int, q: Int, f: OokFamily, clock: Double): Path? {
        val c = Costs(y, n, q, f, clock)
        // For each step and state: the best score of a path up to a pulse that begins there, the pulse before and its symbol.
        val upTo = Array(f.states) { FloatArray(n) }
        val before = Array(f.states) { IntArray(n) }
        val how = Array(f.states) { ByteArray(n) }
        val key = FloatArray(n) // with that pulse as the last of its row
        val keyState = ByteArray(n)
        val queue = IntArray(n); var head = 0; var tail = 0 // the best row's end in reach, in front
        for (t in 0 until n) {
            for (s in 0 until f.states) before[s][t] = -1
            for (i in c.length.indices) {
                val sy = f.symbols[i]; val a = c.pulse[f.widthOf[i]]; val m = upTo[sy.from]; val to = upTo[sy.to]
                val at = t - c.length[i]
                for (u in max(0, at - c.slack[i])..at + c.slack[i]) {
                    val v = m[u] + a[u] - SLIP * abs(u - at)
                    if (v > to[t]) { to[t] = v; before[sy.to][t] = u; how[sy.to][t] = i.toByte() }
                }
            }
            if (f.rowTo > 0) {
                val e = t - c.rowFrom
                if (e >= 0) { while (tail > head && key[queue[tail - 1]] <= key[e]) tail--; queue[tail++] = e }
                while (head < tail && queue[head] < t - c.rowTo) head++
                if (head < tail) { val v = key[queue[head]] - ROW_COST; for (s in 0 until f.states) if (v > upTo[s][t]) { upTo[s][t] = v; before[s][t] = queue[head]; how[s][t] = -1 } }
            }
            var s = 0
            for (k in 1 until f.states) if (upTo[k][t] > upTo[s][t]) s = k
            key[t] = upTo[s][t] + c.last[t]; keyState[t] = s.toByte()
        }
        var t = 0
        for (k in 1 until n) if (key[k] > key[t]) t = k
        val score = key[t]
        if (score <= 0) return null
        val at = ArrayList<Int>(); val symbol = ArrayList<Int>(); val on = ArrayList<Double>()
        var s = keyState[t].toInt(); var h = -1
        while (true) {
            at += t; symbol += h; on += if (h >= 0) f.symbols[h].on else f.widths[c.lastWidth(t)]
            val p = before[s][t]
            if (p < 0) break
            h = how[s][t].toInt()
            s = if (h >= 0) f.symbols[h].from else keyState[p].toInt()
            t = p
        }
        return Path(score, at.reversed().toIntArray(), symbol.reversed().toIntArray(), on.reversed().toDoubleArray(), c)
    }

    /**
     * How far behind the path [p] the best other one is, which has between [lo] and [hi] a pulse that [p] has not, or has as
     * another symbol: the best way to every pulse, forwards, and the best way on from it, backwards.
     */
    private fun margin(p: Path, n: Int, lo: Int, hi: Int): Float {
        val c = p.costs; val f = p.family
        val upTo = Array(f.states) { FloatArray(n) }
        val from = Array(f.states) { FloatArray(n) }
        val key = FloatArray(n)
        val queue = IntArray(n); var head = 0; var tail = 0
        for (t in 0 until n) {
            for (i in c.length.indices) {
                val sy = f.symbols[i]; val a = c.pulse[f.widthOf[i]]; val m = upTo[sy.from]; val at = t - c.length[i]
                var v = upTo[sy.to][t]
                for (u in max(0, at - c.slack[i])..at + c.slack[i]) v = max(v, m[u] + a[u] - SLIP * abs(u - at))
                upTo[sy.to][t] = v
            }
            if (f.rowTo > 0) {
                val e = t - c.rowFrom
                if (e >= 0) { while (tail > head && key[queue[tail - 1]] <= key[e]) tail--; queue[tail++] = e }
                while (head < tail && queue[head] < t - c.rowTo) head++
                if (head < tail) for (s in 0 until f.states) upTo[s][t] = max(upTo[s][t], key[queue[head]] - ROW_COST)
            }
            var m = upTo[0][t]
            for (s in 1 until f.states) m = max(m, upTo[s][t])
            key[t] = m + c.last[t]
        }
        // The path's own pulses, by symbol (two symbols of the same lengths are one), and as a row's last.
        val rowEnd = f.symbols.size
        val own = Array(rowEnd + 1) { BooleanArray(n) }
        for (i in p.at.indices) {
            val s = if (p.symbol[i] < 0) rowEnd else p.symbol[i]
            for (o in own.indices) if (o == s || s < rowEnd && o < rowEnd && f.symbols[o].on == f.symbols[s].on && f.symbols[o].off == f.symbols[s].off)
                own[o].fill(true, max(0, p.at[i] - sameAt), min(n, p.at[i] + sameAt + 1))
        }
        head = 0; tail = 0
        var other = 0f
        for (t in n - 1 downTo 0) {
            for (s in 0 until f.states) from[s][t] = c.last[t]
            for (i in c.length.indices) {
                val sy = f.symbols[i]; val at = t + c.length[i]
                var v = NEVER
                for (u in at - c.slack[i]..min(n - 1, at + c.slack[i])) v = max(v, from[sy.to][u] - SLIP * abs(u - at))
                v += c.pulse[f.widthOf[i]][t]
                if (v > from[sy.from][t]) from[sy.from][t] = v
                if (t in lo until hi && !own[i][t]) other = max(other, upTo[sy.from][t] + v)
            }
            if (f.rowTo > 0) {
                val e = t + c.rowFrom
                if (e < n) { while (tail > head && key[queue[tail - 1]] <= key[e]) tail--; queue[tail++] = e }
                while (head < tail && queue[head] > t + c.rowTo) head++
                if (head < tail) {
                    val v = c.last[t] + key[queue[head]] - ROW_COST
                    for (s in 0 until f.states) { if (t in lo until hi && !own[rowEnd][t]) other = max(other, upTo[s][t] + v); from[s][t] = max(from[s][t], v) }
                }
            }
            // From here on: the best way on from a pulse at t, whatever its state.
            var m = from[0][t]
            for (s in 1 until f.states) m = max(m, from[s][t])
            key[t] = m
        }
        return p.score - other
    }

    companion object {
        /** The clocks tried: a cheap sensor's is some percents off. */
        private val CLOCKS = doubleArrayOf(0.94, 0.97, 1.0, 1.03, 1.06)
        private val FINER = doubleArrayOf(0.99, 1.01)
        private const val NEVER = -1e9f
        /** What a path pays for each pulse (or noise would pay for more of them), for each row's end and for each step a symbol is off. */
        private const val PULSE_COST = 1.5f
        private const val ROW_COST = 5f
        private const val SLIP = 0.3f
        /** The least a message must give in all, and the share of the usual row's a row must. */
        private const val MIN_SCORE = 50f
        private const val HEARD = 0.4f
        /** The gap after the last pulse, in µs. */
        private const val END_GAP = 1e6
        /** Steps the family is chosen on, 0.26 s of a sensor's. */
        private const val LONGEST_LOOK = 16_384
        private const val MAX_QUICK = 16_384
    }
}
