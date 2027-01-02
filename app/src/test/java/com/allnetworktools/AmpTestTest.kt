package com.allnetworktools

import com.allnetworktools.data.sdr.AmpHealth
import com.allnetworktools.data.sdr.AmpTest
import com.allnetworktools.data.sdr.GainProfile
import com.allnetworktools.data.sdr.GainSession
import java.util.Random
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * A HackRF as the tools drive it: [rate] samples per second in 128 KB transfers, a setting that reaches the radio after
 * the UI thread and a coroutine ([uiS], random), then [pipe] transfers already queued with the old setting. The LNA and
 * VGA land first, the amplifier [ampLagS] later (two more control transfers), and the radio's word comes with the
 * amplifier, the last of the three (ManagedRadio).
 */
class HackRfRig(
    val fe: FakeFrontEnd,
    var lna: Int = 32,
    var vga: Int = 30,
    var wish: Boolean? = true,
    private val pipe: Int = 4,
    private val uiS: (Random) -> Double = { 0.005 + 0.06 * it.nextDouble() },
    seed: Long = 1,
    profile: GainProfile = GainProfile.Narrow,
    /** False: the radio never confirms a setting (held during a transmission). */
    var acks: Boolean = true,
    private val rate: Double = RATE,
    private val ampLagS: Double = 0.0,
    var hz: Long = 0L,
) {
    val session = GainSession(profile, hasAmp = true, pipelineBytes = 4L * BYTES, confirmed = true)
    var auto = true
    var t = 0.0
        private set
    val log = ArrayList<String>()
    /** When the test said what it found, and what. */
    var verdictAt = -1.0
        private set
    /** Changes of the total gain, with their time. */
    val totals = ArrayList<Pair<Double, Int>>()
    private val rnd = Random(seed * 31 + 7)
    private val fifo = ArrayDeque<ByteArray>()
    private val pending = ArrayList<Pair<Double, GainSession.Step>>()
    private val ampDue = ArrayList<Double>()
    private var ack = 0L

    init {
        fe.fastNoise = true
        fe.lna = lna; fe.vga = vga; fe.amp = session.ampOn(wish)
        session.log = { log += it; if (it.startsWith("Amplifier test")) verdictAt = t }
        session.start(lna, vga)
        totals += 0.0 to lna + vga
    }

    /** Runs until [until] seconds, [onTick] before each transfer. */
    fun run(until: Double, onTick: HackRfRig.() -> Unit = {}) {
        while (t < until) {
            onTick()
            val due = pending.filter { it.first <= t }
            pending.removeAll(due)
            for ((_, s) in due) {
                if (s.gains && auto) { lna = s.lna; vga = s.vga }
                fe.lna = lna; fe.vga = vga
                ampDue += t + ampLagS
                if (totals.last().second != lna + vga) totals += t to lna + vga
            }
            val amps = ampDue.filter { it <= t }
            if (amps.isNotEmpty()) {
                ampDue.removeAll(amps)
                fe.amp = session.ampOn(wish, auto)
                if (acks) ack = (t * 1e9).toLong()
            }
            fifo.addLast(fe.buffer(PAIRS))
            if (fifo.size > pipe) {
                val b = fifo.removeFirst()
                session.feed(b, b.size, (t * 1e9).toLong(), auto, wish, lna, vga, ack, hz)?.let { pending += (t + uiS(rnd)) to it }
            }
            t += PAIRS / rate
        }
    }

    /** Nothing happens for [s] seconds. */
    fun skip(s: Double) { t += s }

    /** Time after which the total gain stays within 4 dB of where it ends. */
    fun lockTime(): Double {
        val fin = totals.last().second
        return totals.lastOrNull { Math.abs(it.second - fin) > 4 }?.let { bad -> totals.first { it.first > bad.first }.first } ?: 0.0
    }

    companion object {
        const val RATE = 2e6
        const val PAIRS = 65536
        const val BYTES = 2 * PAIRS
    }
}

class AmpTestTest {
    @Before fun clean() { AmpHealth.reset() }
    @After fun reset() { AmpHealth.reset() }

    private val bands: List<Pair<String, FakeFrontEnd.() -> Unit>> = listOf(
        "quiet band" to {},
        "weak tone" to { tones += -100.0 to 0.1 },
        "strong signal" to { tones += -45.0 to 0.2 },
        "very strong signal" to { tones += -25.0 to 0.2 },
        "bursts" to { pulse = -40.0 to 0.15 },
        "HF noise" to { noiseDbm = -85.0 },
    )

    /** What the user asked for: a dead amplifier found at the start of Auto, in about a second, whatever the band. */
    @Test fun deadAmplifierFoundAtTheStart() {
        val times = ArrayList<Double>()
        for ((name, band) in bands) for (seed in 1L..2L) {
            AmpHealth.reset()
            val rig = HackRfRig(FakeFrontEnd(seed).apply { ampDead = true; band() }, seed = seed)
            rig.run(3.0)
            assertTrue("$name seed $seed: ${rig.log}", AmpHealth.dead)
            assertTrue("$name seed $seed: found at ${rig.verdictAt} s: ${rig.log}", rig.verdictAt < 1.3)
            assertFalse("off once dead", rig.fe.amp)
            times += rig.verdictAt
        }
        println("dead amplifier found in %.2f to %.2f s (mean %.2f)".format(times.min(), times.max(), times.average()))
    }

    /** Never a working amplifier called dead: any band, any delay, any draw. */
    @Test fun workingAmplifierNeverDead() {
        var working = 0
        var runs = 0
        val times = ArrayList<Double>()
        for ((name, band) in bands) for (seed in 1L..4L) for (pipe in listOf(2, 4)) {
            AmpHealth.reset()
            val rig = HackRfRig(FakeFrontEnd(seed).apply { band() }, seed = seed, pipe = pipe, uiS = { 0.15 * it.nextDouble() })
            rig.run(2.5)
            assertFalse("$name seed $seed pipe $pipe: ${rig.log}", AmpHealth.dead)
            assertTrue("$name: ${rig.log}", rig.verdictAt in 0.0..2.5)
            runs++
            if (rig.log.any { it.endsWith(": working") }) { working++; times += rig.verdictAt }
        }
        println("working amplifier: $working of $runs called working, in %.2f to %.2f s".format(times.min(), times.max()))
        assertTrue("$working of $runs", working >= runs * 9 / 10)
    }

    /** A weak amplifier (6 dB) or a useless one (0 dB): never dead when it still lifts the level a little. */
    @Test fun weakAmplifierIsNotDead() {
        for (seed in 1L..4L) {
            AmpHealth.reset()
            val rig = HackRfRig(FakeFrontEnd(seed).apply { ampDb = 6.0; tones += -90.0 to 0.1 }, seed = seed)
            rig.run(3.0)
            assertFalse("seed $seed: ${rig.log}", AmpHealth.dead)
        }
    }

    /** Signals that come and go during the test (a retune, a transmitter keying up): the alternation sees through them. */
    @Test fun changingBandDuringTheTest() {
        for (seed in 1L..10L) {
            AmpHealth.reset()
            val r = Random(seed)
            val at = 0.1 + r.nextDouble()
            val strong = -50.0 + 20 * r.nextDouble() to 0.3
            val rig = HackRfRig(FakeFrontEnd(seed).apply { if (seed % 2 == 0L) tones += strong }, seed = seed)
            rig.run(3.0) { if (t >= at) { if (seed % 2 == 0L) fe.tones -= strong else if (strong !in fe.tones) fe.tones += strong } }
            assertFalse("seed $seed change at $at: ${rig.log}", AmpHealth.dead)
        }
    }

    /** A setting the radio never confirms (held during a transmission) ends as unknown, never as dead. */
    @Test fun unconfirmedSettingsAreNotDead() {
        val rig = HackRfRig(FakeFrontEnd(3).apply { ampDead = true }, acks = false)
        rig.run(4.0)
        assertFalse(rig.log.toString(), AmpHealth.dead)
        assertTrue(rig.log.toString(), rig.log.any { "unknown" in it })
    }

    /** The user moves a slider during the test: it stops there, the amplifier back as the user wants it. */
    @Test fun manualGainStopsTheTest() {
        val rig = HackRfRig(FakeFrontEnd(4).apply { ampDead = true })
        rig.run(0.3)
        assertTrue(rig.session.testing)
        rig.auto = false
        rig.run(3.0)
        assertFalse(rig.session.testing)
        assertFalse(AmpHealth.dead)
        assertTrue(rig.fe.amp)
    }

    /** "Try again" on a dead amplifier: tested again at once, and found dead again within a second or so. */
    @Test fun retryTestsAgainAtOnce() {
        val rig = HackRfRig(FakeFrontEnd(5).apply { ampDead = true; tones += -70.0 to 0.1 })
        rig.run(3.0)
        assertTrue(AmpHealth.dead)
        AmpHealth.reset()
        val from = rig.t
        rig.run(from + 3.0)
        assertTrue(rig.log.toString(), AmpHealth.dead)
        assertTrue("again at ${rig.verdictAt - from} s", rig.verdictAt - from < 1.3)
    }

    /** No amplifier wanted (ADS-B, the spectrum): no test, the amplifier stays off. */
    @Test fun noTestWithoutTheAmplifier() {
        val rig = HackRfRig(FakeFrontEnd(6), wish = false)
        rig.run(2.0) { assertFalse(fe.amp) }
        assertTrue(rig.log.isEmpty())
    }

    /** After the test the automatic gain starts from what the test measured: it locks within about two seconds of the start. */
    @Test fun gainLocksSoonAfterTheTest() {
        for ((name, band) in bands.take(3)) {
            AmpHealth.reset()
            val rig = HackRfRig(FakeFrontEnd(7).apply { tones += -128.0 to 0.1; band() })
            rig.run(15.0)
            println("$name: test ${"%.2f".format(rig.verdictAt)} s, gain locked at ${"%.2f".format(rig.lockTime())} s, ${rig.totals}")
            assertTrue("$name: ${rig.totals}", rig.lockTime() < 2.5)
            assertTrue(rig.fe.clipShare() < 0.0005)
        }
    }

    /** The amplifier dies mid-session from a strong signal (a nearby transmitter): found again a few seconds later. */
    @Test fun amplifierKilledByAStrongSignalIsFound() {
        val rig = HackRfRig(FakeFrontEnd(8).apply { tones += -70.0 to 0.1 })
        rig.run(10.0)
        assertFalse(AmpHealth.dead)
        val burst = -5.0 to 0.3
        rig.run(11.0) { if (burst !in fe.tones) fe.tones += burst }
        rig.fe.tones -= burst
        rig.fe.ampDead = true
        rig.run(20.0)
        assertTrue(rig.log.toString(), AmpHealth.dead)
        assertTrue("found at ${rig.verdictAt}", rig.verdictAt < 16.0)
    }

    /** The same in a tool that leaves short bursts to clip: no cut of the gain tells of them, and the amplifier is tested again all the same. */
    @Test fun amplifierKilledByABurstLeftToClipIsFound() {
        val rig = HackRfRig(FakeFrontEnd(8).apply { tones += -70.0 to 0.1 }, profile = GainProfile.Data)
        rig.run(10.0)
        assertFalse(AmpHealth.dead)
        val burst = -5.0 to 0.3137
        rig.run(11.0) { if (burst !in fe.tones) fe.tones += burst }
        rig.fe.tones -= burst
        rig.fe.ampDead = true
        rig.run(20.0)
        assertTrue(rig.log.toString(), AmpHealth.dead)
        assertTrue("found at ${rig.verdictAt}", rig.verdictAt < 16.0)
    }

    /** The test alone, at once (no queue, no delay): its verdicts on a dead and a working amplifier. */
    @Test fun testAloneOnASimpleFrontEnd() {
        for (dead in listOf(true, false)) {
            val fe = FakeFrontEnd(9).apply { ampDead = dead }
            val t = AmpTest(com.allnetworktools.data.sdr.GainFence())
            var s: AmpTest.Setting? = t.start(0)
            var ns = 0L
            while (t.verdict == null && ns < 5_000_000_000L) {
                s?.let { fe.lna = it.lna; fe.vga = it.vga; fe.amp = it.amp }
                val b = fe.buffer(HackRfRig.PAIRS)
                s = t.feed(b, b.size, ns)
                ns += 32_768_000L
            }
            assertEquals(t.log, if (dead) AmpTest.Verdict.Dead else AmpTest.Verdict.Working, t.verdict)
        }
    }

    /**
     * At 20 MS/s (Spectrum) a look lasts a few ms, so an amplifier that lands 5 ms after the LNA and VGA would leave the
     * "on" looks full of amplifier-off samples if the measuring opened on the LNA: a working one is never called dead.
     */
    @Test fun workingAmplifierAt20MspsWithALateAmplifier() {
        for ((name, band) in bands.take(3)) for (seed in 1L..2L) {
            AmpHealth.reset()
            val rig = HackRfRig(FakeFrontEnd(seed).apply { band() }, seed = seed, rate = 20e6, ampLagS = 0.005)
            rig.run(2.0)
            assertFalse("$name seed $seed: ${rig.log}", AmpHealth.dead)
            assertTrue("$name seed $seed: ${rig.log}", rig.log.any { it.endsWith(": working") })
        }
    }

    /**
     * A transmitter nearby that keys up every 12 s and overloads the front end: the amplifier is checked again at most
     * once a minute, and the automatic gain carries on through that check with its memory of the overloads.
     */
    @Test fun repeatedOverloadsDoNotRetestOverAndOver() {
        val rig = HackRfRig(FakeFrontEnd(11).apply { tones += -70.0 to 0.1 })
        val burst = -20.0 to 0.3
        rig.run(5.0)
        val first = rig.session.loop
        rig.run(125.0) { val on = (t % 12.0) < 1.0; if (on && burst !in fe.tones) fe.tones += burst else if (!on) fe.tones -= burst }
        val tests = rig.log.count { it.startsWith("Amplifier test") }
        assertTrue("$tests tests: ${rig.log}", tests in 2..3)
        assertTrue("the automatic gain kept", rig.session.loop === first)
        assertFalse(AmpHealth.dead)
    }

    /** A test with no answer (settings not confirmed at first) is tried again a few seconds later: a dead amplifier is found. */
    @Test fun unknownIsTriedAgain() {
        val rig = HackRfRig(FakeFrontEnd(12).apply { ampDead = true; tones += -70.0 to 0.1 }, acks = false)
        rig.run(2.5)
        assertTrue(rig.log.toString(), rig.log.any { "unknown" in it })
        assertFalse(AmpHealth.dead)
        rig.acks = true
        rig.run(10.0)
        assertTrue(rig.log.toString(), AmpHealth.dead)
    }

    /** Too strong even at the lowest gains: no verdict, and the amplifier is never switched on into it. */
    @Test fun tooStrongToTestIsUnknown() {
        val fe = FakeFrontEnd(13).apply { tones += -5.0 to 0.2 }
        val t = AmpTest(com.allnetworktools.data.sdr.GainFence())
        var s: AmpTest.Setting? = t.start(0)
        var ns = 0L
        while (t.verdict == null && ns < 5_000_000_000L) {
            s?.let { fe.lna = it.lna; fe.vga = it.vga; fe.amp = it.amp; assertFalse("amplifier on at ${it.lna}/${it.vga}", it.amp) }
            val b = fe.buffer(HackRfRig.PAIRS)
            s = t.feed(b, b.size, ns)
            ns += 32_768_000L
        }
        assertEquals(t.log, AmpTest.Verdict.Unknown, t.verdict)
    }

    /** What a real dead amplifier gave, off and on in turn: over 5.5 GHz, or among bursts that clip, where "adds nothing" is no proof. */
    @Test fun aLittleLessEachTimeIsUseless() {
        val real = listOf(
            Triple(listOf(-30.3, -31.9, -22.6, -31.5, -30.1, -32.0), false, AmpTest.Verdict.Lowers),
            Triple(listOf(-28.1, -28.6, -28.1, -28.7, -28.1, -28.6), true, AmpTest.Verdict.Lowers),
            Triple(listOf(-29.7, -30.2, -29.7, -30.1, -29.7, -30.2), true, AmpTest.Verdict.Lowers),
            Triple(listOf(-28.1, -27.4, -28.0, -27.5, -28.1, -27.6), true, AmpTest.Verdict.Raises),
            // And what is no proof: no change, one look the other way.
            Triple(listOf(-28.1, -28.1, -28.1, -28.1, -28.1, -28.1), true, AmpTest.Verdict.Unknown),
            Triple(listOf(-28.1, -28.6, -28.1, -27.9, -28.1, -28.6), true, AmpTest.Verdict.Unknown),
        )
        val rnd = Random(15)
        for ((levels, edge, verdict) in real) {
            val t = AmpTest(com.allnetworktools.data.sdr.GainFence(), edge)
            t.start(0)
            var look = 0
            var ns = 0L
            while (t.verdict == null && ns < 5_000_000_000L) {
                val sd = 128 * Math.pow(10.0, levels[look] / 20) / Math.sqrt(2.0)
                // The third look of the first one had bursts at full scale, a sixth of the time.
                val b = ByteArray(HackRfRig.BYTES) { i -> if (!edge && look == 2 && i / 2048 % 6 == 0) 127 else Math.round(sd * rnd.nextGaussian()).toInt().coerceIn(-127, 127).toByte() }
                if (t.feed(b, b.size, ns) != null) look++
                ns += 32_768_000L
            }
            assertEquals("$levels: ${t.log}", verdict, t.verdict)
        }
    }

    /** Over 5 GHz the receiver's own noise covers the antenna's: a dead amplifier is left off after one test, and dead after two. */
    @Test fun uselessIsLeftOffThenDead() {
        val rig = HackRfRig(FakeFrontEnd(16).apply { ampDead = true; rxNf = 10.0 }, hz = 5_785_000_000L)
        rig.run(4.0)
        assertTrue(rig.log.toString(), rig.log.single().contains(": lowers"))
        assertFalse(AmpHealth.dead)
        assertFalse("left off meanwhile", rig.fe.amp)
        assertTrue("by hand it obeys", rig.session.ampOn(true, auto = false))
        rig.run(9.0)
        assertTrue(rig.log.toString(), AmpHealth.dead)
        assertFalse(rig.fe.amp)
        // Found working the second time, it is back on.
        AmpHealth.reset()
        val other = HackRfRig(FakeFrontEnd(17).apply { ampDead = true; rxNf = 10.0 }, hz = 5_785_000_000L)
        other.run(4.0)
        assertFalse(other.fe.amp)
        other.fe.ampDead = false
        other.run(9.0)
        assertFalse(other.log.toString(), AmpHealth.dead)
        assertTrue(other.log.toString(), other.fe.amp)
    }

    /** Twice, but not in a row, and an amplifier that raises the level at last, be it a little: on, and not dead. */
    @Test fun uselessIsNotForGood() {
        val rig = HackRfRig(FakeFrontEnd(20).apply { ampDead = true; rxNf = 10.0 }, hz = 5_785_000_000L)
        rig.run(4.0)
        rig.fe.ampDead = false; rig.fe.ampDb = 2.0
        rig.run(8.0)
        assertTrue(rig.log.toString(), rig.log.size == 2 && rig.log[1].contains(": raises"))
        assertTrue(rig.fe.amp)
        rig.fe.ampDead = true
        rig.run(14.5)
        assertTrue(rig.log.toString(), rig.log.size == 3 && rig.log[2].contains(": lowers"))
        assertFalse(rig.fe.amp)
        assertFalse(AmpHealth.dead)
        // Asked for again, it is on until a test says otherwise.
        rig.fe.ampDead = false; rig.fe.ampDb = 0.0
        AmpHealth.reset()
        rig.run(17.5)
        assertTrue(rig.log.toString(), rig.log.size == 4 && rig.log[3].contains(": unknown"))
        assertTrue(rig.fe.amp)
    }

    /** Under 50 MHz a working amplifier may lose a little too: left off there, never called dead, and tested again at once elsewhere. */
    @Test fun uselessOnShortWavesIsNotDead() {
        val rig = HackRfRig(FakeFrontEnd(18).apply { ampDead = true; rxNf = 10.0 }, hz = 7_100_000L)
        rig.run(9.0)
        assertTrue(rig.log.toString(), rig.log.single().contains(": lowers"))
        rig.skip(60.0)
        rig.run(72.0)
        assertTrue(rig.log.toString(), rig.log.size == 2 && rig.log[1].contains(": lowers"))
        assertFalse(AmpHealth.dead)
        assertFalse(rig.fe.amp)
        rig.hz = 433_000_000L; rig.fe.ampDead = false
        rig.run(75.0)
        assertTrue(rig.log.toString(), rig.log.size == 3 && rig.log[2].contains(": working"))
        assertTrue(rig.fe.amp)
    }

    /** A working amplifier at the band's top, however little it adds, never lowers the level. */
    @Test fun aWorkingAmplifierNeverLowers() {
        for (db in listOf(0.0, 1.0, 3.0, 7.0)) for (nf in listOf(6.0, 10.0, 15.0)) for (seed in 1L..2L) {
            AmpHealth.reset()
            val rig = HackRfRig(FakeFrontEnd(seed).apply { ampDb = db; rxNf = nf; if (seed == 2L) pulse = -45.0 to 0.15 }, seed = seed, hz = 5_785_000_000L)
            rig.run(1.5)
            assertTrue("$db dB, $nf dB, seed $seed: ${rig.log}", rig.log.size == 1 && !rig.log[0].contains(": lowers") && !AmpHealth.dead)
        }
    }

    /** A tool that steers its gains: no automatic gain after the test, and no amplifier without a sign that it passes something. */
    @Test fun steeredToolsKeepTheirGains() {
        for ((ampDb, on) in listOf(14.0 to true, 3.0 to true, 0.0 to false)) {
            AmpHealth.reset()
            val rig = HackRfRig(FakeFrontEnd(19).apply { this.ampDb = ampDb; tones += -60.0 to 0.1 }, hz = 5_785_000_000L)
            rig.session.steered = true
            rig.run(4.0)
            assertTrue(rig.log.toString(), rig.verdictAt in 0.0..2.0)
            assertTrue("no gain set after the test: ${rig.totals}", rig.totals.last().first <= rig.verdictAt)
            assertEquals("$ampDb dB: ${rig.log}", on, rig.fe.amp)
            assertFalse(AmpHealth.dead)
        }
        // One that dies later on is found out too.
        AmpHealth.reset()
        val rig = HackRfRig(FakeFrontEnd(21).apply { tones += -60.0 to 0.1 }, hz = 2_490_000_000L)
        rig.session.steered = true
        rig.run(4.0)
        assertTrue(rig.log.toString(), rig.fe.amp)
        rig.fe.ampDead = true
        rig.skip(300.0)
        rig.run(308.0)
        assertTrue(rig.log.toString(), AmpHealth.dead)
        assertFalse(rig.fe.amp)
    }

    /** By hand, on a radio that hops: a busy channel now and a quiet one then say nothing of the amplifier. */
    @Test fun hopsAreNotCompared() {
        for (steered in listOf(true, false)) {
            AmpHealth.reset()
            val rig = HackRfRig(FakeFrontEnd(22), lna = 8, vga = 20, hz = 2_490_000_000L)
            rig.session.steered = steered
            rig.auto = false
            var probes = 0
            // Whatever the radio is doing, the quiet channel is heard with the amplifier on, the busy one without.
            rig.run(40.0) { fe.tones.clear(); if (session.probeOff) { probes++; fe.tones += -30.0 to 0.1 } }
            assertEquals("steered $steered, $probes probes: ${rig.log}", !steered, AmpHealth.dead)
            assertEquals(!steered, probes > 0)
        }
    }

    /**
     * A receiver as noisy as the HackRF One measured over the air (17 to 22 dB with the amplifier off), behind a working amplifier (11 dB, 5.5 dB
     * of noise figure): the band rises by 1 to 3 dB only. It was called dead from 19 dB on, 12 times in 12, and 8 to 10 dB were lost for the
     * session. One signal that rises by the amplifier's gain tells it from a dead one.
     */
    @Test fun worksBehindANoisyReceiver() {
        for (nf in listOf(17.0, 19.0, 20.0)) for (seed in 1L..4L) {
            AmpHealth.reset()
            val rig = HackRfRig(FakeFrontEnd(seed).apply { ampDb = 11.0; ampNf = 5.5; rxNf = nf; tones += -108.0 to 0.1137 }, seed = seed, hz = 868_000_000L)
            rig.run(1.7)
            assertFalse("$nf dB, seed $seed: ${rig.log}", AmpHealth.dead)
            assertTrue("$nf dB, seed $seed: ${rig.log}", rig.log.single().contains(": working"))
        }
    }

    /** The same with a dead one, quiet band or not: dead at the first test, as quickly as where the receiver is quiet, and never on again. */
    @Test fun deadBehindANoisyReceiver() {
        for ((name, band) in bands) for ((hz, nf) in listOf(433_000_000L to 12.0, 868_000_000L to 20.0, 2_450_000_000L to 7.0)) {
            AmpHealth.reset()
            val rig = HackRfRig(FakeFrontEnd(hz / 1_000_000).apply { ampDead = true; rxNf = nf; band() }, seed = hz / 1_000_000, hz = hz)
            rig.run(1.7)
            assertTrue("$name, $nf dB: ${rig.log}", AmpHealth.dead)
            assertTrue("$name, $nf dB: found at ${rig.verdictAt} s: ${rig.log}", rig.verdictAt < 1.3)
            rig.run(4.0) { assertFalse(fe.amp) }
        }
    }

    /**
     * A dead one that changes the receiver's own noise, as a real one did by half a decibel: dead all the same at the first test up to 2 dB,
     * and never called working, signals in the band or not, steady or not.
     */
    @Test fun deadOneThatLiftsTheNoiseIsNeverWorking() {
        for (rise in listOf(0.7, 1.3, 1.8, 2.5, 3.5)) for (signal in listOf(null, -95.0, -60.0)) for (seed in 1L..2L) {
            AmpHealth.reset()
            val fe = FakeFrontEnd(seed).apply {
                ampDead = true; deadRiseDb = rise; rxNf = 17.0
                signal?.let { tones += it to 0.1137 }
                if (seed == 2L && signal != null) pulse = signal to 0.31
            }
            val rig = HackRfRig(fe, seed = seed, hz = 868_000_000L)
            rig.run(4.0)
            if (rise < 2) assertTrue("$rise dB, signal $signal: ${rig.log}", AmpHealth.dead && rig.verdictAt < 1.3)
            assertFalse("$rise dB, signal $signal: ${rig.log}", rig.log.any { it.contains(": working") })
        }
    }

    /** At the band's edges a working amplifier may add little: "adds nothing" is no proof there, a fall still is. */
    @Test fun bandEdgesNeedAFall() {
        assertTrue(AmpTest.edge(7_000_000L))
        assertTrue(AmpTest.edge(5_800_000_000L))
        assertFalse(AmpTest.edge(0L))
        assertFalse(AmpTest.edge(433_000_000L))
        for ((ampDb, dead) in listOf(1.0 to false, 14.0 to true)) {
            val fe = FakeFrontEnd(14).apply { if (dead) ampDead = true else this.ampDb = ampDb; tones += -60.0 to 0.1 }
            val t = AmpTest(com.allnetworktools.data.sdr.GainFence(), edge = true)
            var s: AmpTest.Setting? = t.start(0)
            var ns = 0L
            while (t.verdict == null && ns < 5_000_000_000L) {
                s?.let { fe.lna = it.lna; fe.vga = it.vga; fe.amp = it.amp }
                val b = fe.buffer(HackRfRig.PAIRS)
                s = t.feed(b, b.size, ns)
                ns += 32_768_000L
            }
            assertEquals(t.log, if (dead) AmpTest.Verdict.Dead else AmpTest.Verdict.Raises, t.verdict)
        }
    }
}
