package com.allnetworktools.data.sdr

import java.util.concurrent.ConcurrentLinkedDeque
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * When samples were taken, told from when their buffers come. A buffer may be handed over late, never early: the least late
 * of the last [KEPT] sets the clock. [rate] is in IQ pairs a second.
 */
class SampleClock(private val rate: Int) {
    private val late = LongArray(KEPT)
    private var buffers = 0L
    private var spanNs = 0L

    /** A buffer of [len] bytes came at [nowNs]: when its last sample was taken. */
    fun arrived(len: Int, nowNs: Long): Long {
        spanNs += len * 500_000_000L / rate
        late[(buffers++ % KEPT).toInt()] = nowNs - spanNs
        var least = Long.MAX_VALUE
        for (i in 0 until min(buffers, KEPT.toLong()).toInt()) least = min(least, late[i])
        return spanNs + least
    }

    private companion object { const val KEPT = 8 }
}

/**
 * Where a radio that hops was, and when. One thread moves it ([leave], [arrive]) without waiting for the samples; the one
 * that reads them has each buffer cut by the stays its samples come from ([sort]). What was taken on the way is left out,
 * with a margin: a HackRF may answer before it has moved, and loses a few samples each time, which puts the
 * [SampleClock] off for a moment.
 */
class Stays<T : Any> {
    private class Stay<T>(val at: T, val fromNs: Long) { @Volatile var untilNs = Long.MAX_VALUE }

    private val all = ConcurrentLinkedDeque<Stay<T>>()
    @Volatile private var last: Stay<T>? = null

    /** The radio is asked elsewhere at [nowNs]. */
    fun leave(nowNs: Long) { last?.let { if (it.untilNs == Long.MAX_VALUE) it.untilNs = nowNs - BEFORE_NS } }

    /** It said at [nowNs] that it is at [at]: when the stay there begins. */
    fun arrive(at: T, nowNs: Long): Long {
        val s = Stay(at, nowNs + AFTER_NS)
        last = s
        all.addLast(s)
        return s.fromNs
    }

    /**
     * A buffer of [len] bytes of IQ pairs at [rate], its last sample taken at [endNs]: [part] gets each stay's share (its
     * first byte, how many), and [over] each stay whose last sample has come.
     */
    fun sort(len: Int, endNs: Long, rate: Int, part: (T, from: Int, count: Int) -> Unit, over: (T) -> Unit) {
        val startNs = endNs - len * 500_000_000L / rate
        fun pairs(ns: Long) = (ns * rate / 1_000_000_000L).toInt()
        while (true) {
            val s = all.peekFirst() ?: return
            val until = s.untilNs
            val a = max(startNs, s.fromNs)
            val b = min(endNs, until)
            if (b > a) {
                val from = 2 * pairs(a - startNs)
                val to = min(len, 2 * pairs(b - startNs))
                if (to > from) part(s.at, from, to - from)
            }
            if (until > endNs) return
            all.pollFirst()
            over(s.at)
        }
    }

    private companion object {
        const val BEFORE_NS = 800_000L
        const val AFTER_NS = 2_000_000L
    }
}

/** How loud the samples are when nobody speaks, whatever is said in between. */
class FloorMeter {
    private val powers = DoubleArray(MOST)
    private var n = 0

    fun reset() { n = 0 }

    /** [count] bytes of signed 8-bit IQ pairs, the first at [from]: one block in four is looked at. */
    fun feed(buf: ByteArray, from: Int, count: Int) {
        var p = from
        while (p + 2 * BLOCK <= from + count && n < MOST) {
            var si = 0L
            var sq = 0L
            var ss = 0L
            for (i in p until p + 2 * BLOCK step 2) { val a = buf[i].toInt(); val b = buf[i + 1].toInt(); si += a; sq += b; ss += a * a + b * b }
            val mi = si.toDouble() / BLOCK
            val mq = sq.toDouble() / BLOCK
            powers[n++] = ss.toDouble() / BLOCK - mi * mi - mq * mq
            p += 8 * BLOCK
        }
    }

    /** In dB of full scale, the constant offset taken away: the level one block in ten stays under; null when too few came. */
    fun level(): Double? {
        if (n < LEAST) return null
        java.util.Arrays.sort(powers, 0, n)
        return 10 * log10(max(powers[n / 10], 1e-3) / (128.0 * 128.0))
    }

    private companion object { const val BLOCK = 256; const val MOST = 512; const val LEAST = 16 }
}

/**
 * The gain (LNA + VGA) of each place a hopping radio goes back to, from the noise there: enough for it to stand over the
 * converter's own, so that the faintest frame is caught, and no more. Loud frames then clip, and those of the
 * controllers are read all the same: at 6 Mbit/s nothing hangs on how loud a sample is. An automatic gain that keeps the
 * loudest from clipping would be led by the busiest neighbour, and deafen the radio everywhere else. So it goes up at
 * once, but down only after [SURE] stays in a row: a neighbour who never paused during one looks like noise.
 */
class FloorGain {
    private class Place {
        var gain = START
            private set
        private var over = 0
        private var most = 0.0

        fun want(db: Double) {
            if (db >= gain - SLACK_DB) { over = 0; if (db > gain + SLACK_DB) set(db); return }
            most = if (over++ == 0) db else max(most, db)
            if (over == SURE) set(most)
        }

        private fun set(db: Double) { over = 0; gain = ((db / 2).roundToInt() * 2).coerceIn(LEAST, MOST) }
    }

    private val places = HashMap<Int, Place>()

    @Synchronized fun of(place: Int): Int = places[place]?.gain ?: START

    /** At [place], with [gain], the noise was at [floorDb]. */
    @Synchronized fun heard(place: Int, gain: Int, floorDb: Double) = places.getOrPut(place) { Place() }.want(gain + AIM_DB - floorDb)

    companion object {
        /** What a HackRF needs at 20 MS/s, its amplifier off. */
        const val START = 66
        /** Four steps of the 8-bit converter, rms. */
        const val AIM_DB = -30.0
        const val SLACK_DB = 3.0
        const val SURE = 3
        const val LEAST = 16
        const val MOST = 90
    }
}

/**
 * Where the radio listens next for the controllers: every channel in turn, a moment each, over and over. One stay in
 * four goes back to where an Xbox is, or else to where something spoke that could not be read yet. In between, Bluetooth.
 */
class PadPlan(private val channels: List<Int>, private val fixed: Int? = null, known: Collection<Int> = emptyList(), nowMs: Long = 0) {
    /** [channel] is [BLUETOOTH], or an Xbox one. */
    class Stop(val channel: Int, val ms: Int)

    private class Place { var xboxMs = NEVER; var spoken = false; var stop = -9 }

    private val places = channels.associateWith { ch -> Place().also { if (ch in known) it.xboxMs = nowMs } }
    private var stops = 0
    private var next = 0
    private var sinceBluetooth = 0
    private var sinceBack = 0

    /** Times all the channels were gone round. */
    @Volatile var rounds = 0
        private set

    /** The buttons of a controller can be read: every other stay is for it. */
    @Volatile var reading = false

    @Synchronized fun next(nowMs: Long): Stop {
        stops++
        if (sinceBluetooth >= if (fixed != null) 1 else BLUETOOTH_EVERY) { sinceBluetooth = 0; return Stop(BLUETOOTH, BLUETOOTH_MS) }
        if (fixed != null) { sinceBluetooth++; rounds++; return Stop(fixed, FIXED_MS) }
        if (sinceBack >= if (reading) 1 else BACK_EVERY) { sinceBack = 0; back(nowMs)?.let { return stop(it) } }
        sinceBluetooth++; sinceBack++
        val ch = channels[next]
        next = (next + 1) % channels.size
        if (next == 0) rounds++
        return stop(ch)
    }

    private fun stop(ch: Int): Stop { places.getValue(ch).stop = stops; return Stop(ch, STAY_MS) }

    /** The one left the longest ago, unless the radio is just out of it. */
    private fun back(nowMs: Long): Int? {
        val xbox = places.filterValues { nowMs - it.xboxMs < XBOX_MS }
        return xbox.ifEmpty { places.filterValues { it.spoken } }.minByOrNull { it.value.stop }?.takeIf { stops - it.value.stop > 1 }?.key
    }

    /** What a stay on [channel] gave: frames of an [xbox], or only something that [spoke]. */
    @Synchronized fun heard(channel: Int, xbox: Boolean, spoke: Boolean, nowMs: Long) {
        val p = places[channel] ?: return
        p.spoken = spoke
        if (xbox) p.xboxMs = nowMs
    }

    companion object {
        const val BLUETOOTH = 0
        /** A controller speaks every 8 ms: one frame at least, whole. */
        const val STAY_MS = 10
        private const val FIXED_MS = 150
        private const val BLUETOOTH_MS = 50
        /** Bluetooth comes after this many channels of the round: three times a round. */
        private const val BLUETOOTH_EVERY = 9
        private const val BACK_EVERY = 3
        /** How long a channel counts as an Xbox's after the last frame. */
        private const val XBOX_MS = 30_000L
        private const val NEVER = Long.MIN_VALUE / 2
    }
}
