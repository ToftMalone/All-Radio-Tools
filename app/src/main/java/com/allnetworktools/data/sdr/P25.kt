package com.allnetworktools.data.sdr

/**
 * APCO P25 phase 1 (TIA-102), C4FM at 4800 symbol/s (±1800 Hz outer): a 48-bit frame sync, the NID (NAC and data
 * unit id, BCH(63,16)), a status symbol every 36 dibits. LDU1 frames carry the link control between the voice
 * frames: 12 hexbits with RS(24,12,13) parity, each hexbit Hamming(10,6,3) coded: group or unit call, talkgroup or
 * destination, source, emergency and encryption flags; LDU2 frames the encryption sync the same way with RS(24,16,9):
 * the algorithm, 0x80 for clear voice. Both carry nine IMBE voice frames of 144 bits, decoded by [ImbeDecoder] and
 * played unless the call is encrypted (issue #40). Ported from OnAir (GPL-3).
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
    /**
     * Where the nine voice frames (72 dibits each) start in an LDU after the NID, status symbols out: two, then one
     * after each of the six link control or encryption sync pieces (20 dibits), the eighth followed by the 16 dibits of
     * low speed data, then the ninth (dsd, p25p1_ldu1.c and p25p1_ldu2.c).
     */
    val VOICE_OFF = intArrayOf(0, 72, 164, 256, 348, 440, 532, 624, 712)
    /** The encryption algorithm of clear voice; 0 is also taken as clear, as DSD-FME does, for radios that send none. */
    const val ALGID_CLEAR = 0x80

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

    /**
     * The NID of an LDU of a call on [nac], from the 32 soft symbols at [at] (levels normalised): of the two codewords
     * (LDU1, LDU2), the one the soft values correlate best with, if its hard decisions are within [NID_SOFT_MAX] bits
     * of it. For an LDU whose NID is too damaged for [nidDecode] in a call already heard.
     */
    fun nidSoftLdu(dl: FloatArray, at: Int, nac: Int): Pair<Int, Int>? {
        var best = Float.NEGATIVE_INFINITY
        var bd = -1
        var bdist = 99
        for (d in intArrayOf(LDU1, LDU2)) {
            val m = (nac shl 4) or d
            val c = HIGH[m shr 8] xor LOW[m and 255]
            var corr = 0f
            var dist = 0
            for (k in 0 until 32) {
                val x = dl[at + k]
                val hi = ((c ushr (63 - 2 * k)) and 1L).toInt()
                val lo = ((c ushr (62 - 2 * k)) and 1L).toInt()
                val sh = -x; val sl = kotlin.math.abs(x) - 2f
                corr += (if (hi == 1) sh else -sh) + (if (lo == 1) sl else -sl)
                if ((sh > 0) != (hi == 1)) dist++
                if ((sl > 0) != (lo == 1)) dist++
            }
            if (corr > best) { best = corr; bd = d; bdist = dist }
        }
        return if (bdist <= NID_SOFT_MAX) nac to bd else null
    }
    private const val NID_SOFT_MAX = 16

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

    /** The 240 soft bits (positive = 1) of the 24 Hamming-coded hexbits between an LDU's voice frames. */
    fun lduSoft(dl: FloatArray, at: Int): FloatArray {
        val sb = FloatArray(240); var n = 0
        for (piece in 0 until 6) for (i in 0 until 20) { val x = dl[at + HEX_OFF[piece] + i]; sb[n++] = -x; sb[n++] = kotlin.math.abs(x) - 2f }
        return sb
    }

    /** The 24 hexbits between an LDU's voice frames, each its best Hamming (10,6,3) fit, not yet Reed-Solomon checked. */
    private fun lduHex(dl: FloatArray, at: Int): IntArray = hexes(lduSoft(dl, at))

    private fun hexes(sb: FloatArray) = IntArray(24) { hexSoft(sb, 10 * it) }

    /** LDU1 from the data dibits (status symbols out), levels normalised: the link control, or null. */
    fun ldu1Lc(dl: FloatArray, at: Int): Lc? = lcOfSoft(lduSoft(dl, at))

    /** The link control from the 240 soft bits of an LDU1 ([lduSoft]), or of several added up; null when it fails. */
    fun lcOfSoft(sb: FloatArray): Lc? {
        val s = hexes(sb)
        if (!rsDecode(s, 24, 12)) return null
        return lcParse(s.copyOf(12))
    }

    /** The encryption sync of an LDU2: algorithm and key; the 72-bit message indicator before them is not kept. */
    data class Es(val algId: Int, val keyId: Int) {
        val encrypted get() = algId != ALGID_CLEAR && algId != 0
    }

    /** LDU2 from the data dibits (status symbols out), levels normalised: its encryption sync, or null. */
    fun ldu2Es(dl: FloatArray, at: Int): Es? {
        val s = lduHex(dl, at)
        if (!rsDecode(s, 24, 16)) return null
        // 16 hexbits: the message indicator (12), then the algorithm (8 bits) and the key (16).
        val alg = (s[12] shl 2) or (s[13] shr 4)
        val key = ((s[13] and 15) shl 12) or (s[14] shl 6) or s[15]
        return Es(alg, key)
    }

    /** The 144 bits of voice frame [v] (0 to 8) of an LDU, hard decisions, each dibit's high bit first. */
    fun lduVoice(dl: FloatArray, at: Int, v: Int, out: IntArray) {
        val from = at + VOICE_OFF[v]
        for (j in 0 until 72) {
            val d = Dmr.symbolToDibit(FourFskSync.hard(dl[from + j]))
            out[2 * j] = d shr 1; out[2 * j + 1] = d and 1
        }
    }
}

/** What a P25 reader heard. */
sealed class P25Event {
    /** A call named by its link control; [encrypted] by the link control or by the LDU2 encryption sync. */
    class Call(val nac: Int, val lc: P25.Lc, val encrypted: Boolean = lc.encrypted) : P25Event()
    class End(val nac: Int) : P25Event()
    /** 20 ms of a call's voice, 160 samples at 8 kHz: nine to an LDU, 180 ms of air. */
    class Voice(val pcm: FloatArray) : P25Event()
}

/** P25 phase 1 from an FM discriminator (Hz) at [rate]. Each NID read tells the carrier's offset, for an AFC. */
class P25Reader(
    rate: Double = 50_000.0,
    private val onCarrierOffset: ((Double) -> Unit)? = null,
    private val onEvent: (P25Event) -> Unit,
) {
    private val sync = FourFskSync(rate, 4800.0, listOf(P25.SYNC), 0, intArrayOf(P25.LDU_LEN - 24), threshold = 0.88f) { flywheel = 0; frame(it) }.also { s ->
        s.onRead = { due(it) }
    }
    /** LDUs in a row read where the last one said the next would be, their sync not found by the search. */
    private var flywheel = 0
    private var knownNac = -1
    private var lastNac = -1
    private var nacCount = 0
    private var lastLc: P25.Lc? = null
    private var imbe = ImbeDecoder()
    /** LDUs left in which voice is played after the last good link control or encryption sync. */
    private var callHold = 0
    private var lcEncrypted = false
    private var esEncrypted = false
    /** Where the last encryption sync was read (samples): one older than the call it would belong to is forgotten. */
    private var esAt = Double.NaN
    /** Voice has been decoded in this call: an LDU the sync search missed is then filled rather than left silent. */
    private var voiced = false
    /** Where the last LDU started (samples), to see LDUs the sync search missed. */
    private var lastAt = Double.NaN
    private val lduSamples = P25.LDU_LEN * sync.samplesPerSymbol
    private val vb = IntArray(144)

    fun push(hz: Float) = sync.push(hz)

    private val encrypted get() = lcEncrypted || esEncrypted

    /**
     * Whether this call's encryption sync has been read: until then its voice is held back, not played. A radio may
     * flag encryption in the LDU2 alone (algorithm not 0x80) and not in the link control, and the first LDU1's nine
     * frames of cipher played as noise. Held 180 ms at the start of a call, at most.
     */
    private var esKnown = false
    private val pending = ArrayList<FloatArray>()

    /**
     * The IMBE amplitudes are coded against the previous frame's, so a decoder is made anew for each call (issue #40),
     * as for NXDN: not one carried over from the last call, and not again on every LDU of the same call.
     */
    private fun newCall(at: Double) {
        imbe = ImbeDecoder()
        voiced = false
        lcEncrypted = false
        pending.clear()
        // An LDU2 read just before the call's first link control (a call joined late) is this call's.
        esKnown = !esAt.isNaN() && at - esAt <= 1.5 * lduSamples
        if (!esKnown) esEncrypted = false
    }

    /**
     * The soft link control bits of this call's LDU1s added up, the older ones weighing less: the link control stays
     * the same through a call, so an LDU1 too damaged to read alone is read with the ones before it.
     */
    private val lcSum = FloatArray(240)
    private var lcSumOn = false

    private fun endCall() {
        lcSumOn = false
        // A call over before its LDU2 came: what it said is played, as its link control said it was clear.
        if (!encrypted) { esKnown = true; flush() }
        pending.clear()
        callHold = 0
        lastLc = null
        voiced = false
        lcEncrypted = false; esEncrypted = false; esAt = Double.NaN; esKnown = false
        lastAt = Double.NaN
    }

    private fun voice(pcm: FloatArray) {
        if (esKnown) onEvent(P25Event.Voice(pcm)) else pending += pcm
    }

    private fun flush() {
        if (!esKnown) return
        for (pcm in pending) onEvent(P25Event.Voice(pcm))
        pending.clear()
    }

    private fun frame(f: FourFskSync.Frame) {
        val sym = f.symbols
        val dl = FloatArray(840)
        var n = 0
        for (p in sym.indices) if (!P25.isStatus(p) && n < dl.size) dl[n++] = sym[p]
        val nidBits = IntArray(64)
        for (k in 0 until 32) {
            val d = Dmr.symbolToDibit(FourFskSync.hard(dl[24 + k]))
            nidBits[2 * k] = d shr 1; nidBits[2 * k + 1] = d and 1
        }
        val (nac, duid) = P25.nidDecode(nidBits, knownNac) ?: (if (callHold > 0 && knownNac >= 0) P25.nidSoftLdu(dl, 24, knownNac) else null) ?: return
        sync.cancelReads()
        if (nac == lastNac) { if (++nacCount >= 3) knownNac = nac } else nacCount = 1
        lastNac = nac
        // The NID passed its code: the sync was P25's, and its levels tell where the carrier is (issue #40), as DMR's
        // and NXDN's do for the Listen tool's AFC.
        onCarrierOffset?.invoke(f.b)
        when (duid) {
            P25.LDU1, P25.LDU2 -> {
                // LDUs follow back to back: the next one is read where it is due, with this one's timing and levels,
                // should its sync be lost in the noise (the search asks 0.88 of it); the search, finding it, comes first.
                ldu(f.first, dl, duid, nac)
                sync.schedule(0, f.first + lduSamples, P25.LDU_LEN, f.a, f.b, P25.SYNC)
            }
            P25.TDU, P25.TDULC -> if (lastLc != null || callHold > 0) { val was = lastLc != null; endCall(); if (was) onEvent(P25Event.End(nac)) }
        }
    }

    /**
     * An LDU read where it was due: taken when its sync field still looks like the sync (as DMR's flywheel asks) and
     * its NID passes, at most [FLYWHEEL_MAX] in a row.
     */
    private fun due(f: FourFskSync.Frame) {
        if (++flywheel > FLYWHEEL_MAX) return
        val t = P25.SYNC
        val tm = t.average()
        var sm = 0.0
        for (k in 0 until 24) sm += f.symbols[k]
        sm /= 24
        var sxt = 0.0; var sxx = 0.0; var stt = 0.0
        for (k in 0 until 24) { val x = f.symbols[k] - sm; val y = t[k] - tm; sxt += x * y; sxx += x * x; stt += y * y }
        if (sxx <= 0 || sxt / kotlin.math.sqrt(sxx * stt) < FLYWHEEL_RHO) return
        frame(f)
    }

    private fun ldu(at: Double, dl: FloatArray, duid: Int, nac: Int) {
        // A call whose TDU was lost (the signal faded): after a longer silence than an LDU gap the call is over, so a
        // new call on the same talkgroup with the same link control gets a fresh decoder, encryption check and
        // hold-back, and is shown, rather than taking on the old call's state (issue #40).
        if (!lastAt.isNaN() && at - lastAt > (MAX_MISSED + 1.5) * lduSamples) {
            val was = lastLc != null
            endCall()
            if (was) onEvent(P25Event.End(nac))
        }
        if (callHold > 0 && !lastAt.isNaN()) {
            // Whole LDUs the sync search missed in the call: their 180 ms filled by the decoder's repeat, which fades
            // out after four frames, so the sound keeps its time and does not chop (issue #40).
            val d = (at - lastAt) / lduSamples
            val k = Math.round(d).toInt()
            if (k - 1 in 1..MAX_MISSED && kotlin.math.abs(d - k) <= 0.1) {
                if (voiced && !encrypted) repeat(9 * (k - 1)) { val pcm = FloatArray(160); imbe.conceal(pcm); voice(pcm) }
                callHold = (callHold - (k - 1)).coerceAtLeast(0)
            }
        }
        lastAt = at
        if (duid == P25.LDU1) {
            val sb = P25.lduSoft(dl, 56)
            var lc = P25.lcOfSoft(sb)
            if (lc == null && lcSumOn) {
                for (i in 0 until 240) lcSum[i] = LC_DECAY * lcSum[i] + sb[i]
                lc = P25.lcOfSoft(lcSum)
            } else { sb.copyInto(lcSum); lcSumOn = true }
            if (lc != null) {
                val was = lastLc
                if (callHold == 0 || was == null || lc.lco != was.lco || lc.src != was.src || lc.dst != was.dst) newCall(at)
                callHold = HOLD
                lcEncrypted = lc.encrypted
                if (lc != was) { lastLc = lc; onEvent(P25Event.Call(nac, lc, encrypted)) }
            } else if (callHold > 0) callHold--
            // Voice held for an LDU2 that was lost: no longer waited for.
            if (callHold > 0 && pending.isNotEmpty()) esKnown = true
        } else {
            val es = P25.ldu2Es(dl, 56)
            if (es != null) {
                val before = encrypted
                esEncrypted = es.encrypted; esAt = at
                if (callHold > 0) {
                    callHold = HOLD
                    esKnown = true
                    // Encrypted though the link control did not say so: the call shown as such.
                    lastLc?.let { if (encrypted != before) onEvent(P25Event.Call(nac, it, encrypted)) }
                }
            } else if (callHold > 0) {
                callHold--
                // Its encryption sync unreadable: the link control's word is taken.
                esKnown = true
            }
        }
        // Voice only in a call named by its link control, and never an encrypted one: its frames decode as noise.
        if (callHold == 0 || lastLc == null || encrypted) { pending.clear(); return }
        flush()
        for (v in 0 until 9) {
            P25.lduVoice(dl, 56, v, vb)
            val pcm = FloatArray(160)
            try { imbe.decode(vb, 0, pcm); voiced = true } catch (e: Exception) { pcm.fill(0f); imbe = ImbeDecoder() }
            voice(pcm)
        }
    }

    companion object {
        /** LDUs (180 ms each) a call is held without a good link control or encryption sync. */
        private const val HOLD = 3
        /** LDUs in a row the sync search may miss in a call and still have their voice filled in (360 ms). */
        private const val MAX_MISSED = 2
        /** LDUs (180 ms each) read in a row where they were due, without their sync found by the search. */
        private const val FLYWHEEL_MAX = 3
        /** How alike the sync field must still be, at the time it is due (the search asks 0.88 anywhere). */
        private const val FLYWHEEL_RHO = 0.55
        /** How much of the earlier LDU1s' soft link control is kept when the next one's is added. */
        private const val LC_DECAY = 0.7f
    }
}
