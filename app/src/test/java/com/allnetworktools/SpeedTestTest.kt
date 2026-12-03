package com.allnetworktools

import com.allnetworktools.data.net.NoSpeedServerException
import com.allnetworktools.data.net.SpeedCsv
import com.allnetworktools.data.net.SpeedEngine
import com.allnetworktools.data.net.SpeedExperience
import com.allnetworktools.data.net.SpeedMath
import com.allnetworktools.data.net.SpeedRaw
import com.allnetworktools.data.net.SpeedSample
import com.allnetworktools.data.net.SpeedScore
import com.allnetworktools.data.net.SpeedServer
import com.allnetworktools.data.net.SpeedSnapshot
import com.allnetworktools.data.net.SpeedStage
import com.allnetworktools.data.net.SpeedTransport
import java.io.IOException
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeedTestTest {
    @Test fun percentileAndJitter() {
        assertEquals(3.7, SpeedMath.percentile(listOf(4.0, 1.0, 3.0, 2.0), 0.9), 1e-9)
        assertEquals(2.5, SpeedMath.percentile(listOf(1.0, 2.0, 3.0, 4.0), 0.5), 1e-9)
        assertEquals(0.0, SpeedMath.percentile(emptyList(), 0.5), 0.0)
        assertEquals(2.0, SpeedMath.jitter(listOf(10.0, 12.0, 10.0))!!, 1e-9)
        assertNull(SpeedMath.jitter(listOf(10.0)))
    }

    /** Speedtest.net's method: the slowest 30 % (the ramp up) and the fastest 10 % (bursts) left out, the rest averaged. */
    @Test fun speedLeavesOutRampAndBursts() {
        val ramp = listOf(10.0, 50.0, 200.0)
        val steady = List(6) { 500.0 }
        val burst = listOf(5000.0)
        assertEquals(500.0, SpeedMath.speed(ramp + steady + burst)!!, 1e-9)
        assertEquals(42.0, SpeedMath.speed(listOf(42.0))!!, 1e-9)
        assertNull(SpeedMath.speed(emptyList()))
    }

    @Test fun aimScores() {
        val s = SpeedMath.scores(100e6, 50e6, 15.0, 2.0, 40.0, 30.0)
        assertEquals(SpeedScore(55, 3), s[SpeedExperience.Streaming])
        assertEquals(SpeedScore(25, 3), s[SpeedExperience.Gaming])
        assertEquals(SpeedScore(35, 3), s[SpeedExperience.Rtc])
        // A very slow line.
        val bad = SpeedMath.scores(0.5e6, 0.2e6, 600.0, 150.0, 900.0, 900.0)
        assertEquals(0, bad.getValue(SpeedExperience.Gaming).level)
        // No loaded latency at all: the experiences that need it cannot be scored.
        assertTrue(SpeedMath.scores(100e6, 50e6, 15.0, 2.0, 0.0, 0.0).isEmpty())
    }

    /**
     * A server [pingMs] away on a line of [downMbps] / [upMbps] shared by every connection: requests move their bytes in
     * 10 ms steps, counted live, and stop when their lane is aborted.
     */
    private class FakeLine(
        val pingMs: Double, val downMbps: Double, val upMbps: Double, val answers: Boolean = true,
        /** Answers pings, but refuses every transfer with this HTTP status. */
        val refuse: Int? = null,
    ) : SpeedTransport {
        val requests = Collections.synchronizedList(mutableListOf<String>())
        val lanes = Collections.synchronizedSet(mutableSetOf<Int>())
        val closed = AtomicBoolean(false)
        private val down = AtomicLong()
        private val up = AtomicLong()
        private val aborted = Collections.synchronizedSet(mutableSetOf<Int>())
        private val busy = Collections.synchronizedSet(mutableSetOf<Int>())

        override fun exchange(lane: Int, down: Boolean, bytes: Long): SpeedRaw {
            if (!answers) throw IOException("refused")
            requests += (if (down) "d" else "u") + bytes
            lanes += lane
            aborted -= lane
            Thread.sleep(pingMs.toLong())
            if (bytes == 0L) return SpeedRaw(pingMs, 0.0, 0, 0.0)
            refuse?.let { throw com.allnetworktools.data.net.SpeedHttpException(it) }
            busy += lane
            try {
                var left = bytes
                while (left > 0) {
                    if (lane in aborted) throw IOException("aborted")
                    Thread.sleep(10)
                    // The line's rate is shared by the connections moving data right now.
                    val n = minOf(left, ((if (down) downMbps else upMbps) * 1e6 / 8 * 0.010 / maxOf(1, busy.size)).toLong())
                    left -= n
                    (if (down) this.down else up).addAndGet(n)
                }
            } finally {
                busy -= lane
            }
            return SpeedRaw(pingMs, 0.0, bytes, 0.0)
        }

        override fun abort(lane: Int) { aborted += lane }
        override fun moved(down: Boolean) = (if (down) this.down else up).get()
        override fun close() { closed.set(true) }
    }

    private fun server(name: String) = SpeedServer("$name.example.net", 8080, name)

    /** The nearest servers are pinged at once and the fastest wins; the others' connections are closed. */
    @Test fun picksTheFastestServer() = runBlocking {
        val lines = mapOf("far" to FakeLine(40.0, 100.0, 50.0), "near" to FakeLine(5.0, 100.0, 50.0), "dead" to FakeLine(1.0, 100.0, 50.0, answers = false))
        val snaps = mutableListOf<SpeedSnapshot>()
        val s = SpeedEngine({ listOf(server("far"), server("near"), server("dead")) }, { lines.getValue(it.name) }, transferMs = 600).run { snaps += it }
        assertEquals("near", s.server!!.name)
        assertTrue(lines.getValue("far").closed.get())
        assertTrue(lines.getValue("dead").closed.get())
        // Only the winner carries the test: its pings, then both transfers.
        assertTrue(lines.getValue("far").requests.all { it == "d0" })
        assertEquals(listOf(SpeedStage.Server, SpeedStage.Ping, SpeedStage.Download, SpeedStage.Upload, SpeedStage.Done), snaps.mapNotNull { it.stage }.distinct())
    }

    @Test(expected = NoSpeedServerException::class)
    fun noServerAnswers() = runBlocking {
        SpeedEngine({ listOf(server("dead")) }, { FakeLine(1.0, 1.0, 1.0, answers = false) }, transferMs = 300).run { }
        Unit
    }

    /** Straight to full speed: big requests on six connections at once from the start, for the time set, each way. */
    @Test fun fullSpeedForAFixedTime() = runBlocking {
        val line = FakeLine(10.0, downMbps = 200.0, upMbps = 80.0)
        var live = 0.0
        val s = SpeedEngine({ listOf(server("only")) }, { line }, transferMs = 1500).run { if (it.stage == SpeedStage.Download) live = maxOf(live, it.download ?: 0.0) }
        assertTrue(s.finished)
        assertEquals(10.0, s.latency!!, 3.0)
        assertEquals(10, s.latencyPoints.size)
        // No small files first: every transfer request is a full-size one, on the six transfer lanes.
        assertTrue(line.requests.filter { it != "d0" }.all { it == "d25000000" || it == "u4000000" })
        assertTrue((2..7).all { it in line.lanes })
        assertEquals(200e6, s.download!!, 40e6)
        assertEquals(80e6, s.upload!!, 16e6)
        assertTrue(live > 100e6)
        assertTrue(s.downSamples.size in 10..20)
        assertTrue(s.downLoadedPoints.isNotEmpty())
        assertTrue(s.scores!!.isNotEmpty())
        assertTrue(line.closed.get())
    }

    /** Cancelling while the servers are being pinged stops the test: no "no server answered" error, every connection closed. */
    @Test fun cancelWhilePickingAServer() = runBlocking {
        val lines = List(3) { FakeLine(1500.0, 100.0, 50.0) }
        var failure: Throwable? = null
        val job = launch(Dispatchers.Default) {
            try {
                SpeedEngine({ lines.indices.map { server("s$it") } }, { lines[it.name.drop(1).toInt()] }, transferMs = 300).run { }
            } catch (e: Throwable) {
                failure = e
                throw e
            }
        }
        delay(200)
        job.cancelAndJoin()
        assertTrue("$failure", failure is CancellationException)
        assertTrue(lines.all { it.closed.get() })
    }

    /** A server that refuses the transfers (an HTTP error) is asked once per connection, not hammered for 10 s. */
    @Test fun refusingServerIsNotHammered() = runBlocking {
        val line = FakeLine(5.0, 100.0, 50.0, refuse = 403)
        val e = runCatching { SpeedEngine({ listOf(server("only")) }, { line }, transferMs = 1000).run { } }.exceptionOrNull()
        assertTrue("$e", e is IOException)
        assertEquals(6, line.requests.count { it == "d25000000" })
        assertTrue(line.closed.get())
    }

    @Test fun csv() {
        val s = SpeedSnapshot.Empty.copy(latencyPoints = listOf(12.5), downSamples = listOf(SpeedSample(100, 512.25e6)), upLoadedPoints = listOf(30.0))
        assertEquals(listOf("stage,time_ms,mbps,latency_ms", "ping,,,12.5", "download,100,512.25,", "upload_ping,,,30"), SpeedCsv.format(s).split("\n"))
    }
}

/** Data for the speed test screenshots: a finished run on a 840/610 Mb/s line. */
object SpeedFake {
    val client = com.allnetworktools.data.net.SpeedClient("203.0.113.42", "Free SAS", "FR", 45.76, 4.84)
    val server = SpeedServer("speedtest.example.net", 8080, "Marseille", "Free SAS", "France", 43.30, 5.37)

    fun finished(): SpeedSnapshot {
        val rnd = java.util.Random(3)
        fun samples(mbps: Double) = List(100) { i ->
            val ramp = minOf(1.0, (i + 1) / 12.0)
            SpeedSample((i + 1) * 100L, mbps * 1e6 * ramp * (0.9 + 0.2 * rnd.nextDouble()))
        }
        val down = samples(840.0)
        val up = samples(610.0)
        val idle = List(10) { 6.0 + rnd.nextDouble() * 2 }
        val dl = List(36) { 14.0 + rnd.nextDouble() * 8 }
        val ul = List(36) { 22.0 + rnd.nextDouble() * 10 }
        val base = SpeedSnapshot.Empty.copy(
            stage = SpeedStage.Done, progress = 1f, server = server,
            latency = SpeedMath.percentile(idle, 0.5), jitter = SpeedMath.jitter(idle),
            download = SpeedMath.speed(down.map { it.bps }), upload = SpeedMath.speed(up.map { it.bps }),
            downSamples = down, upSamples = up, latencyPoints = idle, downLoadedPoints = dl, upLoadedPoints = ul,
            downBytes = 1_050_000_000, upBytes = 760_000_000, durationMs = 23_000,
        )
        return base.copy(scores = SpeedMath.scores(base.download, base.upload, base.latency, base.jitter, base.downLoadedLatency, base.upLoadedLatency))
    }
}
