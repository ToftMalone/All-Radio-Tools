package com.allnetworktools

import com.allnetworktools.data.sdr.Fft
import com.allnetworktools.data.sdr.FloorGain
import com.allnetworktools.data.sdr.FloorMeter
import com.allnetworktools.data.sdr.OfdmReceiver
import com.allnetworktools.data.sdr.PadPlan
import com.allnetworktools.data.sdr.SampleClock
import com.allnetworktools.data.sdr.Stays
import com.allnetworktools.data.sdr.Wifi80211
import com.allnetworktools.data.sdr.XboxRadio
import com.allnetworktools.data.sdr.XboxWatch
import java.util.Random
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A HackRF moved by [plan] at 20 MS/s, in a time of its own. A request takes a while; the radio moves during it ([old]
 * firmwares) or after it has answered, is on the way for a moment and loses samples there; the samples come in 128 KB
 * transfers, some of them late. [air] writes the samples taken from a time on, on a channel (null: on the way).
 */
private class HopRig(
    seed: Long, private val plan: PadPlan, private val gains: FloorGain, private val old: Boolean,
    private val air: (channel: Int?, fromNs: Long, pairs: Int, gain: Int, out: ByteArray, at: Int) -> Unit,
    private val part: (Stay, ByteArray, Int, Int) -> Unit, private val over: (Stay) -> Unit,
) {
    class Stay(val channel: Int, val gain: Int)
    private class Move(val fromNs: Long, val channel: Int?, val gain: Int)

    private val rnd = Random(seed)
    private val stays = Stays<Stay>()
    private val clock = SampleClock(RATE)
    private val moves = ArrayDeque(listOf(Move(0, null, 0)))
    private val lost = ArrayDeque<LongRange>()
    private val buf = ByteArray(2 * PAIRS)
    private var taken = 0L
    private var late = 0L
    private var lastCame = 0L
    private var hopAt = 5_000_000L
    private var arriving: Stay? = null
    private var stayMs = 0
    var now = 0L
        private set
    val nowMs get() = now / 1_000_000

    private fun ms(from: Double, to: Double) = ((from + (to - from) * rnd.nextDouble()) * 1e6).toLong()

    fun run(untilMs: Int) {
        while (nowMs < untilMs) {
            var left = PAIRS * PAIR_NS
            var end = taken
            for (l in lost) if (l.last >= end) { val run = maxOf(0, l.first - end); if (run >= left) break; left -= run; end = l.last + 1 }
            end += left
            val comes = maxOf(lastCame, end + 500_000 + late)
            if (hopAt <= comes) { now = hopAt; hop() } else { now = comes; deliver() }
        }
    }

    private fun hop() {
        val s = arriving
        if (s != null) {
            arriving = null
            hopAt = stays.arrive(s, now) + stayMs * 1_000_000L + if (rnd.nextInt(20) == 0) ms(0.5, 3.0) else ms(0.0, 0.2)
            return
        }
        val stop = plan.next(nowMs)
        stays.leave(now)
        val stay = Stay(stop.channel, gains.of(stop.channel))
        val took = ms(0.4, 2.0)
        val starts = now + if (old) took / 4 else took - ms(0.0, 0.2)
        val there = starts + if (old) took / 2 else ms(0.25, 0.9)
        moves.addLast(Move(starts, null, stay.gain)); moves.addLast(Move(there, stop.channel, stay.gain))
        lost.addLast(starts until starts + ms(0.0, 0.4) / PAIR_NS * PAIR_NS + 1)
        arriving = stay
        stayMs = stop.ms
        hopAt = now + took
    }

    private fun deliver() {
        var n = 0
        while (n < PAIRS) {
            while (lost.isNotEmpty() && lost.first().last < taken) lost.removeFirst()
            lost.firstOrNull()?.let { if (taken >= it.first) taken = it.last + 1 }
            while (moves.size > 1 && moves[1].fromNs <= taken) moves.removeFirst()
            val next = minOf(moves.getOrNull(1)?.fromNs ?: Long.MAX_VALUE, lost.firstOrNull { it.first > taken }?.first ?: Long.MAX_VALUE)
            val m = minOf((PAIRS - n).toLong(), (minOf(next, taken + 1_000_000_000) - taken + PAIR_NS - 1) / PAIR_NS).toInt()
            air(moves.first().channel, taken, m, moves.first().gain, buf, 2 * n)
            n += m; taken += m * PAIR_NS
        }
        lastCame = now
        late = if (rnd.nextInt(30) == 0) ms(1.0, 12.0) else ms(0.0, 0.3)
        stays.sort(buf.size, clock.arrived(buf.size, now), RATE, { s, from, c -> part(s, buf, from, c) }, over)
    }

    companion object {
        const val RATE = 20_000_000
        const val PAIRS = 65_536
        const val PAIR_NS = 50L
    }
}

/** Eight milliseconds of a channel, over and over: a controller at rest and its console's answers, each at its level over a noise of 1. */
internal class PadAir(pad: Long, console: Long, padDb: Double, ackDb: Double) {
    val r = FloatArray(PERIOD)
    val q = FloatArray(PERIOD)

    init {
        val idle = OfdmAir.frame(OfdmAir.mpdu(0x01C8, console, pad, console, ByteArray(0), qos = true), 0, 0x33, ht = 0)
        put(idle, 0, padDb, 110_000.0)
        put(OfdmAir.frame(ack(pad), 6), idle.first.size + 320, ackDb, -40_000.0)
    }

    private fun put(f: Pair<FloatArray, FloatArray>, at: Int, db: Double, cfo: Double) {
        val a = 10.0.pow(db / 20)
        for (i in f.first.indices) {
            val p = 2 * PI * cfo * i / 20e6
            r[at + i] += (a * (f.first[i] * cos(p) - f.second[i] * sin(p))).toFloat(); q[at + i] += (a * (f.first[i] * sin(p) + f.second[i] * cos(p))).toFloat()
        }
    }

    companion object {
        const val PERIOD = 160_000
        fun ack(to: Long) = OfdmAir.withFcs(byteArrayOf(0xD4.toByte(), 0, 0, 0) + ByteArray(6) { (to ushr (8 * (5 - it))).toByte() })
    }
}

/** What the radio's filter (a fifth order, 3 dB down at 8.2 MHz when set to 15) and its sampling leave of [x], sent [offHz] above where the radio is tuned. */
private fun folded(x: Pair<FloatArray, FloatArray>, offHz: Double): Pair<FloatArray, FloatArray> {
    val n = Integer.highestOneBit(x.first.size + 63) * 2
    val re = x.first.copyOf(n)
    val im = x.second.copyOf(n)
    val fft = Fft(n)
    fft.forward(re, im)
    for (k in 0 until n) {
        val f = ((if (k < n / 2) k else k - n) * 20e6 / n + offHz) / 8.2e6
        var hr = 1.0
        var hi = 0.0
        for (p in 0 until 5) {
            val a = PI * (2 * p + 6) / 10
            val d = sin(a) - f
            val m = cos(a) * cos(a) + d * d
            val pr = (cos(a) * cos(a) + sin(a) * d) / m
            val pi = (sin(a) - d) * cos(a) / m
            val t = hr * pr - hi * pi; hi = hr * pi + hi * pr; hr = t
        }
        val r = re[k] * hr - im[k] * hi
        im[k] = -(re[k] * hi + im[k] * hr).toFloat() / n; re[k] = r.toFloat() / n
    }
    fft.forward(re, im)
    for (k in 0 until n) im[k] = -im[k]
    return re to im
}

class HoppingTest {
    /** Not one sample of another channel, whatever the radio's delays, and most of the time is used. */
    @Test
    fun everySampleGoesToItsChannel() {
        for (old in listOf(false, true)) for (seed in 1L..4L) {
            var used = 0L
            var wrong = 0L
            val visits = HashMap<Int, Int>()
            val rig = HopRig(seed, PadPlan(XboxRadio.CHANNELS), FloorGain(), old, { ch, _, n, _, out, at -> out.fill((ch ?: -100).toByte(), at, at + 2 * n) }, { s, b, from, n ->
                used += n / 2
                for (i in from until from + n) if (b[i] != s.channel.toByte()) wrong++
            }) { visits[it.channel] = (visits[it.channel] ?: 0) + 1 }
            rig.run(4_000)
            println("old $old seed $seed: ${"%.0f".format(used * 50 / 4e7)} % of the time heard, $wrong samples of elsewhere, ${visits.values.min()} to ${visits.values.max()} visits")
            assertEquals("old $old seed $seed", 0L, wrong)
            assertTrue("$used", used * 50 > 4e9 * 0.70)
            assertEquals((XboxRadio.CHANNELS + PadPlan.BLUETOOTH).toSet(), visits.keys)
        }
    }

    @Test
    fun theClockFollowsTheLeastLate() {
        val c = SampleClock(20_000_000)
        val r = Random(1)
        var t = 1_000_000_000L
        repeat(200) { k ->
            t += 3_276_800
            val said = c.arrived(131_072, t + 400_000 + if (k % 5 == 0) r.nextInt(9_000_000) else r.nextInt(100_000))
            if (k > 0) assertTrue("$k: ${said - t}", said - t in 0..600_000)
        }
        // Half a millisecond of samples lost: made up for within eight buffers.
        t += 500_000
        repeat(20) { k -> t += 3_276_800; val said = c.arrived(131_072, t + 400_000); if (k >= 8) assertEquals(t + 400_000.0, said.toDouble(), 1_000.0) }
    }

    @Test
    fun allChannelsMoreThanOnceASecond() {
        fun round(plan: PadPlan, t0: Long = 0): Pair<List<PadPlan.Stop>, Double> {
            val stops = ArrayList<PadPlan.Stop>()
            val r = plan.rounds
            var ms = t0.toDouble()
            while (plan.rounds == r) { val s = plan.next(ms.toLong()); stops += s; ms += s.ms + 3.8 }
            return stops to ms - t0
        }
        val quiet = round(PadPlan(XboxRadio.CHANNELS))
        println("nothing heard: ${quiet.second} ms a round")
        assertEquals(XboxRadio.CHANNELS, quiet.first.map { it.channel }.filter { it != PadPlan.BLUETOOTH })
        assertTrue("${quiet.second}", quiet.second < 600)
        // An Xbox on 157: one stay in four, all the others still in turn.
        val plan = PadPlan(XboxRadio.CHANNELS)
        plan.heard(157, xbox = true, spoke = true, nowMs = 0)
        plan.heard(6, xbox = false, spoke = true, nowMs = 0)
        val (stops, ms) = round(plan)
        println("an Xbox heard: $ms ms a round, ${stops.count { it.channel == 157 }} stays on it")
        assertTrue("$ms", ms < 750)
        assertEquals(XboxRadio.CHANNELS.toSet() + PadPlan.BLUETOOTH, stops.map { it.channel }.toSet())
        assertTrue(stops.count { it.channel == 157 } >= 8)
        assertEquals(1, stops.count { it.channel == 6 })
        val at = stops.withIndex().filter { it.value.channel == 157 }.map { it.index }
        assertTrue("$at", at.zipWithNext().all { (a, b) -> b - a <= 6 })
        // Silent for half a minute, it is a channel like the others; and where something else speaks comes back in turn.
        val later = round(plan, 31_000).first.map { it.channel }
        assertTrue("$later", later.count { it == 157 } <= 5 && later.count { it == 6 } >= 4)
        // One channel alone, and Bluetooth; one known from before the start comes first.
        assertEquals(listOf(44, 0, 44, 0), PadPlan(XboxRadio.CHANNELS, 44).let { p -> List(4) { p.next(0).channel } })
        assertEquals(149, PadPlan(XboxRadio.CHANNELS, known = listOf(149)).let { p -> List(4) { p.next(0).channel } }.last())
        plan.reading = true
        plan.heard(157, xbox = true, spoke = true, nowMs = 40_000)
        assertTrue(round(plan, 40_000).first.count { it.channel == 157 } >= 24)
    }

    /** The gain brings the noise where it must be, and a neighbour that never pauses does not deafen it. */
    @Test
    fun theGainFollowsTheNoise() {
        val r = Random(2)
        val m = FloorMeter()
        fun stay(sd: Double, busy: Double = 0.0, dc: Int = 0): Double {
            m.reset()
            val b = ByteArray(400_000)
            for (i in b.indices) b[i] = ((if (i / 40_000 < busy * 10) 40.0 else sd) * r.nextGaussian() + dc).roundToInt().coerceIn(-128, 127).toByte()
            for (at in b.indices step 131_072) m.feed(b, at, minOf(131_072, b.size - at))
            return m.level()!!
        }
        assertEquals(-30.0, stay(2.86), 0.8)
        assertEquals("an offset is no noise", -30.0, stay(2.86, dc = 20), 0.8)
        assertEquals("busy most of the time", -30.0, stay(2.86, busy = 0.8), 1.0)
        m.reset(); assertNull(m.level())
        for (off in listOf(-24, -10, 0, 12)) {
            val g = FloorGain()
            var steps = 0
            while (steps < 12) { val gain = g.of(5); g.heard(5, gain, stay(2.86 * 10.0.pow((gain - FloorGain.START - off) / 20.0))); steps++ }
            assertEquals("off by $off", (FloorGain.START + off).toDouble(), g.of(5).toDouble(), 4.0)
            assertEquals(FloorGain.START, g.of(6))
        }
        val g = FloorGain()
        repeat(2) { g.heard(9, g.of(9), stay(2.86, busy = 1.0)) }
        assertEquals("two stays without a pause", FloorGain.START, g.of(9))
        g.heard(9, g.of(9), stay(2.86))
        repeat(3) { g.heard(9, g.of(9), stay(30.0)) }
        assertTrue("${g.of(9)}", g.of(9) < FloorGain.START - 14)
        g.heard(9, g.of(9), -50.0)
        assertTrue("back up at once: ${g.of(9)}", g.of(9) > FloorGain.START - 4)
    }

    private val pad = 0x7EED8A112233L
    private val console = 0x62455A998877L

    /** [wrongMs]: how long after the first frame another channel than its own was last given. */
    private class Heard(val firstMs: Long, val longestMs: Long, val times: Int, val wrongMs: Long)

    /**
     * The whole of it on simulated samples: a controller on [channel], which spills over the two beside it over 5 GHz, and
     * [noisy] neighbours elsewhere; when it is first heard, then how long at most it is not.
     */
    private fun hunt(channel: Int, padDb: Double, ackDb: Double, seed: Long, noisy: Boolean = false, ms: Int = 4_000, offDb: Int = 0): Heard? {
        val air = PadAir(pad, console, padDb, ackDb)
        val spilt = listOf(4, -4).associateWith { folded(air.r.copyOf(4_000) to air.q.copyOf(4_000), 5e6 * it) }
        val rnd = Random(seed)
        val noise = FloatArray(1 shl 20) { (rnd.nextGaussian() / sqrt(2.0)).toFloat() }
        val others = OfdmAir.frame(OfdmAir.withFcs(ByteArray(900).also(rnd::nextBytes)), 24)
        val phase = rnd.nextInt(PadAir.PERIOD)
        val watch = XboxWatch()
        val gains = FloorGain()
        val plan = PadPlan(XboxRadio.CHANNELS)
        val floor = FloorMeter()
        var here: HopRig.Stay? = null
        var mine = 0
        var before = 0
        lateinit var rig: HopRig
        val heard = ArrayList<Long>()
        var wrong = 0L
        val rx = OfdmReceiver(XboxRadio::mayMatter) { f ->
            Wifi80211.parse(f.mpdu)?.let {
                if (watch.frame(it, f.levelDb - (here!!.gain - FloorGain.START), here!!.channel, rig.nowMs, f.leanDb)) mine++
                watch.pads(rig.nowMs).singleOrNull()?.let { p -> heard += rig.nowMs; if (p.channel != channel) wrong = rig.nowMs }
            }
        }
        rig = HopRig(seed, plan, gains, seed % 2 == 0L, { ch, ns, n, gain, out, at ->
            // The noise four steps of the converter strong at the gain a HackRF needs, or off by this much.
            val g = (4.05 * 10.0.pow((gain - FloorGain.START - offDb) / 20.0)).toFloat()
            val t0 = ns / 50
            var k = (t0 * 7919 and 0xFFFFF).toInt()
            for (i in 0 until n) {
                var a = noise[k]; var b = noise[(k + 524_287) and 0xFFFFF]
                k = (k + 1) and 0xFFFFF
                val t = t0 + i
                val j = ((t + phase) % PadAir.PERIOD).toInt()
                val beside = if (channel > 14 && ch != null) spilt[channel - ch] else null
                if (ch == channel) { a += air.r[j]; b += air.q[j] }
                else if (beside != null && j < beside.first.size) { a += beside.first[j]; b += beside.second[j] }
                else if (noisy && ch != null && ch % 3 == 0) { val j = ((t + 977 * ch) % 12_000).toInt(); if (j < others.first.size) { a += 30 * others.first[j]; b += 30 * others.second[j] } }
                out[at + 2 * i] = (g * a).roundToInt().coerceIn(-128, 127).toByte(); out[at + 2 * i + 1] = (g * b).roundToInt().coerceIn(-128, 127).toByte()
            }
        }, { s, b, from, n ->
            if (s !== here) { here = s; floor.reset(); rx.reset() }
            floor.feed(b, from, n)
            if (s.channel != PadPlan.BLUETOOTH) rx.feed(b, n, from)
        }) { s ->
            if (s === here) {
                here = null
                floor.level()?.let { gains.heard(s.channel, s.gain, it) }
                if (s.channel != PadPlan.BLUETOOTH) plan.heard(s.channel, mine > 0, rx.preambles > before, rig.nowMs)
                before = rx.preambles; mine = 0
            }
        }
        rig.run(ms)
        if (heard.isEmpty()) return null
        return Heard(heard.first(), (heard + ms.toLong()).zipWithNext { a, b -> b - a }.max(), heard.size, max(0, wrong - heard.first()))
    }

    /** A controller is there in about a second, on whatever channel, near or far, and then stays. */
    @Test
    fun aControllerIsFoundAndKept() {
        val cases = listOf(
            "first channel" to { s: Long -> hunt(1, 15.0, 25.0, s) },
            "last channel" to { s -> hunt(140, 15.0, 25.0, s) },
            "far away" to { s -> hunt(157, 5.0, 8.0, s) },
            "right beside" to { s -> hunt(157, 55.0, 50.0, s) },
            "spilling over" to { s -> hunt(157, 46.0, 43.0, s) },
            "spilling over, its console even more" to { s -> hunt(40, 41.0, 50.0, s) },
            "only its console's answers" to { s -> hunt(48, -10.0, 12.0, s) },
            "among neighbours" to { s -> hunt(165, 15.0, 25.0, s, noisy = true) },
            "a deafer radio" to { s -> hunt(64, 15.0, 25.0, s, offDb = 16) },
            "a louder one" to { s -> hunt(64, 15.0, 25.0, s, offDb = -14) },
        )
        val out = java.util.concurrent.ConcurrentLinkedQueue<String>()
        val bad = java.util.concurrent.ConcurrentLinkedQueue<String>()
        cases.parallelStream().forEach { (name, run) ->
            for (seed in 1L..2L) {
                val h = run(seed)
                val said = "$name, seed $seed: " + if (h == null) "never heard" else "heard after ${h.firstMs} ms, then ${h.times} times, ${h.longestMs} ms at most without it; another channel given for ${h.wrongMs} ms"
                out += said
                if (h == null || h.firstMs > 1_500 || h.longestMs > 500 || h.wrongMs > 300) bad += said
            }
        }
        out.sorted().forEach(::println)
        assertTrue("$bad", bad.isEmpty())
    }

    /** Its channel is where it comes in the loudest, whatever is left of it on the next ones or taken for another's, until it falls silent there. */
    @Test
    fun aControllerStaysOnItsChannel() {
        val w = XboxWatch()
        val own = Wifi80211.parse(OfdmAir.mpdu(0x01C8, console, pad, console, ByteArray(0), qos = true))!!
        val answer = Wifi80211.parse(PadAir.ack(pad))!!
        val told = Wifi80211.parse(OfdmAir.mpdu(0x02C8, pad, console, console, ByteArray(0), qos = true))!!
        fun at(ms: Long) = w.pads(ms).single().channel
        fun hear(ch: Int, levelDb: Float, leanDb: Float, ms: Long) = listOf(own to levelDb, answer to levelDb + 12, told to levelDb + 12).map { (f, db) -> w.frame(f, db, ch, ms, leanDb) }.distinct().single()
        assertTrue("known by what spills over", hear(153, -12f, 19f, 0)); assertEquals(153, at(0))
        assertTrue(hear(157, -3f, 1f, 13)); assertEquals(157, at(13))
        assertFalse(hear(161, -12f, 19f, 26)); assertEquals(157, at(26))
        assertFalse("a hair late", hear(165, -3f, 1f, 39)); assertEquals(157, at(39))
        assertEquals(-3f, w.pads(39).single().levelDb, 0.1f); assertEquals(39L, w.pads(39).single().lastMs)
        assertEquals(157, w.consoles().single().channel); assertEquals(9f, w.consoles().single().levelDb, 0.1f)
        assertTrue("moved elsewhere", hear(40, -20f, 1f, 2_100)); assertEquals(40, at(2_100)); assertEquals(40, w.consoles().single().channel)
        // Its own frames no longer reach us, its console's do.
        for (i in 1..3) assertTrue(w.frame(answer, -9f, 48, 2_100L + 1_000 * i) == (i > 1))
        assertEquals(48, at(5_100))
    }

    /** An acknowledgement names whom it answers: a controller too faint to be read, or the console it speaks to. */
    @Test
    fun answersCount() {
        fun ack(to: Long) = Wifi80211.parse(PadAir.ack(to))
        val w = XboxWatch()
        assertNotNull(ack(pad)); assertNull(ack(pad)!!.addr2)
        assertTrue(!w.frame(ack(0x001122334455L)!!, -40f, 157, 1))
        assertTrue(w.pads(1).isEmpty() && w.consoles().isEmpty())
        assertTrue(w.frame(ack(pad)!!, -40f, 157, 2))
        val p = w.pads(2).single()
        assertEquals(pad, p.address); assertEquals(157, p.channel); assertEquals(2L, p.lastMs); assertTrue(p.levelDb.isNaN()); assertNull(p.console)
        assertTrue("an adapter's", w.frame(ack(0x6245B4F44151L)!!, -40f, 157, 3))
        assertTrue(w.consoles().isEmpty())
    }
}
