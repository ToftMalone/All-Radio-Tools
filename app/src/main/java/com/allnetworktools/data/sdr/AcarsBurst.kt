package com.allnetworktools.data.sdr

import java.util.PriorityQueue
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Finds the bursts of one ACARS channel in its complex samples at [RATE] and has each read whole by an [AcarsBurst] once it
 * is over. A burst shows by its carrier, which holds half of its power or more on one line of the spectrum.
 */
internal class AcarsBurstFinder(private val burst: AcarsBurst, private val onFrame: (body: ByteArray, len: Int, end: Long) -> Unit) {
    private val xr = FloatArray(AcarsBurst.RING)
    private val xi = FloatArray(AcarsBurst.RING)
    private var n = 0L
    private val fft = Fft(FFT)
    private val fr = FloatArray(FFT)
    private val fi = FloatArray(FFT)
    private var start = -1L
    private var missed = 0
    /** The line's frequency (Hz) and power at each look since the burst began. */
    private val lineHz = FloatArray(LOOKS)
    private val linePw = FloatArray(LOOKS)
    private var looks = 0

    fun push(re: Float, im: Float) {
        val i = (n and AcarsBurst.MASK).toInt()
        xr[i] = re; xi[i] = im
        n++
        if (n and (STEP - 1L) == 0L && n >= FFT) look()
    }

    private fun power(k: Int): Float { val i = k and (FFT - 1); return fr[i] * fr[i] + fi[i] * fi[i] }

    private fun look() {
        for (i in 0 until FFT) { val a = ((n - FFT + i) and AcarsBurst.MASK).toInt(); fr[i] = xr[a] * WINDOW[i]; fi[i] = xi[a] * WINDOW[i] }
        fft.forward(fr, fi)
        var top = 0
        var all = 0f
        for (k in -REACH..REACH) { val p = power(k); all += p; if (p > power(top)) top = k }
        for (k in top - 2..top + 2) all -= power(k)
        val line = power(top)
        if (line > LINE * all / (2 * REACH - 4)) {
            if (start < 0) { start = n - FFT; looks = 0 }
            missed = 0
            val l = sqrt(power(top - 1)); val r = sqrt(power(top + 1))
            val e = l - 2 * sqrt(line) + r
            if (looks < LOOKS) {
                lineHz[looks] = ((top + if (e < 0) (0.5f * (l - r) / e).coerceIn(-0.5f, 0.5f) else 0f) * RATE / FFT).toFloat()
                linePw[looks++] = line
            }
        } else if (start >= 0) missed++
        if (start < 0) return
        val full = n - start > AcarsBurst.RING - 2048
        if (missed < GONE && !full) return
        val from = maxOf(start - MARGIN, n - AcarsBurst.RING + 8, 0)
        burst.read(xr, xi, from, (minOf(n - STEP * missed + MARGIN, n) - from).toInt(), offset()) { body, len, end -> onFrame(body, len, from + end) }
        // A carrier that stays on (another station's) is read by stretches, each holding the longest message of its edge whole.
        start = if (full && missed < GONE) n - LONGEST else -1
        looks = 0; missed = 0
    }

    /** The carrier's frequency: the middle one of the looks that agree with the strongest. */
    private fun offset(): Double {
        var top = 0
        for (i in 1 until looks) if (linePw[i] > linePw[top]) top = i
        var k = 0
        val near = lineHz[top]
        for (i in 0 until looks) if (abs(lineHz[i] - near) < 60f) lineHz[k++] = lineHz[i]
        java.util.Arrays.sort(lineHz, 0, k)
        return lineHz[k / 2].toDouble()
    }

    companion object {
        const val RATE = 24_000.0
        private const val FFT = 1024
        /** A look at the spectrum every 11 ms; the burst is over after [GONE] without the line. */
        private const val STEP = 256
        private const val GONE = 3
        private const val LOOKS = AcarsBurst.RING / STEP
        /** Samples read on either side of the looks that showed the line. */
        private const val MARGIN = 300L
        /** The longest message, with what is sent before it: 0.95 s. */
        private const val LONGEST = 23_000L
        /** 4.4 kHz either way: a radio 20 ppm off and a sender 13 ppm off. */
        private const val REACH = 190
        /**
         * How far the line stands over the mean of the other bins: a few hundred times in the weakest burst that reads.
         * Noise alone passes 14 a few times a minute, and then holds no sync.
         */
        private const val LINE = 14f
        private val WINDOW = FloatArray(FFT) { (0.5 - 0.5 * cos(2 * PI * (it + 0.5) / FFT)).toFloat() }
    }
}

/**
 * Reads the messages of a whole ACARS burst, which [AcarsDecoder] does from the envelope alone as the sound comes. Knowing
 * the burst, the carrier gives the phase (over 20 ms around each instant), so the sound is taken on the carrier's axis and the noise
 * across it is left out; the bits go through the filter matched to them; each character is the likeliest that its parity
 * allows; and the check bytes choose among the likeliest sets of characters. Half of the messages are read at some
 * 42 dB-Hz of carrier to noise instead of 44.
 *
 * Its buffers are for one burst at a time: the channels of a receiver share one.
 */
internal class AcarsBurst {
    /** The burst at 0 Hz, its sound, the sound brought down by 1800 Hz, and what comes out of the matched filter. */
    private val br = FloatArray(RING)
    private val bi = FloatArray(RING)
    private val sound = FloatArray(RING)
    private val ur = FloatArray(RING)
    private val ui = FloatArray(RING)
    private val yr = FloatArray(RING)
    private val yi = FloatArray(RING)
    /** Each bit, positive for a 1 (or for a 0: the sync tells), larger when clearer. */
    private val soft = FloatArray(RING / SPB + 1)
    private val buf = ByteArray(MAX_CHARS + 2)

    /**
     * The [count] samples from [from] of the rings [xr], [xi], their carrier [hz] off. [onFrame] gets each message's
     * characters up to its suffix, parity included, and the place of its end in samples from the first.
     */
    fun read(xr: FloatArray, xi: FloatArray, from: Long, count: Int, hz: Double, onFrame: (ByteArray, Int, Long) -> Unit) {
        if (count < 2000) return
        val wr = cos(-2 * PI * hz / AcarsBurstFinder.RATE); val wi = sin(-2 * PI * hz / AcarsBurstFinder.RATE)
        var pr = 1.0; var pi = 0.0
        for (i in 0 until count) {
            val at = ((from + i) and MASK).toInt()
            br[i] = (xr[at] * pr - xi[at] * pi).toFloat(); bi[i] = (xr[at] * pi + xi[at] * pr).toFloat()
            val t = pr * wr - pi * wi; pi = pr * wi + pi * wr; pr = t
        }
        // The carrier is the mean over 10 ms taken twice, a triangle of 20 ms.
        mean(br, ur, count); mean(ur, yr, count)
        mean(bi, ui, count); mean(ui, yi, count)
        for (i in 0 until count) {
            val c = sqrt(yr[i] * yr[i] + yi[i] * yi[i]) + 1e-9f
            sound[i] = (br[i] * yr[i] + bi[i] * yi[i]) / c - c
        }
        for (i in 0 until count) { ur[i] = sound[i] * MIX_COS[i % MIX]; ui[i] = -sound[i] * MIX_SIN[i % MIX] }
        for (i in 0 until count - PULSE) {
            var a = 0f; var b = 0f
            for (k in 0 until PULSE) { a += HALF_SINE[k] * ur[i + k]; b += HALF_SINE[k] * ui[i + k] }
            yr[i] = a; yi[i] = b
        }
        val bits = (count - PULSE) / SPB - 1
        // On the right phase the points lie on two axes a quarter turn apart, bit by bit in turn, and their squares add up.
        var best = 0; var top = -1.0
        for (p in 0 until SPB) {
            var a = 0.0; var b = 0.0
            for (k in 0 until bits) {
                val x = yr[p + SPB * k]; val y = yi[p + SPB * k]
                if (k and 1 == 0) { a += x * x - y * y; b += 2 * x * y } else { a -= x * x - y * y; b -= 2 * x * y }
            }
            val v = a * a + b * b
            if (v > top) { top = v; best = p }
        }
        for (d in 0..2) {
            val p = best + (if (d == 2) -1 else d)
            if (p < 0) continue
            decide(p, bits)
            if (messages(bits) { len, end -> onFrame(buf, len, p + SPB * end.toLong()) }) return
        }
    }

    /** [a]'s mean over [CARRIER] samples on each side, fewer at the ends. */
    private fun mean(a: FloatArray, out: FloatArray, count: Int) {
        var s = 0.0
        for (i in 0 until minOf(CARRIER, count)) s += a[i]
        for (i in 0 until count) {
            if (i + CARRIER < count) s += a[i + CARRIER]
            if (i > CARRIER) s -= a[i - CARRIER - 1]
            out[i] = (s / (minOf(i + CARRIER, count - 1) - maxOf(i - CARRIER, 0) + 1)).toFloat()
        }
    }

    /** The soft bits at sampling phase [p], against the axis of the [AXIS] bits on each side, which is followed so that it never jumps half a turn. */
    private fun decide(p: Int, bits: Int) {
        var a = 0.0; var b = 0.0
        fun add(k: Int, g: Double) {
            if (k !in 0 until bits) return
            val x = yr[p + SPB * k]; val y = yi[p + SPB * k]
            val s = if (k and 1 == 0) g else -g
            a += s * (x * x - y * y); b += s * 2 * x * y
        }
        for (k in 0 until AXIS) add(k, 1.0)
        var last = 0.0
        for (k in 0 until bits) {
            add(k + AXIS, 1.0); add(k - AXIS - 1, -1.0)
            var th = 0.5 * atan2(b, a)
            if (k > 0) { while (th - last > PI / 2) th -= PI; while (th - last < -PI / 2) th += PI }
            last = th
            val x = yr[p + SPB * k]; val y = yi[p + SPB * k]
            val c = cos(th).toFloat(); val s = sin(th).toFloat()
            // The quarter turn gained every bit is undone.
            soft[k] = when (k and 3) { 0 -> x * c + y * s; 1 -> y * c - x * s; 2 -> -x * c - y * s; else -> x * s - y * c }
        }
    }

    /** Looks for `SYN SYN SOH`, either way up, and reads behind the [SYNCS] clearest; true when a message was given. */
    private fun messages(bits: Int, onFrame: (Int, Int) -> Unit): Boolean {
        val found = ArrayList<Pair<Int, Float>>()
        for (k in 0 until bits - 24 - 13 * 8) {
            var s = 0f; var e = 0f
            for (j in 0 until 24) { s += if (SYNC[j]) soft[k + j] else -soft[k + j]; e += abs(soft[k + j]) }
            if (abs(s) > 0.72f * e) found += k + 24 to s
        }
        found.sortByDescending { abs(it.second) }
        var until = -1
        var since = -1
        var any = false
        for ((at, s) in found.take(SYNCS)) {
            if (at in since..until) continue
            val len = message(at, if (s > 0) 1f else -1f, bits)
            if (len == 0) continue
            since = at; until = at + 8 * (len + 3); any = true
            onFrame(len, until)
        }
        return any
    }

    /** Another reading of the character [at]: the bits to change, what that costs, and what it does to the check. */
    private class Change(val at: Int, val mask: Int, val cost: Float) { var check = 0 }
    /** Some of the changes, as the bits of [set], [last] the dearest. */
    private class Pick(val cost: Float, val last: Int, val set: Long)

    /** Reads the message whose first character starts at bit [at] into [buf]; its length, 0 when it cannot be trusted. */
    private fun message(at: Int, sign: Float, bits: Int): Int {
        val len = end(at, sign, bits) + 1
        if (len == 0) return 0
        val to = at + 8 * (len + 2)
        var mean = 0f
        for (k in at until to) mean += abs(soft[k])
        mean /= to - at
        var spread = 0f
        for (k in at until to) { val d = abs(soft[k]) - mean; spread += d * d }
        // Brings the soft bits to log-odds. The spread is a little under the noise's near the limit, hence the 1.3.
        val scale = 2 * mean / maxOf(1.3f * spread / (to - at), 0.01f * mean * mean)
        val changes = ArrayList<Change>()
        // The log of the chances of all the readings together, over those of a reading that costs nothing.
        var total = 0.0
        for (i in 0 until len) {
            var c1 = Float.MAX_VALUE; var c2 = c1; var c3 = c1
            var w1 = 0; var w2 = 0; var w3 = 0
            var sum = 0.0
            for (c in 0 until 128) {
                val w = Acars.withParity(c)
                var cost = rarity(c, i, len)
                for (b in 0 until 8) { val x = sign * soft[at + 8 * i + b]; if ((x > 0) != ((w shr b) and 1 == 1)) cost += abs(x) * scale }
                sum += exp(-cost.toDouble())
                when {
                    cost < c1 -> { c3 = c2; w3 = w2; c2 = c1; w2 = w1; c1 = cost; w1 = w }
                    cost < c2 -> { c3 = c2; w3 = w2; c2 = cost; w2 = w }
                    cost < c3 -> { c3 = cost; w3 = w }
                }
            }
            total += ln(sum) + c1
            buf[i] = w1.toByte()
            changes += Change(i, w1 xor w2, c2 - c1); changes += Change(i, w1 xor w3, c3 - c1)
        }
        // The two check bytes have no parity: their bits as read, or one of the two least clear the other way.
        for (i in len until len + 2) {
            var v = 0
            var a = 0; var b = 1
            fun clear(k: Int) = abs(soft[at + 8 * i + k]) * scale
            if (clear(b) < clear(a)) { a = 1; b = 0 }
            for (k in 0 until 8) {
                if (sign * soft[at + 8 * i + k] > 0) v = v or (1 shl k)
                total += ln(1 + exp(-clear(k).toDouble()))
                if (k > 1) { if (clear(k) < clear(a)) { b = a; a = k } else if (clear(k) < clear(b)) b = k }
            }
            buf[i] = v.toByte()
            changes += Change(i, 1 shl a, clear(a)); changes += Change(i, 1 shl b, clear(b))
        }
        if (!mend(len, changes, total) || !Acars.printableHeader(buf)) return 0
        return len
    }

    /** The place of the suffix (ETX or ETB) that a DEL follows after two check bytes, -1 when there is none. */
    private fun end(at: Int, sign: Float, bits: Int): Int {
        var best = -1; var top = 0f
        for (e in 12 until minOf((bits - at) / 8, MAX_CHARS) - 3) for (suffix in ENDS) {
            var s = 0f; var t = 0f
            for (b in 0 until 8) {
                val x = sign * soft[at + 8 * e + b]; val y = sign * soft[at + 8 * (e + 3) + b]
                s += (if ((suffix shr b) and 1 == 1) x else -x) + (if ((DEL shr b) and 1 == 1) y else -y)
                t += abs(x) + abs(y)
            }
            if (s > 0.8f * t && s > top) { top = s; best = e }
        }
        return best
    }

    /**
     * Makes the check of [buf] right with the cheapest set of [changes], [TRIES] sets at most. 250 tries at a 16-bit
     * check would let a wrong text through for one unreadable message in 260. So the first set whose check is right is
     * believed only if the chance that this is what was sent (its share of [total]) is [ODDS] times the chance that what
     * was sent has not come up yet and this check is right by luck.
     */
    private fun mend(len: Int, changes: ArrayList<Change>, total: Double): Boolean {
        val check = Acars.crc(buf, 0, len + 2)
        if (check == 0) return true
        changes.sortBy { it.cost }
        val n = minOf(changes.size, CHANGES)
        val one = ByteArray(len + 2)
        for (i in 0 until n) { val c = changes[i]; one[c.at] = c.mask.toByte(); c.check = Acars.crc(one, 0, len + 2); one[c.at] = 0 }
        val queue = PriorityQueue<Pick>(compareBy { it.cost })
        queue += Pick(changes[0].cost, 0, 1L)
        var tried = exp(-total)
        repeat(TRIES) {
            val p = queue.poll() ?: return false
            val chance = exp(-p.cost - total)
            tried += chance
            var c = check
            var places = 0
            val seen = HashSet<Int>()
            for (j in 0..p.last) if ((p.set shr j) and 1L == 1L) { c = c xor changes[j].check; seen += changes[j].at; places++ }
            if (c == 0 && seen.size == places) {
                if (chance * 65536 < ODDS * maxOf(1e-9, 1 - tried)) return false
                for (j in 0..p.last) if ((p.set shr j) and 1L == 1L) buf[changes[j].at] = (buf[changes[j].at].toInt() xor changes[j].mask).toByte()
                return true
            }
            val next = p.last + 1
            if (next < n) {
                queue += Pick(p.cost + changes[next].cost, next, p.set or (1L shl next))
                queue += Pick(p.cost + changes[next].cost - changes[p.last].cost, next, (p.set and (1L shl p.last).inv()) or (1L shl next))
            }
        }
        return false
    }

    /** What a character costs before it is heard: nothing for what messages are made of (capitals, figures, signs), more for the rest. */
    private fun rarity(c: Int, i: Int, len: Int): Float = when {
        i == len - 1 -> if (c == Acars.ETX || c == Acars.ETB) 0f else 30f
        i == 8 -> if (c == NAK || c in 0x41..0x5A || c in 0x30..0x39) 0f else 4f
        i == 12 -> if (c == Acars.STX) 0f else 6f
        c in 0x20..0x5F -> 0f
        i > 12 && (c == 0x0D || c == 0x0A) -> 2f
        else -> 5f
    }

    companion object {
        /** 2.7 s at 24 kS/s. */
        const val RING = 65536
        const val MASK = (RING - 1).toLong()
        private const val SPB = 10
        private const val PULSE = 2 * SPB
        private const val MIX = 40
        private const val CARRIER = 120
        private const val AXIS = 48
        private const val SYNCS = 3
        private const val MAX_CHARS = 250
        private const val TRIES = 250
        private const val CHANGES = 40
        private const val ODDS = 1000.0
        private const val NAK = 0x15
        private val DEL = Acars.withParity(Acars.DEL)
        private val ENDS = intArrayOf(Acars.withParity(Acars.ETX), Acars.withParity(Acars.ETB))
        private val SYNC = BooleanArray(24) { (Acars.withParity(if (it < 16) Acars.SYN else Acars.SOH) shr (it % 8)) and 1 == 1 }
        private val MIX_COS = FloatArray(MIX) { cos(2 * PI * 1800 * it / AcarsBurstFinder.RATE).toFloat() }
        private val MIX_SIN = FloatArray(MIX) { sin(2 * PI * 1800 * it / AcarsBurstFinder.RATE).toFloat() }
        private val HALF_SINE = FloatArray(PULSE) { sin(PI * (it + 0.5) / PULSE).toFloat() }
    }
}
