package com.allnetworktools.data.sdr

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * The blocks of one slot, from its symbols on a followed phase. A symbol tells by how many quarters of a turn it is
 * away from the one before: that is a code of its own, of four states, and the block's is another. They are read in
 * turns, each told what the other makes of every bit (serially concatenated codes; S. Benedetto, D. Divsalar, G.
 * Montorsi and F. Pollara, 1998): half the blocks come out at an Es/N0 of 3.5 dB, where comparing each symbol with the
 * one before, then decoding once, takes 6.3.
 */
internal class TetraBlocks {
    /**
     * Where a block lies in its slot: [first] of its coded bits from bit [at] on, the others from [rest] on. The bits
     * from [from] until [to] are known already ([known]) where they are not the block's: what stands right beside it
     * tells the quarter it starts from and ends on.
     */
    class Place(val type: Tetra.BlockType, val at: Int, val first: Int = type.type5, val rest: Int = 0, val from: Int = at, val to: Int = at + first, val known: FloatArray? = null) {
        val size = type.type5
        /** The slot's bit of each coded bit, in the code's order. */
        val bit = IntArray(size) { val i = order(it); if (i < first) at + i else rest + i - first }
        /** What the scrambling makes of each of them: turned over (-1) or not. */
        val sign = FloatArray(size)
        private var cell = 0

        fun scrambled(code: Int) {
            if (code == cell) return
            cell = code
            val s = Tetra.scramble(IntArray(size), code)
            for (i in 0 until size) sign[i] = if (s[order(i)] != 0) -1f else 1f
        }

        private fun order(i: Int) = type.a * (i + 1) % size
    }

    /**
     * How much each symbol of the slot favours each quarter of a turn, log-likelihoods but for a constant; the first
     * symbol is the one before the slot.
     */
    val points = FloatArray(4 * SYMBOLS)

    /**
     * What is known of each bit of the slot before its symbols are looked at, and what they say beyond that: the
     * logarithm of the odds of a one.
     */
    private val prior = FloatArray(Tetra.SLOT_BITS)
    private val heard = FloatArray(Tetra.SLOT_BITS)
    private val ahead = FloatArray(4 * SYMBOLS)
    private val behind = FloatArray(4 * SYMBOLS)

    /** The block's bits in the code's order: what the symbols say, and what the code makes of it beyond that. */
    private val coded = FloatArray(MOST)
    private val made = FloatArray(MOST)
    private val road = FloatArray(16 * (MOST * 2 / 3 + 1))
    private val back = FloatArray(16 * (MOST * 2 / 3 + 1))
    private val branch = FloatArray(4)
    private val bits = IntArray(MOST * 2 / 3)
    /** The weight of the word laid on the symbols from each quarter. */
    private val turned = FloatArray(4)

    /** What the symbols alone said of the last block's bits, unscrambled, in the code's order. */
    val alone = FloatArray(MOST)

    /** The block at [p], or null when there is none to be read there. */
    fun read(p: Place, scrambling: Int): IntArray? {
        val k = p.size
        p.scrambled(scrambling)
        p.known?.copyInto(prior, p.from)
        for (b in p.bit) prior[b] = 0f
        for (turn in 1..TURNS) {
            hear(p.from / 2, p.to / 2)
            if (p.first < k) hear(p.rest / 2, (p.rest + k - p.first) / 2)
            for (i in 0 until k) coded[i] = p.sign[i] * heard[p.bit[i]]
            if (turn == 1) coded.copyInto(alone, 0, 0, k)
            val best = decode(p.type.type2)
            if (Tetra.intact(p.type, bits)) {
                val info = bits.copyOf(p.type.type1)
                if (share(p, info, scrambling) >= SHARE) return info
            }
            // A block of something else, speech or encrypted, gets one try at the check and not five. (The
            // synchronisation block is too short to tell, and everything waits for it.)
            if (turn == 1 && p.type !== Tetra.BSCH) {
                var sum = 0f; var all = 0f
                for (i in 0 until k) { sum += coded[i]; all += abs(coded[i]) }
                if (2 * best - sum < LEAST * all) return null
            }
            for (i in 0 until k) prior[p.bit[i]] = WEIGH * p.sign[i] * made[i]
        }
        return null
    }

    /** A block of type [t] from what is known of its bits, unscrambled and in the code's order, alone. */
    fun read(t: Tetra.BlockType, soft: FloatArray): IntArray? {
        soft.copyInto(coded, 0, 0, t.type5)
        decode(t.type2)
        return if (Tetra.intact(t, bits)) bits.copyOf(t.type1) else null
    }

    /**
     * What the symbols say of the dibits [from] until [to], each between a symbol and the next: every road through the
     * four quarters weighed, forward and backward.
     */
    private fun hear(from: Int, to: Int) {
        val a = ahead; val b = behind; val p = points
        for (q in 0 until 4) { a[4 * from + q] = p[4 * from + q]; b[4 * to + q] = 0f }
        for (d in from until to) {
            // Steps of none, one, two and three quarters more than an eighth: 00, 01, 11 and 10.
            val h = prior[2 * d]; val l = prior[2 * d + 1]; val o = 4 * d
            for (q in 0 until 4) a[o + 4 + q] = both(both(a[o + q], a[o + ((q + 3) and 3)] + l), both(a[o + ((q + 2) and 3)] + h + l, a[o + ((q + 1) and 3)] + h)) + p[o + 4 + q]
        }
        for (d in to - 1 downTo from) {
            val h = prior[2 * d]; val l = prior[2 * d + 1]; val o = 4 * d
            val x0 = b[o + 4] + p[o + 4]; val x1 = b[o + 5] + p[o + 5]; val x2 = b[o + 6] + p[o + 6]; val x3 = b[o + 7] + p[o + 7]
            val a0 = a[o]; val a1 = a[o + 1]; val a2 = a[o + 2]; val a3 = a[o + 3]
            val s0 = both(both(a0 + x0, a1 + x1), both(a2 + x2, a3 + x3))
            val s1 = both(both(a0 + x1, a1 + x2), both(a2 + x3, a3 + x0))
            val s2 = both(both(a0 + x2, a1 + x3), both(a2 + x0, a3 + x1))
            val s3 = both(both(a0 + x3, a1 + x0), both(a2 + x1, a3 + x2))
            heard[2 * d] = both(s2 + l, s3) - both(s0, s1 + l)
            heard[2 * d + 1] = both(s1, s2 + h) - both(s0, s3 + h)
            b[o] = both(both(x0, x1 + l), both(x2 + h + l, x3 + h))
            b[o + 1] = both(both(x1, x2 + l), both(x3 + h + l, x0 + h))
            b[o + 2] = both(both(x2, x3 + l), both(x0 + h + l, x1 + h))
            b[o + 3] = both(both(x3, x0 + l), both(x1 + h + l, x2 + h))
        }
    }

    /**
     * The code's [n] bits by the best road to and from each of its 16 states, and what it makes of each coded bit
     * beyond what was heard of it. Returns the weight of the best road: the sum of the coded bits it takes for ones.
     * (Weighing all the roads and not the best alone: three times slower for under 0.1 dB.)
     */
    private fun decode(n: Int): Float {
        val a = road; val b = back; val g = branch
        a.fill(NEVER, 0, 16); a[0] = 0f
        for (t in 0 until n) {
            branches(t)
            val o = 16 * t; val q = o + 16
            for (s in 0 until 16) {
                // A state keeps the last bits: it comes from the one that held all but the newest, with either oldest.
                val x = a[o + (s shr 1)] + g[INTO[s]]; val y = a[o + (s shr 1) + 8] + g[INTO[s + 16]]
                a[q + s] = if (x > y) x else y
            }
        }
        b.fill(NEVER, 16 * n, 16 * n + 16); b[16 * n] = 0f
        for (t in n - 1 downTo 0) {
            branches(t)
            val o = 16 * t; val q = o + 16
            var i0 = NEVER; var i1 = NEVER
            var x0 = NEVER; var x1 = NEVER; var y0 = NEVER; var y1 = NEVER
            for (s in 0 until 16) {
                val to = (s shl 1) and 15; val c0 = OUT[2 * s]; val c1 = OUT[2 * s + 1]
                val u = b[q + to] + g[c0]; val v = b[q + to + 1] + g[c1]
                b[o + s] = if (u > v) u else v
                val f = a[o + s] + u; val h = a[o + s] + v
                if (f > i0) i0 = f
                if (h > i1) i1 = h
                if (c0 and 2 != 0) { if (f > x1) x1 = f } else if (f > x0) x0 = f
                if (c1 and 2 != 0) { if (h > x1) x1 = h } else if (h > x0) x0 = h
                if (c0 and 1 != 0) { if (f > y1) y1 = f } else if (f > y0) y0 = f
                if (c1 and 1 != 0) { if (h > y1) y1 = h } else if (h > y0) y0 = h
            }
            bits[t] = if (i1 > i0) 1 else 0
            val c = 3 * (t shr 1)
            if (t and 1 == 0) { made[c] = x1 - x0 - coded[c]; made[c + 1] = y1 - y0 - coded[c + 1] } else made[c + 2] = x1 - x0 - coded[c + 2]
        }
        return a[16 * n]
    }

    /**
     * What each pair of the mother code's first two bits weighs at step [t]: the first alone is sent at every other
     * step.
     */
    private fun branches(t: Int) {
        val c = 3 * (t shr 1); val g = branch
        if (t and 1 == 0) { g[1] = coded[c + 1]; g[2] = coded[c] } else { g[1] = 0f; g[2] = coded[c + 2] }
        g[3] = g[1] + g[2]
    }

    /**
     * The block [info] sent again and laid on the symbols: what they say for it, out of what they say for the quarter
     * nearest to each. The steps add up, so that one wrong bit turns every symbol after it: a wrong word seldom looks
     * right, its check sum good or not. (Right words: over 0.93 at 2.5 dB; at 3.5 dB one wrong word in 100 reaches 0.8,
     * of someone else's bits one in 1500, and its check sum must still be good.) The phase followed may itself slip by a
     * quarter where the signal fades for a moment: each time takes [SLIP] off.
     */
    private fun share(p: Place, info: IntArray, scrambling: Int): Float {
        val sent = Tetra.encodeBlock(p.type, info, scrambling)
        var most = 0f
        for (part in 0..1) {
            val n = (if (part == 0) p.first else p.size - p.first) / 2
            if (n == 0) break
            val at = (if (part == 0) p.at else p.rest) / 2
            for (s in at..at + n) most += max(max(points[4 * s], points[4 * s + 1]), max(points[4 * s + 2], points[4 * s + 3]))
        }
        var said = 0f
        for (part in 0..1) {
            val n = (if (part == 0) p.first else p.size - p.first) / 2
            if (n == 0) break
            val at = (if (part == 0) p.at else p.rest) / 2; val from = if (part == 0) 0 else p.first
            var q = 0
            for (start in 0 until 4) turned[start] = points[4 * at + start]
            for (d in 0 until n) {
                val best = max(max(turned[0], turned[1]), max(turned[2], turned[3]))
                q = (q + quarters(sent[from + 2 * d], sent[from + 2 * d + 1])) and 3
                for (start in 0 until 4) turned[start] = max(turned[start], best - SLIP * most) + points[4 * (at + d + 1) + ((start + q) and 3)]
            }
            said += max(max(turned[0], turned[1]), max(turned[2], turned[3]))
        }
        return said / most
    }

    /** ln(e^[a] + e^[b]), from a table. */
    private fun both(a: Float, b: Float): Float { val d = a - b; return if (d >= 0) a + more(d) else b + more(-d) }
    private fun more(d: Float): Float = if (d < 8) MORE[(d * 16).toInt()] else 0f

    companion object {
        /** A slot's symbols, and the one before them. */
        const val SYMBOLS = Tetra.SLOT_BITS / 2 + 1
        /** The longest block's coded bits (SCH/F). */
        private val MOST = Tetra.SCH_F.type5
        private const val TURNS = 5
        /**
         * The share of what was heard that the best word must explain after the first turn: signalling does but for
         * less than 1 block in 50 at 3 dB and 1 in 500 from 5 dB up, other bits explain 0.90 (half of them) at 5 dB and
         * 0.86 at 10.
         */
        private const val LEAST = 0.89f
        private const val SHARE = 0.8f
        private const val SLIP = 0.06f
        /** The best road alone is too sure of itself: what it says is taken for less. */
        private const val WEIGH = 0.7f
        private const val NEVER = -1e30f

        /** How many quarters of a turn a dibit adds to the eighth each symbol makes. */
        fun quarters(high: Int, low: Int) = if (high == 0) low else 3 - low

        /**
         * The two bits sent of each branch, by the state it leaves and its bit, and by the state it enters, with a 0
         * then a 1 for its oldest bit.
         */
        private val OUT = IntArray(32) { Tetra.outputs(it shr 1, it and 1) shr 2 }
        private val INTO = IntArray(32) { val s = it and 15; OUT[2 * ((s shr 1) + (it and 16) / 2) + (s and 1)] }
        private val MORE = FloatArray(128) { ln(1 + exp(-(it + 0.5) / 16)).toFloat() }
    }
}

/**
 * Cuts a carrier's symbols in slots and reads them: where the training sequences come back every 255 symbols, the slots
 * begin. They are read from the first symbol kept on, whatever the time it took to see that. A cell's blocks are
 * scrambled with its codes, so that they are read once a synchronisation burst gave these; its timeslot and frame
 * numbers also number the slots that follow, the downlink being continuous.
 */
internal class TetraSlots(private val onEvent: (TetraEvent) -> Unit) {
    private val blocks = TetraBlocks()

    // The blocks' places: a slot's two halves, or the whole of it; the synchronisation block between the frequency
    // correction field (80 bits: ones at both ends) and its training sequence.
    private val first = TetraBlocks.Place(Tetra.SCH_HD, Tetra.NB_BLOCK1)
    private val second = TetraBlocks.Place(Tetra.SCH_HD, Tetra.SB_BLOCK2)
    private val whole = TetraBlocks.Place(Tetra.SCH_F, Tetra.NB_BLOCK1, 216, Tetra.SB_BLOCK2)
    private val sync = TetraBlocks.Place(
        Tetra.BSCH, Tetra.SB_BLOCK1, from = Tetra.SB_BLOCK1 - 80, to = Tetra.SB_BLOCK1 + 120 + Tetra.Y_SYNC.size,
        known = FloatArray(80 + 120 + Tetra.Y_SYNC.size) { i ->
            val one = when { i < 80 -> i < 8 || i >= 72; i < 200 -> false; else -> Tetra.Y_SYNC[i - 200] != 0 }
            if (one) 20f else -20f
        },
    )

    // The symbols kept, on the followed phase, each weighed by twice its amplitude over the noise's power: what is laid
    // on them is a log-likelihood.
    private val re = FloatArray(STORE)
    private val im = FloatArray(STORE)
    private var n = 0
    /** The number of the first one, counted from the receiver's start. */
    private var base = 0L

    /**
     * How well a normal training sequence fits at each place a slot may begin at, over the last slots; then the same
     * for a carrier taken 1 to 3 quarters of a turn a symbol away.
     */
    private val rhythm = Array(4) { FloatArray(SLOT) }
    private var looked = 0L
    /** The place found in [rhythm], or -1, and the number of the first symbol of the next slot to be read. */
    private var start = -1
    private var next = 0L
    /** Whether a block was read on this carrier. */
    private var heard = false
    /** How many symbols came since the slots were last seen, and since a block was last read. */
    private var lost = 0
    private var mute = 0

    private var scrambling: Int? = null
    /** The first symbol of the last synchronisation burst's slot, and which of a multiframe's 72 slots it is. */
    private var anchor: Long? = null
    private var anchorSlot = 0

    /** The carrier is given up: no slots in a second of symbols, or no block in ten. */
    val hopeless: Boolean get() = lost > SEEN || mute > READ

    /** Another carrier, or the same found again: its first symbol has number [at]. */
    fun start(at: Long) {
        base = at; n = 0; looked = at
        for (r in rhythm) r.fill(0f)
        start = -1; heard = false; lost = 0; mute = 0
        kept.clear()
    }

    /**
     * The next [count] symbols. Returns 0, or how many quarters of a turn a symbol the carrier must be moved by, as it
     * was found a multiple of 4.5 kHz away.
     */
    fun add(x: FloatArray, y: FloatArray, count: Int): Int {
        if (n + count > STORE) {
            val drop = if (start < 0) count else min(n, (next - SLOT - base).toInt())
            System.arraycopy(re, drop, re, 0, n - drop); System.arraycopy(im, drop, im, 0, n - drop)
            n -= drop; base += drop; looked = max(looked, base)
        }
        System.arraycopy(x, 0, re, n, count); System.arraycopy(y, 0, im, n, count)
        n += count; lost += count; mute += count
        val aside = rhythm()
        if (aside != 0) turnBack(aside)
        if (start >= 0) while (next + SLOT <= base + n) { if (next > base) slot((next - base).toInt()); next += SLOT }
        return aside
    }

    /**
     * Looks for the place of the slots in the symbols that came; what comes back tells that it was found with the
     * carrier [add]'s answer away.
     */
    private fun rhythm(): Int {
        var whole = start < 0
        while (looked + NORMAL.n <= base + n) {
            val i = (looked - base).toInt(); val m = Math.floorMod(looked - NORMAL_AT, SLOT.toLong()).toInt()
            for (a in 0..(if (start < 0) 3 else 0)) rhythm[a][m] = rhythm[a][m] * 0.9f + max(fit(i, NORMALS[a]), fit(i, HALVES[a]))
            if (m == (start + SLOT / 2) % SLOT) whole = true
            looked++
        }
        // Once found, the place is compared with the others when a slot has been added to all alike: the first ones of
        // a burst after a silence would stand out.
        if (!whole) return 0
        // Before that, chance alone makes a place stand out.
        if (looked - base < 4 * SLOT && start < 0) return 0
        var at = place(rhythm[0]); var aside = 0
        if (at < 0 && start < 0) for (a in 1..3) { val p = place(rhythm[a]); if (p >= 0 && rhythm[a][p] > 1.25f * rhythm[0].max()) { at = p; aside = a } }
        if (at < 0) return 0
        lost = 0
        if (at != start) {
            // From the first symbol kept on; or from the first slot not read yet, once one was or when the place only
            // moved by a little.
            val little = start >= 0 && (abs(at - start) <= 2 || abs(at - start) >= SLOT - 2)
            val from = if (heard || little) max(base + 1, next - SLOT / 2) else base + 1
            next = from + Math.floorMod(at - from, SLOT.toLong())
            start = at
            kept.clear()
        }
        return aside
    }

    /**
     * The place that stands out in [r], or -1. Well above the next one; or, in an idle cell whose slots all carry the
     * same bits, where one of them may look like a training sequence each time, above the mean of all.
     */
    private fun place(r: FloatArray): Int {
        var top = 0; var second = 0f; var sum = 0f
        for (m in 0 until SLOT) { if (r[m] > r[top]) top = m; sum += r[m] }
        for (m in 0 until SLOT) if (abs(m - top) in 2..SLOT - 2 && r[m] > second) second = r[m]
        return if (r[top] > 1.25f * second || r[top] > 2 * sum / SLOT) top else -1
    }

    /** Turns the symbols kept back by [a] quarters each more than the one before, up to the last. */
    private fun turnBack(a: Int) {
        for (i in 0 until n) {
            val x = re[i]; val y = im[i]
            when (a * (n - i) and 3) { 1 -> { re[i] = -y; im[i] = x }; 2 -> { re[i] = -x; im[i] = -y }; 3 -> { re[i] = y; im[i] = -x } }
        }
        rhythm[a].copyInto(rhythm[0])
    }

    /** How well the symbols from [i] on lie on a training sequence, whatever its first one's quarter. */
    private fun fit(i: Int, w: Word): Float {
        var a = 0f; var b = 0f
        for (k in 0 until w.n) { a += re[i + k] * w.re[k] + im[i + k] * w.im[k]; b += im[i + k] * w.re[k] - re[i + k] * w.im[k] }
        return sqrt(a * a + b * b)
    }

    /** What [fit] would say were each of them right on it. */
    private fun length(i: Int, w: Word): Float { var s = 0f; for (k in i until i + w.n) s += hypot(re[k], im[k]); return s }

    /** The slot whose first symbol is the [i]th kept. */
    private fun slot(i: Int) {
        val p = blocks.points
        var power = 0f
        for (k in 0 until TetraBlocks.SYMBOLS) {
            val x = re[i - 1 + k]; val y = im[i - 1 + k]
            if (k in EDGE until TetraBlocks.SYMBOLS - EDGE) power += x * x + y * y
            // The points lie on the diagonals.
            val a = (x + y) * HALF; val b = (y - x) * HALF
            p[4 * k] = a; p[4 * k + 1] = b; p[4 * k + 2] = -a; p[4 * k + 3] = -b
        }
        // Nothing was sent: some carriers stop between their slots. (The slot's ends share their weight with those
        // beside it.)
        if (power < QUIET * (TetraBlocks.SYMBOLS - 2 * EDGE)) return
        val full = fit(i + NORMAL_AT, NORMAL); val half = fit(i + NORMAL_AT, HALF_SLOTS)
        // (The longer sequence, brought down to the others' length.)
        val other = fit(i + SYNC_AT, SYNC) * sqrt(NORMAL.n / SYNC.n.toFloat())
        if (other > full && other > half) { synchronisation(i); return }
        val code = scrambling ?: return
        // A block that fails is a damaged one, and a slot traffic, only where the training sequence is there beyond
        // doubt.
        val sure = max(full, half) > SURE * length(i + NORMAL_AT, NORMAL)
        if (half > full) {
            val a = blocks.read(first, code)
            if (a != null || sure) block(a)
            // The second half: signalling too (SCH/HD, BNCH), or traffic when a traffic slot's first half was stolen,
            // so only passed on when intact, for its PDUs, and kept out of the error rate: a failure there is not
            // known to be a damaged block, so counting the successes alone would lower the rate.
            blocks.read(second, code)?.let { block(it, counted = false) }
        } else {
            val f = blocks.read(whole, code)
            // Training 1 is also a traffic slot (speech or circuit data): not a signalling block, so not counted as
            // damaged when it fails, but as traffic (issue #41).
            if (f != null) block(f) else if (sure) timeslot(base + i)?.let { onEvent(TetraEvent.Traffic(it)) }
        }
    }

    private fun block(info: IntArray?, counted: Boolean = true) {
        if (info != null) { heard = true; mute = 0 }
        onEvent(TetraEvent.Block(info != null, info?.let(Tetra::parseMacs).orEmpty(), counted))
    }

    private fun synchronisation(i: Int) {
        val sure = fit(i + SYNC_AT, SYNC) > SURE * length(i + SYNC_AT, SYNC)
        val b = blocks.read(sync, Tetra.SCRAMB_BSCH)
        val s = if (b != null) Tetra.parseSync(b) else if (scrambling == null) together(base + i) else null
        if (s != null) {
            heard = true; mute = 0
            kept.clear()
            scrambling = Tetra.cellScrambling(s.mcc, s.mnc, s.colour)
            anchor = base + i; anchorSlot = 4 * (s.frame - 1) + s.timeslot - 1
            onEvent(TetraEvent.Cell(s))
        }
        val code = scrambling ?: return
        val a = blocks.read(second, code)
        if (a != null || s != null || sure) block(a)
    }

    /**
     * The timeslot (1 to 4) of the slot that begins at symbol [at], from the last synchronisation burst: null when
     * there was none, when the slot is not a whole number of slots after it, or in frame 18, which only carries
     * control.
     */
    private fun timeslot(at: Long): Int? {
        val d = at - (anchor ?: return null)
        val k = Math.floorDiv(d + SLOT / 2, SLOT.toLong())
        if (abs(d - k * SLOT) > 2) return null
        val slot = Math.floorMod(anchorSlot + k, 72L).toInt()
        return if (slot / 4 == 17) null else slot % 4 + 1
    }

    /** A synchronisation block that did not read: the number of its slot's first symbol, and what its symbols said. */
    private class Kept(val at: Long, val soft: FloatArray)
    private val kept = ArrayDeque<Kept>()

    /**
     * The synchronisation blocks that did not read alone, added up with the one at [at], the last of them, while the
     * cell is not known. They differ by their counters only, whose steps are known from the slots between them: for
     * each multiframe the last one could be in, the bits the others' counters turn over are turned back (the code is
     * linear), and the sum must read with every counter at zero. Six of them, six seconds, name half the cells at 0.5
     * dB, where each alone takes 3 dB.
     */
    private fun together(at: Long): Tetra.Sync? {
        kept.addLast(Kept(at, blocks.alone.copyOf(Tetra.BSCH.type5)))
        if (kept.size > 8) kept.removeFirst()
        if (kept.size < 2) return null
        val sum = FloatArray(Tetra.BSCH.type5)
        for (m in 1..60) {
            val last = 72L * (m - 1) + 68 + slotOf(m) - 1
            sum.fill(0f)
            var used = 0
            for (k in kept) {
                val slot = Math.floorMod(last - Math.floorDiv(at - k.at + SLOT / 2, SLOT.toLong()), 60 * 72L).toInt()
                // A block is only sent in one slot of frame 18, by its multiframe.
                if (slot % 72 != 67 + slotOf(slot / 72 + 1)) continue
                val c = COUNTERS[slot / 72]
                for (i in sum.indices) sum[i] += c[i] * k.soft[i]
                used++
            }
            if (used < 2) continue
            val b = blocks.read(Tetra.BSCH, sum) ?: continue
            if (Tetra.value(b, 10, 13) == 0) return Tetra.parseSync(b).copy(timeslot = slotOf(m), frame = 18, multiframe = m)
        }
        return null
    }

    /**
     * The symbols of a training sequence, from the one before it on, each [aside] quarters of a turn further than sent.
     */
    private class Word(bits: IntArray, aside: Int = 0) {
        val n = bits.size / 2 + 1
        val re = FloatArray(n)
        val im = FloatArray(n)
        init {
            var q = 0
            for (i in 0 until n) {
                if (i > 0) q += aside + TetraBlocks.quarters(bits[2 * i - 2], bits[2 * i - 1])
                re[i] = floatArrayOf(1f, 0f, -1f, 0f)[q and 3]; im[i] = floatArrayOf(0f, 1f, 0f, -1f)[q and 3]
            }
        }
    }

    private companion object {
        /** Symbols in a slot. */
        const val SLOT = Tetra.SLOT_BITS / 2
        /**
         * What is waited for before a carrier without slots, or without a block that reads, is given up: 0.85 and 10 s.
         * All that came is kept until then.
         */
        const val SEEN = 15_360
        const val READ = 180_000
        const val STORE = SEEN + 1_024
        const val HALF = 0.70710677f
        /** The mean square of a symbol kept, under which its slot held nothing: about 8 at 0 dB, 0.4 on noise alone. */
        const val QUIET = 2f
        const val EDGE = 32
        /**
         * How much of its symbols' length a training sequence must explain to be one beyond doubt: 0.8 at 3 dB, some
         * 0.3 for anything else.
         */
        const val SURE = 0.6f

        val NORMALS = Array(4) { Word(Tetra.N_TRAIN, it) }
        val HALVES = Array(4) { Word(Tetra.P_TRAIN, it) }
        val NORMAL = NORMALS[0]
        val HALF_SLOTS = HALVES[0]
        val SYNC = Word(Tetra.Y_SYNC)
        /**
         * The symbol before the training sequence of a normal slot, and of a synchronisation burst's, from the slot's
         * first.
         */
        const val NORMAL_AT = (Tetra.NB_BLOCK1 + 230) / 2 - 1
        const val SYNC_AT = (Tetra.SB_BLOCK1 + 120) / 2 - 1

        /** The timeslot of frame 18 that holds the synchronisation block in multiframe [m] (1 to 60). */
        fun slotOf(m: Int) = 4 - (m + 1) % 4
        /**
         * What the counters of each multiframe's synchronisation block turn over (-1) among its coded bits, in the
         * code's order.
         */
        val COUNTERS = Array(60) { m ->
            fun coded(s: IntArray) = Tetra.deinterleave(Tetra.encodeBlock(Tetra.BSCH, s, Tetra.SCRAMB_BSCH), Tetra.BSCH.type5, Tetra.BSCH.a)
            val none = coded(IntArray(60)); val some = coded(Tetra.syncBits(Tetra.Sync(0, slotOf(m + 1), 18, m + 1, 0, 0)))
            FloatArray(none.size) { if (some[it] != none[it]) -1f else 1f }
        }
    }
}

/**
 * Where a TETRA carrier is in the spectrum of a channel, to a bin: its shape, its two neighbours' 25 kHz away and a
 * flat floor are fitted together at every place the radio's crystal may put it, and the likeliest place kept. A
 * neighbour 30 dB stronger does not hide it.
 */
internal class TetraCarrier(private val n: Int, private val rate: Double, reachHz: Double, edgeHz: Double) {
    private val bin = rate / n
    private val reach = (reachHz / bin).toInt()
    private val edge = (edgeHz / bin).toInt()
    private val wide = 2 * edge + 1
    /** The carrier and its two neighbours, as sent, by the bins from the carrier's own; then the floor. */
    private val shape = Array(4) { s -> FloatArray(2 * (edge + reach) + 1) { if (s == 3) 1f else raised((it - edge - reach) * bin - (if (s == 1) 25_000 else if (s == 2) -25_000 else 0)) } }
    private val y = FloatArray(wide)
    private val m = FloatArray(wide)
    private val w = FloatArray(wide)
    private val g = Array(4) { DoubleArray(5) }
    private val amp = DoubleArray(4)

    /** The carrier's place, in bins. */
    var at = 0
        private set

    /**
     * Looks at [power] (the bins of an FFT, the channel's filter taken out): whether something of that shape stands a
     * tenth over the floor.
     */
    fun find(power: FloatArray): Boolean {
        var mean = 0f
        for (i in 0 until wide) { y[i] = power[(i - edge) and (n - 1)]; mean += y[i] / wide }
        if (mean <= 0f) return false
        for (i in 0 until wide) y[i] = y[i] / mean + 1e-6f
        var least = Double.MAX_VALUE
        var found = false
        for (f in -reach..reach) {
            val o = reach - f
            y.copyInto(m)
            repeat(3) {
                // Least squares, each bin weighed by what the last pass found there: its spread is as large.
                for (i in 0 until wide) w[i] = 1 / (m[i] * m[i])
                for (a in 0..3) for (b in a..4) {
                    var v = 0f
                    val p = shape[a]
                    if (b == 4) for (i in 0 until wide) v += p[o + i] * y[i] * w[i] else { val q = shape[b]; for (i in 0 until wide) v += p[o + i] * q[o + i] * w[i] }
                    g[a][b] = v.toDouble(); if (b < 4) g[b][a] = v.toDouble()
                }
                solve()
                for (i in 0 until wide) m[i] = max(1e-4, amp[0] * shape[0][o + i] + amp[1] * shape[1][o + i] + amp[2] * shape[2][o + i] + amp[3]).toFloat()
            }
            if (amp[0] <= 0.1 * amp[3]) continue
            var l = 0.0
            for (i in 0 until wide) l += ln(m[i]) + y[i] / m[i]
            if (l < least) { least = l; at = f; found = true }
        }
        return found
    }

    /** The four shapes' heights, none under zero: each in turn against the others. */
    private fun solve() {
        amp.fill(0.0)
        repeat(40) { for (a in 0..3) { var v = g[a][4]; for (b in 0..3) if (b != a) v -= g[a][b] * amp[b]; amp[a] = max(0.0, v / (g[a][a] + 1e-30)) } }
    }

    /** A carrier's power [hz] away from its middle. */
    private fun raised(hz: Double): Float { val x = abs(hz) / Tetra.SYMBOL_RATE; return if (x < 0.325) 1f else if (x > 0.675) 0f else (0.5 + 0.5 * cos(PI * (x - 0.325) / 0.35)).toFloat() }
}

/**
 * π/4-DQPSK at 4 samples per symbol, 72 kHz of I/Q wide enough for a carrier off tune: found in a quarter of a second
 * of signal, which is then read from its start, and followed with its phase and its symbols' places, however weak,
 * whether it is sent all the time or stops between its slots.
 */
class TetraDemod(onEvent: (TetraEvent) -> Unit) {
    private val slots = TetraSlots(onEvent)

    // What came and is not done with.
    private val zr = FloatArray(ROOM)
    private val zi = FloatArray(ROOM)
    private var n = 0
    /** Where the filter of the next symbol begins in it, and that symbol's number. */
    private var at = 8.0
    private var number = 0L

    /** The carrier: followed or looked for, its turn a sample, and its phase at the first sample kept. */
    private var tuned = false
    private var turn = 0.0
    private var phase = 0.0
    /**
     * How many samples the symbols drift by from one block to the next, the radio's clock being off: kept up through the
     * silences.
     */
    private var slip = 0.0

    /**
     * The matched filter at 16 places between two samples, and the one in use turned with the carrier, so that it is
     * always centred on it.
     */
    private val filters = Array(FINE) { Tetra.rrc(SPS, late = it / FINE.toDouble()) }
    private val fr = FloatArray(filters[0].size)
    private val fi = FloatArray(filters[0].size)

    private val find = TetraCarrier(FFT, RATE, 11_000.0, 27_000.0)
    private val fft = Fft(FFT)
    private val window = FloatArray(FFT) { (0.5 - 0.5 * cos(2 * PI * it / FFT)).toFloat() }
    private val spectrum = FloatArray(FFT)
    private val line = Fft(LINE)
    private val xr = FloatArray(LINE)
    private val xi = FloatArray(LINE)

    private val track = PhaseTrack(BLOCK, AHEAD, 12, four = true, move = 5f)
    private val sr = FloatArray(BLOCK + AHEAD)
    private val si = FloatArray(BLOCK + AHEAD)
    /** What each stretch of symbols that shares a weight holds, a symbol. */
    private val held = DoubleArray((BLOCK + AHEAD) / STRETCH)
    /** The symbols' mean power, and half the mean square of its step from one to the next. */
    private var mean = 0.0
    private var spread = 0.0

    private var powerSum = 0.0
    private var powerN = 0

    /** The carrier's offset, Hz. */
    val offsetHz: Double get() = turn * RATE / (2 * PI)

    /** Mean power of the carrier, or of its channel while there is none, since the last call: dB of full scale. */
    internal fun takePowerDb(): Double { val v = if (powerN > 0) 10 * log10(powerSum / powerN + 1e-15) else -150.0; powerSum = 0.0; powerN = 0; return v }

    fun feed(re: FloatArray, im: FloatArray, count: Int) {
        var off = 0
        while (off < count) {
            val k = min(count - off, ROOM - n)
            System.arraycopy(re, off, zr, n, k); System.arraycopy(im, off, zi, n, k)
            n += k; off += k
            while (true) if (tuned) { if (n - at < (BLOCK + AHEAD + 10) * SPS) break; follow() } else { if (n - at < (LINE + 10) * SPS) break; search() }
            val done = at.toInt() - 8
            System.arraycopy(zr, done, zr, 0, n - done); System.arraycopy(zi, done, zi, 0, n - done)
            n -= done; at -= done; phase = Math.IEEEremainder(phase + turn * done, 2 * PI)
        }
    }

    /**
     * The carrier in the next [LINE] symbols: coarsely where the spectrum has a TETRA carrier's shape, then from the
     * fourth power of the symbols, which draws a line whatever they say. They are then read like the others.
     */
    private fun search() {
        val s = at.toInt(); val end = s + LINE * SPS
        spectrum.fill(0f)
        var pieces = 0
        for (o in s..end - FFT step FFT / 2) {
            for (i in 0 until FFT) { xr[i] = zr[o + i] * window[i]; xi[i] = zi[o + i] * window[i] }
            fft.forward(xr, xi)
            for (i in 0 until FFT) spectrum[i] += xr[i] * xr[i] + xi[i] * xi[i]
            pieces++
        }
        var power = 0.0
        for (b in -CHANNEL..CHANNEL) power += spectrum[b and (FFT - 1)]
        for (i in 0 until FFT) spectrum[i] /= LEFT[i]
        if (find.find(spectrum)) {
            turn = 2 * PI * find.at / FFT; phase = 0.0
            places(s, end)
            if (fourth()) { tuned = true; slip = 0.0; track.reset(); slots.start(number); return }
        }
        at = s + LINE / 2.0 * SPS; number += LINE / 2
        powerSum += power / (pieces * FFT * 0.375 * FFT) * LINE / 2; powerN += LINE / 2
    }

    /** The symbols' places between [s] and [end]: their power goes up and down once a symbol. */
    private fun places(s: Int, end: Int) {
        val h = filters[0]
        turned(h)
        var a = 0.0; var b = 0.0
        for (q in s until end) {
            var x = 0f; var y = 0f
            for (i in h.indices) { x += zr[q + i] * fr[i] - zi[q + i] * fi[i]; y += zr[q + i] * fi[i] + zi[q + i] * fr[i] }
            val p = x * x + y * y
            when ((q - s) and 3) { 0 -> a += p; 1 -> b += p; 2 -> a -= p; else -> b -= p }
        }
        val f = atan2(b, a) / (2 * PI) * SPS
        at = s + if (f < 0) f + SPS else f
    }

    /**
     * The carrier to a fraction of a hertz, but for a multiple of 4.5 kHz: whether the line that the symbols' fourth
     * power draws stands out. The symbols' power is measured on the way. A signal too strong for the radio's range is
     * cut square and draws another line, in the middle of the channel once its symbols' steps are left in: the next
     * one is then taken, if it is of the same order.
     */
    private fun fourth(): Boolean {
        symbols(at, LINE, xr, xi)
        mean = 0.0; spread = 0.0
        var before = 0f
        for (i in 0 until LINE) {
            val a = xr[i]; val b = xi[i]; val p = a * a + b * b
            mean += p; if (i > 0) spread += (p - before) * (p - before) / 2; before = p
            val x = (a * a - b * b); val y = 2 * a * b
            xr[i] = (x * x - y * y) / (p + 1e-20f); xi[i] = 2 * x * y / (p + 1e-20f)
        }
        mean /= LINE; spread /= LINE
        line.forward(xr, xi)
        var top = 0; var sum = 0.0
        for (i in 0 until LINE) { xr[i] = xr[i] * xr[i] + xi[i] * xi[i]; sum += xr[i]; if (xr[i] > xr[top]) top = i }
        if (xr[top] * LINE <= 16 * sum) return false
        val square = Math.round(-(4 * turn * SPS + PI) / (2 * PI) * LINE).toInt()
        if (((top - square + 2) and (LINE - 1)) <= 4) {
            var other = (top + LINE / 2) and (LINE - 1)
            for (d in 4..LINE - 4) { val i = (top + d) and (LINE - 1); if (xr[i] > xr[other]) other = i }
            if (xr[other] > 0.2f * xr[top] && xr[other] * LINE > 64 * sum) top = other
        }
        // Between two bins the line is shared between them.
        val l = sqrt(xr[(top + LINE - 1) and (LINE - 1)]); val r = sqrt(xr[(top + 1) and (LINE - 1)]); val c = sqrt(xr[top])
        val f = (if (top >= LINE / 2) top - LINE else top) + if (r > l) r / (r + c) else -l / (l + c)
        turn += 2 * PI * f / LINE / 4 / SPS
        return true
    }

    /**
     * [count] symbols whose filters begin at [from] and every [SPS] samples after, off the carrier, and each an eighth
     * of a turn back more than the one before.
     */
    private fun symbols(from: Double, count: Int, outR: FloatArray, outI: FloatArray) {
        val fine = floor(from * FINE + 0.5).toInt(); val q0 = fine / FINE
        val h = filters[fine % FINE]
        turned(h)
        val a = phase + turn * q0
        var c = cos(a); var s = -sin(a)
        val step = turn * SPS + PI / 4
        val dc = cos(step); val ds = -sin(step)
        for (k in 0 until count) {
            val q = q0 + k * SPS
            var x = 0f; var y = 0f
            for (i in h.indices) { x += zr[q + i] * fr[i] - zi[q + i] * fi[i]; y += zr[q + i] * fi[i] + zi[q + i] * fr[i] }
            outR[k] = (x * c - y * s).toFloat(); outI[k] = (x * s + y * c).toFloat()
            val t = c * dc - s * ds; s = c * ds + s * dc; c = t
        }
    }

    private fun turned(h: FloatArray) { for (i in h.indices) { fr[i] = (h[i] * cos(turn * i)).toFloat(); fi[i] = (-h[i] * sin(turn * i)).toFloat() } }

    /**
     * The next [BLOCK] symbols, on the phase their carrier has at each; the carrier and the symbols' places are then
     * set right for the ones after.
     */
    private fun follow() {
        symbols(at, BLOCK + AHEAD, sr, si)
        // Of a signal S in a noise N, the power is S + N on average and varies by 2SN + N² from one symbol to the next:
        // N is the same whatever S does meanwhile, as in a carrier that stops between its slots or fades. What each
        // stretch of symbols holds beyond it is its signal, and gives its weight: none when there is none, and the
        // phase then stays as it was.
        for (k in 0 until BLOCK) {
            val p = sr[k] * sr[k] + si[k] * si[k]; val q = sr[k + 1] * sr[k + 1] + si[k + 1] * si[k + 1]
            mean += (p - mean) * SLOW; spread += ((q - p) * (q - p) / 2 - spread) * SLOW
        }
        val noise = mean - sqrt(max(0.0, mean * mean - spread))
        var top = 0.0
        for (j in held.indices) {
            var p = 0.0
            for (k in j * STRETCH until (j + 1) * STRETCH) p += sr[k] * sr[k] + si[k] * si[k]
            held[j] = p / STRETCH
            top = max(top, held[j])
        }
        // Over 17 dB, what is left is the filters' own error and not noise: as much for all, so that a stretch only
        // half sent does not weigh more than a whole one.
        val floor = max(noise, 0.02 * top)
        var least = Double.MAX_VALUE; var most = 0.0
        for (j in held.indices) {
            val s = max(0.0, held[j] - noise)
            if (j < BLOCK / STRETCH) { powerSum += (s / SPS + noise * SEEN) * STRETCH; powerN += STRETCH; least = min(least, s); most = max(most, s) }
            val g = if (s > 0) (2 * sqrt(s) / floor).toFloat() else 0f
            for (k in j * STRETCH until (j + 1) * STRETCH) { sr[k] *= g; si[k] *= g }
        }
        val slope = track.follow(sr, si, 1f)
        for (k in 0 until BLOCK) {
            val c = cos(track.phase[k]).toFloat(); val s = sin(track.phase[k]).toFloat()
            val x = sr[k]; val y = si[k]
            sr[k] = x * c + y * s; si[k] = y * c - x * s
        }
        val aside = slots.add(sr, si, BLOCK)
        var move = 0.0; var late = 0.0
        // Left as they are by a block that holds no signal all along.
        if (least > 0.3 * max(noise, most)) {
            move = 0.5 * slope / SPS
            // The symbols' places: as much power a quarter of a symbol early as late.
            val early = power(at - 1); val after = power(at + 1)
            late = (1.2 * (after - early) / (after + early)).coerceIn(-0.25, 0.25)
            slip = (slip + SLIPPING * late).coerceIn(-0.03, 0.03)
        }
        if (aside != 0) move += PI / 2 / SPS * if (aside == 1) 1 else if (aside == 3) -1 else if (turn > 0) -2 else 2
        val to = at + BLOCK * SPS
        turn += move; phase = Math.IEEEremainder(phase - move * to, 2 * PI)
        at = to + late + slip; number += BLOCK
        if (slots.hopeless) tuned = false
    }

    /** What [BLOCK] symbols hold whose filters begin at [from]. */
    private fun power(from: Double): Double {
        symbols(from, BLOCK, sr, si)
        var p = 0.0
        for (k in 0 until BLOCK) p += sr[k] * sr[k] + si[k] * si[k]
        return p
    }

    companion object {
        const val SPS = 4
        private const val RATE = 72_000.0
        private const val ROOM = 1 shl 15
        private const val FINE = 16
        private const val FFT = 256
        /** Symbols a carrier is looked for in: 0.23 s. */
        private const val LINE = 4096
        /** Symbols whose phase is found at once, and how many after them help. */
        private const val BLOCK = 128
        private const val AHEAD = 64
        /** Symbols that share a weight. */
        private const val STRETCH = 32
        /** How fast the noise is followed: over some 0.1 s. */
        private const val SLOW = 1 / 1500.0
        /**
         * How fast the symbols' drift is learnt: in some 0.7 s. (A crystal 20 ppm off makes 0.01 sample a block, 0.08
         * from one burst to the next of a carrier sent in one slot of four.)
         */
        private const val SLIPPING = 0.005
        /**
         * The bins of the channel whose power is told while no carrier is found, and what of the noise a symbol's
         * filter lets through counts in it.
         */
        private const val CHANNEL = 37
        private const val SEEN = 0.29
        /** What the filter before leaves of each bin. */
        private val LEFT = kaiserLowPass(TetraReceiver.TAPS, TetraReceiver.CUT, TetraReceiver.DOWN_DB).let { h ->
            FloatArray(FFT) { b ->
                var x = 0.0; var y = 0.0
                for (i in h.indices) { val a = 2 * PI * min(b, FFT - b) / FFT / 4 * i; x += h[i] * cos(a); y += h[i] * sin(a) }
                (x * x + y * y).toFloat()
            }
        }
    }
}

/**
 * A TETRA carrier from the radio's bytes: the channel [offsetHz] from the tuning brought to 0 Hz and narrowed to 72 kHz
 * (the radio tuned a quarter of the rate below, as the other tools), demodulated. The filter leaves a carrier whole 20
 * ppm off tune (7.8 kHz at 390 MHz), and its neighbours' edge with it: [TetraDemod]'s own, centred on the carrier it
 * found, leaves them out.
 */
class TetraReceiver(onEvent: (TetraEvent) -> Unit) {
    private val d1 = Decimator(8, 0.045, taps = 48)
    private val d2 = FloatDecimator(4, CUT, TAPS, DOWN_DB)
    private val demod = TetraDemod(onEvent)
    private val aR = FloatArray(65536); private val aI = FloatArray(65536)
    private val bR = FloatArray(16384); private val bI = FloatArray(16384)

    /** The carrier's offset from the tuned channel, Hz. */
    val offsetHz: Double get() = demod.offsetHz

    /** Mean power of the channel since the last call, dB of full scale. */
    fun takePowerDb(): Double = demod.takePowerDb()

    fun feed(buf: ByteArray, len: Int) {
        var off = 0
        while (off < len) {
            val n = minOf(len - off, 2 * 8 * 8192)
            val chunk = if (off == 0 && n == len) buf else buf.copyOfRange(off, off + n)
            val k = d1.process(chunk, n, aR, aI, 0)
            demod.feed(bR, bI, d2.process(aR, aI, k, bR, bI))
            off += n
        }
    }

    companion object {
        const val SAMPLE_RATE = 2_304_000
        /** The 380-400 MHz band of the emergency services, and the 410-430 and 450-470 MHz of the others. */
        val BANDS = listOf(380_000_000L..400_000_000L, 410_000_000L..430_000_000L, 450_000_000L..470_000_000L)
        /** The second filter, at 288 kHz: flat to 19 kHz, 60 dB down from 35. */
        internal const val TAPS = 64
        internal const val CUT = 27_000.0 / 288_000
        internal const val DOWN_DB = 60.0
    }
}
