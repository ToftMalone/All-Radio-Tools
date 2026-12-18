package com.allnetworktools.data.sdr

import kotlin.math.abs

/**
 * M17 (specification 2.0): 4FSK at 4800 symbol/s (±2400 Hz outer), 40 ms frames of an 8-symbol sync and 184 payload
 * symbols, randomized and QPP-interleaved. The Link Setup Frame (destination and source callsigns in base 40, type,
 * META, CRC) is K=5 coded with the P1 puncturing; every stream frame carries a sixth of it in its Golay-coded LICH,
 * so a call joined late is still named. META holds a text message or a GNSS position. The Codec 2 voice is not
 * decoded. Ported from OnAir (GPL-3).
 */
object M17 {
    const val SYNC_LSF = 0x55F7
    const val SYNC_STREAM = 0xFF5D
    const val BROADCAST = 0xFFFFFFFFFFFFL

    private val RAND = intArrayOf(
        0xD6, 0xB5, 0xE2, 0x30, 0x82, 0xFF, 0x84, 0x62, 0xBA, 0x4E, 0x96, 0x90, 0xD8, 0x98, 0xDD, 0x5D,
        0x0C, 0xC8, 0x52, 0x43, 0x91, 0x1D, 0xF8, 0x6E, 0x68, 0x2F, 0x35, 0xDA, 0x14, 0xEA, 0xCD, 0x76,
        0x19, 0x8D, 0xD5, 0x80, 0xD1, 0x33, 0x87, 0x13, 0x57, 0x18, 0x2D, 0x29, 0x78, 0xC3,
    )
    private fun randBit(k: Int) = (RAND[k shr 3] shr (7 - (k and 7))) and 1
    private fun qpp(x: Int) = (45 * x + 92 * x * x) % 368

    private val GOLAY_P = intArrayOf(0x8EB, 0x93E, 0xA97, 0xDC6, 0x367, 0x6CD, 0xD99, 0x3DA, 0x7B4, 0xF68, 0x63B, 0xC75)
    private fun golayParity(d: Int): Int { var p = 0; for (i in 0 until 12) if ((d shr i) and 1 != 0) p = p xor GOLAY_P[i]; return p }
    fun golayEncode(d: Int) = ((d and 0xFFF) shl 12) or golayParity(d and 0xFFF)
    private val GOLAY_PAT: IntArray by lazy {
        val pat = IntArray(4096) { -1 }; val w = IntArray(4096) { 99 }
        fun syn(e: Int) = golayParity(e ushr 12) xor (e and 0xFFF)
        fun put(e: Int, wt: Int) { val s = syn(e); if (wt < w[s]) { w[s] = wt; pat[s] = e } }
        put(0, 0)
        for (a in 0 until 24) { put(1 shl a, 1); for (b in a + 1 until 24) { put((1 shl a) or (1 shl b), 2); for (c in b + 1 until 24) put((1 shl a) or (1 shl b) or (1 shl c), 3) } }
        pat
    }
    fun golayDecode(cw0: Int): Int? {
        val cw = cw0 and 0xFFFFFF
        val e = GOLAY_PAT[golayParity(cw ushr 12) xor (cw and 0xFFF)]
        return if (e == -1) null else (cw xor e) ushr 12
    }

    fun crc16(d: IntArray, n: Int): Int {
        var c = 0xFFFF
        for (i in 0 until n) {
            c = c xor ((d[i] and 0xFF) shl 8)
            repeat(8) { c = if (c and 0x8000 != 0) ((c shl 1) xor 0x5935) and 0xFFFF else (c shl 1) and 0xFFFF }
        }
        return c
    }

    fun encodeCallsign(cs: String): Long {
        if (cs == "@ALL") return BROADCAST
        var v = 0L
        for (k in minOf(cs.length, 9) - 1 downTo 0) {
            val c = cs[k]
            val x = when (c) { in 'A'..'Z' -> c - 'A' + 1; in 'a'..'z' -> c - 'a' + 1; in '0'..'9' -> c - '0' + 27; '-' -> 37; '/' -> 38; '.' -> 39; else -> 0 }
            v = v * 40 + x
        }
        return v
    }

    fun decodeCallsign(v0: Long): String {
        if (v0 == BROADCAST) return "@ALL"
        if (v0 == 0L) return ""
        if (v0 >= 0xEE6B28000000L) return "#%012X".format(v0)
        val cs = " ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789-/."
        val s = StringBuilder(); var v = v0
        while (v != 0L) { s.append(cs[(v % 40).toInt()]); v /= 40 }
        return s.toString().trimEnd()
    }

    data class Lsf(val dst: String, val src: String, val type: Int, val meta: IntArray = IntArray(14)) {
        val stream get() = type and 1 != 0
        val dataType get() = (type shr 1) and 3
        val encrypted get() = (type shr 3) and 3 != 0
        val metaKind get() = (type shr 5) and 3
        val can get() = (type shr 7) and 15
        /** META as text, when the LSF says it is a text block: (block mask, this block, 13 characters). */
        val textBlock: Triple<Int, Int, String>? get() = if (!encrypted && metaKind == 0 && meta[0] != 0)
            Triple(meta[0] shr 4, meta[0] and 15, (1..13).map { val c = meta[it]; if (c in 32..126) c.toChar() else ' ' }.joinToString("")) else null
        override fun equals(other: Any?) = other is Lsf && other.dst == dst && other.src == src && other.type == type && other.meta.contentEquals(meta)
        override fun hashCode() = src.hashCode() * 31 + dst.hashCode()
    }

    fun lsfPack(l: Lsf): IntArray {
        val o = IntArray(30)
        val d = encodeCallsign(l.dst); val s = encodeCallsign(l.src)
        for (i in 0 until 6) { o[i] = ((d shr (40 - 8 * i)) and 0xFF).toInt(); o[6 + i] = ((s shr (40 - 8 * i)) and 0xFF).toInt() }
        o[12] = (l.type shr 8) and 0xFF; o[13] = l.type and 0xFF
        for (i in 0 until 14) o[14 + i] = l.meta[i]
        val c = crc16(o, 28)
        o[28] = c shr 8; o[29] = c and 0xFF
        return o
    }

    fun lsfUnpack(b: IntArray): Lsf? {
        if (crc16(b, 30) != 0) return null
        var d = 0L; var s = 0L
        for (i in 0 until 6) { d = (d shl 8) or b[i].toLong(); s = (s shl 8) or b[6 + i].toLong() }
        return Lsf(decodeCallsign(d), decodeCallsign(s), (b[12] shl 8) or b[13], b.copyOfRange(14, 28))
    }

    fun makeType(stream: Boolean, data: Int, enc: Int, sub: Int, can: Int) = (if (stream) 1 else 0) or ((data and 3) shl 1) or ((enc and 3) shl 3) or ((sub and 3) shl 5) or ((can and 15) shl 7)

    private val P1 = intArrayOf(1, 1, 0, 1, 1, 1, 0, 1, 1, 1, 0, 1, 1, 1, 0, 1, 1, 1, 0, 1, 1, 1, 0, 1, 1, 1, 0, 1, 1, 1, 0, 1, 1, 1, 0, 1, 1, 1, 0, 1, 1, 1, 0, 1, 1, 1, 0, 1, 1, 1, 0, 1, 1, 1, 0, 1, 1, 1, 0, 1, 1)
    private val P2 = intArrayOf(1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 0)

    private fun parity5(v: Int) = Integer.bitCount(v and 0x1F) and 1

    private fun convPunct(inp: IntArray, p: IntArray, out: MutableList<Int>) {
        var sr = 0; var k = 0
        for (b in inp) {
            sr = ((sr shl 1) or b) and 0x1F
            val g1 = parity5(sr and 0x19); val g2 = parity5(sr and 0x17)
            if (p[k++ % p.size] != 0) out += g1
            if (p[k++ % p.size] != 0) out += g2
        }
    }

    private fun depunct(soft: FloatArray, from: Int, cnt: Int, p: IntArray, nIn: Int): FloatArray {
        val o = FloatArray(2 * nIn); var j = 0; var k = 0
        while (k < 2 * nIn && j < cnt) { if (p[k % p.size] != 0) o[k] = soft[from + j++]; k++ }
        return o
    }

    private fun viterbi(s2: FloatArray, n: Int): IntArray {
        var pm = FloatArray(16) { if (it == 0) 0f else -1e30f }
        var nm = FloatArray(16)
        val dec = Array(n) { IntArray(16) }; val prv = Array(n) { IntArray(16) }
        for (t in 0 until n) {
            nm.fill(-1e30f)
            val a = s2[2 * t]; val b = s2[2 * t + 1]
            for (st in 0 until 16) {
                if (pm[st] <= -1e30f) continue
                for (u in 0..1) {
                    val sr = ((st shl 1) or u) and 0x1F
                    val m = pm[st] + (if (parity5(sr and 0x19) != 0) a else -a) + (if (parity5(sr and 0x17) != 0) b else -b)
                    val ns = sr and 15
                    if (m > nm[ns]) { nm[ns] = m; dec[t][ns] = u; prv[t][ns] = st }
                }
            }
            val x = pm; pm = nm; nm = x
        }
        val out = IntArray(n); var st = 0
        for (t in n - 1 downTo 0) { out[t] = dec[t][st]; st = prv[t][st] }
        return out
    }

    private fun bits(b: IntArray, n: Int) = IntArray(n) { (b[it shr 3] shr (7 - (it and 7))) and 1 }
    private fun bytes(bits: IntArray, n: Int) = IntArray((n + 7) / 8) { i -> var v = 0; for (k in 0 until 8) v = (v shl 1) or (if (8 * i + k < n) bits[8 * i + k] else 0); v }

    private fun interleave(t3: List<Int>) = IntArray(368).also { o -> for (i in 0 until 368) o[qpp(i)] = t3[i] }

    fun buildLsf(lsf30: IntArray): IntArray {
        val t3 = ArrayList<Int>(); convPunct(bits(lsf30, 240) + IntArray(4), P1, t3); return interleave(t3)
    }

    fun buildStream(lsf30: IntArray, cnt: Int, fn: Int, payload: IntArray): IntArray {
        val lich = IntArray(6) { if (it < 5) lsf30[5 * cnt + it] else (cnt and 7) shl 5 }
        val lb = bits(lich, 48)
        val t3 = ArrayList<Int>()
        for (k in 0 until 4) {
            var d = 0
            for (i in 0 until 12) d = (d shl 1) or lb[12 * k + i]
            val cw = golayEncode(d)
            for (i in 23 downTo 0) t3 += (cw shr i) and 1
        }
        val c = intArrayOf(fn shr 8 and 0xFF, fn and 0xFF) + payload
        convPunct(bits(c, 144) + IntArray(4), P2, t3)
        return interleave(t3)
    }

    fun frameSymbols(sync: Int, b: IntArray): IntArray = IntArray(192) { i ->
        if (i < 8) Nxdn.dibitToSym((sync shr (14 - 2 * i)) and 3)
        else { val k = i - 8; Nxdn.dibitToSym(((b[2 * k] xor randBit(2 * k)) shl 1) or (b[2 * k + 1] xor randBit(2 * k + 1))) }
    }

    fun syncSymbols(sync: Int) = IntArray(8) { Nxdn.dibitToSym((sync shr (14 - 2 * it)) and 3) }

    fun softBits(sym: FloatArray, from: Int): FloatArray {
        val t4 = FloatArray(368)
        for (i in 0 until 184) {
            val s = sym[from + i].coerceIn(-4f, 4f)
            t4[2 * i] = -s; t4[2 * i + 1] = abs(s) - 2
        }
        for (k in 0 until 368) if (randBit(k) != 0) t4[k] = -t4[k]
        return FloatArray(368) { t4[qpp(it)] }
    }

    fun decodeLsf(soft: FloatArray): Lsf? = lsfUnpack(bytes(viterbi(depunct(soft, 0, 368, P1, 244), 244), 240))

    /** The LICH of a stream frame: (part 0..5, its 5 bytes), or null when a Golay word fails. */
    fun decodeLich(soft: FloatArray): Pair<Int, IntArray>? {
        val lb = IntArray(48)
        for (k in 0 until 4) {
            var cw = 0
            for (i in 0 until 24) cw = (cw shl 1) or (if (soft[24 * k + i] > 0) 1 else 0)
            val d = golayDecode(cw) ?: return null
            for (i in 0 until 12) lb[12 * k + i] = (d shr (11 - i)) and 1
        }
        val b = bytes(lb, 48)
        val cnt = (b[5] shr 5) and 7
        return if (cnt > 5) null else cnt to b.copyOf(5)
    }

    /** A stream: the LSF frame, then [frames] stream frames, the end of transmission. */
    fun streamSymbols(l: Lsf, frames: Int): IntArray {
        val lsf = lsfPack(l)
        val out = ArrayList<Int>()
        repeat(40) { out += if (it % 2 == 0) 3 else -3 }
        out += frameSymbols(SYNC_LSF, buildLsf(lsf)).toList()
        repeat(frames) { f ->
            val fn = if (f == frames - 1) f or 0x8000 else f
            out += frameSymbols(SYNC_STREAM, buildStream(lsf, f % 6, fn, IntArray(16) { (f * 3 + it) and 0xFF })).toList()
        }
        out += syncSymbols(0x555D).toList()
        return out.toIntArray()
    }
}

/** What an M17 reader heard. */
sealed class M17Event {
    class Call(val lsf: M17.Lsf, val late: Boolean) : M17Event()
    class Text(val src: String, val text: String) : M17Event()
}

/** M17 from an FM discriminator (Hz) at [rate]. */
class M17Reader(rate: Double = 50_000.0, private val onEvent: (M17Event) -> Unit) {
    private val search = FourFskSync(rate, 4800.0, listOf(M17.syncSymbols(M17.SYNC_LSF), M17.syncSymbols(M17.SYNC_STREAM)), 0, intArrayOf(184, 184), threshold = 0.9f) { frame(it) }
    private val lich = arrayOfNulls<IntArray>(6)
    private var current: M17.Lsf? = null
    private val text = arrayOfNulls<String>(4)
    private val frameLen = 192 * search.samplesPerSymbol
    /** Where the last LICH taken lay (samples) and its part number: the stream's frame clock. */
    private var clockAt = Double.NaN
    private var clockCnt = 0
    /** A LICH off that clock, kept to see whether the next one follows it (a new stream) rather than the clock. */
    private var otherAt = Double.NaN
    private var otherCnt = 0
    private var otherPart: IntArray? = null
    private var otherSoft: FloatArray? = null
    /** The soft LICH bits of each part heard on the clock: this cycle's, and the earlier ones' added up. */
    private val cur = Array(6) { FloatArray(96) }
    private val curOn = BooleanArray(6)
    private val prev = Array(6) { FloatArray(96) }
    private val prevOn = BooleanArray(6)

    fun push(hz: Float) = search.push(hz)

    /** How many frames after the one at [at0] the one at [at] lies, when it is on that frame clock; else null. */
    private fun framesAfter(at: Double, at0: Double): Int? {
        if (at0.isNaN()) return null
        val k = Math.round((at - at0) / frameLen).toInt()
        return k.takeIf { it in 1..MAX_GAP && kotlin.math.abs(at - at0 - it * frameLen) < 2 * search.samplesPerSymbol }
    }

    private fun startOver() {
        lich.fill(null); curOn.fill(false); prevOn.fill(false)
    }

    /** The soft LICH of part [cnt], heard on the clock: kept for this cycle (the last one's moved back when it repeats). */
    private fun keepSoft(cnt: Int, soft: FloatArray) {
        if (curOn[cnt]) {
            for (i in 0 until 6) if (curOn[i]) {
                if (prevOn[i]) for (j in 0 until 96) prev[i][j] = DECAY * prev[i][j] + cur[i][j] else cur[i].copyInto(prev[i])
                prevOn[i] = true
            }
            curOn.fill(false)
        }
        soft.copyInto(cur[cnt], 0, 0, 96); curOn[cnt] = true
    }

    private fun frame(f: FourFskSync.Frame) {
        val soft = M17.softBits(f.symbols, 8)
        if (f.sync == 0) {
            M17.decodeLsf(soft)?.let { got(it, false) }
            return
        }
        val dec = M17.decodeLich(soft)
        // The 8-symbol stream sync turns up by chance in the payload and in noise, and a quarter of what follows then
        // passes the four Golay words: such a part, stored, spoilt the LSF being gathered, and a weak stream was never
        // named. A part is taken when it falls on the frame clock of the last one (192 symbols a frame, its number one
        // up); one off it is held until the next one follows it, then the clock starts over from them (a new stream).
        // A frame on the clock whose LICH does not decode still gives its soft bits, to be added to the others.
        val at = f.first
        // A second sync peak in the frame just taken.
        if (kotlin.math.abs(at - clockAt) < frameLen / 2) return
        val k = framesAfter(at, clockAt)
        var cnt: Int
        var held = false
        if (k != null) {
            cnt = (clockCnt + k) % 6
            if (dec != null && dec.first == cnt) lich[cnt] = dec.second
            else if (dec != null) {
                // On the clock but numbered otherwise: a part read wrong, or a new stream that happens to keep the
                // last one's frame timing (a repeater's, back to back). Held like one off the clock: when the next
                // one follows it rather than the clock, the clock starts over from them.
                val ko = framesAfter(at, otherAt)
                if (ko != null && (otherCnt + ko) % 6 == dec.first) {
                    startOver(); lich[otherCnt] = otherPart; keepSoft(otherCnt, otherSoft!!)
                    cnt = dec.first
                    lich[cnt] = dec.second
                } else {
                    otherAt = at; otherCnt = dec.first; otherPart = dec.second; otherSoft = soft.copyOf(96); held = true
                }
            }
        } else {
            if (dec == null) return
            val ko = framesAfter(at, otherAt)
            when {
                clockAt.isNaN() || at - clockAt > MAX_GAP * frameLen + frameLen / 2 -> startOver()
                ko != null && (otherCnt + ko) % 6 == dec.first -> { startOver(); lich[otherCnt] = otherPart; keepSoft(otherCnt, otherSoft!!) }
                else -> { otherAt = at; otherCnt = dec.first; otherPart = dec.second; otherSoft = soft.copyOf(96); return }
            }
            cnt = dec.first
            lich[cnt] = dec.second
        }
        clockAt = at; clockCnt = cnt
        if (!held) otherAt = Double.NaN
        keepSoft(cnt, soft)
        if (cnt == 5) assemble()
    }

    /**
     * Once a cycle, when the sixth part comes: the parts as read, then (should one be missing or wrong) each part's
     * soft bits added up over the cycles heard, the older ones weighing less, and decoded again. A part read
     * wrong is kept until a better one comes, rather than all six thrown away. The LSF's CRC decides either way; a
     * META that changed between the cycles only fails it.
     */
    private fun assemble() {
        val all = IntArray(30)
        if (lich.all { it != null }) {
            for (i in 0 until 6) System.arraycopy(lich[i]!!, 0, all, 5 * i, 5)
            M17.lsfUnpack(all)?.let { got(it, true); startOver(); return }
        }
        val sum = FloatArray(96)
        for (i in 0 until 6) {
            if (!curOn[i] && !prevOn[i]) return
            for (j in 0 until 96) sum[j] = (if (curOn[i]) cur[i][j] else 0f) + (if (prevOn[i]) prev[i][j] else 0f)
            val (c, b) = M17.decodeLich(sum) ?: return
            if (c != i) return
            System.arraycopy(b, 0, all, 5 * i, 5)
        }
        M17.lsfUnpack(all)?.let { got(it, true); startOver() }
    }

    private fun got(l: M17.Lsf, late: Boolean) {
        if (l != current) {
            if (current?.src != l.src) text.fill(null)
            current = l
            onEvent(M17Event.Call(l, late))
        }
        val t = l.textBlock ?: return
        val idx = Integer.numberOfTrailingZeros(t.second)
        if (idx < 4) text[idx] = t.third
        val need = (0 until 4).filter { (t.first shr it) and 1 != 0 }
        if (need.isNotEmpty() && need.all { text[it] != null }) {
            onEvent(M17Event.Text(l.src, need.joinToString("") { text[it]!! }.trimEnd()))
            text.fill(null)
        }
    }
}

/** Stream frames (40 ms each) the sync search may miss between two LICH parts of one gathering. */
private const val MAX_GAP = 12
/** How much of the earlier cycles' soft LICH is kept when a new cycle's is added: slowly forgotten, for a fading carrier. */
private const val DECAY = 0.7f
