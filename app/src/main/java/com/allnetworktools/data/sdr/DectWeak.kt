package com.allnetworktools.data.sdr

import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.log10
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/** About a second of one carrier, as the radio's bytes. */
internal class DectSecond {
    val iq = ByteArray(2 * LONGEST)
    /** Samples in [iq], and the receiver's count of them at the first. */
    var size = 0
    var start = 0L
    var carrier = 0
    /** The first one on its carrier. */
    var first = true
    /** The power of each [CELL] samples. */
    val power = FloatArray(LONGEST / CELL)
    var cells = 0
    private var sumRe = 0L; private var sumIm = 0L
    /** The radio's own offset. */
    val offsetRe get() = sumRe.toFloat() / maxOf(1, cells * CELL)
    val offsetIm get() = sumIm.toFloat() / maxOf(1, cells * CELL)
    /** The bursts that were read without [DectWeak]. */
    var heard: List<DectBurst> = emptyList()
    /** Cells of the 10 ms frame where a burst comes back from frame to frame, [slots] of them. */
    val slot = IntArray(Dect.SLOTS)
    /** How much power it brings, per sample, after the 3-sample box. */
    val height = FloatArray(Dect.SLOTS)
    var slots = 0
    /** Whole frames, wherever in them a slot starts: what follows the last one is longer than a burst with the clock's error. */
    val frames get() = (cells - FRAME_CELLS / 12) / FRAME_CELLS

    fun clear(at: Long) { size = 0; cells = 0; sumRe = 0; sumIm = 0; start = at; slots = 0 }

    /** The power of the whole cells there are, through the 3-sample box of [DectReceiver], in integers. */
    fun measure() {
        val b = iq
        while ((cells + 1) * CELL + 2 <= size) {
            var j = 2 * cells * CELL
            var a2 = b[j].toInt(); var b2 = b[j + 1].toInt(); var a1 = b[j + 2].toInt(); var b1 = b[j + 3].toInt()
            j += 4
            var sum = 0; var sa = 0; var sb = 0
            for (i in 0 until CELL) {
                val a0 = b[j].toInt(); val b0 = b[j + 1].toInt()
                j += 2
                val x = a0 - b1 - a2; val y = b0 + a1 - b2
                sum += x * x + y * y; sa += a0; sb += b0
                a2 = a1; b2 = b1; a1 = a0; b1 = b0
            }
            power[cells++] = sum.toFloat()
            sumRe += sa; sumIm += sb
        }
    }

    companion object {
        /** Samples the power is measured over: 16 bits. */
        const val CELL = 64
        /** A frame of 10 ms, in samples and in cells. */
        const val FRAME = DectReceiver.SAMPLE_RATE / 100
        const val FRAME_CELLS = FRAME / CELL
        /** A little more than the second between two visits of the tool. */
        const val LONGEST = 104 * FRAME
    }
}

/**
 * DECT bursts too weak for [DectDemodulator], a second of samples at a time on a thread of its own. A base says who it is in
 * most of its frames, 10 ms apart and always in the same slot: the frames are added up, which names it some 16 dB weaker than
 * when one of them had to be read. Bursts are also read one by one with their phase followed, 4 to 5 dB weaker than through the discriminator.
 * What is found comes out of [collect], on the caller's thread.
 */
internal class DectWeak(private val background: Boolean = true) {
    private var now = DectSecond()
    private var other: DectSecond? = null
    private val busy = AtomicBoolean(false)
    private var heard = ArrayList<DectBurst>()
    private val found = ConcurrentLinkedQueue<DectBurst>()
    private val reader by lazy(LazyThreadSafetyMode.NONE) { DectWeakReader() }
    private var slotsSeen = false
    /** The carrier whose last second had slots in use but no base's sync in them: a strong neighbour's bursts, no DECT, or chance. */
    @Volatile private var vain = -1
    private val fold = FloatArray(FRAME_CELLS); private val rise = FloatArray(FRAME_CELLS); private val order = FloatArray(FRAME_CELLS)

    /** A burst the demodulator read from the samples that [feed] is about to get. */
    fun heard(b: DectBurst) { heard += b }

    /** The bytes of [buf] from [from] to [len], tuned a quarter of the rate below the carrier; the first is the receiver's sample [at]. */
    fun feed(buf: ByteArray, from: Int, len: Int, at: Long) {
        if (now.size == 0) now.clear(at)
        var o = from
        while (o + 1 < len) {
            val k = minOf((len - o) / 2, LONGEST - now.size)
            System.arraycopy(buf, o, now.iq, 2 * now.size, 2 * k)
            now.size += k; o += 2 * k
            now.measure()
            if (now.size == LONGEST) { close(); now.clear(at + (o - from) / 2) }
        }
    }

    /** Ends the second: whether bursts showed in it, read or not, and the second before did not tell that they are no DECT of this carrier. */
    fun end(): Boolean {
        close()
        now.clear(0)
        return (slotsSeen && vain != now.carrier).also { slotsSeen = false }
    }

    fun goTo(carrier: Int) { now.carrier = carrier; now.first = true; vain = -1 }

    fun collect(onBurst: (DectBurst) -> Unit) { while (true) onBurst(found.poll() ?: return) }

    private fun close() {
        val s = now
        val last = s.start + s.size
        // What the demodulator read beyond this second belongs to the next.
        s.heard = heard.filter { it.at < last }
        heard = heard.filterTo(ArrayList()) { it.at >= last }
        seekSlots(s)
        if (s.slots > 0) slotsSeen = true
        // A phone that is late with the last second lets this one go.
        if (s.size < 1000 || busy.get()) return
        now = (other ?: DectSecond()).also { it.carrier = s.carrier; it.first = false }
        other = s
        busy.set(true)
        fun work() = try { vain = if (reader.read(s) { found.add(it) }) -1 else s.carrier } finally { busy.set(false) }
        if (!background) return work()
        try {
            Thread({ try { work() } catch (e: Exception) { DebugLogSafe.e("SDR", "dect: $e") } catch (e: OutOfMemoryError) { DebugLogSafe.e("SDR", "dect: $e") } }, "dect-weak").start()
        } catch (e: OutOfMemoryError) { busy.set(false); throw e }
    }

    /** The power folded over the 10 ms frame, for a few errors of the clock: the places where it rises are the slots in use. */
    private fun seekSlots(s: DectSecond) {
        val frames = s.frames
        if (frames < LEAST_FRAMES) return
        rise.fill(0f)
        var noise = 0f
        // The radio's own offset is no noise.
        val own = frames * CELL * (s.offsetRe * s.offsetRe + s.offsetIm * s.offsetIm)
        for (h in -2..2) {
            fold.fill(0f)
            for (f in 0 until frames) { val o = f * FRAME_CELLS + FIRST + (h * f.toFloat() / frames).roundToInt(); for (c in 0 until FRAME_CELLS) fold[c] += s.power[o + c] }
            fold.copyInto(order); order.sort()
            val floor = order[FRAME_CELLS / 4] - own
            if (floor <= 0) continue
            noise = floor
            for (c in 0 until FRAME_CELLS) {
                var up = 0f; var before = 0f
                for (i in 0 until 6) up += fold[(c + i) % FRAME_CELLS]
                for (i in 1..3) before += fold[(c - i + FRAME_CELLS) % FRAME_CELLS]
                rise[c] = maxOf(rise[c], (up / 6 - before / 3) / floor)
            }
        }
        val least = maxOf(0.05f, 0.54f / sqrt(frames.toFloat()))
        while (s.slots < s.slot.size) {
            var top = 0
            for (c in 1 until FRAME_CELLS) if (rise[c] > rise[top]) top = c
            if (rise[top] < least) break
            s.height[s.slots] = rise[top] * noise / (frames * CELL)
            s.slot[s.slots++] = top + FIRST
            for (i in -7..7) rise[(top + i + FRAME_CELLS) % FRAME_CELLS] = 0f
        }
    }

    companion object {
        /** Frames worth adding up. */
        const val LEAST_FRAMES = 20
        /** The cell the folding starts from: some are left before it for the errors of the clock. */
        private const val FIRST = 8
        private const val CELL = DectSecond.CELL
        private const val FRAME_CELLS = DectSecond.FRAME_CELLS
        private const val LONGEST = DectSecond.LONGEST
    }
}

/**
 * What [DectWeak] does with a second of samples. First the slots that no identity was read from: in each, the sync is looked for in every frame
 * and added up along the straight lines a crystal's error draws, then the bursts themselves are added up in phase and read as one. Then the
 * bursts that the demodulator could not read, one at a time.
 */
internal class DectWeakReader {
    private var iq = ByteArray(0)
    private var size = 0
    private var dcRe = 0f; private var dcIm = 0f
    private val re = FloatArray(1024); private val im = FloatArray(1024)

    private val shape = CpmShape.gaussian(0.5, 0.5)
    private val row = ByteArray(SYNC) { ((Dect.SYNC_RFP shr (SYNC - 1 - it)) and 1L).toByte() }
    private val known = ByteArray(BITS)
    private val soft = FloatArray(BITS)
    /** Senders are loose about their deviation: what the exact reader fails on, the second one reads with the deviation followed. */
    private val exact = CpmReader(shape, clock = 0.01f)
    private val lenient = CpmReader(shape, clock = 0.01f, stretch = 0.01f)

    /** Where in the frame an identity is known already, on this carrier, in samples. */
    private val named = ArrayList<Int>()

    /** Whether a base was there: a burst was read, or its sync showed in a slot. */
    fun read(s: DectSecond, out: (DectBurst) -> Unit): Boolean {
        iq = s.iq; size = s.size; dcRe = s.offsetRe; dcIm = s.offsetIm
        if (s.first) named.clear()
        for (b in s.heard) if (!(b.fromBase && (b.unsure || !b.a.isIdentity)) && !isNamed(b.at)) named += place(b.at)
        val read = ArrayList(s.heard)
        synced = false
        for (k in 0 until s.slots) {
            val s0 = s.slot[k] * CELL
            if (isNamed(s.start + s0)) { synced = true; continue }
            val a = identity(s0, s.frames, s.height[k]) ?: continue
            named += place(s.start + foundAt)
            var p = 0f
            for (f in 0 until s.frames) for (c in 0 until 6) p += s.power[minOf(s.cells - 1, s.slot[k] + f * FRAME_CELLS + c)]
            val b = DectBurst(true, a, level(p / (6 * s.frames)), (s.start + foundAt) / DectDemodulator.RATE)
            b.carrier = s.carrier
            read += b
            SdrHealth.good()
            out(b)
        }
        var any = synced || read.isNotEmpty()
        singles(s, read) { it.carrier = s.carrier; any = true; out(it) }
        return any
    }

    private fun place(at: Long) = (at % FRAME).toInt()
    private fun isNamed(at: Long): Boolean { val p = place(at); return named.any { val d = abs(it - p); minOf(d, FRAME - d) < BESIDE } }
    /** As [DectDemodulator] gives it, from the mean power of a cell. */
    private fun level(p: Float) = 10 * log10(p / CELL / (384.0 * 384.0) + 1e-20)

    /**
     * [count] samples of the carrier through the filter [h], [step] apart, the first one's tap at sample [from]. The quarter turns that bring the
     * carrier to 0 Hz are made within the filter; the radio's own offset is taken off.
     */
    private fun filter(h: FloatArray, from: Int, count: Int, step: Int, outRe: FloatArray, outIm: FloatArray) {
        val b = iq
        val last = h.size - 1
        var even = 0f; var odd = 0f
        for (t in h.indices) when (t and 3) { 0 -> even += h[t]; 1 -> odd += h[t]; 2 -> even -= h[t]; else -> odd -= h[t] }
        val ownRe = dcRe * even + dcIm * odd; val ownIm = dcIm * even - dcRe * odd
        var i = from
        for (k in 0 until count) {
            var j = 2 * i
            var r = -ownRe; var q = -ownIm
            var t = 0
            while (t < last) {
                r += h[t] * b[j] + h[t + 1] * b[j + 3] - h[t + 2] * b[j + 4] - h[t + 3] * b[j + 7]
                q += h[t] * b[j + 1] - h[t + 1] * b[j + 2] - h[t + 2] * b[j + 5] + h[t + 3] * b[j + 6]
                t += 4; j += 8
            }
            r += h[t] * b[j]; q += h[t] * b[j + 1]
            when (i and 3) {
                0 -> { outRe[k] = r; outIm[k] = q }
                1 -> { outRe[k] = q; outIm[k] = -r }
                2 -> { outRe[k] = -r; outIm[k] = -q }
                else -> { outRe[k] = -q; outIm[k] = r }
            }
            i += step
        }
    }

    // ---- the sync, seen through the matched filter in a few carrier bins

    private val partRe = FloatArray(PARTS); private val partIm = FloatArray(PARTS)

    /** The sync's samples from [q] on, [step] apart, added up four by four with its own turns taken off. */
    private fun parts(r: FloatArray, m: FloatArray, q: Int, step: Int) {
        var i = q; var k = 0
        for (g in 0 until PARTS) {
            var x = 0f; var y = 0f
            for (t in 0 until PART) {
                when (TURNS[k]) { 0 -> { x += r[i]; y += m[i] }; 1 -> { x += m[i]; y -= r[i] }; 2 -> { x -= r[i]; y -= m[i] }; else -> { x -= m[i]; y += r[i] } }
                i += step; k++
            }
            partRe[g] = x; partIm[g] = y
        }
    }

    /** What [parts] holds with the carrier in bin [w]. */
    private fun bin(w: Int): Float {
        var x = 0f; var y = 0f
        for (g in 0 until PARTS) { val c = BIN_COS[w * PARTS + g]; val s = BIN_SIN[w * PARTS + g]; x += partRe[g] * c + partIm[g] * s; y += partIm[g] * c - partRe[g] * s }
        return x * x + y * y
    }

    // ---- the identity, added up

    private val map by lazy(LazyThreadSafetyMode.NONE) { FloatArray(BINS * MOST * PLACES) }
    private val shift = IntArray(MOST)
    /** Each frame's sync and A-field, a sample a bit, and the same of all of them together. */
    private val burstRe = Array(MOST) { FloatArray(BITS) }; private val burstIm = Array(MOST) { FloatArray(BITS) }
    private val allRe = FloatArray(BITS); private val allIm = FloatArray(BITS)
    /** The turn that brings each frame to the phase of the others, and how much it says the same. */
    private val turnRe = FloatArray(MOST); private val turnIm = FloatArray(MOST)
    private val weight = FloatArray(MOST); private val alike = FloatArray(MOST)
    private val carCos = FloatArray(BITS); private val carSin = FloatArray(BITS)
    private val waveRe = FloatArray(WAVE); private val waveIm = FloatArray(WAVE)
    private val sumSync = CpmSync(shape, row, SPS.toDouble(), offTune = 0.008, loose = 0.1)
    /** Where the burst added up last starts, in the middle one of the frames. */
    private var foundAt = 0L
    /** A base's sync came back from frame to frame in one of the slots. */
    private var synced = false

    /** The A-field that the burst near sample [s0] repeats in most of the [frames] frames, when it is an identity. */
    private fun identity(s0: Int, frames: Int, height: Float): Dect.AField? {
        val n = minOf(MOST, frames)
        if (n < DectWeak.LEAST_FRAMES) return null
        val origin = s0 - LEAD
        val mid = n / 2
        // Each frame's sync at every half bit, in each carrier bin.
        var total = 0.0
        for (i in 0 until n) {
            filter(MATCHED, origin + i * FRAME, PLACES + 2 * SYNC, 2, re, im)
            for (q in 0 until PLACES) { parts(re, im, q, 2); for (w in 0 until BINS) { val v = bin(w); map[(w * MOST + i) * PLACES + q] = v; total += v } }
        }
        // Its place in the middle frame and how far it moves from one to the next: the same crystal moves the clock and the carrier.
        var best = 0f; var bin = 0; var at = 0; var drift = 0.0
        for (w in 0 until BINS) {
            val tied = -binHz(w) / CARRIER * FRAME / 2
            for (h in -FREE..FREE) {
                val d = tied + h * 0.02
                if (abs(d) * (mid + 1) > DRIFT / 2 - 1) continue
                for (i in 0 until n) shift[i] = ((i - mid) * d).roundToInt()
                for (q in DRIFT / 2 until PLACES - DRIFT / 2) {
                    var v = 0f
                    for (i in 0 until n) v += map[(w * MOST + i) * PLACES + q + shift[i]]
                    if (v > best) { best = v; bin = w; at = q; drift = d }
                }
            }
        }
        if (best <= 0 || best / n < total / (BINS * PLACES * n.toDouble()) * (1 + 6 / sqrt(n.toDouble()))) return null
        if (best / n - total / (BINS * PLACES * n.toDouble()) > SYNCED * height) synced = true

        // The carrier to an eighth of a bin, the place to a sample, the drift.
        var q = 2 * at; var d = 2 * drift
        fun from(i: Int) = origin + i * FRAME + q + ((i - mid) * d).roundToInt()
        fun take() { for (i in 0 until n) { filter(MATCHED, from(i), BITS, SPS, burstRe[i], burstIm[i]); straighten(burstRe[i], burstIm[i]) } }
        take()
        val centre = (bin - BINS / 2) * BIN
        var turn = centre
        var top = 0.0
        for (h in -6..6) { val v = syncs(n, centre + h * BIN / 8); if (v > top) { top = v; turn = centre + h * BIN / 8 } }
        for (e in -1..1 step 2) { q += e; take(); val v = syncs(n, turn); if (v > top) { top = v; break }; q -= e }
        for (e in DRIFTS) { d += e; take(); val v = syncs(n, turn); if (v > top) { top = v; break }; d -= e }
        take()
        align(n, turn)
        add(n, turn, ::from)

        val a = sum() ?: return null
        foundAt = (from(mid) + MATCHED.size / 2 - SPS).toLong()
        return a
    }

    /** What the sync of the [n] bursts holds when the carrier turns by [turn] a bit. */
    private fun syncs(n: Int, turn: Double): Double {
        carrier(turn)
        var v = 0.0
        for (i in 0 until n) {
            val r = burstRe[i]; val m = burstIm[i]
            var x = 0f; var y = 0f
            for (k in 0 until SYNC) { x += r[k] * carCos[k] + m[k] * carSin[k]; y += m[k] * carCos[k] - r[k] * carSin[k] }
            v += x * x + y * y
        }
        return v
    }

    /** The carrier [turn] rad a bit off, 0 at the sync's middle. */
    private fun carrier(turn: Double) { for (k in 0 until BITS) { carCos[k] = cos(turn * (k - (SYNC - 1) / 2.0)).toFloat(); carSin[k] = sin(turn * (k - (SYNC - 1) / 2.0)).toFloat() } }

    /**
     * Brings the bursts to one phase: first by their sync, then each against the sum of the others. How well its A-field agrees on the phase its sync
     * gives is its weight: a frame sent with something else than the identity (paging, system information) ends up with none.
     */
    private fun align(n: Int, turn: Double) {
        carrier(turn)
        for (i in 0 until n) {
            val r = burstRe[i]; val m = burstIm[i]
            var x = 0f; var y = 0f
            for (k in 0 until BITS) {
                val u = r[k] * carCos[k] + m[k] * carSin[k]; m[k] = m[k] * carCos[k] - r[k] * carSin[k]; r[k] = u
                if (k < SYNC) { x += u; y += m[k] }
            }
            turnRe[i] = 1f; turnIm[i] = 0f; weight[i] = 1f
            rotate(i, x, y)
        }
        repeat(4) {
            allRe.fill(0f); allIm.fill(0f)
            for (i in 0 until n) if (weight[i] > 0) for (k in 0 until BITS) { allRe[k] += weight[i] * burstRe[i][k]; allIm[k] += weight[i] * burstIm[i][k] }
            for (i in 0 until n) {
                val r = burstRe[i]; val m = burstIm[i]
                var x = 0f; var y = 0f; var syncX = 0f; var syncY = 0f
                for (k in 0 until BITS) {
                    val br = allRe[k] - weight[i] * r[k]; val bi = allIm[k] - weight[i] * m[k]
                    val u = r[k] * br + m[k] * bi; val v = m[k] * br - r[k] * bi
                    if (k < SYNC) { syncX += u; syncY += v } else { x += u; y += v }
                }
                alike[i] = (x * syncX + y * syncY) / (hypot(syncX, syncY) + 1e-9f)
                if (alike[i] > 0) rotate(i, x + syncX, y + syncY) else rotate(i, syncX, syncY)
            }
            alike.copyInto(weight, 0, 0, n)
            weight.sort(0, n)
            val high = weight[n * 3 / 4] + 1e-9f
            for (i in 0 until n) { val w = (alike[i] / high).coerceIn(0f, 1f); weight[i] = if (w < 0.3f) 0f else w }
        }
    }

    /** Turns burst [i] so that [x] + j [y] comes on the real axis. */
    private fun rotate(i: Int, x: Float, y: Float) {
        val g = 1 / (hypot(x, y) + 1e-9f); val c = x * g; val s = y * g
        val r = burstRe[i]; val m = burstIm[i]
        for (k in 0 until BITS) { val u = r[k] * c + m[k] * s; m[k] = m[k] * c - r[k] * s; r[k] = u }
        val t = turnRe[i] * c - turnIm[i] * s; turnIm[i] = turnIm[i] * c + turnRe[i] * s; turnRe[i] = t
    }

    /** The bursts' own waves, a little wider than the signal, added up with the turns and the weights of [align]: nothing is supposed of the deviation. */
    private inline fun add(n: Int, turn: Double, from: (Int) -> Int) {
        waveRe.fill(0f); waveIm.fill(0f)
        val w = turn / SPS
        val stepC = cos(w); val stepS = sin(w)
        val start = w * (-HEAD - (SYNC - 1) / 2.0 * SPS); val startC = cos(start); val startS = sin(start)
        for (i in 0 until n) {
            if (weight[i] <= 0) continue
            filter(WIDE, from(i) + MATCHED.size / 2 - WIDE.size / 2 - HEAD, WAVE, 1, re, im)
            var c = turnRe[i] * startC - turnIm[i] * startS; var s = turnIm[i] * startC + turnRe[i] * startS
            for (k in 0 until WAVE) {
                waveRe[k] += (weight[i] * (re[k] * c + im[k] * s)).toFloat(); waveIm[k] += (weight[i] * (im[k] * c - re[k] * s)).toFloat()
                val t = c * stepC - s * stepS; s = s * stepC + c * stepS; c = t
            }
        }
    }

    /** The sum read as one burst. Under these fits what was added up is no burst, or not the same one: a check that passes does so by chance. */
    private fun sum(): Dect.AField? {
        if (!sumSync.find(waveRe, waveIm, WAVE, 0, 2 * HEAD, 0.3f)) return null
        know(false)
        for (rd in arrayOf(exact, lenient)) {
            if (rd.read(waveRe, waveIm, WAVE, sumSync.at, SPS.toDouble(), sumSync.turn, BITS, soft, known, trust = SYNC, wider = if (rd === exact) 0f else sumSync.wider) < BITS) continue
            if (rd.fit < 0.45f) continue
            if (rd.aField().crcOk || rd.fit > 0.55f && rd.mend(SYNC, BITS, 8, 4f) { rd.aField().crcOk } > 0) return rd.aField().takeIf { it.isIdentity }
        }
        return null
    }

    // ---- one burst at a time

    private val sync = CpmSync(shape, row, SPS.toDouble(), offTune = 0.045, loose = 0.1, twin = true)
    private var foundMended = false
    private var foundSide = false

    /** The bursts that the demodulator did not read, [MOST_SINGLES] tried at most, those of the slots still without a name first. */
    private fun singles(s: DectSecond, heard: List<DectBurst>, out: (DectBurst) -> Unit) {
        val power = s.power; val cells = s.cells; val start = s.start
        if (cells < 100) return
        val sorted = power.copyOf(cells).also { it.sort() }
        // The quietest quarter of the cells is a tenth under the mean of the noise.
        val floor = sorted[cells / 4] / 0.9f
        val edges = ArrayList<Int>()
        var c = 4
        // (What starts at the very end is still to be read by the demodulator.)
        while (c + 12 < cells) {
            if (!(powerAt(power, c) > 1.6f * 4 * floor && powerAt(power, c) > 3 * (power[c - 1] + power[c - 2]))) { c++; continue }
            var best = c; var top = -1f
            for (x in c..c + 3) { val v = powerAt(power, x) - 2 * (power[x - 1] + power[x - 2]); if (v > top) { top = v; best = x } }
            val at = start + best * CELL
            if (heard.none { abs(it.at - at) < BESIDE }) edges += best
            c = best + 4
        }
        val got = ArrayList<DectBurst>()
        var tried = 0
        for (pass in 0..1) for (e in edges) {
            if (isNamed(start + e * CELL) != (pass == 1)) continue
            if (tried++ >= MOST_SINGLES) break
            val a = single(e * CELL) ?: continue
            var p = 0f
            for (i in 0 until 6) p += power[e + i]
            got += DectBurst(foundSide, a, level(p / 6), (start + foundAt) / DectDemodulator.RATE)
        }
        got.sortBy { it.sec }
        for (b in got) { SdrHealth.good(); b.unsure = true; out(b) }
    }

    private fun powerAt(p: FloatArray, c: Int) = p[c] + p[c + 1] + p[c + 2] + p[c + 3]

    /** The A-field of the burst that rises near sample [s0]. */
    private fun single(s0: Int): Dect.AField? {
        val from = s0 - 18 * SPS
        if (from < 8 || from + SPAN + 32 > size) return null
        // The sync found behind the matched filter, as sent by a base or, turned over, by a handset; then placed on the wider channel.
        filter(MATCHED, from, LOOKS + SYNC * SPS, 1, re, im)
        var best = 0f; var at = 0; var side = 0; var total = 0.0
        for (s in 0..1) {
            for (q in 0 until LOOKS step 2) { parts(re, im, q, SPS); for (w in 0 until BINS) { val v = bin(w); total += v; if (v > best) { best = v; at = q; side = s } } }
            for (i in 0 until LOOKS + SYNC * SPS) im[i] = -im[i]
        }
        if (best < 9 * total / (LOOKS * BINS)) return null
        filter(WIDE, from - WIDE.size / 2, SPAN, 1, re, im)
        if (!sync.place(re, im, SPAN, at + MATCHED.size / 2 - SPS, side == 1) || sync.fit < 0.3f) return null
        foundSide = !sync.swapped
        foundAt = (from + sync.at - SPS / 2).toLong()
        know(sync.swapped)
        for (rd in arrayOf(exact, lenient)) {
            val wider = if (rd === exact) 0f else if (sync.swapped) -sync.wider else sync.wider
            if (rd.read(re, im, SPAN, sync.at, SPS.toDouble(), sync.turn, BITS, soft, known, trust = SYNC, wider = wider) < BITS || rd.fit < 0.5f) continue
            if (rd.aField().crcOk || rd === lenient && rd.mend(SYNC, BITS, 6, 1f) { rd.aField().crcOk } > 0) return rd.aField()
        }
        return null
    }

    private fun know(swapped: Boolean) { for (k in 0 until BITS) known[k] = if (k >= SYNC) -1 else if (swapped) (1 - row[k]).toByte() else row[k] }

    private fun CpmReader.aField(): Dect.AField {
        var v = 0L
        for (k in SYNC until BITS) v = (v shl 1) or symbols[k].toLong()
        return Dect.AField(v)
    }

    /** The quarter turns that MSK makes from bit to bit taken off a burst, and the sync's own signs. */
    private fun straighten(r: FloatArray, m: FloatArray) {
        for (k in 0 until BITS) {
            val x = r[k]; val y = m[k]
            when (if (k < SYNC) TURNS[k] else k and 3) { 1 -> { r[k] = y; m[k] = -x }; 2 -> { r[k] = -x; m[k] = -y }; 3 -> { r[k] = -y; m[k] = x } }
        }
    }

    private companion object {
        const val SPS = 4
        const val SYNC = 32
        const val BITS = SYNC + 64
        const val CELL = DectSecond.CELL
        const val FRAME = DectSecond.FRAME
        const val FRAME_CELLS = DectSecond.FRAME_CELLS
        /** Frames added up at most. */
        const val MOST = 104
        /** Bursts closer than this to the same place of the frame come from the same slot, samples. */
        const val BESIDE = 690
        /** Bursts tried one by one in a second at most: 0.8 ms each on a computer's core. */
        const val MOST_SINGLES = 100
        /** Any carrier of the band does: it only says how the clock goes with the carrier's error. */
        const val CARRIER = 1.89e9

        /** GMSK's main pulse for a Gaussian of BT 0.5 (Laurent), 4 samples a bit. */
        val MATCHED = floatArrayOf(.0017f, .0175f, .0815f, .2088f, .3536f, .4540f, .4864f, .4540f, .3536f, .2088f, .0815f, .0175f, .0017f)
        /** What the phase-tracking reader wants: wider than the signal. */
        val WIDE = kaiserLowPass(9, 0.85e6 / DectReceiver.SAMPLE_RATE)

        /** The sync is summed in parts of [PART] bits, then in [BINS] carrier bins 18 kHz ([BIN] rad a bit) apart: a crystal 20 ppm off is 38 kHz. */
        const val PART = 4
        const val PARTS = SYNC / PART
        const val BINS = 7
        const val BIN = 2 * PI * 18_000 / Dect.BIT_RATE
        fun binHz(w: Int) = (w - BINS / 2) * 18_000.0
        val BIN_COS = FloatArray(BINS * PARTS) { cos((it / PARTS - BINS / 2) * BIN * (it % PARTS * PART + 1.5)).toFloat() }
        val BIN_SIN = FloatArray(BINS * PARTS) { sin((it / PARTS - BINS / 2) * BIN * (it % PARTS * PART + 1.5)).toFloat() }
        /** How far the clock may take a burst over half a second, samples; and where its sync is looked for, in half bits, from [LEAD] samples before the rise. */
        const val DRIFT = 104
        const val LEAD = 24 * SPS + DRIFT
        const val PLACES = (2 * LEAD + 8 * SPS) / 2
        /** How far the clock may be from what the carrier's error says, in steps of 0.9 ppm: a base may send tens of kHz off its carrier on a good clock. */
        const val FREE = 20
        /** The sync found in a slot against the slot's power: 370 to 500 for a base, 250 to 290 for a handset, 120 at most for a base on the next carrier. */
        const val SYNCED = 200
        /** Samples a frame the drift is set finer by. */
        val DRIFTS = doubleArrayOf(-0.03, -0.015, 0.015, 0.03)
        /** The wave added up: some samples before the sync, and a few bits after the A-field. */
        const val HEAD = 3 * SPS
        const val WAVE = (BITS + 7) * SPS
        /** A single burst: where its sync is looked for, and the samples it is read from. */
        const val LOOKS = 44 * SPS
        const val SPAN = LOOKS + (BITS + 10) * SPS

        /** The quarter turns of each bit of the sync, two more where its sign is turned: a bit that is 0 turns the sign of what follows. */
        val TURNS = IntArray(SYNC).also { t ->
            var minus = false
            for (k in 0 until SYNC) { if ((Dect.SYNC_RFP shr (SYNC - 1 - k)) and 1L == 0L) minus = !minus; t[k] = (k + if (minus) 2 else 0) and 3 }
        }
    }
}
