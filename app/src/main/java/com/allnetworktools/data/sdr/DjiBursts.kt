package com.allnetworktools.data.sdr

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/** One narrow burst, shaped like those a DJI remote control sends. */
class DjiBurst(
    val startS: Double,
    val lengthS: Double,
    /** Centre, from the tuned frequency. */
    val offsetHz: Double,
    val widthHz: Double,
    val snrDb: Double,
    /** Mean power over the burst, on the scale of the samples. */
    val power: Double,
    /** Squared likeness 66.7 µs later (15 kHz subcarriers), and what the delays around give. */
    val like15: Double, val around15: Double,
    /** The same 33.3 µs later (30 kHz). */
    val like30: Double, val around30: Double,
)

/** Bursts of one remote control in one capture: all on the same time grid. */
class DjiRcCatch(val spacingKHz: Int, val bursts: List<DjiBurst>)

/**
 * Takes a capture of some 160 ms of 20 MS/s apart. A DJI drone and its remote control answer each other on the same
 * bands: the drone with wide bursts that stay on their channel, the control with short narrow ones that hop. From the
 * talk "From Silicon to Spectrum" (40C3): O4 sends 145 carriers every 30 kHz for 0.40 ms each 2.5 ms; O3 and before
 * send 73 or 145 carriers every 15 kHz for 0.5 to 0.6 ms, 4 then 6 ms apart.
 */
class DjiCapture(private val rate: Double) {
    private val fft = Fft(NFFT)
    private val win = FloatArray(NFFT) { (0.5 - 0.5 * cos(2 * PI * it / NFFT)).toFloat() }
    private val big = Fft(BIG)
    private var frames = 0
    /** Power per frame and group of [GROUP] bins, lowest frequency first, smoothed over three frames. */
    private var cells = FloatArray(0)
    private val floor = FloatArray(BANDS)
    private var buf = ByteArray(0)
    private var samples = 0
    private val bandHz = rate / BANDS
    private val hopS = HOP / rate

    /** Reads [len] bytes of [data], which must stay as they are until the next load. */
    fun load(data: ByteArray, len: Int) {
        buf = data
        samples = len / 2
        frames = max(0, (samples - NFFT) / HOP + 1)
        if (cells.size < frames * BANDS) cells = FloatArray(frames * BANDS)
        var mr = 0L; var mi = 0L
        for (i in 0 until samples) { mr += data[2 * i]; mi += data[2 * i + 1] }
        val dr = if (samples > 0) mr.toFloat() / samples else 0f
        val di = if (samples > 0) mi.toFloat() / samples else 0f
        val re = FloatArray(NFFT); val im = FloatArray(NFFT)
        for (t in 0 until frames) {
            val at = t * HOP
            for (i in 0 until NFFT) { re[i] = (data[2 * (at + i)] - dr) * win[i]; im[i] = (data[2 * (at + i) + 1] - di) * win[i] }
            fft.forward(re, im)
            for (b in 0 until BANDS) {
                var p = 0f
                for (k in b * GROUP until (b + 1) * GROUP) { val j = (k + NFFT / 2) % NFFT; p += re[j] * re[j] + im[j] * im[j] }
                cells[t * BANDS + b] = p / GAIN
            }
        }
        val before = FloatArray(BANDS); val here = FloatArray(BANDS)
        for (t in 0 until frames) for (b in 0 until BANDS) {
            here[b] = cells[t * BANDS + b]
            val a = if (t > 0) before[b] else here[b]
            val c = if (t < frames - 1) cells[(t + 1) * BANDS + b] else here[b]
            cells[t * BANDS + b] = (a + here[b] + c) / 3
            before[b] = here[b]
        }
        val some = FloatArray((frames + 7) / 8)
        for (b in 0 until BANDS) {
            for (i in some.indices) some[i] = cells[i * 8 * BANDS + b]
            some.sort()
            // The quiet fifth, brought to the mean of plain noise.
            floor[b] = if (some.isEmpty()) 1f else max(some[some.size / 5] * 1.4f, 0.002f)
        }
    }

    /** The bursts of the size of a remote control's. */
    fun bursts(): List<DjiBurst> {
        val size = frames * BANDS
        val lit = BooleanArray(size)
        for (t in 0 until frames) {
            var top = 0f
            for (b in 0 until BANDS) top = max(top, cells[t * BANDS + b])
            for (b in 0 until BANDS) { val p = cells[t * BANDS + b]; lit[t * BANDS + b] = p > RISE * floor[b] && p > top / 300 }
        }
        val out = ArrayList<DjiBurst>()
        var queue = IntArray(4096)
        for (first in 0 until size) {
            if (!lit[first]) continue
            var head = 0
            var tail = 0
            queue[tail++] = first
            lit[first] = false
            var t0 = Int.MAX_VALUE; var t1 = 0; var b0 = Int.MAX_VALUE; var b1 = 0
            while (head < tail) {
                val c = queue[head++]
                val t = c / BANDS; val b = c % BANDS
                t0 = min(t0, t); t1 = max(t1, t); b0 = min(b0, b); b1 = max(b1, b)
                if (tail + 4 > queue.size) queue = queue.copyOf(queue.size * 2)
                if (b > 0 && lit[c - 1]) { lit[c - 1] = false; queue[tail++] = c - 1 }
                if (b < BANDS - 1 && lit[c + 1]) { lit[c + 1] = false; queue[tail++] = c + 1 }
                if (t > 0 && lit[c - BANDS]) { lit[c - BANDS] = false; queue[tail++] = c - BANDS }
                if (t < frames - 1 && lit[c + BANDS]) { lit[c + BANDS] = false; queue[tail++] = c + BANDS }
            }
            val length = (t1 - t0 + 1) * hopS
            if (tail >= MIN_CELLS && length in 250e-6..900e-6) measure(t0, t1, b0, b1)?.let { out += it }
        }
        return out
    }

    private fun measure(t0: Int, t1: Int, b0: Int, b1: Int): DjiBurst? {
        // The spectrum of its middle: edges at a quarter of its level.
        val from = t0 + (t1 - t0) / 4
        val to = t1 - (t1 - t0) / 4
        val spec = FloatArray(b1 - b0 + 1) { i -> var s = 0f; for (t in from..to) s += cells[t * BANDS + b0 + i]; s / (to - from + 1) - floor[b0 + i] }
        val top = spec.sortedDescending().let { it[it.size / 6] }
        if (top <= 0) return null
        var lo = spec.indices.maxBy { spec[it] }
        var hi = lo
        while (lo > 0 && (spec[lo - 1] > top / 4 || (lo > 1 && spec[lo - 2] > top / 4))) lo--
        while (hi < spec.size - 1 && (spec[hi + 1] > top / 4 || (hi < spec.size - 2 && spec[hi + 2] > top / 4))) hi++
        val width = (hi - lo + 0.5) * bandHz
        val middle = (b0 + (lo + hi + 1) / 2.0 - BANDS / 2) * bandHz
        if (width !in MIN_WIDTH..MAX_WIDTH || abs(middle) + width / 2 > rate / 2 - EDGE) return null
        val a = b0 + lo
        val z = b0 + hi
        var quiet = 0f
        for (b in a..z) quiet += floor[b]
        fun level(t: Int): Float { var s = 0f; for (b in a..z) s += cells[t * BANDS + b]; return s - quiet }
        var full = 0.0
        for (t in from..to) full += level(t)
        full /= to - from + 1
        var start = (from + to) / 2
        var end = start
        while (start > 0 && level(start - 1) > full / 2 && end - start < MAX_FRAMES) start--
        while (end < frames - 1 && level(end + 1) > full / 2 && end - start < MAX_FRAMES) end++
        // Cut by an end of the capture: its length is not known.
        if (start == 0 || end == frames - 1) return null
        val length = (end - start + 1) * hopS
        if (length !in MIN_LENGTH..MAX_LENGTH) return null
        val startS = (start * HOP + NFFT / 2 - HOP / 2) / rate
        val like = likeness(startS, length, middle, width)
        return DjiBurst(startS, length, middle, width, 10 * log10(full / quiet), full, like[0], like[1], like[2], like[3])
    }

    /** How alike the burst is to itself one symbol later, for both spacings: read from its spectrum, in its band alone. */
    private fun likeness(startS: Double, length: Double, middle: Double, width: Double): DoubleArray {
        val re = FloatArray(BIG); val im = FloatArray(BIG)
        val from = ((startS - 15e-6) * rate).toInt().coerceAtLeast(0)
        val n = min(((length + 30e-6) * rate).toInt(), min(BIG - (68e-6 * rate).toInt(), samples - from))
        for (i in 0 until n) { re[i] = buf[2 * (from + i)].toFloat(); im[i] = buf[2 * (from + i) + 1].toFloat() }
        big.forward(re, im)
        val step = rate / BIG
        val lo = ((middle - width / 2) / step).toInt()
        val hi = ((middle + width / 2) / step).toInt()
        val p = FloatArray(hi - lo + 1) { val k = (lo + it) and (BIG - 1); if (abs(lo + it) < 40) 0f else re[k] * re[k] + im[k] * im[k] }
        var sum = 0.0
        for (v in p) sum += v
        if (sum <= 0) return DoubleArray(4) { 1.0 }
        fun at(delay: Double): Double {
            val w = 2 * PI * step * delay
            val c = cos(w); val s = sin(w)
            var x = 1.0; var y = 0.0; var a = 0.0; var b = 0.0
            for (v in p) { a += v * x; b += v * y; val q = x * c - y * s; y = x * s + y * c; x = q }
            return (a * a + b * b) / (sum * sum)
        }
        val out = DoubleArray(4)
        for ((i, khz) in intArrayOf(15, 30).withIndex()) {
            val delay = 1e-3 / khz
            out[2 * i] = at(delay)
            var around = 0.0
            for (d in BESIDE) around += at(delay - d) + at(delay + d)
            out[2 * i + 1] = around / (2 * BESIDE.size)
        }
        return out
    }

    /** Level over the noise of what is on the air between two frequencies from the tuned one, while it is. */
    fun snrDb(fromHz: Double, toHz: Double): Double {
        val a = (fromHz / bandHz + BANDS / 2).toInt().coerceIn(0, BANDS - 1)
        val z = (toHz / bandHz + BANDS / 2).toInt().coerceIn(a, BANDS - 1)
        if (frames < 16) return 0.0
        val s = FloatArray(frames / 4) { t -> var p = 0f; for (b in a..z) p += cells[4 * t * BANDS + b]; p }
        s.sort()
        return 10 * log10(max(s[s.size * 17 / 20] / s[s.size / 20] - 1f, 0.1f).toDouble())
    }

    companion object {
        private const val NFFT = 512
        private const val HOP = 256
        private const val GROUP = 4
        private const val BANDS = NFFT / GROUP
        private const val BIG = 16384
        /** Of the window and the transform, so that a cell holds the power of the samples in its band. */
        private const val GAIN = NFFT * NFFT * 0.375f
        private const val RISE = 3f
        private const val MIN_CELLS = 80
        private const val MIN_WIDTH = 0.8e6
        private const val MAX_WIDTH = 5.6e6
        private const val MIN_LENGTH = 330e-6
        private const val MAX_LENGTH = 720e-6
        private const val MAX_FRAMES = 80
        private const val EDGE = 0.5e6
        private val BESIDE = doubleArrayOf(2.6e-6, 3.7e-6, 5.1e-6, 6.6e-6, 8.3e-6)
    }
}

/** Tells the bursts of a remote control among others by their size and their time grid. */
object DjiRcGrid {
    private const val TOLERANCE = 70e-6
    private const val MIN_BURSTS = 3

    fun find(bursts: List<DjiBurst>): List<DjiRcCatch> = listOfNotNull(
        on(30, bursts.filter { it.widthHz in 3.6e6..5.4e6 && it.lengthS in 340e-6..480e-6 }, 2.5e-3, doubleArrayOf(0.0)),
        on(15, bursts.filter { it.widthHz in 0.85e6..3.3e6 && it.lengthS in 430e-6..710e-6 }, 10e-3, doubleArrayOf(0.0, 4e-3)),
    )

    /** The most bursts of one width that start at one of [phases] of a common [period]; null when too few or too mixed. */
    private fun on(khz: Int, all: List<DjiBurst>, period: Double, phases: DoubleArray): DjiRcCatch? {
        val best = all.flatMap { ref ->
            val alike = all.filter { abs(it.widthHz - ref.widthHz) < 0.25 * ref.widthHz && abs(it.lengthS - ref.lengthS) < 60e-6 }
            phases.map { shift ->
                val origin = ref.startS - shift
                alike.filter { b -> phases.any { p -> val d = (b.startS - origin - p) / period; abs(d - Math.round(d)) * period < TOLERANCE } } to alike.size
            }
        }.maxByOrNull { it.first.size } ?: return null
        val (on, among) = best
        // On both phases when there are two: bursts 10 ms apart alone are less telling.
        return if (on.size >= MIN_BURSTS && on.size >= 0.6 * among) DjiRcCatch(khz, on) else null
    }
}

/** A DJI remote control on the air. */
data class DjiRc(
    val spacingKHz: Int,
    val widthMHz: Double,
    /** 24, 51 or 58, as many as it was heard on. */
    val bands: List<Int>,
    val lastMhz: Double,
    val channels: Int,
    val bursts: Int,
    val snrDb: Double,
    val levels: List<Double>,
    val firstSeenMs: Long,
    val lastSeenMs: Long,
)

/**
 * Adds up what captures hold. A remote control is shown once heard in two of them, on several channels, when its bursts
 * taken together repeat one symbol later as OFDM does: one alone is too short to tell.
 */
class DjiRcTracker {
    private class Hit(val atMs: Long, val band: Int, val centreMhz: Double, val c: DjiRcCatch, val levelDb: Double)

    private val hits = ArrayList<Hit>()
    private val first = HashMap<Int, Long>()

    /** Bursts heard with the radio at [centreMhz] and [gainDb] of gain, which is taken off the level. */
    fun add(band: Int, centreMhz: Double, catches: List<DjiRcCatch>, nowMs: Long, gainDb: Int = 0) {
        for (c in catches) hits += Hit(nowMs, band, centreMhz, c, 10 * log10(c.bursts.map { it.power }.average() + 1e-9) - gainDb)
    }

    /** Where something was heard since [sinceMs] that is not yet enough: worth another listen. */
    fun doubts(sinceMs: Long, nowMs: Long): List<Double> {
        val sure = state(nowMs).map { it.spacingKHz }
        return hits.filter { it.atMs >= sinceMs && it.c.spacingKHz !in sure }.map { it.centreMhz }.distinct()
    }

    fun state(nowMs: Long): List<DjiRc> {
        hits.removeAll { nowMs - it.atMs > FORGET_MS }
        return listOf(15, 30).mapNotNull { khz ->
            val mine = hits.filter { it.c.spacingKHz == khz }
            val bursts = mine.flatMap { h -> h.c.bursts.map { h to it } }
            val channels = channels(bursts.map { (h, b) -> h.centreMhz + b.offsetHz / 1e6 })
            if (mine.size < 2 || bursts.size < MIN_BURSTS || channels < 2 || sureness(khz, bursts.map { it.second }) < MIN_SURENESS) {
                first.remove(khz)
                return@mapNotNull null
            }
            val last = mine.last()
            DjiRc(
                khz, bursts.map { it.second.widthHz }.sorted()[bursts.size / 2] / 1e6, mine.map { it.band }.distinct().sorted(),
                last.centreMhz + last.c.bursts.last().offsetHz / 1e6, channels, bursts.size, last.c.bursts.map { it.snrDb }.average(),
                // A level only compares with others of its band.
                mine.filter { it.band == last.band }.map { it.levelDb }.takeLast(30), first.getOrPut(khz) { mine.first().atMs }, last.atMs,
            )
        }.sortedByDescending { it.lastSeenMs }
    }

    fun clear() { hits.clear(); first.clear() }

    companion object {
        private const val FORGET_MS = 60_000L
        private const val MIN_BURSTS = 7
        private const val MIN_SURENESS = 5.0

        /** By how many standard deviations the bursts are more alike one symbol later than at the delays around. */
        internal fun sureness(khz: Int, b: List<DjiBurst>): Double {
            var like = 0.0
            var around = 0.0
            for (x in b) { like += if (khz == 15) x.like15 else x.like30; around += if (khz == 15) x.around15 else x.around30 }
            return if (around <= 0) 0.0 else (like / around - 1) * sqrt(b.size.toDouble())
        }

        private fun channels(mhz: List<Double>): Int {
            var n = 0
            var last = Double.NEGATIVE_INFINITY
            for (f in mhz.sorted()) if (f - last >= 0.7) { n++; last = f }
            return n
        }
    }
}
