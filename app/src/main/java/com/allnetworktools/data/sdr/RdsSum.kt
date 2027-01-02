package com.allnetworktools.data.sdr

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sign
import kotlin.math.sqrt

/**
 * RDS under the level where single blocks are read. A station repeats its PI in every group (11.4 times a second) and its name's
 * four parts once to three times a second: their symbols are added up from group to group before anything is decided. The PI comes
 * at 6 dB of carrier to noise in 200 kHz instead of 9, the name at 7 to 8 dB instead of 10. Beside [RdsDecoder], which reads all
 * the rest, and the same two things sooner on a good signal.
 *
 * It takes the symbols before the differential decoding. Their sign is known only to within a turn over of the whole chain, so a
 * block is handled as 27 symbols, its own 26 and the one before them, added with the sign that agrees with what is there already.
 */
internal class RdsSum {
    /** The programme identification, 0 before it is sure. */
    var pi = 0
        private set
    /** The station's name once its four parts are sure, else "". */
    var name = ""
        private set

    // The last symbols, in phase (the data) and in quadrature (nothing but noise), with their mean powers.
    private val data = FloatArray(128)
    private var count = 0L
    private var power = 1e-6
    private var noise = 1e-6

    // For each place of the 104 symbols of a group, the 27 that end there added up, and how many groups they hold.
    private val places = Array(GROUP) { FloatArray(SPAN) }
    private val held = DoubleArray(GROUP)
    /** The place where block A ends, -1 before it is found. */
    private var blockA = -1
    private var sinceLook = 0

    // Block B's TP and PTY, six bits that hardly change: -1 before they are known.
    private val steady = FloatArray(6)
    private var steadyN = 0
    private var tpPty = -1
    /** How many more blocks B than not fitted only with another TP or PTY. */
    private var otherPty = 0

    // The name's four parts: the sum of their symbols, what it should be and its variance, and the word it makes.
    private class Part {
        val sum = FloatArray(SPAN)
        var times = 0
        var mean = 0.0
        var variance = 0.0
        var word = -1
        var sure = false
        fun clear() { sum.fill(0f); times = 0; mean = 0.0; variance = 0.0; word = -1; sure = false }
    }
    private val parts = Array(4) { Part() }

    /** The 105 symbols of a group (the first is the one before block A) as log-likelihood ratios. */
    private val soft = FloatArray(GROUP + 1)
    private val block = FloatArray(SPAN)

    fun reset() {
        pi = 0; name = ""
        data.fill(0f); count = 0; power = 1e-6; noise = 1e-6
        for (p in places) p.fill(0f)
        held.fill(0.0); blockA = -1; sinceLook = 0
        newStation()
    }

    private fun newStation() {
        steady.fill(0f); steadyN = 0; tpPty = -1; otherPty = 0
        for (p in parts) p.clear()
    }

    /** One symbol, in phase [re] and in quadrature [im]. */
    fun push(re: Float, im: Float) {
        data[(count and 127).toInt()] = re
        // A click is not let in whole.
        power += (min(re.toDouble() * re, 9 * power + 1e-9) - power) * 0.002
        noise += (min(im.toDouble() * im, 9 * noise + 1e-9) - noise) * 0.002
        if (++count < 200) return
        val o = (count % GROUP).toInt()
        val a = places[o]
        val lim = 3 * sqrt(power).toFloat()
        var agree = 0f
        for (k in 0 until SPAN) agree += a[k] * symbol(SPAN - 1 - k).coerceIn(-lim, lim)
        val g = (if (agree >= 0) 1f else -1f) / sqrt(noise).toFloat()
        for (k in 0 until SPAN) a[k] = a[k] * KEEP + g * symbol(SPAN - 1 - k).coerceIn(-lim, lim)
        held[o] = held[o] * KEEP * KEEP + 1
        if (blockA < 0 || sinceLook++ > 20 * GROUP) look(o)
        // Block D ends three blocks after block A.
        if (blockA >= 0 && o == (blockA + 78) % GROUP) group()
    }

    /** The symbol [back] places before the last one. */
    private fun symbol(back: Int) = data[((count - 1 - back) and 127).toInt()]

    /**
     * Whether block A ends at [o]: every one of its symbols clear of the noise, its checkword right, and no other place that adds
     * up better. Then the groups' boundary is known, and the PI, without a single block read.
     */
    private fun look(o: Int) {
        if (held[o] < 6) return
        val a = places[o]
        var least = Float.MAX_VALUE
        var total = 0f
        for (v in a) { least = min(least, abs(v)); total += abs(v) }
        if (least < CLEAR * sqrt(held[o])) return
        var w = 0
        for (k in 1 until SPAN) w = (w shl 1) or (if ((a[k] >= 0) != (a[k - 1] >= 0)) 1 else 0)
        if (RdsCode.rem(w, 26) != RdsCode.A || w ushr 10 == 0) return
        for (p in places) { var t = 0f; for (v in p) t += abs(v); if (t * 0.85f > total) return }
        if (o != blockA || w ushr 10 != pi) { blockA = o; pi = w ushr 10; name = ""; newStation() }
        sinceLook = 0
    }

    /** One whole group, its boundary known. */
    private fun group() {
        val signal = max(power - noise, 0.05 * noise)
        val amp = sqrt(signal).toFloat()
        for (k in 0..GROUP) soft[k] = (2 * amp * symbol(GROUP - k).coerceIn(-2 * amp, 2 * amp) / noise).toFloat()
        val b = blockB(endOfA())
        // The name is in the groups 0A and 0B, its part in the two last bits of block B.
        if (b < 0 || b ushr 12 != 0) return
        for (k in 0 until SPAN) block[k] = soft[78 + k]
        // What each symbol adds to a sum of the right word, and the variance it brings.
        val mean = SPAN * 2 * signal / noise
        val variance = 2 * mean
        val now = parts[b and 3]
        // A part that no longer fits means another name: the collection starts over.
        if (now.word >= 0 && (abs(fit(block, RdsCode.block(now.word, RdsCode.D))) - mean) / sqrt(variance) < -3.5) for (p in parts) p.clear()
        var agree = 0f
        for (k in 0 until SPAN) agree += now.sum[k] * block[k]
        for (k in 0 until SPAN) now.sum[k] += if (agree >= 0) block[k] else -block[k]
        now.times++; now.mean += mean; now.variance += variance
        decode(now.sum, RdsCode.D)
        // Nor does a part that was sure turn into another one in the same name.
        if (now.sure && bestInfo != now.word) { for (p in parts) p.clear(); return }
        now.word = bestInfo
        // Sure: come twice, far from any other word, and as strong as one thing repeated adds up to.
        now.sure = now.times >= 2 && margin > 12 && (bestSum - now.mean) / sqrt(now.variance) > -2.5
        if (parts.all { it.sure }) name = RdsDecoder.rdsText(IntArray(8) { RdsDecoder.rdsByte((parts[it / 2].word ushr (if (it and 1 == 0) 8 else 0)) and 0xFF) }, 0, 8)
    }

    /** The sign of block A's last symbol, from the PI. */
    private fun endOfA(): Float {
        val w = RdsCode.block(pi, RdsCode.A)
        val last = if (Integer.bitCount(w) and 1 == 1) -1f else 1f
        return if (fit(soft, w) >= 0) last else -last
    }

    /**
     * Block B after a symbol of sign [before]: the likeliest of the 1 024 words it can be once TP and PTY are known; -1 when they
     * are not yet, when the second is too near, or when the block is much more like one of another TP or PTY: they change with the
     * programme, and the old ones would make every block B another word, always the same. They are then learnt again.
     */
    private fun blockB(before: Float): Int {
        if (tpPty < 0) {
            steadyN++
            val unit = 2 * sqrt(max(power - noise, 0.05 * noise) / noise).toFloat()
            for (i in 0 until 6) { val x = soft[32 + i]; val y = soft[31 + i]; steady[i] += sign(x * y) * min(abs(x), abs(y)) / unit }
            if (steadyN < 6 || steady.any { abs(it) <= 3 * sqrt(steadyN.toFloat()) }) return -1
            tpPty = 0
            for (v in steady) tpPty = (tpPty shl 1) or (if (v < 0) 1 else 0)
        }
        var best = -1e9f
        var second = -1e9f
        var info = -1
        for (k in 0 until 1024) {
            val i = ((k ushr 5) shl 11) or (tpPty shl 5) or (k and 31)
            val w = RdsCode.block(i, RdsCode.B)
            var m = 0f
            var x = before
            for (j in 0 until 26) { if ((w ushr (25 - j)) and 1 == 1) x = -x; m += x * soft[27 + j] }
            if (m > best) { second = best; best = m; info = i } else if (m > second) second = m
        }
        if (best - second < 6) return -1
        for (k in 0 until SPAN) block[k] = soft[26 + k]
        decode(block, RdsCode.B)
        if (bestSum - abs(fit(block, RdsCode.block(info, RdsCode.B))) <= 8) { otherPty = max(0, otherPty - 1); return info }
        if (++otherPty == 3) newStation()
        return -1
    }

    /** The first 27 of [v] added up with the signs the 26-bit block [w] gives them. */
    private fun fit(v: FloatArray, w: Int): Float {
        var s = 1f
        var t = v[0]
        for (k in 0 until 26) { if ((w ushr (25 - k)) and 1 == 1) s = -s; t += s * v[k + 1] }
        return t
    }

    // What [decode] found: the likeliest 16 information bits, by how much the next word is less likely, and their sum.
    private var bestInfo = 0
    private var margin = 0f
    private var bestSum = 0f
    private val turned = FloatArray(SPAN)
    private val rows = IntArray(17)
    private val rowInfo = IntArray(17)
    private val pivot = IntArray(17)
    private var hard = 0
    private var bestCost = 0f
    private var nextCost = 0f

    /**
     * The likeliest block of offset word [offset] in the 27 symbols [v], by ordered statistics: the 17 most reliable independent
     * symbols are taken as they are, then with up to three of them turned over, and each choice's whole block compared.
     */
    private fun decode(v: FloatArray, offset: Int) {
        // The offset word taken out, what is left is a word of the linear code: the sign before the block and 16 information bits.
        var s = 1f
        hard = 0
        for (k in 0 until SPAN) { if (k > 0 && (offset ushr (26 - k)) and 1 == 1) s = -s; turned[k] = v[k] * s; if (turned[k] < 0) hard = hard or (1 shl k) }
        for (i in 0 until 17) { rows[i] = ROWS[i]; rowInfo[i] = if (i == 0) 0 else 1 shl (i - 1) }
        var used = 0
        var r = 0
        while (r < 17) {
            var at = -1
            for (k in 0 until SPAN) if ((used ushr k) and 1 == 0 && (at < 0 || abs(turned[k]) > abs(turned[at]))) at = k
            used = used or (1 shl at)
            var p = r
            while (p < 17 && (rows[p] ushr at) and 1 == 0) p++
            // Already given by the ones before it.
            if (p == 17) continue
            val x = rows[p]; rows[p] = rows[r]; rows[r] = x
            val y = rowInfo[p]; rowInfo[p] = rowInfo[r]; rowInfo[r] = y
            for (i in 0 until 17) if (i != r && (rows[i] ushr at) and 1 == 1) { rows[i] = rows[i] xor x; rowInfo[i] = rowInfo[i] xor y }
            pivot[r++] = at
        }
        var c = 0
        var info = 0
        for (i in 0 until 17) if ((hard ushr pivot[i]) and 1 == 1) { c = c xor rows[i]; info = info xor rowInfo[i] }
        bestCost = Float.MAX_VALUE; nextCost = Float.MAX_VALUE; bestInfo = -1
        weigh(c, info)
        for (i in 0 until 17) {
            weigh(c xor rows[i], info xor rowInfo[i])
            for (j in i + 1 until 17) {
                val cj = c xor rows[i] xor rows[j]
                val ij = info xor rowInfo[i] xor rowInfo[j]
                weigh(cj, ij)
                for (k in j + 1 until 17) weigh(cj xor rows[k], ij xor rowInfo[k])
            }
        }
        var total = 0f
        for (x in turned) total += abs(x)
        margin = 2 * (nextCost - bestCost)
        bestSum = total - 2 * bestCost
    }

    /** One word tried ([word]: its symbols' signs): the reliability of the symbols it contradicts. */
    private fun weigh(word: Int, info: Int) {
        var d = 0f
        var e = word xor hard
        while (e != 0) { d += abs(turned[Integer.numberOfTrailingZeros(e)]); e = e and (e - 1) }
        // The whole block turned over carries the same information.
        if (d < bestCost) { if (info != bestInfo) nextCost = bestCost; bestCost = d; bestInfo = info } else if (d < nextCost && info != bestInfo) nextCost = d
    }

    private companion object {
        const val GROUP = 104
        const val SPAN = 27
        /** A memory of 120 groups, 10 s. */
        const val KEEP = 1 - 1f / 120
        /** How far over the noise the weakest symbol of block A must stand, in sigmas. */
        const val CLEAR = 3.5
        /** The symbols (bit k: symbol k) turned over by the sign before the block, then by each information bit. */
        val ROWS = IntArray(17) { i ->
            if (i == 0) (1 shl SPAN) - 1
            else {
                val w = RdsCode.block(1 shl (i - 1), 0)
                var on = 0
                var m = 0
                for (k in 1 until SPAN) { on = on xor ((w ushr (26 - k)) and 1); if (on == 1) m = m or (1 shl k) }
                m
            }
        }
    }
}
