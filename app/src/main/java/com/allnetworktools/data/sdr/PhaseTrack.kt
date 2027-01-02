package com.allnetworktools.data.sdr

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.sin

/**
 * The phase of a carrier whose symbols are not known, through a continuous stream too weak for a loop to hold on to. Of [bins]
 * phases, half a turn of them for symbols of two signs or a quarter for [four] phases, every symbol favours those it
 * lies well on, and a move to the next one costs [move]; the likeliest road through a [block] of symbols is then found forward and
 * backward, with [ahead] symbols of what follows, where a loop only knows what came before. It holds below 0 dB a symbol, if
 * the carrier is known within a few ten-thousandths of a turn a symbol: the slope [follow] finds is for keeping it there.
 */
internal class PhaseTrack(val block: Int, val ahead: Int, private val bins: Int, private val four: Boolean, private val move: Float) {
    private val turn = if (four) PI / 2 else PI
    private val c = FloatArray(bins) { cos(turn * it / bins).toFloat() }
    private val s = FloatArray(bins) { sin(turn * it / bins).toFloat() }
    private val likely = FloatArray((block + ahead) * bins)
    /** The weight of each phase before each symbol, the block's first being what the one before left. */
    private val road = FloatArray((block + ahead + 1) * bins)
    private var back = FloatArray(bins)
    private var next = FloatArray(bins)
    private var last = 0.0

    /** The phase at each symbol of the block, in radians, without jumps from block to block; true but for a multiple of half or a quarter of a turn. */
    val phase = DoubleArray(block)

    /** Another carrier. */
    fun reset() { road.fill(0f, 0, bins); last = 0.0 }

    /**
     * Follows the next [block] symbols and [ahead] more in [re] and [im]: [gain] is twice their amplitude over the power of their noise. Returns
     * the slope of the phase, in radians a symbol.
     */
    fun follow(re: FloatArray, im: FloatArray, gain: Float): Double {
        val n = block + ahead
        val g = if (four) gain * 0.70710677f else gain
        for (k in 0 until n) for (b in 0 until bins) {
            val x = abs(re[k] * c[b] + im[k] * s[b]) * g
            likely[k * bins + b] = lnCosh(x) + if (four) lnCosh(abs(im[k] * c[b] - re[k] * s[b]) * g) else 0f
        }
        for (k in 0 until n) {
            val o = k * bins
            var top = -1e30f
            for (b in 0 until bins) {
                val v = maxOf(road[o + b], maxOf(road[o + before(b)], road[o + after(b)]) - move) + likely[o + b]
                road[o + bins + b] = v
                if (v > top) top = v
            }
            for (b in 0 until bins) road[o + bins + b] -= top
        }
        back.fill(0f)
        for (k in n - 1 downTo 0) {
            if (k < block) phase[k] = best((k + 1) * bins)
            for (b in 0 until bins) back[b] += likely[k * bins + b]
            var top = -1e30f
            for (b in 0 until bins) { val v = maxOf(back[b], maxOf(back[before(b)], back[after(b)]) - move); next[b] = v; if (v > top) top = v }
            for (b in 0 until bins) next[b] -= top
            val t = back; back = next; next = t
        }
        road.copyInto(road, 0, block * bins, (block + 1) * bins)
        var xy = 0.0; var xx = 0.0
        for (k in 0 until block) {
            last = phase[k] + turn * Math.round((last - phase[k]) / turn)
            phase[k] = last
            val x = k - (block - 1) / 2.0
            xy += x * last; xx += x * x
        }
        last = Math.IEEEremainder(last, 2 * PI)
        return xy / xx
    }

    private fun before(b: Int) = if (b == 0) bins - 1 else b - 1
    private fun after(b: Int) = if (b == bins - 1) 0 else b + 1

    /** The phase with the most weight forward and backward, between the bins. */
    private fun best(o: Int): Double {
        var top = 0
        for (b in 1 until bins) if (road[o + b] + back[b] > road[o + top] + back[top]) top = b
        val v = road[o + top] + back[top]
        val l = road[o + before(top)] + back[before(top)]; val r = road[o + after(top)] + back[after(top)]
        val bend = l + r - 2 * v
        return turn * (top + if (bend < -1e-6f) (0.5f * (l - r) / bend).coerceIn(-0.5f, 0.5f) else 0f) / bins
    }

    private companion object {
        /** ln(cosh x) + ln 2, x not negative. */
        fun lnCosh(x: Float) = if (x > 4) x else x + ln(1 + exp(-2 * x))
    }
}
