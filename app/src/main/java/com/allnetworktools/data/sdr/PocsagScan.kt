package com.allnetworktools.data.sdr

import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/** A paging carrier found by the scan: where, how strong, and the pages decoded on it at each bit rate. */
data class PagerCarrier(
    val hz: Long,
    val peakDb: Float,
    val firstHeardMs: Long,
    val lastHeardMs: Long,
    /** Pages decoded, by bit rate (512, 1200, 2400). */
    val pagesByBaud: Map<Int, Int>,
) {
    val pages: Int get() = pagesByBaud.values.sum()
    /** The rate that decoded most pages here; null until one did. */
    val bestBaud: Int? get() = pagesByBaud.filterValues { it > 0 }.maxByOrNull { it.value }?.key
}

/**
 * Pagers anywhere in the 2 MHz captured: carriers that key up are found on the spectrum by their two tones, and each
 * one gets its own decoder where it stands, which starts from the second before: a page is not lost for being the one
 * its carrier was found by. Shown on the 6.25 kHz raster, the list says which rate decodes most pages on each carrier
 * (OnAir's "scan the span for pagers").
 */
class PocsagScanner(
    val centerHz: Long,
    private val onMessage: (PocsagMessage) -> Unit,
    private val onCarriers: (List<PagerCarrier>) -> Unit,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private class Tracked(var hz: Long, val foundHz: Long, var peakDb: Float, val first: Long, var last: Long, val byBaud: HashMap<Int, Int> = HashMap(), var rx: PocsagReceiver? = null, var attachedMs: Long = 0L)

    /** How far over the floor a carrier must stand (internal: the tests measure a higher one against it). */
    internal var minSnrDb = MIN_SNR_DB
    private val analyzer = SpectrumAnalyzer(FFT)
    private val tracked = ArrayList<Tracked>()
    private val recent = HashMap<String, Long>()
    private var lastLookMs = 0L
    /** The quarter of a second before, in power, and how many transforms it is the mean of. */
    private val before = FloatArray(FFT)
    private var beforeBlocks = 0
    private val mean = FloatArray(FFT)
    /** The last second of the radio's bytes. */
    private val ring = ByteArray(2 * LOOK_BACK)
    private var ringAt = 0
    private var ringFull = false
    private val again = ByteArray(131_072)
    private var lastReportMs = 0L

    fun feed(buf: ByteArray, len: Int) {
        keep(buf, len)
        analyzer.accumulate(buf, len, 8)
        for (t in tracked) t.rx?.feed(buf, len)
        val now = clock()
        if (now - lastLookMs >= LOOK_MS) {
            lastLookMs = now
            val blocks = analyzer.blocks
            analyzer.frame()?.let { average(it, blocks)?.let { db -> look(db, now) } }
        }
        if (now - lastReportMs >= 1_000) { lastReportMs = now; report() }
    }

    private fun keep(buf: ByteArray, len: Int) {
        var i = max(0, len - ring.size)
        while (i < len) {
            val n = min(len - i, ring.size - ringAt)
            System.arraycopy(buf, i, ring, ringAt, n)
            i += n; ringAt += n
            if (ringAt == ring.size) { ringAt = 0; ringFull = true }
        }
    }

    /** The spectrum of the last two quarters of a second, so that a page's tones are steady; null while it is the mean of too few transforms. */
    private fun average(db: FloatArray, blocks: Int): FloatArray? {
        val all = blocks + beforeBlocks
        for (i in db.indices) {
            val p = Math.pow(10.0, db[i] / 10.0).toFloat()
            mean[i] = (10 * log10((p * blocks + before[i] * beforeBlocks) / all.toDouble())).toFloat()
            before[i] = p
        }
        beforeBlocks = blocks
        return if (all >= MIN_BLOCKS) mean else null
    }

    /** Carriers in one averaged frame: pairs of tones [MIN_SNR_DB] over the floor, away from the DC spike. */
    internal fun look(db: FloatArray, now: Long) {
        val seen = ArrayList<Tracked>()
        for (hz in pairs(db, centerHz, minSnrDb)) {
            // A centre that wobbles by one raster step or less is the same carrier.
            val t = tracked.firstOrNull { abs(it.foundHz - hz) <= SAME_HZ || it.hz == raster(hz) } ?: Tracked(raster(hz), hz, -200f, now, now).also { tracked += it }
            t.last = now
            // The strongest bin of the channel: a pager's centre lies between its two tones, near the floor.
            for (b in binOf(hz - PEAK_SPAN_HZ, centerHz)..binOf(hz + PEAK_SPAN_HZ, centerHz)) t.peakDb = maxOf(t.peakDb, db[b])
            if (t.rx == null) seen += t
        }
        // The strongest first, when there are fewer decoders than carriers.
        // A few at a look: each starts with a second of bytes to go through, and the radio does not wait.
        var left = ATTACHED_A_LOOK
        for (t in seen.sortedByDescending { it.peakDb }) { if (left == 0) break; attach(t, now); if (t.rx != null) left-- }
    }

    private fun attach(t: Tracked, now: Long) {
        // At most MAX_DECODERS at once. In a busy span (voice, data: weak carriers over the threshold that are no
        // pager) there are more carriers than that, and giving a decoder up to each newcomer, as it was, moved them
        // round every quarter of a second: a pager's decoder was gone before its first page. Now a decoder without a
        // page is given up only after [HOLD_MS] (time for a page), or at once to a carrier [STRONGER_DB] stronger, and
        // the weakest gives it up.
        val live = tracked.filter { it.rx != null }
        if (live.size >= MAX_DECODERS) {
            val drop = live.filter { it.byBaud.values.sum() == 0 && (now - it.attachedMs >= HOLD_MS || t.peakDb >= it.peakDb + STRONGER_DB) }
                .minByOrNull { it.peakDb } ?: return
            drop.rx = null
        }
        t.attachedMs = now
        lateinit var rx: PocsagReceiver
        rx = PocsagReceiver(listOf(t.foundHz), centerHz, FOUND_WITHIN_HZ) { m ->
            // A page tells its carrier's frequency better than the spectrum did: the raster step may be the next one.
            val hz = raster(t.foundHz + rx.offsetHz(0).roundToLong())
            if (tracked.none { it.hz == hz }) t.hz = hz
            t.byBaud[m.baud] = (t.byBaud[m.baud] ?: 0) + 1
            // The same page from several transmitters of the network: shown once.
            val key = "${m.ric}/${m.function}/${m.text}"
            val now = clock()
            val seen = recent.put(key, now)
            if (recent.size > 512) recent.entries.removeAll { now - it.value > 120_000 }
            if (seen == null || now - seen > 60_000) onMessage(m.copy(freqMhz = hz / 1e6))
        }
        t.rx = rx
        // The last second over again, in the pieces the radio hands over.
        var left = if (ringFull) ring.size else ringAt
        var at = if (ringFull) ringAt else 0
        while (left > 0) {
            val n = min(min(left, again.size), ring.size - at)
            System.arraycopy(ring, at, again, 0, n)
            rx.feed(again, n)
            left -= n
            at = (at + n) % ring.size
        }
    }

    private fun report() {
        onCarriers(tracked.map { PagerCarrier(it.hz, it.peakDb, it.first, it.last, HashMap(it.byBaud)) }.sortedBy { it.hz })
    }

    companion object {
        const val FFT = 2048
        const val SAMPLE_RATE = PocsagReceiver.SAMPLE_RATE
        private const val LOOK_MS = 250L
        /** Transforms a mean spectrum needs at least (8 come every 32 ms). */
        private const val MIN_BLOCKS = 90
        /** Samples kept for a new decoder to start from: 1.05 s. */
        private const val LOOK_BACK = 2_097_152
        /**
         * Both tones at least this far over the floor, in the mean of half a second. Two tones alike and side by side
         * say more than their height does: noise alone passes 1 dB now and then, never 1.3 in 80 s, and a page is
         * found down to where its decoder reads it, where 6 dB in one bin missed pagers 6 dB stronger than that.
         */
        const val MIN_SNR_DB = 2f
        const val MAX_DECODERS = 8
        private const val ATTACHED_A_LOOK = 3
        /** How long a decoder is kept on a carrier without a page before another may take it: a transmission or two. */
        const val HOLD_MS = 5_000L
        /** A carrier this much stronger than one holding a decoder without a page takes it at once. */
        const val STRONGER_DB = 6f
        /** The DC spike and the band edges, where nothing is trusted. */
        private const val DC_GUARD_HZ = 20_000
        private const val EDGE_HZ = 900_000
        const val RASTER_HZ = 6_250L
        /** Two centres this close, from one look to the next, are one carrier. */
        private const val SAME_HZ = 7_000L
        /** No centre this near a better one: it would share a tone with it. The closest channels are 12.5 kHz apart. */
        private const val ALONE_HZ = 11_000.0
        /** How well a centre is found: what its decoder searches. */
        private const val FOUND_WITHIN_HZ = 1_700.0
        /** A carrier's power is its strongest bin this close to it (a pager's tones are 4.5 kHz off its centre). */
        private const val PEAK_SPAN_HZ = 6_000L
        /** The two tones of a pager carry about the same power (random data, half a second): within 10 dB. */
        private const val TONE_PAIR_POWER = 10f
        /** What stands between the two tones, at most, as a share of what they stand over the floor: speech and data fill it. */
        private const val DIP = 0.7f
        /** The floor is taken in pieces this wide: the 40th of 128 bins, which a few carriers do not lift. */
        private const val FLOOR_HZ = 125_000.0

        internal fun binOf(hz: Long, centerHz: Long): Int =
            ((hz - centerHz).toDouble() / SAMPLE_RATE * FFT + FFT / 2).toInt().coerceIn(0, FFT - 1)

        private fun raster(hz: Long): Long = (hz.toDouble() / RASTER_HZ).roundToLong() * RASTER_HZ

        /** The carriers of one frame (lowest frequency first), on the paging raster. */
        fun carriers(db: FloatArray, centerHz: Long, minSnrDb: Float = MIN_SNR_DB): List<Long> = pairs(db, centerHz, minSnrDb).map(::raster).distinct()

        /**
         * The centres of the pagers in one frame, as they stand: two tones 9 kHz apart, both [minSnrDb] over the floor
         * around, within 10 dB of each other and with less between them. A tone alone, speech, data or a broadcast are
         * none of that. Each centre is the one whose weaker tone stands highest around ([ALONE_HZ]).
         */
        private fun pairs(db: FloatArray, centerHz: Long, minSnrDb: Float): List<Long> {
            val n = db.size
            val binHz = SAMPLE_RATE.toDouble() / n
            val piece = (FLOOR_HZ / binHz).roundToInt()
            var p = FloatArray(n)
            for (from in 0 until n step piece) {
                val to = min(from + piece, n)
                val floor = db.copyOfRange(from, to).also { it.sort() }[(to - from) * 5 / 16]
                for (k in from until to) p[k] = Math.pow(10.0, (db[k] - floor) / 10.0).toFloat()
            }
            // Bins narrower than a tone with its keying: three together, for steadier noise.
            if (binHz < 1_000) p = FloatArray(n) { (p[max(it - 1, 0)] + 2 * p[it] + p[min(it + 1, n - 1)]) / 4 }
            // Every half bin from the lowest frequency: the weaker tone, over the floor.
            fun at(bin: Double): Float { val k = bin.toInt(); val f = (bin - k).toFloat(); return p[k] * (1 - f) + p[k + 1] * f }
            val tone = Pocsag.DEVIATION_HZ / binHz
            val middle = (1_000 / binHz).roundToInt()
            val first = 2 * (n / 2 - (EDGE_HZ / binHz).toInt())
            val score = FloatArray(2 * n)
            val last = 2 * n - first
            for (h in first..last) {
                val u = at(h / 2.0 + tone)
                val d = at(h / 2.0 - tone)
                if (max(u, d) < TONE_PAIR_POWER * min(u, d)) score[h] = min(u, d) - 1
            }
            val least = Math.pow(10.0, minSnrDb / 10.0).toFloat() - 1
            val apart = (2 * ALONE_HZ / binHz).toInt()
            val out = ArrayList<Long>()
            for (h in first..last) {
                val s = score[h]
                val off = (h / 2.0 - n / 2) * binHz
                if (s < least || abs(off) < DC_GUARD_HZ) continue
                if ((max(first, h - apart)..min(last, h + apart)).any { score[it] > s || score[it] == s && it < h }) continue
                var between = 0f
                for (k in -middle..middle) between += at(h / 2.0 + k) - 1
                if (between / (2 * middle + 1) <= DIP * s) out += (centerHz + off).roundToLong()
            }
            return out
        }
    }
}
