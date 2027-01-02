package com.allnetworktools.data.sdr

import com.allnetworktools.R
import com.allnetworktools.util.S

/**
 * Soft QPSK symbols in, 1020-byte frames out. The carrier phase is only known up to a quarter turn, and an I/Q swap is
 * possible too: the symbols can be read in several ways, and only the right one is a row of the code. So the last
 * [LOOK] symbols go through the trellis of each, without decoding, and the way whose best path fits them most is the one
 * decoded (right 200 times of 200 down to 0 dB a symbol, where the code itself stops near 2 dB). Until the frame marker is
 * found twice one frame apart the look is taken again every [AGAIN] symbols: the carrier may still be settling. Decoding
 * the eight ways side by side took five times the processor of one, more than a phone has.
 *
 * With [m2x] (Meteor-M2-2 and later, as SatDump's M2-x pipeline): the bits are NRZ-M coded after the convolutional code,
 * so they are decoded back after Viterbi, which also makes a half turn harmless (it inverts every bit). Offset QPSK
 * brings another ambiguity instead: which Q goes with which I, so the eight ways are two phases, the I/Q swap, and Q
 * paired with the next I or not. Without it a half turn inverts every bit and the trellis cannot tell (the inverse of a
 * row of the code is one too): the marker is looked for both ways up.
 */
class LrptLink(private val m2x: Boolean = false, private val onFrame: (ByteArray) -> Unit) {
    private val ways = if (m2x) 8 else 4
    private val sync = FrameSync { onFrame(it) }
    private val upside = FrameSync { onFrame(it) } // the same bits inverted
    private val viterbi = ViterbiK7 { b ->
        if (m2x) { sync.push(b xor lastBit); lastBit = b } else { if (!upside.locked) sync.push(b); if (!sync.locked) upside.push(1 - b) }
    }
    private var lastBit = 0
    private var way = -1 // the one being decoded
    private var start = 0L // the first symbol it was decoded from
    private var misses = 0

    private val lastI = IntArray(RING)
    private val lastQ = IntArray(RING)
    private var seen = 0L // symbols since the last reset
    private var nextLook = FIRST
    private var metrics = IntArray(64)
    private var after = IntArray(64)

    // The soft pair of the code a symbol gives in one way.
    private var first = 0
    private var second = 0

    @Volatile private var found: String? = null

    val locked: Boolean get() = found != null
    val hypothesis: String? get() = found

    /** Times the frame marker was lost after having been found. */
    var losses = 0
        private set

    fun symbol(i: Int, q: Int) {
        lastI[(seen and MASK).toInt()] = i
        lastQ[(seen and MASK).toInt()] = q
        seen++
        if (way >= 0) {
            read(way, seen - 1)
            viterbi.push(first, second)
        }
        val s = if (upside.locked) upside else sync
        if (found == null) {
            if (s.locked) { found = label(); misses = 0 } else if (seen == nextLook) look()
        } else if (!s.locked) {
            losses++
            reset()
        } else if (s.misses != misses) {
            // A marker missing where it was due: has the carrier loop slipped by a quarter turn?
            misses = s.misses
            if (misses > 0) look(s)
        }
    }

    /** Symbol [k] read in way [w]: a turn of none or a quarter, the two branches swapped, and Q with the next I. */
    private fun read(w: Int, k: Long) {
        val late = w >= 4
        val i = if (late) lastQ[((k - 1) and MASK).toInt()] else lastI[(k and MASK).toInt()]
        val q = if (late) lastI[(k and MASK).toInt()] else lastQ[(k and MASK).toInt()]
        val swap = w and 2 != 0
        val a = if (swap) q else i
        val b = if (swap) i else q
        if (w and 1 == 0) { first = a; second = b } else { first = -b; second = a } // a quarter turn: (a, b) → (−b, a)
    }

    /**
     * Which way fits the last symbols best; when it is another one, it is decoded from there on, those symbols included.
     * Once locked ([lost] is then the frame sync that misses a marker) only a clear winner counts, which noise never gives,
     * and the marker is looked for where it was due: the slip costs one frame instead of eight.
     */
    private fun look(lost: FrameSync? = null) {
        nextLook = seen + AGAIN
        var best = 0
        var most = Int.MIN_VALUE
        var present = Int.MIN_VALUE
        for (w in 0 until ways) {
            metrics.fill(0)
            for (k in seen - LOOK until seen) {
                read(w, k)
                ViterbiK7.step(metrics, after, first, second)
                val m = metrics; metrics = after; after = m
            }
            val fit = metrics[ViterbiK7.best(metrics)]
            if (fit > most) { most = fit; best = w }
            if (w == way) present = fit
        }
        if (best == way || lost != null && most - present < CLEAR * LOOK) return
        val due = if (lost != null) start + lost.due - (seen - LOOK) else null
        way = best
        start = seen - LOOK
        found = null
        viterbi.reset(); lastBit = 0
        if (due != null) { sync.reset(due); upside.reset(due) } else { sync.reset(); upside.reset() }
        for (k in start until seen) { read(best, k); viterbi.push(first, second) }
    }

    private fun label(): String {
        val turn = (way and 1) * 90 + if (upside.locked) 180 else 0
        return "$turn°" + (if (way and 2 != 0) S(R.string.i_q_swapped) else "") + if (way >= 4) " · Q+1" else ""
    }

    fun reset() {
        found = null; way = -1; seen = 0; nextLook = FIRST
        viterbi.reset(); sync.reset(); upside.reset(); lastBit = 0
    }

    private companion object {
        const val LOOK = 1024
        const val FIRST = LOOK + 1L // and the Q before them
        const val AGAIN = 4096
        /** Lead a symbol of a way over another: 1.4 at most on noise, 4 at least for a signal at 1 dB (200 looks each). */
        const val CLEAR = 3
        const val RING = 2048
        const val MASK = RING - 1L
    }
}

/** Counters of every stage of the chain, for the screen. */
data class LrptStatus(
    val carrier: Boolean = false,
    /** Strongest fourth-power line and symbol-rate line at the last search, against the noise: what the search sees. */
    val lineRatio: Double = 0.0,
    val symbolLineRatio: Double = 0.0,
    val snrDb: Double = 0.0,
    val cfoHz: Double = 0.0,
    val locked: Boolean = false,
    val hypothesis: String? = null,
    val frames: Int = 0,
    val rsOk: Int = 0,
    val rsFail: Int = 0,
    val corrected: Long = 0,
    val basis: String? = null,
    val zoneStart: Int = 10,
    val packets: Int = 0,
    val segmentsOk: Int = 0,
    val segmentsBad: Int = 0,
    val layout: Int? = null,
    val apids: Map<Int, Int> = emptyMap(),
    val strips: Map<Int, Int> = emptyMap(),
)

/**
 * HackRF bytes at 2.304 MS/s (the channel fs/4 above the tuned frequency) to image strips: decimation to 288 kS/s, narrow
 * carriers in the band taken out, QPSK or OQPSK demodulation, Viterbi (then NRZ-M for the M2-x satellites), frame sync,
 * Reed-Solomon, packets, JPEG blocks.
 */
class LrptReceiver(
    /** Meteor-M2-2 and later (all that transmit now): offset QPSK and NRZ-M; false for the original Meteor-M2. */
    val m2x: Boolean = true,
    private val onStrip: (apid: Int, row: Int, strip: ByteArray) -> Unit = { _, _, _ -> },
) {
    // Flat to ±92 kHz, so that a satellite up to 15 kHz off keeps its whole spectrum (±58 kHz) undistorted; what would fold
    // back onto it is 70 dB down.
    private val decimator = Decimator(8, 0.0625, taps = 96, kaiserDb = 70.0)
    private val aRe = FloatArray(131072 / 2 / 8 + 16)
    private val aIm = FloatArray(aRe.size)

    private val frameDecoder = FrameDecoder()
    private val segments = SegmentDecoder()
    private val images = HashMap<Int, ChannelImage>()
    private var zoneStart = 10
    private var assembler = newAssembler()
    private var score10 = 0
    private var score8 = 0
    private var frames = 0
    private var rsOk = 0
    private var rsFail = 0
    private var packets = 0
    private val apidCounts = HashMap<Int, Int>()

    private val link = LrptLink(m2x) { onFrame(it) }
    // A carrier or spur inside the passband stopped the acquisition: taken out first.
    private val canceller = ToneCanceller()
    // What comes while the canceller takes its first look at the spectrum (0.1 s), replayed once it is done.
    private val earlyRe = FloatArray(ToneCanceller.FIRST_LOOK)
    private val earlyIm = FloatArray(ToneCanceller.FIRST_LOOK)
    private var earlyN = 0
    private val qpsk = QpskDemodulator(offsetQ = m2x) { i, q -> link.symbol(i, q) }
    private var wasTracking = false
    private var lastSync = 0L

    /** A real Meteor-M signal gives frame sync within seconds; without it the lock was a false one. */
    private val syncTimeoutSymbols = 72_000L * 15

    private fun newAssembler() = PacketAssembler(zoneStart) { onPacket(it) }

    fun feed(buf: ByteArray, len: Int) {
        val n = decimator.process(buf, len, aRe, aIm, 0)
        canceller.look(aRe, aIm, n)
        if (!canceller.ready) {
            val k = minOf(n, earlyRe.size - earlyN)
            System.arraycopy(aRe, 0, earlyRe, earlyN, k); System.arraycopy(aIm, 0, earlyIm, earlyN, k)
            earlyN += k
            return
        }
        if (earlyN > 0) {
            canceller.cancel(earlyRe, earlyIm, earlyN)
            qpsk.feed(earlyRe, earlyIm, earlyN)
            earlyN = 0
        }
        canceller.cancel(aRe, aIm, n)
        qpsk.feed(aRe, aIm, n)
        if (qpsk.tracking) {
            if (!wasTracking || link.locked || qpsk.symbols < lastSync) lastSync = qpsk.symbols
            if (qpsk.symbols - lastSync > syncTimeoutSymbols) { qpsk.restart(); link.reset() }
        }
        if (wasTracking && !qpsk.tracking) link.reset()
        wasTracking = qpsk.tracking
    }

    private fun onFrame(frame: ByteArray) {
        frames++
        val r = frameDecoder.decode(frame)
        if (r == null) { rsFail++; return }
        rsOk++
        // The packet zone starts at byte 10 when the frame has an insert zone, 8 otherwise: see which one looks right.
        if (PacketAssembler.looksRight(r.data, 10)) score10++
        if (PacketAssembler.looksRight(r.data, 8)) score8++
        if (zoneStart == 10 && score8 >= 4 && score8 > 2 * score10 + 2) { zoneStart = 8; assembler = newAssembler() }
        assembler.frame(r.data)
    }

    private fun onPacket(p: LrptPacket) {
        packets++
        apidCounts.merge(p.apid, 1, Int::plus)
        if (p.apid !in 64..69) return
        val seg = segments.decode(p) ?: return
        val img = images.getOrPut(p.apid) { ChannelImage(p.apid) }
        val row = img.add(seg) ?: return
        onStrip(p.apid, row, img.strips[row]!!.copyOf())
    }

    fun status() = LrptStatus(
        carrier = qpsk.confirmed, lineRatio = qpsk.lineRatio, symbolLineRatio = qpsk.symbolLineRatio, snrDb = qpsk.snrDb, cfoHz = qpsk.cfoHz, locked = link.locked, hypothesis = link.hypothesis,
        frames = frames, rsOk = rsOk, rsFail = rsFail, corrected = frameDecoder.corrected,
        basis = frameDecoder.dualBasis?.let { if (it) S(R.string.dual_basis) else S(R.string.conventional_basis) },
        zoneStart = zoneStart, packets = packets, segmentsOk = segments.good, segmentsBad = segments.bad, layout = segments.layout,
        apids = apidCounts.toMap(), strips = images.mapValues { (_, v) -> v.strips.count { it != null } },
    )
}
