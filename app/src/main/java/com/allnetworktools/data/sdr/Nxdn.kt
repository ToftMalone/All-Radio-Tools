package com.allnetworktools.data.sdr

import kotlin.math.abs

/**
 * NXDN (Kenwood NEXEDGE, Icom IDAS), TS 1-A / 1-D: four-level FSK frames of 192 symbols, NXDN48 at 2400 symbol/s
 * (6.25 kHz) and NXDN96 at 4800 (12.5 kHz). A frame is the 10-symbol sync word, then 182 symbols scrambled by PN9:
 * the LICH (channel type, option, direction, parity), then the channels: SACCH, FACCH1 or CAC, K=5 convolutional
 * code punctured and interleaved, with a CRC; or four AMBE+2 voice frames of 72 bits. Ported from OnAir (GPL-3).
 */
object Nxdn {
    val FSW = intArrayOf(-3, 1, -3, 3, -3, -3, 3, 3, -1, 3)
    const val FRAME = 192
    const val PAYLOAD = 182
    const val RCCH = 0
    const val RTCH = 1
    const val FCT_SACCH_SF = 2

    // message types
    const val VCALL = 0x01
    const val VCALL_ASSGN = 0x04
    const val TX_REL = 0x08
    const val IDLE = 0x10
    const val SITE_INFO = 0x18
    const val SRV_INFO = 0x19
    const val STAT_REQ = 0x32
    const val SD_HEADER = 0x38
    const val SD_DATA = 0x39

    fun dibitToSym(d: Int) = when (d) { 1 -> 3; 0 -> 1; 2 -> -1; else -> -3 }

    fun pn9(n: Int): IntArray {
        var r = 0xE4
        return IntArray(n) {
            val o = r and 1
            val b = ((r shr 4) xor r) and 1
            r = (r shr 1) or (b shl 8)
            o
        }
    }

    data class Lich(val rfct: Int, val fct: Int, val opt: Int, val dir: Int)

    private fun lichParity(v: Int) = ((v shr 6) xor (v shr 5) xor (v shr 4) xor (v shr 3)) and 1
    fun lichEncode(l: Lich): Int {
        val v = ((l.rfct and 3) shl 5) or ((l.fct and 3) shl 3) or ((l.opt and 3) shl 1) or (l.dir and 1)
        return (v shl 1) or lichParity(v)
    }
    fun lichDecode(x: Int): Lich? {
        val v = x shr 1
        if (lichParity(v) != (x and 1)) return null
        return Lich((v shr 5) and 3, (v shr 3) and 3, (v shr 1) and 3, v and 1)
    }

    enum class Ch(val info: Int, val crc: Int, val rows: Int, val cols: Int, val punct: IntArray) {
        Sacch(26, 6, 12, 5, intArrayOf(1, 1, 1, 1, 1, 0, 1, 1, 1, 1, 1, 0)),
        Facch1(80, 12, 16, 9, intArrayOf(1, 0, 1, 1)),
        Cac(155, 16, 12, 25, intArrayOf(1, 1, 1, 0, 1, 1, 1, 1, 1, 1, 1, 0, 1, 1));

        val air get() = rows * cols
    }

    private fun crcGen(b: IntArray, from: Int, n: Int, w: Int, poly: Int, init: Int): Int {
        val mask = (1 shl w) - 1
        var c = init and mask
        for (i in from until from + n) {
            val a = (b[i] and 1) xor (c shr (w - 1))
            c = (c shl 1) and mask
            if (a != 0) c = c xor poly
        }
        return c
    }

    private fun crcOf(c: Ch, b: IntArray, n: Int) = when (c) {
        Ch.Sacch -> crcGen(b, 0, n, 6, 0x27, 0x3F)
        Ch.Facch1 -> crcGen(b, 0, n, 12, 0x80F, 0xFFF)
        Ch.Cac -> crcGen(b, 0, n, 16, 0x1021, 0xFFFF)
    }

    private fun perm(c: Ch, k: Int) = k / c.cols + c.rows * (k % c.cols)

    fun encode(c: Ch, info: IntArray): IntArray {
        val n = c.info + c.crc + 4
        val u = IntArray(n)
        for (i in 0 until c.info) u[i] = info[i] and 1
        val r = crcOf(c, u, c.info)
        for (i in 0 until c.crc) u[c.info + i] = (r shr (c.crc - 1 - i)) and 1
        val cod = IntArray(2 * n)
        var s = 0
        for (i in 0 until n) {
            val b = u[i]
            cod[2 * i] = b xor ((s shr 2) and 1) xor ((s shr 3) and 1)
            cod[2 * i + 1] = b xor (s and 1) xor ((s shr 1) and 1) xor ((s shr 3) and 1)
            s = ((s shl 1) or b) and 15
        }
        val pun = IntArray(c.air); var j = 0
        for (i in 0 until 2 * n) if (c.punct[i % c.punct.size] != 0) pun[j++] = cod[i]
        return IntArray(c.air) { pun[perm(c, it)] }
    }

    /** Soft values (positive = 1) at [from], [Ch.air] of them → the information bits, or null when the CRC fails. */
    fun decode(c: Ch, soft: FloatArray, from: Int): IntArray? {
        val n = c.info + c.crc + 4
        val pun = FloatArray(c.air)
        for (k in 0 until c.air) pun[perm(c, k)] = soft[from + k]
        val cod = FloatArray(2 * n); var j = 0
        for (i in 0 until 2 * n) if (c.punct[i % c.punct.size] != 0) cod[i] = pun[j++]
        var pm = FloatArray(16) { if (it == 0) 0f else -1e9f }
        var nm = FloatArray(16)
        val dec = IntArray(n)
        for (i in 0 until n) {
            val a = cod[2 * i]; val b = cod[2 * i + 1]
            var d = 0
            for (ns in 0 until 16) {
                val bit = ns and 1
                var best = -2e9f; var bp = 0
                for (hi in 0..1) {
                    val s = (ns shr 1) or (hi shl 3)
                    val g1 = bit xor ((s shr 2) and 1) xor ((s shr 3) and 1)
                    val g2 = bit xor (s and 1) xor ((s shr 1) and 1) xor ((s shr 3) and 1)
                    val m = pm[s] + (if (g1 != 0) a else -a) + (if (g2 != 0) b else -b)
                    if (m > best) { best = m; bp = hi }
                }
                nm[ns] = best
                if (bp != 0) d = d or (1 shl ns)
            }
            dec[i] = d
            val t = pm; pm = nm; nm = t
        }
        val u = IntArray(n)
        var s = 0
        for (i in n - 1 downTo 0) {
            u[i] = s and 1
            s = (s shr 1) or (((dec[i] shr s) and 1) shl 3)
        }
        var r = 0
        for (i in 0 until c.crc) r = (r shl 1) or u[c.info + i]
        if (r != crcOf(c, u, c.info)) return null
        return u.copyOf(c.info)
    }

    /** A layer 3 message; fields the type does not use keep their defaults. */
    data class Msg(
        val type: Int, val callType: Int = 1, val option: Int = 0, val src: Int = 0, val dst: Int = 0,
        val cipher: Int = 0, val keyId: Int = 0, val status: Int = 0, val block: Int = 0, val blocks: Int = 0,
        val text: String = "", val location: Int = 0, val service: Int = 0, val channel: Int = 0,
    ) {
        val group get() = callType == 0 || callType == 1
        val emergency get() = option and 0x80 != 0
    }

    private class W(val b: IntArray) {
        var n = 0
        fun put(v: Int, w: Int) { for (i in w - 1 downTo 0) { if (n < b.size) b[n] = (v shr i) and 1; n++ } }
    }

    fun build(m: Msg, size: Int): IntArray {
        val w = W(IntArray(size))
        w.put(m.type and 0x3F, 8)
        when (m.type) {
            VCALL, TX_REL -> { w.put(m.option, 8); w.put(m.callType, 3); w.put(0, 5); w.put(m.src, 16); w.put(m.dst, 16); w.put(m.cipher, 2); w.put(m.keyId, 6) }
            VCALL_ASSGN -> { w.put(m.callType, 3); w.put(m.option, 5); w.put(m.src, 16); w.put(m.dst, 16); w.put(m.channel and 0x3FF, 10) }
            STAT_REQ -> { w.put(m.callType, 3); w.put(m.option, 5); w.put(m.src, 16); w.put(m.dst, 16); w.put(m.status, 8) }
            SD_HEADER -> { w.put(m.callType, 3); w.put(m.option, 5); w.put(m.src, 16); w.put(m.dst, 16); w.put(m.blocks, 8) }
            SD_DATA -> { w.put(m.block, 8); for (i in 0 until 8) w.put(m.text.getOrNull(i)?.code ?: 0, 8) }
            SITE_INFO -> { w.put(m.location, 24); w.put(m.channel, 16); w.put(m.service, 16) }
            SRV_INFO -> { w.put(m.location, 24); w.put(m.service, 16) }
        }
        return w.b
    }

    fun parse(b: IntArray, from: Int, n: Int): Msg? {
        var p = from
        fun get(w: Int): Int { var v = 0; repeat(w) { v = (v shl 1) or (if (p < from + n) b[p] and 1 else 0); p++ }; return v }
        val type = get(8) and 0x3F
        fun need(k: Int) = n >= k
        return when (type) {
            VCALL, TX_REL -> if (!need(64)) null else {
                val opt = get(8); val ct = get(3); get(5)
                Msg(type, ct, opt, get(16), get(16), get(2), get(6))
            }
            VCALL_ASSGN -> if (!need(58)) null else { val ct = get(3); val o = get(5); Msg(type, ct, o, get(16), get(16), channel = get(10)) }
            STAT_REQ -> if (!need(56)) null else { val ct = get(3); val o = get(5); val s = get(16); val d = get(16); Msg(type, ct, o, s, d, status = get(8)) }
            SD_HEADER -> if (!need(56)) null else { val ct = get(3); val o = get(5); val s = get(16); val d = get(16); Msg(type, ct, o, s, d, blocks = get(8)) }
            SD_DATA -> if (!need(80)) null else {
                val blk = get(8)
                val t = StringBuilder()
                repeat(8) { val c = get(8); if (c != 0) t.append(if (c in 32..126) c.toChar() else '.') }
                Msg(type, block = blk, text = t.toString())
            }
            SITE_INFO -> if (!need(64)) null else { val l = get(24); val c = get(16); Msg(type, location = l, channel = c, service = get(16)) }
            SRV_INFO -> if (!need(48)) null else { val l = get(24); Msg(type, location = l, service = get(16)) }
            else -> Msg(type)
        }
    }

    // ---- test signal

    /** The 192 symbols of one frame: [payload] is the bits after the LICH (348 or fewer). */
    fun frame(l: Lich, payload: IntArray): IntArray {
        val s = IntArray(PAYLOAD)
        val lv = lichEncode(l)
        for (i in 0 until 8) s[i] = if ((lv shr (7 - i)) and 1 != 0) -3 else 3
        val p = payload.copyOf(348)
        for (k in 0 until 174) s[8 + k] = dibitToSym((p[2 * k] shl 1) or p[2 * k + 1])
        val pn = pn9(PAYLOAD)
        return FSW + IntArray(PAYLOAD) { if (pn[it] != 0) -s[it] else s[it] }
    }

    fun sacchInfo(structure: Int, ran: Int, msg18: IntArray?, from: Int = 0): IntArray {
        val info = IntArray(26)
        info[0] = (structure shr 1) and 1; info[1] = structure and 1
        for (i in 0 until 6) info[2 + i] = (ran shr (5 - i)) and 1
        if (msg18 != null) for (i in 0 until 18) info[8 + i] = msg18[from + i]
        return info
    }

    /** A voice call as the symbols of its frames: a FACCH1 header, superframes of four voice frames each, the release. */
    fun callSymbols(m: Msg, ran: Int, superframes: Int, voice: (Int) -> IntArray): IntArray {
        val out = ArrayList<Int>()
        repeat(24) { out += if (it % 2 == 1) -3 else 3 }
        fun facchFrame(a: Msg) {
            val p = encode(Ch.Sacch, sacchInfo(0, ran, null)) + encode(Ch.Facch1, build(a, 80)) + encode(Ch.Facch1, build(a, 80))
            out += frame(Lich(RTCH, 0, 0, 1), p).toList()
        }
        facchFrame(m)
        val sf = build(m, 72)
        var vfn = 0
        repeat(superframes * 4) { f ->
            var p = encode(Ch.Sacch, sacchInfo(3 - f % 4, ran, sf, 18 * (f % 4)))
            repeat(4) { p += voice(vfn++) }
            out += frame(Lich(RTCH, FCT_SACCH_SF, 3, 1), p).toList()
        }
        facchFrame(m.copy(type = TX_REL))
        return out.toIntArray()
    }
}

/** What an NXDN reader heard. */
sealed class NxdnEvent {
    class Message(val msg: Nxdn.Msg, val ran: Int, val rate: Int) : NxdnEvent()
    /** 20 ms of voice, 160 samples at 8 kHz. */
    class Voice(val pcm: FloatArray) : NxdnEvent()
}

/**
 * NXDN from an FM discriminator (Hz) at [rate]: both NXDN48 and NXDN96 sync searches run, so the rate needs no
 * setting. Each frame found is descrambled, its LICH read, its channels Viterbi-decoded with their CRCs; the
 * superframe SACCH gives a call joined late; voice frames go through AMBE+2 while a call holds.
 * [onCarrierOffset] gets the carrier's offset (Hz, the middle of the four levels) measured on each sync of a frame
 * with a good CRC, for a receiver's AFC.
 */
class NxdnReader(
    rate: Double = 50_000.0,
    private val onCarrierOffset: ((Double) -> Unit)? = null,
    private val onEvent: (NxdnEvent) -> Unit,
) {
    private val searches = listOf(2400.0, 4800.0).map { sr ->
        FourFskSync(rate, sr, listOf(Nxdn.FSW), 0, intArrayOf(Nxdn.PAYLOAD), threshold = 0.9f) { frame(it, sr.toInt()) }
    }
    private var ambe = AmbeDecoder()
    private val sf = Array(4) { IntArray(18) }
    /** Where each superframe part was read (samples), NaN when none is held, and the RAN it came with. */
    private val sfAt = DoubleArray(4) { Double.NaN }
    private val sfRan = IntArray(4)
    /** Frames left in which voice is played after the last good SACCH or call header. */
    private var callHold = 0
    private var encrypted = false
    /** The call being heard (source, destination), -1 before its VCALL is read. */
    private var callSrc = -1
    private var callDst = -1
    /** Voice has been decoded in this call: a lost voice slot is then filled rather than left silent. */
    private var voiced = false
    /** Where the last traffic frame started (samples) and its symbol rate, to see frames the sync search missed. */
    private var lastAt = Double.NaN
    private var lastRate = 0
    /**
     * Voice slots (20 ms) of air time in the call not yet given sound. NXDN48 frames last 80 ms, four slots; NXDN96
     * frames 40 ms, two, though a voice frame carries four voice frames there too and the next frame none. Lost or stolen
     * slots are filled only while sound lags the air, so NXDN96 is not played at twice its speed (issue #40).
     */
    private var owed = 0
    @Volatile var frames = 0; private set
    @Volatile var goodFrames = 0; private set

    fun push(hz: Float) { for (s in searches) s.push(hz) }

    /**
     * Issue #40: the AMBE+2 gain is coded against the previous frame's, so a decoder made anew starts from silence and
     * takes some 160 ms to come back up. Made anew only for a new call: none was holding, or another radio or
     * destination; not for the VCALL a FACCH1 steals voice for during the call, which made the sound pulse at 3 to 6 Hz.
     */
    private fun callSeen(src: Int, dst: Int) {
        if (callHold == 0 || (callSrc >= 0 && (src != callSrc || dst != callDst))) newCall()
        callSrc = src; callDst = dst
    }

    private fun newCall() {
        sfAt.fill(Double.NaN)
        ambe = AmbeDecoder()
        voiced = false
        callSrc = -1; callDst = -1
        owed = 0
        tentAt = Double.NaN
        held.clear()
    }

    /**
     * A call joined late opens on a SACCH, whose CRC has six bits: one in 64 frames of noise, analogue speech or other
     * 4FSK whose sync and LICH turned up by chance passed it, and opened eight frames of noise played as voice (issue
     * #40, sounds with no voice on the air). Such a SACCH is held as a call that may be ([tentAt], its RAN and rate):
     * its voice decoded and kept back, played once a second SACCH of the same RAN comes on its frame clock within two
     * frames, dropped otherwise. A call named by its FACCH1 (CRC of 12 bits) opens at once, as before.
     */
    private var tentAt = Double.NaN
    private var tentRan = -1
    private var tentRate = 0
    private val held = ArrayList<FloatArray>()

    /** Frames from the held SACCH to one at [at], when on its frame clock (0 for itself), else -1. */
    private fun tentStep(at: Double, frameLen: Double, symRate: Int): Int {
        if (tentAt.isNaN() || symRate != tentRate) return -1
        val d = (at - tentAt) / frameLen
        val k = Math.round(d).toInt()
        return if (k in 0..TENT_FRAMES && abs(d - k) <= 0.1) k else -1
    }

    private fun voiceOut(pcm: FloatArray) { if (callHold > 0) onEvent(NxdnEvent.Voice(pcm)) else held += pcm }

    /**
     * Up to [n] voice frames that did not come during a call, as far as the sound lags the air: the decoder's repeat, so
     * the sound does not chop (issue #40).
     */
    private fun conceal(n: Int) {
        if (callHold <= 0 || encrypted || !voiced) { owed = 0; return }
        repeat(minOf(n, owed)) {
            val pcm = FloatArray(160)
            ambe.conceal(pcm)
            onEvent(NxdnEvent.Voice(pcm))
            owed--
        }
    }

    private fun frame(f: FourFskSync.Frame, symRate: Int) {
        frames++
        val good0 = goodFrames
        val pn = Nxdn.pn9(Nxdn.PAYLOAD)
        val s = FloatArray(Nxdn.PAYLOAD) { val x = f.symbols[Nxdn.FSW.size + it]; if (pn[it] != 0) -x else x }
        var lb = 0
        for (k in 0 until 8) lb = (lb shl 1) or (if (s[k] < 0) 1 else 0)
        var l = Nxdn.lichDecode(lb)
        if (l == null) {
            var wk = 0
            for (k in 1 until 8) if (abs(s[k]) < abs(s[wk])) wk = k
            if (abs(s[wk]) < 1f) l = Nxdn.lichDecode(lb xor (0x80 shr wk))
        }
        if (l == null) return
        val sb = FloatArray(348)
        for (k in 0 until 174) {
            val x = s[8 + k]
            sb[2 * k] = (-x).coerceIn(-3f, 3f)
            sb[2 * k + 1] = (abs(x) - 2f).coerceIn(-1f, 1f) * 2f
        }
        if (l.rfct == Nxdn.RCCH) {
            val info = Nxdn.decode(Nxdn.Ch.Cac, sb, 0) ?: return
            goodFrames++
            onCarrierOffset?.invoke(f.b)
            Nxdn.parse(info, 8, 147)?.let { onEvent(NxdnEvent.Message(it, ran(info), symRate)) }
            return
        }
        val sacch = Nxdn.decode(Nxdn.Ch.Sacch, sb, 0)
        val frameLen0 = Nxdn.FRAME * searches[if (symRate == 2400) 0 else 1].samplesPerSymbol
        // The call that may be, not confirmed in time: its voice dropped.
        val step = tentStep(f.first, frameLen0, symRate)
        if (!tentAt.isNaN() && step < 0 && f.first - tentAt > (TENT_FRAMES + 0.5) * frameLen0) { tentAt = Double.NaN; held.clear() }
        // In a call frames follow each other every 192 symbols, at one rate. One found off that step, or at the other
        // rate, is the sync pattern turning up by chance in the voice bits; with a LICH that passes its single parity
        // bit half the time, it played frames of noise into the call. Kept only if its SACCH passes its CRC too.
        if (callHold > 0 && symRate != lastRate && lastRate != 0 && sacch == null) return
        val slots = if (symRate == 2400) 4 else 2
        val frameLen = Nxdn.FRAME * searches[if (symRate == 2400) 0 else 1].samplesPerSymbol
        if (callHold > 0 && symRate == lastRate && !lastAt.isNaN()) {
            val d = (f.first - lastAt) / frameLen
            val k = Math.round(d).toInt()
            val maxMissed = MAX_MISSED * 4 / slots
            if (k <= maxMissed + 1 && (k == 0 || abs(d - k) > 0.1) && sacch == null) return
            // Whole frames the sync search missed in the call: their air time filled in.
            if (k - 1 in 1..maxMissed && abs(d - k) <= 0.1) { owed += slots * (k - 1); conceal(owed); callHold = (callHold - (k - 1)).coerceAtLeast(0) }
        }
        lastAt = f.first; lastRate = symRate
        owed += slots
        if (sacch != null) {
            goodFrames++
            if (l.fct == Nxdn.FCT_SACCH_SF) {
                // A call joined late, or after its header was lost: a decoder of its own, once a second SACCH shows
                // it is one (see [tentAt]).
                if (callHold == 0) {
                    if (step > 0 && ran(sacch) == tentRan) {
                        tentAt = Double.NaN
                        callHold = 8
                        for (pcm in held) onEvent(NxdnEvent.Voice(pcm))
                        held.clear()
                    } else {
                        // The parts of the call's message held are kept: they are timed and checked against the RAN.
                        val parts = sfAt.copyOf()
                        newCall()
                        parts.copyInto(sfAt)
                        tentAt = f.first; tentRan = ran(sacch); tentRate = symRate
                    }
                } else callHold = 8
                // The four parts of the call's message, each with its own CRC. They were taken from one superframe
                // only, so a weak call needed four good SACCHs in a row to be named; the message stays the same through
                // the call, so the parts of the last two superframes (same RAN, same call) are put together.
                val part = 3 - ((sacch[0] shl 1) or sacch[1])
                val r = ran(sacch)
                // No part for longer than the search may miss frames within a call: a break in the traffic, and the
                // parts held may be another call's (one that ended with its release lost), not to be put together with
                // this one's. Timed from the parts, not from the frames found, as the sync turns up by chance in the
                // noise between two calls.
                val newest = sfAt.filter { !it.isNaN() }.maxOrNull()
                if (newest != null && f.first - newest > (MAX_MISSED * 4 / slots + 1.5) * frameLen) sfAt.fill(Double.NaN)
                System.arraycopy(sacch, 8, sf[part], 0, 18); sfAt[part] = f.first; sfRan[part] = r
                val fresh = (0 until 4).all { q -> !sfAt[q].isNaN() && f.first - sfAt[q] < 8.5 * frameLen && sfRan[q] == r }
                if (part == 3 && fresh) {
                    val mb = IntArray(72)
                    for (q in 0 until 4) System.arraycopy(sf[q], 0, mb, 18 * q, 18)
                    Nxdn.parse(mb, 0, 72)?.let { m ->
                        if (m.type == Nxdn.VCALL) {
                            // The SACCH that opened the call that may be completed its message: four parts, each with
                            // its CRC and the same RAN, confirm it. Its voice held is played and this frame's decoded,
                            // rather than the call made anew (and its voice lost) by [callSeen].
                            if (callHold == 0 && !tentAt.isNaN()) {
                                tentAt = Double.NaN
                                callHold = 8
                                for (pcm in held) onEvent(NxdnEvent.Voice(pcm))
                                held.clear()
                            }
                            callSeen(m.src, m.dst); encrypted = m.cipher != 0
                        }
                        onEvent(NxdnEvent.Message(m, r, symRate))
                    }
                    sfAt.fill(Double.NaN)
                }
            }
        }
        // FACCH2, UDCH (function 1) and the SACCH-only frame of a traffic channel (function 3) hold neither voice nor
        // FACCH1: their bits were played as voice frames. Type-D (IDAS) codes its voice frames under function 3.
        val vch = l.fct != 1 && (l.fct != 3 || l.rfct == 3)
        for (h in 0..1) {
            if (!vch) break
            val at = 60 + 144 * h
            val facch = l.opt == 0 || (l.opt == 1 && h == 0) || (l.opt == 2 && h == 1)
            if (facch) {
                val m = Nxdn.decode(Nxdn.Ch.Facch1, sb, at)?.let { fi -> goodFrames++; Nxdn.parse(fi, 0, 80) }
                when (m?.type) {
                    Nxdn.VCALL -> { callSeen(m.src, m.dst); callHold = 8; encrypted = m.cipher != 0 }
                    Nxdn.TX_REL -> { callHold = 0; newCall() }
                }
                if (m != null) onEvent(NxdnEvent.Message(m, sacch?.let(::ran) ?: -1, symRate))
                // The two voice frames this half held during the call, taken by signalling (or lost): filled in, but for
                // the voice frames still to come in this frame.
                conceal(minOf(2, owed - (if (h == 0 && l.opt == 1) 2 else 0)))
            } else if ((callHold > 0 || tentStep(f.first, frameLen0, symRate) >= 0) && !encrypted) {
                for (vf in 0..1) {
                    val vb = IntArray(72) { if (sb[at + 72 * vf + it] > 0) 1 else 0 }
                    val pcm = FloatArray(160)
                    try { ambe.decode(vb, 0, pcm); voiced = true } catch (e: Exception) { pcm.fill(0f); ambe = AmbeDecoder() }
                    voiceOut(pcm)
                    owed--
                }
            }
        }
        // An NXDN96 frame without voice after one that held 80 ms of it, or a missed voice frame there: what is still owed.
        conceal(owed)
        owed = owed.coerceAtLeast(-4)
        if (sacch == null && callHold > 0) callHold--
        if (goodFrames > good0) onCarrierOffset?.invoke(f.b)
    }

    private fun ran(info: IntArray): Int { var r = 0; for (i in 2 until 8) r = (r shl 1) or info[i]; return r }

    companion object {
        /** The deviation of the outer symbol (±3), Hz. */
        fun outerHz(symRate: Int) = if (symRate == 2400) 1050.0 else 2400.0
        /** NXDN48 frames in a row the sync search may miss in a call and still have their voice filled in (240 ms). */
        private const val MAX_MISSED = 3
        /** Frames after a SACCH that may not be a call within which a second one confirms it. */
        private const val TENT_FRAMES = 2
    }
}
