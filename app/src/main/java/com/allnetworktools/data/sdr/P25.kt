package com.allnetworktools.data.sdr

/**
 * APCO P25 phase 1 (TIA-102), C4FM at 4800 symbol/s (±1800 Hz outer): a 48-bit frame sync, the NID (NAC and data
 * unit id, BCH(63,16)), a status symbol every 36 dibits. LDU1 frames carry the link control between the voice
 * frames: 12 hexbits with RS(24,12,13) parity, each hexbit Hamming(10,6,3) coded: group or unit call, talkgroup or
 * destination, source, emergency and encryption flags. The IMBE voice is not decoded. Ported from OnAir (GPL-3).
 */
object P25 {
    val SYNC = intArrayOf(3, 3, 3, 3, 3, -3, 3, 3, -3, -3, 3, 3, -3, -3, -3, -3, 3, -3, 3, -3, -3, -3, -3, -3)
    const val HDU = 0
    const val TDU = 3
    const val LDU1 = 5
    const val TSBK = 7
    const val LDU2 = 10
    const val PDU = 12
    const val TDULC = 15
    const val LC_GROUP = 0x00
    const val LC_UNIT = 0x03
    const val LDU_LEN = 864
    private val HEX_OFF = intArrayOf(144, 236, 328, 420, 512, 604)

    fun frameLen(duid: Int) = when (duid) { HDU -> 396; TDU -> 72; LDU1, LDU2 -> 864; TDULC -> 216; TSBK, PDU -> 360; else -> 0 }
    fun isStatus(p: Int) = p % 36 == 35

    // ---- NID: BCH(63,16) plus an even parity bit
    private val GEN_POLY: Long = java.lang.Long.parseLong("6331141367235453", 8)

    private fun codeword(m: Long): Long {
        var r = m shl 47
        for (i in 62 downTo 47) if ((r shr i) and 1L != 0L) r = r xor (GEN_POLY shl (i - 47))
        val c63 = (m shl 47) or r
        return (c63 shl 1) or (java.lang.Long.bitCount(c63) and 1).toLong()
    }
    private val LOW = LongArray(256) { codeword(it.toLong()) }
    private val HIGH = LongArray(256) { codeword(it.toLong() shl 8) }

    fun nidEncode(nac: Int, duid: Int): IntArray {
        val c = codeword((((nac and 0xFFF) shl 4) or (duid and 0xF)).toLong())
        return IntArray(64) { ((c ushr (63 - it)) and 1L).toInt() }
    }

    /** (NAC, DUID) of 64 bits within 10 errors, or null. [knownNac] tries that NAC first: a strong prior once learnt. */
    fun nidDecode(bits: IntArray, knownNac: Int = -1): Pair<Int, Int>? {
        var x = 0L
        for (b in bits) x = (x shl 1) or (b and 1).toLong()
        if (knownNac >= 0) for (d in 0 until 16) {
            val m = (knownNac shl 4) or d
            if (java.lang.Long.bitCount(((HIGH[m shr 8] xor LOW[m and 255]) xor x) ushr 1) <= 12) return knownNac to d
        }
        var best = 99; var bm = 0
        for (m in 0 until 65536) {
            val d = java.lang.Long.bitCount(((HIGH[m shr 8] xor LOW[m and 255]) xor x) ushr 1)
            if (d < best) { best = d; bm = m; if (d == 0) break }
        }
        return if (best > 10) null else (bm shr 4) to (bm and 0xF)
    }

    // ---- Hamming (10,6,3)
    private val HAM_PAR = intArrayOf(0xE, 0xD, 0xB, 0x7, 0x3, 0xC)
    fun hamming10(hex: Int): Int {
        var par = 0
        for (i in 0 until 6) if ((hex shr (5 - i)) and 1 != 0) par = par xor HAM_PAR[i]
        return ((hex and 63) shl 4) or par
    }
    private val HAM = IntArray(64) { hamming10(it) }

    /** The hexbit whose codeword correlates best with 10 soft values (positive = 1). */
    fun hexSoft(soft: FloatArray, at: Int): Int {
        var best = Float.NEGATIVE_INFINITY; var bh = 0
        for (h in 0 until 64) {
            var c = 0f
            for (i in 0 until 10) c += if ((HAM[h] shr (9 - i)) and 1 != 0) soft[at + i] else -soft[at + i]
            if (c > best) { best = c; bh = h }
        }
        return bh
    }

    // ---- GF(64), x^6 + x + 1
    private val EXP = IntArray(128); private val LOG = IntArray(64)
    init {
        var x = 1
        for (i in 0 until 63) { EXP[i] = x; LOG[x] = i; x = x shl 1; if (x and 64 != 0) x = x xor 0x43 }
        for (i in 63 until 128) EXP[i] = EXP[i - 63]
    }
    private fun mul(a: Int, b: Int) = if (a != 0 && b != 0) EXP[LOG[a and 63] + LOG[b and 63]] else 0
    private fun div(a: Int, b: Int) = if (a != 0) EXP[(LOG[a and 63] + 63 - LOG[b and 63]) % 63] else 0
    private fun pw(i: Int) = EXP[((i % 63) + 63) % 63]

    fun rsEncode(sym: IntArray, n: Int, k: Int) {
        val np = n - k
        val gp = IntArray(np + 1); gp[0] = 1
        for (i in 1..np) { val a = pw(i); for (j in i downTo 1) gp[j] = gp[j] xor mul(gp[j - 1], a) }
        val r = IntArray(n)
        for (i in 0 until k) r[i] = sym[i] and 63
        for (i in 0 until k) { val c = r[i]; if (c != 0) for (j in 1..np) r[i + j] = r[i + j] xor mul(c, gp[j]) }
        for (i in k until n) sym[i] = r[i]
    }

    /** Reed-Solomon decode in place; false when it is not a codeword after correction. */
    fun rsDecode(sym: IntArray, n: Int, k: Int): Boolean {
        val np = n - k
        fun syndromes(): IntArray = IntArray(np) { i0 ->
            val i = i0 + 1; var v = 0
            for (t in 0 until n) if (sym[t] != 0) v = v xor mul(sym[t], pw(i * (n - 1 - t)))
            v
        }
        val s = syndromes()
        if (s.all { it == 0 }) return true
        var c = IntArray(np + 1); var b = IntArray(np + 1)
        c[0] = 1; b[0] = 1
        var l = 0; var m = 1; var bb = 1
        for (r in 0 until np) {
            var d = s[r]
            for (i in 1..l) d = d xor mul(c[i], s[r - i])
            if (d == 0) { m++; continue }
            val t = c.copyOf()
            val coef = div(d, bb)
            var i = 0
            while (i + m <= np) { c[i + m] = c[i + m] xor mul(coef, b[i]); i++ }
            if (2 * l <= r) { l = r + 1 - l; b = t; bb = d; m = 1 } else m++
        }
        if (2 * l > np) return false
        val pos = ArrayList<Int>()
        for (j in 0 until n) { var v = 0; for (i in 0..l) v = v xor mul(c[i], pw(-j * i)); if (v == 0) pos += j }
        if (pos.size != l) return false
        val om = IntArray(np)
        for (i in 0 until np) for (j in 0..minOf(i, l)) om[i] = om[i] xor mul(c[j], s[i - j])
        for (j in pos) {
            var o = 0; var dl = 0
            for (i in 0 until np) o = o xor mul(om[i], pw(-j * i))
            var i = 1
            while (i <= l) { dl = dl xor mul(c[i], pw(-j * (i - 1))); i += 2 }
            if (dl == 0) return false
            val at = n - 1 - j
            sym[at] = (sym[at] xor div(o, dl)) and 63
        }
        return syndromes().all { it == 0 }
    }

    /** A link control word: group call (talkgroup) or unit-to-unit (destination). */
    data class Lc(val lco: Int, val mfid: Int, val svcOpts: Int, val dst: Int, val src: Int) {
        val group get() = lco == LC_GROUP
        val emergency get() = svcOpts and 0x80 != 0
        val encrypted get() = svcOpts and 0x40 != 0
    }

    fun lcHex(l: Lc): IntArray {
        val b = IntArray(72); var p = 0
        fun put(v: Long, n: Int) { for (i in n - 1 downTo 0) b[p++] = ((v shr i) and 1L).toInt() }
        put(0, 2); put(l.lco.toLong(), 6); put(l.mfid.toLong(), 8); put(l.svcOpts.toLong(), 8)
        if (l.group) { put(0, 8); put(l.dst.toLong(), 16) } else put(l.dst.toLong(), 24)
        put(l.src.toLong(), 24)
        return IntArray(12) { i -> var v = 0; for (k in 0 until 6) v = (v shl 1) or b[6 * i + k]; v }
    }

    fun lcParse(hex: IntArray): Lc? {
        val b = IntArray(72) { (hex[it / 6] shr (5 - it % 6)) and 1 }
        var p = 0
        fun get(n: Int): Int { var v = 0; repeat(n) { v = (v shl 1) or b[p++] }; return v }
        get(2)
        val lco = get(6); val mfid = get(8)
        if (mfid > 1 || (lco != LC_GROUP && lco != LC_UNIT)) return null
        val svc = get(8)
        val dst = if (lco == LC_GROUP) { get(8); get(16) } else get(24)
        return Lc(lco, mfid, svc, dst, get(24))
    }

    // ---- test signal

    private fun dibitsToLevels(d: List<Int>) = d.map { Nxdn.dibitToSym(it) }

    /** The 864 dibits of an LDU1 with this link control (voice frames zero, status symbols 2), as levels. */
    fun ldu1Symbols(nac: Int, l: Lc): IntArray {
        val nid = nidEncode(nac, LDU1)
        val data = IntArray(840 - 56)
        val hex = IntArray(24); lcHex(l).copyInto(hex); rsEncode(hex, 24, 12)
        val bits = IntArray(240)
        for (w in 0 until 24) { val cw = HAM[hex[w]]; for (i in 0 until 10) bits[10 * w + i] = (cw shr (9 - i)) and 1 }
        for (piece in 0 until 6) for (i in 0 until 20) data[HEX_OFF[piece] + i] = (bits[40 * piece + 2 * i] shl 1) or bits[40 * piece + 2 * i + 1]
        val dib = ArrayList<Int>()
        for (k in 0 until 32) dib += (nid[2 * k] shl 1) or nid[2 * k + 1]
        dib += data.toList()
        val out = ArrayList<Int>(SYNC.toList())
        var di = 0
        for (p in 24 until LDU_LEN) out += if (isStatus(p)) Nxdn.dibitToSym(2) else dibitsToLevels(listOf(dib[di++]))[0]
        return out.toIntArray()
    }

    /** LDU1 from the data dibits (status symbols out), levels normalised: the link control, or null. */
    fun ldu1Lc(dl: FloatArray, at: Int): Lc? {
        val sb = FloatArray(240); var n = 0
        for (piece in 0 until 6) for (i in 0 until 20) { val x = dl[at + HEX_OFF[piece] + i]; sb[n++] = -x; sb[n++] = kotlin.math.abs(x) - 2f }
        val s = IntArray(24) { hexSoft(sb, 10 * it) }
        if (!rsDecode(s, 24, 12)) return null
        return lcParse(s.copyOf(12))
    }
}

/** What a P25 reader heard. */
sealed class P25Event {
    class Call(val nac: Int, val lc: P25.Lc) : P25Event()
    class End(val nac: Int) : P25Event()
}

/** P25 phase 1 from an FM discriminator (Hz) at [rate]. */
class P25Reader(rate: Double = 50_000.0, private val onEvent: (P25Event) -> Unit) {
    private val sync = FourFskSync(rate, 4800.0, listOf(P25.SYNC), 0, intArrayOf(P25.LDU_LEN - 24), threshold = 0.88f) { frame(it) }
    private var knownNac = -1
    private var lastNac = -1
    private var nacCount = 0
    private var lastLc: P25.Lc? = null

    fun push(hz: Float) = sync.push(hz)

    private fun frame(f: FourFskSync.Frame) {
        val sym = f.symbols
        val dl = ArrayList<Float>(840)
        for (p in sym.indices) if (!P25.isStatus(p)) dl += sym[p]
        val nidBits = IntArray(64)
        for (k in 0 until 32) {
            val d = Dmr.symbolToDibit(FourFskSync.hard(dl[24 + k]))
            nidBits[2 * k] = d shr 1; nidBits[2 * k + 1] = d and 1
        }
        val (nac, duid) = P25.nidDecode(nidBits, knownNac) ?: return
        if (nac == lastNac) { if (++nacCount >= 3) knownNac = nac } else nacCount = 1
        lastNac = nac
        when (duid) {
            P25.LDU1 -> {
                val lc = P25.ldu1Lc(dl.toFloatArray(), 56) ?: return
                if (lc != lastLc) { lastLc = lc; onEvent(P25Event.Call(nac, lc)) }
            }
            P25.TDU, P25.TDULC -> if (lastLc != null) { lastLc = null; onEvent(P25Event.End(nac)) }
        }
    }
}
