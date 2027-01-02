package com.allnetworktools.data.sdr

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/** One 802.11b frame: the MPDU (FCS included), its rate, its preamble, and how it was received. */
class DsssFrame(
    val mpdu: ByteArray,
    /** 1 or 2 Mbit/s. */
    val rateMbps: Int,
    val shortPreamble: Boolean,
    val fcsOk: Boolean,
    /** Level of the despread symbols, dB of full scale, and the signal to noise ratio after despreading. */
    val levelDb: Float,
    val snrDb: Float,
    /** Where the frame started, in microseconds of the sample stream (monotonic, across retunes). */
    val atUs: Long,
)

/**
 * IEEE 802.11b DSSS receiver (clause 16 of 802.11-2016): 1 Mbit/s DBPSK and 2 Mbit/s DQPSK, long and short
 * preambles, at [sampleRate] samples per second (5 to 40 MS/s, a multiple of five per microsecond). Frames at 5.5 and
 * 11 Mbit/s (CCK) are counted but not decoded: management frames, and what attack tools send, go at 1 or 2 Mbit/s.
 *
 * - Found: the Barker code comes back every microsecond, turned by the data. The product of a microsecond with the one
 *   before, squared, has one angle all along the preamble; added up over 96 of them it stands out of the noise 4 dB
 *   below the level where a beacon can be read.
 * - Placed: the scrambled ones (or zeros) of the SYNC field are one row of 127 bits, whatever the scrambler's seed.
 *   Where the symbols stand in it tells the sign of each, hence the carrier and the waveform of one symbol as the radio's
 *   filter and the echoes left it, which serves as matched filter from there on.
 * - Read: each symbol along the phase the ones before it left, where telling it from the one before takes 1 dB more. The
 *   PLCP header's CRC-16 and the frame's FCS are checked, and tell which of the least clear symbols were wrong. The symbols'
 *   clock is first taken from the carrier, as one crystal mostly makes both, then follows the symbols themselves.
 */
class DsssReceiver(private val sampleRate: Int, private val onFrame: (DsssFrame) -> Unit) {
    private val n = sampleRate / 1_000_000

    init { require(n in FIFTHS..40 && n % FIFTHS == 0 && sampleRate % 1_000_000 == 0) { "rate $sampleRate" } }

    /** Barker-11 averaged over each sample of a microsecond: one symbol, as long as its own waveform is not known. */
    private val barker = FloatArray(n) { i ->
        // Sample i covers [i/n, (i+1)/n) µs, chip c covers [c/11, (c+1)/11).
        var acc = 0.0
        for (c in 0 until 11) acc += BARKER[c] * max(0.0, min((i + 1.0) / n, (c + 1) / 11.0) - max(i.toDouble() / n, c / 11.0))
        (acc * n).toFloat()
    }

    /** Frames decoded, and CCK frames skipped, since the start. */
    var frames = 0
        private set
    var cckFrames = 0
        private set

    // ---- The samples ----
    /** [size] samples, the first one the [base]th since the start. */
    private val xr = FloatArray(SIZE)
    private val xi = FloatArray(SIZE)
    private var size = HEAD * n
    private var base = -size.toLong()
    private var dcR = 0f
    private var dcI = 0f
    private var centred = 0

    /** Forgets what is under way, as after a change of channel. */
    fun reset() {
        base += size - HEAD * n
        size = HEAD * n
        xr.fill(0f, 0, size)
        xi.fill(0f, 0, size)
        reading = false
        floor = 0
        restart(size)
    }

    fun feed(buf: ByteArray, count: Int) {
        var off = 0
        while (off + 1 < count) {
            val m = room((count - off) / 2)
            for (i in 0 until m) { xr[size + i] = buf[off + 2 * i] / 128f; xi[size + i] = buf[off + 2 * i + 1] / 128f }
            take(m)
            off += 2 * m
        }
    }

    /** Complex float samples (tests). */
    fun feed(sRe: FloatArray, sIm: FloatArray, count: Int) {
        var off = 0
        while (off < count) {
            val m = room(count - off)
            System.arraycopy(sRe, off, xr, size, m)
            System.arraycopy(sIm, off, xi, size, m)
            take(m)
            off += m
        }
    }

    /** How many of the [left] samples to come go in now; lets go of the oldest ones when there is no room. */
    private fun room(left: Int): Int {
        if (SIZE - size < CHUNK) {
            val by = min(if (reading) at.toInt() - 2 * n else scan - BACK * n, size)
            System.arraycopy(xr, by, xr, 0, size - by)
            System.arraycopy(xi, by, xi, 0, size - by)
            size -= by
            base += by
            scan -= by
            floor = max(0, floor - by)
            if (due > 0) due -= by
            at -= by
            placed -= by
        }
        return min(CHUNK, left)
    }

    /** The [m] samples put behind [size] are in: takes the radio's own offset off them, then looks and reads on. */
    private fun take(m: Int) {
        // The mean of all that came so far, then a slow one: a strong frame must not pull it.
        var a = 0f
        var b = 0f
        for (i in size until size + m) { a += xr[i]; b += xi[i] }
        centred = min(centred + m, DC_SAMPLES)
        dcR += (a - m * dcR) / centred
        dcI += (b - m * dcI) / centred
        for (i in size until size + m) { xr[i] -= dcR; xi[i] -= dcI }
        size += m
        while (if (reading) read() else find()) Unit
    }

    // ---- The finder ----
    /** Next sample to look at, and where the last frame ended: what comes before it is another sender's. */
    private var scan = size
    private var floor = 0
    /** Each sample's product with the one a microsecond before. */
    private val pR = FloatArray(CHUNK)
    private val pI = FloatArray(CHUNK)
    /** The last five fifths of a microsecond. */
    private val yR = FloatArray(FIFTHS)
    private val yI = FloatArray(FIFTHS)
    /** The squared symbols and the power of each, the last [WINDOW] microseconds of them, and their sums at five places of the microsecond. */
    private val oldR = FloatArray(FIFTHS * WINDOW)
    private val oldI = FloatArray(FIFTHS * WINDOW)
    private val oldN = FloatArray(FIFTHS * WINDOW)
    private val zR = DoubleArray(FIFTHS)
    private val zI = DoubleArray(FIFTHS)
    private val zN = DoubleArray(FIFTHS)
    private var place = 0
    private var slot = 0
    /** When to look at what stood out (0: nothing did). */
    private var due = 0
    /** The last look that found no frame, in samples since the start. */
    private var missed = Long.MIN_VALUE / 2

    private fun restart(from: Int) {
        scan = from
        place = 0; slot = 0; due = 0
        yR.fill(0f); yI.fill(0f)
        oldR.fill(0f); oldI.fill(0f); oldN.fill(0f)
        zR.fill(0.0); zI.fill(0.0); zN.fill(0.0)
    }

    /** One simple loop, which the compiler turns into vector instructions. */
    private fun products(from: Int, m: Int) {
        val a = xr
        val b = xi
        val p = pR
        val q = pI
        val d = from - n
        for (i in 0 until m) {
            p[i] = a[from + i] * a[d + i] + b[from + i] * b[d + i]
            q[i] = b[from + i] * a[d + i] - a[from + i] * b[d + i]
        }
    }

    /**
     * How clearly the symbols at place [p] share one angle: 1 on average in noise and in any burst, however strong, and as much as there are
     * symbols in a clean preamble.
     */
    private fun clear(p: Int) = (zR[p] * zR[p] + zI[p] * zI[p]) / (zN[p] + 1e-30)

    /** The sums again from what they are made of: after a strong burst, what is left of the rounding would hide the noise. */
    private fun resum() {
        for (p in 0 until FIFTHS) {
            var r = 0.0
            var q = 0.0
            var e = 0.0
            for (k in p until FIFTHS * WINDOW step FIFTHS) { r += oldR[k]; q += oldI[k]; e += oldN[k] }
            zR[p] = r
            zI[p] = q
            zN[p] = e
        }
    }

    /** Goes through the samples; true once a frame is there to be read, false when more samples are needed. */
    private fun find(): Boolean {
        val hop = n / FIFTHS
        while (true) {
            val hops = min((size - AHEAD * n - scan) / hop, CHUNK / hop)
            if (hops <= 0) return false
            products(scan, hops * hop)
            var i = 0
            for (h in 0 until hops) {
                var r = 0f
                var q = 0f
                val stop = i + hop
                while (i < stop) { r += pR[i]; q += pI[i]; i++ }
                scan += hop
                yR[place] = r
                yI[place] = q
                r = yR[0] + yR[1] + yR[2] + yR[3] + yR[4]
                q = yI[0] + yI[1] + yI[2] + yI[3] + yI[4]
                val sr = r * r - q * q
                val si = 2 * r * q
                val sn = sr * sr + si * si
                val p = place
                zR[p] += (sr - oldR[slot]).toDouble()
                zI[p] += (si - oldI[slot]).toDouble()
                zN[p] += (sn - oldN[slot]).toDouble()
                oldR[slot] = sr
                oldI[slot] = si
                oldN[slot] = sn
                if (++place == FIFTHS) place = 0
                if (++slot == FIFTHS * WINDOW) { slot = 0; resum() }
                if (due == 0) { if (clear(p) > TRIGGER) due = scan + SETTLE * n; continue }
                if (scan < due) continue
                due = 0
                var best = 0
                for (k in 1 until FIFTHS) if (clear(k) > clear(best)) best = k
                if (clear(best) < TRIGGER) continue
                val end = scan - SETTLE * n
                if (look(end, atan2(zI[best], zR[best]) / 2)) return true
                // A frame may begin right behind a whim of the noise; what keeps standing out is a signal of another kind.
                restart(if (base + end - missed > WINDOW * n) end else end + SKIP * n)
                missed = base + end
                break
            }
        }
    }

    // ---- The preamble ----
    /** The sums of the preamble's symbols and the sign of each, up to a common one. */
    private val bR = FloatArray(KNOWN)
    private val bI = FloatArray(KNOWN)
    private val signs = FloatArray(KNOWN)
    /** The symbols' products with the one before along the carrier, above zero when the phase stays. */
    private val stay = FloatArray(KNOWN)
    /** Where symbol 0 starts, a symbol's length, and the carrier's turn a sample. */
    private var zero = 0.0
    private var period = 0.0
    private var osc = 0.0

    /** The frame whose preamble stood out at sample [end], its carrier turning by [turn] a microsecond: true once its header is read. */
    private fun look(end: Int, turn: Double): Boolean {
        val first = max(end - BEFORE * n, floor)
        val last = (end - first) / n + AFTER
        if (narrow(first, last * n)) return false
        // The despread symbols stand out at one place of the microsecond.
        var start = first
        var most = 0f
        for (p in first until first + n) {
            var e = 0f
            for (m in 0..last) { despread(p + m * n, m); e += bR[m] * bR[m] + bI[m] * bI[m] }
            if (e > most) { most = e; start = p }
        }
        for (m in 0..last) despread(start + m * n, m)
        // Against the row: the scrambled zeros of a short preamble are the row itself, the ones of a long one its complement.
        val c = cos(turn).toFloat()
        val s = sin(turn).toFloat()
        var all = 0f
        for (m in 0 until last) {
            stay[m] = (bR[m + 1] * bR[m] + bI[m + 1] * bI[m]) * c + (bI[m + 1] * bR[m] - bR[m + 1] * bI[m]) * s
            all += abs(stay[m])
        }
        var row = 0
        most = 0f
        for (k in 0 until ROW) {
            var t = 0f
            for (m in 0 until last) t += stay[m] * ROWS[k + m]
            if (abs(t) > abs(most)) { most = t; row = k }
        }
        if (abs(most) < ROW_LIKE * all) return false
        val long = most < 0
        val one = if (long) -1f else 1f
        // The signs of the symbols, and the first of them that is in the burst.
        signs[0] = 1f
        var from = 0
        var run = 0f
        var low = 0f
        for (m in 0 until last) {
            signs[m + 1] = signs[m] * one * ROWS[row + m]
            run += one * stay[m] * ROWS[row + m] - 0.35f * all / last
            if (run < low) { low = run; from = m + 1 }
        }
        zero = start.toDouble()
        period = n.toDouble()
        tune(carrier(from, last, carrier(from, last, turn, 4), 16) / n)
        shape(from, last)
        // Read on, by what each symbol looks like, up to the delimiter.
        sit(from)
        for (m in from..last) { symbol(); follow(if (signs[m] > 0) 0 else 2) }
        var before = signs[last]
        val reach = if (long) 150 else 90
        for (m in 0 until reach + 16) {
            symbol()
            val sign = if (along >= 0) 1f else -1f
            follow(if (sign > 0) 0 else 2)
            stay[m] = before * along
            before = sign
        }
        // The delimiter's sixteen bits once scrambled, at each place they may start.
        var head = -1
        var delimiter = 0
        most = 0f
        for (e in 0 until reach) {
            val bits = scrambled(if (long) 0xF3A0 else 0x05CF, rowBits(row + last + e, long))
            var t = 0f
            all = 0f
            for (b in 0 until 16) { t += if (bits ushr (15 - b) and 1 == 1) -stay[e + b] else stay[e + b]; all += abs(stay[e + b]) }
            if (t > SFD_LIKE * all && t > most) { most = t; head = last + 1 + e + 16; delimiter = bits }
        }
        if (head < 0) return false
        // All the signs are known now: the carrier and the waveform again, from the whole preamble.
        for (m in last + 1 until head) {
            val turned = if (m < head - 16) ROWS[(row + m - 1) % ROW] * one < 0 else delimiter ushr (head - 1 - m) and 1 == 1
            signs[m] = if (turned) -signs[m - 1] else signs[m - 1]
        }
        sit(from)
        for (m in from until head) { symbol(); bR[m] = sumR; bI[m] = sumI }
        tune(osc + carrier(from, head - 1, carrier(from, head - 1, 0.0, 8), 32) / period)
        shape(from, head - 1)
        val lead = max(from, head - 48)
        sit(lead)
        for (m in lead until head) { symbol(); follow(if (signs[m] > 0) 0 else 2) }
        return header(!long, if (signs[head - 1] > 0) 0 else 2, delimiter and 0x7F, zero + (head - if (long) 144 else 72) * period)
    }

    /**
     * Whether [m] samples from [from] on are a narrow signal (Bluetooth, Zigbee): it looks like itself a microsecond later too, but
     * also a fifth of one later, which a spread one does not.
     */
    private fun narrow(from: Int, m: Int): Boolean {
        val hop = n / FIFTHS
        var r = 0f
        var q = 0f
        var e = 0f
        for (i in from until from + m) {
            r += xr[i] * xr[i - hop] + xi[i] * xi[i - hop]
            q += xi[i] * xr[i - hop] - xr[i] * xi[i - hop]
            e += xr[i] * xr[i] + xi[i] * xi[i]
        }
        return r * r + q * q > 0.25f * e * e
    }

    private fun despread(from: Int, m: Int) {
        var r = 0f
        var q = 0f
        for (j in 0 until n) { r += xr[from + j] * barker[j]; q += xi[from + j] * barker[j] }
        bR[m] = r
        bI[m] = q
    }

    /** The row's seven bits before its [k]th, the last one lowest: what the scrambler holds there. */
    private fun rowBits(k: Int, long: Boolean): Int {
        var v = 0
        for (j in k + ROW - 7 until k + ROW) v = (v shl 1) or (if (ROWS[j % ROW] > 0 == long) 1 else 0)
        return v
    }

    /** The sixteen bits of [word] (the lowest first) behind a scrambler holding [reg], in the order sent, the last one lowest. */
    private fun scrambled(word: Int, reg: Int): Int {
        var v = reg
        for (b in 0 until 16) v = (v shl 1) or ((word ushr b) xor (v ushr 3) xor (v ushr 6) and 1)
        return v and 0xFFFF
    }

    /** The carrier's turn a symbol, near [near], from symbols [from] to [to] and the ones [lag] later, their signs taken off. */
    private fun carrier(from: Int, to: Int, near: Double, lag: Int): Double {
        var r = 0f
        var q = 0f
        for (m in from + lag..to) {
            val k = signs[m] * signs[m - lag]
            r += k * (bR[m] * bR[m - lag] + bI[m] * bI[m - lag])
            q += k * (bI[m] * bR[m - lag] - bR[m] * bI[m - lag])
        }
        if (r == 0f && q == 0f) return near
        val c = cos(near * lag)
        val s = sin(near * lag)
        return near + atan2(q * c - r * s, r * c + q * s) / lag
    }

    /** The carrier turns by [turn] a sample: one crystal makes it and the symbols' clock, both are off by as much. */
    private fun tune(turn: Double) {
        osc = turn
        period = n / (1 + turn * sampleRate / (2 * PI) / 2.437e9)
        for (k in 0..2) { stepR[k] = cos(turn * (n - 1 + k)); stepI[k] = -sin(turn * (n - 1 + k)) }
    }

    // ---- The symbols ----
    /** A symbol as it comes out of the radio, its carrier in it, whose first sample is 0 to 3 quarters of a sample late; a little more on both sides. */
    private val waveR = Array(4) { FloatArray(PRE + n + POST and -2) }
    private val waveI = Array(4) { FloatArray(PRE + n + POST and -2) }
    /** How fast each of them changes, a sample, and what turns a sum over that into samples. */
    private val slopeR = Array(4) { FloatArray(waveR[0].size) }
    private val slopeI = Array(4) { FloatArray(waveR[0].size) }
    private var perSample = 0f
    /** The next symbol's start, where the samples of the one before were taken (-1: none), and the carrier there. */
    private var at = 0.0
    private var placed = -1
    private var late = 0
    private var oscR = 1.0
    private var oscI = 0.0
    private val stepR = DoubleArray(3)
    private val stepI = DoubleArray(3)
    /** The last symbol against the waveform, and the same along the phase expected and across it. */
    private var sumR = 0f
    private var sumI = 0f
    private var along = 0f
    private var across = 0f
    /** The phase expected, from the symbols so far, and what it turns by from one to the next. */
    private var refR = 0f
    private var refI = 0f
    private var drift = 0f

    /** The waveform: the mean of symbols [from] to [to], signs and carrier taken off. */
    private fun shape(from: Int, to: Int) {
        val r = waveR[0]
        val q = waveI[0]
        r.fill(0f)
        q.fill(0f)
        for (m in from..to) {
            val i = (zero + m * period + 0.5).toInt() - PRE
            val k = signs[m] / (to + 1 - from)
            val c = k * cos(osc * (i - zero)).toFloat()
            val s = k * sin(osc * (i - zero)).toFloat()
            for (j in r.indices) { r[j] += xr[i + j] * c + xi[i + j] * s; q[j] += xi[i + j] * c - xr[i + j] * s }
        }
        for (f in 1..3) {
            val c = cos(osc * f / 4).toFloat()
            val s = sin(osc * f / 4).toFloat()
            for (j in r.indices) {
                var a = 0f
                var b = 0f
                for (h in max(0, j - 4)..min(r.size - 1, j + 4)) { val v = BETWEEN[9 * f + h - j + 4]; a += v * r[h]; b += v * q[h] }
                waveR[f][j] = a * c + b * s
                waveI[f][j] = b * c - a * s
            }
        }
        // From a quarter of a sample before to a quarter after; those of the next sample stand in for the fourth quarter.
        var e = 0f
        var d = 0f
        for (f in 0..3) for (j in 1 until r.size - 1) {
            slopeR[f][j] = 2 * (if (f < 3) waveR[f + 1][j] else r[j + 1]) - 2 * (if (f > 0) waveR[f - 1][j] else waveR[3][j - 1])
            slopeI[f][j] = 2 * (if (f < 3) waveI[f + 1][j] else q[j + 1]) - 2 * (if (f > 0) waveI[f - 1][j] else waveI[3][j - 1])
            e += waveR[f][j] * waveR[f][j] + waveI[f][j] * waveI[f][j]
            d += slopeR[f][j] * slopeR[f][j] + slopeI[f][j] * slopeI[f][j]
        }
        perSample = e / (d + 1e-20f)
    }

    /** Symbol [m] is the next one, its phase not known yet. */
    private fun sit(m: Int) {
        at = zero + m * period
        placed = -1
        refR = 0f
        refI = 0f
        drift = 0f
    }

    /** The next symbol through its matched filter. */
    private fun symbol() {
        val quarters = (4 * at + 0.5).toInt()
        val start = (quarters + 3) shr 2
        late = 4 * start - quarters
        val i = start - PRE
        // The carrier goes on by a symbol, give or take a sample: a product in place of a sine and a cosine.
        if (placed < 0) { oscR = 1.0; oscI = 0.0 } else {
            val k = i - placed - n + 1
            val t = oscR * stepR[k] - oscI * stepI[k]
            oscI = oscR * stepI[k] + oscI * stepR[k]
            oscR = t
        }
        placed = i
        at += period
        val a = waveR[late]
        val b = waveI[late]
        // Even and odd samples apart: twice as fast as one sum, each addition of which waits for the one before.
        var r0 = 0f
        var q0 = 0f
        var r1 = 0f
        var q1 = 0f
        var j = 0
        while (j < a.size) {
            val x = xr[i + j]
            val y = xi[i + j]
            r0 += x * a[j] + y * b[j]
            q0 += y * a[j] - x * b[j]
            val u = xr[i + j + 1]
            val v = xi[i + j + 1]
            r1 += u * a[j + 1] + v * b[j + 1]
            q1 += v * a[j + 1] - u * b[j + 1]
            j += 2
        }
        val r = r0 + r1
        val q = q0 + q1
        val c = oscR.toFloat()
        val s = oscI.toFloat()
        sumR = r * c - q * s
        sumI = r * s + q * c
        val h = 1 / (sqrt(refR * refR + refI * refI) + 1e-20f)
        along = (sumR * refR + sumI * refI) * h
        across = (sumI * refR - sumR * refI) * h
    }

    /** The last symbol stood [q] quarters of a turn ahead: the phase expected moves on, and the carrier after it, slowly. */
    private fun follow(q: Int) {
        val r = when (q) { 0 -> sumR; 1 -> sumI; 2 -> -sumR; else -> -sumI }
        val i = when (q) { 0 -> sumI; 1 -> -sumR; 2 -> -sumI; else -> sumR }
        val ahead = when (q) { 0 -> across; 1 -> -along; 2 -> -across; else -> along }
        drift += LOOP * ahead / (abs(along) + abs(across) + 1e-20f)
        val a = KEEP * refR + r
        val b = KEEP * refI + i
        refR = a - b * drift
        refI = b + a * drift
    }

    /** How early the last symbol came, which stood [q] quarters of a turn ahead: the next one's place moves on by a share of it. */
    private fun clock(q: Int) {
        val a = slopeR[late]
        val b = slopeI[late]
        var r = 0f
        var s = 0f
        for (j in a.indices) {
            val x = xr[placed + j]
            val y = xi[placed + j]
            r += x * a[j] + y * b[j]
            s += y * a[j] - x * b[j]
        }
        val c = oscR.toFloat()
        val d = oscI.toFloat()
        val u = r * c - s * d
        val v = r * d + s * c
        // Along the phase expected, against what the symbols of late add up to there.
        val t = when (q) { 0 -> u * refR + v * refI; 1 -> v * refR - u * refI; 2 -> -u * refR - v * refI; else -> u * refI - v * refR }
        at -= (CLOCK * perSample * t / ((1 - KEEP) * (refR * refR + refI * refI) + 1e-20f)).coerceIn(-0.25f, 0.25f)
    }

    // ---- The header and the frame ----
    private var reading = false
    /** Symbols read and to read, in quarters of a turn, how clear each is, and what they add up to. */
    private var count = 0
    private var total = 0
    private val turns = ByteArray(8 * MAX_BYTES)
    private val sure = FloatArray(8 * MAX_BYTES)
    private var clearSum = 0.0
    private var clearSquares = 0.0
    private val bits = ByteArray(8 * MAX_BYTES)
    /** The quarter of the last symbol of the header, and what the descrambler holds there. */
    private var before = 0
    private var state = 0
    private var rate = 1
    private var shortPreamble = false
    private var startUs = 0L

    /** The next symbol into [turns], two bits of it when [two]. */
    private fun decide(two: Boolean) {
        symbol()
        val q = if (!two || abs(along) >= abs(across)) (if (along >= 0) 0 else 2) else if (across >= 0) 1 else 3
        val clear = abs(if (q and 1 == 0) along else across)
        turns[count] = q.toByte()
        sure[count] = clear
        clearSum += clear
        clearSquares += clear * clear
        count++
        if (count and 3 == 0) clock(q)
        follow(q)
    }

    /** The bits of the symbols read, descrambled (x^7 + x^4 + 1, by itself) from [reg] on, into [bits]; what the descrambler holds then. */
    private fun descramble(two: Boolean, first: Int, reg: Int): Int {
        var last = first
        var s = reg
        var o = 0
        for (k in 0 until count) {
            val d = (turns[k] - last) and 3
            last = turns[k].toInt()
            if (two) {
                val b = DIBIT[d] shr 1
                bits[o++] = (b xor (s ushr 3) xor (s ushr 6) and 1).toByte()
                s = (s shl 1) or b
            }
            val b = if (two) DIBIT[d] and 1 else d shr 1
            bits[o++] = (b xor (s ushr 3) xor (s ushr 6) and 1).toByte()
            s = (s shl 1) or b
        }
        return s and 0x7F
    }

    private fun number(from: Int, n: Int): Int { var v = 0; for (i in 0 until n) v = v or (bits[from + i].toInt() shl i); return v }

    /** The PLCP header: 48 bits, at 1 Mbit/s (long preamble) or 2 Mbit/s (short); true when a frame at 1 or 2 Mbit/s follows. */
    private fun header(short: Boolean, last: Int, reg: Int, start: Double): Boolean {
        count = 0
        repeat(if (short) 24 else 48) { decide(short) }
        state = descramble(short, last, reg)
        if (!headerOk()) {
            if (short) return false
            // One of the least clear symbols may be wrong.
            val k = (0 until leastClear(6)).firstOrNull { k ->
                turn(weak[k])
                state = descramble(false, last, reg)
                headerOk().also { ok -> if (!ok) turn(weak[k]) }
            }
            if (k == null) return false
        }
        before = turns[count - 1].toInt()
        val signal = number(0, 8)
        val us = number(16, 16)
        if (signal != 0x0A && signal != 0x14) {
            // No frame is longer than that: a header wrong by chance must not silence the receiver.
            if (us > 8 * MAX_BYTES) return false
            cckFrames++
            after(at + us * period)
            return true
        }
        rate = if (signal == 0x0A) 1 else 2
        if (us * rate < 14 * 8 || us * rate > bits.size || us * rate % 8 != 0) return false
        shortPreamble = short
        startUs = (base + start.toLong()) / n
        total = us
        count = 0
        clearSum = 0.0
        clearSquares = 0.0
        reading = true
        return true
    }

    /** The header's CRC-16 (x^16+x^12+x^5+1, ones at the start, complemented, sent from x^15 down) and a rate there is. */
    private fun headerOk(): Boolean {
        for (i in 0 until 48) head[i] = bits[i].toInt()
        var sent = 0
        for (i in 32 until 48) sent = (sent shl 1) or head[i]
        if (crc(head, 32) != sent) return false
        val signal = number(0, 8)
        return signal == 0x0A || signal == 0x14 || signal == 0x37 || signal == 0x6E
    }
    private val head = IntArray(48)

    /** Reads on; true once the frame is over, false when more samples are needed. */
    private fun read(): Boolean {
        while (count < total) {
            if (at + n + POST + 2 > size) return false
            decide(rate == 2)
        }
        reading = false
        descramble(rate == 2, before, state)
        val mpdu = ByteArray(total * rate / 8) { number(8 * it, 8).toByte() }
        val ok = Wifi80211.fcsOk(mpdu) || rate == 1 && mend(mpdu)
        if (ok) frames++
        val mean = clearSum / total
        val noise = (clearSquares / total - mean * mean).coerceAtLeast(1e-6 * mean * mean)
        var gain = 0f
        for (b in barker) gain += b * b
        onFrame(DsssFrame(mpdu, rate, shortPreamble, ok, (10 * log10((gain * mean).coerceAtLeast(1e-12))).toFloat(),
            (10 * log10(mean * mean / (2 * noise))).toFloat(), startUs))
        after(at)
        return true
    }

    /** Goes on behind the frame that ended at [end]; a product with its last samples would stand out of the noise by itself. */
    private fun after(end: Double) {
        floor = end.toInt() + n
        restart(floor + n)
    }

    // ---- Mending ----
    /** The least clear symbols, the worst first. */
    private val weak = IntArray(WEAK)
    /** What a wrong bit does to the FCS, for each bit, and what a wrong symbol does to it, for the least clear ones. */
    private val wrongBit = IntArray(8 * MAX_BYTES)
    private val wrong = IntArray(WEAK)

    private fun turn(k: Int) { turns[k] = (turns[k].toInt() xor 2).toByte() }

    private fun leastClear(most: Int): Int {
        var k = 0
        for (j in 0 until count) {
            var p = if (k < most) k++ else if (sure[j] < sure[weak[most - 1]]) most - 1 else continue
            while (p > 0 && sure[weak[p - 1]] > sure[j]) { weak[p] = weak[p - 1]; p-- }
            weak[p] = j
        }
        return k
    }

    /**
     * A wrong symbol at 1 Mbit/s turns the same six data bits whatever they are, so that what the FCS misses tells which of the
     * least clear symbols were wrong: one or two among 24, or three among 16. That is 860 guesses against 32 bits, and only behind
     * a header whose CRC-16 passed: a frame too weak to be read comes out wrong once in five million.
     */
    private fun mend(mpdu: ByteArray): Boolean {
        if (!SoftMend.enabled) return false
        val want = Wifi80211.crc32(mpdu, 0, mpdu.size) xor FCS_RIGHT
        var e = POLYNOMIAL
        for (k in total - 1 downTo 0) { wrongBit[k] = e; e = if (e and 1 == 1) (e ushr 1) xor POLYNOMIAL else e ushr 1 }
        val k = leastClear(WEAK)
        for (i in 0 until k) { wrong[i] = 0; for (d in SPREAD) if (weak[i] + d < total) wrong[i] = wrong[i] xor wrongBit[weak[i] + d] }
        for (i in 0 until k) {
            if (wrong[i] == want) { flip(mpdu, i); return true }
            for (j in 0 until i) {
                val two = wrong[i] xor wrong[j]
                if (two == want) { flip(mpdu, i); flip(mpdu, j); return true }
                if (i < WEAK_THREE) for (l in 0 until j) if (two xor wrong[l] == want) { flip(mpdu, i); flip(mpdu, j); flip(mpdu, l); return true }
            }
        }
        return false
    }

    private fun flip(mpdu: ByteArray, i: Int) {
        for (d in SPREAD) { val b = weak[i] + d; if (b < total) mpdu[b shr 3] = (mpdu[b shr 3].toInt() xor (1 shl (b and 7))).toByte() }
    }

    companion object {
        /** +1 −1 +1 +1 −1 +1 +1 +1 −1 −1 −1, the first chip first. */
        val BARKER = intArrayOf(1, -1, 1, 1, -1, 1, 1, 1, -1, -1, -1)
        /** Dibit (d0 d1) for each quadrant 0, π/2, π, 3π/2 (Table 16-4). */
        private val DIBIT = intArrayOf(0b00, 0b01, 0b11, 0b10)

        // In microseconds: samples kept at the start, behind the finder and ahead of it (the preamble and the header).
        private const val HEAD = 64
        private const val BACK = 96
        private const val AHEAD = 210
        /** Samples taken at once, and those kept. */
        private const val CHUNK = 4096
        private const val SIZE = 32_768
        /** The radio's offset is a mean over this many samples (3 ms at 10 MS/s). */
        private const val DC_SAMPLES = 33_000

        /** The finder adds up [WINDOW] symbols, at five places of the microsecond. */
        private const val FIFTHS = 5
        private const val WINDOW = 96
        /** What stands out: noise, 1 on average, gets that clear and stays so 70 times a second. At 9, 30-byte frames would need 0.4 dB more. */
        private const val TRIGGER = 6.0
        /** What stood out must still do so that many symbols later, which most whims of the noise do not. */
        private const val SETTLE = 32
        /** Symbols looked at before the place that stood out and after it; how far to go on when looks in a row find nothing. */
        private const val BEFORE = 60
        private const val AFTER = 20
        private const val SKIP = 48
        /** Most symbols of a preamble under way. */
        private const val KNOWN = BEFORE + AFTER + 1 + 150 + 16

        /** The scrambler's own row (a bit is the one 4 before xor the one 7 before) as ±1, −1 for a one, three times over. */
        private const val ROW = 127
        private val ROWS = FloatArray(3 * ROW) { 1f }.also { r -> r.fill(-1f, 0, 7); for (k in 7 until r.size) r[k] = r[k - 4] * r[k - 7] }
        /** Share of the symbols' size the row, and the delimiter, must explain. */
        private const val ROW_LIKE = 0.55f
        private const val SFD_LIKE = 0.6f

        /** Samples of the waveform before the symbol's start and after its end: what the radio's filter and the echoes spread. */
        private const val PRE = 3
        private const val POST = 6
        /** A value between two samples, 0 to 3 quarters on, from the four before and the four after (a windowed sinc). */
        private val BETWEEN = FloatArray(4 * 9) {
            val t = it % 9 - 4 - (it / 9) / 4.0
            (if (t == 0.0) 1.0 else sin(PI * t) / (PI * t) * (0.5 + 0.5 * cos(PI * t / 5))).toFloat()
        }
        /** What is kept of the phase from one symbol to the next, and how fast the carrier follows it. */
        private const val KEEP = 0.93f
        private const val LOOP = 0.004f
        /** Share of a symbol's lead or lag that moves the next ones, one symbol in four: 100 ppm of clock leave them 0.06 samples behind at 10 MS/s. */
        private const val CLOCK = 0.06f

        private const val MAX_BYTES = 2400
        private const val WEAK = 24
        private const val WEAK_THREE = 16
        /** The data bits a wrong symbol turns, from its own on: it is in two differences, each in three descrambled bits. */
        private val SPREAD = intArrayOf(0, 1, 4, 5, 7, 8)
        /** CRC-32's polynomial, and what it gives over a frame with its right FCS. */
        private const val POLYNOMIAL = 0xEDB88320.toInt()
        private const val FCS_RIGHT = 0x2144DF1C

        /** The header CRC over the first [count] bits in sending order. */
        fun crc(bits: IntArray, count: Int): Int {
            var reg = 0xFFFF
            for (i in 0 until count) {
                val fb = bits[i] xor (reg ushr 15)
                reg = (reg shl 1) and 0xFFFF
                if (fb != 0) reg = reg xor 0x1021
            }
            return reg.inv() and 0xFFFF
        }
    }
}
