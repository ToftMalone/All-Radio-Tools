package com.allnetworktools.data.sdr

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * DAB transmission mode I demodulator, 2.048 MS/s complex samples in, soft bits of each frame out.
 *
 * - The null symbol (a 1.3 ms gap in the signal) finds the frame.
 * - The phase reference symbol that follows gives the frequency error in whole kHz (its carriers' phase steps
 *   correlated with the known ones) and the timing to the sample (the channel's impulse response, its peak).
 * - The cyclic prefix of every symbol gives the fraction of a kHz, and the drift of the frame start from frame to frame
 *   the radio's sample clock error, which is followed within the frame so far carriers stay in phase.
 * - Each carrier's phase step from one symbol to the next carries two bits (π/4-DQPSK); the frequency interleaving
 *   is undone and the bits come out as soft values, positive for a 0.
 */
class DabOfdm(private val onFrame: (DabFrame) -> Unit) {
    /** Leave out the 72 MSC symbols (scanning, or nothing to play): the FIC alone costs a twentieth of the work. */
    @Volatile var wantMsc = true

    /** Frequency error being corrected, Hz (the radio's tuning error and the transmitter's). */
    var offsetHz = 0.0
        private set
    var locked = false
        private set
    /** How well the last frame's carriers fit the constellation, 0 (noise) to 1. */
    var quality = 0f
        private set
    /** The sample clock's error found so far, parts per million. */
    val clockPpm: Double get() = drift / Dab.FRAME * 1e6

    private val cap = 4 * Dab.FRAME
    private val re = FloatArray(cap)
    private val im = FloatArray(cap)
    private var len = 0
    /** Absolute index of re[0]. */
    private var base = 0L
    private var dcRe = 0f
    private var dcIm = 0f

    /** Where the next frame's phase reference starts (absolute sample index, with a fraction), when locked. */
    private var frameStart = 0.0
    /** Samples the frame grows by against the nominal length, from the sample clock. */
    private var drift = 0.0
    private var misses = 0

    private val fft = Fft(Dab.T_U)
    private val fr = FloatArray(Dab.T_U)
    private val fi = FloatArray(Dab.T_U)
    private val prevRe = FloatArray(Dab.K + 1)
    private val prevIm = FloatArray(Dab.K + 1)
    private val curRe = FloatArray(Dab.K + 1)
    private val curIm = FloatArray(Dab.K + 1)
    private val fic = FloatArray(Dab.FIC_SYMBOLS * Dab.BITS_PER_SYMBOL)
    private val msc = FloatArray((Dab.SYMBOLS - 1 - Dab.FIC_SYMBOLS) * Dab.BITS_PER_SYMBOL)
    private var cpRe = 0.0
    private var cpIm = 0.0
    private var fit = 0.0
    private var fitN = 0

    fun reset() {
        len = 0; locked = false; misses = 0; drift = 0.0
    }

    /** Signed 8-bit I/Q, as the radios hand them over. */
    fun feed(buf: ByteArray, n: Int) {
        var i = 0
        while (i + 1 < n) {
            if (len == cap) compact(force = true)
            val r = buf[i] / 128f
            val q = buf[i + 1] / 128f
            dcRe += (r - dcRe) * 1e-5f
            dcIm += (q - dcIm) * 1e-5f
            re[len] = r - dcRe; im[len] = q - dcIm
            len++
            i += 2
        }
        process()
    }

    /** Complex float samples (tests). */
    fun feed(sRe: FloatArray, sIm: FloatArray, n: Int) {
        var i = 0
        while (i < n) {
            if (len == cap) compact(force = true)
            re[len] = sRe[i]; im[len] = sIm[i]; len++; i++
        }
        process()
    }

    private fun process() {
        while (true) {
            if (!locked) {
                if (!search()) return
            } else {
                // The whole frame and the next phase reference, which says where the next frame starts.
                val need = (frameStart - base).toLong() + Dab.FRAME + Dab.T_S + 256
                if (need > len) return
                demodulateFrame()
            }
        }
    }

    /** Drops what is behind [keepFrom] (absolute index). */
    private fun dropBefore(keepFrom: Long) {
        val k = (keepFrom - base).toInt().coerceIn(0, len)
        if (k == 0) return
        System.arraycopy(re, k, re, 0, len - k)
        System.arraycopy(im, k, im, 0, len - k)
        len -= k
        base += k
    }

    private fun compact(force: Boolean) {
        // Never full while searching or locked, unless samples stopped being used: keep the last two frames.
        if (force) { dropBefore(base + len - 2L * Dab.FRAME); if (locked) { locked = false } }
    }

    // ---- Acquisition ----

    private val block = 32

    /** Looks for a null symbol in what is buffered; on success sets [frameStart] and [locked]. */
    private fun search(): Boolean {
        if (len < Dab.FRAME + 2 * Dab.T_NULL) return false
        val blocks = len / block
        val p = DoubleArray(blocks + 1)
        for (b in 0 until blocks) {
            var s = 0.0
            val o = b * block
            for (j in o until o + block) s += re[j] * re[j] + im[j] * im[j]
            p[b + 1] = p[b] + s
        }
        val mean = p[blocks] / blocks
        if (mean <= 0) { dropBefore(base + len - Dab.T_NULL); return false }
        val w = Dab.T_NULL / block
        // The quietest null-long stretch with a full frame after it.
        var best = -1
        var bestE = Double.MAX_VALUE
        val last = blocks - w - (Dab.T_S * 2) / block
        for (b in 0..last) {
            val e = p[b + w] - p[b]
            if (e < bestE) { bestE = e; best = b }
        }
        // 0.6 of the mean: a null still stands out with the signal 1.8 dB under the noise, below where the FIC decodes
        // (noise alone stays within a few percent of the mean); the phase reference then has the last word.
        if (best < 0 || bestE > 0.6 * mean * w) {
            // No gap that deep: keep a null's length in case one is starting at the end.
            dropBefore(base + len - Dab.T_NULL - Dab.T_S)
            return false
        }
        val prs = base + (best + w).toLong() * block
        if (!acquire(prs.toDouble())) {
            dropBefore(prs + Dab.T_S)
            return false
        }
        return true
    }

    /**
     * Fine-tunes frequency and timing on the phase reference symbol starting near [prs]: the fraction of a kHz from
     * its cyclic prefix, the whole kHz from its carriers, the start from the impulse response. False when it does not
     * look like a DAB phase reference.
     */
    private fun acquire(prs: Double): Boolean {
        val s = (prs - base).toInt()
        if (s < 0 || s + Dab.T_S + 64 > len) return false
        // Cyclic prefix over the middle of the guard (the start is known to some tens of samples).
        var cr = 0.0
        var ci = 0.0
        for (n in s + 64 until s + Dab.T_G - 64) {
            val j = n + Dab.T_U
            cr += re[n] * re[j] + im[n] * im[j]
            ci += im[n] * re[j] - re[n] * im[j]
        }
        // x[n]·conj(x[n+Tu]) turns by −2π·f·Tu/fs: f = −angle·1000/2π.
        val frac = -atan2(ci, cr) * 1000.0 / (2 * PI)
        var f = offsetHz - offsetHz.mod(1000.0).let { if (it > 500) it - 1000 else it } + frac
        // Whole kHz: the steps between neighbouring carriers of the reference, searched ±35 kHz around.
        spectrum(s + Dab.T_G - BACKOFF, f)
        var bestShift = 0
        var bestMag = 0.0
        var total = 0.0
        for (shift in -35..35) {
            var ar = 0.0
            var ai = 0.0
            for (k in -767..768) {
                if (k == 0 || k == 1) continue
                val b1 = Math.floorMod(k + shift, Dab.T_U)
                val b0 = Math.floorMod(k - 1 + shift, Dab.T_U)
                // D = Y[k]·conj(Y[k−1]); reference R = P[k]·conj(P[k−1]); accumulate D·conj(R).
                val dr = fr[b1] * fr[b0] + fi[b1] * fi[b0]
                val di = fi[b1] * fr[b0] - fr[b1] * fi[b0]
                val pr = Dab.PRS_RE[k + 768] * Dab.PRS_RE[k + 767] + Dab.PRS_IM[k + 768] * Dab.PRS_IM[k + 767]
                val pi = Dab.PRS_IM[k + 768] * Dab.PRS_RE[k + 767] - Dab.PRS_RE[k + 768] * Dab.PRS_IM[k + 767]
                ar += dr * pr + di * pi
                ai += di * pr - dr * pi
            }
            val m = hypot(ar, ai)
            total += m
            if (m > bestMag) { bestMag = m; bestShift = shift }
        }
        // A real reference stands well clear of the other 70 shifts.
        if (bestMag < 6 * total / 71) return false
        f += bestShift * 1000.0
        offsetHz = f
        // Timing from the impulse response.
        val t = impulsePeak(s, f) ?: return false
        frameStart = prs + t
        locked = true
        misses = 0
        drift = 0.0
        return true
    }

    /** Back-off of the FFT window into the guard interval, so a late estimate or an echo does not reach the next symbol. */
    private val BACKOFF = 48

    /** FFT of [Dab.T_U] samples from buffer index [start] with [f] Hz taken off. */
    private fun spectrum(start: Int, f: Double) {
        val abs = base + start
        val w = -2 * PI * f / Dab.SAMPLE_RATE
        val ph = (w * abs).mod(2 * PI)
        var cr = cos(ph).toFloat()
        var ci = sin(ph).toFloat()
        val sr = cos(w).toFloat()
        val si = sin(w).toFloat()
        for (n in 0 until Dab.T_U) {
            val x = re[start + n]
            val y = im[start + n]
            fr[n] = x * cr - y * ci
            fi[n] = x * ci + y * cr
            val t = cr * sr - ci * si
            ci = cr * si + ci * sr
            cr = t
            if (n and 255 == 255) { val g = 1f / sqrt(cr * cr + ci * ci); cr *= g; ci *= g }
        }
        fft.forward(fr, fi)
    }

    /**
     * The offset (samples) from the assumed start [s] of the phase reference to its real start, from the peak of
     * Y·conj(P) brought back to the time domain; null when there is no clear peak.
     */
    private fun impulsePeak(s: Int, f: Double): Double? {
        spectrum(s + Dab.T_G - BACKOFF, f)
        val hr = FloatArray(Dab.T_U)
        val hi = FloatArray(Dab.T_U)
        for (k in -768..768) {
            if (k == 0) continue
            val b = Math.floorMod(k, Dab.T_U)
            val pr = Dab.PRS_RE[k + 768]
            val pi = Dab.PRS_IM[k + 768]
            // conj(Y·conj(P)) for the inverse transform through the forward one.
            hr[b] = fr[b] * pr + fi[b] * pi
            hi[b] = -(fi[b] * pr - fr[b] * pi)
        }
        fft.forward(hr, hi)
        var best = 0
        var bestP = 0f
        var sum = 0.0
        for (n in 0 until Dab.T_U) {
            val p = hr[n] * hr[n] + hi[n] * hi[n]
            sum += p
            if (p > bestP) { bestP = p; best = n }
        }
        if (bestP < 20 * sum / Dab.T_U) return null
        // In a single-frequency network a nearer transmitter can come in weaker and earlier than the strongest: the
        // window goes on the earliest path within 10 dB, so that every later echo falls inside the guard interval.
        var first = best
        for (back in 5..450) {
            val n = Math.floorMod(best - back, Dab.T_U)
            if (hr[n] * hr[n] + hi[n] * hi[n] >= 0.1f * bestP) first = n
        }
        if (first != best) {
            val e = if (first >= Dab.T_U / 2) first - Dab.T_U else first
            return e.toDouble() - BACKOFF
        }
        // The window started δ = −peak samples from the useful part; the guard ends at s + T_G.
        val peak = if (best >= Dab.T_U / 2) best - Dab.T_U else best
        // Parabolic interpolation for a fraction of a sample.
        val pm = hr[Math.floorMod(best - 1, Dab.T_U)].let { it * it } + hi[Math.floorMod(best - 1, Dab.T_U)].let { it * it }
        val pp = hr[(best + 1) % Dab.T_U].let { it * it } + hi[(best + 1) % Dab.T_U].let { it * it }
        val den = pm - 2 * bestP + pp
        val frac = if (den < 0) 0.5 * (pm - pp) / den else 0.0
        // Window at s + T_G − BACKOFF; peak at −δ = (s + T_G) − window start + (true start − s) = BACKOFF + error.
        return peak + frac - BACKOFF
    }

    // ---- Tracking ----

    private fun demodulateFrame() {
        val f = offsetHz
        val scale = 1.0 + drift / Dab.FRAME
        cpRe = 0.0; cpIm = 0.0; fit = 0.0; fitN = 0
        val symbols = if (wantMsc) Dab.SYMBOLS else 1 + Dab.FIC_SYMBOLS
        for (l in 0 until symbols) {
            val start = frameStart + l * Dab.T_S * scale
            val win = start + Dab.T_G - BACKOFF
            val si = floor(win).toLong()
            val fracPos = win - si
            val idx = (si - base).toInt()
            spectrum(idx, f)
            cyclicPrefix((floor(start) - base).toInt())
            // Undo the fraction of a sample the window was rounded by: a phase ramp across the carriers.
            val step = 2 * PI * fracPos / Dab.T_U
            var c = cos(-768 * step).toFloat()
            var sn = sin(-768 * step).toFloat()
            val dc = cos(step).toFloat()
            val ds = sin(step).toFloat()
            for (k in -768..768) {
                if (k != 0) {
                    val b = if (k < 0) k + Dab.T_U else k
                    curRe[k + 768] = fr[b] * c - fi[b] * sn
                    curIm[k + 768] = fr[b] * sn + fi[b] * c
                } else { curRe[768] = 0f; curIm[768] = 0f }
                val t = c * dc - sn * ds
                sn = c * ds + sn * dc
                c = t
            }
            if (l > 0) bits(l)
            System.arraycopy(curRe, 0, prevRe, 0, Dab.K + 1)
            System.arraycopy(curIm, 0, prevIm, 0, Dab.K + 1)
        }
        quality = if (fitN > 0) (fit / fitN).toFloat().coerceIn(0f, 1f) else 0f
        onFrame(DabFrame(fic, if (wantMsc) msc else null, quality))
        // Frequency: the cyclic prefixes (of the samples as received) give the offset within a kHz; the difference from
        // the one corrected, a small step at a time.
        val seen = -atan2(cpIm, cpRe) * 1000.0 / (2 * PI)
        val res = (seen - offsetHz).mod(1000.0).let { if (it > 500) it - 1000 else it }
        offsetHz += 0.4 * res
        // Timing: check on the next phase reference where the frame really starts.
        val next = frameStart + Dab.FRAME * scale
        val s = (floor(next) - base).toInt()
        if (s + Dab.T_S + 64 > len) {
            // Not buffered yet: carry on with the prediction.
            frameStart = next
        } else {
            val t = impulsePeak(s, offsetHz) ?: Double.NaN
            if (t.isNaN() || abs(t) > 200) {
                if (++misses >= 4) { locked = false; dropBefore(base + s); return }
                frameStart = next
            } else {
                misses = 0
                val err = t - (next - floor(next))
                frameStart = next + err
                drift += 0.15 * err
                drift = drift.coerceIn(-40.0, 40.0)
            }
        }
        dropBefore(floor(frameStart).toLong() - Dab.T_NULL - 256)
    }

    private fun cyclicPrefix(s: Int) {
        if (s < 0) return
        var cr = 0.0
        var ci = 0.0
        for (n in s + 32 until s + Dab.T_G - 32) {
            val j = n + Dab.T_U
            cr += re[n] * re[j] + im[n] * im[j]
            ci += im[n] * re[j] - re[n] * im[j]
        }
        cpRe += cr; cpIm += ci
    }

    /** Differential demodulation of symbol [l] (1-based after the reference) and frequency de-interleaving. */
    private fun bits(l: Int) {
        val out: FloatArray
        val off: Int
        if (l <= Dab.FIC_SYMBOLS) { out = fic; off = (l - 1) * Dab.BITS_PER_SYMBOL } else { out = msc; off = (l - 1 - Dab.FIC_SYMBOLS) * Dab.BITS_PER_SYMBOL }
        var mag = 0.0
        for (n in 0 until Dab.K) {
            val k = Dab.CARRIER_OF[n] + 768
            val dr = curRe[k] * prevRe[k] + curIm[k] * prevIm[k]
            val di = curIm[k] * prevRe[k] - curRe[k] * prevIm[k]
            mag += abs(dr) + abs(di)
        }
        val norm = if (mag > 0) (2.0 * Dab.K / mag).toFloat() else 0f
        var q4r = 0.0
        var q4i = 0.0
        for (n in 0 until Dab.K) {
            val k = Dab.CARRIER_OF[n] + 768
            val dr = curRe[k] * prevRe[k] + curIm[k] * prevIm[k]
            val di = curIm[k] * prevRe[k] - curRe[k] * prevIm[k]
            out[off + n] = (dr * norm).coerceIn(-SOFT_MAX, SOFT_MAX)
            out[off + Dab.K + n] = (di * norm).coerceIn(-SOFT_MAX, SOFT_MAX)
            // Fourth power: every point of the constellation lands on −1.
            val m = hypot(dr, di)
            if (m > 0) {
                val ur = dr / m
                val ui = di / m
                val r2 = ur * ur - ui * ui
                val i2 = 2 * ur * ui
                q4r += r2 * r2 - i2 * i2
                q4i += 2 * r2 * i2
            }
        }
        fit += -q4r / Dab.K
        fitN++
    }

    companion object {
        private const val SOFT_MAX = 4f
    }
}

/** One frame's soft bits: the FIC (3 symbols) and, when asked for, the MSC (72 symbols, four CIFs). */
class DabFrame(val fic: FloatArray, val msc: FloatArray?, val quality: Float)
