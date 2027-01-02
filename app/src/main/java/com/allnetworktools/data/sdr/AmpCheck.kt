package com.allnetworktools.data.sdr

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * The HackRF's +14 dB amplifier, as found working or not this session. A dead amplifier (a common failure after a strong
 * signal or a transmit mishap) cuts the receive path: with it on, almost nothing comes through.
 */
object AmpHealth {
    /** Found dead this session: the tools leave it off and say why. */
    var dead by mutableStateOf(false)
        internal set

    /** Bumped by [reset]: the tools test the amplifier again at once. */
    @Volatile var retries = 0
        private set

    /** When it was last found working (seconds of System.nanoTime): a tool started again soon after need not retest it. */
    @Volatile var workingAt = -1e9
        internal set

    /** The user wants to try it again (a new radio, or a doubt). */
    fun reset() { dead = false; workingAt = -1e9; retries++ }

    internal fun markDead() { dead = true; workingAt = -1e9 }
}

/**
 * Watches the amplifier from the samples. At the same LNA and VGA gains a working amplifier raises the level (up to
 * 14 dB, less when the converter's own noise dominates); a dead one drops it far below. So the level with the
 * amplifier on is compared with the level with it off, at the same gains:
 *
 * - the comparison uses what the user did (switching it), and when the amplifier is on and the level is close to
 *   nothing, a short probe: the amplifier off for one measuring window, then back on;
 * - a comparison where the level is [DEAD_DB] or more lower with the amplifier on is one strike; [STRIKES] strikes
 *   (several tries, each at least [PROBE_GAP_S] apart) and it is declared dead; a comparison where it helps clears them
 *   and spaces the probes out to [HEALTHY_GAP_S] (each one costs 14 dB for half a second); [FIRST_GAP_S] otherwise.
 *
 * It is the slow watch, for a gain set by hand. In Auto, [AmpTest] does the job in about a second.
 */
class AmpCheck {
    /** What the caller must do with the amplifier now. */
    enum class Action { None, ProbeOff, Restore, Dead }

    private var key: Triple<Boolean, Int, Int>? = null
    private var since = 0.0
    private var sumSq = 0.0
    private var sumI = 0.0
    private var sumQ = 0.0
    private var n = 0L
    private var windowStart = 0.0
    /** Latest level per (amp, lna, vga), with when it was measured. */
    private val levels = HashMap<Triple<Boolean, Int, Int>, Pair<Double, Double>>()
    private var probing = false
    private var lastProbe = -1e9
    /** The last comparison found it lifting the level: probes are spaced out, a probe costs signal. */
    private var healthy = false
    var strikes = 0
        private set

    /** Interleaved 8-bit I/Q, with the gains the radio has now. */
    /** [mayProbe]: false where the amplifier is tested otherwise ([AmpTest] in Auto); what the user does is still compared. */
    fun feed(buf: ByteArray, len: Int, nowS: Double, ampOn: Boolean, lna: Int, vga: Int, mayProbe: Boolean = true): Action {
        if (AmpHealth.dead) return Action.None
        val k = Triple(ampOn, lna, vga)
        if (k != key) { key = k; since = nowS; clear(nowS) }
        // What arrives right after a change still carries the old setting.
        if (nowS - since < SETTLE_S) { clear(nowS); return Action.None }
        var i = 0
        while (i + 1 < len) {
            val a = buf[i].toInt(); val b = buf[i + 1].toInt()
            sumI += a; sumQ += b; sumSq += a * a + b * b; n++
            i += 6
        }
        if (nowS - windowStart < WINDOW_S || n == 0L) return Action.None
        val mi = sumI / n; val mq = sumQ / n
        val rms = 10 * log10(max(sumSq / n - mi * mi - mq * mq, 1e-6) / (128.0 * 128.0))
        clear(nowS)
        levels[k] = rms to nowS

        val other = levels[Triple(!ampOn, lna, vga)]?.takeIf { nowS - it.second < 60 }
        if (other != null) {
            val on = if (ampOn) rms else other.first
            val off = if (ampOn) other.first else rms
            if (on - off <= -DEAD_DB) {
                strikes++
                healthy = false
                // Forget this pair so the next strike needs a new try.
                levels.remove(Triple(true, lna, vga)); levels.remove(Triple(false, lna, vga))
                if (strikes >= STRIKES) { AmpHealth.markDead(); probing = false; return Action.Dead }
            } else if (on - off >= HEALTHY_DB) { strikes = 0; healthy = true }
        }
        if (probing && !ampOn) { probing = false; return Action.Restore }
        // The amplifier is on and almost nothing comes through: is it the amplifier?
        val gap = if (strikes > 0) PROBE_GAP_S else if (healthy) HEALTHY_GAP_S else FIRST_GAP_S
        if (mayProbe && ampOn && !probing && rms < QUIET_DBFS && nowS - lastProbe >= gap) {
            probing = true
            lastProbe = nowS
            return Action.ProbeOff
        }
        return Action.None
    }

    private fun clear(nowS: Double) { sumSq = 0.0; sumI = 0.0; sumQ = 0.0; n = 0; windowStart = nowS }

    companion object {
        const val SETTLE_S = 0.15
        const val WINDOW_S = 0.25
        /** A level this low with the amplifier on (DC offset taken away) is "almost nothing". */
        const val QUIET_DBFS = -35.0
        const val DEAD_DB = 6.0
        const val HEALTHY_DB = 2.0
        const val STRIKES = 3
        /** Between probes once a strike is counted. */
        const val PROBE_GAP_S = 8.0
        /** Between probes with no strike and no proof either way. */
        const val FIRST_GAP_S = 15.0
        /** Between probes once the amplifier was seen lifting the level. */
        const val HEALTHY_GAP_S = 60.0
    }
}

/**
 * The amplifier's test at the start of the automatic gain, about a second long, on the samples (clock-free, so it is
 * tested on a simulated front end). It sets its own gains, where the answer is clear:
 *
 * 1. Amplifier off, LNA 40 (its lowest noise figure) and a VGA that brings the level near [TARGET_DBFS], well above the
 *    converter's own noise and far enough from full scale for the amplifier's 14 dB (a strong signal brings it down).
 * 2. On, off, on at the same gains: three neighbouring comparisons. A working amplifier raises the level, by 7 to 14 dB
 *    (its gain on the antenna's noise and signals, the receiver's own noise made after it staying the same). A dead one
 *    passes nothing: the signals vanish and the level does not rise, it falls.
 *
 * - All three up by [WORKING_DB] or more: working. All three down by [GONE_DB] or more: dead (no working amplifier
 *   lowers the level at the same gains, and three alternations are no burst).
 * - All three [DEAD_RISE_DB] or less, the level no more than the receiver's noise: dead too, as long as the level with
 *   it off stood well above the converter's own noise, so the amplifier had something to raise: at [SURE_DBFS] or
 *   more, or [FLOOR_GAP_DB] over a look at the lowest gains. Not at the band's edges ([edge]: under 50 MHz, over
 *   5.5 GHz), where a working amplifier may add little: there only a fall is dead.
 * - Behind a receiver much noisier than the antenna ([faint]) a working amplifier lifts a quiet band by 1 to 6 dB only (4 dB at
 *   15 dB of noise figure, 1.6 at 20). A dead one may lift the receiver's own noise as much, so that alone proves nothing: all three
 *   up by [FAINT_DB] is working there only when the signals heard rise by the amplifier's gain too ([passes]).
 * - A dead verdict needs looks where the converter was not driven to full scale (it does not rise then, whatever
 *   comes in); short bursts that clip a little do not count.
 * - Anything else gets one more on / off round. All three looks with it on under all three with it off, be it by
 *   [EACH_DB]: it lowers the level. A working amplifier brings the antenna's noise and its own, never less than without
 *   it; a dead one keeps the antenna's out, which over 5 GHz is but a few tenths of a dB under the receiver's. It is of
 *   no use as it is: [GainSession] leaves it off, and calls it dead when a second test says the same. All three over
 *   by as much: it raises the level too little to be called working, but it passes what comes in.
 * - The rest is left unknown ([GainSession] tries again later).
 * - A level that still clips at the lowest gains it may use ends the test as unknown, with the amplifier never
 *   switched on into it.
 *
 * Each look waits behind a [GainFence] for samples taken at the new setting, then takes the 30th percentile of short
 * block powers: a burst that fills less than 70 % of the look does not move it. A setting the radio never confirms
 * ends the test as unknown, never as dead.
 */
class AmpTest(private val fence: GainFence, private val edge: Boolean = false, private val faint: Boolean = false) {
    enum class Verdict { Working, Dead, Lowers, Raises, Unknown }
    data class Setting(val lna: Int, val vga: Int, val amp: Boolean)

    var verdict: Verdict? = null
        private set
    /** What the radio must be set to now. */
    var setting = Setting(40, START_VGA, false)
        private set
    /** The gains of the on / off comparisons. */
    var lna = 40
        private set
    var vga = START_VGA
        private set
    /** The last looks there with the amplifier on and off, to start the automatic gain from. */
    val seenOn: GainMeasure? get() = looks.filterIndexed { k, _ -> k % 2 == 1 }.lastOrNull()
    val seenOff: GainMeasure? get() = looks.filterIndexed { k, _ -> k % 2 == 0 }.lastOrNull()
    /** One line on what was seen, for the debug log. */
    var log = ""
        private set

    private enum class Phase { Setup, Toggle, Floor }
    private var phase = Phase.Setup
    private val meter = GainMeter(0).apply { spectra = GainMeter.MAX_BLOCKS; keepBins = true }
    private var tries = 0
    private var phaseAt = 0L
    private val readings = ArrayList<Double>()
    /** What the last buffer of each of these held, and of the look just taken. */
    private val looks = ArrayList<GainMeasure?>()
    private var look: GainMeasure? = null
    private var clipOn = false
    /** Some look had the converter near full scale: no dead verdict from these. */
    private var clipAny = false
    private val blocks = DoubleArray(MAX_BLOCKS)
    private var nb = 0
    private var bn = 0
    private var bi = 0.0
    private var bq = 0.0
    private var bsq = 0.0
    private var clipped = 0L
    private var counted = 0L

    /** The first setting, at [nowNs]. */
    fun start(nowNs: Long): Setting = go(Setting(40, START_VGA, false), nowNs)

    private fun go(s: Setting, nowNs: Long): Setting {
        setting = s
        fence.arm(nowNs)
        phaseAt = nowNs
        nb = 0; bn = 0; bi = 0.0; bq = 0.0; bsq = 0.0; clipped = 0; counted = 0
        return s
    }

    private fun finish(v: Verdict, why: String): Setting? {
        verdict = v
        val levels = readings.joinToString("/") { "%.1f".format(it) }
        log = "Amplifier test at LNA $lna VGA $vga, off/on/off/on $levels dBFS: ${v.name.lowercase()}" + if (why.isEmpty()) "" else " ($why)"
        return null
    }

    /** Interleaved 8-bit I/Q; the next setting to apply, or null. [verdict] is set once it is over. */
    fun feed(buf: ByteArray, len: Int, nowNs: Long): Setting? {
        if (verdict != null) return null
        if (nowNs - phaseAt > PHASE_TIMEOUT_NS) return finish(Verdict.Unknown, "no samples")
        if (fence.hold(len, nowNs)) return null
        if (fence.timedOut) return finish(Verdict.Unknown, "setting not confirmed")
        var i = 0
        while (i + 1 < len && nb < MAX_BLOCKS) {
            val a = buf[i].toInt(); val b = buf[i + 1].toInt()
            bi += a; bq += b; bsq += a * a + b * b; bn++; counted++
            if (a >= 127 || a <= -127 || b >= 127 || b <= -127) clipped++
            if (bn == BLOCK) {
                val mi = bi / bn; val mq = bq / bn
                blocks[nb++] = 10 * log10(max(bsq / bn - mi * mi - mq * mq, 1e-6) / (128.0 * 128.0))
                bn = 0; bi = 0.0; bq = 0.0; bsq = 0.0
            }
            i += 4
        }
        if (nb < MIN_BLOCKS) return null
        meter.reset()
        look = meter.feed(buf, len, nowNs)
        val sorted = blocks.copyOf(nb).also { it.sort() }
        return next(sorted[(nb * 3) / 10], clipped.toDouble() / counted, nowNs)
    }

    private fun saturated(level: Double, clip: Double) = clip > HEAVY_CLIP || level > TARGET_DBFS + 12

    private fun next(level: Double, clip: Double, nowNs: Long): Setting? {
        val s = setting
        when (phase) {
            Phase.Setup -> {
                // Short bursts that clip do not matter (the percentile looks past them); a level that clips often does.
                if ((clip > HEAVY_CLIP || level > TARGET_DBFS + 6) && tries < 3 && s.lna + s.vga > 0) {
                    var v = s.vga - (Math.max(Math.ceil((level - TARGET_DBFS) / 2).toInt() * 2, 0) + if (clip > HEAVY_CLIP) 24 else 0)
                    var l = s.lna
                    while (v < 0 && l > 0) { l -= 8; v += 8 }
                    tries++
                    return go(Setting(l, v.coerceIn(0, 62), false), nowNs)
                }
                // Still too strong at the lowest gains it may use: no amplifier on into that, and no verdict.
                if (clip > HEAVY_CLIP || level > TARGET_DBFS + 6) {
                    lna = s.lna; vga = s.vga
                    readings += level; looks += look
                    return finish(Verdict.Unknown, "too strong to test")
                }
                if (level < TARGET_DBFS - 6 && s.vga < 62 && tries < 3) {
                    tries++
                    return go(Setting(s.lna, min(62, s.vga + Math.ceil((TARGET_DBFS - level) / 2).toInt() * 2), false), nowNs)
                }
                lna = s.lna; vga = s.vga
                readings += level; looks += look
                if (saturated(level, clip)) clipAny = true
                phase = Phase.Toggle
                return go(s.copy(amp = true), nowNs)
            }
            Phase.Toggle -> {
                readings += level; looks += look
                if (s.amp && clip > CLIP) clipOn = true
                if (saturated(level, clip)) clipAny = true
                if (readings.size % 2 == 1 || readings.size < 4) return go(s.copy(amp = !s.amp), nowNs)
                // The last four looks, off / on / off / on: three neighbouring comparisons.
                val r = readings.takeLast(4)
                val d = listOf(r[1] - r[0], r[1] - r[2], r[3] - r[2])
                if (d.min() >= WORKING_DB || (clipOn && d.min() >= 0) || (faint && d.min() >= FAINT_DB && passes())) return finish(Verdict.Working, "")
                if (d.max() <= -GONE_DB && !clipAny) return finish(Verdict.Dead, "the level falls with it on")
                if (d.max() <= DEAD_RISE_DB && !clipAny && !edge) {
                    // Far above any converter's own noise, the level had room to rise: no need to look at the floor.
                    if (min(r[0], r[2]) >= SURE_DBFS) return finish(Verdict.Dead, "it adds nothing")
                    phase = Phase.Floor
                    return go(Setting(0, 0, false), nowNs)
                }
                if (readings.size < 6) return go(s.copy(amp = false), nowNs)
                val (offs, ons) = readings.withIndex().partition { it.index % 2 == 0 }.let { (a, b) -> a.map { it.value } to b.map { it.value } }
                return when {
                    ons.max() <= offs.min() - EACH_DB -> finish(Verdict.Lowers, "a little less with it on, each time")
                    ons.min() >= offs.max() + EACH_DB -> finish(Verdict.Raises, "a little more with it on, each time")
                    else -> finish(Verdict.Unknown, "no clear answer")
                }
            }
            Phase.Floor -> {
                val off = readings.filterIndexed { k, _ -> k % 2 == 0 }.takeLast(2).min()
                val floor = "floor %.1f dBFS".format(level)
                return if (off >= level + FLOOR_GAP_DB) finish(Verdict.Dead, "it adds nothing, $floor") else finish(Verdict.Unknown, "too close to the $floor")
            }
        }
    }

    /**
     * Most of the signals that stand out in both looks with it on are up by [PASS_DB] or more on both with it off: it passes what comes in. A
     * dead one cannot do that, whatever it does to the receiver's own noise. False when there is none to tell by.
     */
    private fun passes(): Boolean {
        val (off, on, off2, on2) = looks.takeLast(4).map { it?.bins ?: return false }
        val heard = DoubleArray(on.size) { min(on[it], on2[it]) }
        val floor = heard.sorted()[heard.size / 2]
        // Not the first bins: the radio's own DC offset.
        val lines = (4 until heard.size - 3).filter { heard[it] > 10 * floor }
        val up = 10.0.pow(PASS_DB / 10)
        return lines.count { heard[it] >= up * max(off[it], off2[it]) } > lines.size / 2
    }

    companion object {
        /** Level aimed for with the amplifier off, dBFS. */
        const val TARGET_DBFS = -28.0
        const val START_VGA = 44
        /** An amplifier-off level this high is far above the 8-bit converter's own noise (about -44 dBFS). */
        const val SURE_DBFS = -32.0
        const val WORKING_DB = 4.0
        /** The same where [faint], with signals that rise by [PASS_DB]: a working one brings 1.6 dB at 20 dB of noise figure. */
        const val FAINT_DB = 1.0
        const val PASS_DB = 6.0
        const val DEAD_RISE_DB = 2.0
        const val GONE_DB = 5.0
        /** What a look varies by on steady noise is a tenth of this. */
        const val EACH_DB = 0.3
        const val FLOOR_GAP_DB = 8.0
        /** Clipped share that counts as clipping. */
        const val CLIP = 0.001
        const val HEAVY_CLIP = 0.1
        /** I/Q pairs per block (one pair in two is counted). */
        const val BLOCK = 512
        const val MIN_BLOCKS = 64
        const val MAX_BLOCKS = 256
        const val PHASE_TIMEOUT_NS = 1_500_000_000L

        /**
         * Where the HackRF's amplifier (specified from 100 MHz to 6 GHz) may add only a few dB while working: the test
         * calls it dead there only when the level falls. [hz] 0: unknown.
         */
        fun edge(hz: Long): Boolean = shortWaves(hz) || hz > 5_500_000_000L

        /**
         * Where the HackRF's first mixer is in the path, which makes the receiver behind the amplifier noisy (12 to 22 dB); from 2170 to
         * 2740 MHz it is bypassed (7 dB). [hz] 0: unknown.
         */
        fun faint(hz: Long): Boolean = hz in 50_000_000L until 2_170_000_000L || hz in 2_740_000_001L..5_500_000_000L

        /** Where it may even take a little away. */
        fun shortWaves(hz: Long): Boolean = hz in 1 until 50_000_000L
    }
}
