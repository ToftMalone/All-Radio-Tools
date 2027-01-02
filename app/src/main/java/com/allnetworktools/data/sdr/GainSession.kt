package com.allnetworktools.data.sdr

/**
 * A tool's gain on the radio's sample thread: the automatic gain ([AutoGain]), the amplifier's test when it starts
 * ([AmpTest]) and the amplifier's watch ([AmpCheck]). Clock-free and free of Android, so the whole sequence is tested
 * against a simulated front end; the screen's [com.allnetworktools.ui.pages.sdr.SdrGain] posts what it returns.
 *
 * - In Auto, on a radio with the HackRF's amplifier switch ([hasAmp]) and the amplifier wanted, the amplifier is tested
 *   first, at reception start, when Auto is switched on, when the user switches the amplifier on and after "try
 *   again"; then the automatic gain starts from the gain the test's levels ask for, with a short acquisition. A test
 *   found working less than [RECHECK_S] ago is not run again on a mere restart.
 * - It is checked again after a transmission ([retest]), a few seconds after a heavy overload (at most once per
 *   [RETEST_GAP_S]) and after a test that found no clear answer (5 s, 20 s, then every [RETEST_GAP_S]). The running
 *   automatic gain carries on after these, with its memory of overloads, unless the amplifier is found dead.
 * - One that only lowers the level is left off in Auto until a test finds that it helps, or the user asks for it again,
 *   and is dead the second time in a row.
 * - Nothing the test or a probe does reaches the automatic gain's measurements.
 * - By hand, the amplifier is watched by [AmpCheck], unless the tool hops ([steered]).
 *
 * [scale], [pipelineBytes] and [confirmed] go to [AutoGain]; [confirmed]: the caller passes the radio's word that a
 * setting reached it (`ackNs` in [feed]).
 */
class GainSession(
    profile: GainProfile,
    private val hasAmp: Boolean,
    private val scale: Double = 1.0,
    private val pipelineBytes: Long = 0,
    private val confirmed: Boolean = false,
) {
    /** What to set: the gains (when [gains], to show and apply), and the amplifier through [ampOn]. */
    data class Step(val lna: Int, val vga: Int, val gains: Boolean)

    var profile = profile
        set(v) { field = v; loop?.reprofile(v) }

    /** The running automatic gain. */
    @Volatile var loop: AutoGain? = null
        private set

    /** The amplifier as the test sets it, while it runs. */
    @Volatile var testAmp: Boolean? = null
        private set

    /** Off for a moment while [AmpCheck] measures without it. */
    @Volatile var probeOff = false
        private set

    /** The radio hops, and in Auto the tool sets the gains itself: the amplifier is tested here all the same, but no automatic gain runs. */
    @Volatile var steered = false

    /** Debug lines (the test's verdict). */
    var log: (String) -> Unit = {}

    @Volatile private var restart: Pair<Int, Int>? = null
    /** A test that starts the automatic gain afresh (the amplifier switched on, "try again"). */
    @Volatile private var forced = false
    /** A check the running automatic gain carries on after (a transmission, a heavy overload, a retry). */
    @Volatile private var recheck = false
    private var keepLoop = false
    @Volatile private var test: AmpTest? = null
    private var testFence: GainFence? = null
    private var wantTest = false
    private var lastTestAt = -1e9
    private var seenRetries = AmpHealth.retries
    private var lastWish: Boolean? = null
    private var ackSeen = Long.MIN_VALUE
    private var heavyAt = -1.0
    private var lastHeavyTestAt = -1e9
    private var unknowns = 0
    private var retryAt = -1.0
    /** Where the test runs, or ran last. */
    private var testHz = 0L
    /** Of no use as far as the tests tell, though not known to be dead: left off in Auto. */
    @Volatile private var useless = false
    /** Tests in a row that found it only lowers the level. */
    private var lowers = 0
    private val ampCheck = AmpCheck()

    /** What the radio's amplifier must be: the test's setting, else the user's choice unless found dead, of no use or probed. */
    fun ampOn(wish: Boolean?, auto: Boolean = true): Boolean = (testAmp ?: (wish == true && !probeOff && !(auto && useless))) && !AmpHealth.dead

    /** Reception starts, or Auto is switched on: a fresh automatic gain from these gains, the amplifier tested first. */
    fun start(lna: Int, vga: Int) { restart = lna to vga }

    /** Test the amplifier again (after a transmission). */
    fun retest() { recheck = true }

    /** Whether the amplifier test is running. */
    val testing: Boolean get() = test != null

    private fun newLoop(lna: Int, vga: Int, seeded: Boolean = false) =
        AutoGain(profile, lna, vga, scale, pipelineBytes, confirmed, seeded)

    /**
     * Samples on the radio's thread. [auto]: the gain is automatic; [wish]: the amplifier the user wants (null: not
     * offered); [lna], [vga]: the gains in use; [ackNs]: when the radio last took a setting; [hz]: the frequency the
     * radio is tuned to (0: unknown).
     */
    fun feed(buf: ByteArray, len: Int, nowNs: Long, auto: Boolean, wish: Boolean?, lna: Int, vga: Int, ackNs: Long = 0L, hz: Long = 0L): Step? {
        val now = nowNs / 1e9
        restart?.let { (l, v) ->
            restart = null
            loop = newLoop(l, v)
            wantTest = true
            unknowns = 0; retryAt = -1.0; useless = false; lowers = 0
            test?.let { test = null; testAmp = null; testFence = null }
        }
        if (ackNs != ackSeen) { ackSeen = ackNs; loop?.applied(ackNs); testFence?.applied(ackNs) }
        val amped = hasAmp && wish != null
        if (amped) {
            // Asked for again, or no longer on short waves, where a working one may lower the level too: what the last tests
            // said does not count any more.
            if (AmpHealth.retries != seenRetries || (wish == true && lastWish == false) || (useless && AmpTest.shortWaves(testHz) && !AmpTest.shortWaves(hz))) {
                forced = true; useless = false; lowers = 0
            }
            seenRetries = AmpHealth.retries
            lastWish = wish
        }

        test?.let { t ->
            // The user took the gain in hand, or no longer wants the amplifier: the test stops there.
            if (!auto || wish != true || AmpHealth.dead) {
                test = null; testAmp = null; testFence = null
                loop?.hold(nowNs)
                return Step(lna, vga, false)
            }
            val s = t.feed(buf, len, nowNs)
            if (t.verdict != null) return finish(t, nowNs, lna, vga)
            if (s != null) { testAmp = s.amp; return Step(s.lna, s.vga, true) }
            return null
        }
        if (amped && auto && wish == true && !AmpHealth.dead) {
            if (retryAt > 0 && now >= retryAt) { retryAt = -1.0; recheck = true }
        }
        if (amped && auto && wish == true && !AmpHealth.dead && (wantTest || forced || recheck) && now - lastTestAt > 0.5) {
            val recent = now - AmpHealth.workingAt < RECHECK_S
            val go = forced || recheck || !recent
            keepLoop = !wantTest && !forced && loop != null
            wantTest = false; forced = false; recheck = false
            if (go) {
                val f = GainFence(pipelineBytes, confirmed)
                val t = AmpTest(f, AmpTest.edge(hz), AmpTest.faint(hz))
                testHz = hz
                testFence = f
                test = t
                val s = t.start(nowNs)
                testAmp = s.amp
                return Step(s.lna, s.vga, true)
            }
        }

        // Not where the radio hops: the levels it would compare are those of different channels.
        if (amped && !steered) {
            val a = ampCheck.feed(buf, len, now, ampOn(wish, auto), lna, vga, mayProbe = !auto)
            if (a != AmpCheck.Action.None) {
                probeOff = a == AmpCheck.Action.ProbeOff
                if (a == AmpCheck.Action.Dead) log("Amplifier found dead: much less signal with it on than off, ${AmpCheck.STRIKES} times")
                loop?.hold(nowNs)
                return Step(lna, vga, false)
            }
        }
        if (!auto || probeOff || steered) return null
        val l = loop ?: return null
        val step = l.feed(buf, len, nowNs)
        if (amped && wish == true && !AmpHealth.dead) watch(l, step != null, now)
        return step?.let { Step(it.first, it.second, true) }
    }

    /** Signs, while the automatic gain runs, that the amplifier may have died since its test. */
    private fun watch(l: AutoGain, moved: Boolean, now: Double) {
        val lp = l.loop
        // Strong signals are what kill it: a heavy overload, then a test once 3 s pass without another, at most once
        // per [RETEST_GAP_S] (a transmitter that keys up again and again must not cost a deaf second each time).
        // A burst left to clip counts too, from where the estimate of how far over it went is near its end.
        if (moved && lp.reason == "overload" && lp.lastCutDb >= 12 || lp.rodeDb >= RODE_DB) heavyAt = now
        if (heavyAt > 0 && now - heavyAt > 3) {
            heavyAt = -1.0
            if (now - lastTestAt > 10 && now - lastHeavyTestAt > RETEST_GAP_S) { lastHeavyTestAt = now; recheck = true }
        }
    }

    private fun finish(t: AmpTest, nowNs: Long, lna: Int, vga: Int): Step {
        val now = nowNs / 1e9
        test = null; testAmp = null; testFence = null
        lastTestAt = now
        log(t.log)
        val wasUseless = useless
        if (t.verdict != AmpTest.Verdict.Lowers) lowers = 0
        when (t.verdict) {
            AmpTest.Verdict.Dead -> { AmpHealth.markDead(); unknowns = 0; retryAt = -1.0 }
            // Nothing watches it in a tool that steers its own gains: tested again now and then.
            AmpTest.Verdict.Working -> { AmpHealth.workingAt = now; useless = false; unknowns = 0; retryAt = if (steered) now + STEERED_GAP_S else -1.0 }
            AmpTest.Verdict.Lowers -> {
                useless = true
                AmpHealth.workingAt = -1e9
                if (AmpTest.shortWaves(testHz)) retryAt = now + RETEST_GAP_S
                else if (++lowers >= 2) { AmpHealth.markDead(); retryAt = -1.0 } else retryAt = now + 5.0
            }
            // No clear answer: tried again soon, then now and then, so a dead amplifier is not left on for good. A tool
            // that steers its own gains does without it meanwhile, unless it was seen passing something: a dead one would
            // deafen it.
            else -> {
                if (t.verdict == AmpTest.Verdict.Raises) useless = false else if (steered) useless = true
                unknowns++
                retryAt = now + when (unknowns) { 1 -> 5.0; 2 -> 20.0; else -> RETEST_GAP_S }
            }
        }
        if (steered) return Step(lna, vga, false)
        val old = loop
        // A check while the automatic gain ran: it carries on from its own gains, with what it learnt of the band
        // (overload ceilings, bursts), unless the amplifier it worked with is gone, or back.
        if (keepLoop && old != null && !AmpHealth.dead && useless == wasUseless) {
            old.hold(nowNs)
            val (l, v) = old.current
            return Step(l, v, true)
        }
        // The automatic gain starts where the test's last look says it will end.
        val look = if (AmpHealth.dead || useless) t.seenOff else t.seenOn ?: t.seenOff
        val start = if (look != null) {
            val max = profile.lnaCap / 8 * 8 + 62
            (t.lna + t.vga + Math.floor(GainLoop.missing(look, profile) / scale).toInt()).coerceIn(0, max)
        } else old?.current?.let { it.first + it.second } ?: (t.lna + t.vga)
        val (sl, sv) = AutoGain.split(start, profile.lnaCap)
        val l = newLoop(sl, sv, seeded = look != null)
        l.hold(nowNs)
        loop = l
        return Step(sl, sv, true)
    }

    companion object {
        /** A working amplifier is not tested again on a restart within this many seconds. */
        const val RECHECK_S = 30.0
        /** Least time between tests the watch asks for. */
        const val RETEST_GAP_S = 60.0
        const val STEERED_GAP_S = 300.0
        /** A burst left to clip that went this far over full scale (-40 dBm and up in a quiet band) may have harmed the amplifier. */
        const val RODE_DB = 25.0
    }
}
