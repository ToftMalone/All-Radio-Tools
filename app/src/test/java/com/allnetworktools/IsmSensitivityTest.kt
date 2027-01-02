package com.allnetworktools

import com.allnetworktools.data.sdr.Ism
import com.allnetworktools.data.sdr.IsmPulse
import com.allnetworktools.data.sdr.IsmReading
import com.allnetworktools.data.sdr.IsmReceiver
import com.allnetworktools.data.sdr.IsmTrain
import com.allnetworktools.data.sdr.WeakReads
import java.util.Random
import java.util.concurrent.Executor
import kotlin.math.abs
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class IsmSensitivityTest {
    private fun bits(bytes: IntArray, n: Int = bytes.size * 8) = (0 until n).map { (bytes[it / 8] shr (7 - it % 8)) and 1 }

    private fun nexusSegs(): List<Pair<Float, Int>> {
        val frame = bits(intArrayOf(0x5A, 0x90, 0xD7, 0xF3, 0x70), 36)
        val p = ArrayList<Pair<Float, Int>>()
        repeat(4) { r ->
            frame.forEach { b -> p += 500f to 1; p += (if (b == 1) 2000f else 1000f) to 0 }
            p += 500f to 1; p += (if (r == 3) 20_000f else 3900f) to 0
        }
        return p
    }

    private fun tx29Segs(): List<Pair<Float, Int>> {
        val id = 0x2B
        val b = intArrayOf(0x90 or (id shr 2), ((id and 3) shl 6) or 6, 0x13, 0x37, 0)
        b[4] = Ism.crc8(b, 4, 0x31, 0)
        return (bits(intArrayOf(0xAA, 0xAA, 0xAA, 0x2D, 0xD4)) + bits(b) + bits(intArrayOf(0x00))).map { 55f to it }
    }

    private fun capture(segments: List<Pair<Float, Int>>, fsk: Boolean, amp: Double, sigma: Double, seed: Long, offHz: Double = 30_000.0): ByteArray {
        val rate = 2e6
        val lead = 60_000
        val total = lead * 2 + segments.sumOf { (it.first * 2).roundToInt() }
        val out = ByteArray(total * 2)
        val rnd = Random(seed)
        var ph = rnd.nextDouble() * 6.28
        var i = 0
        fun put(level: Int, n: Int, on: Boolean) {
            repeat(n) {
                val f = rate / 4 + offHz + if (fsk) (if (level == 1) 35_000.0 else -35_000.0) else 0.0
                ph += 2 * PI * f / rate
                val a = if (on) amp else 0.0
                out[2 * i] = (a * cos(ph) + rnd.nextGaussian() * sigma).roundToInt().coerceIn(-127, 127).toByte()
                out[2 * i + 1] = (a * sin(ph) + rnd.nextGaussian() * sigma).roundToInt().coerceIn(-127, 127).toByte()
                i++
            }
        }
        put(0, lead, false)
        for ((us, level) in segments) put(level, (us * 2).roundToInt(), fsk || level == 1)
        put(0, total - i, false)
        return out
    }

    private fun receive(bytes: ByteArray): List<IsmReading> {
        val got = ArrayList<IsmReading>()
        val rx = IsmReceiver({ r, _ -> got += r })
        var i = 0
        while (i < bytes.size) { val k = minOf(131_072, bytes.size - i); rx.feed(bytes.copyOfRange(i, i + k), k); i += k }
        return got
    }

    private fun rate(segs: List<Pair<Float, Int>>, fsk: Boolean, model: String, amp: Double, trials: Int = 12): Int =
        (0 until trials).count { t -> receive(capture(segs, fsk, amp, 8.0, 100L + t)).any { it.model == model } }

    /*
     * Gaussian noise of 8 LSB a component at 2 MS/s. Before the longer filters and the lower squelch, both sensors
     * needed an amplitude of 16 to 20 (the squelch, 13 dB over the floor, opened on nothing weaker): 0 of 20 were
     * heard at 14, all at 20. Now half come in at about 4.7, some 11 dB weaker.
     */
    @Test fun weakOokSensorIsHeard() {
        val n = rate(nexusSegs(), false, "Nexus-TH", 5.5)
        assertTrue("Nexus at 5.5: $n of 12", n >= 10)
    }

    @Test fun weakFskSensorIsHeard() {
        val n = rate(tx29Segs(), true, "LaCrosse-TX29IT", 6.0)
        assertTrue("TX29 at 6: $n of 12", n >= 10)
    }

    @Test fun strongSensorsStillHeard() {
        assertEquals(12, rate(nexusSegs(), false, "Nexus-TH", 40.0))
        assertEquals(12, rate(tx29Segs(), true, "LaCrosse-TX29IT", 40.0))
    }

    /** 20 s of noise: the squelch stays shut, and nothing is read. */
    @Test fun noiseAloneGivesNothing() {
        val got = ArrayList<IsmReading>()
        val rx = IsmReceiver({ r, _ -> got += r })
        val rnd = Random(77)
        val b = ByteArray(262_144)
        repeat(20 * 4_000_000 / b.size) {
            for (k in b.indices) b[k] = (rnd.nextGaussian() * 8.0).roundToInt().coerceIn(-127, 127).toByte()
            rx.feed(b, b.size)
        }
        assertTrue(got.toString(), got.isEmpty())
        assertTrue("${rx.bursts} bursts", rx.bursts <= 2)
    }

    /** Noise bursts, as loud as the weak sensors, through every pass: none is read as a sensor. */
    @Test fun noiseBurstsGiveNothing() {
        val rnd = Random(5)
        for (t in 0 until 10) {
            val segs = List(200) { (rnd.nextInt(30, 2500).toFloat()) to (it and 1) }
            val got = receive(capture(segs, t % 2 == 1, 6.0, 8.0, 500L + t))
            assertTrue(got.toString(), got.isEmpty())
        }
    }

    /**
     * Strong remotes of no known make, a random row repeated 4 times as PPM or PWM: the extra passes, which would
     * re-slice every repeat alike and could so pass a repeat-only check (Nexus, Auriol), are not tried on them.
     */
    @Test fun strongRepeatedUnknownRowsGiveNothing() {
        val rnd = Random(9)
        for (t in 0 until 16) {
            val short = rnd.nextInt(150, 600).toFloat()
            val long = short * (2 + rnd.nextInt(3))
            val ppm = t % 2 == 0
            val row = List(rnd.nextInt(24, 64)) { rnd.nextInt(2) }
            val segs = ArrayList<Pair<Float, Int>>()
            repeat(4) { r ->
                row.forEach { b ->
                    if (ppm) { segs += short to 1; segs += (if (b == 1) long * 2 else long) to 0 }
                    else { segs += (if (b == 1) long else short) to 1; segs += (if (b == 1) short else long) to 0 }
                }
                segs += short to 1; segs += (if (r == 3) 20_000f else long * 4) to 0
            }
            for (amp in doubleArrayOf(25.0, 60.0)) {
                val got = receive(capture(segs, false, amp, 8.0, 900L + t))
                assertTrue("$t at $amp: $got", got.isEmpty())
            }
        }
    }

    // ---------------------------------------------------------------- under the squelch: the weak readers

    private val atOnce = Executor { it.run() }

    private fun right(m: SensorMessage, r: IsmReading) =
        r.model == m.model && r.id == m.id && (m.tempC == null || r.fields.any { it.name == "Temperature" && abs(it.value - m.tempC) < 0.06 })

    /** What is read of [messages] sent one after another at [dbHz], the radio 20 ppm off and each sender up to 50 kHz away. */
    private fun hear(messages: List<SensorMessage>, dbHz: Double, seed: Long, weak: Executor? = atOnce): List<IsmReading> {
        val got = ArrayList<IsmReading>()
        val rx = IsmReceiver({ r, _ -> got += r }, weak = weak)
        val rnd = Random(seed)
        messages.forEachIndexed { i, m ->
            val spread = if (m.devHz > 0) 10_000.0 else 50_000.0
            val air = SensorAir(dbHz, 508_700.0 + spread * (2 * rnd.nextDouble() - 1), seed * 1000 + i) { b, n -> rx.feed(b, n) }
            air.silence(60_000 + 30_000 * rnd.nextDouble()); air.send(m); air.silence(200_000.0); air.flush()
        }
        return got
    }

    private fun heard(dbHz: Double, least: Int, make: (Random) -> SensorMessage) {
        val rnd = Random(21)
        val sent = List(20) { make(rnd) }
        val got = hear(sent, dbHz, 21)
        val n = sent.count { m -> got.any { right(m, it) } }
        assertTrue("${sent[0].model} at $dbHz dB-Hz: $n of 20", n >= least)
        assertTrue("$got", got.all { r -> sent.any { right(it, r) } })
    }

    /** A cheap sensor's clock: up to 3 % off. */
    private fun clock(r: Random) = 1 + 0.03 * (2 * r.nextDouble() - 1)

    /*
     * Half the messages read, in dB-Hz of C/N0, before the weak readers and with them: Nexus (12 rows) 57 and 39, LaCrosse
     * TX141 (12 rows) 55 and 40.5, an EV1527 remote (6 rows) 55 and 40, Fine Offset WH2 (one row) 55 and 41, Oregon v2.1
     * (2 rows) 55 and 44; none of these was ever read under 53. LaCrosse TX29 (FSK) 55 and 51.4.
     */
    @Test fun repeatedRowsAreAddedUp() {
        heard(42.0, 17) { SensorMessages.nexus(it, clock(it)) }
        heard(43.5, 17) { SensorMessages.tx141(it, clock(it)) }
        heard(43.0, 17) { SensorMessages.remote(it, clock(it)) }
    }

    @Test fun singleRowsAreReadWhole() {
        heard(46.0, 15) { SensorMessages.wh2(it, clock(it)) }
        heard(48.0, 15) { SensorMessages.oregon(it, clock(it)) }
    }

    @Test fun weakFskBitsAreReadOnTheirClock() = heard(54.0, 16) { SensorMessages.tx29(it) }

    /**
     * Where hardly anything can be read, what is read is right: a WH2 whose first pulse is lost is no WH5 (47 pulses, the
     * same CRC, 40 degrees less: one in ten was at 56 dB-Hz), a WH65 cut short no WH24, a
     * THGR122N no THGR228N (the same row, 8 bits shorter), and a remote, which has no check at all, is only given from
     * rows that agree by far.
     */
    @Test fun noReadingIsInvented() {
        val rnd = Random(31)
        for ((dbHz, make) in listOf<Pair<Double, (Random) -> SensorMessage>>(
            40.0 to { SensorMessages.wh2(it, clock(it)) }, 42.0 to { SensorMessages.wh2(it, clock(it)) }, 56.0 to { SensorMessages.wh2(it) }, 44.0 to { SensorMessages.oregon(it, clock(it)) }, 39.0 to { SensorMessages.remote(it, clock(it)) }, 52.0 to SensorMessages::wh65,
        )) {
            val sent = List(16) { make(rnd) }
            val wrong = hear(sent, dbHz, 31).filter { r -> sent.none { right(it, r) } }
            assertTrue("$dbHz: $wrong", wrong.isEmpty())
        }
    }

    /** Rows of no known make, once or repeated, weak and strong, and 20 s of noise: no reading. */
    @Test fun strangersAndNoiseGiveNothing() {
        val rnd = Random(41)
        val strangers = List(24) {
            val u = 150 + 500 * rnd.nextDouble()
            val row = List(16 + rnd.nextInt(80)) { rnd.nextInt(2) }
            val kind = rnd.nextInt(3)
            val p = ArrayList<Pair<Double, Int>>()
            repeat(if (rnd.nextInt(3) == 0) 1 else 2 + rnd.nextInt(8)) {
                for (b in row) when (kind) {
                    0 -> { p += u to 1; p += (2 + 2 * b) * u to 0 }
                    1 -> { p += (1 + 2 * b) * u to 1; p += (3 - 2 * b) * u to 0 }
                    else -> { p += u to b; p += u to 1 - b }
                }
                p += u to 1; p += 12 * u to 0
            }
            SensorMessage(p, "", "")
        }
        for (dbHz in doubleArrayOf(44.0, 62.0)) assertEquals(emptyList<IsmReading>(), hear(strangers, dbHz, 41))
        val got = ArrayList<IsmReading>()
        val rx = IsmReceiver({ r, _ -> got += r }, weak = atOnce)
        SensorAir(null, 0.0, 43) { b, n -> rx.feed(b, n) }.silence(20e6)
        assertTrue(got.toString(), got.isEmpty())
    }

    /** What the squelch lets through is read as before, and given as many times: the weak readers leave it alone. */
    @Test fun strongBurstsAreGivenOnce() {
        for (make in listOf<(Random) -> SensorMessage>({ SensorMessages.nexus(it) }, { SensorMessages.wh2(it) }, SensorMessages::tx29)) {
            val rnd = Random(51)
            val sent = List(5) { make(rnd) }
            for (dbHz in doubleArrayOf(62.0, 75.0)) {
                val before = hear(sent, dbHz, 51, null)
                assertTrue(sent.all { m -> before.any { right(m, it) } })
                assertEquals(before, hear(sent, dbHz, 51))
            }
        }
    }

    /** The pulses of a message as the slicers take them. */
    private fun train(m: SensorMessage): IsmTrain {
        val p = ArrayList<IsmPulse>()
        var i = 0
        fun run(v: Int): Float { var us = 0.0; while (i < m.levels.size && m.levels[i].second == v) us += m.levels[i++].first; return us.toFloat() }
        run(0)
        while (i < m.levels.size) p += IsmPulse(run(1), run(0))
        p[p.lastIndex] = IsmPulse(p.last().pulseUs, 1e6f)
        return IsmTrain(m.devHz > 0, p)
    }

    /** Pulses known to be Manchester are not tried as another keying, nor the other way round. */
    @Test fun theKeyingIsNotMistaken() {
        val oregon = train(SensorMessages.oregon(Random(71))); val nexus = train(SensorMessages.nexus(Random(72)))
        assertEquals(listOf("Oregon-THGR122N"), Ism.decode(oregon, true).map { it.model })
        assertEquals(emptyList<IsmReading>(), Ism.decode(oregon, false))
        assertEquals(listOf("Nexus-TH"), Ism.decode(nexus, false).map { it.model })
        assertEquals(emptyList<IsmReading>(), Ism.decode(nexus, true))
    }

    /** The weak readers' thread and the radio's decode at the same moment: neither disturbs the other. */
    @Test fun twoThreadsDecodeAtOnce() {
        val slow = train(SensorMessages.tx29(Random(81))).let { t -> IsmTrain(true, t.p.map { IsmPulse(it.pulseUs * 105 / 55, it.gapUs * 105 / 55) }) }
        val fast = train(SensorMessages.tx29(Random(82)))
        val right = Ism.decode(fast)
        assertEquals(listOf("LaCrosse-TX29IT"), right.map { it.model })
        val stop = java.util.concurrent.atomic.AtomicBoolean()
        val other = Thread { while (!stop.get()) Ism.decode(slow) }.apply { isDaemon = true; start() }
        try { repeat(3_000) { assertEquals(right, Ism.decode(fast)) } } finally { stop.set(true); other.join() }
    }

    /** Read on a thread of their own, the weak bursts come back on the one that feeds the receiver. */
    @Test fun readingsComeBackOnTheCallersThread() {
        val got = ArrayList<Thread>()
        val rx = IsmReceiver({ _, _ -> got += Thread.currentThread() }, weak = WeakReads.thread("test-weak"))
        val air = SensorAir(50.0, 500_000.0, 61) { b, n -> rx.feed(b, n) }
        air.silence(60_000.0); air.send(SensorMessages.nexus(Random(61))); air.silence(200_000.0); air.flush()
        val end = System.nanoTime() + 20_000_000_000
        while (got.isEmpty() && System.nanoTime() < end) { Thread.sleep(20); air.silence(1_000.0); air.flush() }
        assertEquals(listOf(Thread.currentThread()), got)
    }
}
