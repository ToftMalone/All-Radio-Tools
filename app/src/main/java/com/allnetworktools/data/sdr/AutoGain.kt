package com.allnetworktools.data.sdr

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.PI
import kotlin.math.pow

/**
 * What a tool's signals ask of the front end. The noise wants to stand well over the 8-bit converter's own, which is what hides the
 * weakest signals; everything else is room left for the loud ones.
 */
enum class GainProfile(
    /** RMS level aimed for, in dBFS, and the dead band around it where nothing changes. */
    val targetRms: Double, val window: Double,
    /** Peaks stay under this share of full scale; over 1, they may clip by that much. */
    val maxPeak: Double,
    /** The noise floor wants to be this many dB over an ideal 8-bit converter's quantisation noise ([GainLoop.CONVERTER_DB] is the real one's). */
    val marginGoal: Double,
    /** Highest LNA gain allowed (strong signals overload the LNA first). */
    val lnaCap: Int,
    /** How long what the tool reads lasts, seconds: clipping spoils that much after it is over too. 0: no burst is left to clip. */
    val pieceS: Double,
    /** A loud burst is left to clip this long before the gain comes down. */
    val rideS: Double,
) {
    /** Voice and tones on AM or sideband: what clips is lost, the gain comes down as soon as a loud signal stays. */
    Narrow(-30.0, 4.0, 0.85, 17.0, 40, 0.02, 0.1),
    /** Data on FM, FSK, PSK, LoRa or on/off keying, FM voice: the tool's own signals are read however much they clip. */
    Data(-30.0, 4.0, 0.85, 17.0, 40, 0.05, 1.5),
    /** As [Data], for messages a second long or more: one burst that clips spoils the whole of one. */
    Slow(-30.0, 4.0, 0.85, 17.0, 40, 0.8, 1.5),
    /** Wide channels (OFDM and the like) heard in bursts, and what measures a level. */
    Wideband(-26.0, 4.0, 1.0, 17.0, 40, 0.0, 0.0),
    /** ADS-B: pulses still read a little over full scale. */
    Pulsed(-30.0, 4.0, 1.25, 17.0, 40, 0.0, 0.0),
    /** Broadcast FM: strong, it spares the LNA, unless the noise floor says otherwise. */
    Strong(-20.0, 3.0, 0.85, 14.0, 24, 0.02, 0.1),
}

/** One look at the converter: RMS without the DC offset, peak, clipped share and the noise floor's margin over quantisation noise. */
data class GainMeasure(val rmsDbfs: Double, val peak: Double, val clip: Double, val marginDb: Double?) {
    /** How far over full scale the loudest went, dB, from the share of its samples that clip; 0 when nothing does. */
    var over = 0.0
    /**
     * Level (share of full scale) that one pair in a thousand goes over: the peak of a steady signal, but 3 or 4 dB under the highest of many
     * stations together or of an OFDM one, whose rare tops may clip without harm. A burst of over a thousandth of the look still counts whole.
     */
    var soft = peak
    /** Share of the time spoilt by clipping: while it lasts, and the length of one message after it. */
    var spoilt = if (clip > 0.002 || peak >= 0.99) 1.0 else 0.0
    /** How long it has been so without a break at the end of this look, seconds. */
    var run = 0.0
    /** RMS and peak of what did not clip; null when hardly anything was left. */
    var clean: Pair<Double, Double>? = null
    /** As [marginDb], for the middle of the band's bins instead of the quarter. */
    var midDb: Double? = null
    /** The averaged spectrum, 0 Hz first, where [GainMeter.keepBins] asks for it. */
    var bins: DoubleArray? = null
}

/**
 * Measures the 8-bit I/Q stream over windows of [windowNs]: RMS with the DC offset taken away (the HackRF's offset is
 * not signal), the peak and the clipped share (on one pair in three), and the noise floor of a short averaged spectrum
 * (the quarter-quantile bin away from DC and the filter's roll-off) against the converter's quantisation noise. What
 * clips is told from the rest, block by block, so that bursts left to clip do not hide how the band is between them.
 */
class GainMeter(var windowNs: Long = 200_000_000L) {
    /** See [GainProfile.pieceS]. */
    var pieceS = 0.0
    /** Spectra taken from each buffer: one is enough over a long window, a short one wants its few buffers to give them all. */
    var spectra = 1
    var keepBins = false
    private var start = Long.MIN_VALUE
    private var n = 0L
    private var sumI = 0.0
    private var sumQ = 0.0
    private var sumSq = 0.0
    private var peak = 0
    /** Pairs by the larger of their two components. */
    private val hist = IntArray(129)
    private var clipped = 0L
    private var nC = 0L
    private var sumIC = 0.0
    private var sumQC = 0.0
    private var sumSqC = 0.0
    private var peakC = 0
    /** Of the loud pairs, how many, and how many of their components are at full scale. */
    private var loud = 0L
    private var full = 0L
    private var bn = 0
    private var bI = 0
    private var bQ = 0
    private var bSq = 0
    private var bPeak = 0
    private var all = 0
    private var spoilt = 0
    /** Blocks since the last that clipped, and spoilt blocks in a row; kept from one look to the next. */
    private var since = LONG_AGO
    private var run = 0
    /** Pairs a second, from the last look. */
    private var rate = 0.0
    /** One pair in this many is looked at: plenty for the statistics, and light on the USB thread at 20 MS/s. */
    private var stride = STRIDE
    private val fft = Fft(FFT)
    private val win = FloatArray(FFT) { (0.5 - 0.5 * cos(2 * PI * it / (FFT - 1))).toFloat() }
    private val winPow = win.sumOf { (it * it).toDouble() }
    private val re = FloatArray(FFT)
    private val im = FloatArray(FFT)
    private val acc = DoubleArray(FFT)
    private var blocks = 0
    private var mid = 0.0

    fun reset() { start = Long.MIN_VALUE; since = LONG_AGO; run = 0; clear() }

    private fun clear() {
        n = 0; sumI = 0.0; sumQ = 0.0; sumSq = 0.0; peak = 0; clipped = 0
        nC = 0; sumIC = 0.0; sumQC = 0.0; sumSqC = 0.0; peakC = 0
        loud = 0; full = 0; all = 0; spoilt = 0
        hist.fill(0)
        bn = 0; bI = 0; bQ = 0; bSq = 0; bPeak = 0
        acc.fill(0.0); blocks = 0
    }

    /** Interleaved signed 8-bit I/Q; a measurement once a window is full. */
    fun feed(buf: ByteArray, len: Int, nowNs: Long): GainMeasure? {
        if (start == Long.MIN_VALUE) start = nowNs
        var i = 0
        while (i + 1 < len) {
            val a = buf[i].toInt()
            val b = buf[i + 1].toInt()
            bI += a; bQ += b
            bSq += a * a + b * b
            val x = abs(a)
            val y = abs(b)
            val m = max(x, y)
            hist[m]++
            if (m > bPeak) bPeak = m
            if (m >= LOUD) {
                loud++
                if (m >= 127) { clipped++; if (x >= 127) full++; if (y >= 127) full++ }
            }
            if (++bn == BLOCK) block()
            i += 2 * stride
        }
        // A few spectra per window are enough for the floor.
        for (k in 0 until spectra) {
            val at = len / spectra * k and 1.inv()
            if (blocks < MAX_BLOCKS && at + 2 * FFT <= len) spectrum(buf, at)
        }
        if (nowNs - start < windowNs || n + bn < MIN_PAIRS) return null
        if (bn > 0) block()
        val mI = sumI / n
        val mQ = sumQ / n
        val rms = 10 * log10(max(sumSq / n - mI * mI - mQ * mQ, 1e-6) / (128.0 * 128.0))
        val out = GainMeasure(rms, peak / 128.0, clipped.toDouble() / n, if (blocks > 0) floorMargin() else null)
        if (blocks > 0) out.midDb = mid
        if (keepBins && blocks > 0) out.bins = DoubleArray(FFT) { acc[it] / blocks }
        var left = n * SOFT_SHARE
        var top = 128
        while (top > 0) { left -= hist[top]; if (left < 0) break; top-- }
        out.soft = top / 128.0
        // Unknown for a single buffer looked at by itself.
        if (nowNs > start) rate = n * stride * 1e9 / (nowNs - start)
        out.spoilt = spoilt.toDouble() / all
        if (rate > 0) out.run = run * BLOCK * stride / rate
        // A steady envelope A times full scale has each component at full scale for 2/pi * acos(1/A) of the time.
        if (full > 0) out.over = -20 * log10(cos(PI / 2 * (full / (2.0 * loud)).coerceIn(0.0, 0.985)))
        if (nC > n / 20) {
            val cI = sumIC / nC
            val cQ = sumQC / nC
            out.clean = 10 * log10(max(sumSqC / nC - cI * cI - cQ * cQ, 1e-6) / (128.0 * 128.0)) to peakC / 128.0
        }
        start = nowNs
        clear()
        // Two million pairs a second are enough; odd, so as not to fall in step with what is periodic.
        stride = (rate / 2e6).toInt().coerceAtLeast(STRIDE) or 1
        return out
    }

    private fun block() {
        n += bn; sumI += bI; sumQ += bQ; sumSq += bSq
        if (bPeak > peak) peak = bPeak
        all++
        if (bPeak >= 127) since = 0 else {
            if (since < LONG_AGO) since++
            nC += bn; sumIC += bI; sumQC += bQ; sumSqC += bSq
            if (bPeak > peakC) peakC = bPeak
        }
        if (since * (BLOCK * stride).toDouble() <= pieceS * rate) { spoilt++; run++ } else run = 0
        bn = 0; bI = 0; bQ = 0; bSq = 0; bPeak = 0
    }

    /** One more spectrum, from [at] in [buf], unless something clips there: what it throws around is not the band's noise. */
    private fun spectrum(buf: ByteArray, at: Int) {
        var mi = 0f
        var mq = 0f
        for (k in 0 until FFT) {
            val a = buf[at + 2 * k]; val b = buf[at + 2 * k + 1]
            if (a >= 127 || a <= -127 || b >= 127 || b <= -127) return
            mi += a; mq += b
        }
        mi /= FFT; mq /= FFT
        for (k in 0 until FFT) { re[k] = (buf[at + 2 * k] - mi) / 128f * win[k]; im[k] = (buf[at + 2 * k + 1] - mq) / 128f * win[k] }
        fft.forward(re, im)
        for (k in 0 until FFT) acc[k] += re[k].toDouble() * re[k] + im[k].toDouble() * im[k]
        blocks++
    }

    private fun floorMargin(): Double {
        val bins = ArrayList<Double>(FFT)
        val edge = (FFT * 0.08).toInt()
        for (k in 0 until FFT) {
            // FFT order: 0 is DC, the top and bottom of the band meet at FFT / 2.
            val f = if (k < FFT / 2) k else k - FFT
            if (abs(f) <= 3 || abs(f) >= FFT / 2 - edge) continue
            bins += acc[k] / blocks
        }
        bins.sort()
        val floor = bins[bins.size / 4]
        // Quantisation noise of an ideal 8-bit converter, both components, through the same window.
        val quant = 2.0 / 12.0 / (128.0 * 128.0) * winPow
        mid = 10 * log10(max(bins[bins.size / 2], 1e-20) / quant)
        return 10 * log10(max(floor, 1e-20) / quant)
    }

    companion object {
        private const val FFT = 1024
        /** Spectra averaged in a look, at the most. */
        const val MAX_BLOCKS = 4
        private const val STRIDE = 3
        /** Pairs looked at in a block, the grain clipping is told from the rest with: 48 us at 2 MS/s. */
        private const val BLOCK = 32
        /** A component this high belongs to the loudest signal: one of the two is, at least, when it is over full scale. */
        private const val LOUD = 90
        /** Blocks without clipping counted no further (hours of them). */
        private const val LONG_AGO = Int.MAX_VALUE / 2
        /** See [GainMeasure.soft]. */
        private const val SOFT_SHARE = 1e-3
        /** Pairs counted before a window may close: very low rates still get real statistics. */
        private const val MIN_PAIRS = 1024L
    }
}

/**
 * Keeps the measuring shut until the radio really runs a new setting. A change goes through the UI thread, a coroutine
 * and a USB control transfer, then the buffers already queued (the HackRF's four 128 KB transfers, the RTL-SDR's 2 MB)
 * still carry the old one. [applied] is the radio's word that the setting reached it; [pipelineBytes] is what was
 * queued by then, and [AFTER_ACK_NS] more pass after the word (a transfer in flight, a buffer handed over late).
 * Without a word ([confirmed] false, as in the tests) only the bytes count. A word that never comes (the setting held
 * during a transmission) gives up after [timeoutNs], with [timedOut] set.
 */
class GainFence(private val pipelineBytes: Long = 0, private val confirmed: Boolean = false, private val timeoutNs: Long = 600_000_000L) {
    private var armed = false
    private var decided = 0L
    private var ack = Long.MIN_VALUE
    private var acked = false
    private var after = 0L
    /** The last fence opened without the radio's word. */
    var timedOut = false
        private set

    /** A new setting was decided at [nowNs]: what arrives from now on is suspect. */
    fun arm(nowNs: Long) { armed = true; decided = nowNs; after = 0; acked = !confirmed; timedOut = false }

    /** The radio took a setting at [ns] (its clock is the caller's). */
    fun applied(ns: Long) { ack = ns }

    /** True while a buffer of [len] bytes arriving at [nowNs] may still carry the old setting. */
    fun hold(len: Int, nowNs: Long): Boolean {
        if (!armed) return false
        if (!acked) {
            if (ack >= decided) acked = true
            else if (nowNs - decided < timeoutNs) return true
            else { acked = true; timedOut = true }
        }
        // Whole buffers only: one that straddles the queued bytes still holds some of the old setting.
        val before = after
        after += len
        if (before < pipelineBytes) return true
        if (confirmed && !timedOut && nowNs - ack < AFTER_ACK_NS) return true
        armed = false
        return false
    }

    companion object {
        /** Least time after the radio's word before a buffer counts as the new setting's. */
        const val AFTER_ACK_NS = 20_000_000L
    }
}

/**
 * The control loop, on one overall gain (LNA + VGA in dB, the amplifier left as the user set it). Clock-free: the
 * caller passes the time, so it is tested against a simulated front end.
 *
 * - Weak signals are lost in the converter's own noise, so the band's noise is held well over it ([GainProfile.marginGoal])
 *   as long as nothing clips: next to a strong station the gain stops under full scale, not at a set level.
 * - What clips brings the gain down at once, by as much as it is over (told from the share of its samples that clip). But a
 *   burst shorter than [GainProfile.rideS] is left alone while it costs less than the cut would: it spoils its own time, a
 *   cut all of it. The look is then taken between the bursts.
 * - Going up looks at the loudest of the last seconds (referred to the antenna), so a signal that comes and goes does
 *   not pull the gain up in its gaps, only to clip it on its return. The more a weak signal loses to the lower gain, the
 *   sooner it is back (4 s at the least), in one step to where the noise last stood high enough; each time the loud
 *   signal returns sooner than that, it waits twice as long.
 * - The start is an acquisition: each fresh measurement (the caller keeps old-gain samples out) gives the gain needed
 *   at once, a dB at the gain stage being a dB at the converter, up to 30 dB a step. It ends once two looks in a row
 *   ask for nothing, or after 6 s (3 s from a seeded start, already close).
 * - Then tracking, slow up and fast down; 0.8 s of settling after every change; a reversal within 8 s needs a clearly larger
 *   error, so steady input brings no hunting.
 * - [scale] is the radio's dB per unit of the loop's gain: 1 on the HackRF, about 0.5 on an RTL-SDR whose 50 dB are
 *   spread over the loop's 102. Needs in dB become steps in units, so every radio gets there in as few steps.
 */
class GainLoop(
    val profile: GainProfile, private val minTotal: Int = 0, val maxTotal: Int = 102, private val step: Int = 2,
    private val scale: Double = 1.0,
) {
    var total = 0
        private set
    var reason = "start"
        private set
    /** True during the start's fast steps. */
    var acquiring = false
        private set
    /** dB cut by the last overload, for a caller that worries about what a strong signal does to the front end. */
    var lastCutDb = 0.0
        private set
    /** How far over full scale the burst of the last look went, dB, when it was left to clip; 0 otherwise. */
    var rodeDb = 0.0
        private set
    private var changedAt = -1e9
    private var movedAt = -1e9
    private var acquireUntil = 0.0
    private var holds = 0
    private var dir = 0
    private var init = false
    private var last = 0.0
    private var rms = -120.0
    /** Peak in dB of full scale, over 0 when it clips. */
    private var peak = -120.0
    private var margin: Double? = null
    /** Clean looks of the recent past: when, RMS and peak in dB less the gain at the time (referred to the antenna). */
    private val held = ArrayDeque<Triple<Double, Double, Double>>()
    /** The gain at which the noise, as last seen clear of the converter's, has the margin the profile wants; null: unknown. */
    private var wanted: Double? = null
    /** Last time a loud signal brought the gain down, or a look showed it up; times it came straight back. */
    private var loudAt = -1e9
    private var upAt = -1e9
    private var waited = HOLD_S
    private var returns = 0
    /** When a loud signal last brought the gain down once the start was over, and the least the next one takes, dB. */
    private var cutAt = -1e9
    private var leastCut = CUT_DB
    /** Share of the time bursts spoil, over the last seconds, and when it was last counted; last look with something that clips. */
    private var spoilt = 0.0
    private var spoiltAt = -1.0
    private var clippedAt = -1e9

    /** [seeded]: the start gain was worked out from a measurement, so the acquisition is short. */
    fun begin(now: Double, current: Int, seeded: Boolean = false) {
        total = snap(current)
        changedAt = now - 10
        movedAt = -1e9
        acquireUntil = now + if (seeded) 3.0 else 6.0
        acquiring = true
        holds = 0
        dir = 0
        init = false
        loudAt = -1e9; upAt = -1e9; waited = HOLD_S; returns = 0; cutAt = -1e9; leastCut = CUT_DB
        rodeDb = 0.0; spoilt = 0.0; spoiltAt = -1.0; clippedAt = -1e9
        wanted = null
        held.clear()
        reason = "acquire"
    }

    private fun floorStep(units: Double): Int = (minTotal + Math.floor((units - minTotal) / step).toInt() * step).coerceIn(minTotal, maxTotal)

    private fun snap(units: Int): Int = (minTotal + Math.round((units - minTotal).toDouble() / step).toInt() * step).coerceIn(minTotal, maxTotal)

    private fun set(now: Double, t: Int, why: String): Int {
        // Still climbing at the start: what was seen at a lower gain had more of the converter's own noise in it.
        if (acquiring && t > total) held.clear()
        total = t; changedAt = now; movedAt = now; init = false; reason = why; holds = 0
        return t
    }

    /** The least to cut now, dB. Bursts of many levels would bring the gain down by small steps, one after the other: the second is deeper. */
    private fun least(now: Double) = if (now - cutAt < CUTS_S) leastCut else CUT_DB

    private fun cut(now: Double) {
        if (acquiring) return
        leastCut = min(2 * least(now), MAX_LEAST_CUT_DB)
        cutAt = now
    }

    /** The newest measurement; the new total gain when it must change. */
    fun update(now: Double, m: GainMeasure): Int? {
        val p = profile
        val gainDb = total * scale
        val pkMax = db(p.maxPeak)
        if (acquiring && now >= acquireUntil) acquiring = false

        // 1. Bursts that clip: left alone while that costs less than what the cut would.
        var mRms = m.rmsDbfs
        // The rare tops of many signals together do not hold the gain down: clipped now and then, they do no harm. ADS-B's pulses are
        // rarer than that, and each one counts.
        val top = if (p == GainProfile.Pulsed) m.peak else m.soft
        val clips = m.clip > 0.002 || top >= 0.99
        var mPk = db(top) + if (clips) m.over else 0.0
        if (clips) clippedAt = now
        val dtS = if (spoiltAt < 0) 0.2 else (now - spoiltAt).coerceIn(0.0, 1.0)
        // The look after a burst holds what is left of the message it spoilt.
        spoilt += (1 - exp(-dtS / SPOILT_S)) * ((if (now - clippedAt <= p.pieceS + dtS) m.spoilt else 0.0) - spoilt)
        spoiltAt = now
        rodeDb = 0.0
        if (clips && p.pieceS > 0 && m.run <= (if (acquiring) 0.03 else p.rideS) && missed(spoilt) <= loss(input(margin ?: p.marginGoal) - (mPk - pkMax + 2)) + 0.3) {
            rodeDb = m.over
            val c = m.clean
            if (c == null) { reason = "burst"; return null }
            mRms = c.first; mPk = db(c.second)
        }

        val dt = if (init) max(0.0, now - last) else 0.0
        val kf = 1 - exp(-dt / 0.35)
        val ks = 1 - exp(-dt / 1.5)
        if (!init) { rms = mRms; peak = mPk; margin = m.marginDb ?: margin; init = true }
        last = now
        rms += kf * (mRms - rms)
        // Overload is judged on the worst of the recent past: up at once, down slowly.
        peak = if (mPk > peak) mPk else peak + ks * (mPk - peak)
        m.marginDb?.let { v -> margin = margin?.let { it + kf * (v - it) } ?: v }
        val mg = margin
        val lost = if (mg == null) 0.0 else loss(input(mg))
        // The more the noise sinks in the converter's, the sooner the gain is tried again after a loud signal.
        val hold = (HOLD_DB / max(lost, 0.1)).coerceIn(HOLD_S, HOLD_MAX_S / 2) * (1 shl returns)
        // A clean look that the antenna's input dominates (not the converter's own noise) is remembered for a while.
        if (mPk < max(pkMax, 0.0) && ((m.marginDb ?: 0.0) >= 12 || mRms > CONV_FLOOR + 10)) held.addLast(Triple(now, mRms - gainDb, mPk - gainDb))
        while (held.isNotEmpty() && now - held.first().first > HOLD_MAX_S) held.removeFirst()
        if (mg != null && mg > CONVERTER_DB + 2 && peak < pkMax) wanted = gainDb + p.marginGoal - input(mg)

        // 2. Overload: fast attack, whatever the settle time or rate limits.
        if (peak > max(pkMax, -0.1) && now - changedAt >= (if (acquiring) 0.0 else 0.25)) {
            // As far down as the loud signal is over, and a little under the limit; faster at the start, from the worst.
            val amount = max(peak - pkMax + 2, if (!acquiring) least(now) else if (m.clip > 0.2 || rms > -4) 20.0 else if (m.clip > 0.01) 8.0 else 4.0).coerceAtMost(30.0)
            // Back for less time than it waited: not worth the two changes, it waits longer.
            if (now - upAt < waited) returns = min(returns + 1, 3) else if (now - loudAt > 60) returns = 0
            loudAt = now
            val t = snap(total - Math.ceil(amount / scale).toInt())
            if (t >= total) { reason = "at the limit"; return null }
            dir = -1
            lastCutDb = amount
            held.clear()
            cut(now)
            return set(now, t, "overload")
        }
        // 3. Settling after a change (while acquiring, the caller hands over only samples taken at the new gain).
        if (now - changedAt < if (acquiring) 0.0 else 0.8) { reason = "settling"; return null }

        // 4. What the level, the peaks and the noise margin ask for.
        val lo = p.targetRms - p.window
        val hi = p.targetRms + p.window
        // The noise is too close to the converter's: gain buys sensitivity as long as the peaks leave room, whatever the level.
        val short = mg != null && mg < p.marginGoal - 1.5
        var down = 0.0
        var why = "hold"
        // Louder than needed: down to the aim, but not so far that the noise sinks in the converter's.
        if (rms > hi) { down = min(rms - p.targetRms, if (mg == null) 100.0 else mg - p.marginGoal); if (down < 1) down = 0.0 else why = "too hot" }
        if (peak > pkMax && peak - pkMax + 2 > down) { down = max(peak - pkMax + 2, least(now)); why = "peaks"; loudAt = now }
        // Far more margin than needed: give a little back, never down into the low side of the dead band.
        if (down <= 0 && mg != null && mg > p.marginGoal + 14 && rms > lo + 1) { down = min(min(4.0, mg - (p.marginGoal + 8)), rms - (lo + 1)); why = "gain not needed" }
        var up = 0.0
        if (down <= 0) {
            // Up is judged on the loudest of the recent past: what came back in the last seconds will come again.
            var r = rms
            var pk = peak
            for (h in held) if (now - h.first <= hold) { r = max(r, h.second + gainDb); pk = max(pk, h.third + gainDb) }
            // Nothing but the converter's own noise: the input is somewhere below, so a big step finds it.
            val unseen = acquiring && (mg == null || mg < CONVERTER_DB + 0.5) && r < CONV_FLOOR + 8
            if (unseen) { up = MAX_ACQ_STEP; why = "too low" }
            if (r < lo && !unseen) { up = p.targetRms - r; why = "too low" }
            if (short) {
                // At the start, where the noise itself says; then no further than what is seen to be missing, or than where it last stood high enough.
                val w = if (acquiring && mg!! > CONVERTER_DB + 0.5) p.marginGoal - input(mg) else max(p.marginGoal - mg!!, (wanted ?: -200.0) - gainDb)
                if (w > up) { up = w; why = "noise near the converter's" }
            }
            if (up > 0) {
                // Never into a limit: the peaks, and the top of the dead band unless the noise needs more.
                var room = if (unseen) MAX_ACQ_STEP else if (short) 100.0 else hi - r
                room = min(room, pkMax - pk - 1)
                // A loud signal only just gone may well be back.
                if (!acquiring && now - loudAt < hold) room = 0.0
                if (room < if (acquiring) 1.0 else step * scale) { up = 0.0; why = "hold" } else up = min(up, room)
                // Not worth a change: the gain stays calm next to a signal that fades.
                if (!acquiring && short && up > 0 && lost - loss(input(mg!!) + up) < WORTH_DB) { up = 0.0; why = "hold" }
            }
        }
        if (down <= 0 && up < 1) {
            // Two looks in a row that ask for nothing: the start is over.
            if (acquiring && ++holds >= 2) acquiring = false
            reason = why
            return null
        }
        val goingDown = down > 0
        if (goingDown && down < 1) { reason = "hold"; return null }

        // 5. Rate limits and hysteresis.
        val back = !goingDown && short && wanted != null
        val far = !goingDown && short && mg!! < 9
        val gap = if (acquiring) 0.0 else if (goingDown || back) 0.8 else if (far) 1.2 else 2.5
        if (now - movedAt < gap) { reason = "settling"; return null }
        if (!acquiring && dir != 0 && (if (goingDown) -1 else 1) != dir && now - movedAt < 8 && (if (goingDown) down else up) < p.window * 1.5) {
            reason = "hold"; return null
        }
        val maxStep = if (acquiring || back) MAX_ACQ_STEP else if (goingDown || far) 10.0 else 6.0
        val delta = (if (goingDown) -1 else 1) * min(maxStep, if (goingDown) down else up) / scale
        var t = if (goingDown) snap(Math.round(total + delta).toInt()) else floorStep(total + delta)
        if (t == total && abs(delta) >= step / 2.0) t = snap(total + if (goingDown) -step else step)
        // A step up must not carry the level past the top of the dead band, or the next look brings it straight down.
        if (!goingDown && !short && rms + (t - total) * scale > hi - 0.5) t = maxOf(total, floorStep(total + (hi - 0.5 - rms) / scale))
        if (t == total) { reason = if (goingDown) "at the limit" else "hold"; return null }
        dir = if (goingDown) -1 else 1
        if (!goingDown && short) { upAt = now; waited = hold }
        if (why == "peaks") cut(now)
        return set(now, t, why)
    }

    companion object {
        /** RMS of the 8-bit converter's own noise, dBFS (rounding and its analog noise): under it, the input is hidden. */
        const val CONV_FLOOR = -46.0
        /** The same over an ideal 8-bit converter's quantisation noise: the margin shown when no signal at all comes in. */
        const val CONVERTER_DB = 3.9
        /**
         * How long a loud signal must be gone before the gain goes up again: [HOLD_DB] over what is lost meanwhile, from this to half of
         * [HOLD_MAX_S], doubled up to three times for one that keeps coming back.
         */
        const val HOLD_S = 4.0
        /** How long a look is remembered. */
        const val HOLD_MAX_S = 20.0
        const val HOLD_DB = 12.0
        /** The least a step up must win on weak signals once the start is over, dB. */
        const val WORTH_DB = 0.5
        /** The least a loud signal takes off the gain, dB: twice as much when it did within the last [CUTS_S] seconds, up to [MAX_LEAST_CUT_DB]. */
        const val CUT_DB = 2.0
        const val MAX_LEAST_CUT_DB = 4.0
        const val CUTS_S = 12.0
        /** The time bursts spoil is averaged over this, seconds. */
        const val SPOILT_S = 8.0
        /** Biggest step of the acquisition, dB. */
        const val MAX_ACQ_STEP = 30.0

        private fun db(x: Double) = 20 * log10(max(x, 1e-6))

        /** The band's noise alone, without the converter's, from a measured [margin]. */
        internal fun input(margin: Double): Double = 10 * log10(max(10.0.pow(margin / 10) - 10.0.pow(CONVERTER_DB / 10), 0.1))

        /** What to add to the gain [m] was taken at, dB: the noise as high over the converter's as [p] wants, or the peaks just under its limit. */
        internal fun missing(m: GainMeasure, p: GainProfile): Double =
            min(p.marginGoal - (m.marginDb?.let(::input) ?: -10.0), db(p.maxPeak) - db(m.soft) - (if (m.soft >= 0.99) m.over else 0.0) - 1)

        /** What a weak signal loses to the converter's own noise, dB, with the band's noise [input] dB over an ideal converter's. */
        internal fun loss(input: Double): Double = min(12.0, 10 * log10(1 + 10.0.pow((CONVERTER_DB - input) / 10)))

        /** What losing that share of the time is worth, dB: as many stations are out of reach (path loss exponent 3.5). */
        internal fun missed(share: Double): Double = -17.5 * log10(max(1 - share, 0.01))
    }
}

/**
 * Automatic gain for a tool: measures the samples, runs the [GainLoop] and turns its overall gain into the HackRF's
 * stages, LNA first (the best noise figure) up to the profile's limit, the VGA (2 dB steps) taking the rest. The other
 * radios get the same LNA + VGA pair, which their drivers turn into their own gain ([scale]: their dB per unit).
 *
 * After each change a [GainFence] keeps out what still carries the old gain ([pipelineBytes] queued, [confirmed]: the
 * caller reports through [applied] when the radio took it), so every look is a clean one and the acquisition can move
 * on each one. Measuring windows are 50 ms while acquiring, 200 ms after.
 */
class AutoGain(
    profile: GainProfile, lna: Int, vga: Int,
    private val scale: Double = 1.0, pipelineBytes: Long = 0, confirmed: Boolean = false,
    /** The start gain was worked out from a measurement (the amplifier test): a short acquisition. */
    private val seeded: Boolean = false,
) {
    /** The LNA may go over the profile's limit where the noise floor says so ([tryLna]): a HackRF's own stages only. */
    private val pick = scale == 1.0
    /** The LNA's limit in use: the profile's, or what a trial found better. */
    private var cap = profile.lnaCap
    /** The limit being tried, -1 for none, and what it is compared with: the input's noise (the quarter and the middle of the bins), the level. */
    private var trial = -1
    private val was = DoubleArray(3)
    private var pickAt = -1.0
    private var pickGap = PICK_S
    /** The input's noise referred to the antenna when a higher limit was taken. */
    private var taken = 0.0
    private val meter = GainMeter()
    private val fence = GainFence(pipelineBytes, confirmed)
    var loop = newLoop(profile)
        private set
    private var begun = false
    private var t0 = Long.MIN_VALUE
    private var startTotal = lna + vga
    /** The stages last handed to the radio. */
    private var applied = lna to vga

    /** The last measurement, for the screen. */
    var last: GainMeasure? = null
        private set

    val current: Pair<Int, Int> get() = split(loop.total, cap)

    private fun newLoop(p: GainProfile) = GainLoop(p, 0, p.lnaCap / 8 * 8 + 62, scale = scale)

    /** A new profile (the tool's mode changed): a fresh acquisition from the gain in use. */
    fun reprofile(p: GainProfile) {
        if (p == loop.profile) return
        val now = loop.total
        loop = newLoop(p)
        cap = p.lnaCap; trial = -1; pickAt = -1.0; pickGap = PICK_S
        startTotal = now
        begun = false
        meter.reset()
    }

    /** The radio took a setting at [ns] (System.nanoTime, or the caller's clock). */
    fun applied(ns: Long) = fence.applied(ns)

    /** Something else changed the front end at [nowNs] (an amplifier probe): measure afresh once it is in. */
    fun hold(nowNs: Long) { trial = -1; settle(nowNs) }

    /** What arrives next still carries the old setting: measure afresh once the new one is in. */
    private fun settle(nowNs: Long) { meter.reset(); fence.arm(nowNs) }

    /** Interleaved 8-bit I/Q; the new LNA and VGA gains when they must change. */
    fun feed(buf: ByteArray, len: Int, nowNs: Long): Pair<Int, Int>? {
        if (t0 == Long.MIN_VALUE) t0 = nowNs
        val now = (nowNs - t0) / 1e9
        if (!begun) {
            loop.begin(now, startTotal, seeded)
            begun = true
        }
        // The stages for the start gain under this profile (another LNA limit splits it differently), or a trial of the LNA cut short.
        if (trial < 0 && current != applied) return set(current, nowNs)
        if (fence.hold(len, nowNs)) return null
        meter.windowNs = if (loop.acquiring) 50_000_000L else 200_000_000L
        meter.spectra = if (loop.acquiring) GainMeter.MAX_BLOCKS else 1
        meter.pieceS = loop.profile.pieceS
        val m = meter.feed(buf, len, nowNs) ?: return null
        last = m
        if (trial >= 0) return judge(now, nowNs, m)
        val before = loop.total
        val t = loop.update(now, m)
        if (t == null || t == before) return if (pick && loop.profile.lnaCap < 40) tryLna(now, nowNs, m) else null
        // A strong signal: the LNA is spared again.
        if (loop.reason == "overload" && cap != loop.profile.lnaCap) { cap = loop.profile.lnaCap; pickAt = now + pickGap }
        return set(split(t, cap), nowNs)
    }

    private fun set(s: Pair<Int, Int>, nowNs: Long): Pair<Int, Int> { applied = s; settle(nowNs); return s }

    /**
     * More of the same total gain in the LNA lowers the receiver's own noise (by 5 to 8 dB from 24 to 40 dB), but next to strong
     * stations it makes products of them that cover the band. So once things are calm both are heard one after the other, and the
     * noise floor tells which is right; the lower limit is tried again when the floor has risen by [RISEN_DB] since.
     */
    private fun tryLna(now: Double, nowNs: Long, m: GainMeasure): Pair<Int, Int>? {
        val f = m.marginDb ?: return null
        if (loop.acquiring || m.spoilt > 0 || f < 8) return null
        val own = loop.profile.lnaCap
        if (pickAt < 0) pickAt = now + 0.5
        if (now < pickAt) return null
        val noise = GainLoop.input(f)
        if (cap != own && noise - loop.total < taken + RISEN_DB) return null
        val c = if (cap == own) 40 else own
        val s = split(loop.total, c)
        if (s.first == applied.first) return null
        trial = c; was[0] = noise; was[1] = GainLoop.input(m.midDb ?: f); was[2] = m.rmsDbfs
        return set(s, nowNs)
    }

    /** The first look at the limit tried: kept when the whole floor is lower and the level no higher, else the one before is put back. */
    private fun judge(now: Double, nowNs: Long, m: GainMeasure): Pair<Int, Int>? {
        val c = trial
        trial = -1
        val f = m.marginDb
        val better = f != null && GainLoop.input(f) <= was[0] - PICK_DB && GainLoop.input(m.midDb ?: f) <= was[1] - PICK_DB && m.rmsDbfs <= was[2] + 0.5 && m.soft < 0.95
        if (better) {
            cap = c
            taken = GainLoop.input(f!!) - loop.total
            pickGap = PICK_S
            pickAt = now + PICK_S
            return null
        }
        taken = was[0] - loop.total
        pickAt = now + pickGap
        pickGap = min(2 * pickGap, PICK_MAX_S)
        return set(current, nowNs)
    }

    companion object {
        /** How much lower the noise floor must be for another LNA gain to be kept, dB. */
        const val PICK_DB = 1.5
        const val RISEN_DB = 3.0
        /** Time between two trials, seconds: twice as long after each one that was not kept, up to [PICK_MAX_S]. */
        const val PICK_S = 60.0
        const val PICK_MAX_S = 600.0

        /** LNA first in 8 dB steps (keeping at least 8 dB for the VGA to trim with), the VGA the rest in 2 dB steps. */
        fun split(total: Int, lnaCap: Int): Pair<Int, Int> {
            val cap = (lnaCap.coerceIn(0, 40) / 8) * 8
            var lna = min(cap, max(0, (total - 8) / 8 * 8))
            var vga = total - lna
            if (vga > 62) { lna = min(cap, lna + (vga - 62 + 7) / 8 * 8); vga = total - lna }
            return lna to (vga.coerceIn(0, 62) and 1.inv())
        }
    }
}

/** What the samples say about a gain set by hand. */
enum class GainAdvice { TooStrong, TooWeak, Good }

/**
 * Advice for a manual gain, from the same measures as [AutoGain]: the converter clipping, or about to, is too strong, a
 * noise floor sunk in the converter's own quantisation noise is too weak. A verdict changes only when two windows in a row agree, so it does not flicker.
 */
class GainAdvisor(var profile: GainProfile) {
    private val meter = GainMeter()
    private var pending: GainAdvice? = null
    var advice: GainAdvice? = null
        private set

    fun reset() { meter.reset(); pending = null; advice = null }

    /** Samples in; true when [advice] changed. */
    fun feed(buf: ByteArray, len: Int, nowNs: Long): Boolean {
        val m = meter.feed(buf, len, nowNs) ?: return false
        val v = judge(m, profile)
        val agreed = v == pending
        pending = v
        if (!agreed || v == advice) return false
        advice = v
        return true
    }

    companion object {
        fun judge(m: GainMeasure, p: GainProfile): GainAdvice = when {
            m.clip > 0.002 || m.soft >= 0.97 -> GainAdvice.TooStrong
            m.marginDb != null && m.marginDb < p.marginGoal - 8 -> GainAdvice.TooWeak
            else -> GainAdvice.Good
        }
    }
}
