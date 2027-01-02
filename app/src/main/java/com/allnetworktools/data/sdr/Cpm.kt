package com.allnetworktools.data.sdr

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * How a frequency-shift keyed signal of continuous phase (FSK, GFSK, GMSK, 4-level FSK, FSK of a Manchester code) moves its
 * carrier: [levels] symbols (2: -1 and +1; 4: -3, -1, +1 and +3), a modulation index [h] (the spacing of two
 * neighbouring tones over the symbol rate: twice the deviation over the bit rate for two levels), and the pulse each symbol
 * draws on the frequency, which starts [lead] symbols before the symbol's middle and ends [trail] symbols after it.
 * [whole]: its area is brought to one symbol, so that a symbol turns the phase by pi·h in all.
 */
class CpmShape private constructor(
    val h: Double, val levels: Int, val lead: Double, trail: Double, whole: Boolean, pulse: (Double) -> Double,
) {
    /** Symbol periods a pulse lasts. */
    internal val span = maxOf(1, ceil(lead + trail - 1e-9).toInt())

    /** Points a symbol period is drawn with: no more than a tenth of a radian from one to the next. */
    internal val grid = maxOf(32, Integer.highestOneBit((PI * h * (levels - 1) / 0.1).toInt()) * 2)

    /** Whether the pulse is its own opposite backwards in time, as that of a Manchester code. */
    internal val odd = pulse(-0.25) * pulse(0.25) < 0

    /** What each symbol has turned the phase by, as a share of a whole turn of pi·h, [grid] points a symbol from its start. */
    private val turned = DoubleArray(span * grid + 1).also { q ->
        val fine = 16
        var sum = 0.0
        for (i in 1 until q.size) {
            for (f in 0 until fine) sum += pulse((i - 1 + (f + 0.5) / fine) / grid - lead) / (fine * grid)
            q[i] = sum
        }
        if (whole) for (i in q.indices) q[i] /= sum
    }

    /** The phase along one symbol period for every row of [span] symbols (newest first). */
    internal val rows = pow(levels, span)
    internal val cosT = FloatArray(rows * grid)
    internal val sinT = FloatArray(rows * grid)
    /** The frequency along it, rad a symbol. */
    internal val slope = FloatArray(rows * grid)
    /** How far it goes in the period, and on average within it, in turns of pi·h. */
    internal val stride = FloatArray(rows)
    internal val middle = FloatArray(rows)
    /** What each symbol leaves the phase turned by. */
    internal val turnCos = FloatArray(levels) { cos(PI * h * value(it) * turned.last()).toFloat() }
    internal val turnSin = FloatArray(levels) { sin(PI * h * value(it) * turned.last()).toFloat() }

    init {
        for (r in 0 until rows) for (g in 0 until grid) {
            var p = 0.0; var s = 0.0
            var d = r
            for (m in 0 until span) {
                val a = PI * h * value(d % levels); d /= levels
                val i = m * grid + g
                p += a * (turned[i] + turned[i + 1]) / 2
                s += a * (turned[i + 1] - turned[i]) * grid
            }
            cosT[r * grid + g] = cos(p).toFloat(); sinT[r * grid + g] = sin(p).toFloat(); slope[r * grid + g] = s.toFloat()
            val went = (s / (PI * h * grid)).toFloat()
            middle[r] += (stride[r] + went / 2) / grid
            stride[r] += went
        }
    }

    /** The share of a turn of pi·h a symbol has made [t] symbols after its middle. */
    internal fun share(t: Double): Double {
        val x = (t + lead) * grid
        if (x <= 0) return 0.0
        val i = x.toInt()
        return if (i >= turned.size - 1) turned.last() else turned[i] + (turned[i + 1] - turned[i]) * (x - i)
    }

    /** The symbol of digit [d]: -1, +1 or -3, -1, +1, +3. */
    internal fun value(d: Int) = 2 * d - (levels - 1)

    companion object {
        internal fun pow(a: Int, n: Int): Int { var r = 1; repeat(n) { r *= a }; return r }

        /** Plain FSK, or behind a Gaussian filter whose bandwidth is [bt] times the symbol rate. */
        fun gaussian(h: Double, bt: Double? = null, levels: Int = 2): CpmShape {
            if (bt == null) return CpmShape(h, levels, 0.5, 0.5, true) { if (abs(it) < 0.5) 1.0 else 0.0 }
            val s = sqrt(ln(2.0)) / (2 * PI * bt)
            val reach = 0.5 + 2.2 * s
            return CpmShape(h, levels, reach, reach, true) { t -> rise((t + 0.5) / s) - rise((t - 0.5) / s) }
        }

        /**
         * FSK of a Manchester code, a whole bit a symbol: a one is the higher tone for half a bit, then the lower one. [h] is twice the
         * deviation over the bit rate, [bt] the Gaussian filter's bandwidth over the rate of the half bits. The phase comes back where it was
         * at the end of every bit, so that a deviation a little off loses next to nothing.
         */
        fun manchester(h: Double, bt: Double? = null): CpmShape {
            if (bt == null) return CpmShape(h, 2, 0.5, 0.5, false) { if (it < 0) 1.0 else -1.0 }
            val s = sqrt(ln(2.0)) / (4 * PI * bt)
            val reach = 0.5 + 2.2 * s
            return CpmShape(h, 2, reach, reach, false) { t -> rise((t + 0.5) / s) - 2 * rise(t / s) + rise((t - 0.5) / s) }
        }

        /** A root raised cosine of roll-off [alpha] (DMR, NXDN, M17…), cut [trail] symbols after its middle. */
        fun rrc(h: Double, alpha: Double, levels: Int = 4, lead: Double = 1.5, trail: Double = 2.5) =
            CpmShape(h, levels, lead, trail, true) { t ->
                when {
                    abs(t) < 1e-9 -> 1 - alpha + 4 * alpha / PI
                    abs(abs(t) - 1 / (4 * alpha)) < 1e-9 ->
                        alpha / sqrt(2.0) * ((1 + 2 / PI) * sin(PI / (4 * alpha)) + (1 - 2 / PI) * cos(PI / (4 * alpha)))
                    else -> (sin(PI * t * (1 - alpha)) + 4 * alpha * t * cos(PI * t * (1 + alpha))) /
                        (PI * t * (1 - (4 * alpha * t) * (4 * alpha * t)))
                }
            }

        /** Any pulse, one for the whole deviation, drawn over [lead] symbols before its middle and [trail] after. */
        fun of(h: Double, levels: Int, lead: Double, trail: Double, pulse: (Double) -> Double) = CpmShape(h, levels, lead, trail, false, pulse)

        /** The normal distribution's rise (Abramowitz and Stegun 7.1.26). */
        private fun rise(x: Double): Double {
            val z = abs(x) / sqrt(2.0)
            val t = 1 / (1 + 0.3275911 * z)
            val e = t * (0.254829592 + t * (-0.284496736 + t * (1.421413741 + t * (-1.453152027 + t * 1.061405429)))) * exp(-z * z)
            return if (x >= 0) 1 - e / 2 else e / 2
        }
    }
}

/**
 * Reads the symbols of a continuous-phase signal by following its phase, instead of looking at its frequency alone as a
 * discriminator does. Each of the few most likely rows of symbols (a Viterbi trellis over the last [memory] symbols)
 * carries its own idea of the carrier's phase and of what is left of its frequency, averaged over the last [hold]
 * symbols (per-survivor processing; A. Raheli, A. Polydoros and C. K. Tzou, 1995; G. Colavolpe and R. Raheli, 1999), so
 * that every symbol is weighed against the ones before it. It reads GMSK within about a decibel of a coherent receiver,
 * 3 to 4 dB below where a discriminator loses it.
 *
 * It wants the signal as the radio gave it: a channel a few times wider than the signal, not narrowed (the noise beside
 * the signal is turned away here), and its timing known to about a tenth of a symbol (a fifth costs GMSK half a decibel,
 * four levels far more) and its carrier to three thousandths of a turn a symbol (a hundredth where the modulation index
 * is one or more), which [CpmSync] finds from a known row of symbols. One reader per thread.
 */
class CpmReader(
    val shape: CpmShape,
    private val memory: Int = 2,
    hold: Double = 16.0,
    /** How fast the clock follows the signal's, in symbols a symbol; 0 keeps it still. */
    private val clock: Float = 0.02f,
    /** How fast the deviation follows the signal's where senders are loose about it; 0 trusts the shape's. */
    private val stretch: Float = 0f,
) {
    private val m = shape.levels
    private val states = CpmShape.pow(m, memory)
    private val oldest = states / m
    private val keep = (1 - 1 / hold).toFloat()
    private val pull = (0.25 / (hold * hold)).toFloat()
    /** Bits a symbol; rows and states are numbers of them, the newest symbol's lowest. */
    private val bits = if (m == 4) 2 else 1
    private val rowMask = shape.rows - 1

    // The survivors: how likely, the carrier they expect (phase of their own symbols included), its turn a symbol, their symbols.
    private var score = FloatArray(states); private var score2 = FloatArray(states)
    private var refRe = FloatArray(states); private var refRe2 = FloatArray(states)
    private var refIm = FloatArray(states); private var refIm2 = FloatArray(states)
    private var turn = FloatArray(states); private var turn2 = FloatArray(states)
    /** What a symbol of value one turns beyond the shape's, rad. */
    private var wide = FloatArray(states); private var wide2 = FloatArray(states)
    /** How far the last period went from its average to its end. */
    private var rest = FloatArray(states); private var rest2 = FloatArray(states)
    private var bent = false
    private var past = IntArray(states); private var past2 = IntArray(states)

    private val shared = shape.span <= memory + 1
    private val zRe = FloatArray(if (shared) shape.rows else states * m)
    private val zIm = FloatArray(zRe.size)
    private var xRe = FloatArray(64); private var xIm = FloatArray(64)
    private var grid = IntArray(64)

    private var from = ByteArray(0)
    private var gap = FloatArray(0)
    private var road = IntArray(1)
    /** Symbol periods the last reading went through. */
    private var done = 0

    /** The carrier's turn a sample and the place of the first symbol's middle, as they ended up. */
    var endTurn = 0.0; private set
    var endAt = 0.0; private set
    /** What a symbol of value one turned the carrier beyond the shape's own, rad, where the deviation is followed. */
    var endWider = 0f; private set
    /** How much of the power read follows the symbols found, 0 (noise) to 1. */
    var fit = 0f; private set
    /** The power a sample holds beside them: the noise's. */
    var noise = 0f; private set

    /** The symbols read: 0 and 1 for two levels, 0 to 3 from the lowest tone to the highest for four. */
    var symbols = ByteArray(0); private set

    /**
     * Reads [count] symbols of the [size] samples in [re] and [im]: the first one's middle is at sample [at], they are
     * [sps] samples apart, and the carrier turns by [turnPerSample] rad. [known] gives the symbols already known (-1:
     * to be read). With [back] true it reads backwards in time: symbol k is k symbols before the first. [trust] says how
     * many symbols the carrier's turn was measured over: the fewer, the faster it is corrected at first.
     * [soft] gets how sure each bit is, positive for a one: one bit a symbol for two levels, two for four (the sign,
     * one for the higher tones, then one for the outer tones), as about the logarithm of its odds (too sure in heavy noise): what several
     * readings of the same bits say can be added up. Returns how many symbols were read: fewer than asked when the samples end before.
     * Plain FSK shows a symbol in its own period alone, and the next one proves it: where the signal goes on, one symbol more than needed
     * is worth asking for.
     */
    fun read(
        re: FloatArray, im: FloatArray, size: Int, at: Double, sps: Double, turnPerSample: Double, count: Int,
        soft: FloatArray, known: ByteArray? = null, back: Boolean = false, trust: Int = 32, wider: Float = 0f,
    ): Int {
        val grids = shape.grid; val fine = grids / sps
        val dir = if (back) -1 else 1
        // Backwards in time the phase turns the other way, which the spectrum mirrored sets right; an odd pulse is right as it is, and the carrier alone
        // is turned round.
        val flip = if (back && !shape.odd) -1f else 1f
        val way = if (back && shape.odd) -1 else 1
        val spin = way * turnPerSample
        val periods = count + shape.span - 1
        val end = if (back) 1 else size
        var whole = 0
        done = 0
        if (from.size < periods * states) {
            from = ByteArray(periods * states); gap = FloatArray(periods * states * m); road = IntArray(periods + 1)
        }
        if (symbols.size < periods) symbols = ByteArray(periods)
        if (xRe.size < sps.toInt() + 4) { xRe = FloatArray(sps.toInt() + 4); xIm = FloatArray(xRe.size); grid = IntArray(xRe.size) }
        for (s in 0 until states) { score[s] = 0f; refRe[s] = 0f; refIm[s] = 0f; turn[s] = 0f; wide[s] = wider; rest[s] = 0f; past[s] = s }
        bent = stretch > 0 || wider != 0f
        var start = at
        var weight = 0f
        var power = 0.0
        var heard = 0
        var strength = 0.0
        val wRe = cos(spin).toFloat(); val wIm = -sin(spin).toFloat()
        for (k in 0 until periods) {
            // This period's samples, the carrier's turn taken off, and where each falls on the grid.
            val begin = start * dir + (k - shape.lead) * sps
            val a = maxOf(ceil(begin).toInt(), if (back) 1 - size else 0)
            if (a >= end) break
            val n = maxOf(0, minOf(ceil(begin + sps).toInt(), end) - a)
            if (begin + sps <= end) whole = k + 1
            val ph = spin * a
            var cr = cos(ph).toFloat(); var ci = -sin(ph).toFloat()
            for (i in 0 until n) {
                val r = re[dir * (a + i)]; val q = flip * im[dir * (a + i)]
                xRe[i] = r * cr - q * ci; xIm[i] = r * ci + q * cr
                val t = cr * wRe - ci * wIm; ci = cr * wIm + ci * wRe; cr = t
                power += r * r + q * q
                grid[i] = minOf(grids - 1, ((a + i - begin) * fine).toInt())
            }
            if (shared) for (row in 0 until shape.rows) correlate(row, row, n)
            else for (s in 0 until states) { val base = past[s] shl bits; for (u in 0 until m) correlate((s shl bits) + u, (base + u) and rowMask, n) }
            // A straight line fitted to the k phases so far corrects its slope by 6 / (k + 1)(k + 2) of each new error.
            val age = k + trust
            val sum = keep * weight + n
            step(k, if (known != null && k < known.size) known[k].toInt() else -1, if (sum > 0) 1 / sum else 0f, maxOf(pull, 6f / ((age + 1f) * (age + 2f))))
            done = k + 1
            heard += n
            strength += leadAlong
            if (clock > 0 && weight > 0) start += dir * sps * clock * minOf(1f, weight * (1 - keep) / n) * late(n, weight)
            weight = keep * weight + n
        }
        endAt = start
        // The best row of symbols, then how far behind each of the rows it beat was.
        var best = 0
        for (s in 1 until states) if (score[s] > score[best]) best = s
        fit = if (power > 0) (strength * strength / (heard * power)).toFloat().coerceAtMost(1f) else 0f
        noise = (power / maxOf(1, heard) * (1 - fit).coerceAtLeast(1e-3f)).toFloat()
        val sure = if (noise > 0) 1 / noise else 0f
        endTurn = turnPerSample + way * turn[best] / sps
        endWider = wide[best]
        for (k in done downTo 1) {
            road[k] = best
            symbols[k - 1] = (best and m - 1).toByte()
            best = before(best, from[(k - 1) * states + best].toInt())
        }
        road[0] = best
        val read = minOf(count, whole)
        java.util.Arrays.fill(soft, 0, read * bits, Float.MAX_VALUE)
        // The rows that end otherwise, without which the last symbols would look certain; then those the best one beat on its way.
        for (s in 0 until states) if (s != road[done] && score[s] > -1e29f) doubt(soft, read, done + 1, s, (score[road[done]] - score[s]) * sure)
        for (k in done downTo 1) {
            val s = road[k]
            val won = from[(k - 1) * states + s].toInt()
            for (o in 0 until m) {
                val d = gap[((k - 1) * states + s) * m + o]
                if (o != won && d != Float.MAX_VALUE) doubt(soft, read, k, before(s, o), d * sure)
            }
        }
        for (k in 0 until read) {
            val d = symbols[k].toInt()
            if (m == 2) { if (d == 0) soft[k] = -soft[k] }
            else { if (d < 2) soft[2 * k] = -soft[2 * k]; if (d == 1 || d == 2) soft[2 * k + 1] = -soft[2 * k + 1] }
        }
        return read
    }

    /** Back along the row in state [other] before period [k], [d] behind the best one, to where the two meet: no bit it has otherwise is surer than that. */
    private fun doubt(soft: FloatArray, read: Int, k: Int, other: Int, d: Float) {
        var t = other; var j = k - 1
        while (j > 0 && k - j <= DEPTH && t != road[j]) {
            val own = t and m - 1; val kept = symbols[j - 1].toInt()
            if (own != kept && j <= read) weaken(soft, j - 1, own, kept, d)
            t = before(t, from[(j - 1) * states + t].toInt())
            j--
        }
    }

    // The closest calls of the last reading: where a beaten row met the one that won, from which state, how near it came, and what it changes.
    private val callAt = IntArray(CALLS)
    private val callFrom = IntArray(CALLS)
    private val callGap = FloatArray(CALLS)
    private val callSays = IntArray(CALLS)
    /** Up to three of them at a time, the likeliest first: how near they come together, and which (a byte each, [CALLS]: none). */
    private val setGap = FloatArray(SETS)
    private val set = IntArray(SETS)
    private val kept = Array(3) { ByteArray(DEPTH + 2) }
    private val went = IntArray(3)

    /**
     * For a frame whose check fails: tries the rows of symbols that came closest to the one read, one, two or three at a time and the
     * likeliest first, changing [symbols] in place until [check] says the frame is good. An error of a phase-tracking reader is a
     * whole stretch of symbols, seldom one bit: these are the stretches it was least sure of. Only those that touch the symbols
     * [from] until [to] count. At most [tries] checks: a wrong frame passes a 16-bit one that many times in 65 536 (twice as many
     * where errors only come in pairs, as behind NRZI). A frame where more than [most] stretches are wrong, by how near those beaten
     * came, is beyond mending and left alone: it could only pass by chance. Returns how many stretches were changed, 0 when none helps.
     */
    fun mend(from: Int, to: Int, tries: Int = 40, most: Float = 4f, check: () -> Boolean): Int {
        var n = 0
        var wrong = 0.0
        fun odds(d: Float) = 1 / (1 + exp((d / noise).toDouble()))
        fun call(k: Int, other: Int, d: Float) {
            if (d > 20 * noise) return
            val change = says(k, other, from, to)
            if (change == 0) return
            // Rows that differ only beyond the symbols that count are one call, the nearest.
            var i = 0
            while (i < n && callSays[i] != change) i++
            if (i < n) { if (d >= callGap[i]) return; wrong -= odds(callGap[i]) }
            wrong += odds(d)
            if (i == CALLS) { if (d >= callGap[--i]) return } else if (i == n) n++
            while (i > 0 && callGap[i - 1] > d) { callAt[i] = callAt[i - 1]; callFrom[i] = callFrom[i - 1]; callGap[i] = callGap[i - 1]; callSays[i] = callSays[i - 1]; i-- }
            callAt[i] = k; callFrom[i] = other; callGap[i] = d; callSays[i] = change
        }
        for (s in 0 until states) if (s != road[done]) call(done + 1, s, score[road[done]] - score[s])
        for (k in done downTo 1) {
            val cell = (k - 1) * states + road[k]
            for (o in 0 until m) if (o != this.from[cell].toInt()) call(k, before(road[k], o), gap[cell * m + o])
        }
        // (Silence, or samples that are no numbers, leave no number here either.)
        if (tries <= 0 || !(wrong <= most)) return 0
        // The likeliest sets: each call, then with one before it, then with two.
        val room = minOf(tries, SETS)
        var sets = 0
        fun add(g: Float, which: Int): Boolean {
            if (sets == room && g >= setGap[sets - 1]) return false
            var i = if (sets < room) sets++ else sets - 1
            while (i > 0 && setGap[i - 1] > g) { setGap[i] = setGap[i - 1]; set[i] = set[i - 1]; i-- }
            setGap[i] = g; set[i] = which
            return true
        }
        for (a in 0 until n) if (!add(callGap[a], a or NONE or (CALLS shl 16))) break
        for (a in 1 until n) for (b in 0 until a) {
            if (!add(callGap[a] + callGap[b], a or (b shl 8) or (CALLS shl 16))) break
            for (c in 0 until b) if (!add(callGap[a] + callGap[b] + callGap[c], a or (b shl 8) or (c shl 16))) break
        }
        for (t in 0 until sets) {
            val which = set[t]
            var used = 0
            var apart = true
            while (used < 3) {
                val c = (which shr (8 * used)) and 0xFF
                if (c == CALLS) break
                went[used] = swap(callAt[c], callFrom[c], kept[used])
                // Two stretches that overlap are not two errors.
                for (u in 0 until used) { val e = callAt[(which shr (8 * u)) and 0xFF]; if (callAt[c] > e - went[u] && e > callAt[c] - went[used]) apart = false }
                used++
            }
            if (apart && check()) return used
            while (--used >= 0) restore(callAt[(which shr (8 * used)) and 0xFF], went[used], kept[used])
        }
        return 0
    }

    /** What the beaten row has otherwise among the symbols from [lo] until [hi], where and what, as one number: 0 for nothing. */
    private fun says(k: Int, other: Int, lo: Int, hi: Int): Int {
        var t = other; var j = k - 1; var h = 0
        while (j > 0 && k - j <= DEPTH && t != road[j]) {
            val own = t and m - 1
            if (j - 1 in lo until hi && own != symbols[j - 1].toInt()) h = 1_000_003 * h + 4 * j + own
            t = before(t, from[(j - 1) * states + t].toInt())
            j--
        }
        return h
    }

    /** Puts the beaten row's symbols in, keeping the others in [into]; returns how many it went over. */
    private fun swap(k: Int, other: Int, into: ByteArray): Int {
        var t = other; var j = k - 1; var c = 0
        while (j > 0 && k - j <= DEPTH) {
            if (t == road[j]) break
            into[c++] = symbols[j - 1]
            symbols[j - 1] = (t and m - 1).toByte()
            t = before(t, from[(j - 1) * states + t].toInt())
            j--
        }
        return c
    }

    private fun restore(k: Int, count: Int, from: ByteArray) { for (c in 0 until count) symbols[k - 2 - c] = from[c] }

    private fun weaken(soft: FloatArray, k: Int, own: Int, kept: Int, d: Float) {
        if (m == 2) { if (d < soft[k]) soft[k] = d; return }
        if ((own < 2) != (kept < 2) && d < soft[2 * k]) soft[2 * k] = d
        if ((own == 0 || own == 3) != (kept == 0 || kept == 3) && d < soft[2 * k + 1]) soft[2 * k + 1] = d
    }

    /** The state before [state], with [o] the symbol it then left behind. */
    private fun before(state: Int, o: Int) = (state shr bits) + o * oldest

    /** The period's samples against one row of symbols. */
    private fun correlate(into: Int, row: Int, n: Int) {
        val base = row * shape.grid
        var r = 0f; var q = 0f
        for (i in 0 until n) {
            val g = base + grid[i]
            val c = shape.cosT[g]; val s = shape.sinT[g]
            r += xRe[i] * c + xIm[i] * s
            q += xIm[i] * c - xRe[i] * s
        }
        zRe[into] = r; zIm[into] = q
    }

    /** One symbol more on every survivor: of the rows leading to each state, the likeliest goes on. */
    private fun step(k: Int, only: Int, scale: Float, pull: Float) {
        var top = Float.NEGATIVE_INFINITY
        for (to in 0 until states) {
            val u = to and m - 1
            val cell = k * states + to
            var won = 0; var best = Float.NEGATIVE_INFINITY; var bestZ = 0
            if (only < 0 || only == u) for (o in 0 until m) {
                val s = before(to, o)
                val row = ((past[s] shl bits) + u) and rowMask
                val z = if (shared) row else (s shl bits) + u
                val zr = zRe[z]; val zi = zIm[z]
                var along = zr * refRe[s] + zi * refIm[s]
                // A wider deviation has turned this row further, on average over the period.
                if (bent) along += wide[s] * shape.middle[row] * (zi * refRe[s] - zr * refIm[s])
                val v = score[s] + (2 * along + zr * zr + zi * zi) * scale
                gap[cell * m + o] = v
                if (v > best) { best = v; won = o; bestZ = z }
            }
            from[cell] = won.toByte()
            if (best == Float.NEGATIVE_INFINITY) {
                for (o in 0 until m) gap[cell * m + o] = Float.MAX_VALUE
                score2[to] = -1e30f; refRe2[to] = 0f; refIm2[to] = 0f; turn2[to] = 0f; wide2[to] = 0f; rest2[to] = 0f; past2[to] = to
                continue
            }
            for (o in 0 until m) { val v = gap[cell * m + o]; gap[cell * m + o] = if (v < -1e29f || best < -1e29f) Float.MAX_VALUE else best - v }
            val s = before(to, won)
            val line = (past[s] shl bits) + u
            val row = line and rowMask
            var zr = zRe[bestZ]; var zi = zIm[bestZ]
            val rr = refRe[s]; val ri = refIm[s]
            if (bent) { val a = wide[s] * shape.middle[row]; val t = zr + zi * a; zi -= zr * a; zr = t }
            // How far this symbol's phase is ahead of what the survivor expected.
            val size = (zr * zr + zi * zi) * (rr * rr + ri * ri)
            val ahead = if (size > 0f) (zi * rr - zr * ri) / sqrt(size) else 0f
            val carrier = (turn[s] + pull * ahead).coerceIn(-1f, 1f)
            var more = wide[s]
            if (stretch > 0) more = (more + stretch * ahead * (rest[s] + shape.middle[row])).coerceIn(-0.5f, 0.5f)
            val nr = keep * rr + zr; val ni = keep * ri + zi
            val gone = row shr bits * (shape.span - 1)
            val c = shape.turnCos[gone]; val d = shape.turnSin[gone]
            // A small angle's cosine and sine, never more than one together: a carrier far off would make the estimate grow without end.
            val w = carrier + more * shape.stride[row]; val ww = w * w
            val wc = 1 - ww / 2 * (1 - ww / 12); val ws = w * (1 - ww / 6)
            val tr = c * wc - d * ws; val ti = c * ws + d * wc
            refRe2[to] = nr * tr - ni * ti; refIm2[to] = nr * ti + ni * tr
            turn2[to] = carrier
            wide2[to] = more
            rest2[to] = shape.stride[row] - shape.middle[row]
            past2[to] = line and 0xFFFFFF
            score2[to] = best
            if (best > top) {
                top = best; leadRow = row; leadRe = rr; leadIm = ri
                leadAlong = if (rr != 0f || ri != 0f) (zr * rr + zi * ri) / sqrt(rr * rr + ri * ri) else sqrt(zr * zr + zi * zi)
            }
        }
        for (s in 0 until states) score2[s] -= top
        var f = score; score = score2; score2 = f
        f = refRe; refRe = refRe2; refRe2 = f
        f = refIm; refIm = refIm2; refIm2 = f
        f = turn; turn = turn2; turn2 = f
        f = wide; wide = wide2; wide2 = f
        f = rest; rest = rest2; rest2 = f
        val i = past; past = past2; past2 = i
    }

    // The likeliest survivor's last symbol: its row, the carrier expected, and the samples' sum along it.
    private var leadRow = 0
    private var leadRe = 0f; private var leadIm = 0f
    private var leadAlong = 0f

    /** How late the signal is on the clock, in symbols, by the likeliest row's last symbol; the carrier's estimate sums [weight] samples. */
    private fun late(n: Int, weight: Float): Float {
        val amp = leadRe * leadRe + leadIm * leadIm
        if (amp == 0f) return 0f
        val base = leadRow * shape.grid
        var e = 0f; var p = 0f
        for (i in 0 until n) {
            val g = base + grid[i]
            val c = shape.cosT[g]; val s = shape.sinT[g]
            val r = xRe[i] * c + xIm[i] * s; val q = xIm[i] * c - xRe[i] * s
            val f = shape.slope[g]
            e += (q * leadRe - r * leadIm) * f
            p += f * f
        }
        return if (p > 0f) (-e * weight / (amp * p)).coerceIn(-0.25f, 0.25f) else 0f
    }

    private companion object {
        /** Symbols back along a beaten row: by then it has long met the other. */
        const val DEPTH = 48
        /** The closest calls kept for [mend], and the most sets of them it tries. */
        const val CALLS = 24
        const val SETS = 200
        const val NONE = CALLS shl 8
    }
}

/** The last [size] samples of a channel, kept to read a signal again from its start once its sync word was heard. */
class IqTape(val size: Int) {
    /** Every sample twice, [size] apart, so that any stretch of them lies in one piece. */
    val re = FloatArray(2 * size)
    val im = FloatArray(2 * size)

    /** Samples put in since the start: the next one's number. */
    var count = 0L; private set

    fun put(r: Float, q: Float) {
        val i = (count % size).toInt()
        re[i] = r; re[i + size] = r
        im[i] = q; im[i + size] = q
        count++
    }

    /** Where sample number [n] is in [re] and [im], those after it behind it; -1 when it is gone or has not come. */
    fun place(n: Long): Int = if (n < 0 || n >= count || n < count - size) -1 else (n % size).toInt()

    fun clear() { count = 0 }
}

/**
 * Finds a known row of [digits] (a sync word, a training sequence) in a continuous-phase signal, on its I/Q samples, [sps]
 * of them a symbol, with the carrier up to [offTune] turns a symbol away (0.4 at the most) and the sender's deviation up to [loose] (0.1:
 * ten per cent) from the shape's. With [twin] the same row with its tones swapped is looked for too, at no more cost.
 *
 * The quick look weighs the row piece by piece, each short enough for the carrier not to turn much meanwhile. Farther off tune than
 * [NEAR] it weighs each sample against the one a symbol before instead, which any carrier turns alike: 3 to 5 dB less sharp, the more so
 * the more samples a symbol, but for rows of some 24 symbols and more still ahead of what the reading needs.
 */
class CpmSync(
    private val shape: CpmShape, private val digits: ByteArray, private val sps: Double,
    private val offTune: Double = 0.05, private val loose: Double = 0.0, private val twin: Boolean = false,
) {
    private val n = digits.size
    /** Turns made since the row's start, in whole turns of a symbol of value one, at each symbol's middle. */
    private val walk = DoubleArray(n)
    /** Deviations tried either side of the shape's, and the step between them, rad a symbol of value one. */
    private val widths: Int
    private val widthStep: Double
    /** What the shape's own deviation explains of a row sent with the farthest one tried, out of what the right one does. */
    private val blurred: Float

    /** Samples the row covers. */
    val size = floor(n * sps).toInt()

    /** The row's own signal from the start of its first symbol, drawn at every quarter of a sample. */
    private val tRe = Array(4) { FloatArray(size) }
    private val tIm = Array(4) { FloatArray(size) }
    private val far = offTune > NEAR
    private val parts = if (far) 1 else maxOf(2, ceil(n * offTune / 0.35).toInt())
    private val lag = maxOf(1, sps.roundToInt())
    /** Turns a symbol from the lowest tone to the highest. */
    private val spread = shape.h * (shape.levels - 1)
    /**
     * Samples between two quick looks, which take them in sums of as many: about half a symbol, or as many as the outermost tones take for a third
     * of a turn round one another, so that little is lost; fewer far off tune, where the turns over a symbol change up to twice as fast.
     */
    private val hop = maxOf(1, ((if (far) minOf(0.3, 0.2 / spread) else minOf(0.45, 0.36 / spread)) * sps).roundToInt())
    /** Such sums the row covers, and the row itself in them: its signal, or far off tune how it turns over [lag] samples (but for the first [skip]). */
    private val sums = size / hop
    private val skip = if (far) (lag + hop - 1) / hop else 0
    private val dRe = FloatArray(sums)
    private val dIm = FloatArray(sums)
    private val edge = IntArray(parts + 1) { it * sums / parts }
    /** The same of the samples, and the power in each sum. */
    private var zRe = FloatArray(0)
    private var zIm = FloatArray(0)
    private var zPow = FloatArray(0)
    /** What the samples of each symbol say of its phase, and the same with a deviation of the sender's own taken off. */
    private val cRe = FloatArray(n)
    private val cIm = FloatArray(n)
    private val sRe = FloatArray(n)
    private val sIm = FloatArray(n)

    /** The samples around a place to be measured, the turn known so far taken off. */
    private val margin = ceil(sps / 2).toInt() + 2
    private val bRe = FloatArray(size + 2 * margin)
    private val bIm = FloatArray(bRe.size)

    init {
        fun phase(t: Double): Double {
            var p = 0.0
            for (k in 0 until n) p += PI * shape.h * shape.value(digits[k].toInt()) * shape.share(t - k - 0.5)
            return p
        }
        for (f in 0 until 4) for (i in 0 until size) {
            val p = phase((i - f / 4.0) / sps)
            tRe[f][i] = cos(p).toFloat(); tIm[f][i] = sin(p).toFloat()
        }
        for (g in skip until sums) for (i in g * hop until (g + 1) * hop) {
            val p = phase(i / sps) - if (far) phase((i - lag) / sps) else 0.0
            dRe[g] += cos(p).toFloat() / hop; dIm[g] += sin(p).toFloat() / hop
        }
        var sum = 0.0
        for (k in 0 until n) { val v = shape.value(digits[k].toInt()) * shape.share(1e9); walk[k] = sum + v / 2; sum += v }
        val mean = walk.average()
        for (k in 0 until n) walk[k] -= mean
        // Steps small enough for the phase to stay within a third of a radian at the row's farthest turn; none where a deviation leaves no trace
        // in the turns, as with a Manchester code.
        val most = PI * shape.h * loose * walk.maxOf { abs(it) }
        widths = if (most < 0.1) 0 else ceil(most / 0.6).toInt()
        widthStep = if (widths > 0) PI * shape.h * loose / widths else 0.0
        java.util.Arrays.fill(cRe, 1f)
        blurred = if (widths > 0) bestTurn(widths * widthStep) / (n * n) else 1f
    }

    /**
     * Where the row was found: the sample of its first symbol's middle, the carrier's turn a sample, what a symbol of value
     * one turns beyond the shape's (rad), the share of the power it explains (0 to 1), and whether its tones are swapped.
     */
    var at = 0.0; private set
    var turn = 0.0; private set
    var wider = 0f; private set
    var fit = 0f; private set
    var swapped = false; private set

    private val tops = FloatArray(TOPS)
    private val topAt = IntArray(TOPS)
    private val topSwapped = BooleanArray(TOPS)
    private val topTurn = FloatArray(TOPS)

    /**
     * Looks for the row among the samples up to [length], its start from [from] until [to], and places it where it fits best: false when no
     * place explains [least] of the power. In noise alone the best of N places explains about (ln(N) + 2) / [size] of it, now and then half as
     * much again.
     */
    fun find(re: FloatArray, im: FloatArray, length: Int, from: Int, to: Int, least: Float): Boolean {
        java.util.Arrays.fill(tops, 0f)
        val near = sps.toInt()
        val worth = if (far) maxOf(QUICK * least, sqrt(6f / size)) else QUICK * least
        val first = maxOf(0, from)
        val end = minOf(to, length - size + 1)
        val looks = if (end > first) (end - 1 - first) / hop + 1 else 0
        if (looks > 0) gather(re, im, first, looks + sums - 1)
        for (o in 0 until looks) {
            val i = first + o * hop
            val v = if (far) lookFar(o) else look(o)
            if (v > tops[TOPS - 1] && v >= worth) {
                // One entry a peak: a better neighbour takes its place.
                var at = -1
                for (t in 0 until TOPS) if (tops[t] > 0 && abs(topAt[t] - i) <= near) { at = t; break }
                if (at < 0) at = TOPS - 1 else if (v <= tops[at]) at = -1
                if (at >= 0) {
                    while (at > 0 && tops[at - 1] < v) {
                        tops[at] = tops[at - 1]; topAt[at] = topAt[at - 1]; topSwapped[at] = topSwapped[at - 1]; topTurn[at] = topTurn[at - 1]; at--
                    }
                    tops[at] = v; topAt[at] = i; topSwapped[at] = lookSwapped; topTurn[at] = lookTurn
                }
            }
        }
        var bestAt = 0.0; var bestTurn = 0.0; var bestWider = 0f; var bestFit = 0f; var bestSwapped = false
        for (t in 0 until TOPS) {
            if (tops[t] < 0.6f * tops[0] || tops[t] <= 0f || !place(re, im, length, topAt[t], topSwapped[t], topTurn[t].toDouble(), least)) continue
            if (fit > bestFit) { bestAt = at; bestTurn = turn; bestWider = wider; bestFit = fit; bestSwapped = swapped }
        }
        at = bestAt; turn = bestTurn; wider = bestWider; fit = bestFit; swapped = bestSwapped
        return fit >= least && fit > 0f
    }

    /** [count] sums of the samples from [i] on. */
    private fun gather(re: FloatArray, im: FloatArray, i: Int, count: Int) {
        if (zRe.size < count) { zRe = FloatArray(count); zIm = FloatArray(count); zPow = FloatArray(count) }
        for (g in 0 until count) {
            var r = 0f; var q = 0f; var p = 0f
            for (k in i + g * hop until i + (g + 1) * hop) {
                val x = re[k]; val y = im[k]
                p += x * x + y * y
                if (!far) { r += x; q += y } else if (k >= i + lag) { val u = re[k - lag]; val v = im[k - lag]; r += x * u + y * v; q += y * u - x * v }
            }
            zRe[g] = r; zIm[g] = q; zPow[g] = p
        }
    }

    private var lookSwapped = false
    private var lookTurn = 0f

    /** How much the samples from sum [o] on look like the row, 0 to 1, whatever the carrier's phase and turn: the quick look. */
    private fun look(o: Int): Float {
        var p = 0f
        var r1 = 0f; var q1 = 0f; var r2 = 0f; var q2 = 0f
        var ar = 0f; var aq = 0f; var br = 0f; var bq = 0f
        for (j in 0 until parts) {
            var xa = 0f; var yb = 0f; var ya = 0f; var xb = 0f
            for (k in edge[j] until edge[j + 1]) {
                val x = zRe[o + k]; val y = zIm[o + k]
                val c = dRe[k]; val s = dIm[k]
                xa += x * c; yb += y * s; ya += y * c; xb += x * s
                p += zPow[o + k]
            }
            val r = xa + yb; val q = ya - xb
            val u = xa - yb; val v = ya + xb
            if (j > 0) {
                r1 += r * ar + q * aq; q1 += q * ar - r * aq
                r2 += u * br + v * bq; q2 += v * br - u * bq
            }
            ar = r; aq = q; br = u; bq = v
        }
        lookTurn = 0f
        if (p <= 0f) return 0f
        val one = r1 * r1 + q1 * q1; val two = if (twin) r2 * r2 + q2 * q2 else 0f
        lookSwapped = two > one
        return sqrt(maxOf(one, two)) * parts * parts / ((parts - 1) * p * (sums * hop))
    }

    /** The same far off tune, from the turns over [lag] samples; the carrier's turn a sample in [lookTurn]. */
    private fun lookFar(o: Int): Float {
        var p = 0f
        var xa = 0f; var yb = 0f; var ya = 0f; var xb = 0f
        for (k in 0 until sums) {
            val x = zRe[o + k]; val y = zIm[o + k]
            val c = dRe[k]; val s = dIm[k]
            xa += x * c; yb += y * s; ya += y * c; xb += x * s
            p += zPow[o + k]
        }
        if (p <= 0f) return 0f
        val r = xa + yb; val q = ya - xb
        val u = xa - yb; val v = ya + xb
        val one = r * r + q * q; val two = if (twin) u * u + v * v else 0f
        lookSwapped = two > one
        lookTurn = (if (two > one) atan2(v, u) else atan2(q, r)) / lag
        return if (abs(lookTurn) * sps > 2 * PI * (offTune + NEAR)) 0f else sqrt(maxOf(one, two)) * sums / ((sums - skip) * p)
    }

    /**
     * Places the row (its tones swapped with [swap]) exactly around sample [i], from half a symbol before to half a symbol after, and measures
     * the carrier's turn, around [known] rad a sample: [at], [turn] and [fit]. The fit of noise alone is some 3 to 6 / [size]. False when the row
     * would run out of the samples. Where it cannot come to [least], the sender's deviation is not looked for.
     */
    fun place(re: FloatArray, im: FloatArray, length: Int, i: Int, swap: Boolean = false, known: Double = 0.0, least: Float = 0f): Boolean {
        fit = 0f
        if (i < 0 || i + size > length) return false
        val flip = if (swap) -1f else 1f
        val wr = cos(known).toFloat(); val wi = -sin(known).toFloat()
        var cr = 1f; var ci = 0f
        for (k in bRe.indices) {
            val j = i - margin + k
            val x = if (j in 0 until length) re[j] else 0f; val y = if (j in 0 until length) im[j] else 0f
            bRe[k] = x * cr - y * ci; bIm[k] = flip * (x * ci + y * cr)
            val t = cr * wr - ci * wi; ci = cr * wi + ci * wr; cr = t
        }
        val step = maxOf(1, (sps / 4).toInt()) // quarters of a sample between two tries: a sixteenth of a symbol
        val reach = ceil(2 * sps / step).toInt()
        // Every other place first, then those beside the best.
        var c = -reach; var top = 0
        while (c <= reach) { if (tryAt(4 * margin + c * step, false)) top = c; c += 2 }
        val even = top
        for (d in -1..1 step 2) if (tryAt(4 * margin + (even + d) * step, false)) top = even + d
        // The deviation there: a wrong one blurs the row more than it moves it.
        if (widths > 0 && fit >= 0.8f * blurred * least) {
            tryAt(4 * margin + top * step, true)
            for (d in -1..1 step 2) { c = top + d; while (tryAt(4 * margin + c * step, true)) c += d }
        }
        at += i - margin
        turn = flip * turn + known
        swapped = swap
        return true
    }

    private fun tryAt(quarters: Int, widely: Boolean): Boolean {
        val f = quarters and 3; val from = quarters shr 2
        if (from < 0 || from + size > bRe.size) return false
        val v = measure(from, f, widely)
        if (v <= fit) return false
        fit = v; at = from + f / 4.0 + sps / 2; turn = lastTurn; wider = lastWider
        return true
    }

    private var lastTurn = 0.0
    private var lastWider = 0f

    /** The share of the power the row explains from sample [from] of [bRe] and [f] quarters on, at the best of the carrier's turns, and of the deviations with [widely]. */
    private fun measure(from: Int, f: Int, widely: Boolean): Float {
        val a = tRe[f]; val b = tIm[f]
        var p = 0f
        for (j in 0 until n) {
            var r = 0f; var q = 0f
            for (k in (j * sps).toInt() until minOf(size, ((j + 1) * sps).toInt())) {
                val x = bRe[from + k]; val y = bIm[from + k]
                r += x * a[k] + y * b[k]; q += y * a[k] - x * b[k]
                p += x * x + y * y
            }
            cRe[j] = r; cIm[j] = q
        }
        if (p <= 0f) return 0f
        var most = bestTurn(0.0); var turned = lastTurn; var wide = 0.0
        if (widely) {
            // On a grid, then between its points.
            val plain = most
            var at = 0; var before = 0f; var after = 0f; var last = 0f
            for (w in -widths..widths) {
                val v = if (w == 0) plain else bestTurn(w * widthStep)
                if (w == at + 1) after = v
                if (v > most) { most = v; at = w; turned = lastTurn; after = 0f }
                if (at == w) before = last
                last = v
            }
            wide = at * widthStep
            if (at > -widths && at < widths) {
                val d = before - 2 * most + after
                if (d < 0) { wide += widthStep * (0.5 * (before - after) / d).coerceIn(-0.5, 0.5); most = bestTurn(wide); turned = lastTurn }
            }
        }
        lastTurn = turned / sps
        lastWider = wide.toFloat()
        return most / (p * size)
    }

    /**
     * The most the row explains with a symbol of value one turning [wide] more than the shape's, and the turn a symbol there: on a grid of a quarter
     * of the row's own resolution, then between its points.
     */
    private fun bestTurn(wide: Double): Float {
        for (j in 0 until n) {
            if (wide == 0.0) { sRe[j] = cRe[j]; sIm[j] = cIm[j]; continue }
            val c = cos(wide * walk[j]).toFloat(); val s = sin(wide * walk[j]).toFloat()
            sRe[j] = cRe[j] * c + cIm[j] * s; sIm[j] = cIm[j] * c - cRe[j] * s
        }
        val grid = 2 * PI / (4 * n)
        val reach = ceil(2 * PI * minOf(offTune, NEAR) / grid).toInt()
        var best = -1f; var at = 0; var before = 0f; var after = 0f; var last = 0f
        for (g in -reach - 1..reach + 1) {
            val v = along(g * grid)
            if (g == at + 1) after = v
            if (v > best) { best = v; at = g; before = last; after = 0f }
            last = v
        }
        val d = before - 2 * best + after
        lastTurn = grid * (at + if (d < 0) (0.5 * (before - after) / d).coerceIn(-0.5, 0.5) else 0.0)
        return along(lastTurn)
    }

    private fun along(turn: Double): Float {
        val wr = cos(turn).toFloat(); val wi = -sin(turn).toFloat()
        var cr = 1f; var ci = 0f
        var r = 0f; var q = 0f
        for (j in 0 until n) {
            r += sRe[j] * cr - sIm[j] * ci; q += sRe[j] * ci + sIm[j] * cr
            val t = cr * wr - ci * wi; ci = cr * wi + ci * wr; cr = t
        }
        return r * r + q * q
    }

    private companion object {
        /** Peaks of the quick look placed exactly, the best kept. */
        const val TOPS = 4
        /** What the quick look may lose of a row's fit: its timing up to a quarter of a symbol off, the carrier turning meanwhile. */
        const val QUICK = 0.55f
        /** Turns a symbol up to which the row is weighed in pieces of several symbols. */
        const val NEAR = 0.1
    }
}

/**
 * Watches a channel, [sps] samples a symbol, for any of the [rows] of symbols a frame starts with (or holds), and hands each one
 * found to [found] once the samples around it are there: [before] symbols before the row's first and [after] symbols from it on, which a
 * [CpmReader] then reads from [re] and [im]. [found] returns 0 when it is done with it, or how many symbols from the row's first on it
 * wants to be called again with (up to [longest]), for a frame that says its own length. [least] is the share of the power the row must
 * explain. Of two places less than a row apart, or less than 64 samples, only the better is sure to be handed over.
 */
class CpmWatch(
    shape: CpmShape, rows: List<ByteArray>, private val sps: Double, offTune: Double, loose: Double, private val least: Float,
    before: Int, private val after: Int, twin: Boolean = false, longest: Int = after, private val found: (CpmWatch) -> Int,
) {
    private val syncs = rows.map { CpmSync(shape, it, sps, offTune, loose, twin) }
    private val size = syncs.maxOf { it.size }
    /** Samples between two places that are two rows: one row, but for what a place may be off. */
    private val apart = size - sps / 2
    private val head = ceil((before + 1) * sps).toInt() + 2
    /** Samples looked through at a time. */
    private val block = maxOf(size, 64)
    private val slack = ceil(sps / 2).toInt() + 3
    /** The most symbols that can be waited for. */
    private val most = maxOf(after, longest)
    private val tape = IqTape(head + tail(most) + 2 * block + size + 2 * slack)

    private fun tail(symbols: Int) = ceil((symbols + 1) * sps).toInt() + 2

    /** The next place to look for a row's start. */
    private var next = slack.toLong()

    /** A row found: when it started, what was measured of it, and how many symbols are waited for. */
    private class Place(val at: Double, val turn: Double, val wider: Float, val fit: Float, val row: Int, val swapped: Boolean, var wanted: Int)

    /** The last one, held until no better one can show less than a row away; and those whose samples are still to come. */
    private var held: Place? = null
    private val waiting = ArrayList<Place>()
    private val finds = ArrayList<Place>()

    /** The samples, good from [from] until [to]. */
    val re: FloatArray get() = tape.re
    val im: FloatArray get() = tape.im
    var from = 0; private set
    var to = 0; private set

    /** What [found] is called for: which of the rows, the place of its first symbol's middle in [re] and [im], and as [CpmSync] measured it. */
    var row = 0; private set
    var at = 0.0; private set
    var turn = 0.0; private set
    var wider = 0f; private set
    var fit = 0f; private set
    var swapped = false; private set

    /** How many symbols are there from the row's first on: [after], or as many as were asked for. */
    var symbols = 0; private set

    /** The same place counted from the watch's first sample. */
    var time = 0.0; private set

    fun put(r: Float, q: Float) {
        tape.put(r, q)
        if (tape.count >= next + block + size + slack) search()
        if (waiting.isNotEmpty()) hand()
    }

    private fun search() {
        val origin = next - slack
        val p = tape.place(origin)
        if (p >= 0) for (k in syncs.indices) {
            val s = syncs[k]
            if (!s.find(tape.re, tape.im, p + (tape.count - origin).toInt(), p + slack, p + slack + block, least)) continue
            finds += Place(origin + (s.at - p), s.turn, s.wider, s.fit, k, s.swapped, after)
        }
        // In the order of time: the one held may be another row's, found behind these.
        finds.sortBy { it.at }
        for (f in finds) {
            val h = held
            if (h != null && abs(f.at - h.at) < apart) { if (f.fit > h.fit) held = f } else { if (h != null) waiting += h; held = f }
        }
        finds.clear()
        next += block
        held?.let { if (next - it.at >= size) { waiting += it; held = null } }
    }

    private fun hand() {
        var k = 0
        while (k < waiting.size) {
            val f = waiting[k]
            if (tape.count < f.at + tail(f.wanted)) { k++; continue }
            val origin = maxOf(0L, maxOf(f.at.toLong() - head, tape.count - tape.size))
            val p = tape.place(origin)
            from = p; to = p + (tape.count - origin).toInt()
            time = f.at; at = p + (f.at - origin); turn = f.turn; wider = f.wider; fit = f.fit; row = f.row; swapped = f.swapped; symbols = f.wanted
            val more = found(this)
            if (more > f.wanted && f.wanted < most) f.wanted = minOf(more, most) else waiting.removeAt(k)
        }
    }
}
