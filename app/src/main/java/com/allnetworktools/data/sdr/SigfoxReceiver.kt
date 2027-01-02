package com.allnetworktools.data.sdr

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Sigfox ultra-narrowband uplinks, 100 bit/s D-BPSK anywhere in 192 kHz, complex samples at [fs] in.
 *
 * 1. Carriers: a spectrogram of 100 Hz lines, each over the noise around it, added up over two thirds of a second; a line
 *    that stands out is followed until it stops. One that lasted as long as a frame is read.
 * 2. Its differential bits are kept soft: mixed down, symbol timing and what is left of the carrier from the squared
 *    differential products (squaring loses the bits), a slow drift followed.
 * 3. A frame is read by itself. When that fails it is read together with the one or two before it: the three frames of a
 *    message are not copies but the three outputs (1, 1+D+D², 1+D²) of one convolutional code, so that together they
 *    stand 4 dB more noise than any of them. Where the preamble and the frame type fit best places each frame, a 4-state
 *    Viterbi search finds the likeliest message, and the CRC decides.
 */
class SigfoxReceiver(private val fs: Double, private val onUplink: (Sigfox.Uplink, Double) -> Unit) {
    private val ringN = (4.5 * fs).toInt()
    private val ring = FloatArray(2 * ringN)
    private var total = 0L

    // The spectrogram: lines 80 to 160 Hz apart, each window half over the one before.
    private val nfft: Int = run { var n = 256; while (n < 65536 && fs / (n * 2) >= 80.0) n *= 2; n }
    private val hop = nfft / 2
    private val binHz = fs / nfft
    private val fft = Fft(nfft)
    private val win = FloatArray(nfft) { (0.5 - 0.5 * cos(2 * PI * (it + 0.5) / nfft)).toFloat() }
    private val fr = FloatArray(nfft)
    private val fi = FloatArray(nfft)
    private val half = (98_000.0 / binHz).toInt()
    private val nb = 2 * half + 1

    /** Seconds in a block of [BLOCK] windows. */
    private val blockS = BLOCK * hop / fs
    /** The last [KEEP] blocks' lines over the noise, and the sum of the last [LONG]. */
    private val lines = Array(KEEP) { FloatArray(nb) }
    private val long = FloatArray(nb)
    private val cur = FloatArray(nb)
    private var inCur = 0
    private var blocks = 0L
    private val sections = nb / SECTION
    private val floors = FloatArray(sections)
    private val sorted = FloatArray(SECTION)

    /** A line that stands out, from block [first] on. */
    private class Track(var bin: Int, val first: Long, var peak: Float)
    private val tracks = ArrayList<Track>()

    /** A carrier that lasted as long as a frame, from [t0] to [t1] s, at [hz]: its soft differential bits (positive: no turn). */
    private class Heard(val v: FloatArray, val t0: Double, val t1: Double, val hz: Double, val turn: Double) {
        var used = false
        /** Where each frame type of [Sigfox.types] fits best, once looked for. */
        val fits = arrayOfNulls<List<Fit>>(Sigfox.types.size)
        val length get() = t1 - t0
        /** Its carrier, known from the sign of its bits: taken half a turn a symbol off, every bit comes out reversed. */
        fun carrier(sign: Float) = if (sign > 0) hz else if (turn > 0) hz - 50 else hz + 50
    }
    private val heard = ArrayList<Heard>()

    /** A frame's first bit at [at] in the soft bits, which are read as they are ([sign] 1) or reversed (-1). */
    private class Fit(val at: Int, val sign: Float, val score: Float)

    private class Given(val up: Sigfox.Uplink, val hz: Double, val t0: Double)
    private val given = ArrayList<Given>()

    fun feed(re: FloatArray, im: FloatArray, n: Int) {
        for (i in 0 until n) {
            val k = (total % ringN).toInt()
            ring[2 * k] = re[i]; ring[2 * k + 1] = im[i]
            total++
            if (total % hop == 0L && total >= nfft) window()
        }
    }

    // ---- 1. carriers ------------------------------------------------------------------------------------

    private fun window() {
        var k = ((total - nfft) % ringN).toInt()
        for (i in 0 until nfft) {
            fr[i] = ring[2 * k] * win[i]; fi[i] = ring[2 * k + 1] * win[i]
            if (++k == ringN) k = 0
        }
        fft.forward(fr, fi)
        for (j in 0 until nb) { val b = (j - half + nfft) % nfft; cur[j] += fr[b] * fr[b] + fi[b] * fi[b] }
        if (++inCur < BLOCK) return
        inCur = 0
        flatten()
        val l = lines[(blocks % KEEP).toInt()]
        for (j in 0 until nb) { l[j] = cur[j]; cur[j] = 0f }
        blocks++
        if (blocks < LONG) return
        // Added up afresh: a running sum would keep for ever what the rounding of a loud carrier leaves in it.
        java.util.Arrays.fill(long, 0f)
        for (b in blocks - LONG until blocks) { val x = lines[(b % KEEP).toInt()]; for (j in 0 until nb) long[j] += x[j] }
        look()
    }

    /**
     * Each line of the block over the noise around it: the median of its [SECTION] neighbours, drawn straight from one
     * section to the next. The channel's filter lets 3 to 6 dB less through near the band's edges, and a LoRa
     * transmission lifts the lines it sweeps: one median for the whole band would make the first deaf and the second a
     * crowd of carriers.
     */
    private fun flatten() {
        for (s in 0 until sections) {
            System.arraycopy(cur, s * SECTION, sorted, 0, SECTION)
            java.util.Arrays.sort(sorted)
            floors[s] = maxOf(1e-20f, sorted[SECTION / 2])
        }
        for (j in 0 until nb) {
            val x = ((j + 0.5f) / SECTION - 0.5f).coerceIn(0f, sections - 1f)
            val s = minOf(x.toInt(), sections - 2)
            cur[j] /= floors[s] + (floors[s + 1] - floors[s]) * (x - s)
        }
    }

    private fun look() {
        for (j in 1 until nb - 1) {
            val e = long[j] / LONG
            if (e < OPEN || !top(j)) continue
            val t = tracks.firstOrNull { abs(it.bin - j) <= 3 }
            if (t == null) tracks += Track(j, blocks - LONG, e)
            else if (e > t.peak) { t.peak = e; t.bin = j }
        }
        val it = tracks.iterator()
        while (it.hasNext()) {
            val t = it.next()
            if (on(t) && blocks - t.first < KEEP - 2) continue
            it.remove()
            ended(t)
        }
    }

    /**
     * Whether the carrier of [t] is still there. A clear one is seen to stop in its last blocks; a faint one only in the
     * sum. (A very strong one lifts the noise around it with each turn of its phase: how far it stands out of it says
     * nothing beyond "clear".)
     */
    private fun on(t: Track): Boolean {
        if (t.peak < CLEAR) return long[t.bin] / LONG > 1 + (t.peak - 1) / 2
        var s = 0f
        for (b in blocks - 3 until blocks) for (j in t.bin - 1..t.bin + 1) s += lines[(b % KEEP).toInt()][j]
        return s / 9 > 1 + minOf(t.peak, LOUD) / 10
    }

    /** Whether line [j] is the highest around, and not a strong burst's side lobe: 10 dB or more under it a few kHz away. */
    private fun top(j: Int): Boolean {
        for (k in maxOf(0, j - 4)..minOf(nb - 1, j + 4)) if (long[k] > long[j]) return false
        val near = (8_000 / binHz).toInt()
        val lobe = LONG + 10 * (long[j] - LONG)
        for (k in maxOf(0, j - near)..minOf(nb - 1, j + near)) if (long[k] > lobe) return false
        return true
    }

    private fun ended(t: Track) {
        val from = maxOf(0L, blocks - KEEP, t.first - 2)
        val n = (blocks - from).toInt()
        fun line(b: Int, j: Int) = lines[((from + b) % KEEP).toInt()][j]
        // When it was there: the stretch of blocks whose energy over half the excess adds up to the most.
        val e = FloatArray(n) { minOf(LOUD, (line(it, t.bin - 1) + line(it, t.bin) + line(it, t.bin + 1)) / 3) }
        val cut = 1 + (e.sortedArray()[(n * 0.8).toInt()] - 1) / 2
        var best = 0f; var first = 0; var end = 0
        var run = 0f; var since = 0
        for (b in 0 until n) {
            if (run <= 0) { run = 0f; since = b }
            run += e[b] - cut
            if (run > best) { best = run; first = since; end = b + 1 }
        }
        val t0 = (from + first) * blockS
        val t1 = (from + end) * blockS + (nfft - hop) / fs
        // Frames last 1.1 to 2.1 s, and the ends are known to a few tenths.
        if (t1 - t0 !in 0.9..2.5) return
        // Its frequency between the lines.
        fun mean(j: Int): Float { var s = 0f; for (b in first until end) s += line(b, j); return s }
        val a = mean(t.bin - 1); val b = mean(t.bin); val c = mean(t.bin + 1)
        val den = a - 2 * b + c
        val f = (t.bin - half + if (den < 0) (0.5f * (a - c) / den).coerceIn(-0.5f, 0.5f) else 0f) * binHz
        val h = demod(t0, t1, f) ?: return
        heard.removeAll { h.t0 - it.t1 > 8 }
        heard += h
        if (heard.size > MOST_HEARD) heard.removeAt(0)
        decode(h)
    }

    // ---- 2. soft bits -----------------------------------------------------------------------------------

    /** The soft differential bits of the carrier at [f] Hz heard from [t0] to [t1] s, over their own spread. */
    private fun demod(t0: Double, t1: Double, f: Double): Heard? {
        // Read a little beyond both ends, known to a few tenths of a second only.
        val s0 = maxOf(0L, total - ringN, ((t0 - 0.35) * fs).toLong())
        val s1 = minOf(total, ((t1 + 0.35) * fs).toLong())
        val d = (fs / (100 * SPS)).roundToInt()
        val m = ((s1 - s0) / d).toInt()
        val ns = m / SPS - 1
        val in0 = ((t0 * fs - s0) / (d * SPS)).toInt().coerceIn(0, maxOf(0, ns))
        val in1 = ((t1 * fs - s0) / (d * SPS)).toInt().coerceIn(in0, maxOf(in0, ns))
        if (in1 - in0 < 40) return null
        // Mixed down and added up as it goes: any symbol is the difference of two sums.
        val yr = DoubleArray(m + 1); val yi = DoubleArray(m + 1)
        val wr = cos(-2 * PI * f / fs); val wi = sin(-2 * PI * f / fs)
        var or = 1.0; var oi = 0.0
        var sr = 0.0; var si = 0.0
        var k = (s0 % ringN).toInt()
        for (i in 0 until m) {
            for (q in 0 until d) {
                val x = ring[2 * k]; val y = ring[2 * k + 1]
                if (++k == ringN) k = 0
                sr += x * or - y * oi; si += x * oi + y * or
                val nr = or * wr - oi * wi; oi = or * wi + oi * wr; or = nr
            }
            val g = 1 / hypot(or, oi); or *= g; oi *= g
            yr[i + 1] = sr; yi[i + 1] = si
        }
        // Each symbol against the one before, at sample phase [p].
        val dr = DoubleArray(ns); val di = DoubleArray(ns)
        fun products(p: Int, from: Int, to: Int) {
            for (i in maxOf(1, from) until to) {
                val b = p + i * SPS; val a = b - SPS; val c = b + SPS
                val pr = yr[b] - yr[a]; val pi = yi[b] - yi[a]
                val r = yr[c] - yr[b]; val j = yi[c] - yi[b]
                dr[i] = r * pr + j * pi; di[i] = j * pr - r * pi
            }
        }
        // Symbol timing: the phase whose squared products add up to the most. Half their angle is what is left of the carrier.
        var phase = 0; var most = -1.0; var turn = 0.0
        for (p in 0 until SPS) {
            products(p, in0, in1)
            var ar = 0.0; var ai = 0.0
            for (i in maxOf(1, in0) until in1) { ar += dr[i] * dr[i] - di[i] * di[i]; ai += 2 * dr[i] * di[i] }
            val v = hypot(ar, ai)
            if (v > most) { most = v; phase = p; turn = 0.5 * atan2(ai, ar) }
        }
        products(phase, 0, ns)
        val c = cos(turn); val s = sin(turn)
        // Turned back by it, then by the slow drift seen in the same squares over 61 symbols.
        val cr = DoubleArray(ns + 1); val ci = DoubleArray(ns + 1)
        for (i in 0 until ns) {
            val x = dr[i] * c + di[i] * s
            di[i] = di[i] * c - dr[i] * s; dr[i] = x
            cr[i + 1] = cr[i] + dr[i] * dr[i] - di[i] * di[i]
            ci[i + 1] = ci[i] + 2 * dr[i] * di[i]
        }
        var power = 0.0
        val v = FloatArray(ns) { i ->
            val lo = maxOf(0, i - 30); val hi = minOf(ns, i + 31)
            val drift = 0.5 * atan2(ci[hi] - ci[lo], cr[hi] - cr[lo])
            val x = dr[i] * cos(drift) + di[i] * sin(drift)
            if (i in in0 until in1) power += x * x
            x.toFloat()
        }
        val g = (1 / sqrt(maxOf(1e-30, power / (in1 - in0)))).toFloat()
        for (i in v.indices) v[i] *= g
        return Heard(v, t0, t1, f + turn / (2 * PI) * 100, turn)
    }

    // ---- 3. messages ------------------------------------------------------------------------------------

    /** The frame just heard, by itself or else with up to two unread ones before it, in every way they may belong together. */
    private fun decode(f: Heard) {
        if (together(listOf(f))) return
        // A device hops over the whole band between its frames: any carrier will do, of the same length and in turn.
        val before = heard.filter { it !== f && !it.used && it.t1 < f.t0 + 0.25 && f.t0 - it.t1 < 5.5 && abs(it.length - f.length) < 0.6 }
        for (b in before) for (a in before) if (a.t1 < b.t0 + 0.25 && together(listOf(a, b, f))) return
        for (b in before) if (together(listOf(b, f))) return
    }

    /** One way a set of frames may make a message: the [types] they are, where they begin, how well the whole fits. */
    private class Way(val types: List<Sigfox.FrameType>, val fits: List<Fit>, val score: Float)

    /** The message that the frames of [set] make together; false when none passes the CRC. */
    private fun together(set: List<Heard>): Boolean {
        val ways = ArrayList<Way>()
        for (kind in Sigfox.types) if (kind.rank == 1) for (ranks in RANKS[set.size - 1]) {
            val types = ranks.map { r -> Sigfox.types.first { it.container == kind.container && it.control == kind.control && it.rank == r } }
            val places = set.indices.map { fits(set[it], types[it]) }
            // The best place or the second of each frame.
            for (c in 0 until (1 shl set.size)) {
                val fits = set.indices.mapNotNull { places[it].getOrNull((c shr it) and 1) }
                if (fits.size < set.size) continue
                val known = fits.sumOf { it.score.toDouble() }.toFloat() / set.size
                if (known < KNOWN[set.size - 1]) continue
                val path = viterbi(set, types, fits)
                if (path >= PATH[set.size - 1]) ways += Way(types, fits, if (set.size > 1) path else known)
            }
        }
        ways.sortByDescending { it.score }
        // A frame alone has nothing but its CRC-16 for proof: few tries.
        for (w in ways.take(if (set.size > 1) 3 else 1)) {
            viterbi(set, w.types, w.fits)
            val up = read(w.types, MEND[set.size - 1]) ?: continue
            set.forEach { it.used = true }
            give(up, set.last().carrier(w.fits.last().sign), set.last().t0)
            return true
        }
        return false
    }

    /** The two places where the preamble and the frame type of [type] fit best in [h]; none when it lasted another time. */
    private fun fits(h: Heard, type: Sigfox.FrameType): List<Fit> {
        val index = Sigfox.types.indexOf(type)
        h.fits[index]?.let { return it }
        val bits = HEAD + 8 * type.container + 16
        var best: Fit? = null
        var next: Fit? = null
        if (h.length - bits / 100.0 in -0.30..0.45) for (at in 1..minOf(h.v.size - bits, 90)) {
            var s = 0f
            for (i in 0 until HEAD) s += if (headBit(type, i)) h.v[at + i] else -h.v[at + i]
            s /= HEAD
            if (next != null && abs(s) <= next.score) continue
            val f = Fit(at, if (s > 0) 1f else -1f, abs(s))
            if (best == null || f.score > best.score) { next = best; best = f } else next = f
        }
        return listOfNotNull(best, next).also { h.fits[index] = it }
    }

    private fun headBit(type: Sigfox.FrameType, i: Int) =
        if (i < Sigfox.PREAMBLE) i % 2 == 0 else (type.ft shr (HEAD - 1 - i)) and 1 == 1

    // The search: for each bit and state (the last two bits), the best sum, the state before it, the sum of the way not taken.
    private val sums = FloatArray(4 * (MAX_BITS + 1))
    private val lost = FloatArray(4 * (MAX_BITS + 1))
    private val back = ByteArray(4 * (MAX_BITS + 1))

    /** Searches the likeliest message given the frames of [set]; its mean fit per coded bit (noise-free: about 1). */
    private fun viterbi(set: List<Heard>, types: List<Sigfox.FrameType>, fits: List<Fit>): Float {
        val n = 8 * types[0].container + 16
        java.util.Arrays.fill(sums, NEVER); java.util.Arrays.fill(lost, NEVER)
        sums[0] = 0f
        for (i in 0 until n) {
            // What each set of outputs is worth, by the three ranks: the same rank never comes twice in a message.
            var v1 = 0f; var v2 = 0f; var v3 = 0f
            for (k in set.indices) {
                val x = set[k].v[fits[k].at + HEAD + i] * fits[k].sign
                when (types[k].rank) { 1 -> v1 = x; 2 -> v2 = x; else -> v3 = x }
            }
            for (s in 0 until 4) {
                val m = sums[4 * i + s]
                if (m == NEVER) continue
                val b1 = s and 1; val b2 = s shr 1
                for (b in 0..1) {
                    val x = m + (if (b == 1) v1 else -v1) + (if (b xor b1 xor b2 == 1) v2 else -v2) + (if (b xor b2 == 1) v3 else -v3)
                    val t = 4 * (i + 1) + ((b1 shl 1) or b)
                    if (x > sums[t]) { lost[t] = sums[t]; sums[t] = x; back[t] = s.toByte() } else lost[t] = x
                }
            }
        }
        return sums[4 * n + end(n)] / (n * set.size)
    }

    private fun end(n: Int) = (0 until 4).maxBy { sums[4 * n + it] }

    /** The message just searched: the likeliest, then the [mend] ways that leave it where it came closest to losing. */
    private fun read(types: List<Sigfox.FrameType>, mend: Int): Sigfox.Uplink? {
        val n = 8 * types[0].container + 16
        // Read as a first frame, whose coded bits are the message's, unless it came alone as another.
        val as1 = Sigfox.types.first { it.container == types[0].container && it.control == types[0].control && it.rank == 1 }
        val bits = IntArray(HEAD + n) { if (it < HEAD && headBit(as1, it)) 1 else 0 }
        fun trace(from: Int, state: Int) {
            var s = state
            for (i in from downTo 1) { bits[HEAD + i - 1] = s and 1; s = back[4 * i + s].toInt() }
        }
        fun parse() = Sigfox.parse(bits, Sigfox.PREAMBLE)?.let { if (types.size == 1) it.copy(rank = types[0].rank) else it }
        trace(n, end(n))
        parse()?.let { return it }
        val best = bits.copyOf()
        val road = IntArray(n + 1)
        road[n] = end(n)
        for (i in n downTo 1) road[i - 1] = back[4 * i + road[i]].toInt()
        val close = (1..n).filter { lost[4 * it + road[it]] != NEVER }.sortedBy { sums[4 * it + road[it]] - lost[4 * it + road[it]] }.take(mend)
        for (i in close) {
            best.copyInto(bits)
            // The other state that leads to this one differs by its older bit only.
            trace(i - 1, road[i - 1] xor 2)
            parse()?.let { return it }
        }
        return null
    }

    /** A strong burst's side lobes may stand out as carriers of their own: one transmission is reported once. */
    private fun give(up: Sigfox.Uplink, hz: Double, t0: Double) {
        given.removeAll { t0 - it.t0 > 5 }
        if (given.any { it.up.id == up.id && it.up.counter == up.counter && it.up.payload.contentEquals(up.payload) && abs(it.hz - hz) < 8_000 && abs(t0 - it.t0) < 1 }) return
        given += Given(up, hz, t0)
        onUplink(up, hz)
    }

    private companion object {
        /** Windows a block (41 ms at 200 kS/s), blocks added up to find a carrier (0.66 s), blocks kept (3.3 s). */
        const val BLOCK = 8
        const val LONG = 16
        const val KEEP = 80
        /** Lines over which the noise is taken as level (6 kHz). */
        const val SECTION = 64
        /** A line's mean over the noise that opens a track: on noise alone some two a second, nearly all dropped for their length. */
        const val OPEN = 1.44f
        /** A carrier whose three blocks are never lost in the noise, and the level over which louder means nothing. */
        const val CLEAR = 5f
        const val LOUD = 30f
        const val SPS = 20
        const val HEAD = Sigfox.PREAMBLE + Sigfox.FT_BITS
        const val MAX_BITS = 8 * 20 + 16
        const val MOST_HEARD = 12
        const val NEVER = -1e9f
        /** The ranks that one, two or three frames of a message may have. */
        val RANKS = listOf(
            listOf(intArrayOf(1), intArrayOf(2), intArrayOf(3)),
            listOf(intArrayOf(1, 2), intArrayOf(2, 3), intArrayOf(1, 3)),
            listOf(intArrayOf(1, 2, 3)),
        )
        /** Mean fit of the 32 known bits of each frame, for one, two and three frames. */
        val KNOWN = floatArrayOf(0.60f, 0.42f, 0.35f)
        /**
         * Mean fit of the whole message: noise reaches 0.65 with two frames and 0.55 with three. Two faint frames of two
         * messages reach 0.70, and a crowded band has many such pairs for the CRC-16 to refuse.
         */
        val PATH = floatArrayOf(0f, 0.73f, 0.62f)
        /** Ways mended, for one, two and three frames. */
        val MEND = intArrayOf(4, 8, 16)
    }
}
