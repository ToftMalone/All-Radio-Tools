package com.allnetworktools.data.sdr

/**
 * Soft-decision Viterbi decoder for the CCSDS / NASA K = 7, rate 1/2 convolutional code (generators 171 and 133 octal,
 * no inversion). The encoder register is r = (u << 6) | state with outputs parity(r & 0x79), parity(r & 0x5B), and
 * the next state is r >> 1. Decisions are kept per step and traced back in blocks.
 *
 * Input: one pair of soft values per decoded bit, in −127…127, positive for a coded 1.
 */
class ViterbiK7(private val onBit: (Int) -> Unit) {
    private var pm = IntArray(64)
    private var next = IntArray(64)
    private val decisions = LongArray(BLOCK + DEPTH)
    private val out = IntArray(BLOCK + DEPTH)
    private var count = 0
    private var fresh = 0 // steps since the metrics were last brought back

    fun reset() {
        pm.fill(0); count = 0; fresh = 0
    }

    /** Adds one step: [s1] and [s2] are the soft values of the first and second coded bit. */
    fun push(s1: Int, s2: Int) {
        decisions[count++] = step(pm, next, s1, s2)
        val p = pm; pm = next; next = p
        if (++fresh == BLOCK) {
            fresh = 0
            val best = pm[best(pm)]
            for (i in 0 until 64) pm[i] -= best // keep the metrics in range
        }
        if (count == decisions.size) flush()
    }

    /** Traces back from the best state over all pending steps and releases the oldest BLOCK of them. */
    private fun flush() {
        var state = best(pm)
        for (t in decisions.size - 1 downTo 0) {
            out[t] = state shr 5
            val b = ((decisions[t] shr state) and 1L).toInt()
            state = ((state shl 1) and 63) or b
        }
        for (t in 0 until BLOCK) onBit(out[t])
        System.arraycopy(decisions, BLOCK, decisions, 0, DEPTH)
        count = DEPTH
    }

    companion object {
        const val BLOCK = 128
        const val DEPTH = 64 // ten constraint lengths

        /** Signs of the two coded bits on the way from state 2j with a 0: both generators hold the newest and the oldest bit. */
        private val FIRST = IntArray(32) { j -> if (Integer.bitCount((2 * j) and 0x79) and 1 == 1) 1 else -1 }
        private val SECOND = IntArray(32) { j -> if (Integer.bitCount((2 * j) and 0x5B) and 1 == 1) 1 else -1 }

        /**
         * One step of the trellis for all the states, [from] their metrics [to] the next ones; returns one decision a state.
         * States 2j and 2j + 1 lead to j and j + 32, and the four branches between them carry plus or minus one metric.
         */
        internal fun step(from: IntArray, to: IntArray, s1: Int, s2: Int): Long {
            var low = 0L
            var high = 0L
            for (j in 0 until 32) {
                val m = FIRST[j] * s1 + SECOND[j] * s2
                val a = from[2 * j]
                val b = from[2 * j + 1]
                if (b - m > a + m) { to[j] = b - m; low = low or (1L shl j) } else to[j] = a + m
                if (b + m > a - m) { to[j + 32] = b + m; high = high or (1L shl j) } else to[j + 32] = a - m
            }
            return low or (high shl 32)
        }

        /** The state of highest metric. */
        internal fun best(metrics: IntArray): Int {
            var best = 0
            for (i in 1 until 64) if (metrics[i] > metrics[best]) best = i
            return best
        }
    }
}

/**
 * Finds frames in a stream of decoded bits: the 32-bit attached sync marker 0x1ACFFC1D, confirmed by a second one exactly
 * one frame later, then a flywheel that keeps cutting 1024-byte frames while the marker keeps matching (a few errors
 * allowed). Emits the 1020 bytes following each marker.
 */
class FrameSync(private val onFrame: (ByteArray) -> Unit) {
    private var reg = 0L
    private var pos = 0L // index of the bit just pushed
    private val candidates = ArrayDeque<Long>() // positions of recent marker-like patterns
    var locked = false
        private set
    private var nextAsm = 0L
    private var hope = NOWHERE

    /** Markers in a row that were not where they were due, while locked. */
    var misses = 0
        private set

    /** Where the last marker was due, while locked: its last bit, counted from 1 since the last reset. */
    val due: Long get() = nextAsm - FRAME_BITS

    private val frame = ByteArray(FRAME_BYTES)
    private var collecting = false
    private var collected = 0 // bits

    var framesEmitted = 0
        private set

    /** Starts again. A marker ending at bit [hope], give or take two, needs no second one: the frames were followed up to there. */
    fun reset(hope: Long = NOWHERE) {
        reg = 0; pos = 0; candidates.clear(); locked = false; misses = 0; collecting = false; collected = 0
        this.hope = hope
    }

    fun push(bit: Int) {
        pos++
        reg = ((reg shl 1) or bit.toLong()) and 0xFFFFFFFFL
        if (collecting) {
            val i = collected++
            if (bit == 1) frame[i shr 3] = (frame[i shr 3].toInt() or (0x80 shr (i and 7))).toByte()
            if (collected == FRAME_BYTES * 8) {
                collecting = false
                framesEmitted++
                onFrame(frame.copyOf())
            }
        }
        val errors = Integer.bitCount((reg xor ASM).toInt())
        if (locked) {
            if (pos == nextAsm) {
                if (errors <= TOLERANCE) misses = 0 else if (++misses > MAX_MISSES) { locked = false; candidates.clear(); collecting = false; return }
                nextAsm += FRAME_BITS
                startFrame()
            }
        } else if (pos >= 32 && errors <= SEARCH_TOLERANCE) {
            // A random pattern inside the data matches about once in 10⁵ bits, so keep every candidate of the last frame
            // instead of only the latest: one false match must not hide the real marker.
            while (candidates.isNotEmpty() && candidates.first() < pos - FRAME_BITS) candidates.removeFirst()
            if (candidates.contains(pos - FRAME_BITS) || pos in hope - 2..hope + 2) {
                locked = true; misses = 0; candidates.clear()
                nextAsm = pos + FRAME_BITS
                startFrame()
            } else {
                candidates.addLast(pos)
            }
        }
    }

    private fun startFrame() {
        frame.fill(0)
        collected = 0
        collecting = true
    }

    companion object {
        const val ASM = 0x1ACFFC1DL
        const val FRAME_BYTES = 1020 // after the marker
        const val FRAME_BITS = 1024L * 8
        private const val SEARCH_TOLERANCE = 4
        private const val TOLERANCE = 10
        private const val MAX_MISSES = 4
        private const val NOWHERE = -FRAME_BITS
    }
}
