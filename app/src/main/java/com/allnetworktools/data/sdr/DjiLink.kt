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
) {
    val isLink: Boolean get() = score >= MIN_SCORE

    private companion object { const val MIN_SCORE = 7.0 }
}

/**
 * Looks for the video link of DJI drones (OcuSync, O3, O4), from complex I/Q (signed bytes) at [rate] samples/s. It is
 * OFDM with subcarriers every 15 kHz, 30 kHz on some models: the end of each symbol is repeated before it, so the signal
 * is like itself 66.7 or 33.3 µs later and only there. Wi-Fi, whose symbols last 3.2 or 12.8 µs, is not. Added up over a
 * tenth of a second this shows a link well under the noise, which matters with a HackRF, rather deaf at 5 GHz.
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

    /** One buffer of the stream. Each stands alone, so buffers lost between two do no harm. */
    fun feed(buf: ByteArray, len: Int) {
        val n = len / 2
        if (n < maxLag + CHUNK) return
        if (re.size < n) { re = FloatArray(n); im = FloatArray(n); sums = DoubleArray(n + 1) }
        var mr = 0L
        var mi = 0L
        for (i in 0 until n) { mr += buf[2 * i]; mi += buf[2 * i + 1] }
        val dr = mr.toFloat() / n
        val di = mi.toFloat() / n
        for (i in 0 until n) {
            re[i] = buf[2 * i] - dr; im[i] = buf[2 * i + 1] - di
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

    companion object {
        private val Spacings = listOf(15, 30)
        private val Beside = intArrayOf(6, 9, 13, 18, 24, 31).toList()
        private const val CHUNK = 512
    }
}

/** The link found by a pass: where, how strong, and its subcarriers. */
data class LinkSighting(val centreMhz: Double, val power: Double, val spacingKHz: Int) {
    /** Level in dB, on no absolute scale: only good for its trend. */
    val levelDb: Double get() = 10 * log10(power + 1e-9)
}

/** What a pass over the band ended on: a link, a mobile phone leaking in ([leak]), or neither. */
data class LinkPass(val sighting: LinkSighting?, val leak: Boolean)

/**
 * The 5.1 GHz band (5150 to 5250 MHz), where DJI drones carry video but where no DroneID is known: the public receivers
 * and the published hopping list stay on 2.4 and 5.8 GHz. FCC filings put the link's centres from 5154 to 5248 MHz.
 */
object DjiLinkScan {
    /** Every link is at least 10 MHz wide: each falls for a good part in one of these. */
    val windows: List<Double> = (0..5).map { 5160.0 + 16 * it }

    /**
     * Just outside the band, where a drone does not send. Around 5.2 GHz a HackRF first brings the signal down to some
     * 2.51 GHz, a band of 4G and 5G phones, which leak in there whatever the frequency tuned: heard here as well, it is
     * not a drone.
     */
    val controls: List<Double> = listOf(5125.0, 5280.0)

    /**
     * One pass over the band. [listen] tunes, listens and answers, null once stopped (null then, too). Phones send in
     * bursts, a drone's video does not stop: the link must be there at each of [ROUNDS] more listens, and nothing of the
     * kind at the controls visited in between.
     */
    fun pass(listen: (Double) -> LinkLook?): LinkPass? {
        val hits = ArrayList<Pair<Double, LinkLook>>()
        for (w in windows) { val l = listen(w) ?: return null; if (l.isLink) hits += w to l }
        val (best, first) = hits.maxByOrNull { it.second.power } ?: return LinkPass(null, false)
        for (n in 0 until ROUNDS) {
            val outside = listen(controls[n % controls.size]) ?: return null
            // A drone very close may leave a trace outside the band, far weaker than itself; what leaks in is as strong there.
            if (outside.score >= CONTROL_SCORE && outside.power > 0.05 * first.power) return LinkPass(null, true)
            val again = listen(best) ?: return null
            if (!again.isLink || again.spacingKHz != first.spacingKHz) return LinkPass(null, false)
        }
        val same = hits.filter { it.second.spacingKHz == first.spacingKHz }
        val centre = same.sumOf { it.first * it.second.power } / same.sumOf { it.second.power }
        return LinkPass(LinkSighting(centre, first.power, first.spacingKHz), false)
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
