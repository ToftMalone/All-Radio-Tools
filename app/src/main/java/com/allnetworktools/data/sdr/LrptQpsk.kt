// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Kristijonas Adomaitis and OnAir contributors
// The Meteor acquisition fixes are adapted from OnAir SDR (https://on-air.dev) for All Radio Tools, 2026.

package com.allnetworktools.data.sdr

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt

/** Root-raised-cosine impulse response [span] symbols long, [sps] samples per symbol, unit energy. */
fun rootRaisedCosine(alpha: Double, sps: Int, span: Int): FloatArray {
    val n = span * sps + 1
    val h = DoubleArray(n) { i ->
        val t = (i - (n - 1) / 2.0) / sps
        when {
            abs(t) < 1e-9 -> 1 + alpha * (4 / PI - 1)
            abs(abs(t) - 1 / (4 * alpha)) < 1e-9 ->
                alpha / sqrt(2.0) * ((1 + 2 / PI) * sin(PI / (4 * alpha)) + (1 - 2 / PI) * cos(PI / (4 * alpha)))
            else -> (sin(PI * t * (1 - alpha)) + 4 * alpha * t * cos(PI * t * (1 + alpha))) / (PI * t * (1 - (4 * alpha * t) * (4 * alpha * t)))
        }
    }
    val norm = sqrt(h.sumOf { it * it })
    return FloatArray(n) { (h[it] / norm).toFloat() }
}

/**
 * QPSK or offset QPSK ([offsetQ]) demodulator for the 72 ksymbol/s Meteor-M LRPT downlink, complex baseband at an
 * integer number of samples per symbol (4 at 288 kS/s). The original Meteor-M2 sent QPSK; M2-2 and later send OQPSK,
 * whose Q branch lags I by half a symbol: I is read at the symbol centre and Q half a symbol later, each after the
 * carrier phase is taken off, and Gardner's timing error is taken on each branch at its own instants.
 *
 * Acquisition: the matched-filtered signal is raised to the fourth power, which removes the modulation and leaves a line
 * at four times the carrier offset; an FFT locates it, only where Doppler and the clock error can put the satellite. A weak
 * line is looked for in the mean of up to four blocks, against thresholds that keep the false alarms as rare as on one
 * (after OnAir's Meteor receiver). A tone gives that line too: up to three lines are tried in turn, and one whose decisions
 * barely change is dropped. Tracking: the offset is removed, a Gardner detector with cubic interpolation recovers the symbol
 * clock and a decision-directed Costas loop the carrier phase; both narrow once pulled in. The offset is taken off
 * before the matched filter, which then sees the spectrum centred. The four-fold phase
 * ambiguity is left to the frame synchroniser. The lock is judged by the fourth-power coherence of the symbols, which
 * stays well above noise down to the 2 to 3 dB where the code still decodes (their spread does not: at 3 dB it is that of
 * noise).
 *
 * Output: soft values of the I and Q components, −127…127 (about ±70 for a clean symbol), one pair per symbol.
 */
class QpskDemodulator(
    private val sampleRate: Double = 288_000.0,
    symbolRate: Double = 72_000.0,
    private val kp: Double = KP,
    private val ki: Double = KI,
    private val alpha: Float = ALPHA,
    private val offsetQ: Boolean = false,
    private val onSymbol: (Int, Int) -> Unit,
) {
    private val sps = sampleRate / symbolRate
    private val symbolBin = (symbolRate / sampleRate * ACQ_N).toInt()
    private val rrc = rootRaisedCosine(0.6, sps.toInt(), 8)
    private val taps = rrc.size

    // Matched filter: doubled history so a window is contiguous.
    private val hRe = FloatArray(2 * taps)
    private val hIm = FloatArray(2 * taps)
    private var hPos = 0

    // Acquisition.
    private val acqN = ACQ_N
    private val pw = FloatArray(ACQ_N)
    private val candidates = DoubleArray(MAX_CANDIDATES)
    private var nCand = 0
    private var candIdx = 0
    private val acqRe = FloatArray(acqN)
    private val acqIm = FloatArray(acqN)
    private var acqFill = 0
    private val fft = Fft(acqN)
    private val fr = FloatArray(acqN)
    private val fi = FloatArray(acqN)
    private val window = FloatArray(acqN) { (0.5 - 0.5 * cos(2 * PI * it / (acqN - 1))).toFloat() }
    // The fourth-power spectra of the last blocks searched (a sliding window: a search every block).
    private val pwRing = Array(LINE_THRESHOLDS.size) { FloatArray(ACQ_N) }
    private var ringPos = 0
    private var accN = 0

    var tracking = false
        private set

    /** Carrier offset found by the acquisition, Hz. */
    var cfoHz = 0.0
        private set

    /** Ratio of the fourth-power line to the average of the spectrum at the last acquisition attempt. */
    var lineRatio = 0.0
        private set

    /** Signal-to-noise ratio of the symbols, dB, from their distance to the nearest constellation point. */
    var snrDb = 0.0
        private set

    var symbols = 0L
        private set

    // Unmodulated carriers: the decisions of a tone barely change from one symbol to the next.
    private var repeat = 0.25
    private var prevQuad = -1

    /** A QPSK signal followed for long enough, its symbols coherent: not noise, not a tone. */
    val confirmed: Boolean get() = tracking && symbols > CONFIRM_SYMBOLS && lockSlow > CONFIRM_COHERENCE && repeat < 0.35

    // Carrier removal (NCO) and the Costas loop.
    private var ncoPhase = 0.0
    private var ncoInc = 0.0
    private var theta = 0.0
    private var freq = 0.0

    // Symbol clock.
    private val ring = 16
    private val rRe = FloatArray(ring)
    private val rIm = FloatArray(ring)
    private var n = 0L // samples seen since tracking started
    private var strobe = 0.0
    private var integ = 0.0
    private var prevRe = 0f
    private var prevIm = 0f
    private var power = 1.0
    private var bad = 0
    // Moments of the symbols: |z|², |z|⁴ and -Re z⁴, which a locked QPSK signal keeps positive whatever its quarter turn.
    private var m2 = 1.0
    private var m4 = 2.0
    private var c4 = 0.0
    private var c4Slow = 0.0
    private var m4Slow = 2.0
    private var lockSlow = 0.0
    private var alphaNow = alpha.toDouble()
    private var betaNow = BETA
    private var kpNow = kp
    private var kiNow = ki

    /** Ratio of the symbol-rate line of |x|² to the average of its spectrum at the last acquisition attempt (shown only). */
    var symbolLineRatio = 0.0
        private set

    /** Forgets the current signal and looks for a new one. */
    fun restart() = reset()

    private fun reset() {
        tracking = false; acqFill = 0; hRe.fill(0f); hIm.fill(0f); accN = 0
    }

    fun feed(re: FloatArray, im: FloatArray, count: Int) {
        for (i in 0 until count) {
            var xr = re[i]
            var xi = im[i]
            if (tracking) {
                // The carrier offset off before the matched filter: off by 10 kHz (a seventh of the symbol rate), the
                // filter would cut one edge of the spectrum and let noise in at the other, some 3 dB lost.
                val c = cos(ncoPhase).toFloat()
                val s = sin(ncoPhase).toFloat()
                ncoPhase -= ncoInc
                if (ncoPhase < -PI) ncoPhase += 2 * PI else if (ncoPhase > PI) ncoPhase -= 2 * PI
                val r = xr * c - xi * s
                xi = xr * s + xi * c
                xr = r
            }
            // Matched filter.
            hRe[hPos] = xr; hRe[hPos + taps] = xr
            hIm[hPos] = xi; hIm[hPos + taps] = xi
            hPos++
            if (hPos == taps) hPos = 0
            var yr = 0f
            var yi = 0f
            for (k in 0 until taps) { yr += rrc[k] * hRe[hPos + k]; yi += rrc[k] * hIm[hPos + k] }
            if (!tracking) {
                acqRe[acqFill] = yr; acqIm[acqFill] = yi
                if (++acqFill == acqN) { acquire(); acqFill = 0 }
            } else {
                track(yr, yi)
            }
        }
    }

    private fun acquire() {
        for (k in 0 until acqN) {
            val m = sqrt(acqRe[k] * acqRe[k] + acqIm[k] * acqIm[k]) + 1e-12f
            val a = acqRe[k] / m
            val b = acqIm[k] / m
            val a2 = a * a - b * b
            val b2 = 2 * a * b
            fr[k] = (a2 * a2 - b2 * b2) * window[k]
            fi[k] = (2 * a2 * b2) * window[k]
        }
        fft.forward(fr, fi)
        // The mean of the last blocks: a weak line stands out of a smoother floor.
        val slot = pwRing[ringPos]
        for (k in 0 until acqN) slot[k] = fr[k] * fr[k] + fi[k] * fi[k]
        ringPos = (ringPos + 1) % pwRing.size
        accN = minOf(accN + 1, pwRing.size)
        var sum = 0.0
        for (k in 0 until acqN) {
            var p = 0f
            for (j in 0 until accN) p += pwRing[(ringPos - 1 - j + pwRing.size) % pwRing.size][k]
            pw[k] = p / accN
            sum += pw[k]
        }
        val avg = (sum / acqN).toFloat()
        val threshold = LINE_THRESHOLDS[accN - 1]
        // Only offsets the satellite can have (Doppler and the HackRF clock): a birdie elsewhere in the band is ignored.
        val maxBin = (4 * MAX_CFO_HZ / sampleRate * acqN).toInt()
        nCand = 0
        var bestRatio = 0.0
        val taken = IntArray(MAX_CANDIDATES)
        repeat(MAX_CANDIDATES) {
            var best = -1
            var bestP = 0f
            for (s in -maxBin..maxBin) {
                val k = Math.floorMod(s, acqN)
                if (pw[k] <= bestP) continue
                if ((0 until nCand).any { c -> abs(Math.floorMod(k - taken[c] + acqN / 2, acqN) - acqN / 2) < 16 }) continue
                if (pw[k] < pw[Math.floorMod(k - 1, acqN)] || pw[k] < pw[Math.floorMod(k + 1, acqN)]) continue
                best = k; bestP = pw[k]
            }
            if (best < 0) return@repeat
            // Against the floor around the line: the fourth power of filtered noise is not flat, it bulges where the line
            // is looked for, so the spectrum's mean would make it look stronger than it is.
            var local = 0.0
            var nl = 0
            for (j in 8..64) { local += pw[Math.floorMod(best - j, acqN)] + pw[Math.floorMod(best + j, acqN)]; nl += 2 }
            val ratio = bestP / (local / nl).coerceAtLeast(avg * 1e-3)
            if (nCand == 0) bestRatio = ratio
            if (ratio < threshold) return@repeat
            // Parabolic interpolation of the peak position.
            fun lp(k: Int) = Math.log(pw[Math.floorMod(k, acqN)].toDouble() + 1e-30)
            val a = lp(best - 1)
            val b = lp(best)
            val c = lp(best + 1)
            val d = a - 2 * b + c
            val delta = if (abs(d) > 1e-12) (0.5 * (a - c) / d).coerceIn(-0.5, 0.5) else 0.0
            var bin = best + delta
            if (bin >= acqN / 2) bin -= acqN
            taken[nCand] = best
            candidates[nCand++] = bin * sampleRate / acqN / 4
        }
        lineRatio = bestRatio
        // For the display: |x|² carries a line at the symbol rate (raised-cosine pulses) when a modulated signal is there.
        var mean = 0f
        for (k in 0 until acqN) { val m = acqRe[k] * acqRe[k] + acqIm[k] * acqIm[k]; fr[k] = m; mean += m }
        mean /= acqN
        for (k in 0 until acqN) { fr[k] = (fr[k] - mean) * window[k]; fi[k] = 0f }
        fft.forward(fr, fi)
        var line = 0f
        var sAvg = 0.0
        for (k in 1 until acqN / 2) {
            val p = fr[k] * fr[k] + fi[k] * fi[k]
            sAvg += p
            if (abs(k - symbolBin) <= 3 && p > line) line = p
        }
        symbolLineRatio = line / (sAvg / (acqN / 2 - 1))
        if (nCand == 0) return
        accN = 0
        candIdx = 0
        cfoHz = candidates[0]
        startTracking()
    }

    /** The line followed was not the satellite (a tone, or noise): try the next one, else search again. */
    private fun nextCandidate() {
        if (++candIdx < nCand) { cfoHz = candidates[candIdx]; startTracking() } else reset()
    }

    private fun startTracking() {
        tracking = true
        repeat = 0.25; prevQuad = -1
        ncoPhase = 0.0
        ncoInc = 2 * PI * cfoHz / sampleRate
        theta = 0.0; freq = 0.0; integ = 0.0
        n = 0; strobe = 4.0; symbols = 0
        prevRe = 0f; prevIm = 0f
        power = 1.0; bad = 0
        m2 = 1.0; m4 = 2.0; c4 = 0.0; c4Slow = 0.0; m4Slow = 2.0; lockSlow = 0.0
        alphaNow = alpha.toDouble(); betaNow = BETA; kpNow = kp; kiNow = ki
        rRe.fill(0f); rIm.fill(0f)
    }

    private fun interp(t: Double, re: FloatArray, im: FloatArray, out: FloatArray) {
        val i = Math.floor(t).toLong()
        val mu = (t - i).toFloat()
        val w0 = -mu * (mu - 1) * (mu - 2) / 6
        val w1 = (mu + 1) * (mu - 1) * (mu - 2) / 2
        val w2 = -(mu + 1) * mu * (mu - 2) / 2
        val w3 = (mu + 1) * mu * (mu - 1) / 6
        val a = ((i - 1) and (ring - 1).toLong()).toInt()
        val b = (i and (ring - 1).toLong()).toInt()
        val c = ((i + 1) and (ring - 1).toLong()).toInt()
        val d = ((i + 2) and (ring - 1).toLong()).toInt()
        out[0] = w0 * re[a] + w1 * re[b] + w2 * re[c] + w3 * re[d]
        out[1] = w0 * im[a] + w1 * im[b] + w2 * im[c] + w3 * im[d]
    }

    private val tmp = FloatArray(2)
    private val mid = FloatArray(2)
    private val late = FloatArray(2)

    private fun track(xr: Float, xi: Float) {
        val slot = (n and (ring - 1).toLong()).toInt()
        rRe[slot] = xr; rIm[slot] = xi
        n++
        val ahead = if (offsetQ) sps / 2 else 0.0
        while (strobe + ahead + 2 <= n - 1) {
            interp(strobe, rRe, rIm, tmp)
            interp(strobe - sps / 2, rRe, rIm, mid)
            val gain = (1 / sqrt(power + 1e-12)).toFloat()
            val cr = cos(theta).toFloat()
            val sn = sin(theta).toFloat()
            val pr: Float
            val pi: Float
            val e: Float
            if (!offsetQ) {
                val symRe = tmp[0] * gain
                val symIm = tmp[1] * gain
                val midRe = mid[0] * gain
                val midIm = mid[1] * gain
                // Gardner timing error: positive when the strobe is late.
                e = (symRe - prevRe) * midRe + (symIm - prevIm) * midIm
                prevRe = symRe; prevIm = symIm
                pr = symRe * cr + symIm * sn
                pi = -symRe * sn + symIm * cr
            } else {
                // The carrier phase off first: then I is real at the strobe, Q imaginary half a symbol later, and each
                // branch crosses zero where the other one is read.
                interp(strobe + sps / 2, rRe, rIm, late)
                pr = (tmp[0] * cr + tmp[1] * sn) * gain
                pi = (-late[0] * sn + late[1] * cr) * gain
                val iMid = (mid[0] * cr + mid[1] * sn) * gain
                val qMid = (-tmp[0] * sn + tmp[1] * cr) * gain
                e = (pr - prevRe) * iMid + (pi - prevIm) * qMid
                prevRe = pr; prevIm = pi
            }
            if (!e.isFinite()) { reset(); return }
            integ = (integ + kiNow * e).coerceIn(-0.1 * sps, 0.1 * sps)
            // The symbol period can wander a little, never collapse: that would stall the loop.
            strobe += (sps - (kpNow * e + integ)).coerceIn(0.5 * sps, 1.5 * sps)
            // Costas carrier loop.
            val err = (pr * SURE).coerceIn(-1f, 1f) * pi - (pi * SURE).coerceIn(-1f, 1f) * pr
            freq += betaNow * err
            theta += freq + alphaNow * err
            if (theta > PI) theta -= 2 * PI else if (theta < -PI) theta += 2 * PI
            // Pulled in: both loops narrow, so that at 2 to 3 dB the noise no longer walks them off.
            if (symbols == NARROW_SYMBOLS) { alphaNow = NARROW_ALPHA; kpNow = kp * 0.25; kiNow = ki * 0.0625 }
            // The Doppler moves the carrier by kilohertz over a pass: what the loop has followed goes to the oscillator before
            // the matched filter, which so stays centred on the signal.
            if (symbols > NARROW_SYMBOLS && symbols % 1000 == 999L) { ncoInc += freq / sps; freq = 0.0; cfoHz = ncoInc * sampleRate / (2 * PI) }
            // Amplitude and quality.
            val mag2 = (tmp[0] * tmp[0] + tmp[1] * tmp[1]).toDouble()
            power += (mag2 - power) * (if (symbols < 300) 0.05 else 0.002)
            val zr = pr.toDouble()
            val zi = pi.toDouble()
            val z2 = zr * zr + zi * zi
            val a2 = zr * zr - zi * zi
            val b2 = 2 * zr * zi
            val w = if (symbols < 300) 0.05 else 0.002
            m2 += (z2 - m2) * w
            m4 += (z2 * z2 - m4) * w
            c4 += (-(a2 * a2 - b2 * b2) - c4) * w
            c4Slow += (-(a2 * a2 - b2 * b2) - c4Slow) * 2e-4
            m4Slow += (z2 * z2 - m4Slow) * 2e-4
            lockSlow = c4Slow / m4Slow.coerceAtLeast(1e-9)
            // The signal and noise powers from the second and fourth moments (M2M4, constant-envelope symbols).
            val sig = sqrt((2 * m2 * m2 - m4).coerceAtLeast(1e-9))
            snrDb = 10 * log10(sig / (m2 - sig).coerceAtLeast(sig * 1e-3))
            symbols++
            onSymbol((pr * SOFT_SCALE).toInt().coerceIn(-127, 127), (pi * SOFT_SCALE).toInt().coerceIn(-127, 127))
            // Lost the signal (or a false acquisition): start over.
            val quad = (if (pr > 0) 2 else 0) + (if (pi > 0) 1 else 0)
            repeat += ((if (quad == prevQuad) 1.0 else 0.0) - repeat) * 0.002
            prevQuad = quad
            // Random data repeats a decision a quarter of the time, a tone nearly always.
            if (symbols > TONE_CHECK_SYMBOLS && repeat > 0.45) { nextCandidate(); return }
            // Noise (or a carrier lost) leaves no coherence; a signal still decodable keeps about a quarter of it or more.
            if (symbols > 8000) { if (lockSlow < LOST_COHERENCE) bad++ else bad = 0; if (bad > 20_000) { nextCandidate(); return } }
        }
    }

    companion object {
        private const val ACQ_N = 32768
        /**
         * The fourth-power line over the mean of the spectrum, for the mean of 1, 2, 3 and 4 blocks: each gives a noise bin
         * the same small chance (2e-9) to pass as one block at 20 (a chi-square tail with 2 n degrees of freedom).
         */
        private val LINE_THRESHOLDS = doubleArrayOf(20.0, 11.6, 8.65, 7.1)
        private const val MAX_CANDIDATES = 3
        private const val MAX_CFO_HZ = 15_000.0
        private const val TONE_CHECK_SYMBOLS = 3000L
        private const val CONFIRM_SYMBOLS = 8000L
        /** Fourth-power coherence: 0.26 for a signal at 2.5 dB, about 0.015 at most for noise after its slow average. */
        private const val LOST_COHERENCE = 0.07
        private const val CONFIRM_COHERENCE = 0.12
        private const val NARROW_SYMBOLS = 6000L
        /**
         * The carrier loop once pulled in, and its frequency part from the very start: the search already gives the carrier
         * within a few hertz, and a faster one walked hundreds of hertz away in the noise of a signal coming back from a fade,
         * then followed nothing for seconds.
         */
        private const val NARROW_ALPHA = 0.0076
        private const val BETA = 4.0e-5
        /** A branch counts in the phase error by how sure its sign is, in full from half a symbol's size. */
        private const val SURE = 2f
        private const val KP = 0.02
        private const val KI = 2e-5
        private const val ALPHA = 0.04f
        private const val SOFT_SCALE = 100f
    }
}

/**
 * Narrowband interference inside the passband (a carrier, a spur, a pager) taken out before the demodulator: the averaged
 * spectrum is searched for lines standing well over its local median (the satellite's own spectrum is smooth, with no
 * lines), and each is estimated coherently (brought to zero, a one-pole low-pass, back up) and subtracted; the estimate
 * follows the line's amplitude and phase, the search its frequency. The spectrum is taken before the cancelling, so a
 * line taken out keeps being seen. Ported from OnAir's Meteor receiver (core/src/meteor/meteor_rx.cpp, GPL-3.0-or-later).
 */
class ToneCanceller {
    private class Tone(var w: Double) {
        var oscR = 1.0
        var oscI = 0.0
        var stepR = cos(w)
        var stepI = sin(w)
        var cR = 0.0
        var cI = 0.0
        var miss = 0
        fun set(ww: Double) { w = ww; stepR = cos(ww); stepI = sin(ww) }
    }

    private val tones = ArrayList<Tone>()
    private val fft = Fft(N)
    private val bRe = FloatArray(N)
    private val bIm = FloatArray(N)
    private val psd = DoubleArray(N)
    private val window = FloatArray(N) { (0.5 - 0.5 * cos(2 * PI * it / N)).toFloat() }
    private var fill = 0
    private var blocks = 0
    private var since = 0

    /** The first look at the spectrum is done: before it, nothing is known to be clean. */
    var ready = false
        private set

    /** Lines being taken out. */
    val count: Int get() = tones.size

    fun reset() { tones.clear(); fill = 0; blocks = 0; ready = false; psd.fill(0.0) }

    /** Looks at [re] and [im] (before any line is taken out): the lines are searched every 8 blocks. */
    fun look(re: FloatArray, im: FloatArray, n: Int) {
        for (i in 0 until n) {
            bRe[fill] = re[i] * window[fill]
            bIm[fill] = im[i] * window[fill]
            if (++fill == N) {
                fill = 0
                fft.forward(bRe, bIm)
                for (k in 0 until N) psd[k] += (bRe[k] * bRe[k] + bIm[k] * bIm[k]).toDouble()
                if (++blocks == BLOCKS) { blocks = 0; analyse(); psd.fill(0.0); ready = true }
            }
        }
    }

    /** Takes the lines found out of [re] and [im], in place. */
    fun cancel(re: FloatArray, im: FloatArray, n: Int) {
        if (tones.isEmpty()) return
        for (i in 0 until n) {
            var vr = re[i].toDouble()
            var vi = im[i].toDouble()
            val renorm = (++since and 1023) == 0
            for (t in tones) {
                // The line's complex amplitude: the sample brought down by the line's phase, low-passed.
                val dr = vr * t.oscR + vi * t.oscI
                val di = vi * t.oscR - vr * t.oscI
                t.cR += BW * (dr - t.cR)
                t.cI += BW * (di - t.cI)
                vr -= t.cR * t.oscR - t.cI * t.oscI
                vi -= t.cR * t.oscI + t.cI * t.oscR
                val nr = t.oscR * t.stepR - t.oscI * t.stepI
                t.oscI = t.oscR * t.stepI + t.oscI * t.stepR
                t.oscR = nr
                if (renorm) { val g = 1 / sqrt(t.oscR * t.oscR + t.oscI * t.oscI); t.oscR *= g; t.oscI *= g }
            }
            re[i] = vr.toFloat()
            im[i] = vi.toFloat()
        }
    }

    private fun analyse() {
        val bin = 2 * PI / N
        // Only bins far over the spectrum's overall median are looked at closely: their local median is costly.
        val sorted = psd.copyOf().also { it.sort() }
        val floor = sorted[N / 2]
        val seen = BooleanArray(tones.size + MAX_TONES)
        val win = DoubleArray(2 * W + 1)
        for (k in 0 until N) {
            val f = if (k < N / 2) k else k - N
            if (abs(f) > (0.45 * N).toInt()) continue
            val pk = psd[k]
            val pl = psd[(k + N - 1) % N]
            val pr = psd[(k + 1) % N]
            if (pk < RATIO * floor || pk < pl || pk < pr) continue
            for (j in -W..W) win[j + W] = psd[(k + j + N) % N]
            win.sort()
            val local = win[W]
            if (local <= 0 || pk < RATIO * local) continue
            val a = ln(pl + 1e-30)
            val b = ln(pk)
            val d = ln(pr + 1e-30)
            val den = a - 2 * b + d
            val w = (f + if (den < 0) (0.5 * (a - d) / den).coerceIn(-0.5, 0.5) else 0.0) * bin
            val hit = tones.indexOfFirst { abs(it.w - w) < 3 * bin }
            if (hit >= 0) { tones[hit].set(w); tones[hit].miss = 0; seen[hit] = true }
            else if (tones.size < MAX_TONES) { tones += Tone(w); seen[tones.size - 1] = true }
        }
        for (i in tones.indices.reversed()) if (!seen[i] && ++tones[i].miss > 4) tones.removeAt(i)
    }

    companion object {
        private const val N = 4096
        private const val BLOCKS = 8
        /** Samples looked at before the first search: what comes meanwhile is kept by the caller. */
        const val FIRST_LOOK = N * BLOCKS
        private const val MAX_TONES = 4
        private const val W = 32
        /** A line this far over the local median of the averaged spectrum (20 dB) is taken out. */
        private const val RATIO = 100.0
        /** One-pole bandwidth of a line's estimate, cycles per sample: about 0.2 % of the band lost per line. */
        private const val BW = 0.002
    }
}
