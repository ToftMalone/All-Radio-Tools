// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Kristijonas Adomaitis and OnAir contributors
// Ported to Kotlin from OnAir SDR (https://on-air.dev) and changed for All Radio Tools, 2026.

package com.allnetworktools.data.sdr

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.round
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Broadcast FM's multiplex after the discriminator (±75 kHz of deviation to ±1), at [rate]: the 19 kHz pilot followed by a
 * phase-locked loop; the sum of the two channels below 15 kHz and their difference from 38 kHz (twice the pilot's phase), made
 * into left and right and de-emphasised, at a fifth of the rate; and RDS from 57 kHz (three times the pilot's phase, or with no
 * pilot an oscillator of its own followed by a Costas loop) into [rds]. A weak station goes gradually to mono instead of hissing,
 * as car radios do. Ported from OnAir (core/src/fm/fm_rx.cpp, GPL-3.0-or-later).
 */
class FmMpx(private val rate: Int = 250_000) {
    /** Left and right of the last frame [push] made. */
    var left = 0f
        private set
    var right = 0f
        private set

    /** The pilot is there and followed. */
    @Volatile var pilotLocked = false
        private set

    /** The difference signal's share in the sound: 0 mono, 1 full stereo. */
    @Volatile var blend = 0f
        private set

    /** The pilot against the noise beside it, dB. */
    @Volatile var pilotSnrDb = 0f
        private set

    /** Mono whatever the station sends. */
    @Volatile var forceMono = false

    /** The de-emphasis time constant: 50 µs, 75 in the Americas and South Korea. */
    @Volatile var deemphasisUs = 50.0

    val rds = RdsDecoder()

    /** Heard in stereo: the pilot is followed and most of the difference signal is in. */
    val stereo: Boolean get() = pilotLocked && blend > 0.3f

    private val fs = rate.toDouble()

    // The multiplex's DC (a station slightly off tune), taken out over 0.3 s.
    private var dc = 0.0
    private val dcA = 1.0 / (0.3 * fs)

    // The pilot: two narrow band-passes around 19 kHz, and two pairs beside it (17 and 21 kHz) that hold only noise.
    private val bp1 = Biquad.bandPass(fs, 19_000.0, 30.0)
    private val bp2 = Biquad.bandPass(fs, 19_000.0, 30.0)
    private val n1a = Biquad.bandPass(fs, 17_000.0, 30.0)
    private val n1b = Biquad.bandPass(fs, 17_000.0, 30.0)
    private val n2a = Biquad.bandPass(fs, 21_000.0, 30.0)
    private val n2b = Biquad.bandPass(fs, 21_000.0, 30.0)
    private var pAmp2 = 0.0
    private var nPow1 = 0.0
    private var nPow2 = 0.0
    private val ampA = 1.0 / (0.05 * fs)
    private val lockA = 1.0 / (0.02 * fs)
    // The loop's phase as a phasor (cosine, sine), turned each sample by 19 kHz plus the loop's correction.
    private var pc = 1.0
    private var ps = 0.0
    private var pllNorm = 0
    private val w0c = cos(2 * PI * 19_000.0 / fs)
    private val w0s = sin(2 * PI * 19_000.0 / fs)
    private var pllFreq = 0.0
    private var pI = 0.0
    private var pQ = 0.0
    private var lockS = 0.0
    private var unlockS = 0.0
    private var judge = 0
    private var snrBlend = 0f
    private var blendNow = 0f
    private var blendTarget = 0f

    // Sound: the sum and the difference low-passed and taken down by 5, then the matrix and the de-emphasis.
    private val hAudio = kaiserLowPass(AUDIO_TAPS, 15_800.0 / fs)
    private val histM = FloatArray(2 * AUDIO_TAPS)
    private val histD = FloatArray(2 * AUDIO_TAPS)
    private var posA = 0
    private var phaseA = 0
    private var deUs = 50.0
    private var deB0 = 1 / (1 + 2 * (fs / 5) * 50e-6)
    private var deA1 = (1 - 2 * (fs / 5) * 50e-6) / (1 + 2 * (fs / 5) * 50e-6)
    private var lx1 = 0.0
    private var ly1 = 0.0
    private var rx1 = 0.0
    private var ry1 = 0.0

    // RDS: down from 57 kHz, low-passed and taken down by 10 to 25 kS/s, then to 19 kS/s (16 samples a bit).
    private var rdsOwn = true
    private val ncoStepC = cos(2 * PI * 57_000.0 / fs)
    private val ncoStepS = sin(2 * PI * 57_000.0 / fs)
    private var ncoC = 1.0
    private var ncoS = 0.0
    private var ncoNorm = 0
    private val hRds = kaiserLowPass(RDS_TAPS, 6_600.0 / fs)
    private val histRr = FloatArray(2 * RDS_TAPS)
    private val histRi = FloatArray(2 * RDS_TAPS)
    private var posR = 0
    private var phaseR = 0
    private var rsPos = 0.0
    private var prevZr = 0f
    private var prevZi = 0f
    private var sqR = 0f
    private var sqI = 0f
    private var thPrev = 0.0
    private var costasPh = 0.0
    private var costasFr = 0.0
    private val mfR = FloatArray(16)
    private val mfI = FloatArray(16)
    private var mfPos = 0
    private var sampleIdx = 0
    private var bestPhase = 0
    private var sinceSym = 0
    private val phaseEnergy = FloatArray(16)
    private var symAvg = 0.01f

    /** Back to the start, for another station. */
    fun reset() {
        left = 0f; right = 0f; pilotLocked = false; blend = 0f; pilotSnrDb = 0f
        dc = 0.0
        listOf(bp1, bp2, n1a, n1b, n2a, n2b).forEach { it.reset() }
        pAmp2 = 0.0; nPow1 = 0.0; nPow2 = 0.0; pc = 1.0; ps = 0.0; pllFreq = 0.0; pI = 0.0; pQ = 0.0
        lockS = 0.0; unlockS = 0.0; judge = 0; snrBlend = 0f; blendNow = 0f; blendTarget = 0f
        histM.fill(0f); histD.fill(0f); posA = 0; phaseA = 0; lx1 = 0.0; ly1 = 0.0; rx1 = 0.0; ry1 = 0.0
        rdsOwn = true; ncoC = 1.0; ncoS = 0.0; histRr.fill(0f); histRi.fill(0f); posR = 0; phaseR = 0
        rsPos = 0.0; prevZr = 0f; prevZi = 0f; sqR = 0f; sqI = 0f; thPrev = 0.0; costasPh = 0.0; costasFr = 0.0
        mfR.fill(0f); mfI.fill(0f); mfPos = 0; sampleIdx = 0; bestPhase = 0; sinceSym = 0; phaseEnergy.fill(0f)
        symAvg = 0.01f
        rds.reset()
    }

    /** The noise beside the pilot (17 and 21 kHz), dB under ±75 kHz of deviation. */
    internal val sideNoiseDb: Float get() = (10 * log10(0.5 * (nPow1 + nPow2) + 1e-12)).toFloat()

    /**
     * One multiplex sample; true when a new frame is in [left] and [right]. [sound] is the same sample as the sum of the two
     * channels is taken from, when a weak station's is made another way than the rest ([WfmLoop]).
     */
    fun push(x: Float, sound: Float = x): Boolean {
        dc += (x - dc) * dcA
        val m = (x - dc).toFloat()
        val pb = bp2.filter(bp1.filter(m)).toDouble()
        // The loop: the pilot times the cosine of its estimated phase is the phase error.
        val sn = ps
        val cs = pc
        // The noise beside the pilot, with the pilot (as followed) taken out first: what of it the band-passes let through
        // would otherwise set a ceiling on the measure.
        val clean = (m - 2 * (pI * sn + pQ * cs)).toFloat()
        val n1 = n1b.filter(n1a.filter(clean)).toDouble()
        val n2 = n2b.filter(n2a.filter(clean)).toDouble()
        pAmp2 += (pb * pb - pAmp2) * ampA
        nPow1 += (n1 * n1 - nPow1) * ampA
        nPow2 += (n2 * n2 - nPow2) * ampA
        val amp = max(sqrt(2 * pAmp2), 0.01)
        val e = (2.0 * pb * cs / amp).coerceIn(-1.5, 1.5)
        pI += (pb * sn - pI) * lockA
        pQ += (pb * cs - pQ) * lockA
        val wn = 2 * PI * (if (pilotLocked) 20.0 else 80.0)
        pllFreq = (pllFreq + wn * wn / (fs * fs) * e).coerceIn(-0.05, 0.05)
        // The phase moves by 19 kHz plus a small correction (under 0.06 rad): its sine and cosine from a few terms.
        val delta = pllFreq + 2 * 0.707 * wn / fs * e
        val d2 = delta * delta
        val cd = 1 - d2 / 2 + d2 * d2 / 24
        val sd = delta * (1 - d2 / 6)
        val cr = w0c * cd - w0s * sd
        val sr = w0s * cd + w0c * sd
        val npc = pc * cr - ps * sr
        ps = ps * cr + pc * sr
        pc = npc
        if (++pllNorm == 1024) { pllNorm = 0; val g = 1.0 / sqrt(pc * pc + ps * ps); pc *= g; ps *= g }
        if (++judge == JUDGE) { judge = 0; judgeLock() }

        // RDS: the multiplex brought down from 57 kHz.
        val c3: Double
        val s3: Double
        if (rdsOwn) {
            c3 = ncoC; s3 = ncoS
            val nc = ncoC * ncoStepC - ncoS * ncoStepS
            ncoS = ncoC * ncoStepS + ncoS * ncoStepC
            ncoC = nc
            if (++ncoNorm == 1024) { ncoNorm = 0; val g = 1.0 / sqrt(ncoC * ncoC + ncoS * ncoS); ncoC *= g; ncoS *= g }
        } else {
            c3 = cs * (4 * cs * cs - 3)
            s3 = sn * (3 - 4 * sn * sn)
        }
        val zr = (m * c3).toFloat()
        val zi = (-m * s3).toFloat()
        histRr[posR] = zr; histRr[posR + RDS_TAPS] = zr
        histRi[posR] = zi; histRi[posR + RDS_TAPS] = zi
        if (++posR == RDS_TAPS) posR = 0
        if (++phaseR == 10) {
            phaseR = 0
            var ar = 0f
            var ai = 0f
            for (k in 0 until RDS_TAPS) { val h = hRds[k]; ar += h * histRr[posR + k]; ai += h * histRi[posR + k] }
            rdsIn(ar, ai)
        }

        // The sum and, from 38 kHz (twice the pilot's phase), the difference: 2·m·sin 2φ.
        val d = (m * 4 * sn * cs).toFloat()
        val ms = (sound - dc).toFloat()
        histM[posA] = ms; histM[posA + AUDIO_TAPS] = ms
        histD[posA] = d; histD[posA + AUDIO_TAPS] = d
        if (++posA == AUDIO_TAPS) posA = 0
        if (++phaseA < 5) return false
        phaseA = 0
        var sum = 0f
        var diff = 0f
        for (k in 0 until AUDIO_TAPS) { val h = hAudio[k]; sum += h * histM[posA + k]; diff += h * histD[posA + k] }
        val b = blendNow + (blendTarget - blendNow) * 0.002f
        blendNow = b
        // The multiplex carries 0.9 of the deviation as sound: the sum and the difference each come out at 0.45.
        val l = ((sum + diff * b) / 0.9f * 0.8f).toDouble()
        val r = ((sum - diff * b) / 0.9f * 0.8f).toDouble()
        val yl = deB0 * (l + lx1) - deA1 * ly1
        val yr = deB0 * (r + rx1) - deA1 * ry1
        lx1 = l; ly1 = yl; rx1 = r; ry1 = yr
        left = yl.toFloat().coerceIn(-1f, 1f)
        right = yr.toFloat().coerceIn(-1f, 1f)
        return true
    }

    /** The pilot's state, judged every few milliseconds. */
    private fun judgeLock() {
        val blk = JUDGE / fs
        val snr = (10 * log10((pAmp2 + 1e-12) / (0.5 * (nPow1 + nPow2) + 1e-12))).toFloat()
        pilotSnrDb = snr
        val strong = 2 * pI > 0.025 && snr > (if (pilotLocked) 8 else 12)
        val clean = pI > 0 && abs(pQ) < 0.35 * pI
        if (strong && clean) { lockS += blk; unlockS = 0.0 } else { unlockS += blk; lockS = 0.0 }
        // The difference signal carries much more noise than the sum: full stereo on a clean station, mono on a weak one,
        // followed over a second (from where the station stands as soon as the pilot is found).
        val want = ((snr - BLEND_LO_DB) / (BLEND_HI_DB - BLEND_LO_DB)).coerceIn(0f, 1f)
        if (!pilotLocked && lockS >= 0.08) { pilotLocked = true; snrBlend = want }
        if (pilotLocked && (unlockS >= 0.2 || 2 * pI < 0.012)) pilotLocked = false
        snrBlend += (want - snrBlend) * min(1.0, blk).toFloat()
        blendTarget = if (pilotLocked && !forceMono) snrBlend else 0f
        blend = blendNow
        val own = !pilotLocked
        if (own != rdsOwn) { rdsOwn = own; costasPh = 0.0; costasFr = 0.0 }
        val us = deemphasisUs
        if (us != deUs) {
            deUs = us
            val k = 2 * (fs / 5) * us * 1e-6
            deB0 = 1 / (1 + k); deA1 = (1 - k) / (1 + k)
        }
    }

    /** 25 kS/s to 19 kS/s, by linear interpolation (the RDS band is far below either). */
    private fun rdsIn(zr: Float, zi: Float) {
        while (rsPos <= 1.0) {
            val f = rsPos.toFloat()
            rdsSample(prevZr + (zr - prevZr) * f, prevZi + (zi - prevZi) * f)
            rsPos += 25.0 / 19.0
        }
        rsPos -= 1.0
        prevZr = zr; prevZi = zi
    }

    private fun rdsSample(zr: Float, zi: Float) {
        val th: Double
        if (!rdsOwn) {
            // Tied to the pilot: the carrier's phase from the squared signal (the data's sign gone), kept continuous so that it
            // never jumps by half a turn when the station's RDS is in quadrature with the pilot.
            sqR += (zr * zr - zi * zi - sqR) * (1f / 4000f)
            sqI += (2 * zr * zi - sqI) * (1f / 4000f)
            val th0 = 0.5 * atan2(sqI.toDouble(), sqR.toDouble())
            var dth = th0 - thPrev
            dth -= PI * round(dth / PI)
            thPrev += dth
            if (abs(thPrev) > 4 * PI) thPrev -= 2 * PI * round(thPrev / (2 * PI))
            th = thPrev
        } else {
            // No pilot: the station's 57 kHz and this radio's clock leave a few hertz, followed by a Costas loop.
            th = costasPh
            costasPh += costasFr
            if (costasPh > PI) costasPh -= 2 * PI else if (costasPh < -PI) costasPh += 2 * PI
        }
        val c = cos(th).toFloat()
        val s = sin(th).toFloat()
        mfR[mfPos] = zr * c + zi * s
        mfI[mfPos] = zi * c - zr * s
        mfPos = (mfPos + 1) and 15
        // The matched filter: one sine period over the bit, the shape of a biphase symbol.
        var yr = 0f
        var yi = 0f
        for (k in 0 until 16) { val t = TPL[k]; val i = (mfPos + k) and 15; yr += mfR[i] * t; yi += mfI[i] * t }
        // The bit timing: the sampling phase (of 16) with the most energy after the matched filter. A bit is taken when the
        // phase reaches the best one or has passed it by at most two samples, at most once every 8 samples.
        val ph = sampleIdx and 15
        phaseEnergy[ph] += (yr * yr + yi * yi - phaseEnergy[ph]) * 0.01f
        var best = 0
        for (k in 1 until 16) if (phaseEnergy[k] > phaseEnergy[best]) best = k
        if (phaseEnergy[best] > 1.15f * phaseEnergy[bestPhase]) bestPhase = best
        sampleIdx++
        sinceSym++
        if (sinceSym < 8 || ((ph - bestPhase + 16) and 15) >= 3) return
        sinceSym = 0
        symAvg += (abs(yr) - symAvg) * 0.02f
        val sym = if (yr >= 0) 1 else 0
        if (rdsOwn) {
            // The Costas loop at the bit rate, from the matched filter's output: wide (20 Hz) until blocks decode, then 5 Hz.
            val e = ((if (sym == 1) yi else -yi) / max(symAvg, 1e-9f)).toDouble().coerceIn(-1.0, 1.0)
            val bn = if (rds.synced) 5.0 else 20.0
            val wT = 2 * bn / (0.707 + 1 / (4 * 0.707)) / 1_187.5
            costasPh += 2 * 0.707 * wT * e
            costasFr = (costasFr + wT * wT * e / 16).coerceIn(-2 * PI * 25 / 19_000.0, 2 * PI * 25 / 19_000.0)
        }
        rds.pushSymbol(yr, yi)
    }

    companion object {
        private const val AUDIO_TAPS = 159
        private const val RDS_TAPS = 135
        private const val JUDGE = 1_000
        /**
         * The pilot's SNR where the sound starts to take the difference signal in, and where it is all in: about 10 and 22 dB
         * of carrier to noise in 200 kHz (the measure is some 13 dB above it).
         */
        internal const val BLEND_LO_DB = 23f
        internal const val BLEND_HI_DB = 35f
        private val TPL = FloatArray(16) { sin(2 * PI * (it + 0.5) / 16).toFloat() }

        /** Where the de-emphasis is 75 µs: the Americas and South Korea; 50 µs everywhere else. */
        val DEEMPHASIS_75 = setOf(
            "US", "CA", "MX", "PR", "BR", "AR", "CL", "CO", "PE", "VE", "EC", "BO", "PY", "UY", "GT", "CR", "PA", "DO", "HN", "SV",
            "NI", "JM", "KR",
        )
    }
}

/** A windowed-sinc low-pass (Kaiser window, [attenuationDb] down in the stop band), [cutoff] in cycles per sample, unit gain. */
internal fun kaiserLowPass(taps: Int, cutoff: Double, attenuationDb: Double = 60.0): FloatArray {
    val beta = when {
        attenuationDb > 50 -> 0.1102 * (attenuationDb - 8.7)
        attenuationDb >= 21 -> 0.5842 * (attenuationDb - 21).pow(0.4) + 0.07886 * (attenuationDb - 21)
        else -> 0.0
    }
    val mid = (taps - 1) / 2.0
    val i0b = besselI0(beta)
    val raw = DoubleArray(taps) { i ->
        val t = i - mid
        val sinc = if (t == 0.0) 2 * cutoff else sin(2 * PI * cutoff * t) / (PI * t)
        val r = t / mid
        sinc * besselI0(beta * sqrt(max(0.0, 1 - r * r))) / i0b
    }
    val sum = raw.sum()
    return FloatArray(taps) { (raw[it] / sum).toFloat() }
}

private fun besselI0(x: Double): Double {
    var sum = 1.0
    var term = 1.0
    var k = 1
    while (term > 1e-12 * sum) {
        val h = x / (2 * k)
        term *= h * h
        sum += term
        k++
    }
    return sum
}
