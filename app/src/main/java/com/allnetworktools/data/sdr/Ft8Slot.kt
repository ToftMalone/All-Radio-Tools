package com.allnetworktools.data.sdr

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/** What tells FT8 from JS8, which send 79 symbols of eight tones alike: the Costas arrays, the code, and what a message must pass. */
internal class Ft8Code(
    val costas: IntArray,
    /** The tone for each value of a symbol's three bits. */
    val gray: IntArray,
    /** The bits that each parity check of the code sums up. */
    val checks: Array<IntArray>,
    /** A codeword for each bit of the message, see [Osd]. */
    val words: Array<LongArray>,
    /** What is known of a call to all: its bits, -1 where they may be anything. */
    val cq: IntArray?,
    /** Whether a codeword's CRC passes and its message makes sense. */
    val good: (IntArray) -> Boolean,
) {
    /** The tone of symbol [k] where it is always the same, or -1. */
    fun known(k: Int) = when (k) { in 0..6 -> costas[k]; in 36..42 -> costas[k - 36]; in 72..78 -> costas[k - 72]; else -> -1 }

    fun tones(bits: IntArray) = IntArray(Ft8.NN) { k ->
        val j = 3 * (if (k < 36) k - 7 else k - 14)
        known(k).let { if (it >= 0) it else gray[bits[j] * 4 + bits[j + 1] * 2 + bits[j + 2]] }
    }
}

/**
 * Reads 15-second slots of FT8 or JS8, complex samples at 12 kS/s, some 2.5 dB further down than belief propagation on the
 * tones' sizes does:
 * - candidates where the three Costas arrays stand out, over windows of exactly one symbol;
 * - each is cut out of the slot's spectrum and brought to 200 S/s, its start and frequency found again from the Costas
 *   arrays, each taken as one piece;
 * - soft bits from one symbol at a time, then from two and from three together, whose common phase is not known, and belief
 *   propagation;
 * - failing that, the carrier's phase (and fading) is followed through the symbols as the code believes them, and the
 *   soft bits worked out again, a few times over; then ordered statistics ([Osd]);
 * - the same again as a call to all, whose first bits are known;
 * - and again together with what was left unread at that place in the slots before: a station that repeats its message
 *   is read from several weak copies.
 *
 * All this finds codewords in noise too: one is believed only if its CRC passes, its text makes sense, and the samples fit its
 * tones that much better than any others ([evidence]). What is read is rebuilt and taken off the slot, and the search starts again for
 * what it hid.
 *
 * It keeps its buffers and the unread candidates: one for each band listened to, from one thread at a time.
 */
internal class Ft8Slot(private val code: Ft8Code) {
    /** A message read: its codeword, the lowest tone's frequency, its start from the slot's, and its strength over the noise in 2.5 kHz. */
    class Found(val bits: IntArray, val freqHz: Float, val startS: Float, val snrDb: Double)

    /** A candidate as it was heard: its 79 symbols of eight tones, the noise in a tone and the signal's power. */
    private class Heard(val re: FloatArray, val im: FloatArray, val noise: Double, val power: Double, val freqHz: Double, val startS: Double, val sync: Double, val slot: Long) {
        /** The noise around each symbol: a path that wanders spreads some of the signal over the other tones. */
        val around = DoubleArray(Ft8.NN)

        init {
            val p = DoubleArray(Ft8.NN) { k -> var s = -8 * noise; for (i in 8 * k until 8 * k + 8) s += re[i] * re[i] + im[i] * im[i]; s }
            for (k in p.indices) {
                var s = 0.0; var n = 0
                for (j in maxOf(0, k - 4)..minOf(Ft8.NN - 1, k + 4)) { s += p[j]; n++ }
                around[k] = noise + SPREAD * max(0.0, s / n)
                // Something else came by, static or the end of another station's message: that symbol says little.
                val all = p[k] + 8 * noise
                if (all > 3 * (8 * noise + power)) around[k] = max(around[k], (all - power) / 8)
            }
        }
    }

    private class Candidate(val freqHz: Double, val start: Int, val score: Float)

    /** The buffers for a slot of a given length, whose whole spectrum has [size] points, one each 62.5 mHz at most. */
    private class Work(val size: Int) {
        val fft = MixedFft(size)
        val re = FloatArray(size)
        val im = FloatArray(size)
        /** At 200 S/s, 32 samples a symbol. */
        val cut = size / 60
        val cutFft = MixedFft(cut)
        val cutRe = FloatArray(cut)
        val cutIm = FloatArray(cut)
        val outRe = FloatArray(cut)
        val outIm = FloatArray(cut)
        /** How many of these samples the slot has; silence follows. */
        var heard = 0
        /** The part of the spectrum searched, back in time. */
        var part = MixedFft(size / 15 * 8)
    }

    private var work: Work? = null
    private val osd = Osd(BITS, code.words)

    /** The slot numbered [slot] (two that follow each other differ by one), [n] samples from its start; the lowest tone between [minHz] and [maxHz]. */
    fun decode(re: FloatArray, im: FloatArray, n: Int, minHz: Double, maxHz: Double, slot: Long): List<Found> {
        // Two of the three Costas arrays at least.
        if (n < 43 * SYMBOL) return emptyList()
        // A second of silence at the end: a message may have started before the slot.
        val size = MixedFft.sizeFor(n + Ft8.SAMPLE_RATE, 60)
        val w = work?.takeIf { it.size == size } ?: Work(size).also { work = it }
        re.copyInto(w.re, 0, 0, n); im.copyInto(w.im, 0, 0, n)
        w.re.fill(0f, n); w.im.fill(0f, n)
        w.heard = n / 60
        w.fft.forward(w.re, w.im)
        unread.removeAll { slot - it.slot > KEPT_SLOTS || it.slot >= slot }
        val found = ArrayList<Found>()
        val seen = ArrayList<Candidate>()
        val left = ArrayList<Heard>()
        var tries = 0
        var before = 0
        for (pass in 0 until PASSES) {
            // What the last pass took off: the candidates around it are worth another look, the others are not.
            val off = found.subList(before, found.size).map { it.freqHz }
            before = found.size
            left.removeAll { h -> off.any { abs(it - h.freqHz) < 60 } }
            for (c in candidates(w, n, minHz, maxHz)) {
                if (pass > 0 && seen.any { abs(it.freqHz - c.freqHz) < 2 && abs(it.start - c.start) < 400 } && off.none { abs(it - c.freqHz) < 60 }) continue
                seen += c
                val h = place(w, c, slot) ?: continue
                if (tries >= MOST_TRIES || left.any { abs(it.freqHz - h.freqHz) < 1.5 && abs(it.startS - h.startS) < 0.03 }) continue
                tries++
                if (!read(h)) { if (h.sync >= KEPT_SYNC) left += h; continue }
                takeOff(w, code.tones(bits))
                if (found.any { it.bits.contentEquals(bits) }) continue
                found += Found(bits.clone(), h.freqHz.toFloat(), h.startS.toFloat(), 10 * log10(h.power / floor(w, h.freqHz)) - IN_2500_HZ)
            }
            if (found.size == before) break
        }
        left.sortByDescending { it.sync }
        unread += left.take(KEPT)
        return found
    }

    /** The noise in a tone around [hz]: what the quieter quarter of the spectrum there has, 2 Hz at a time, so that the stations do not count. */
    private fun floor(w: Work, hz: Double): Double {
        val centre = (hz * w.size / Ft8.SAMPLE_RATE).roundToInt()
        val pieces = FloatArray(200) { g ->
            var p = 0f
            for (j in 32 * (g - 100) until 32 * (g - 99)) { val b = Math.floorMod(centre + j, w.size); p += w.re[b] * w.re[b] + w.im[b] * w.im[b] }
            p
        }
        pieces.sort()
        // The lower quartile of a mean of 32 such powers is 0.88 of their mean.
        return max(1e-30, pieces[50] / 32.0 / 0.88 / w.size)
    }

    // ---- finding ----

    /**
     * Where the tones of the Costas arrays carry more than their share, on windows of one symbol every 40 ms and 3.125 Hz: their mean power over
     * that of the seven other tones, 1 in noise. All three arrays, or the last two for a message that started before the slot. So that no short burst
     * makes a score by itself, it is also worked out with every symbol counting as much, and the lower of the two taken.
     */
    private fun candidates(w: Work, n: Int, minHz: Double, maxHz: Double): List<Candidate> {
        // The part of the spectrum searched, brought to 6400 S/s (a symbol is 1024 samples), or twice that when it is wider.
        val wide = if (maxHz - minHz > 5_900) 2 else 1
        val symbol = 1024 * wide
        val step = symbol / 4
        val df = Ft8.SAMPLE_RATE.toDouble() / w.size
        val base = (floor((minHz - 200) / GRID_HZ) * GRID_HZ)
        val from = (base / df).roundToInt()
        val m = w.size / 15 * 8 * wide
        val sr = FloatArray(m); val si = FloatArray(m)
        // Inverse transform by conjugation: conj(FFT(conj(x))).
        for (j in 0 until m) { val b = Math.floorMod(from + j, w.size); sr[j] = w.re[b]; si[j] = -w.im[b] }
        if (w.part.n != m) w.part = MixedFft(m)
        w.part.forward(sr, si)
        val samples = (n.toLong() * m / w.size).toInt()
        val lowest = ((floor(minHz / GRID_HZ) * GRID_HZ - base) / GRID_HZ).roundToInt()
        val bins = ((ceil(maxHz / GRID_HZ) * GRID_HZ - base) / GRID_HZ).roundToInt() - lowest + 1
        val first = floor(EARLIEST_S * 25).toInt()
        val frames = samples / step - first
        val fft = Fft(2 * symbol)
        val fr = FloatArray(2 * symbol); val fi = FloatArray(2 * symbol)
        val power = Array(frames) { FloatArray(bins + 14) }
        val eight = Array(frames) { FloatArray(bins) }
        for (j in maxOf(0, -first) until frames) {
            val off = (first + j) * step
            if (off + symbol > samples) break
            fr.fill(0f); fi.fill(0f)
            for (k in 0 until symbol) { fr[k] = sr[off + k]; fi[k] = -si[off + k] }
            fft.forward(fr, fi)
            val p = power[j]; val e = eight[j]
            for (i in p.indices) { val k = lowest + i; p[i] = fr[k] * fr[k] + fi[k] * fi[k] }
            for (i in e.indices) { var s = 0f; for (t in 0 until 8) s += p[i + 2 * t]; e[i] = s }
        }
        val lags = ((LATEST_S - EARLIEST_S) * 25).toInt()
        val score = FloatArray(lags)
        val out = ArrayList<Candidate>()
        fun ratio(costas: Float, all: Float) = if (all > costas) 7 * costas / (all - costas) else 0f
        fun least(costas: Float, all: Float, shares: Float, n: Int) = minOf(ratio(costas, all), ratio(shares, n.toFloat()))
        for (i in 0 until bins) {
            for (l in 0 until lags) {
                var c = 0f; var a = 0f; var share = 0f; var count = 0; var late = 0f
                for (arr in 2 downTo 0) {
                    for (k in 0 until 7) {
                        val j = l + 4 * (36 * arr + k)
                        if (j >= frames) break
                        val all = eight[j][i]
                        if (all <= 0f) continue
                        val own = power[j][i + 2 * code.costas[k]]
                        c += own; a += all; share += own / all; count++
                    }
                    if (arr == 1) late = least(c, a, share, count)
                }
                score[l] = maxOf(least(c, a, share, count), 0.93f * late)
            }
            // Two stations may share a frequency.
            repeat(2) {
                var top = 0
                for (l in 1 until lags) if (score[l] > score[top]) top = l
                if (score[top] >= LEAST_SCORE) out += Candidate(base + (lowest + i) * GRID_HZ, (first + top) * (SYMBOL / 4), score[top])
                score.fill(0f, maxOf(0, top - 3), minOf(lags, top + 4))
            }
        }
        out.sortByDescending { it.score }
        val kept = ArrayList<Candidate>()
        for (c in out) {
            if (kept.size == MOST_CANDIDATES) break
            if (kept.none { abs(it.freqHz - c.freqHz) < 4 && abs(it.start - c.start) < SYMBOL / 2 }) kept += c
        }
        return kept
    }

    /** Where the candidate in hand was cut from the slot's spectrum, and its start and offset there. */
    private var cutAt = 0
    private var start = 0
    private var offset = 0.0

    /** The candidate's 62.5 Hz brought to 200 S/s, its start and frequency placed exactly; null when its Costas arrays do not stand out any more. */
    private fun place(w: Work, c: Candidate, slot: Long): Heard? {
        val df = Ft8.SAMPLE_RATE.toDouble() / w.size
        cutAt = (c.freqHz / df).roundToInt()
        // From 1.5 tones under the lowest to 1.5 over the highest, tapered at the edges; the scale leaves the noise of a tone as it is.
        val lo = -(1.5 * Ft8.TONE_HZ / df).roundToInt()
        val hi = (8.5 * Ft8.TONE_HZ / df).roundToInt()
        val taper = minOf(100, (hi - lo) / 4)
        val scale = (1 / sqrt(w.cut.toDouble() * w.size)).toFloat()
        w.cutRe.fill(0f); w.cutIm.fill(0f)
        for (j in lo..hi) {
            val edge = minOf(j - lo, hi - j)
            val g = scale * if (edge < taper) 0.5f - 0.5f * cos(PI.toFloat() * edge / taper) else 1f
            val b = Math.floorMod(cutAt + j, w.size); val o = Math.floorMod(j, w.cut)
            w.cutRe[o] = w.re[b] * g; w.cutIm[o] = -w.im[b] * g
        }
        w.cutFft.forward(w.cutRe, w.cutIm)
        for (k in 0 until w.cut) w.cutIm[k] = -w.cutIm[k]

        val near = (c.start / 60.0).roundToInt()
        var best = -1.0
        fun look(s: Int, around: Double, half: Double) {
            costasTones(w, s)
            val v = together(around, half)
            if (v > best) { best = v; start = s; offset = topOffset }
        }
        for (f in -2..2) { turn(f * 0.9); for (s in near - 8..near + 8 step 2) look(s, f * 0.9, 0.45) }
        val s = start; val o = offset
        turn(o)
        for (d in -1..1) look(s + d, o, 0.25)

        // Every symbol's tones, the offset's phase counted from the first sample: symbols that follow each other then add up.
        val re = FloatArray(8 * Ft8.NN); val im = FloatArray(8 * Ft8.NN)
        turn(offset)
        for (k in 0 until Ft8.NN) {
            val p = start + 32 * k
            if (p < 0 || p + 32 > w.heard) continue
            val a = -2 * PI * offset * p / RATE
            val c0 = cos(a).toFloat() / ROOT_32; val s0 = sin(a).toFloat() / ROOT_32
            for (t in 0 until 8) {
                tone(w, p, t)
                re[8 * k + t] = toneRe * c0 - toneIm * s0; im[8 * k + t] = toneRe * s0 + toneIm * c0
            }
        }
        // The noise in a tone, from those the Costas symbols do not use, and how many of these have their own tone the strongest.
        var hits = 0; var i = 0; var there = 0
        for (k in 0 until Ft8.NN) {
            val right = code.known(k)
            if (right < 0) continue
            var top = -1; var most = 0f; var others = 0.0
            for (t in 0 until 8) {
                val p = re[8 * k + t] * re[8 * k + t] + im[8 * k + t] * im[8 * k + t]
                if (t == right) ownOf[i] = p.toDouble() else others += p
                if (p > most) { most = p; top = t }
            }
            othersOf[i++] = others
            if (top == right) hits++
            if (others > 0) there++
        }
        if (hits < LEAST_HITS) return null
        // Those before the slot or after it are silent.
        val noise = steady(othersOf) / (7 * there)
        val sync = best / noise * 21 / there
        if (!(noise > 0 && sync >= LEAST_SYNC)) return null
        return Heard(re, im, noise, max(0.05 * noise, steady(ownOf) / there - noise), c.freqHz + offset, start / RATE, sync, slot)
    }

    private val turnRe = FloatArray(32)
    private val turnIm = FloatArray(32)
    private fun turn(hz: Double) { for (q in 0 until 32) { val a = -2 * PI * hz * q / RATE; turnRe[q] = cos(a).toFloat(); turnIm[q] = sin(a).toFloat() } }

    private var toneRe = 0f
    private var toneIm = 0f
    /** The symbol from sample [p] on against tone [t], with the offset of [turn]. */
    private fun tone(w: Work, p: Int, t: Int) {
        val c = TONES[t]
        var a = 0f; var b = 0f
        for (q in 0 until 32) {
            val xr = w.cutRe[p + q]; val xi = w.cutIm[p + q]
            val ur = xr * c[2 * q] - xi * c[2 * q + 1]; val ui = xr * c[2 * q + 1] + xi * c[2 * q]
            a += ur * turnRe[q] - ui * turnIm[q]; b += ur * turnIm[q] + ui * turnRe[q]
        }
        toneRe = a; toneIm = b
    }

    private val ownOf = DoubleArray(21)
    private val othersOf = DoubleArray(21)
    private val sorted = DoubleArray(21)
    /** The sum of these powers, none counting for more than [BURST] times the middle one of those that are not 0 (out of the slot). */
    private fun steady(powers: DoubleArray): Double { val most = burst(powers); return powers.sumOf { minOf(it, most) } }
    private fun burst(powers: DoubleArray): Double { powers.copyInto(sorted); sorted.sort(); return BURST * sorted[(21 + sorted.count { it == 0.0 }).coerceAtMost(41) / 2] }

    private val costasRe = DoubleArray(21)
    private val costasIm = DoubleArray(21)
    private val costasPower = DoubleArray(21)
    private var apart = 0.0
    private fun costasTones(w: Work, s: Int) {
        for (i in 0 until 21) {
            val p = s + 32 * (36 * (i / 7) + i % 7)
            if (p < 0 || p + 32 > w.heard) { costasRe[i] = 0.0; costasIm[i] = 0.0; costasPower[i] = 0.0; continue }
            tone(w, p, code.costas[i % 7])
            costasRe[i] = toneRe / ROOT_32.toDouble(); costasIm[i] = toneIm / ROOT_32.toDouble()
            costasPower[i] = costasRe[i] * costasRe[i] + costasIm[i] * costasIm[i]
        }
        val most = burst(costasPower)
        apart = 0.0
        for (i in 0 until 21) {
            if (costasPower[i] > most) { val g = sqrt(most / costasPower[i]); costasRe[i] *= g; costasIm[i] *= g; costasPower[i] = most }
            apart += costasPower[i]
        }
    }

    private var topOffset = 0.0
    /** How strong the Costas tones are, each array's seven added up in phase at the best offset within [half] Hz of [around], and half of their powers apart. */
    private fun together(around: Double, half: Double): Double {
        var top = -1.0
        var f = around - half
        while (f <= around + half + 1e-9) {
            val a = -2 * PI * f * Ft8.SYMBOL_S
            val dr = cos(a); val di = sin(a)
            var sum = 0.0
            for (arr in 0 until 3) {
                var x = 0.0; var y = 0.0; var cr = 1.0; var ci = 0.0
                for (i in 7 * arr until 7 * arr + 7) {
                    x += costasRe[i] * cr - costasIm[i] * ci; y += costasRe[i] * ci + costasIm[i] * cr
                    val t = cr * dr - ci * di; ci = cr * di + ci * dr; cr = t
                }
                sum += (x * x + y * y) / 7
            }
            if (sum > top) { top = sum; topOffset = f }
            f += 0.125
        }
        return top + 0.5 * apart
    }

    /** The message of [tones] in the candidate in hand, taken off the slot's spectrum: rebuilt, its level and phase followed over 160 ms each side. */
    private fun takeOff(w: Work, tones: IntArray) {
        val n = 32 * Ft8.NN
        val re = FloatArray(n); val im = FloatArray(n) // the message alone, steady
        var ph = 0.0
        for (i in 0 until n) {
            re[i] = cos(ph).toFloat(); im[i] = sin(ph).toFloat()
            val k = i / 32
            var f = 0.0
            for (d in -1..1) f += tones[(k + d).coerceIn(0, Ft8.NN - 1)] * PULSE[i % 32 - 32 * d + 32]
            ph = (ph + 2 * PI * (offset + f * Ft8.TONE_HZ) / RATE) % (2 * PI)
        }
        val cr = FloatArray(n); val ci = FloatArray(n)
        val lo = maxOf(0, -start); val hi = minOf(n, w.cut - start)
        for (i in lo until hi) {
            val x = w.cutRe[start + i]; val y = w.cutIm[start + i]
            cr[i] = x * re[i] + y * im[i]; ci[i] = y * re[i] - x * im[i]
        }
        w.outRe.fill(0f); w.outIm.fill(0f)
        for (i in lo until hi) {
            var a = 0f; var b = 0f; var s = 0f
            for (d in maxOf(-32, lo - i)..minOf(32, hi - 1 - i)) { val g = SMOOTH[d + 32]; a += g * cr[i + d]; b += g * ci[i + d]; s += g }
            a /= s; b /= s
            w.outRe[start + i] = a * re[i] - b * im[i]; w.outIm[start + i] = a * im[i] + b * re[i]
        }
        w.cutFft.forward(w.outRe, w.outIm)
        val scale = sqrt(w.size.toDouble() / w.cut).toFloat()
        for (j in -w.cut / 2 until w.cut / 2) {
            val b = Math.floorMod(cutAt + j, w.size); val o = Math.floorMod(j, w.cut)
            w.re[b] -= w.outRe[o] * scale; w.im[b] -= w.outIm[o] * scale
        }
    }

    // ---- reading ----

    /** The codeword in hand. */
    private val bits = IntArray(BITS)
    /** What stayed unread in the slots before. */
    private val unread = ArrayList<Heard>()

    /** Whether [h] could be read, into [bits]. */
    private fun read(h: Heard): Boolean {
        val strong = h.sync >= OSD_SYNC
        if (read(listOf(h), null, strong)) return true
        if (strong && code.cq != null && read(listOf(h), code.cq, true)) return true
        if (h.sync < KEPT_SYNC) return false
        // The same station, in every other slot: its last time, then all those that are left.
        val before = unread.filter { (h.slot - it.slot) % 2 == 0L && abs(it.freqHz - h.freqHz) < 2.5 && abs(it.startS - h.startS) < 0.06 }
            .sortedByDescending { it.slot }
        if (before.isEmpty()) return false
        return read(listOf(h, before[0]), null, true) || before.size > 1 && read(listOf(h) + before.take(3), null, true)
    }

    private val soft = FloatArray(BITS)
    private val again = FloatArray(BITS)

    /** The message all of [all] carry, the newest first, with the bits of [cq] taken as known. */
    private fun read(all: List<Heard>, cq: IntArray?, strong: Boolean): Boolean {
        // A path or a transmitter whose phase does not hold for three symbols is read better from one or two at a time.
        if (cq == null) for (w in 1..2) {
            soft.fill(0f)
            for (h in all) blocks(h, w, soft)
            if (propagate(soft, 25) && believed(all, SURE)) return true
            if (strong && ordered(soft, all, null)) return true
        }
        soft.fill(0f)
        for (h in all) blocks(h, 3, soft)
        var pin = 20f
        if (cq != null) {
            var fits = 0f
            for (i in cq.indices) { if (cq[i] == 1) fits += soft[i] else if (cq[i] == 0) fits -= soft[i]; pin = maxOf(pin, 2 * abs(soft[i])) }
            if (fits < LEAST_CQ) return false
            pin(soft, cq, pin)
        }
        val least = if (cq != null) SURE_CQ else SURE
        if (propagate(soft, 25) && believed(all, least)) return true
        for (wide in 1..2) {
            propagate(soft, 6)
            for (round in 0 until ROUNDS) {
                again.fill(0f)
                for (h in all) followed(h, WINDOWS[wide], again)
                if (cq != null) pin(again, cq, pin)
                if (propagate(again, if (round == ROUNDS - 1) 25 else 7)) { if (believed(all, least)) return true; break }
            }
            if (strong && ordered(again, all, cq)) return true
        }
        return strong && ordered(soft, all, cq)
    }

    private fun pin(l: FloatArray, known: IntArray, size: Float) { for (i in known.indices) if (known[i] >= 0) l[i] = if (known[i] == 1) size else -size }

    private fun ordered(l: FloatArray, all: List<Heard>, cq: IntArray?): Boolean {
        osd.decode(l, bits)
        return believed(all, if (cq != null) SURE_CQ else SURE_OSD) && (cq != null || all.size > 1 || halves[0] + halves[1] >= CHOSEN && minOf(halves[0], halves[1]) >= LEAST_HALF)
    }

    /** Whether the codeword in hand is a message, and the samples bear it out by [least], or by [SURE_EACH] a slot when there are several, and by some in the newest alone. */
    private fun believed(all: List<Heard>, least: Double): Boolean {
        if (!code.good(bits)) return false
        val tones = code.tones(bits)
        val newest = evidence(all[0], tones)
        if (all.size > 1 && newest < SURE_AGAIN) return false
        var sum = newest
        for (i in 1 until all.size) sum += evidence(all[i], tones)
        return sum >= if (all.size > 1) SURE_EACH * all.size else least
    }

    private val likely = FloatArray(512)

    /** Soft bits from every [size] symbols, whose phase is unknown but the same: the log of the sums of I0, added to [out]. */
    private fun blocks(h: Heard, size: Int, out: FloatArray) {
        for (half in 0 until 2) for (k in 0 until 29 step size) {
            val w = minOf(size, 29 - k); val count = 1 shl (3 * w)
            val from = (if (half == 0) 7 else 43) + k
            var noise = 0.0
            for (j in 0 until w) noise += h.around[from + j]
            val scale = (2 * sqrt(h.power) * w / noise).toFloat()
            var most = 0f
            for (i in 0 until count) {
                var x = 0f; var y = 0f
                for (j in 0 until w) { val o = 8 * (from + j) + code.gray[(i shr (3 * (w - 1 - j))) and 7]; x += h.re[o]; y += h.im[o] }
                val v = lnI0(scale * sqrt(x * x + y * y))
                likely[i] = v
                if (v > most) most = v
            }
            for (i in 0 until count) likely[i] = exp(likely[i] - most)
            for (b in 0 until 3 * w) {
                var one = 1e-30f; var zero = 1e-30f
                for (i in 0 until count) if ((i shr (3 * w - 1 - b)) and 1 == 1) one += likely[i] else zero += likely[i]
                out[3 * (29 * half + k) + b] += ln(one / zero)
            }
        }
    }

    // What each symbol says of the channel, and for how much it counts.
    private val seenRe = DoubleArray(Ft8.NN)
    private val seenIm = DoubleArray(Ft8.NN)
    private val seen = DoubleArray(Ft8.NN)
    private val eight = DoubleArray(8)

    /**
     * Soft bits with the channel at each symbol taken from the symbols around it, weighed by [window]: the Costas symbols are known, the others count
     * as the code's last turn ([total]) believes them. Added to [out].
     */
    private fun followed(h: Heard, window: DoubleArray, out: FloatArray) {
        for (k in 0 until Ft8.NN) {
            val c = code.known(k)
            if (c >= 0) { seenRe[k] = h.re[8 * k + c].toDouble(); seenIm[k] = h.im[8 * k + c].toDouble(); seen[k] = 1.0; continue }
            val j = 3 * (if (k < 36) k - 7 else k - 14)
            val p0 = chance(total[j]); val p1 = chance(total[j + 1]); val p2 = chance(total[j + 2])
            var a = 0.0; var b = 0.0; var s = 0.0
            for (v in 0 until 8) {
                val p = (if (v and 4 != 0) p0 else 1 - p0) * (if (v and 2 != 0) p1 else 1 - p1) * (if (v and 1 != 0) p2 else 1 - p2)
                val o = 8 * k + code.gray[v]
                a += p * h.re[o]; b += p * h.im[o]; s += p * p
            }
            seenRe[k] = a; seenIm[k] = b; seen[k] = s
        }
        for (j in 0 until Ft8.ND) {
            val k = if (j < 29) 7 + j else 14 + j
            symbol(h, k, window)
            var most = eight[0]
            for (x in eight) if (x > most) most = x
            for (b in 0 until 3) {
                var one = 1e-30; var zero = 1e-30
                for (v in 0 until 8) { val p = exp(eight[code.gray[v]] - most); if ((v shr (2 - b)) and 1 == 1) one += p else zero += p }
                out[3 * j + b] += ln(one / zero).toFloat()
            }
        }
    }

    private fun chance(l: Float) = 1 / (1 + exp(-l.toDouble().coerceIn(-30.0, 30.0)))

    /** How likely each of the eight tones is at symbol [k] (nats, into [eight]), the channel there being what the symbols around it say, itself left out. */
    private fun symbol(h: Heard, k: Int, window: DoubleArray) {
        var a = 0.0; var b = 0.0; var w = 0.0; var w2 = 0.0
        for (d in 1 until window.size) {
            val g = window[d]
            if (k >= d) { a += g * seenRe[k - d]; b += g * seenIm[k - d]; w += g * seen[k - d]; w2 += g * g * seen[k - d] }
            if (k + d < Ft8.NN) { a += g * seenRe[k + d]; b += g * seenIm[k + d]; w += g * seen[k + d]; w2 += g * g * seen[k + d] }
        }
        val noise = h.around[k]
        if (w <= 0) {
            for (t in 0 until 8) eight[t] = lnI0((2 * sqrt(h.power) / noise * hypot(h.re[8 * k + t], h.im[8 * k + t])).toFloat()).toDouble()
            return
        }
        a /= w; b /= w
        // That estimate has a noise of its own.
        val own = noise * w2 / (w * w); val sum = noise + own
        for (t in 0 until 8) {
            val x = h.re[8 * k + t]; val y = h.im[8 * k + t]
            eight[t] = (x * x + y * y) * own / (noise * sum) + 2 * (x * a + y * b) / sum
        }
    }

    /** The part of the last [evidence] that each half of the message gives, the Costas arrays left out. */
    private val halves = DoubleArray(2)

    /**
     * How much better the samples fit these [tones] than any others, in nats over the 79 symbols, the channel at each taken from the others' own tones
     * or left unknown, whichever says more. A true message has 74 and more on a steady path at -24 dB; what the code makes of noise, 68 at the
     * most in 5000 tries, but up to 98 where it is half right, among weak stations: see [CHOSEN].
     */
    private fun evidence(h: Heard, tones: IntArray): Double {
        for (k in 0 until Ft8.NN) { seenRe[k] = h.re[8 * k + tones[k]].toDouble(); seenIm[k] = h.im[8 * k + tones[k]].toDouble(); seen[k] = 1.0 }
        var best = -1e9
        for (window in WINDOWS) {
            var s = 0.0; var a = 0.0; var b = 0.0
            for (k in 0 until Ft8.NN) {
                symbol(h, k, window)
                var most = eight[0]
                for (x in eight) if (x > most) most = x
                var all = 0.0
                for (x in eight) all += exp(x - most)
                val e = eight[tones[k]] - most - ln(all / 8)
                s += e
                if (code.known(k) < 0) { if (k < 36) a += e else b += e }
            }
            if (s > best) { best = s; halves[0] = a; halves[1] = b }
        }
        return best
    }

    // ---- the code ----

    /** What the checks say of each of their bits, three checks a bit, and where each check's are. */
    private val said = FloatArray(3 * BITS)
    private val edges = IntArray(BITS).let { used -> Array(code.checks.size) { c -> IntArray(code.checks[c].size) { j -> val b = code.checks[c][j]; 3 * b + used[b]++ } } }
    /** The log-likelihoods after the last turn. */
    private val total = FloatArray(BITS)
    private val part = FloatArray(8)
    private val before = FloatArray(8)

    /** Belief propagation on the log-likelihoods [l] (positive: a one), at most [rounds] turns: whether it came to a codeword, into [bits]. */
    private fun propagate(l: FloatArray, rounds: Int): Boolean {
        said.fill(0f)
        var round = 0
        while (true) {
            for (i in 0 until BITS) { total[i] = l[i] + said[3 * i] + said[3 * i + 1] + said[3 * i + 2]; bits[i] = if (total[i] > 0) 1 else 0 }
            if (code.checks.all { c -> var x = 0; for (i in c) x = x xor bits[i]; x == 0 }) return true
            if (round++ == rounds) return false
            for (c in code.checks.indices) {
                val of = code.checks[c]; val edge = edges[c]
                var x = 1f
                for (j in of.indices) { part[j] = tanh((said[edge[j]] - total[of[j]]) / 2); before[j] = x; x *= part[j] }
                x = 1f
                for (j in of.indices.reversed()) { val y = (before[j] * x).coerceIn(-0.99999f, 0.99999f); x *= part[j]; said[edge[j]] = ln((1 - y) / (1 + y)) }
            }
        }
    }

    private fun tanh(x: Float): Float {
        if (abs(x) > 4.97f) return if (x > 0) 0.9999f else -0.9999f
        val s = x * x
        return x * (945f + s * (105f + s)) / (945f + s * (420f + s * 15f))
    }

    private companion object {
        const val BITS = 174
        /** Samples of a symbol at 12 kS/s. */
        const val SYMBOL = 1920
        const val RATE = 200.0
        const val GRID_HZ = 3.125
        /** When a message may start, from the slot's start: 0.5 s is when it should. */
        const val EARLIEST_S = -1.7
        const val LATEST_S = 3.0
        /** From a tone's 6.25 Hz to the 2.5 kHz strengths are told in. */
        const val IN_2500_HZ = 26.02
        val ROOT_32 = sqrt(32f)

        const val PASSES = 3
        const val MOST_CANDIDATES = 300
        /** Candidates given the whole treatment in a slot. */
        const val MOST_TRIES = 200
        const val LEAST_SCORE = 1.35f
        /** Least strength of the Costas arrays over the noise: to be tried, for ordered statistics, to be kept for the next slots. */
        const val LEAST_SYNC = 42.0
        const val OSD_SYNC = 46.0
        const val KEPT_SYNC = 48.0
        /** A Costas symbol this much stronger than the middle one of the 21 is a burst of something else. */
        const val BURST = 5.0
        /** Least Costas symbols, of 21, whose own tone is the strongest. */
        const val LEAST_HITS = 6
        /** How much a call's known bits must fit before they are taken as known. */
        const val LEAST_CQ = 5f
        /** Least [evidence] for a codeword from belief propagation, with known bits, from ordered statistics, for each of several slots, and in the newest of them. */
        const val SURE = 60.0
        const val SURE_CQ = 66.0
        const val SURE_OSD = 75.0
        const val SURE_EACH = 60.0
        const val SURE_AGAIN = 20.0
        /**
         * Least of both [halves] together from ordered statistics, which choose as many bits as the message has: 87 chosen bits fit any samples, by 50
         * most often and 87 ln 2 = 60 at the most. And of each: half of another message is as many bits.
         */
        const val CHOSEN = 56.0
        const val LEAST_HALF = 12.0
        /** Turns of the phase followed anew. */
        const val ROUNDS = 5
        /** The share of the signal a wandering path spreads over the other tones. */
        const val SPREAD = 0.05
        const val KEPT = 40
        const val KEPT_SLOTS = 8

        /** The tones over one symbol at 200 S/s, turned back: cosine and sine by turns. */
        val TONES = Array(8) { t -> FloatArray(64) { val a = -2 * PI * t * (it / 2) / 32; (if (it % 2 == 0) cos(a) else sin(a)).toFloat() } }
        /** How the symbols around one count for its channel: none for a phase that does not hold, near ones for a path that fades, far ones too for a steady one. */
        val WINDOWS = arrayOf(doubleArrayOf(1.0), around(2.0), around(7.0))
        private fun around(s: Double) = DoubleArray((3 * s).toInt() + 2) { exp(-0.5 * (it / s) * (it / s)) }
        val SMOOTH = FloatArray(65) { (0.5 + 0.5 * cos(PI * (it - 32) / 33)).toFloat() }
        /** What a symbol adds to the frequency from one symbol before its own to one after: a Gaussian filter of BT 2. */
        val PULSE = FloatArray(96) { val t = (it - 32) / 32.0 - 0.5; val k = PI * sqrt(2 / ln(2.0)) * 2; (0.5 * (erf(k * (t + 0.5)) - erf(k * (t - 0.5)))).toFloat() }

        /** Abramowitz and Stegun 7.1.26. */
        private fun erf(x: Double): Double {
            val t = 1 / (1 + 0.3275911 * abs(x))
            val y = 1 - t * (0.254829592 + t * (-0.284496736 + t * (1.421413741 + t * (-1.453152027 + t * 1.061405429)))) * exp(-x * x)
            return if (x < 0) -y else y
        }

        /** The logarithm of the modified Bessel function I0 (Abramowitz and Stegun 9.8.1 and 9.8.2). */
        private fun lnI0(x: Float): Float {
            if (x < 3.75f) {
                val u = (x / 3.75f) * (x / 3.75f)
                return ln(1f + u * (3.5156229f + u * (3.0899424f + u * (1.2067492f + u * (0.2659732f + u * (0.0360768f + u * 0.0045813f))))))
            }
            val t = 3.75f / x
            return x - 0.5f * ln(x) + ln(0.39894228f + t * (0.01328592f + t * (0.00225319f + t * (-0.00157565f + t * (0.00916281f +
                t * (-0.02057706f + t * (0.02635537f + t * (-0.01647633f + t * 0.00392377f))))))))
        }
    }
}
