package com.allnetworktools.data.net

import java.io.BufferedInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeoutOrNull

/*
 * A speed test run the way Speedtest.net's app runs one: the fastest of Ookla's nearest servers, its latency, then the
 * line at full speed for a fixed time each way, over several connections at once from the first second. The speed is
 * sampled every 100 ms; the result leaves out the slowest 30 % of the samples (the ramp up) and the fastest 10 %
 * (bursts), and averages the rest, as Speedtest.net describes its own method.
 */

object SpeedConfig {
    /** Latency pings to each candidate server; the one with the lowest wins. */
    const val SELECT_PINGS = 3
    const val SELECT_TIMEOUT_MS = 3000L
    const val PINGS = 10
    const val TRANSFER_MS = 10_000L
    const val STREAMS = 6
    /** Per request: big downloads so a connection rarely stops; uploads as legacy clients send them, 4 MB at most. */
    const val DOWNLOAD_CHUNK = 25_000_000L
    const val UPLOAD_CHUNK = 4_000_000L
    const val SAMPLE_MS = 100L
    /** The live speed on screen: the samples of the last second. */
    const val LIVE_WINDOW_MS = 1000L
    const val LOADED_PING_EVERY_MS = 250L
    const val DROP_SLOWEST = 0.30
    const val DROP_FASTEST = 0.10
}

enum class SpeedStage { Server, Ping, Download, Upload, Done }

/** The speed over one sample, [atMs] after the transfer started. */
data class SpeedSample(val atMs: Long, val bps: Double)

enum class SpeedExperience { Streaming, Gaming, Rtc }

/** [level] 0 bad, 1 poor, 2 average, 3 good, 4 great. */
data class SpeedScore(val points: Int, val level: Int)

data class SpeedSnapshot(
    /** Null before the test starts. */
    val stage: SpeedStage?,
    /** Of the whole test, 0 to 1. */
    val progress: Float,
    val server: SpeedServer?,
    val latency: Double?,
    val jitter: Double?,
    /** The result once its stage is over, the live speed while it runs. */
    val download: Double?,
    val upload: Double?,
    val downSamples: List<SpeedSample>,
    val upSamples: List<SpeedSample>,
    val latencyPoints: List<Double>,
    val downLoadedPoints: List<Double>,
    val upLoadedPoints: List<Double>,
    val downBytes: Long,
    val upBytes: Long,
    /** Null until the test ends; an experience is missing when one of its inputs could not be measured. */
    val scores: Map<SpeedExperience, SpeedScore>?,
    val durationMs: Long,
) {
    val finished: Boolean get() = stage == SpeedStage.Done
    val downLoadedLatency: Double? get() = downLoadedPoints.takeIf { it.isNotEmpty() }?.let { SpeedMath.percentile(it, 0.5) }
    val upLoadedLatency: Double? get() = upLoadedPoints.takeIf { it.isNotEmpty() }?.let { SpeedMath.percentile(it, 0.5) }
    val downLoadedJitter: Double? get() = SpeedMath.jitter(downLoadedPoints)
    val upLoadedJitter: Double? get() = SpeedMath.jitter(upLoadedPoints)

    companion object {
        val Empty = SpeedSnapshot(null, 0f, null, null, null, null, null, emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), 0, 0, null, 0)
    }
}

/** One request as the transport saw it: milliseconds, and bytes received (headers and body). */
class SpeedRaw(val ttfb: Double, val payloadMs: Double, val transferSize: Long, val connectMs: Double)

class SpeedHttpException(val status: Int) : IOException("HTTP $status")

/** No server answered the selection pings. */
class NoSpeedServerException : IOException("no server")

/** Requests on lanes: 0 the latency pings, 1 the pings sent while the line is loaded, [SpeedEngine.STREAM_LANE] on the transfers. */
interface SpeedTransport {
    fun exchange(lane: Int, down: Boolean, bytes: Long): SpeedRaw
    /** Aborts whatever [lane] is doing, from another thread. */
    fun abort(lane: Int)
    /** Body bytes received ([down]) or sent so far on every lane, read live while requests run. */
    fun moved(down: Boolean): Long
    fun close()
}

/** CSV export: the latency pings, then every speed sample. */
object SpeedCsv {
    fun format(s: SpeedSnapshot): String = buildString {
        append("stage,time_ms,mbps,latency_ms")
        s.latencyPoints.forEach { append("\nping,,,").append(num(it)) }
        listOf("download" to (s.downSamples to s.downLoadedPoints), "upload" to (s.upSamples to s.upLoadedPoints)).forEach { (stage, data) ->
            data.first.forEach { append('\n').append(stage).append(',').append(it.atMs).append(',').append(num(it.bps / 1e6)).append(',') }
            data.second.forEach { append('\n').append(stage).append("_ping,,,").append(num(it)) }
        }
    }

    fun num(v: Double): String = String.format(java.util.Locale.US, "%.3f", v).trimEnd('0').trimEnd('.')
}

object SpeedMath {
    /** Linear interpolation between the closest ranks, 0 for no values. */
    fun percentile(values: List<Double>, p: Double): Double {
        if (values.isEmpty()) return 0.0
        val s = values.sorted()
        val idx = (s.size - 1) * p
        val rem = idx % 1
        if (rem == 0.0) return s[idx.toInt()]
        val lo = s[floor(idx).toInt()]
        val hi = s[ceil(idx).toInt()]
        return lo + (hi - lo) * rem
    }

    /** Mean absolute difference between consecutive samples; null under two samples. */
    fun jitter(values: List<Double>): Double? =
        if (values.size < 2) null else values.zipWithNext { a, b -> abs(a - b) }.sum() / (values.size - 1)

    /** The samples without their slowest 30 % and fastest 10 %, averaged; null with none. */
    fun speed(samples: List<Double>): Double? {
        if (samples.isEmpty()) return null
        val s = samples.sorted()
        val kept = s.subList((s.size * SpeedConfig.DROP_SLOWEST).toInt(), s.size - (s.size * SpeedConfig.DROP_FASTEST).toInt())
        return (kept.ifEmpty { s }).average()
    }

    private fun threshold(domain: List<Double>, range: List<Int>): (Double) -> Int = { v ->
        var i = 0
        while (i < domain.size && v >= domain[i]) i++
        range[i]
    }

    private val scoring: Map<String, (Double) -> Int> = mapOf(
        "latency" to threshold(listOf(10.0, 20.0, 50.0, 100.0, 500.0), listOf(20, 10, 5, 0, -10, -20)),
        "loadedLatencyIncrease" to threshold(listOf(10.0, 20.0, 50.0, 100.0, 500.0), listOf(20, 10, 5, 0, -10, -20)),
        "jitter" to threshold(listOf(10.0, 20.0, 100.0, 500.0), listOf(10, 5, 0, -10, -20)),
        "download" to threshold(listOf(1e6, 10e6, 50e6, 100e6), listOf(0, 5, 10, 20, 30)),
        "upload" to threshold(listOf(1e6, 10e6, 50e6, 100e6), listOf(0, 5, 10, 20, 30)),
    )

    /**
     * Cloudflare's AIM experiences (streaming, gaming, video calls) without their packet-loss term, which these servers
     * cannot measure: each counts the [LOSS_FREE] points a loss-free line scored for it there instead.
     */
    private val experiences: Map<SpeedExperience, Pair<List<String>, List<Double>>> = mapOf(
        SpeedExperience.Streaming to (listOf("latency", "download", "loadedLatencyIncrease") to listOf(15.0, 20.0, 40.0, 60.0)),
        SpeedExperience.Gaming to (listOf("latency", "loadedLatencyIncrease") to listOf(5.0, 15.0, 25.0, 30.0)),
        SpeedExperience.Rtc to (listOf("latency", "jitter", "loadedLatencyIncrease") to listOf(5.0, 15.0, 25.0, 40.0)),
    )
    private const val LOSS_FREE = 10

    /** Absent when never measured; a missing loaded latency next to a measured one makes the increase NaN, scored like the best band. */
    fun scores(download: Double?, upload: Double?, latency: Double?, jitter: Double?, downLoaded: Double?, upLoaded: Double?): Map<SpeedExperience, SpeedScore> {
        val increase = if (latency != null && latency != 0.0 && ((downLoaded ?: 0.0) != 0.0 || (upLoaded ?: 0.0) != 0.0)) {
            maxOf(downLoaded ?: Double.NaN, upLoaded ?: Double.NaN) - latency
        } else null
        val values = mapOf(
            "latency" to latency, "loadedLatencyIncrease" to increase,
            "jitter" to if (latency != null) jitter ?: Double.NaN else null, "download" to download, "upload" to upload,
        )
        val points = buildMap { scoring.forEach { (k, fn) -> values[k]?.let { put(k, fn(it)) } } }
        return buildMap {
            experiences.forEach { (e, def) ->
                val (input, thresholds) = def
                if (input.all { it in points }) {
                    val sum = maxOf(0, input.sumOf { points.getValue(it) } + LOSS_FREE)
                    put(e, SpeedScore(sum, threshold(thresholds, listOf(0, 1, 2, 3, 4))(sum.toDouble())))
                }
            }
        }
    }
}

/**
 * Runs a test: picks the server with the lowest latency among [candidates] (each reached through [connect]), measures
 * its latency, then downloads and uploads at full speed for [transferMs] each.
 */
class SpeedEngine(
    private val candidates: suspend () -> List<SpeedServer>,
    private val connect: (SpeedServer) -> SpeedTransport,
    private val now: () -> Long = System::currentTimeMillis,
    private val transferMs: Long = SpeedConfig.TRANSFER_MS,
) {
    private var snap = SpeedSnapshot.Empty
    private var started = 0L

    suspend fun run(onUpdate: (SpeedSnapshot) -> Unit): SpeedSnapshot {
        started = now()
        fun emit(f: SpeedSnapshot.() -> SpeedSnapshot) {
            snap = snap.f().copy(durationMs = now() - started)
            onUpdate(snap)
        }
        emit { copy(stage = SpeedStage.Server, progress = 0f) }
        val (server, transport) = pick()
        try {
            emit { copy(stage = SpeedStage.Ping, progress = 0.05f, server = server) }
            val pings = mutableListOf<Double>()
            repeat(SpeedConfig.PINGS) { i ->
                pings += io(transport, 0) { transport.exchange(0, true, 0) }.ttfb
                emit { copy(progress = 0.05f + 0.05f * (i + 1) / SpeedConfig.PINGS, latencyPoints = pings.toList(), latency = SpeedMath.percentile(pings, 0.5), jitter = SpeedMath.jitter(pings)) }
            }
            transfer(transport, true, ::emit)
            transfer(transport, false, ::emit)
            emit {
                copy(
                    stage = SpeedStage.Done, progress = 1f,
                    scores = SpeedMath.scores(download, upload, latency, jitter, downLoadedLatency, upLoadedLatency),
                )
            }
        } finally {
            transport.close()
        }
        return snap
    }

    /** Every candidate pinged at once; the lowest best time wins. Its connection is kept for the test, the others closed. */
    private suspend fun pick(): Pair<SpeedServer, SpeedTransport> = coroutineScope {
        val list = candidates()
        val opened = list.map { it to connect(it) }
        try {
            val tried = opened.map { (sv, t) ->
                async {
                    val best = try {
                        withTimeoutOrNull(SpeedConfig.SELECT_TIMEOUT_MS) {
                            (1..SpeedConfig.SELECT_PINGS).minOf { io(t, 0) { t.exchange(0, true, 0) }.ttfb }
                        }
                    } catch (e: CancellationException) {
                        // Cancelled by the user, not a server that failed: the test stops here.
                        throw e
                    } catch (_: Exception) {
                        null
                    }
                    Triple(sv, t, best)
                }
            }.awaitAll()
            val win = tried.filter { it.third != null }.minByOrNull { it.third!! } ?: throw NoSpeedServerException()
            opened.forEach { if (it.second !== win.second) it.second.close() }
            win.first to win.second
        } catch (e: Throwable) {
            opened.forEach { it.second.close() }
            throw e
        }
    }

    private suspend fun transfer(t: SpeedTransport, down: Boolean, emit: (SpeedSnapshot.() -> SpeedSnapshot) -> Unit) = coroutineScope {
        val stage = if (down) SpeedStage.Download else SpeedStage.Upload
        val p0 = if (down) 0.10f else 0.55f
        val base = t.moved(down)
        val start = now()
        val samples = mutableListOf<SpeedSample>()
        val loaded = mutableListOf<Double>()
        emit { copy(stage = stage, progress = p0) }
        val workers = (0 until SpeedConfig.STREAMS).map { i ->
            launch {
                val lane = STREAM_LANE + i
                var failures = 0
                while (isActive) {
                    try {
                        io(t, lane) { t.exchange(lane, down, if (down) SpeedConfig.DOWNLOAD_CHUNK else SpeedConfig.UPLOAD_CHUNK) }
                        failures = 0
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        // A server that refuses (an HTTP error) or keeps failing is not hammered for the rest of the stage.
                        if (e is SpeedHttpException || ++failures >= MAX_FAILURES) break
                        delay(200L * failures)
                    }
                }
            }
        }
        val pinger = launch {
            delay(SpeedConfig.LOADED_PING_EVERY_MS)
            while (isActive) {
                runCatching { io(t, 1) { t.exchange(1, true, 0) } }
                    .onSuccess { r -> synchronized(loaded) { loaded += r.ttfb } }
                    .onFailure { if (it is CancellationException) throw it }
                delay(SpeedConfig.LOADED_PING_EVERY_MS)
            }
        }
        var lastT = start
        var lastB = 0L
        while (true) {
            delay(SpeedConfig.SAMPLE_MS)
            val at = now()
            val bytes = t.moved(down) - base
            if (at > lastT) samples += SpeedSample(at - start, (bytes - lastB) * 8000.0 / (at - lastT))
            lastT = at
            lastB = bytes
            val done = at - start >= transferMs
            val live = samples.filter { it.atMs > at - start - SpeedConfig.LIVE_WINDOW_MS }.map { it.bps }.average().takeIf { !it.isNaN() }
            val result = if (done) SpeedMath.speed(samples.map { it.bps }) else live
            val points = synchronized(loaded) { loaded.toList() }
            val progress = p0 + 0.45f * ((at - start).toFloat() / transferMs).coerceAtMost(1f)
            emit {
                if (down) copy(progress = progress, download = result, downSamples = samples.toList(), downLoadedPoints = points, downBytes = bytes)
                else copy(progress = progress, upload = result, upSamples = samples.toList(), upLoadedPoints = points, upBytes = bytes)
            }
            if (done) break
        }
        workers.forEach { it.cancel() }
        pinger.cancel()
        if (lastB == 0L) throw IOException("nothing moved")
    }

    /** Blocking transport call that a cancelled coroutine aborts by closing the lane's connection. */
    private suspend fun <T> io(t: SpeedTransport, lane: Int, block: () -> T): T = coroutineScope {
        val done = AtomicBoolean(false)
        val watch = launch(start = CoroutineStart.UNDISPATCHED) {
            try { awaitCancellation() } finally { if (!done.get()) t.abort(lane) }
        }
        try {
            runInterruptible(Dispatchers.IO) { block() }
        } finally {
            done.set(true)
            watch.cancel()
        }
    }

    companion object {
        /** First lane of the transfer connections. */
        const val STREAM_LANE = 2
        /** Failed requests in a row after which a connection gives up for the stage. */
        const val MAX_FAILURES = 5
    }
}

/** HTTP/1.1 over TLS to a [SpeedServer], on a kept-alive socket per lane, counting the bytes moved as they go. */
class SpeedHttp(private val server: SpeedServer) : SpeedTransport {
    private val host = server.host
    /** Every request of a run carries a random id, so no cache in between answers it. */
    private val measId = (Math.random() * 1e16).toLong().toString()

    private val lanes = ConcurrentHashMap<Int, Lane>()
    private val live = AtomicLong()
    private val sentLive = AtomicLong()

    override fun moved(down: Boolean): Long = (if (down) live else sentLive).get()

    override fun exchange(lane: Int, down: Boolean, bytes: Long): SpeedRaw =
        lanes.getOrPut(lane) { Lane() }.exchange(down, bytes)

    override fun abort(lane: Int) {
        lanes[lane]?.closeSocket()
    }

    override fun close() {
        lanes.values.forEach { it.closeSocket() }
        lanes.clear()
    }

    private inner class Lane {
        @Volatile private var socket: Socket? = null
        private var input: InputStream? = null
        private var output: OutputStream? = null
        private val buf = ByteArray(64 * 1024)

        fun closeSocket() {
            runCatching { socket?.close() }
            socket = null
        }

        fun exchange(down: Boolean, bytes: Long): SpeedRaw {
            val path = server.path(down, bytes, measId)
            val reused = socket != null
            val connectMs = if (reused) 0.0 else connect()
            return try {
                send(path, if (down) 0 else bytes, connectMs)
            } catch (e: IOException) {
                closeSocket()
                // A kept-alive connection the server already closed fails before any answer: retry once on a new one.
                if (!reused || e is SpeedHttpException || e is Answered || Thread.currentThread().isInterrupted) throw (e as? Answered)?.cause ?: e
                try {
                    send(path, if (down) 0 else bytes, connect())
                } catch (again: Answered) {
                    throw again.cause
                }
            }
        }

        /** Returns the TCP handshake time (the browser's connectStart → secureConnectionStart). */
        private fun connect(): Double {
            val raw = Socket()
            socket = raw
            raw.tcpNoDelay = true
            val t0 = System.nanoTime()
            raw.connect(InetSocketAddress(host, server.port), 10_000)
            val tcp = (System.nanoTime() - t0) / 1e6
            val ssl = (SSLSocketFactory.getDefault() as SSLSocketFactory).createSocket(raw, host, server.port, true) as SSLSocket
            socket = ssl
            ssl.soTimeout = 30_000
            ssl.sslParameters = ssl.sslParameters.apply { endpointIdentificationAlgorithm = "HTTPS" }
            ssl.startHandshake()
            input = BufferedInputStream(ssl.inputStream, 64 * 1024)
            output = ssl.outputStream
            return tcp
        }

        private fun send(path: String, upload: Long, connectMs: Double): SpeedRaw {
            val out = output!!
            val inp = input!!
            val head = buildString {
                append(if (upload > 0) "POST" else "GET").append(' ').append(path).append(" HTTP/1.1\r\n")
                append("Host: ").append(host).append(if (server.port != 443) ":${server.port}" else "").append("\r\n")
                append("User-Agent: ").append(USER_AGENT).append("\r\n")
                append("Accept: */*\r\nAccept-Encoding: identity\r\nCache-Control: no-cache\r\n")
                append("Referer: https://www.speedtest.net/\r\n")
                if (upload > 0) append("Content-Type: application/octet-stream\r\nContent-Length: ").append(upload).append("\r\n")
                append("Connection: keep-alive\r\n\r\n")
            }.toByteArray()
            val t0 = System.nanoTime()
            out.write(head)
            var left = upload
            while (left > 0) {
                val n = minOf(left, ZEROS.size.toLong()).toInt()
                out.write(ZEROS, 0, n)
                left -= n
                sentLive.addAndGet(n.toLong())
            }
            out.flush()
            val first = inp.read()
            if (first < 0) throw IOException("connection closed")
            val tFirst = System.nanoTime()
            try {
                var received = 1L
                val lines = mutableListOf<String>()
                val line = StringBuilder().append(first.toChar())
                while (true) {
                    val c = inp.read()
                    if (c < 0) throw IOException("connection closed")
                    // A server sending endless headers would fill the memory: real ones send a few hundred bytes.
                    if (++received > MAX_HEADER_BYTES) throw IOException("headers too long")
                    if (c == '\n'.code) {
                        val l = line.toString().trimEnd('\r')
                        line.setLength(0)
                        if (l.isEmpty()) break
                        lines += l
                    } else line.append(c.toChar())
                }
                val status = lines.firstOrNull()?.split(' ')?.getOrNull(1)?.toIntOrNull() ?: throw IOException("bad status line")
                val headers = lines.drop(1).mapNotNull { h -> h.indexOf(':').takeIf { it > 0 }?.let { h.substring(0, it).trim().lowercase() to h.substring(it + 1).trim() } }
                fun header(name: String) = headers.filter { it.first == name }.map { it.second }
                val length = header("content-length").firstOrNull()?.toLongOrNull()
                val chunked = header("transfer-encoding").any { it.contains("chunked", true) }
                received += when {
                    chunked -> readChunked(inp)
                    length != null -> readExactly(inp, length)
                    else -> readToEnd(inp).also { closeSocket() }
                }
                val tEnd = System.nanoTime()
                if (header("connection").any { it.equals("close", true) }) closeSocket()
                if (status !in 200..299) {
                    closeSocket()
                    throw SpeedHttpException(status)
                }
                return SpeedRaw(
                    ttfb = (tFirst - t0) / 1e6,
                    payloadMs = (tEnd - tFirst) / 1e6,
                    transferSize = received,
                    connectMs = connectMs,
                )
            } catch (e: SpeedHttpException) {
                throw e
            } catch (e: IOException) {
                throw Answered(e)
            }
        }

        private fun readExactly(inp: InputStream, n: Long): Long {
            var left = n
            while (left > 0) {
                val r = inp.read(buf, 0, minOf(left, buf.size.toLong()).toInt())
                if (r < 0) throw IOException("connection closed")
                left -= r
                live.addAndGet(r.toLong())
            }
            return n
        }

        private fun readToEnd(inp: InputStream): Long {
            var total = 0L
            while (true) {
                val r = inp.read(buf)
                if (r < 0) return total
                total += r
                live.addAndGet(r.toLong())
            }
        }

        private fun readChunked(inp: InputStream): Long {
            var total = 0L
            while (true) {
                val sizeLine = readLine(inp)
                total += sizeLine.length + 2
                val size = sizeLine.substringBefore(';').trim().toLongOrNull(16)?.takeIf { it >= 0 } ?: throw IOException("bad chunk size")
                if (size == 0L) {
                    while (true) {
                        val trailer = readLine(inp)
                        total += trailer.length + 2
                        if (trailer.isEmpty()) return total
                    }
                }
                total += readExactly(inp, size)
                total += readLine(inp).length + 2
            }
        }

        private fun readLine(inp: InputStream): String {
            val sb = StringBuilder()
            while (true) {
                val c = inp.read()
                if (c < 0) throw IOException("connection closed")
                if (c == '\n'.code) return sb.toString().trimEnd('\r')
                if (sb.length >= MAX_HEADER_BYTES) throw IOException("line too long")
                sb.append(c.toChar())
            }
        }
    }

    /** A failure after the server started answering: never retried. */
    private class Answered(override val cause: IOException) : IOException(cause)

    companion object {
        const val USER_AGENT = SpeedServers.USER_AGENT
        /** Status line and headers of one answer, or one line of a chunked body, at most. */
        private const val MAX_HEADER_BYTES = 32 * 1024
        private val ZEROS = ByteArray(64 * 1024) { '0'.code.toByte() }
    }
}
