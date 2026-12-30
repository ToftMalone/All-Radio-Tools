package com.allnetworktools.data.sdr

import kotlin.math.hypot
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.sqrt

/** What a listen to one window says about DJI's video link. */
data class LinkLook(
    /** The likeness one symbol later, against that of the delays around: noise and other signals stay near 1. */
    val score: Double,
    /** The likeness itself, 0 to 1: about 0.06, the share of the guard interval, when the link is all there is to hear. */
    val likeness: Double,
    /** Spacing of the subcarriers: 15 or 30 kHz. */
    val spacingKHz: Int,
    /** Power of what repeats, whatever else is heard: a level, on the scale of the samples. */
    val power: Double,
    /** Where it lies in the window: from and to, in MHz from the tuned frequency; null when it was not measured. */
    val span: ClosedFloatingPointRange<Double>? = null,
    val snrDb: Double = 0.0,
) {
    /** Strong enough, and as wide as a drone sends: 10 MHz at least, or what an edge of the window lets see of them. */
    val isLink: Boolean get() = score >= MIN_SCORE && (span == null || width >= 7 || (width >= 4 && (span.start <= -9 || span.endInclusive >= 9)))
    val isClear: Boolean get() = score >= MIN_SCORE
    val width: Double get() = span?.let { it.endInclusive - it.start } ?: 0.0

    private companion object { const val MIN_SCORE = 7.0 }
}

/**
 * Looks for the video link of DJI drones (OcuSync, O3, O4), from complex I/Q (signed bytes) at [rate] samples/s. It is
 * OFDM with subcarriers every 15 kHz, 30 kHz on some models: the end of each symbol is repeated before it, so the signal
 * is like itself 66.7 or 33.3 µs later and only there. Wi-Fi, whose symbols last 3.2 or 12.8 µs, is not. Added up over a
 * tenth of a second this shows a link well under the noise, which matters with a HackRF, rather deaf at 5 GHz. The
 * drone shares its time with the remote control, so its signal comes and goes.
 *
 * Presence only: nothing is demodulated. LTE and 5G share these spacings: see [DjiLinkScan] for how they are told apart.
 */
class DjiLinkDetector(private val rate: Double) {
    private val lags: IntArray
    private val sumRe: DoubleArray
    private val sumIm: DoubleArray
    private val rawRe: DoubleArray
    private val rawIm: DoubleArray
    private var chunks = 0L
    private var sums = DoubleArray(0)
    private var re = FloatArray(0)
    private var im = FloatArray(0)

    init {
        // For each spacing, the two delays around the symbol's length, then those beside it.
        lags = Spacings.flatMap { khz ->
            val at = (rate / (khz * 1e3)).toInt()
            listOf(at, at + 1) + Beside.flatMap { listOf(at - it, at + 1 + it) }
        }.toIntArray()
        sumRe = DoubleArray(lags.size)
        sumIm = DoubleArray(lags.size)
        rawRe = DoubleArray(lags.size)
        rawIm = DoubleArray(lags.size)
    }

    private val maxLag = lags.max()

    /**
     * [len] bytes of [buf] from [from]. Each piece stands alone, so what is lost or left out between two does no harm.
     */
    fun feed(buf: ByteArray, len: Int, from: Int = 0) {
        val n = len / 2
        if (n < maxLag + CHUNK) return
        if (re.size < n) { re = FloatArray(n); im = FloatArray(n); sums = DoubleArray(n + 1) }
        var mr = 0L
        var mi = 0L
        for (i in 0 until n) { mr += buf[from + 2 * i]; mi += buf[from + 2 * i + 1] }
        val dr = mr.toFloat() / n
        val di = mi.toFloat() / n
        for (i in 0 until n) {
            re[i] = buf[from + 2 * i] - dr; im[i] = buf[from + 2 * i + 1] - di
            sums[i + 1] = sums[i] + re[i] * re[i] + im[i] * im[i]
        }
        fun power(at: Int) = max(sums[at + CHUNK] - sums[at], 0.05 * CHUNK)
        var at = 0
        while (at + CHUNK + maxLag <= n) {
            // Each piece counts alike, for what it shares with the one a symbol later: a loud Wi-Fi packet does not drown
            // what is heard between packets, nor the pauses of a loud link the link itself.
            val here = power(at)
            for (l in lags.indices) {
                val lag = lags[l]
                var a = 0f
                var b = 0f
                for (i in at until at + CHUNK) {
                    val r1 = re[i]; val i1 = im[i]; val r2 = re[i + lag]; val i2 = im[i + lag]
                    a += r1 * r2 + i1 * i2
                    b += r1 * i2 - i1 * r2
                }
                val both = sqrt(here * power(at + lag))
                sumRe[l] += a / both
                sumIm[l] += b / both
                rawRe[l] += a.toDouble()
                rawIm[l] += b.toDouble()
            }
            chunks++
            at += CHUNK
        }
    }

    fun look(): LinkLook {
        if (chunks == 0L) return LinkLook(0.0, 0.0, Spacings[0], 0.0)
        val v = DoubleArray(lags.size) { hypot(sumRe[it], sumIm[it]) / chunks }
        val each = lags.size / Spacings.size
        return Spacings.mapIndexed { s, khz ->
            val from = s * each
            val best = if (v[from] >= v[from + 1]) from else from + 1
            val top = v[best]
            var sq = 0.0
            var beside = 0.0
            for (k in from + 2 until from + each) { sq += v[k] * v[k]; beside = max(beside, v[k]) }
            val rms = sqrt(sq / (each - 2))
            // A steady carrier is alike at every delay: the symbol's must stand clear of the best of the others too.
            LinkLook(if (top > 2.5 * beside) top / max(rms, 1e-12) else 0.0, top, khz, hypot(rawRe[best], rawIm[best]) / (chunks * CHUNK))
        }.maxBy { it.score }
    }

    /**
     * The part of the window that repeats one symbol of [khz] later, in MHz from the tuned frequency: the spectrum shared
     * by pieces that far apart, against that of pieces a little further. [parts] are the bytes of [buf] to look at.
     */
    fun span(buf: ByteArray, parts: List<IntRange>, khz: Int): ClosedFloatingPointRange<Double>? {
        val exact = rate / (khz * 1e3)
        val delays = intArrayOf(Math.round(exact).toInt(), Math.round(exact).toInt() + (3e-6 * rate).toInt())
        val n = CHUNK
        val fft = Fft(n)
        val sr = Array(2) { FloatArray(n) }
        val si = Array(2) { FloatArray(n) }
        val r = Array(3) { FloatArray(n) }
        val q = Array(3) { FloatArray(n) }
        val reach = delays[1] + n
        for (part in parts) {
            var at = part.first / 2
            while (at + reach <= part.last / 2) {
                for (k in 0..2) {
                    val o = at + if (k == 0) 0 else delays[k - 1]
                    var a = 0f; var b = 0f
                    for (i in 0 until n) { r[k][i] = buf[2 * (o + i)].toFloat(); q[k][i] = buf[2 * (o + i) + 1].toFloat(); a += r[k][i]; b += q[k][i] }
                    a /= n; b /= n
                    var p = 0f
                    for (i in 0 until n) { r[k][i] -= a; q[k][i] -= b; p += r[k][i] * r[k][i] + q[k][i] * q[k][i] }
                    val g = 1 / sqrt(max(p, 1f))
                    for (i in 0 until n) { r[k][i] *= g; q[k][i] *= g }
                    fft.forward(r[k], q[k])
                }
                for (d in 0..1) for (i in 0 until n) {
                    sr[d][i] += r[0][i] * r[d + 1][i] + q[0][i] * q[d + 1][i]
                    si[d][i] += r[0][i] * q[d + 1][i] - q[0][i] * r[d + 1][i]
                }
                at += n
            }
        }
        // Per MHz, the phase that the fraction of a sample gives each frequency taken off; 3 µs further turn it three times.
        val slots = (rate / 1e6).toInt()
        val levels = Array(2) { d ->
            DoubleArray(slots) { m ->
                var a = 0.0; var b = 0.0
                for (k in m * n / slots until (m + 1) * n / slots) {
                    val f = k - n / 2
                    if (kotlin.math.abs(f) <= 1) continue
                    val j = (f + n) % n
                    val w = -2 * Math.PI * f / n * (delays[0] - exact)
                    val c = kotlin.math.cos(w); val s = kotlin.math.sin(w)
                    a += sr[d][j] * c - si[d][j] * s; b += sr[d][j] * s + si[d][j] * c
                }
                hypot(a, b)
            }
        }
        val noise = sqrt(levels[1].sumOf { it * it } / slots)
        val top = levels[0].sortedDescending()[2]
        val on = BooleanArray(slots) { levels[0][it] > max(2.5 * noise, 0.2 * top) }
        // The longest stretch, holes of one slot bridged.
        var best: IntRange? = null
        var i = 0
        while (i < slots) {
            if (!on[i]) { i++; continue }
            var e = i
            while (e + 1 < slots && (on[e + 1] || (e + 2 < slots && on[e + 2]))) e++
            if (best == null || e - i > best.last - best.first) best = i..e
            i = e + 1
        }
        return best?.let { (it.first - slots / 2.0)..(it.last + 1 - slots / 2.0) }
    }

    companion object {
        private val Spacings = listOf(15, 30)
        private val Beside = intArrayOf(6, 9, 13, 18, 24, 31).toList()
        private const val CHUNK = 512
    }
}

/** What one capture holds: the drone's video link, the bursts of a remote control. */
class DjiHeard(val link: LinkLook, val rc: List<DjiRcCatch>)

/** Takes captures apart: see [DjiCapture] and [DjiLinkDetector]. */
class DjiListener(private val rate: Double) {
    private val capture = DjiCapture(rate)

    /** What [len] bytes of [buf], samples in a row, hold. */
    fun hear(buf: ByteArray, len: Int): DjiHeard {
        capture.load(buf, len)
        val bursts = capture.bursts()
        // Narrow bursts are not the drone's: left out, a control close by does not pass for one.
        val parts = ArrayList<IntRange>()
        var from = 0
        for (b in bursts.sortedBy { it.startS }) {
            val a = 2 * ((b.startS - MARGIN_S) * rate).toInt()
            val z = 2 * ((b.startS + b.lengthS + MARGIN_S) * rate).toInt()
            if (a > from) parts += from until a
            from = max(from, z)
        }
        if (from < len) parts += from until len
        val det = DjiLinkDetector(rate)
        for (p in parts) {
            var at = p.first
            while (at < p.last) { val n = minOf(PIECE, p.last + 1 - at); det.feed(buf, n, at); at += n }
        }
        var look = det.look()
        if (look.isClear) {
            val span = det.span(buf, parts, look.spacingKHz)
            look = if (span == null) look.copy(score = 0.0) else look.copy(span = span, snrDb = capture.snrDb(span.start * 1e6, span.endInclusive * 1e6))
        }
        return DjiHeard(look, DjiRcGrid.find(bursts))
    }

    private companion object {
        const val MARGIN_S = 20e-6
        const val PIECE = 131072
    }
}

/** The link found by a pass: where, how strong, and its subcarriers. */
data class LinkSighting(
    val centreMhz: Double, val power: Double, val spacingKHz: Int,
    /** Width seen, in MHz, and level over the noise. */
    val widthMHz: Double = 0.0, val snrDb: Double = 0.0,
) {
    /** Level in dB, on no absolute scale: only good for its trend. */
    val levelDb: Double get() = 10 * log10(power + 1e-9)
}

/** What a pass over the band ended on: a link, a mobile phone leaking in ([leak]), or neither. */
data class LinkPass(val sighting: LinkSighting?, val leak: Boolean)

/** The bands of DJI drones, 24, 51 and 58, and how each is searched for the video link. */
object DjiLinkScan {
    val bands = listOf(24, 51, 58)

    /** Every link is at least 10 MHz wide: each falls for a good part in one of these. */
    fun windows(band: Int): List<Double> = when (band) {
        24 -> (0..4).map { 2410.0 + 16 * it }
        51 -> (0..5).map { 5160.0 + 16 * it }
        else -> (0..7).map { 5735.0 + 16 * it }
    }

    /**
     * Just outside the band, where a drone does not send. 4G and 5G phones use the same subcarriers and leak in whatever
     * the frequency tuned (around 5.2 GHz a HackRF first brings the signal down to some 2.51 GHz, a band of theirs):
     * heard here as well, it is not a drone. Not at 2.4 GHz: cells really send on both sides of it (bands 40 and 41), and
     * what counts there is that the signal stays in place, see [staysInPlace].
     */
    fun controls(band: Int): List<Double> = when (band) {
        24 -> emptyList()
        51 -> listOf(5125.0, 5280.0)
        else -> listOf(5700.0, 5875.0)
    }

    /**
     * One pass over a band. [listen] tunes, listens and answers, null once stopped (null then, too). Phones send in
     * bursts, a drone's video goes on: the link must be there at each of [ROUNDS] more listens, and nothing of the kind
     * at the controls visited in between.
     */
    fun pass(band: Int, listen: (Double) -> LinkLook?): LinkPass? {
        val hits = ArrayList<Pair<Double, LinkLook>>()
        for (w in windows(band)) { val l = listen(w) ?: return null; if (l.isLink) hits += w to l }
        val (best, first) = hits.maxByOrNull { it.second.power } ?: return LinkPass(null, false)
        val same = hits.filter { it.second.spacingKHz == first.spacingKHz }
        val spans = same.mapNotNull { (w, l) -> l.span?.let { (w + it.start)..(w + it.endInclusive) } }.sortedBy { it.start }
        val mine = first.span?.let { (best + it.start)..(best + it.endInclusive) }
        if (band != 24) {
            val controls = controls(band)
            for (n in 0 until ROUNDS) {
                val outside = listen(controls[n % controls.size]) ?: return null
                // A drone very close may leave a trace outside the band, far weaker than itself; what leaks in is as strong there.
                if (outside.score >= CONTROL_SCORE && outside.power > 0.05 * first.power) return LinkPass(null, true)
                val again = listen(best) ?: return null
                if (!again.isLink || again.spacingKHz != first.spacingKHz) return LinkPass(null, false)
            }
        }
        if (mine == null) {
            if (band == 24) return LinkPass(null, false)
            val centre = same.sumOf { it.first * it.second.power } / same.sumOf { it.second.power }
            return LinkPass(LinkSighting(centre, first.power, first.spacingKHz), false)
        }
        // The windows beside show the rest of a link wider than one, or across two.
        var lo = mine.start
        var hi = mine.endInclusive
        repeat(2) { for (s in spans) if (s.start <= hi && s.endInclusive >= lo) { lo = minOf(lo, s.start); hi = maxOf(hi, s.endInclusive) } }
        if (band == 24 && !(staysInPlace(lo, hi, first.spacingKHz, listen) ?: return null)) return LinkPass(null, false)
        return LinkPass(LinkSighting((lo + hi) / 2, first.power, first.spacingKHz, hi - lo, first.snrDb), false)
    }

    /**
     * No phone and no cell sends inside the 2.4 GHz band: a link there at one frequency, whatever the radio is tuned to,
     * is a drone's. One of its edges is listened to from both sides: what leaks in stays where it is in the window.
     */
    private fun staysInPlace(lo: Double, hi: Double, khz: Int, listen: (Double) -> LinkLook?): Boolean? {
        if (lo < 2397 || hi > 2487) return false
        val up = hi <= 2476
        for (n in 0 until ROUNDS) {
            val at = if (n % 2 == 0) 3 else -3
            val l = listen((if (up) hi else lo) - at) ?: return null
            val edge = l.span?.let { if (up) it.endInclusive else it.start } ?: return false
            if (!l.isClear || l.spacingKHz != khz || kotlin.math.abs(edge - at) > 2) return false
        }
        return true
    }

    private const val ROUNDS = 4
    private const val CONTROL_SCORE = 4.5
}

/** Where DJI's video link stands after the passes so far. */
data class DjiLink(val last: LinkSighting, val levels: List<Double>, val firstSeenMs: Long, val lastSeenMs: Long)

/**
 * Follows the link from pass to pass: two sightings within a minute make a drone, forgotten a minute after the last. A
 * phone heard leaking in casts doubt on the sightings around: they do not count for [DOUBT_MS].
 */
class DjiLinkTracker {
    private var link: DjiLink? = null
    private var first: Pair<Long, Double>? = null
    private var leakMs: Long? = null

    /** A first sighting waits for the second. */
    val pending: Boolean get() = first != null && link == null

    /** What a pass found; [gainDb], the gain of the radio meanwhile, is taken off the level. */
    fun add(p: LinkPass, nowMs: Long, gainDb: Int = 0) {
        val old = state(nowMs)
        if (p.leak) { leakMs = nowMs; if (old == null) first = null }
        val s = p.sighting ?: return
        if (old == null && leakMs?.let { nowMs - it < DOUBT_MS } == true) return
        val level = s.levelDb - gainDb
        val before = first?.takeIf { nowMs - it.first <= FORGET_MS }
        if (old == null && before == null) { first = nowMs to level; return }
        link = DjiLink(s, ((old?.levels ?: listOf(before!!.second)) + level).takeLast(30), old?.firstSeenMs ?: before!!.first, nowMs)
    }

    fun state(nowMs: Long): DjiLink? {
        if (link?.let { nowMs - it.lastSeenMs > FORGET_MS } == true) { link = null; first = null }
        return link
    }

    fun clear() { link = null; first = null; leakMs = null }

    private companion object {
        const val FORGET_MS = 60_000L
        const val DOUBT_MS = 30_000L
    }
}
