package com.allnetworktools.data.sdr

import kotlin.math.abs

/**
 * Ordered statistics decoding (M. Fossorier and S. Lin, 1995) of a binary code of [n] bits, up to 192: the surest independent bits
 * are taken as they are, as many as the message has, the codeword they call for is worked out, then those with one or two
 * of them the other way round, and the one whose bits disagree with the least certainty is kept. It always finds a codeword, where belief
 * propagation gives up: what comes out has to be checked.
 *
 * [words]: as many independent codewords as the message has bits, bit i at place i % 64 of long i / 64. Not for several threads at once.
 */
internal class Osd(private val n: Int, private val words: Array<LongArray>) {
    private val k = words.size
    private val basis = Array(k) { LongArray(3) }
    /** What the bits of each byte of a word disagree with, for every value of the byte. */
    private val cost = FloatArray(24 * 256)
    private val sure = FloatArray(n)
    private val order = LongArray(n)
    /** How sure the bit each word of the basis decides is. */
    private val weight = FloatArray(k)
    private val at = IntArray(k)
    private val best = LongArray(3)

    /** The codeword nearest to the log-likelihoods [llr] (positive: a one) into [bits]. */
    fun decode(llr: FloatArray, bits: IntArray) {
        var h0 = 0L; var h1 = 0L; var h2 = 0L
        for (i in 0 until n) {
            val v = abs(llr[i])
            sure[i] = v
            order[i] = (v.toRawBits().toLong() shl 16) or i.toLong()
            if (llr[i] > 0) when (i shr 6) { 0 -> h0 = h0 or (1L shl i); 1 -> h1 = h1 or (1L shl i); else -> h2 = h2 or (1L shl i) }
        }
        order.sort()
        for (b in 0 until 24) for (v in 1 until 256) {
            val i = 8 * b + Integer.numberOfTrailingZeros(v)
            cost[256 * b + v] = cost[256 * b + (v and (v - 1))] + if (i < n) sure[i] else 0f
        }
        // The surest bits that do not depend on each other, each in one word of the basis only.
        for (r in 0 until k) words[r].copyInto(basis[r])
        var p = 0
        for (q in n - 1 downTo 0) {
            if (p == k) break
            val i = (order[q] and 0xFFFF).toInt()
            val w = i shr 6; val m = 1L shl i
            var r = p
            while (r < k && basis[r][w] and m == 0L) r++
            if (r == k) continue
            val d = basis[r]; basis[r] = basis[p]; basis[p] = d
            for (x in 0 until k) if (x != p) {
                val e = basis[x]
                if (e[w] and m != 0L) { e[0] = e[0] xor d[0]; e[1] = e[1] xor d[1]; e[2] = e[2] xor d[2] }
            }
            at[p] = i; weight[p++] = sure[i]
        }
        // From here on words are held as what they differ from the received bits in.
        var a = h0; var b = h1; var c = h2
        for (r in 0 until p) {
            val i = at[r]
            if ((when (i shr 6) { 0 -> h0; 1 -> h1; else -> h2 } ushr i) and 1L != 0L) { a = a xor basis[r][0]; b = b xor basis[r][1]; c = c xor basis[r][2] }
        }
        var least = cost(a, b, c)
        best[0] = a; best[1] = b; best[2] = c
        // The least sure of the surest first: one the other way round, then two.
        for (i in p - 1 downTo 0) {
            val x = basis[i]
            val a1 = a xor x[0]; val b1 = b xor x[1]; val c1 = c xor x[2]
            val one = cost(a1, b1, c1)
            if (one < least) { least = one; best[0] = a1; best[1] = b1; best[2] = c1 }
            for (j in i - 1 downTo 0) {
                if (weight[i] + weight[j] >= least) break
                val y = basis[j]
                val two = cost(a1 xor y[0], b1 xor y[1], c1 xor y[2])
                if (two < least) { least = two; best[0] = a1 xor y[0]; best[1] = b1 xor y[1]; best[2] = c1 xor y[2] }
            }
        }
        best[0] = best[0] xor h0; best[1] = best[1] xor h1; best[2] = best[2] xor h2
        for (i in 0 until n) bits[i] = ((best[i shr 6] ushr i) and 1L).toInt()
    }

    private fun cost(a: Long, b: Long, c: Long): Float {
        val t = cost
        return t[(a and 255).toInt()] + t[256 + (a ushr 8 and 255).toInt()] + t[512 + (a ushr 16 and 255).toInt()] + t[768 + (a ushr 24 and 255).toInt()] +
            t[1024 + (a ushr 32 and 255).toInt()] + t[1280 + (a ushr 40 and 255).toInt()] + t[1536 + (a ushr 48 and 255).toInt()] + t[1792 + (a ushr 56).toInt()] +
            t[2048 + (b and 255).toInt()] + t[2304 + (b ushr 8 and 255).toInt()] + t[2560 + (b ushr 16 and 255).toInt()] + t[2816 + (b ushr 24 and 255).toInt()] +
            t[3072 + (b ushr 32 and 255).toInt()] + t[3328 + (b ushr 40 and 255).toInt()] + t[3584 + (b ushr 48 and 255).toInt()] + t[3840 + (b ushr 56).toInt()] +
            t[4096 + (c and 255).toInt()] + t[4352 + (c ushr 8 and 255).toInt()] + t[4608 + (c ushr 16 and 255).toInt()] + t[4864 + (c ushr 24 and 255).toInt()] +
            t[5120 + (c ushr 32 and 255).toInt()] + t[5376 + (c ushr 40 and 255).toInt()] + t[5632 + (c ushr 48 and 255).toInt()] + t[5888 + (c ushr 56).toInt()]
    }
}
