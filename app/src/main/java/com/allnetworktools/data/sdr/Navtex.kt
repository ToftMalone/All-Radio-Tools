package com.allnetworktools.data.sdr

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/** A NAVTEX message: its header (station, subject, number) and text; [complete] once its NNNN came. */
data class NavtexMessage(val timeMs: Long, val station: Char, val subject: Char, val number: String, val text: String, val complete: Boolean, val errors: Int) {
    val id: String get() = "$station$subject$number"
}

/**
 * NAVTEX / SITOR-B (ITU-R M.476, M.625, M.540): 100 Bd FSK, 170 Hz shift, CCIR 476 code (7 bits with four marks),
 * every character sent twice, the retransmission 5 places later (time diversity); messages framed by ZCZC and NNNN.
 * Ported from OnAir (GPL-3.0-or-later, Copyright (C) 2026 Kristijonas Adomaitis and OnAir contributors), whose code
 * table comes from fldigi.
 */
object Navtex {
    const val ALPHA = 0x0F
    const val BETA = 0x33
    const val REP = 0x66
    const val LTRS = 0x5A
    const val FIGS = 0x36
    const val SPARE = 0x6A
    const val SPACE = 0x5C
    const val CR = 0x78
    const val LF = 0x6C

    private val rows = arrayOf(
        intArrayOf(0x17, 'J'.code, 0), intArrayOf(0x1B, 'F'.code, '!'.code), intArrayOf(0x1D, 'C'.code, ':'.code), intArrayOf(0x1E, 'K'.code, '('.code),
        intArrayOf(0x27, 'W'.code, '2'.code), intArrayOf(0x2B, 'Y'.code, '6'.code), intArrayOf(0x2D, 'P'.code, '0'.code), intArrayOf(0x2E, 'Q'.code, '1'.code),
        intArrayOf(0x35, 'G'.code, '&'.code), intArrayOf(0x39, 'M'.code, '.'.code), intArrayOf(0x3A, 'X'.code, '/'.code), intArrayOf(0x3C, 'V'.code, '='.code),
        intArrayOf(0x47, 'A'.code, '-'.code), intArrayOf(0x4B, 'S'.code, '\''.code), intArrayOf(0x4D, 'I'.code, '8'.code), intArrayOf(0x4E, 'U'.code, '7'.code),
        intArrayOf(0x53, 'D'.code, '$'.code), intArrayOf(0x55, 'R'.code, '4'.code), intArrayOf(0x56, 'E'.code, '3'.code), intArrayOf(0x59, 'N'.code, ','.code),
        intArrayOf(0x5C, ' '.code, ' '.code), intArrayOf(0x63, 'Z'.code, '+'.code), intArrayOf(0x65, 'L'.code, ')'.code), intArrayOf(0x69, 'H'.code, '#'.code),
        intArrayOf(0x6C, '\n'.code, '\n'.code), intArrayOf(0x71, 'O'.code, '9'.code), intArrayOf(0x72, 'B'.code, '?'.code), intArrayOf(0x74, 'T'.code, '5'.code),
        intArrayOf(0x78, '\r'.code, '\r'.code),
    )
    private val ltr = IntArray(128).also { t -> rows.forEach { t[it[0]] = it[1] } }
    private val fig = IntArray(128).also { t -> rows.forEach { t[it[0]] = it[2] } }

    fun valid(code: Int) = code in 0..127 && Integer.bitCount(code) == 4
    fun isControl(c: Int) = c == ALPHA || c == BETA || c == REP || c == LTRS || c == FIGS || c == SPARE
    fun char(code: Int, figs: Boolean): Char? = (if (figs) fig else ltr)[code and 0x7F].takeIf { it != 0 }?.toChar()

    /** The subjects (B2 of the header). */
    fun subject(b2: Char): Int = when (b2) {
        'A', 'L' -> 0; 'B' -> 1; 'C' -> 2; 'D' -> 3; 'E' -> 4; 'F' -> 5; 'G', 'H', 'J', 'K' -> 6; 'Z' -> 7; else -> 8
    }

    /** Text to code words, with the shifts (for the tests). */
    fun encode(text: String): List<Int> {
        val out = ArrayList<Int>()
        var figs = false
        out += LTRS
        for (c0 in text.uppercase()) {
            when {
                c0 == '\n' -> { out += CR; out += LF; out += if (figs) FIGS else LTRS }
                c0 == ' ' -> out += SPACE
                c0 in 'A'..'Z' -> { if (figs) { out += LTRS; figs = false }; rows.first { it[1] == c0.code }.let { out += it[0] } }
                else -> rows.firstOrNull { it[2] == c0.code && it[2] != 0 }?.let { r -> if (!figs) { out += FIGS; figs = true }; out += r[0] }
            }
        }
        return out
    }

    /** FEC mode B on the air: DX at even places, its retransmission 5 places later (for the tests). Phasing first. */
    fun slots(dx: List<Int>, phasing: Int = 20): IntArray {
        val tok = List(phasing) { -1 } + dx
        val n = tok.size + 2
        return IntArray(2 * n) { i ->
            val j = i / 2
            if (i % 2 == 0) (if (j < tok.size && tok[j] >= 0) tok[j] else BETA) else (if (j >= 2 && tok[j - 2] >= 0) tok[j - 2] else ALPHA)
        }
    }

    /** Code words to bits, least significant first (for the tests). */
    fun bits(codes: IntArray): IntArray = IntArray(codes.size * 7) { (codes[it / 7] shr (it % 7)) and 1 }
}

/**
 * The SITOR-B decoder, from soft bits (positive: the B state). Finds the character boundary (a 7-bit phase where words
 * keep four marks, and the idle signals or repetitions agree), the DX/RX parity (a word equal to the one 5 places
 * before), combines both copies with soft decisions, and frames messages. After OnAir's NavtexDecoder.
 */
class NavtexDecoder(private val invert: Boolean = false, private val clock: () -> Long = System::currentTimeMillis, private val onChar: (Char, Boolean) -> Unit = { _, _ -> }, private val onMessage: (NavtexMessage) -> Unit) {
    private class Slot(val code: Int, val valid: Boolean, val bit: IntArray, val conf: FloatArray)

    private val reg = IntArray(7)
    private val regConf = FloatArray(7)
    private var bitCount = 0L
    private val validRun = IntArray(7)
    private val hcode = Array(7) { IntArray(32) }
    private val hvalid = Array(7) { BooleanArray(32) }
    private val hpos = IntArray(7)
    var locked = false; private set

    /**
     * Locked and reading good characters: at most 2 of the last 8 slots invalid. Once a message ends, noise breaks this
     * within some 0.3 s, long before the lock itself drops, so the tones' AFC does not learn from noise.
     */
    val tracking: Boolean get() = locked && Integer.bitCount(recentMask and 0xFF) <= 2
    private var lockPhase = 0
    private val slots = ArrayList<Slot>()
    private var slotBase = 0L
    private var slotNext = 0L
    private var recentMask = 0
    private val evid = IntArray(2)
    private var parity = -1
    private var nextDx = 0L
    private var figs = false
    private var sinceChar = 0L
    var validChars = 0L; private set
    var badChars = 0L; private set

    private var mstate = 0
    private val tail = StringBuilder()
    private val hdr = StringBuilder()
    private val body = StringBuilder()
    private var errors = 0
    private var startMs = 0L

    fun pushBit(soft: Float) {
        var bit = if (soft > 0) 1 else 0
        if (invert) bit = bit xor 1
        val conf = abs(soft).coerceAtMost(1f)
        for (i in 0 until 6) { reg[i] = reg[i + 1]; regConf[i] = regConf[i + 1] }
        reg[6] = bit; regConf[6] = conf
        bitCount++
        val ph = (bitCount % 7).toInt()
        var code = 0
        for (i in 0 until 7) code = code or (reg[i] shl i)
        val valid = bitCount >= 7 && Integer.bitCount(code) == 4
        validRun[ph] = if (valid) validRun[ph] + 1 else 0
        hcode[ph][hpos[ph] and 31] = code; hvalid[ph][hpos[ph] and 31] = valid; hpos[ph]++
        if (!locked) {
            if (++sinceChar > 1500) { sinceChar = 0; flush() }
            if (phaseGood(ph)) {
                locked = true; lockPhase = ph; slots.clear(); slotBase = 0; slotNext = 0
                recentMask = 0; evid.fill(0); parity = -1; nextDx = 0; sinceChar = 0
            }
            return
        }
        if (ph != lockPhase) return
        onSlot(Slot(code, valid, reg.copyOf(), regConf.copyOf()))
    }

    private fun at(ph: Int, back: Int): Pair<Int, Boolean> { val i = (hpos[ph] - 1 - back) and 31; return hcode[ph][i] to hvalid[ph][i] }

    private fun phaseGood(ph: Int): Boolean {
        var ctrl = 0; var nvalid = 0
        for (j in 0 until 16) { val (c, v) = at(ph, j); if (v) nvalid++; if (v && (c == Navtex.ALPHA || c == Navtex.BETA || c == Navtex.REP)) ctrl++ }
        if (hpos[ph] >= 16 && nvalid >= 14 && ctrl >= 12) return true
        if (validRun[ph] < 16) return false
        var match = 0
        for (j in 0 until 20) { val (a, va) = at(ph, j); val (b, vb) = at(ph, j + 5); if (va && vb && a == b && !Navtex.isControl(a)) match++ }
        return match >= 6
    }

    private fun onSlot(s: Slot) {
        slots += s
        slotNext++
        if (slots.size > 256) { slots.removeAt(0); slotBase++ }
        recentMask = ((recentMask shl 1) or (if (s.valid) 0 else 1)) and 0xFFFFFF
        if (s.valid) validChars++ else badChars++
        val k = slotNext - 1
        if (k >= slotBase + 5 && s.valid && !Navtex.isControl(s.code)) {
            val a = slots[(k - 5 - slotBase).toInt()]
            if (a.valid && a.code == s.code) evid[((k - 5) and 1).toInt()]++
        }
        if (parity < 0) {
            for (p in 0..1) if (evid[p] >= 3 && evid[p] >= 3 * evid[1 - p] + 1) { parity = p; nextDx = slotBase + if ((slotBase and 1).toInt() == p) 0 else 1 }
        } else if (evid[1 - parity] >= 4 && evid[parity] == 0) {
            parity = 1 - parity
            nextDx = maxOf(nextDx, slotBase)
            if ((nextDx and 1).toInt() != parity) nextDx++
        }
        if (parity >= 0) process(false)
        if (Integer.bitCount(recentMask) >= 14) {
            process(true)
            locked = false; sinceChar = 0
            validRun.fill(0); hpos.fill(0); hvalid.forEach { it.fill(false) }
        }
    }

    private fun combine(a: Slot, b: Slot?): Int? {
        if (b != null && a.valid && b.valid && a.code == b.code) return a.code
        val llr = FloatArray(7) { i -> (if (a.bit[i] == 1) 1f else -1f) * a.conf[i] + (b?.let { (if (it.bit[i] == 1) 1f else -1f) * it.conf[i] } ?: 0f) }
        if (llr.all { it == 0f }) return null
        var best = -1e9f; var bc = 0
        for (c in VALID) {
            var m = 0f
            for (i in 0 until 7) m += if ((c shr i) and 1 == 1) llr[i] else -llr[i]
            if (m > best) { best = m; bc = c }
        }
        return bc
    }

    private fun process(force: Boolean) {
        if (parity < 0) return
        while (nextDx < slotNext) {
            if (!force && nextDx + 5 + HOLD >= slotNext) break
            if (nextDx < slotBase) { nextDx += 2; continue }
            val a = slots[(nextDx - slotBase).toInt()]
            val b = if (nextDx + 5 < slotNext) slots[(nextDx + 5 - slotBase).toInt()] else null
            val code = combine(a, b)
            if (code == null) emit('*', true)
            else when {
                code == Navtex.LTRS -> figs = false
                code == Navtex.FIGS -> figs = true
                !Navtex.isControl(code) -> Navtex.char(code, figs)?.let { emit(it, !(a.valid || (b?.valid == true))) }
            }
            nextDx += 2
        }
    }

    private fun matchWord(w: String): Boolean {
        if (tail.length < 4) return false
        var ok = 0; var star = 0
        for (i in 0 until 4) { val c = tail[tail.length - 4 + i]; if (c == w[i]) ok++ else if (c == '*') star++ }
        return ok >= 3 && ok + star == 4
    }

    private fun emit(ch: Char, err: Boolean) {
        onChar(ch, err)
        if (err) errors++
        tail.append(ch); if (tail.length > 8) tail.deleteRange(0, tail.length - 8)
        if (mstate != 0 && matchWord("ZCZC")) { finish(false); mstate = 1; hdr.clear(); body.clear(); errors = 0; startMs = clock(); return }
        when (mstate) {
            0 -> if (matchWord("ZCZC")) { mstate = 1; hdr.clear(); body.clear(); errors = 0; startMs = clock() }
            1 -> {
                if (hdr.isEmpty() && (ch == ' ' || ch == '\r' || ch == '\n')) return
                if (ch == '\r' || ch == '\n' || hdr.length >= 4) { mstate = 2; if (ch != '\r' && ch != '\n') body.append(ch) } else hdr.append(ch)
            }
            2 -> {
                if (ch != '\r') body.append(ch)
                if (matchWord("NNNN")) finish(true)
                else if (body.length > 6000) finish(false)
            }
        }
    }

    private fun finish(complete: Boolean) {
        if (mstate == 0) return
        val h = hdr.toString().padEnd(4, '?')
        var text = body.toString()
        if (complete) text = text.dropLast(4)
        mstate = 0
        onMessage(NavtexMessage(startMs, h[0], h[1], h.substring(2, 4), text.trim(), complete, errors))
        hdr.clear(); body.clear()
    }

    /** The message in progress ends as cut short. */
    fun flush() { if (mstate == 2) finish(false) }

    companion object {
        private const val HOLD = 16L
        private val VALID = (0 until 128).filter { Integer.bitCount(it) == 4 }.toIntArray()
    }
}

/**
 * Bits of a two-tone FSK signal from matched filters, after fldigi and multimon-ng: the complex signal (3 kS/s, the tones
 * at ±[shiftHz]/2) correlated with each tone over the last bit, the soft bit their energies' normalised difference. Its
 * sign turns half a bit after each bit boundary, which pulls the bit clock. Unlike integrating a discriminator's output,
 * which clicks once noise rivals the signal in its bandwidth, the correlators only see the noise in a bit's bandwidth:
 * some 3 dB more sensitive on NAVTEX.
 */
internal class ToneFskBits(rate: Double, baud: Double, shiftHz: Double, private val tracking: () -> Boolean = { false }, private val onBit: (Float) -> Unit) {
    private val spb = rate / baud
    private val len = Math.round(spb).toInt()
    private val incM = 2 * PI * (shiftHz / 2) / rate
    private val afcMax = 2 * PI * AFC_MAX_HZ / rate
    private val mr = FloatArray(len); private val mi = FloatArray(len)
    private val sr = FloatArray(len); private val si = FloatArray(len)
    private var sMr = 0.0; private var sMi = 0.0; private var sSr = 0.0; private var sSi = 0.0
    private var phM = 0.0
    private var phS = 0.0
    private var n = 0L
    private var next = spb
    private var lastSign = false
    // The tones' offset (radians per sample), learned from how a tone's phase turns from one bit to the next.
    private var afc = 0.0
    private var pRe = 0.0; private var pIm = 0.0
    private var lastSoft = 0f
    private var lmr = 0.0; private var lmi = 0.0; private var lsr = 0.0; private var lsi = 0.0

    /** The tones' offset from where they were expected, Hz. */
    val offsetHz: Double get() = afc * spb * 100.0 / (2 * PI) // spb samples a bit at 100 Bd: rate = 100 spb

    fun push(re: Float, im: Float) {
        val cm = cos(phM).toFloat(); val sm = sin(phM).toFloat()
        val cs = cos(phS).toFloat(); val ss = sin(phS).toFloat()
        phM += incM + afc; if (phM > PI) phM -= 2 * PI else if (phM < -PI) phM += 2 * PI
        phS += -incM + afc; if (phS > PI) phS -= 2 * PI else if (phS < -PI) phS += 2 * PI
        val k = (n % len).toInt()
        // Each tone brought to 0 Hz: mark (+shift/2) and space (−shift/2).
        val ar = re * cm + im * sm; val ai = im * cm - re * sm
        val br = re * cs + im * ss; val bi = im * cs - re * ss
        sMr += ar - mr[k]; sMi += ai - mi[k]; mr[k] = ar; mi[k] = ai
        sSr += br - sr[k]; sSi += bi - si[k]; sr[k] = br; si[k] = bi
        if (k == len - 1) { // the sums, recomputed now and then so rounding never builds up
            sMr = 0.0; sMi = 0.0; sSr = 0.0; sSi = 0.0
            for (j in 0 until len) { sMr += mr[j]; sMi += mi[j]; sSr += sr[j]; sSi += si[j] }
        }
        val em = sMr * sMr + sMi * sMi
        val es = sSr * sSr + sSi * sSi
        val soft = ((em - es) / (em + es + 1e-20)).toFloat()
        val sign = soft > 0
        if (sign != lastSign) { // half a bit after a boundary; the bit is whole half a bit later
            val err = (n + spb / 2) - next
            next += err * 0.1
            lastSign = sign
        }
        if (n >= next) {
            onBit(soft)
            next += spb
            // Two bits on the same tone: its phase turned by 2π × offset × one bit between them (unambiguous within ±50 Hz).
            if (tracking() && (soft > 0) == (lastSoft > 0)) {
                val xr: Double; val xi: Double
                if (soft > 0) { xr = sMr * lmr + sMi * lmi; xi = sMi * lmr - sMr * lmi }
                else { xr = sSr * lsr + sSi * lsi; xi = sSi * lsr - sSr * lsi }
                pRe += (xr - pRe) * 0.05; pIm += (xi - pIm) * 0.05
                afc = (afc + 0.05 * kotlin.math.atan2(pIm, pRe) / spb).coerceIn(-afcMax, afcMax)
            }
            lastSoft = soft
            lmr = sMr; lmi = sMi; lsr = sSr; lsi = sSi
        }
        n++
    }

    private companion object {
        const val AFC_MAX_HZ = 45.0
    }
}

/**
 * NAVTEX from the radio: the HF audio front, the tones (170 Hz apart) moved from [audioHz] to 0 and narrowed to 3 kS/s,
 * bits at 100 Bd from matched filters on the two tones, and two decoders (each sense of the shift: the one that locks wins).
 */
class NavtexReceiver(private val audioHz: Double = AUDIO_HZ, private val onChar: (Char, Boolean) -> Unit = { _, _ -> }, onMessage: (NavtexMessage) -> Unit) {
    private val dec = FloatDecimator(4, (85.0 + 100.0) / HfAudioFront.RATE, 96)
    private var phase = 0.0
    private var mr = FloatArray(0); private var mi = FloatArray(0)
    private var ar = FloatArray(0); private var ai = FloatArray(0)
    private val decoders = listOf(false, true).map { inv ->
        NavtexDecoder(inv, onChar = { c, e -> if (activeIs(inv)) onChar(c, e) }, onMessage = onMessage)
    }
    private val bits = ToneFskBits(3_000.0, 100.0, 170.0, { decoders.any { it.tracking } }) { b -> decoders.forEach { it.pushBit(b) } }
    val front = HfAudioFront { r, i, n -> feed12k(r, i, n) }

    /** The decoder whose sense reads more good characters speaks. */
    private fun activeIs(inv: Boolean): Boolean {
        val a = decoders[0].validChars - decoders[0].badChars
        val b = decoders[1].validChars - decoders[1].badChars
        return if (inv) b > a else a >= b
    }

    val locked: Boolean get() = decoders.any { it.locked }

    fun feed(buf: ByteArray, len: Int) = front.feed(buf, len)

    fun feed12k(r: FloatArray, i: FloatArray, n: Int) {
        if (mr.size < n) { mr = FloatArray(n); mi = FloatArray(n); ar = FloatArray(n / 4 + 2); ai = FloatArray(n / 4 + 2) }
        val step = -2 * PI * audioHz / HfAudioFront.RATE
        for (k in 0 until n) {
            val c = cos(phase).toFloat(); val s = sin(phase).toFloat()
            mr[k] = r[k] * c - i[k] * s
            mi[k] = r[k] * s + i[k] * c
            phase += step
            if (phase < -PI) phase += 2 * PI else if (phase > PI) phase -= 2 * PI
        }
        val m = dec.process(mr, mi, n, ar, ai)
        for (j in 0 until m) bits.push(ar[j], ai[j])
    }

    fun flush() = decoders.forEach { it.flush() }

    companion object {
        /** The dial 1 kHz below the station: the tones at 915 and 1085 Hz. */
        const val AUDIO_HZ = 1_000.0
        /** International (English) and national NAVTEX, HF NAVTEX. */
        val FREQUENCIES = listOf(518_000L, 490_000L, 4_209_500L)

        /** Complex 12 kS/s of SITOR-B bits around [centreHz] (for the tests); bit 1 the higher tone. */
        fun modulate(bits: IntArray, centreHz: Double = AUDIO_HZ): Pair<FloatArray, FloatArray> {
            val spb = HfAudioFront.RATE / 100.0
            val n = (bits.size * spb).toInt()
            val re = FloatArray(n); val im = FloatArray(n)
            var ph = 0.0
            for (k in 0 until n) {
                val b = bits[minOf(bits.size - 1, (k / spb).toInt())]
                ph += 2 * PI * (centreHz + (if (b == 1) 85 else -85)) / HfAudioFront.RATE
                re[k] = cos(ph).toFloat(); im[k] = sin(ph).toFloat()
            }
            return re to im
        }
    }
}
