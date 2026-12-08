package com.allnetworktools.data.sdr

/**
 * Soft-decision Viterbi decoder for the constraint-length 7 convolutional codes DAB (rate 1/4: 133, 171, 145, 133
 * octal) and Wi-Fi (rate 1/2: 133, 171) use. The polynomials are read with the newest bit as the highest of seven:
 * 133 octal (1011011) takes a_i, a_i-2, a_i-3, a_i-5 and a_i-6, as the standards write them.
 *
 * Soft values: positive means a 0 was more likely sent, negative a 1, 0 no information (a punctured bit).
 */
class Viterbi7(private val polys: IntArray) {
    private val rate = polys.size
    /** Expected outputs, as a bit set (output j at bit j), for register value r = (input shl 6) or state. */
    private val outOf = IntArray(128) { r -> var o = 0; for (j in polys.indices) if (Integer.bitCount(r and polys[j]) and 1 == 1) o = o or (1 shl j); o }
    private var decisions = LongArray(0)
    private val metric = FloatArray(64)
    private val next = FloatArray(64)
    private val branch = FloatArray(1 shl 4)

    init { require(rate in 1..4) }

    /**
     * Decodes [bits] input bits (tail included) from [soft] (rate values per bit, starting at [off]); the encoder started
     * and, with [tailed], ended in state 0. Writes the bits to [out] (0 or 1), returns the final path metric, which
     * grows with the confidence of the whole block.
     */
    fun decode(soft: FloatArray, off: Int, bits: Int, out: ByteArray, tailed: Boolean = true): Float {
        if (decisions.size < bits) decisions = LongArray(bits)
        metric.fill(-1e30f)
        metric[0] = 0f
        var p = off
        for (t in 0 until bits) {
            // The metric of each possible output pattern for this step.
            for (o in 0 until (1 shl rate)) {
                var m = 0f
                for (j in 0 until rate) { val s = soft[p + j]; m += if (o and (1 shl j) == 0) s else -s }
                branch[o] = m
            }
            p += rate
            var dec = 0L
            for (ns in 0 until 64) {
                // ns = (a_i, a_i-1 .. a_i-5); its two predecessors differ in a_i-6, the bit that leaves.
                val input = ns ushr 5
                val s0 = (ns shl 1) and 63
                val s1 = s0 or 1
                val m0 = metric[s0] + branch[outOf[(input shl 6) or s0]]
                val m1 = metric[s1] + branch[outOf[(input shl 6) or s1]]
                if (m1 > m0) { next[ns] = m1; dec = dec or (1L shl ns) } else next[ns] = m0
            }
            decisions[t] = dec
            System.arraycopy(next, 0, metric, 0, 64)
            // Keeps the metrics small without changing their differences.
            if (t and 63 == 63) { val top = metric.max(); for (i in 0 until 64) metric[i] -= top }
        }
        var state = if (tailed) 0 else metric.indices.maxBy { metric[it] }
        val end = metric[state]
        for (t in bits - 1 downTo 0) {
            out[t] = (state ushr 5).toByte()
            val b = ((decisions[t] ushr state) and 1L).toInt()
            state = ((state shl 1) and 63) or b
        }
        return end
    }

    /** The encoder, for tests and transmitters: [bits] (0 or 1) in, rate coded bits out (no puncturing). */
    fun encode(bits: ByteArray): ByteArray {
        val out = ByteArray(bits.size * rate)
        var state = 0
        for (i in bits.indices) {
            val r = (bits[i].toInt() shl 6) or state
            val o = outOf[r]
            for (j in 0 until rate) out[i * rate + j] = ((o ushr j) and 1).toByte()
            state = r ushr 1
        }
        return out
    }

    companion object {
        val DAB = intArrayOf(0b1011011, 0b1111001, 0b1100101, 0b1011011)
        val WIFI = intArrayOf(0b1011011, 0b1111001)
    }
}
