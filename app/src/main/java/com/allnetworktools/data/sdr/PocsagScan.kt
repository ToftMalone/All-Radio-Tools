package com.allnetworktools.data.sdr

import kotlin.math.abs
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
 * Pagers anywhere in the 2 MHz captured: carriers that key up are found on the spectrum, snapped to the 6.25 kHz
 * raster, and each one gets its own POCSAG decoder at the three bit rates. The list says which rate decodes most pages
 * on each carrier (OnAir's "scan the span for pagers").
 */
class PocsagScanner(
    val centerHz: Long,
    private val onMessage: (PocsagMessage) -> Unit,
    private val onCarriers: (List<PagerCarrier>) -> Unit,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private class Tracked(val hz: Long, var peakDb: Float, val first: Long, var last: Long, val byBaud: HashMap<Int, Int> = HashMap(), var rx: PocsagReceiver? = null, var attachedMs: Long = 0L)

    /** How far over the floor a carrier must stand (internal: the tests measure the old 12 dB against it). */
    internal var minSnrDb = MIN_SNR_DB
    private val analyzer = SpectrumAnalyzer(FFT)
    private val tracked = LinkedHashMap<Long, Tracked>()
    private val recent = HashMap<String, Long>()
    private var lastLookMs = 0L
    private var lastReportMs = 0L

    fun feed(buf: ByteArray, len: Int) {
        analyzer.accumulate(buf, len, 2)
        val now = clock()
        if (now - lastLookMs >= LOOK_MS) {
            lastLookMs = now
            analyzer.frame()?.let { look(it, now) }
        }
        for (t in tracked.values) t.rx?.feed(buf, len)
        if (now - lastReportMs >= 1_000) { lastReportMs = now; report() }
    }

    /** Carriers in one averaged frame: local peaks [MIN_SNR_DB] over the median floor, away from the DC spike. */
    internal fun look(db: FloatArray, now: Long) {
        val seen = ArrayList<Tracked>()
        for (hz in carriers(db, centerHz, minSnrDb)) {
            // A centroid that wobbles by one raster step is the same carrier.
            val t = tracked.values.firstOrNull { abs(it.hz - hz) <= RASTER_HZ } ?: Tracked(hz, -200f, now, now).also { tracked[hz] = it }
            t.last = now
            // The strongest bin of the channel: a pager's centre lies between its two tones, near the floor.
            for (b in binOf(hz - PEAK_SPAN_HZ, centerHz)..binOf(hz + PEAK_SPAN_HZ, centerHz)) t.peakDb = maxOf(t.peakDb, db[b])
            if (t.rx == null) seen += t
        }
        // The strongest first, when there are fewer decoders than carriers.
        for (t in seen.sortedByDescending { it.peakDb }) attach(t, now)
    }

    private fun attach(t: Tracked, now: Long) {
        // At most MAX_DECODERS at once. In a busy span (voice, data: weak carriers over the threshold that are no
        // pager) there are more carriers than that, and giving a decoder up to each newcomer, as it was, moved them
        // round every quarter of a second: a pager's decoder was gone before its first page. Now a decoder without a
        // page is given up only after [HOLD_MS] (time for a page), or at once to a carrier [STRONGER_DB] stronger, and
        // the weakest gives it up.
        val live = tracked.values.filter { it.rx != null }
        if (live.size >= MAX_DECODERS) {
            val drop = live.filter { it.byBaud.values.sum() == 0 && (now - it.attachedMs >= HOLD_MS || t.peakDb >= it.peakDb + STRONGER_DB) }
                .minByOrNull { it.peakDb } ?: return
            drop.rx = null
        }
        t.attachedMs = now
        t.rx = PocsagReceiver(listOf(t.hz), centerHz) { m ->
            t.byBaud[m.baud] = (t.byBaud[m.baud] ?: 0) + 1
            // The same page from several transmitters of the network: shown once.
            val key = "${m.ric}/${m.function}/${m.text}"
            val now = clock()
            val seen = recent.put(key, now)
            if (recent.size > 512) recent.entries.removeAll { now - it.value > 120_000 }
            if (seen == null || now - seen > 60_000) onMessage(m)
        }
    }

    private fun report() {
        onCarriers(tracked.values.map { PagerCarrier(it.hz, it.peakDb, it.first, it.last, HashMap(it.byBaud)) }.sortedBy { it.hz })
    }

    companion object {
        const val FFT = 1024
        const val SAMPLE_RATE = PocsagReceiver.SAMPLE_RATE
        private const val LOOK_MS = 250L
        /**
         * A pager this far over the floor (averaged over a quarter of a second) is one its decoder still reads; at 12 dB,
         * as it was, the scan missed pagers some 5 dB stronger than that. Noise alone stays under 4 dB.
         */
        const val MIN_SNR_DB = 6f
        const val MAX_DECODERS = 8
        /** How long a decoder is kept on a carrier without a page before another may take it: a transmission or two. */
        const val HOLD_MS = 5_000L
        /** A carrier this much stronger than one holding a decoder without a page takes it at once. */
        const val STRONGER_DB = 6f
        /** The DC spike and the band edges, where nothing is trusted. */
        private const val DC_GUARD_HZ = 20_000
        private const val EDGE_HZ = 900_000
        const val RASTER_HZ = 6_250L
        /** A carrier's power is its strongest bin this close to it (a pager's tones are 4.5 kHz off its centre). */
        private const val PEAK_SPAN_HZ = 6_000L
        /** Wider than this is not a pager (broadcast, digital TV, a wideband burst). */
        const val MAX_WIDTH_HZ = 30_000.0
        /** Narrower than this is a single tone, not the two of a pager. */
        const val MIN_WIDTH_HZ = 6_000.0
        /** How far from the 9 kHz between a pager's two tones two peaks may be and still be taken for them. */
        private const val TONE_PAIR_SLACK_HZ = 2_500.0
        /** The two tones of a pager carry about the same power (random data, a quarter of a second): within 10 dB. */
        private const val TONE_PAIR_POWER = 10.0

        internal fun binOf(hz: Long, centerHz: Long): Int =
            ((hz - centerHz).toDouble() / SAMPLE_RATE * FFT + FFT / 2).toInt().coerceIn(0, FFT - 1)

        /**
         * The carriers of one frame (lowest frequency first), on the paging raster: each run of bins [minSnrDb] over
         * the median floor is one carrier at its power centroid (an FSK pager shows two peaks, one per tone), if it is
         * no wider than [MAX_WIDTH_HZ]. A weak pager's two tones stand out as two runs with the floor between them:
         * two runs 9 kHz apart (give or take 2.5) and within 10 dB of each other are its two tones, one carrier between
         * them (of two such pairs sharing a run, the one nearer 9 kHz). A run narrower than
         * [MIN_WIDTH_HZ] left alone is one tone (of a pager too weak to show the other in this frame, or no pager at
         * all): taken for a carrier it sat 4.5 kHz off the channel, its decoder heard nothing, and the real channel,
         * one raster step away, was then taken for it.
         */
        fun carriers(db: FloatArray, centerHz: Long, minSnrDb: Float = MIN_SNR_DB): List<Long> {
            val floor = db.sorted()[db.size / 2]
            val binHz = SAMPLE_RATE.toDouble() / db.size
            // Runs over the threshold: first bin, end bin, power, power-weighted bin.
            val runs = ArrayList<DoubleArray>()
            var i = 0
            while (i < db.size) {
                if (db[i] < floor + minSnrDb) { i++; continue }
                val start = i
                var sumP = 0.0
                var sumPi = 0.0
                // A gap of one bin between the two tones of an FSK carrier does not end the run.
                while (i < db.size && (db[i] >= floor + minSnrDb || (i + 1 < db.size && db[i + 1] >= floor + minSnrDb && i > start))) {
                    val p = Math.pow(10.0, (db[i] - floor) / 10.0)
                    sumP += p; sumPi += p * i
                    i++
                }
                runs += doubleArrayOf(start.toDouble(), i.toDouble(), sumP, sumPi)
            }
            // How far two runs are from a pager's two tones (9 kHz apart, of about the same power); null if they are not.
            fun pairMiss(a: DoubleArray, b: DoubleArray?): Double? {
                if (b == null) return null
                val miss = abs((b[3] / b[2] - a[3] / a[2]) * binHz - 2 * PocsagTones.DEVIATION_HZ)
                val ratio = a[2] / b[2]
                return miss.takeIf { it <= TONE_PAIR_SLACK_HZ && (b[1] - a[0]) * binHz <= MAX_WIDTH_HZ && ratio in 1 / TONE_PAIR_POWER..TONE_PAIR_POWER }
            }
            val merged = ArrayList<DoubleArray>()
            var k = 0
            while (k < runs.size) {
                val r = runs[k]
                val next = runs.getOrNull(k + 1)
                val miss = pairMiss(r, next)
                // A spur 9 kHz below a pager's lower tone would take that tone from its pair: the pair that fits
                // the 9 kHz best wins.
                val nextMiss = next?.let { pairMiss(it, runs.getOrNull(k + 2)) }
                if (next != null && miss != null && (nextMiss == null || miss <= nextMiss)) {
                    merged += doubleArrayOf(r[0], next[1], r[2] + next[2], r[3] + next[3])
                    k += 2
                    continue
                }
                merged += r
                k++
            }
            val out = LinkedHashSet<Long>()
            for (r in merged) {
                val width = (r[1] - r[0]) * binHz
                if (width > MAX_WIDTH_HZ || width < MIN_WIDTH_HZ) continue
                val off = (r[3] / r[2] - db.size / 2) * binHz
                if (abs(off) < DC_GUARD_HZ || abs(off) > EDGE_HZ) continue
                out += ((centerHz + off) / RASTER_HZ).roundToLong() * RASTER_HZ
            }
            return out.toList()
        }
    }
}
