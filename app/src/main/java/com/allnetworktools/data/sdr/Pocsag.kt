package com.allnetworktools.data.sdr

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.sin

/*
 * POCSAG pagers (ITU-R M.584): 2-FSK at ±4.5 kHz, 512, 1200 or 2400 bit/s. Batches open with a sync codeword and hold
 * eight frames of two 32-bit codewords, each a BCH(31,21) word plus even parity that corrects up to two bit errors.
 */

data class PocsagMessage(
    /** Pager address: the 18 address bits and the frame number. */
    val ric: Int,
    /** Function bits 0 to 3, shown as A to D on pagers. */
    val function: Int,
    val kind: Kind,
    val text: String,
    val baud: Int,
    val freqMhz: Double,
    /** Bit errors fixed by the BCH code across the message. */
    val corrected: Int,
    val timeMs: Long = 0,
    /** A FLEX page: [ric] is its capcode and [baud] its bit rate. */
    val flex: Boolean = false,
) {
    enum class Kind { Tone, Numeric, Alpha }

    val functionLetter: Char get() = 'A' + function
}

object Pocsag {
    const val SYNC = 0x7CD215D8
    const val IDLE = 0x7A89C197
    /** The two tones are this far either side of the carrier. */
    const val DEVIATION_HZ = 4_500.0
    /** x^10 + x^9 + x^8 + x^6 + x^5 + x^3 + 1 */
    private const val GEN = 0x769
    /** ITU-R M.584 table: 0xA is spare, B urgency, C space, D hyphen, E and F brackets (as multimon-ng shows them). */
    private const val NUMERIC = "0123456789.U -]["

    /** Remainder of the 31 BCH bits (codeword bits 31 to 1) divided by the generator. */
    fun syndrome(cw: Int): Int {
        var v = cw ushr 1
        for (bit in 30 downTo 10) if (v and (1 shl bit) != 0) v = v xor (GEN shl (bit - 10))
        return v and 0x3FF
    }

    /** A codeword from 21 data bits: the BCH check bits, then even parity. */
    fun encode(data21: Int): Int {
        val shifted = (data21 and 0x1FFFFF) shl 10
        var v = shifted
        for (bit in 30 downTo 10) if (v and (1 shl bit) != 0) v = v xor (GEN shl (bit - 10))
        val cw = (shifted or (v and 0x3FF)) shl 1
        return cw or (Integer.bitCount(cw) and 1)
    }

    /** Error patterns over bits 31 to 1 by syndrome: every single and double error; 0 for the syndromes of neither. */
    private val fixes = IntArray(1024).also {
        for (i in 1..31) {
            it[syndrome(1 shl i)] = 1 shl i
            for (j in i + 1..31) it[syndrome((1 shl i) or (1 shl j))] = (1 shl i) or (1 shl j)
        }
    }

    /** The one or two bits to flip for [syndrome]; 0 when no so few wrong bits explain it. */
    internal fun fix(syndrome: Int): Int = fixes[syndrome]

    /** The codeword with up to two bit errors fixed, and how many there were; null when it cannot be fixed. */
    fun correct(cw: Int): Pair<Int, Int>? {
        val s = syndrome(cw)
        val e = fix(s)
        if (s != 0 && e == 0) return null
        var fixed = cw xor e
        var errors = Integer.bitCount(e)
        if (Integer.bitCount(fixed) and 1 != 0) {
            if (errors >= 2) return null
            fixed = fixed xor 1
            errors++
        }
        return fixed to errors
    }

    private fun anyLost(lost: List<Boolean>?, from: Int, n: Int) = lost != null && (from until from + n).any { lost.getOrElse(it) { false } }

    /** Digits: four bits each, least significant first; '?' where a codeword was lost ([lost] marks its bits). */
    fun numeric(bits: List<Boolean>, lost: List<Boolean>? = null): String {
        val sb = StringBuilder()
        var i = 0
        while (i + 4 <= bits.size) {
            var v = 0
            for (k in 0 until 4) if (bits[i + k]) v = v or (1 shl k)
            sb.append(if (anyLost(lost, i, 4)) '?' else NUMERIC[v])
            i += 4
        }
        return sb.toString().trim()
    }

    /** 7-bit characters, least significant bit first, running across codewords; '·' where a codeword was lost. */
    fun alpha(bits: List<Boolean>, lost: List<Boolean>? = null): String {
        val sb = StringBuilder()
        var i = 0
        while (i + 7 <= bits.size) {
            var v = 0
            for (k in 0 until 7) if (bits[i + k]) v = v or (1 shl k)
            sb.append(if (anyLost(lost, i, 7)) '\u0001' else v.toChar())
            i += 7
        }
        // End-of-text and padding characters close the message.
        return sb.toString().trimEnd { it.code < 32 && it != '\u0001' }.map { if (it.code < 32 || it.code == 127) '·' else it }.joinToString("")
    }

    /** Numeric for function A when it reads as digits, otherwise text when it reads as text. */
    fun content(bits: List<Boolean>, function: Int, lost: List<Boolean>? = null): Pair<PocsagMessage.Kind, String> {
        if (bits.isEmpty()) return PocsagMessage.Kind.Tone to ""
        val num = numeric(bits, lost)
        val alpha = alpha(bits, lost)
        val numClean = num.isNotEmpty() && 'U' !in num
        val alphaClean = alpha.isNotEmpty() && alpha.count { it == '·' } * 10 <= alpha.length
        return when {
            function == 0 && numClean -> PocsagMessage.Kind.Numeric to num
            alphaClean -> PocsagMessage.Kind.Alpha to alpha
            numClean -> PocsagMessage.Kind.Numeric to num
            else -> PocsagMessage.Kind.Alpha to alpha
        }
    }
}

/**
 * Codewords after a sync word: a batch of 16, then either another sync word or the end of the transmission. A message
 * runs from its address codeword to the next address or idle codeword. [PagerReader] hands the codewords over one by
 * one ([open], [word], [lost], [next], [close]); a line of plain bits, in either FSK polarity, goes through [bit].
 */
class PocsagFramer(private val baud: Int, private val freqMhz: Double, private val onMessage: (PocsagMessage) -> Unit) {
    /**
     * Wrong bits allowed in the sync word that opens a transmission: two, as in the codewords. Noise matches that
     * often enough to start a batch now and then, but a lone batch is only let out if the next sync word follows or
     * every codeword of it read; and the preamble running into the sync never comes within four bits of it.
     */
    internal var syncErrors = 2
    /** Wrong bits allowed in the sync word between batches. */
    internal var nextSyncErrors = 3
    /** Take a codeword four bits from idle for idle (off only to measure what it saves). */
    internal var idleGuard = true
    private var reg = 0
    private var inverted = false
    private var synced = false
    private var bitCount = 0
    private var cwIndex = 0
    private var expectSync = false
    private var firstBatch = true
    private var batchBad = 0
    private var batchFixed = 0

    private var ric = -1
    private var function = 0
    private var corrected = 0
    private val data = ArrayList<Boolean>()
    private val lost = ArrayList<Boolean>()
    private val pending = ArrayList<PocsagMessage>()

    fun bit(b: Boolean) {
        reg = (reg shl 1) or (if (b) 1 else 0)
        if (!synced) {
            when {
                Integer.bitCount(reg xor Pocsag.SYNC) <= syncErrors -> { synced = true; inverted = false; startBatch(first = true) }
                Integer.bitCount(reg.inv() xor Pocsag.SYNC) <= syncErrors -> { synced = true; inverted = true; startBatch(first = true) }
            }
            return
        }
        if (++bitCount < 32) return
        bitCount = 0
        val cw = if (inverted) reg.inv() else reg
        if (expectSync) {
            if (Integer.bitCount(cw xor Pocsag.SYNC) <= nextSyncErrors) { release(); startBatch(first = false) } else end()
            return
        }
        codeword(cw)
        if (++cwIndex == 16) expectSync = true
    }

    private fun startBatch(first: Boolean) {
        bitCount = 0; cwIndex = 0; expectSync = false; batchBad = 0; batchFixed = 0
        firstBatch = first
    }

    /** A batch begins whose sync word opens a transmission: nothing is left of what came before. */
    internal fun open() { drop(); synced = true; startBatch(first = true) }

    /** The next sync word follows: what was read so far is confirmed. */
    internal fun next() { release(); startBatch(first = false) }

    /** No sync word follows: the transmission is over. */
    internal fun close() = end()

    /** What was being read was no transmission. */
    internal fun drop() { ric = -1; data.clear(); lost.clear(); corrected = 0; pending.clear(); synced = false; reg = 0 }

    private fun codeword(raw: Int) {
        // Four bits or fewer from the idle word: idle with three or four wrong bits, which the BCH code would otherwise
        // take for the nearest address (a tone page to no one) or text. Every other codeword is at least six bits from
        // idle: one with a wrong bit is never this close, one with two only if it is one of the few hundred (of two
        // million) exactly six from idle and both wrong bits go its way. Idle fills most batches: idle it is.
        if (idleGuard && Integer.bitCount(raw xor Pocsag.IDLE) <= 4) { flush(); return }
        val fixed = Pocsag.correct(raw)
        if (fixed == null) lose() else { batchFixed += fixed.second; take(fixed.first, fixed.second) }
    }

    /** The batch's next codeword, [errors] of its bits mended. */
    internal fun word(cw: Int, errors: Int) { take(cw, errors); cwIndex++ }

    /** The batch's next codeword could not be read. */
    internal fun lost() { lose(); cwIndex++ }

    private fun lose() {
        batchBad++
        if (ric < 0) return
        // A codeword lost inside a message: keep its place, so the characters after it still line up.
        corrected += 3
        repeat(20) { data += false; lost += true }
    }

    private fun take(cw: Int, errors: Int) {
        when {
            cw == Pocsag.IDLE -> flush()
            cw ushr 31 == 0 -> {
                flush()
                ric = (((cw ushr 13) and 0x3FFFF) shl 3) or (cwIndex / 2)
                function = (cw ushr 11) and 3
                corrected = errors
            }
            ric >= 0 -> {
                for (k in 30 downTo 11) { data += (cw ushr k) and 1 == 1; lost += false }
                corrected += errors
            }
        }
    }

    private fun flush() {
        if (ric < 0) return
        // Trailing lost codewords add nothing readable.
        while (lost.isNotEmpty() && lost.last()) { lost.removeAt(lost.lastIndex); data.removeAt(data.lastIndex) }
        val (kind, text) = Pocsag.content(data, function, lost)
        pending += PocsagMessage(ric, function, kind, text, baud, freqMhz, corrected)
        ric = -1; data.clear(); lost.clear(); corrected = 0
    }

    /** Messages of a batch go out once the next sync word confirms the lock, or at the end if the batch read cleanly. */
    private fun release() {
        pending.forEach(onMessage)
        pending.clear()
    }

    private fun end() {
        flush()
        // A lone batch after a chance sync match is mostly unfixable codewords: drop it.
        if (!firstBatch || batchBad == 0 && batchFixed <= 4) release() else pending.clear()
        synced = false
        reg = 0
    }
}

/**
 * Radio bytes at 2 MS/s in, pager messages out, for several channels at once: each is shifted to 0 Hz, filtered down to
 * 62.5 kS/s flat to ±17 kHz (a pager and a radio 20 ppm off at 466 MHz) and read by its own [PagerReader].
 */
class PocsagReceiver internal constructor(channelsHz: List<Long>, val centerHz: Long, reachHz: Double, onMessage: (PocsagMessage) -> Unit) {
    constructor(channelsHz: List<Long>, centerHz: Long = centre(channelsHz), onMessage: (PocsagMessage) -> Unit) : this(channelsHz, centerHz, PagerReader.REACH_HZ, onMessage)

    private class Channel(val offsetHz: Double, val reader: PagerReader) {
        // Near a quarter of the rate: from the first decimation they share. Anywhere else: on its own from the bytes.
        val shared = abs(offsetHz - SAMPLE_RATE / 4) <= SHARED_HZ
        val turn = if (shared) CarrierTurn(offsetHz - SAMPLE_RATE / 4, SAMPLE_RATE / 4.0) else CarrierTurn(offsetHz, SAMPLE_RATE.toDouble())
        val first = if (shared) null else FloatDecimator(8, 0.06, taps = 48)
        val last = if (shared) FloatDecimator(8, 0.062, taps = 72) else FloatDecimator(4, 0.124, taps = 36)
    }

    private val recent = HashMap<String, Long>()
    private val channels = channelsHz.map { hz ->
        Channel((hz - centerHz).toDouble(), PagerReader(hz / 1e6, reachHz) { m ->
            // Paging networks send the same message again and from several transmitters: keep the first.
            SdrHealth.good()
            val key = "${m.ric}/${m.function}/${m.text}"
            val now = System.currentTimeMillis()
            val last = recent[key]
            recent[key] = now
            if (recent.size > 512) recent.entries.removeAll { now - it.value > 120_000 }
            if (last == null || now - last > 60_000) onMessage(m.copy(timeMs = now))
        })
    }

    /** By 4, flat and free of aliases over ±145 kHz around the quarter of the rate. */
    private val front = if (channels.any { it.shared }) Decimator(4, 0.125, taps = 28, kaiserDb = 50.0) else null
    private val wide = if (channels.any { !it.shared }) Array(2) { FloatArray(MAX_SAMPLES) } else null
    private val near = Array(2) { FloatArray(MAX_SAMPLES / 4 + 1) }
    private val turned = Array(2) { FloatArray(if (wide == null) MAX_SAMPLES / 4 + 1 else MAX_SAMPLES) }
    private val narrow = Array(2) { FloatArray(MAX_SAMPLES / 8 + 1) }

    /** How far from channel [i] its transmitters are; NaN until a page was read. */
    internal fun offsetHz(i: Int): Double = channels[i].reader.offsetHz

    fun feed(buf: ByteArray, len: Int) {
        val n = len / 2
        val k = front?.process(buf, 2 * n, near[0], near[1], 0) ?: 0
        if (wide != null) for (i in 0 until n) { wide[0][i] = buf[2 * i] / 128f; wide[1][i] = buf[2 * i + 1] / 128f }
        for (c in channels) {
            val m = if (c.first == null || wide == null) {
                c.turn.process(near[0], near[1], k, turned[0], turned[1])
                c.last.process(turned[0], turned[1], k, narrow[0], narrow[1])
            } else {
                c.turn.process(wide[0], wide[1], n, turned[0], turned[1])
                c.last.process(narrow[0], narrow[1], c.first.process(turned[0], turned[1], n, narrow[0], narrow[1]), narrow[0], narrow[1])
            }
            c.reader.feed(narrow[0], narrow[1], m)
        }
    }

    companion object {
        const val SAMPLE_RATE = 2_000_000
        val BAUDS = listOf(512, 1200, 2400)
        /** Widest span of channels heard at once. */
        const val MAX_SPAN_HZ = 1_200_000L
        /** Samples a call may bring. */
        private const val MAX_SAMPLES = 131_072
        /** How far from a quarter of the rate the shared decimation serves a channel, 20 ppm and the signal's width left. */
        private const val SHARED_HZ = 127_000.0

        /**
         * Tuned a quarter of the rate under the middle of the channels, where one decimation serves them all and the
         * radio's DC spike is far; nearer when they spread so wide that the farthest would near the band's edge.
         */
        fun centre(channelsHz: List<Long>): Long {
            val half = (channelsHz.max() - channelsHz.min()) / 2
            return (channelsHz.min() + channelsHz.max()) / 2 - (MAX_SPAN_HZ / 2 - half).coerceIn(250_000L, SAMPLE_RATE / 4L)
        }
    }
}

/** A carrier [offsetHz] away at [rate] turned to 0 Hz, by a recurrence set right every 1024 samples. */
internal class CarrierTurn(offsetHz: Double, rate: Double) {
    private val step = -offsetHz / rate
    private val stepRe = cos(2 * PI * step).toFloat()
    private val stepIm = sin(2 * PI * step).toFloat()
    private var turns = 0.0

    fun process(re: FloatArray, im: FloatArray, n: Int, outRe: FloatArray, outIm: FloatArray) {
        var i = 0
        while (i < n) {
            val end = minOf(i + 1024, n)
            var c = cos(2 * PI * turns).toFloat()
            var s = sin(2 * PI * turns).toFloat()
            turns += step * (end - i)
            turns -= floor(turns)
            while (i < end) {
                outRe[i] = re[i] * c - im[i] * s
                outIm[i] = re[i] * s + im[i] * c
                val t = c * stepRe - s * stepIm
                s = c * stepIm + s * stepRe
                c = t
                i++
            }
        }
    }
}

/** Paging networks, with the channels heard together. */
data class PocsagNetwork(val name: String, val channelsHz: List<Long>)

object PocsagNetworks {
    /** e*Message's channels (ARCEP decision 2001-308); only some are still on air. */
    val France = PocsagNetwork("🇫🇷 e*Message", listOf(466_025_000L, 466_050_000L, 466_075_000L, 466_175_000L, 466_206_250L))
    /** e*Message Germany (Bundesnetzagentur, 2026). */
    val Germany = PocsagNetwork("🇩🇪 e*Message", listOf(465_970_000L, 466_075_000L, 466_230_000L))
    /** German emergency services pagers on e*Message's BOS channel. */
    val GermanyBos = PocsagNetwork("🇩🇪 BOS", listOf(448_425_000L))
    /** DAPNET, the radio amateurs' paging network. */
    val Dapnet = PocsagNetwork("DAPNET", listOf(439_987_500L))

    val all = listOf(France, Germany, GermanyBos, Dapnet)
}
