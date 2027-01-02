package com.allnetworktools.data.sdr

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * DSC calls from the soft bits of a whole burst: the phasing sequences placed by correlation (a distress alert is sent five times in a
 * row), then for each, with both copies of every symbol added, the likeliest whole call among all those that end somewhere with one of the
 * three end symbols and that the check character allows. It is taken only when it stands clear of the next likeliest, whatever that one's
 * end, and when no symbol of it was made up for the check character's sake ([heard]).
 *
 * The end is not placed first: 126 ("no information"), which most calls hold three times just before it, is two bits of ten away from the
 * end symbol 127, and a call cut too short there passes its 7-bit check character far too often.
 */
internal class DscSoft {
    /** Symbol places, in order: the sum of both copies, the first alone, and how many bits of the burst each holds. */
    private val both = Array(PLACES + 4) { FloatArray(10) }
    private val alone = Array(PLACES + 4) { FloatArray(10) }
    private val bothBits = IntArray(PLACES + 4)
    private val aloneBits = IntArray(PLACES + 4)
    private val format = FloatArray(10)

    // The two best ways to every running exclusive-or, after each symbol, and where each came from: state, symbol and rank.
    private val way1 = Array(PLACES) { FloatArray(128) }
    private val way2 = Array(PLACES) { FloatArray(128) }
    private val from1 = Array(PLACES) { IntArray(128) }
    private val from2 = Array(PLACES) { IntArray(128) }
    private val fit = FloatArray(128)
    private val likely = IntArray(KEPT)
    private val value = FloatArray(KEPT)

    private var soft = FloatArray(0)
    /** How well the phasing fits from each bit on, and how big it is there. */
    private var fitAt = FloatArray(0)
    private var sizeAt = FloatArray(0)
    /** The bits of a call as it was sent, both copies apart: over 0, as chosen. */
    private val agree = FloatArray(20 * PLACES)
    private val sorted = FloatArray(20 * PLACES)

    /** The calls in [burst], in order. */
    fun read(burst: ToneBurst): List<DscCall> {
        val n = burst.count
        if (soft.size < n) { soft = FloatArray(n); fitAt = FloatArray(n); sizeAt = FloatArray(n) }
        // Over 0: a Y. By its size in sizes of a common bit, and no more than three, so that no bit decides alone.
        System.arraycopy(burst.sure, 0, soft, 0, n)
        java.util.Arrays.sort(soft, 0, n)
        val common = soft[n / 2]
        for (k in 0 until n) { val v = min(3f, burst.sure[k] / common); soft[k] = if (burst.bits[k].toInt() == 1) v else -v }
        val last = n - 160
        for (o in -BEFORE until last) {
            var s = 0f; var t = 0f; var seen = 0
            for (k in 0 until 16) {
                val sym = Dsc.phasingAt(k)
                val at = o + 10 * k
                if (sym < 0 || at < 0 || at + 10 > n) continue
                for (b in 0 until 10) { s += signed(CODE[sym], b, soft[at + b]); t += abs(soft[at + b]) }
                seen++
            }
            fitAt[o + BEFORE] = if (seen < 8) 0f else s / (t + 1e-9f) * if (seen < 14) 0.9f else 1f
            sizeAt[o + BEFORE] = s / (10 * max(seen, 1))
        }
        // The best places for it, further from each other than the shortest call is long.
        val starts = ArrayList<Int>()
        while (starts.size < MOST_CALLS) {
            var top = -1
            for (i in 0 until last + BEFORE) if (fitAt[i] >= MIN_PHASING && (top < 0 || fitAt[i] > fitAt[top]) && starts.none { abs(it + BEFORE - i) < SHORTEST }) top = i
            if (top < 0) break
            starts += top - BEFORE
        }
        starts.sort()
        // A call stops where the next one starts at the latest: its bits would speak for a longer call.
        return starts.indices.mapNotNull { k -> call(starts[k], starts.getOrElse(k + 1) { n }, sizeAt[starts[k] + BEFORE]) }
    }

    /** The call whose phasing starts at bit [start] of [soft], before bit [n], or null; its bits are [size] big. */
    private fun call(start: Int, n: Int, size: Float): DscCall? {
        // A bit that carries the signal is likelier than noise once it passes half the signal's size: that much is taken off each bit explained.
        val half = size / 2
        val places = min(PLACES, (n - start - 120) / 20 + 3)
        if (places < FIRST_END + 2) return null
        for (i in 0 until places) {
            bothBits[i] = 0; aloneBits[i] = 0
            for (b in 0 until 10) {
                val a = start + (12 + 2 * i) * 10 + b
                val x = if (a in 0 until n) { aloneBits[i]++; bothBits[i]++; soft[a] } else 0f
                val y = if (a + 50 < n) { bothBits[i]++; soft[a + 50] } else 0f
                alone[i][b] = x; both[i][b] = x + y
            }
        }
        for (i in places until places + 4) { bothBits[i] = 0; aloneBits[i] = 0; both[i].fill(0f); alone[i].fill(0f) }
        ways(places - 2, half)
        // Every end: its symbol at both places, the check character the running exclusive-or calls for, the symbol twice more at the first place only.
        var top = NONE; var second = NONE; var end = 0; var eos = 0; var state = 0; var rank = 0
        for (e in FIRST_END until places - 1) {
            fits(both[e + 1])
            for (v in ENDS) {
                var s = 0f; var t = 0f
                for (b in 0 until 10) {
                    s += signed(CODE[v], b, both[e][b] + alone[e + 2][b] + alone[e + 3][b])
                    t += abs(both[e][b]) + abs(alone[e + 2][b]) + abs(alone[e + 3][b])
                }
                if (s < MIN_END * t) continue
                val own = s - half * (bothBits[e] + aloneBits[e + 2] + aloneBits[e + 3] + bothBits[e + 1])
                for (x in 0 until 128) for (r in 0..1) {
                    val w = (if (r == 0) way1 else way2)[e - 2][x]
                    if (w <= NONE) continue
                    val z = w + own + fit[x xor v]
                    if (z > top) { second = top; top = z; end = e; eos = v; state = x; rank = r } else if (z > second) second = z
                }
            }
        }
        if (top <= NONE) return null
        val body = IntArray(end - 1)
        val check = state xor eos
        for (u in end - 2 downTo 0) {
            val c = (if (rank == 0) from1 else from2)[u][state]
            body[u] = (c shr 1) and 127; state = c shr 8; rank = c and 1
        }
        // How many times likelier than the next, as a logarithm: from the size and the noise of the chosen call's own bits.
        var sum = 0.0; var squares = 0.0; var bits = 0
        for (u in 1 until body.size) {
            if (bothBits[u + 1] < 20) continue
            for (b in 0 until 10) { val v = signed(CODE[body[u]], b, both[u + 1][b]).toDouble(); sum += v; squares += v * v; bits++ }
        }
        val mean = sum / max(bits, 1)
        val spread = (squares / max(bits, 1) - mean * mean).coerceAtLeast(1e-9)
        if (mean / spread * (top - max(second, -1e6f)) < MIN_LEAD) return null
        if (!heard(body, check, end, start, n)) return null
        return Dsc.parse(body.toList(), eos, true).takeIf { it.plausible }
    }

    /**
     * Whether every symbol of a call was heard, well enough, in one copy at least. Interference, a second sender or a wrong check character break
     * what the lead counts on, noise alone: the check character then picks a symbol neither copy has. The same when more than
     * [MOST_CLASHES] symbols have one copy that clearly says something else.
     */
    private fun heard(body: IntArray, check: Int, end: Int, start: Int, n: Int): Boolean {
        fun symbol(k: Int) = if (k < body.size) body[k] else check
        // The places of the symbols after the format, then the check character's.
        fun place(k: Int) = if (k < body.size) k + 1 else end + 1
        var count = 0
        for (k in 1..body.size) for (copy in 0..1) {
            val at = start + (12 + 2 * place(k)) * 10 + 50 * copy
            for (b in 0 until 10) agree[count++] = if (at + b in 0 until n) signed(CODE[symbol(k)], b, soft[at + b]) else 0f
        }
        System.arraycopy(agree, 0, sorted, 0, count)
        java.util.Arrays.sort(sorted, 0, count)
        val middle = sorted[count / 2]
        // Ten bits may fall short of ten middling ones by this much, from the spread of the lower half: noise alone seldom takes more.
        val slack = max(3 * middle, SLACK * (middle - sorted[count / 6]))
        fun sum(from: Int): Float { var s = 0f; for (b in 0 until 10) s += agree[from + b]; return s }
        var clashes = 0
        for (k in 1..body.size) {
            val from = 20 * (k - 1)
            val a = sum(from); val b = sum(from + 10)
            if (max(a, b) < 10 * middle - slack) return false
            if (min(a, b) >= 10 * middle - slack) continue
            val at = start + (12 + 2 * place(k)) * 10 + if (a < b) 0 else 50
            for (c in 0 until 10) format[c] = if (at + c in 0 until n) soft[at + c] else 0f
            fits(format)
            if (fit.max() >= 10 * middle - slack) clashes++
        }
        return clashes <= MOST_CLASHES
    }

    /** The two best ways to every running exclusive-or over [units] symbols; the first is the format, sent twice. */
    private fun ways(units: Int, half: Float) {
        for (u in 0 until units) {
            val bits = if (u == 0) bothBits[0] + bothBits[1] else bothBits[u + 1]
            if (u == 0) for (b in 0 until 10) format[b] = both[0][b] + both[1][b]
            fits(if (u == 0) format else both[u + 1])
            // No symbol of a call is an end but the last, nor the phasing's.
            for (v in ENDS) fit[v] = -1e6f
            fit[Dsc.phasingAt(0)] = -1e6f
            for (k in 0 until KEPT) {
                var b = 0
                for (s in 1 until 128) if (fit[s] > fit[b]) b = s
                likely[k] = b; value[k] = fit[b] - half * bits; fit[b] = -2e6f
            }
            val a1 = way1[u]; val a2 = way2[u]; val f1 = from1[u]; val f2 = from2[u]
            a1.fill(NONE); a2.fill(NONE)
            if (u == 0) { for (k in 0 until KEPT) { a1[likely[k]] = value[k]; f1[likely[k]] = likely[k] shl 1 }; continue }
            for (x in 0 until 128) for (r in 0..1) {
                val w = (if (r == 0) way1 else way2)[u - 1][x]
                if (w <= NONE) continue
                for (k in 0 until KEPT) {
                    val y = x xor likely[k]; val v = w + value[k]; val code = (x shl 8) or (likely[k] shl 1) or r
                    if (v > a1[y]) { a2[y] = a1[y]; f2[y] = f1[y]; a1[y] = v; f1[y] = code } else if (v > a2[y]) { a2[y] = v; f2[y] = code }
                }
            }
        }
    }

    /** How well each of the 128 symbols explains ten bits. */
    private fun fits(src: FloatArray) {
        for (s in 0 until 128) { var q = 0f; for (b in 0 until 10) q += signed(CODE[s], b, src[b]); fit[s] = q }
    }

    private fun signed(code: Int, b: Int, v: Float) = if ((code shr (9 - b)) and 1 == 1) v else -v

    private companion object {
        /** The values of each symbol that are followed. */
        const val KEPT = 8
        /** The longest call, in symbols with its ends. */
        const val PLACES = 48
        const val NONE = -1e9f
        /** The share of the phasing's bits, by size, that must agree, and of the end symbols'. */
        const val MIN_PHASING = 0.5f
        /** Bits: how late a burst may start in its phasing, and a little less than the shortest call. */
        const val BEFORE = 60
        const val SHORTEST = 400
        const val MOST_CALLS = 8
        const val MIN_END = 0.4f
        /** The first place an end symbol may have: a call for all ships with one channel is twelve symbols long, the format sent twice. */
        const val FIRST_END = 13
        /**
         * How far ahead of the next a call must be, in nats. Far more than chance asks for: two bits swapped are one error of the tones' reading but
         * count twice here. At 34 dB-Hz, where half the calls are read, 1 in 9000 is wrong with 14, and 2 in 3000 were with 10, which read 0.3 dB weaker.
         */
        const val MIN_LEAD = 14.0
        /** In spreads of a bit: 9 loses one weak call in twenty, 12 none. Of calls broken by others, 19 in 1200 were made up before, 6 in 5000 since. */
        const val SLACK = 12f
        const val MOST_CLASHES = 1
        val CODE = IntArray(128) { Dsc.bits(it) }
        val ENDS = intArrayOf(Dsc.EOS_ACK_RQ, Dsc.EOS_ACK, Dsc.EOS_OTHER)
    }
}
