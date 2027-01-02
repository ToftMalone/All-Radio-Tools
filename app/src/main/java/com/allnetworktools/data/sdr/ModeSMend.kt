package com.allnetworktools.data.sdr

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.sqrt

/**
 * The likeliest Mode S message behind 112 bits read more or less clearly.
 *
 * [mend] is for those with a CRC (DF17 and 18). Their 24 parity bits make them words of a (112, 88) block code, searched by
 * ordered statistics (Fossorier and Lin, 1995): the clearest bits that say all the others are kept as read, then with one
 * and with two of them changed, the least clear first, and each time the 24 others follow from the parity. Half the
 * messages come out 2.5 dB lower than by changing two bits until the CRC agrees. [name] is for the Comm-B replies, whose
 * parity holds the address of the aircraft.
 *
 * Both always find something, in noise too or when another signal covers the message: what was changed ([cost], and how
 * far the next best is, [second]) and how easily chance does as well ([chance]) say whether to believe it.
 */
class ModeSMend {
    /** How clear the changed bits of the last message found were, all together, and how many there are. */
    var cost = 0f
        private set
    var flips = 0
        private set
    /** The part of [cost] in the five bits of the downlink format. */
    var format = 0f
        private set
    /** What the next likeliest message would cost. */
    var second = 0f
        private set

    private val clear = FloatArray(BITS)
    /** The bits after the downlink format, the least clear first: the clearness in the high half, the bit in the low one. */
    private val order = LongArray(BITS - 5)
    /** The 24 least clear bits that the parity gives from the others, and these others. */
    private val given = IntArray(24)
    private val free = IntArray(BITS - 5)
    /** The set of [given] that changes with each of [free]. */
    private val along = IntArray(BITS - 5)
    private val reduced = IntArray(24)
    private val made = IntArray(24)
    private val owner = IntArray(24)
    /** By byte of a syndrome, the set of [given] that makes it; by byte of such a set, what it costs. */
    private val solve = Array(3) { IntArray(256) }
    private val price = Array(3) { FloatArray(256) }
    /** Which of the least clear bits [name] changed. */
    private var change = 0

    /** The bits of [soft], the log-likelihood of a one against a zero in each, with the downlink format made [df]. */
    private fun read(soft: FloatArray, df: Int): ByteArray {
        val msg = ByteArray(14)
        format = 0f
        flips = 0
        for (i in 0 until BITS) {
            var one = soft[i] > 0
            clear[i] = abs(soft[i])
            if (i >= 5) order[i - 5] = (clear[i].toRawBits().toLong() shl 32) or i.toLong()
            else if (one != ((df shr (4 - i)) and 1 == 1)) { one = !one; format += clear[i]; flips++ }
            if (one) flip(msg, i)
        }
        java.util.Arrays.sort(order)
        return msg
    }

    /** The likeliest message of format [df] whose CRC is right. */
    fun mend(soft: FloatArray, df: Int): ByteArray {
        val msg = read(soft, df)
        val n = choose()
        for (b in 0 until 3) for (x in 1 until 256) price[b][x] = price[b][x and (x - 1)] + clear[given[8 * b + Integer.numberOfTrailingZeros(x)]]
        val asRead = solved(ModeS.syndrome(msg))
        cost = format + priced(asRead)
        second = Float.MAX_VALUE
        var flipA = -1
        var flipB = -1
        for (a in 0 until n) {
            val costA = format + clear[free[a]]
            if (costA >= second) break
            val withA = asRead xor along[a]
            if (better(costA + priced(withA))) { flipA = a; flipB = -1 }
            for (b in a + 1 until n) {
                val costB = costA + clear[free[b]]
                if (costB >= second) break
                if (better(costB + priced(withA xor along[b]))) { flipA = a; flipB = b }
            }
        }
        var follow = asRead
        if (flipA >= 0) { follow = follow xor along[flipA]; flip(msg, free[flipA]); flips++ }
        if (flipB >= 0) { follow = follow xor along[flipB]; flip(msg, free[flipB]); flips++ }
        for (k in 0 until 24) if ((follow shr k) and 1 == 1) { flip(msg, given[k]); flips++ }
        return msg
    }

    /**
     * The likeliest message of format [df] whose parity names an aircraft of [heard] at [now]: as read, or with up to three
     * of its least clear bits changed. Null when there is none.
     */
    fun name(soft: FloatArray, df: Int, heard: ModeSHeard, now: Long): ByteArray? {
        val msg = read(soft, df)
        val asRead = ModeS.apAddress(msg)
        cost = Float.MAX_VALUE
        second = Float.MAX_VALUE
        change = 0
        if (heard.has(asRead, now)) better(format)
        for (x in 0 until WEAK) {
            val a = asRead xor ModeS.syndromeOf(weak(x))
            val costA = format + clear[weak(x)]
            if (costA >= second) break
            if (heard.has(a, now) && better(costA)) change = 1 shl x
            for (y in x + 1 until WEAK) {
                val b = a xor ModeS.syndromeOf(weak(y))
                val costB = costA + clear[weak(y)]
                if (costB >= second) break
                if (heard.has(b, now) && better(costB)) change = (1 shl x) or (1 shl y)
                for (z in y + 1 until WEAK) {
                    val costC = costB + clear[weak(z)]
                    if (costC >= second) break
                    if (heard.has(b xor ModeS.syndromeOf(weak(z)), now) && better(costC)) change = (1 shl x) or (1 shl y) or (1 shl z)
                }
            }
        }
        if (cost == Float.MAX_VALUE) return null
        for (x in 0 until WEAK) if ((change shr x) and 1 == 1) { flip(msg, weak(x)); flips++ }
        return msg
    }

    private fun weak(x: Int) = order[x].toInt()

    /** Notes a message that costs [c]; whether it is the likeliest so far. */
    private fun better(c: Float): Boolean {
        if (c >= cost) { if (c < second) second = c; return false }
        second = cost
        cost = c
        return true
    }

    /**
     * Picks the 24 least clear bits whose errors the syndrome tells apart into [given] and the rest into [free]; returns how
     * many these are. Gaussian elimination: each bit's syndrome, less what the bits already picked make of it.
     */
    private fun choose(): Int {
        var picked = 0
        var n = 0
        java.util.Arrays.fill(owner, -1)
        for (q in order.indices) {
            val i = weak(q)
            if (picked < 24) {
                var v = ModeS.syndromeOf(i)
                var with = 1 shl picked
                for (r in 0 until 24) if ((v shr r) and 1 == 1 && owner[r] >= 0) { with = with xor made[owner[r]]; v = v xor reduced[owner[r]] }
                if (v != 0) {
                    val r = Integer.numberOfTrailingZeros(v)
                    for (p in 0 until picked) if ((reduced[p] shr r) and 1 == 1) { reduced[p] = reduced[p] xor v; made[p] = made[p] xor with }
                    reduced[picked] = v
                    made[picked] = with
                    owner[r] = picked
                    given[picked++] = i
                    continue
                }
            }
            free[n++] = i
        }
        for (b in 0 until 3) for (x in 1 until 256) solve[b][x] = solve[b][x and (x - 1)] xor made[owner[8 * b + Integer.numberOfTrailingZeros(x)]]
        for (k in 0 until n) along[k] = solved(ModeS.syndromeOf(free[k]))
        return n
    }

    private fun solved(syndrome: Int) = solve[0][syndrome and 255] xor solve[1][(syndrome shr 8) and 255] xor solve[2][syndrome shr 16]
    private fun priced(set: Int) = price[0][set and 255] + price[1][(set shr 8) and 255] + price[2][set shr 16]

    /**
     * How many ways of changing bits of the last message cost no more than its [cost], as a power of two: over 2^24, that is
     * how often bits read at random are that near to a message whose CRC is right. It is an upper bound (Chernoff's): the
     * least, over l, of l * cost + the sum of ln(1 + e^(-l * clearness)).
     */
    fun chance(): Float {
        var low = 0.02f
        var high = 12f
        // The slope of that sum grows with l: halved down to where it changes sign.
        repeat(9) {
            val l = sqrt(low * high)
            var slope = cost
            for (c in clear) { val x = l * c; if (x < FAR) slope -= c * Share[(x * 32 + 0.5f).toInt()] }
            if (slope > 0) high = l else low = l
        }
        val l = sqrt(low * high)
        var v = l * cost
        for (c in clear) { val x = l * c; if (x < FAR) v += Ways[(x * 32 + 0.5f).toInt()] }
        return v / LN2
    }

    private fun flip(msg: ByteArray, i: Int) { msg[i / 8] = (msg[i / 8].toInt() xor (0x80 ushr (i % 8))).toByte() }

    private companion object {
        const val BITS = 112
        /** Among how many of the least clear bits [name] looks for the wrong ones. */
        const val WEAK = 16
        const val LN2 = 0.6931472f
        const val FAR = 16f
        /** ln(1 + e^-x) and 1 / (1 + e^x), by 32nds. */
        val Ways = FloatArray(FAR.toInt() * 32 + 1) { ln(1 + exp(-it / 32.0)).toFloat() }
        val Share = FloatArray(Ways.size) { (1 / (1 + exp(it / 32.0))).toFloat() }
    }
}

/**
 * The aircraft heard in the last minute: only they vouch for a mended message, or for a Comm-B reply. Times are on the clock
 * of the [PulseGrid], in steps.
 */
class ModeSHeard {
    private class One { var at = 0L; var first: Byte = 0 }
    private val heard = HashMap<Int, One>()
    /** A quick "perhaps" in front of the map: for a Comm-B reply some 700 addresses are looked up. */
    private val perhaps = BooleanArray(1 shl 15)
    /** The addresses only one mended message has named so far, and when. */
    private val named = HashMap<Int, Long>()
    private var swept = 0L

    fun has(icao: Int, now: Long): Boolean = perhaps[slot(icao)] && heard[icao]?.let { now - it.at < MINUTE } == true

    /** How many there are. */
    fun count(now: Long): Int = heard.values.count { now - it.at < MINUTE }

    /** The first byte (format and capability) of the last message from [icao] that needed no mending, or 0. */
    fun first(icao: Int): Byte = heard[icao]?.first ?: 0

    /** Notes that [icao] was heard, in a message beginning with [first] that needed no mending, or in two that did (0). */
    fun add(icao: Int, now: Long, first: Byte = 0) {
        sweep(now)
        val one = heard.getOrPut(icao) { One() }
        one.at = now
        if (first != 0.toByte()) one.first = first
        perhaps[slot(icao)] = true
    }

    /** Whether a mended message names [icao] for the second time within 10 s, and not by one more reading of the first. */
    fun again(icao: Int, now: Long): Boolean {
        sweep(now)
        val before = named.put(icao, now) ?: return false
        return now - before in LENGTH..TEN_SECONDS
    }

    private fun sweep(now: Long) {
        if (now - swept < MINUTE) return
        swept = now
        heard.values.removeAll { now - it.at >= MINUTE }
        named.values.removeAll { now - it > TEN_SECONDS }
        perhaps.fill(false)
        for (icao in heard.keys) perhaps[slot(icao)] = true
    }

    private fun slot(icao: Int) = (icao xor (icao ushr 9)) and 0x7FFF

    private companion object {
        /** In steps of the grid. */
        const val TEN_SECONDS = 10_000_000L * PulseGrid.US
        const val MINUTE = 6 * TEN_SECONDS
        /** Longer than a message: 130 µs. */
        const val LENGTH = 130L * PulseGrid.US
    }
}
