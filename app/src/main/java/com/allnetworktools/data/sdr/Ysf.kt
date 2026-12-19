package com.allnetworktools.data.sdr

import kotlin.math.abs

/**
 * Yaesu System Fusion (C4FM), from Yaesu's public "Amateur Radio Digital Specs": 100 ms frames of 480 four-level
 * symbols at 4800 symbol/s (±2700 Hz outer): 40-bit sync, the FICH (frame type, call mode, data type; Golay, K=5
 * code, CRC) and a payload of DCH units (callsigns; whitened, K=5 code, CRC) and voice: AMBE+2 frames in V/D mode 1,
 * 49 voice bits repeated and whitened in V/D mode 2. Ported from OnAir (GPL-3).
 *
 * Voice FR mode ("VW", data type 3, issue #40): the 720-bit payload is five IMBE 7200x4400 frames of 144 bits back to
 * back, each as P25 phase 1 sends it (Golay and Hamming code words interleaved, [ImbeDecoder]); the first frame after
 * the header holds a 20-byte DCH (CSD3) in its first 360 bits, 72 reserved bits, then two IMBE frames only. Layout
 * from MMDVMHost (YSFPayload processVoiceFRModeData/Audio2/Audio5, YSFControl; G4KLX, GPL-2) and DSDcc (ysf.cpp
 * processVFRSubHeader/FullIMBE, whose IMBE interleave is the one [ImbeDecoder] takes; F4EXB, GPL-3).
 */
object Ysf {
    const val SYNC_WORD = 0xD471C9634DL
    const val FRAME_SYM = 480
    val SYNC = IntArray(20) { Nxdn.dibitToSym(((SYNC_WORD shr (38 - 2 * it)) and 3).toInt()) }

    data class Fich(
        val fi: Int = 1, val cs: Int = 2, val cm: Int = 0, val bn: Int = 0, val bt: Int = 0, val fn: Int = 0, val ft: Int = 0,
        val mr: Int = 0, val voip: Int = 0, val dt: Int = 2, val sqlOff: Int = 0, val sqlCode: Int = 0,
    ) {
        fun pack(): Int = ((fi and 3) shl 30) or ((cs and 3) shl 28) or ((cm and 3) shl 26) or ((bn and 3) shl 24) or ((bt and 3) shl 22) or
            ((fn and 7) shl 19) or ((ft and 7) shl 16) or ((mr and 7) shl 11) or ((voip and 1) shl 10) or ((dt and 3) shl 8) or ((sqlOff and 1) shl 7) or (sqlCode and 127)

        companion object {
            fun unpack(w: Int) = Fich((w ushr 30) and 3, (w shr 28) and 3, (w shr 26) and 3, (w shr 24) and 3, (w shr 22) and 3, (w shr 19) and 7,
                (w shr 16) and 7, (w shr 11) and 7, (w shr 10) and 1, (w shr 8) and 3, (w shr 7) and 1, w and 127)
        }
    }

    private fun put(o: MutableList<Int>, v: Long, n: Int) { for (b in n - 1 downTo 0) o += ((v shr b) and 1).toInt() }
    private fun get(p: IntArray, at: Int, n: Int): Int { var v = 0; for (i in 0 until n) v = (v shl 1) or (p[at + i] and 1); return v }

    fun crc16(b: IntArray, n: Int): Int {
        var c = 0
        for (i in 0 until n) {
            val fb = ((c shr 15) and 1) xor (b[i] and 1)
            c = (c shl 1) and 0xFFFF
            if (fb != 0) c = c xor 0x1021
        }
        return c.inv() and 0xFFFF
    }

    private fun golay24(d: Int): Int {
        var r = (d and 0xFFF) shl 11
        for (b in 22 downTo 11) if (r and (1 shl b) != 0) r = r xor (0xC75 shl (b - 11))
        val c = ((d and 0xFFF) shl 11) or (r and 0x7FF)
        return (c shl 1) or (Integer.bitCount(c) and 1)
    }
    private val GOLAY = IntArray(4096) { golay24(it) }
    private fun golayDecode(w: Int): Int? {
        var best = 99; var bi = 0
        for (i in 0 until 4096) { val d = Integer.bitCount((w xor GOLAY[i]) and 0xFFFFFF); if (d < best) { best = d; bi = i } }
        return if (best <= 3) bi else null
    }

    fun convEncode(inp: IntArray): IntArray {
        val o = IntArray(2 * inp.size); val h = IntArray(5)
        for (i in inp.indices) {
            h[0] = inp[i] and 1
            o[2 * i] = h[0] xor h[3] xor h[4]; o[2 * i + 1] = h[0] xor h[1] xor h[2] xor h[4]
            for (k in 4 downTo 1) h[k] = h[k - 1]
        }
        return o
    }

    /** Soft Viterbi, positive = 1; the tail is part of the result. */
    fun convDecode(soft: FloatArray): IntArray {
        val n = soft.size / 2
        var pm = FloatArray(16) { if (it == 0) 0f else 1e30f }
        var npm = FloatArray(16)
        val from = Array(n) { IntArray(16) }; val inp = Array(n) { IntArray(16) }
        for (t in 0 until n) {
            npm.fill(1e30f)
            val a = soft[2 * t]; val b = soft[2 * t + 1]
            for (s in 0 until 16) {
                if (pm[s] >= 1e30f) continue
                for (u in 0..1) {
                    val h1 = s and 1; val h2 = (s shr 1) and 1; val h3 = (s shr 2) and 1; val h4 = (s shr 3) and 1
                    val o1 = u xor h3 xor h4; val o2 = u xor h1 xor h2 xor h4
                    val m = pm[s] + (if (o1 != 0) -a else a) + (if (o2 != 0) -b else b)
                    val ns = ((s shl 1) or u) and 15
                    if (m < npm[ns]) { npm[ns] = m; from[t][ns] = s; inp[t][ns] = u }
                }
            }
            val x = pm; pm = npm; npm = x
        }
        val out = IntArray(n); var s = 0
        for (t in n - 1 downTo 0) { out[t] = inp[t][s]; s = from[t][s] }
        return out
    }

    /** Written in rows of [rowLen] items of [unit], read by columns; [inverse] undoes it. */
    private fun ilv(n: Int, rowLen: Int, unit: Int, inverse: Boolean): IntArray {
        val items = n / unit; val depth = items / rowLen
        val map = IntArray(n) // out[map-index] = in[...]
        for (k in 0 until items) {
            val src = (k % depth) * rowLen + k / depth
            val a = if (inverse) k else src; val b = if (inverse) src else k
            for (u in 0 until unit) map[b * unit + u] = a * unit + u
        }
        return map
    }
    private fun interleave(b: IntArray, rowLen: Int, unit: Int = 2) = ilv(b.size, rowLen, unit, false).let { m -> IntArray(b.size) { b[m[it]] } }
    private fun deinterleave(b: FloatArray, rowLen: Int, unit: Int = 2) = ilv(b.size, rowLen, unit, true).let { m -> FloatArray(b.size) { b[m[it]] } }
    private fun deinterleaveBits(b: IntArray, rowLen: Int, unit: Int) = ilv(b.size, rowLen, unit, true).let { m -> IntArray(b.size) { b[m[it]] } }

    fun whiten(b: IntArray, from: Int, n: Int) {
        val s = intArrayOf(1, 0, 0, 1, 0, 0, 1, 1, 1)
        for (i in 0 until n) {
            b[from + i] = b[from + i] xor s[0]
            val fb = s[0] xor s[4]
            for (k in 0 until 8) s[k] = s[k + 1]
            s[8] = fb
        }
    }

    fun fichEncode(f: Fich): IntArray {
        val b = ArrayList<Int>()
        put(b, f.pack().toLong() and 0xFFFFFFFFL, 32)
        put(b, crc16(b.toIntArray(), 32).toLong(), 16)
        val bb = b.toIntArray()
        val g = ArrayList<Int>()
        for (i in 0 until 4) put(g, GOLAY[get(bb, 12 * i, 12)].toLong(), 24)
        repeat(4) { g += 0 }
        return interleave(convEncode(g.toIntArray()), 5)
    }

    fun fichDecode(soft: FloatArray, at: Int): Fich? {
        val g = convDecode(deinterleave(soft.copyOfRange(at, at + 200), 5))
        val d = ArrayList<Int>()
        for (i in 0 until 4) put(d, (golayDecode(get(g, 24 * i, 24)) ?: return null).toLong(), 12)
        val db = d.toIntArray()
        if (crc16(db, 32) != get(db, 32, 16)) return null
        return Fich.unpack((get(db, 0, 16) shl 16) or get(db, 16, 16))
    }

    fun dchEncode(bytes: ByteArray): IntArray {
        val nb = bytes.size
        val b = IntArray(nb * 8 + 20)
        for (i in 0 until nb * 8) b[i] = (bytes[i / 8].toInt() shr (7 - i % 8)) and 1
        whiten(b, 0, nb * 8)
        val c = crc16(b, nb * 8)
        for (i in 0 until 16) b[nb * 8 + i] = (c shr (15 - i)) and 1
        return interleave(convEncode(b), if (nb == 20) 9 else 5)
    }

    fun dchDecode(soft: FloatArray): ByteArray? {
        val nb = if (soft.size == 360) 20 else 10
        val d = convDecode(deinterleave(soft, if (nb == 20) 9 else 5))
        val n = nb * 8
        if (crc16(d, n) != get(d, n, 16)) return null
        whiten(d, 0, n)
        return ByteArray(nb) { i -> get(d, 8 * i, 8).toByte() }
    }

    fun vd2Encode(v49: IntArray): IntArray {
        val b = IntArray(104)
        for (i in 0 until 27) for (k in 0 until 3) b[3 * i + k] = v49[i] and 1
        for (i in 27 until 49) b[81 + i - 27] = v49[i] and 1
        whiten(b, 0, 104)
        return interleave(b, 26, 1)
    }

    fun vd2Decode(bits104: IntArray): IntArray {
        val b = deinterleaveBits(bits104, 26, 1)
        whiten(b, 0, 104)
        return IntArray(49) { if (it < 27) (if (b[3 * it] + b[3 * it + 1] + b[3 * it + 2] >= 2) 1 else 0) else b[81 + it - 27] }
    }

    /** Of the 27 bits a V/D mode 2 frame sends three times, how many came with their copies not all alike. */
    fun vd2Disagree(bits104: IntArray): Int {
        val b = deinterleaveBits(bits104, 26, 1)
        whiten(b, 0, 104)
        var n = 0
        for (i in 0 until 27) { val s = b[3 * i] + b[3 * i + 1] + b[3 * i + 2]; if (s == 1 || s == 2) n++ }
        return n
    }

    fun field(b: ByteArray, from: Int, n: Int) =
        (from until from + n).map { val c = b[it].toInt() and 0xFF; if (c in 32..126) c.toChar() else if (c == 0) ' ' else '.' }.joinToString("").trimEnd()

    // ---- test signal

    /** The 480 symbols of a header (fi 0) or terminator (fi 2): CSD1 = destination + source, CSD2 = downlink + uplink. */
    fun headerFrame(fi: Int, dst: String, src: String, dt: Int = 2): IntArray {
        val u0 = (dst.padEnd(10).take(10) + src.padEnd(10).take(10)).toByteArray()
        val u1 = "          ".repeat(2).toByteArray()
        val a = dchEncode(u0); val b = dchEncode(u1)
        val p = ArrayList<Int>()
        for (i in 0 until 5) { p += a.copyOfRange(72 * i, 72 * (i + 1)).toList(); p += b.copyOfRange(72 * i, 72 * (i + 1)).toList() }
        return symbols(Fich(fi = fi, dt = dt), p.toIntArray())
    }

    /** A V/D mode 2 communication frame: a 10-byte DCH unit and five 49-bit voice frames. */
    fun vd2Frame(fn: Int, unit: ByteArray, voice: (Int) -> IntArray): IntArray {
        val u = dchEncode(unit)
        val p = ArrayList<Int>()
        for (i in 0 until 5) { p += u.copyOfRange(40 * i, 40 * (i + 1)).toList(); p += vd2Encode(voice(i)).toList() }
        return symbols(Fich(fi = 1, dt = 2, fn = fn, ft = 6), p.toIntArray())
    }

    /** A V/D mode 1 communication frame: a 20-byte DCH, 72 bits ahead of each of the five 72-bit AMBE+2 frames. */
    fun vd1Frame(fn: Int, ft: Int, csd: ByteArray, voice: (Int) -> IntArray): IntArray {
        val u = dchEncode(csd)
        val p = ArrayList<Int>()
        for (i in 0 until 5) { p += u.copyOfRange(72 * i, 72 * (i + 1)).toList(); p += voice(i).toList() }
        return symbols(Fich(fi = 1, dt = 0, fn = fn, ft = ft), p.toIntArray())
    }

    /** A Voice FR mode communication frame: five 144-bit IMBE frames as sent ([voice] i, i = 0 to 4). */
    fun vwFrame(fn: Int, ft: Int, voice: (Int) -> IntArray): IntArray {
        val p = ArrayList<Int>()
        for (i in 0 until 5) p += voice(i).toList()
        return symbols(Fich(fi = 1, dt = 3, fn = fn, ft = ft), p.toIntArray())
    }

    /** The first Voice FR mode frame after the header: the 20-byte CSD3 as a DCH, 72 reserved bits, IMBE frames 3 and 4. */
    fun vwSubFrame(csd3: ByteArray, voice: (Int) -> IntArray): IntArray {
        val p = ArrayList<Int>()
        p += dchEncode(csd3).toList()
        repeat(72) { p += 0 }
        for (i in 3 until 5) p += voice(i).toList()
        return symbols(Fich(fi = 1, dt = 3, fn = 0, ft = 1), p.toIntArray())
    }

    private fun symbols(f: Fich, payload: IntArray): IntArray {
        val bits = fichEncode(f) + payload
        return SYNC + IntArray(bits.size / 2) { Nxdn.dibitToSym((bits[2 * it] shl 1) or bits[2 * it + 1]) }
    }
}

/** What a YSF reader heard. */
sealed class YsfEvent {
    /** A header (start of a transmission) or terminator ([end]): the callsigns and the mode. */
    class Header(val dst: String, val src: String, val dt: Int, val end: Boolean, val down: String, val up: String) : YsfEvent()
    class Voice(val pcm: FloatArray) : YsfEvent()
}

/** YSF from an FM discriminator (Hz) at [rate]. */
class YsfReader(rate: Double = 50_000.0, private val onEvent: (YsfEvent) -> Unit) {
    private val sync = FourFskSync(rate, 4800.0, listOf(Ysf.SYNC), 0, intArrayOf(Ysf.FRAME_SYM - 20)) { due = 0; frame(it, false) }.also { s ->
        s.onRead = { dueFrame(it) }
    }
    private var ambe = AmbeDecoder()
    private var imbe = ImbeDecoder()
    @Volatile var frames = 0; private set
    private val frameLen = Ysf.FRAME_SYM * sync.samplesPerSymbol
    /** The last communication frame's FICH and where it was (samples): the transmission's frame clock. */
    private var lastFich: Ysf.Fich? = null
    private var lastAt = Double.NaN
    /** Frames in a row read where they were due (sync not found), and taken on the last FICH (theirs unreadable). */
    private var due = 0
    private var guessed = 0

    fun push(hz: Float) = sync.push(hz)

    /**
     * A frame read where the last one said it would be, its sync missed by the search: taken while its sync field
     * still looks like the sync, at most [MAX_DUE] in a row, as DMR's and P25's flywheels do.
     */
    private fun dueFrame(f: FourFskSync.Frame) {
        if (++due > MAX_DUE) return
        val t = Ysf.SYNC
        val tm = t.average()
        var sm = 0.0
        for (k in 0 until 20) sm += f.symbols[k]
        sm /= 20
        var sxt = 0.0; var sxx = 0.0; var stt = 0.0
        for (k in 0 until 20) { val x = f.symbols[k] - sm; val y = t[k] - tm; sxt += x * y; sxx += x * x; stt += y * y }
        if (sxx <= 0 || sxt / kotlin.math.sqrt(sxx * stt) < DUE_RHO) return
        frame(f, true)
    }

    private fun frame(f: FourFskSync.Frame, wasDue: Boolean) {
        val n = 460
        val soft = FloatArray(2 * n)
        for (k in 0 until n) {
            val x = f.symbols[20 + k]
            soft[2 * k] = (-x).coerceIn(-3f, 3f)
            soft[2 * k + 1] = ((abs(x) - 2f) * 2f).coerceIn(-3f, 3f)
        }
        // On the frame clock of a communication: due, or found a whole number of frames (up to three) after the last.
        val k = if (lastAt.isNaN()) 0 else Math.round((f.first - lastAt) / frameLen).toInt()
        val onClock = lastFich != null && (wasDue || (k in 1..MAX_DUE && abs(f.first - lastAt - k * frameLen) < 2 * sync.samplesPerSymbol))
        var fich = Ysf.fichDecode(soft, 0)
        if (fich != null) guessed = 0
        // A voice frame whose FICH (Golay, K=5 code, CRC) did not decode, on the clock of a communication: its voice
        // is the same kind as the last frame's, so it is played rather than lost (as MMDVM regenerates a FICH), two in
        // a row at most. Headers are only ever taken on their own FICH, terminators on theirs or on their callsigns.
        // Its frame number is the next one: in Voice FR mode only the first frame (number 0) is laid out differently.
        var guess = false
        if (fich == null && onClock && ++guessed <= MAX_GUESSED) { fich = lastFich?.let { l -> l.copy(fn = if (l.ft > 0) (l.fn + 1) % (l.ft + 1) else 0) }; guess = true }
        if (fich == null) return
        val p = 200
        if (guess) {
            // The terminator, its FICH lost: its callsigns still read, and it was played as five voice frames of noise
            // (issue #40, sounds with no voice on the air). Taken as the end. In V/D mode 1 every voice frame carries a
            // DCH where the terminator has its CSD1, so there its CSD2 must read too: a voice frame has AMBE there.
            val csd1 = Ysf.dchDecode(FloatArray(360) { soft[p + 144 * (it / 72) + it % 72] }) != null
            if (csd1 && (fich.dt != 0 || Ysf.dchDecode(FloatArray(360) { soft[p + 144 * (it / 72) + 72 + it % 72] }) != null)) fich = fich.copy(fi = 2)
            // Nor is it played when its bits do not look like voice: the repeats of V/D mode 2 disagreeing, or the IMBE
            // codes of Voice FR mode putting many bits right in most frames. The transmission's clock is kept, the next
            // frame still read where it is due (the limits on frames due and guessed still apply).
            else if (!looksLikeVoice(fich.dt, soft, p)) {
                sync.cancelReads()
                lastAt = f.first
                sync.schedule(0, f.first + frameLen, Ysf.FRAME_SYM, f.a, f.b, Ysf.SYNC)
                return
            }
        }
        frames++
        if (fich.fi == 1) {
            sync.cancelReads()
            lastFich = fich; lastAt = f.first
            sync.schedule(0, f.first + frameLen, Ysf.FRAME_SYM, f.a, f.b, Ysf.SYNC)
        } else { lastFich = null; lastAt = Double.NaN; sync.cancelReads() }
        if (fich.fi == 0 || fich.fi == 2) {
            val a = FloatArray(360); val b = FloatArray(360)
            for (i in 0 until 5) for (j in 0 until 72) { a[72 * i + j] = soft[p + 144 * i + j]; b[72 * i + j] = soft[p + 144 * i + 72 + j] }
            val u0 = Ysf.dchDecode(a) ?: return
            val u1 = Ysf.dchDecode(b)
            if (fich.fi == 0) { ambe = AmbeDecoder(); imbe = ImbeDecoder() }
            onEvent(YsfEvent.Header(Ysf.field(u0, 0, 10), Ysf.field(u0, 10, 10), fich.dt, fich.fi == 2, u1?.let { Ysf.field(it, 0, 10) } ?: "", u1?.let { Ysf.field(it, 10, 10) } ?: ""))
            return
        }
        if (fich.fi != 1) return
        when (fich.dt) {
            0 -> for (i in 0 until 5) {
                val vb = IntArray(72) { if (soft[p + 144 * i + 72 + it] > 0) 1 else 0 }
                val pcm = FloatArray(160)
                try { ambe.decode(vb, 0, pcm) } catch (e: Exception) { pcm.fill(0f); ambe = AmbeDecoder() }
                onEvent(YsfEvent.Voice(pcm))
            }
            2 -> for (i in 0 until 5) {
                val vb = IntArray(104) { if (soft[p + 144 * i + 40 + it] > 0) 1 else 0 }
                val pcm = FloatArray(160)
                try { ambe.decode49(Ysf.vd2Decode(vb), pcm) } catch (e: Exception) { pcm.fill(0f); ambe = AmbeDecoder() }
                onEvent(YsfEvent.Voice(pcm))
            }
            // Voice FR mode: the frame after the header starts with the CSD3, known by its own FICH, frame 0 of 1, as
            // MMDVMHost and dsd-fme know it; a frame 0 whose first 360 bits pass as a DCH is taken as it too. Never on a
            // guessed FICH (the guess after the CSD3 frame carries its 1 frame on), nor by its place alone: a CSD3 frame
            // missed after the header would cost the next frame its first three voice frames.
            3 -> {
                val sub = !guess && fich.fn == 0 && (fich.ft == 1 || Ysf.dchDecode(soft.copyOfRange(p, p + 360)) != null)
                for (i in (if (sub) 3 else 0) until 5) {
                    val vb = IntArray(144) { if (soft[p + 144 * i + it] > 0) 1 else 0 }
                    val pcm = FloatArray(160)
                    try { imbe.decode(vb, 0, pcm) } catch (e: Exception) { pcm.fill(0f); imbe = ImbeDecoder() }
                    onEvent(YsfEvent.Voice(pcm))
                }
            }
        }
    }

    /**
     * Whether a frame taken on the last FICH holds voice, from its five voice frames together: the bits of V/D mode 2
     * sent three times that disagree, the bits the IMBE codes of Voice FR mode put right. Weak voice frames whose FICH
     * failed gave 21 to 53 and 16 to 35, noise (or a terminator) some 100 and 44.
     */
    private fun looksLikeVoice(dt: Int, soft: FloatArray, p: Int): Boolean {
        var sum = 0
        when (dt) {
            2 -> for (i in 0 until 5) sum += Ysf.vd2Disagree(IntArray(104) { if (soft[p + 144 * i + 40 + it] > 0) 1 else 0 })
            3 -> { val bits = IntArray(720) { if (soft[p + it] > 0) 1 else 0 }; for (i in 0 until 5) sum += imbe.errors(bits, 144 * i) }
            else -> return true
        }
        return sum <= if (dt == 2) VD2_DISAGREE else IMBE_ERRORS
    }

    private companion object {
        /** Of the 5 × 27 bits sent three times, how many may disagree in a frame of voice (noise: about 101 ± 5). */
        const val VD2_DISAGREE = 65
        /** Bits the IMBE codes may put right in the five frames of a frame of voice (noise: about 44 ± 4). */
        const val IMBE_ERRORS = 36
        /** Frames (100 ms each) read in a row where they were due, without their sync found by the search. */
        const val MAX_DUE = 3
        /** How alike the sync field must still be, at the time it is due (the search asks 0.86 anywhere). */
        const val DUE_RHO = 0.55
        /** Voice frames in a row played on the last FICH, theirs unreadable. */
        const val MAX_GUESSED = 2
    }
}
