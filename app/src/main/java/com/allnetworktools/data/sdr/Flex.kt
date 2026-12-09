package com.allnetworktools.data.sdr

import kotlin.math.floor
import kotlin.math.max

/**
 * FLEX pagers (Motorola), as the public descriptions and multimon-ng / PDW-style decoders read them: 1.875 s frames
 * opening at 1600 baud, two levels, with a sync code that names the data speed (1600 or 3200 bit/s on two levels,
 * 3200 or 6400 bit/s on four), a marker and the frame information word; then 11 blocks of 8 BCH(31,21) words per
 * phase, bit-interleaved, carrying the block information word, addresses (capcodes), vectors and the messages.
 * Ported from OnAir (GPL-3).
 */
object Flex {
    const val MARKER = 0xA6C6AAAA.toInt()
    const val PHASE_WORDS = 88
    const val PHASE_BITS = PHASE_WORDS * 32
    private const val NUMERIC = "0123456789 U -]["

    /** Sync code, data symbol rate, levels, bit rate. */
    class Mode(val code: Int, val baud: Int, val levels: Int, val bitRate: Int) {
        val phases get() = bitRate / 1600
    }

    val MODES = listOf(Mode(0x870C, 1600, 2, 1600), Mode(0x7B18, 3200, 2, 3200), Mode(0xB068, 1600, 4, 3200), Mode(0xDEA0, 3200, 4, 6400), Mode(0x4C7C, 3200, 4, 6400))

    fun rev21(v: Int): Int { var r = 0; for (i in 0 until 21) r = r or (((v shr i) and 1) shl (20 - i)); return r }

    private fun sum(f: Int): Int { var s = 0; for (i in 0 until 20 step 4) s += (f shr i) and 0xF; return s + ((f shr 20) and 1) }
    fun checkOk(f: Int) = (sum(f) and 0xF) == 0xF
    fun withCheck(f0: Int): Int { val f = f0 and 0x1FFFF0; var s = 0; for (i in 4 until 20 step 4) s += (f shr i) and 0xF; s += (f shr 20) and 1; return f or ((0xF - s) and 0xF) }
    fun fiw(cycle: Int, frame: Int): Int { val f = ((cycle and 15) shl 4) or ((frame and 127) shl 8); return f or ((0xF - sum(f)) and 0xF) }

    /** The 2816 bits of one phase (one per element, as sent) → its pages: (capcode, kind, text, corrected bits). */
    fun decodePhase(bits: IntArray): List<Page> {
        val f = IntArray(PHASE_WORDS); val fx = IntArray(PHASE_WORDS)
        for (blk in 0 until 11) for (w in 0 until 8) {
            var word = 0
            for (j in 0 until 32) word = (word shl 1) or (bits.getOrElse(blk * 256 + j * 8 + w) { 0 } and 1)
            val i = blk * 8 + w
            val c = Pocsag.correct(word)
            if (c != null) { f[i] = rev21(c.first ushr 11); fx[i] = c.second } else { f[i] = 0; fx[i] = -1 }
        }
        val out = ArrayList<Page>()
        if (fx[0] < 0 || f[0] == 0 || f[0] == 0x1FFFFF || !checkOk(f[0])) return out
        val aoff = ((f[0] shr 8) and 3) + 1
        val voff = (f[0] shr 10) and 0x3F
        if (voff < aoff || voff >= PHASE_WORDS) return out
        var i = aoff; var j = voff
        while (i < voff && j < PHASE_WORDS) {
            val a = f[i]
            if (fx[i] < 0 || a == 0 || a == 0x1FFFFF) { i++; j++; continue }
            val long = a !in 0x8001..0x1E0000
            var used = 1
            var cap = (a - 0x8000).toLong()
            var fixed = fx[i]
            if (long) {
                if (i + 1 >= voff || fx[i + 1] < 0) { i += 2; j += 2; continue }
                used = 2
                cap = (a.toLong() + ((f[i + 1] xor 0x1FFFFF).toLong() shl 15) + 0x1F9000L) and 0xFFFFFFFFL
                fixed += fx[i + 1]
            }
            if (j >= PHASE_WORDS || fx[j] < 0) { i += used; j += used; continue }
            val viw = f[j]
            if (!checkOk(viw)) { i += used; j += used; continue }
            val hasViw2 = long && j + 1 < PHASE_WORDS && fx[j + 1] >= 0
            val viw2 = if (hasViw2) f[j + 1] else 0
            val j1 = j
            fixed += fx[j]
            i += used; j += used
            val vtype = (viw shr 4) and 7
            val mw1 = (viw shr 7) and 0x7F
            var damaged = false
            when (vtype) {
                2 -> if ((viw shr 7) and 3 == 0) {
                    val nb = ArrayList<Int>()
                    for (sh in intArrayOf(9, 13, 17)) for (k in 0 until 4) nb += (viw shr (sh + k)) and 1
                    if (hasViw2) for (sh in 0..16 step 4) for (k in 0 until 4) nb += (viw2 shr (sh + k)) and 1
                    out += Page(cap, PocsagMessage.Kind.Numeric, numeric(nb), fixed, false)
                } else out += Page(cap, PocsagMessage.Kind.Tone, "", fixed, false)
                5 -> {
                    val len = (viw shr 14) and 0x7F
                    if (len < 1 || mw1 >= PHASE_WORDS || (long && len < 2)) continue
                    val hdr: Int; val hfx: Int; val t1: Int; val t2: Int
                    if (long) { hdr = viw2; hfx = if (hasViw2) fx[j1 + 1] else -1; t1 = mw1; t2 = minOf(mw1 + len - 2, PHASE_WORDS - 1) }
                    else { hdr = f[mw1]; hfx = fx[mw1]; t1 = mw1 + 1; t2 = minOf(mw1 + len - 1, PHASE_WORDS - 1) }
                    if (hfx < 0) damaged = true else fixed += hfx
                    val frag = if (hfx < 0) 3 else (hdr shr 11) and 3
                    val sb = StringBuilder()
                    fun put(c: Int) { if (c in 0x20..0x7E || c == 10 || c == 13) sb.append(c.toChar()) }
                    for (w in t1..t2) {
                        if (fx[w] < 0) { damaged = true; sb.append('·'); continue }
                        fixed += fx[w]
                        if (w > t1 || frag != 3) put(f[w] and 0x7F)
                        put((f[w] shr 7) and 0x7F); put((f[w] shr 14) and 0x7F)
                    }
                    out += Page(cap, PocsagMessage.Kind.Alpha, sb.toString().trimEnd(), fixed, damaged)
                }
                3, 4, 7 -> {
                    val cnt = ((viw shr 14) and 7) + 1
                    val nb = ArrayList<Int>()
                    var skip = if (vtype == 7) 10 else 2
                    fun feed(w: Int) { for (k in 0 until 21) { if (skip > 0) { skip--; continue }; nb += (w shr k) and 1 } }
                    if (long) {
                        if (hasViw2) { fixed += fx[j1 + 1]; feed(viw2) } else damaged = true
                        for (w in mw1 until mw1 + cnt - 1) if (w >= PHASE_WORDS || fx[w] < 0) damaged = true else { fixed += fx[w]; feed(f[w]) }
                    } else for (w in mw1 until mw1 + cnt) if (w >= PHASE_WORDS || fx[w] < 0) damaged = true else { fixed += fx[w]; feed(f[w]) }
                    out += Page(cap, PocsagMessage.Kind.Numeric, numeric(nb), fixed, damaged)
                }
                else -> {} // secure, binary and short instructions: not shown
            }
        }
        return out
    }

    private fun numeric(bits: List<Int>): String {
        val sb = StringBuilder()
        var k = 0
        while (k + 4 <= bits.size) {
            var d = 0
            for (q in 0 until 4) d = d or (bits[k + q] shl q)
            if (d != 12) sb.append(NUMERIC[d])
            k += 4
        }
        return sb.toString().trimEnd()
    }

    class Page(val capcode: Long, val kind: PocsagMessage.Kind, val text: String, val corrected: Int, val damaged: Boolean)

    // ---- encoder, for the tests

    fun phaseBits(pages: List<Triple<Long, PocsagMessage.Kind, String>>): IntArray {
        val f = IntArray(PHASE_WORDS)
        if (pages.isNotEmpty()) {
            val naw = pages.size
            val aoff = 1; val voff = 1 + naw
            f[0] = withCheck((voff shl 10) or ((aoff - 1) shl 8))
            var next = voff + naw
            for ((k, pg) in pages.withIndex()) {
                val (cap, kind, text) = pg
                f[aoff + k] = (cap + 0x8000).toInt()
                val vi = voff + k
                val vec: Int = when (kind) {
                    PocsagMessage.Kind.Numeric -> {
                        val bits = ArrayList<Int>(listOf(0, 0))
                        for (ch in text) { val d = NUMERIC.indexOf(ch).let { if (it < 0) 10 else it }; for (q in 0 until 4) bits += (d shr q) and 1 }
                        val words = minOf(8, (bits.size + 20) / 21)
                        while (bits.size + 4 <= words * 21) for (q in 0 until 4) bits += (12 shr q) and 1
                        for (w in 0 until words) { var v = 0; for (q in 0 until 21) { val idx = w * 21 + q; if (idx < bits.size && bits[idx] == 1) v = v or (1 shl q) }; f[next + w] = v }
                        val v = (3 shl 4) or (next shl 7) or ((words - 1) shl 14)
                        next += words
                        v
                    }
                    PocsagMessage.Kind.Alpha -> {
                        val ch = text.map { it.code and 0x7F }
                        val nc = ch.size
                        val words = 1 + (max(nc - 2, 0) + 2) / 3
                        val len = 1 + words
                        fun at(i: Int) = if (i < nc) ch[i] else 3
                        f[next] = 3 shl 11
                        f[next + 1] = (at(0) shl 7) or (at(1) shl 14)
                        for (w in 1 until words) { val c0 = 2 + 3 * (w - 1); f[next + 1 + w] = at(c0) or (at(c0 + 1) shl 7) or (at(c0 + 2) shl 14) }
                        val v = (5 shl 4) or (next shl 7) or (len shl 14)
                        next += len
                        v
                    }
                    PocsagMessage.Kind.Tone -> (2 shl 4) or (1 shl 7)
                }
                f[vi] = withCheck(vec)
            }
        }
        val bits = IntArray(PHASE_BITS)
        for (blk in 0 until 11) for (w in 0 until 8) {
            val word = Pocsag.encode(rev21(f[blk * 8 + w]))
            for (j in 0 until 32) bits[blk * 256 + j * 8 + w] = (word ushr (31 - j)) and 1
        }
        return bits
    }

    /** The symbols (±1, ±3) of a frame: (1600-baud part, data-rate part), the phases' bits given. */
    fun frameSymbols(mode: Mode, cycle: Int, frame: Int, phases: List<IntArray>): Pair<IntArray, IntArray> {
        val a = ArrayList<Int>()
        fun bit2(b: Int) { a += if (b != 0) -3 else 3 }
        for (i in 0 until 64) bit2(i.inv() and 1)
        for (i in 0 until 32) bit2(i.inv() and 1)
        for (i in 15 downTo 0) bit2((mode.code shr i) and 1)
        for (i in 31 downTo 0) bit2((MARKER ushr i) and 1)
        for (i in 15 downTo 0) bit2((mode.code.inv() and 0xFFFF shr i) and 1)
        for (i in 15 downTo 0) bit2(((MARKER ushr 16).inv() and 0xFFFF shr i) and 1)
        val w = Pocsag.encode(rev21(fiw(cycle, frame)))
        for (i in 31 downTo 0) bit2(1 - ((w ushr i) and 1))
        val d = ArrayList<Int>()
        for (i in 0 until mode.baud * 25 / 1000) d += if (i and 1 != 0) 3 else -3
        fun lev2(b: Int) = if (b != 0) 3 else -3
        fun lev4(a1: Int, b1: Int) = if (a1 != 0) (if (b1 != 0) 1 else 3) else (if (b1 != 0) -1 else -3)
        for (i in 0 until PHASE_BITS) when (mode.bitRate to mode.levels) {
            1600 to 2 -> d += lev2(phases[0][i])
            3200 to 2 -> { d += lev2(phases[0][i]); d += lev2(phases[1][i]) }
            3200 to 4 -> d += lev4(phases[0][i], phases[1][i])
            else -> { d += lev4(phases[0][i], phases[1][i]); d += lev4(phases[2][i], phases[3][i]) }
        }
        return a.toIntArray() to d.toIntArray()
    }
}

/**
 * FLEX frames from an FM discriminator (Hz) at [rate]: sync 1 found by its sync code and marker (both polarities),
 * the frame information word checked, then the data read at its own rate and level count from the same samples, each
 * symbol the mean of its last 90 %.
 */
class FlexReader(private val rate: Double, private val freqMhz: Double, private val onMessage: (PocsagMessage) -> Unit) {
    private val head = 48
    private val tail = 64
    // the marker is the same for every mode: one search (both polarities), the sync code read in front of it
    private val marker = IntArray(32) { k -> if ((Flex.MARKER ushr (31 - k)) and 1 != 0) -3 else 3 }
    private val sync = FourFskSync(rate, 1600.0, listOf(marker, IntArray(32) { -marker[it] }), 16, intArrayOf(tail, tail), threshold = 0.9f) { frame(it) }
    private val ring = FloatArray(RING)
    private var n = 0L
    private class Pending(val mode: Flex.Mode, val sign: Float, val start: Double, val a: Double, val b: Double, val end: Double)
    private var pending: Pending? = null
    @Volatile var frames = 0; private set

    fun push(hz: Float) {
        ring[(n and MASK).toInt()] = hz
        n++
        sync.push(hz)
        val p = pending
        if (p != null && n > p.end + 4) { pending = null; readData(p) }
    }

    private fun frame(f: FourFskSync.Frame) {
        if (pending != null) return
        val sign = if (f.sync == 0) 1f else -1f
        val s = FloatArray(f.symbols.size) { f.symbols[it] * sign }
        var code0 = 0
        for (k in 0 until 16) code0 = (code0 shl 1) or (if (s[k] < 0) 1 else 0)
        val mode = Flex.MODES.minByOrNull { Integer.bitCount(it.code xor code0) }?.takeIf { Integer.bitCount(it.code xor code0) <= 3 } ?: return
        // the complement of the sync code, 16 symbols, then 16 more, then the FIW (complemented)
        var code = 0
        for (k in 0 until 16) code = (code shl 1) or (if (s[head + k] < 0) 1 else 0)
        if (Integer.bitCount(code xor (mode.code.inv() and 0xFFFF)) > 4) return
        var w = 0
        for (k in 0 until 32) w = (w shl 1) or (if (s[head + 32 + k] > 0) 1 else 0)
        val c = Pocsag.correct(w) ?: return
        if (!Flex.checkOk(Flex.rev21(c.first ushr 11))) return
        val sps1 = rate / 1600
        val spsD = rate / mode.baud
        val lastSync = f.first + (head + tail - 1) * sps1
        val start = lastSync + (mode.baud * 25 / 1000) * spsD
        val total = if (mode.baud == 1600) Flex.PHASE_BITS else 2 * Flex.PHASE_BITS
        pending = Pending(mode, sign, start, f.a, f.b, start + total * spsD)
    }

    private fun symbolAt(endPos: Double, sps: Double, p: Pending): Float {
        val from = floor(endPos - 0.9 * sps).toLong(); val to = floor(endPos).toLong()
        var s = 0.0; var k = 0
        for (i in from..to) { if (i < n - RING || i >= n) continue; s += ring[(i and MASK).toInt()]; k++ }
        return if (k == 0) 0f else (((s / k) - p.b) / p.a).toFloat() * p.sign
    }

    private fun readData(p: Pending) {
        val m = p.mode
        val spsD = rate / m.baud
        val phases = List(m.phases) { IntArray(Flex.PHASE_BITS) }
        val total = if (m.baud == 1600) Flex.PHASE_BITS else 2 * Flex.PHASE_BITS
        for (i in 0 until total) {
            val x = symbolAt(p.start + (i + 1) * spsD, spsD, p)
            val a1: Int; val b1: Int
            if (m.levels == 2) { a1 = if (x > 0) 1 else 0; b1 = 0 }
            else { a1 = if (x > 0) 1 else 0; b1 = if (kotlin.math.abs(x) < 2) 1 else 0 }
            when (m.bitRate to m.levels) {
                1600 to 2 -> phases[0][i] = a1
                3200 to 2 -> phases[i and 1][i shr 1] = a1
                3200 to 4 -> { phases[0][i] = a1; phases[1][i] = b1 }
                else -> { val o = (i and 1) * 2; phases[o][i shr 1] = a1; phases[o + 1][i shr 1] = b1 }
            }
        }
        frames++
        for (ph in phases) for (pg in Flex.decodePhase(ph)) {
            onMessage(PocsagMessage(pg.capcode.toInt(), 0, pg.kind, pg.text, m.bitRate, freqMhz, pg.corrected, flex = true))
        }
    }

    private companion object {
        const val RING = 1 shl 17
        const val MASK = (RING - 1).toLong()
    }
}
