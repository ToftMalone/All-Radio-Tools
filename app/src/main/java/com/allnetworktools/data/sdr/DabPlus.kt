package com.allnetworktools.data.sdr

/** The audio a DAB+ superframe announces (TS 102 563 §5.2). */
data class DabAacFormat(val sampleRate: Int, val sbr: Boolean, val ps: Boolean, val stereo: Boolean) {
    val codec: String get() = if (sbr) (if (ps) "HE-AAC v2" else "HE-AAC") else "AAC-LC"
    val channels: Int get() = if (stereo || ps) 2 else 1
    val ausPerSuperframe: Int get() = if (sampleRate == 48_000) (if (sbr) 3 else 6) else (if (sbr) 2 else 4)

    /**
     * The AudioSpecificConfig an AAC decoder needs: an AAC LC core with the 960-sample frame of DAB+, SBR and PS
     * signalled the backward-compatible way (as DABlin hands it to FDK-AAC, the decoder inside Android).
     */
    fun audioSpecificConfig(): ByteArray {
        val coreSr = if (sampleRate == 48_000) (if (sbr) 6 else 3) else (if (sbr) 8 else 5)
        val ch = if (stereo) 2 else 1
        val out = ArrayList<Byte>()
        out += ((0b00010 shl 3) or (coreSr ushr 1)).toByte()
        out += (((coreSr and 1) shl 7) or (ch shl 3) or 0b100).toByte()
        if (sbr) {
            val extSr = if (sampleRate == 48_000) 3 else 5
            out += 0x56.toByte(); out += 0xE5.toByte()
            var last = 0x80 or (extSr shl 3)
            if (ps) last = last or 0x05
            out += last.toByte()
            if (ps) { out += 0x48.toByte(); out += 0x80.toByte() }
        }
        return out.toByteArray()
    }

    companion object {
        fun of(header: Int): DabAacFormat =
            DabAacFormat(if (header and 0x40 != 0) 48_000 else 32_000, header and 0x20 != 0, header and 0x08 != 0, header and 0x10 != 0)
    }
}

/** What the sub-channel decoder hands on. */
interface DabAudioSink {
    /** One access unit (CRC checked and removed) of [format]. */
    fun au(data: ByteArray, off: Int, len: Int, format: DabAacFormat)
    /** The PAD of an access unit: X-PAD bytes as sent (reversed order) and the two F-PAD bytes. */
    fun pad(xpad: ByteArray, off: Int, len: Int, fpad0: Int, fpad1: Int) {}
}

/**
 * One EEP sub-channel of the MSC as a DAB+ audio stream: time de-interleaving over 16 CIFs, depuncturing and Viterbi
 * decoding of each 24 ms logical frame, energy dispersal, then superframes of five frames with their Reed-Solomon
 * code, fire code and access units.
 */
class DabSubchannelDecoder(val sub: DabSubchannel, private val sink: DabAudioSink) {
    private val fragment = sub.sizeCu * Dab.CU_BITS
    private val history = Array(16) { FloatArray(fragment) }
    private var slot = 0
    private var filled = 0
    private val tmp = FloatArray(fragment)

    private val outBits = 24 * sub.bitrate
    private val mother = FloatArray((outBits + 6) * 4)
    private val decoded = ByteArray(outBits + 6)
    private val prbs = Dab.prbs(outBits)
    private val plan = Dab.eepPlan(sub.bitrate, sub.level, sub.optionB)
    private val pi1 = Dab.puncture(plan[1])
    private val pi2 = Dab.puncture(plan[3])
    private val viterbi = Viterbi7(Viterbi7.DAB)

    private val frameBytes = 3 * sub.bitrate
    private val sfLen = 5 * frameBytes
    private val raw = ByteArray(sfLen)
    private val sf = ByteArray(sfLen)
    private val cw = IntArray(DabRs.N)
    private var frames = 0

    /** Superframes found, codewords corrected and lost, access units right and wrong, since the start. */
    var superframes = 0
        private set
    var rsFixed = 0
        private set
    var rsLost = 0
        private set
    var ausOk = 0
        private set
    var ausBad = 0
        private set
    var format: DabAacFormat? = null
        private set

    init {
        require(sub.eep) { "UEP sub-channels carry DAB (MP2) audio" }
        // The puncturing must account for every bit of the sub-channel.
        val used = plan[0] * 4 * Integer.bitCount(bitsOf(pi1)) + plan[2] * 4 * Integer.bitCount(bitsOf(pi2)) + 12
        require(used == fragment) { "EEP plan gives $used bits for $fragment" }
    }

    private fun bitsOf(p: BooleanArray): Int { var v = 0; for (i in 0 until 32) if (p[i]) v = v or (1 shl i); return v }

    /** The sub-channel's [fragment] soft bits of one CIF, from [off] in [soft]. */
    fun cif(soft: FloatArray, off: Int) {
        // De-interleave: bit i was delayed by MAP[i mod 16] CIFs at the transmitter, here by the rest of 16.
        val cur = history[slot]
        for (i in 0 until fragment) {
            tmp[i] = history[(slot + MAP[i and 15]) and 15][i]
            cur[i] = soft[off + i]
        }
        slot = (slot + 1) and 15
        if (filled < 16) { filled++; return }
        logicalFrame(tmp)
    }

    private fun logicalFrame(v: FloatArray) {
        var i = 0
        var o = 0
        repeat(plan[0]) { for (k in 0 until 128) mother[o++] = if (pi1[k and 31]) v[i++] else 0f }
        repeat(plan[2]) { for (k in 0 until 128) mother[o++] = if (pi2[k and 31]) v[i++] else 0f }
        for (k in 0 until 24) mother[o++] = if (Dab.PI_X[k]) v[i++] else 0f
        viterbi.decode(mother, 0, outBits + 6, decoded)
        val frame = ByteArray(frameBytes)
        for (b in 0 until frameBytes) {
            var x = 0
            for (j in 0 until 8) { val n = b * 8 + j; x = (x shl 1) or (decoded[n].toInt() xor prbs[n].toInt()) }
            frame[b] = x.toByte()
        }
        superframe(frame)
    }

    private fun superframe(frame: ByteArray) {
        if (frames == 5) {
            System.arraycopy(raw, frameBytes, raw, 0, 4 * frameBytes)
        } else frames++
        System.arraycopy(frame, 0, raw, (frames - 1) * frameBytes, frameBytes)
        if (frames < 5) return
        System.arraycopy(raw, 0, sf, 0, sfLen)
        val span = sfLen / DabRs.N
        var fixed = 0
        var lost = 0
        for (c in 0 until span) {
            for (p in 0 until DabRs.N) cw[p] = sf[p * span + c].toInt() and 0xFF
            val r = DabRs.decode(cw)
            if (r < 0) lost++ else if (r > 0) { fixed += r; for (p in 0 until DabRs.N) sf[p * span + c] = cw[p].toByte() }
        }
        if (!sync()) return
        superframes++
        rsFixed += fixed
        rsLost += lost
        val f = DabAacFormat.of(sf[2].toInt() and 0xFF)
        format = f
        val n = f.ausPerSuperframe
        val start = IntArray(n + 1)
        start[0] = if (f.sampleRate == 48_000) (if (f.sbr) 6 else 11) else (if (f.sbr) 5 else 8)
        start[n] = span * DabRs.K
        fun u(i: Int) = sf[i].toInt() and 0xFF
        start[1] = (u(3) shl 4) or (u(4) ushr 4)
        if (n >= 3) start[2] = ((u(4) and 0x0F) shl 8) or u(5)
        if (n >= 4) start[3] = (u(6) shl 4) or (u(7) ushr 4)
        if (n == 6) { start[4] = ((u(7) and 0x0F) shl 8) or u(8); start[5] = (u(9) shl 4) or (u(10) ushr 4) }
        for (i in 0 until n) if (start[i] >= start[i + 1] || start[i + 1] - start[i] < 2) { frames = 0; return }
        for (i in 0 until n) {
            val a = start[i]
            val len = start[i + 1] - a
            val stored = (u(a + len - 2) shl 8) or u(a + len - 1)
            if (Dab.crc16(sf, a, len - 2) != stored) { ausBad++; continue }
            ausOk++
            padOf(a, len - 2)
            sink.au(sf, a, len - 2, f)
        }
        // The next superframe is the next five frames.
        frames = 0
    }

    private fun sync(): Boolean {
        if (sf[3].toInt() == 0 && sf[4].toInt() == 0) return false
        val stored = ((sf[0].toInt() and 0xFF) shl 8) or (sf[1].toInt() and 0xFF)
        return Dab.fireCode(sf, 2, 9) == stored
    }

    /** The PAD rides in a data stream element at the start of the access unit (TS 102 563 §5.4). */
    private fun padOf(a: Int, len: Int) {
        if (len < 3 || (sf[a].toInt() and 0xFF) ushr 5 != 4) { sink.pad(sf, a, 0, 0, 0); return }
        var start = 2
        var n = sf[a + 1].toInt() and 0xFF
        if (n == 255) { n += sf[a + 2].toInt() and 0xFF; start = 3 }
        if (n < 2 || start + n > len) return
        val f = a + start + n - 2
        sink.pad(sf, a + start, n - 2, sf[f].toInt() and 0xFF, sf[f + 1].toInt() and 0xFF)
    }

    companion object {
        /** Transmitter delay of bit i, in CIFs, for i mod 16 (§12). */
        val MAP = intArrayOf(0, 8, 4, 12, 2, 10, 6, 14, 1, 9, 5, 13, 3, 11, 7, 15)
    }
}

/** A slideshow picture: JPEG or PNG bytes as broadcast. */
class DabSlide(val data: ByteArray, val png: Boolean, val name: String?)

/**
 * Programme-associated data: the dynamic label (the text receivers scroll: title, artist, programme) and the MOT
 * slideshow (pictures), from the X-PAD of each access unit (EN 300 401 §7.4, TS 101 499). Follows DABlin's reading
 * of the standard.
 */
class DabPad(private val onLabel: (String) -> Unit, private val onSlide: (DabSlide) -> Unit) {
    /** X-PAD application type of the slideshow, from FIG 0/13; 12 is what broadcasters use. */
    var motApp = 12

    private val xpad = ByteArray(256)
    /** The last subfield of the previous X-PAD (its length is the whole X-PAD's), for one that carries on without CIs. */
    private var lastLen = 0
    private var lastType = -1
    private var dgliLen = 0
    private var motLen = 0

    /** A data group put together from X-PAD subfields; [done] runs once [need] bytes are in and may ask for more. */
    private class Group(max: Int, val initial: () -> Int, val done: (Group) -> Unit) {
        val buf = ByteArray(max)
        var size = 0
        var need = 0
        fun reset() { size = 0; need = initial() }
        fun add(start: Boolean, src: ByteArray, off: Int, len: Int) {
            if (start) reset() else if (size == 0) return
            if (size >= need || size == buf.size) return
            val c = minOf(len, buf.size - size)
            System.arraycopy(src, off, buf, size, c)
            size += c
            if (size >= need) done(this)
        }
        fun crcOk(n: Int) = size >= n + 2 && Dab.crc16(buf, 0, n) == (((buf[n].toInt() and 0xFF) shl 8) or (buf[n + 1].toInt() and 0xFF))
    }

    private val dl = Group(2 + 16 + 2, { 4 }) { dlDone(it) }
    private val dgli = Group(4, { 4 }) { g ->
        if (g.crcOk(2)) dgliLen = ((g.buf[0].toInt() and 0x3F) shl 8) or (g.buf[1].toInt() and 0xFF)
        g.reset()
    }
    private val mot = Group(16384, { motLen }) { motDone(it) }

    fun reset() {
        lastLen = 0; lastType = -1; dgliLen = 0; motLen = 0
        dl.reset(); dgli.reset(); mot.size = 0
        segs.clear(); segToggle = null
        objectId = -1; header = null; headerSegs.clear(); headerLast = -1; body.clear(); bodyLast = -1
    }

    /** [len] X-PAD bytes from [off] as found in the stream (reversed), and the F-PAD. */
    fun process(src: ByteArray, off: Int, len: Int, fpad0: Int, fpad1: Int) {
        val n = minOf(len, xpad.size)
        for (i in 0 until n) xpad[i] = src[off + len - 1 - i]
        val ind = (fpad0 ushr 4) and 3
        val ciFlag = fpad1 and 0x02 != 0
        val prevLen = lastLen
        val prevType = lastType
        lastType = -1
        if (fpad0 ushr 6 != 0) return
        val lens = ArrayList<Int>()
        val types = ArrayList<Int>()
        var listLen = 0
        if (ciFlag) {
            when (ind) {
                1 -> {
                    if (n < 1) return
                    listLen = 1
                    val t = xpad[0].toInt() and 0x1F
                    if (t != 0) { lens += 3; types += t }
                }
                2 -> for (i in 0 until 4) {
                    if (n < i + 1) return
                    val ci = xpad[i].toInt() and 0xFF
                    listLen++
                    if (ci and 0x1F == 0) break
                    lens += CI_LEN[ci ushr 5]; types += ci and 0x1F
                }
            }
        } else if ((ind == 1 || ind == 2) && prevType != -1) {
            lens += prevLen; types += prevType
        }
        if (types.isEmpty()) return
        if (listLen + lens.sum() > n) return
        var at = listLen
        var cont = -1
        for (j in types.indices) {
            val l = lens[j]
            val t = types[j]
            // A group length indicator only counts for the subfield right after it.
            val announced = dgliLen
            dgliLen = 0
            when {
                t == 1 -> { dgli.add(ciFlag, xpad, at, l); cont = 1 }
                t == 2 || t == 3 -> { dl.add(t == 2, xpad, at, l); cont = 3 }
                t == motApp || t == motApp + 1 -> {
                    if (t == motApp) motLen = announced
                    mot.add(t == motApp, xpad, at, l)
                    cont = motApp + 1
                }
            }
            at += l
        }
        lastLen = at
        lastType = cont
    }

    // ---- Dynamic label ----

    private class Seg(val chars: ByteArray, val last: Boolean, val charset: Int)
    private val segs = HashMap<Int, Seg>()
    private var segToggle: Boolean? = null

    private fun dlDone(g: Group) {
        val b = g.buf
        val p0 = b[0].toInt() and 0xFF
        val command = p0 and 0x10 != 0
        if (command && p0 and 0x0F != 0x01) { g.reset(); return }
        val field = if (command) 0 else (p0 and 0x0F) + 1
        val real = 2 + field
        if (g.size < real + 2) { g.need = real + 2; return }
        if (!g.crcOk(real)) { g.reset(); return }
        if (command) { g.reset(); segs.clear(); segToggle = null; onLabel(""); return }
        val toggle = p0 and 0x80 != 0
        val first = p0 and 0x40 != 0
        val last = p0 and 0x20 != 0
        val p1 = b[1].toInt() and 0xFF
        val num = if (first) 0 else (p1 ushr 4) and 0x07
        if (segToggle != null && segToggle != toggle) segs.clear()
        segToggle = toggle
        val known = segs.containsKey(num)
        if (!known) segs[num] = Seg(b.copyOfRange(2, real), last, if (first) p1 ushr 4 else 0)
        g.reset()
        if (known) return
        val out = java.io.ByteArrayOutputStream()
        for (i in 0 until 8) {
            val s = segs[i] ?: return
            out.write(s.chars, 0, s.chars.size)
            if (s.last) {
                onLabel(Dab.text(out.toByteArray(), 0, out.size(), segs.getValue(0).charset))
                return
            }
        }
    }

    // ---- MOT slideshow ----

    private var objectId = -1
    private var header: ByteArray? = null
    private val headerSegs = HashMap<Int, ByteArray>()
    private var headerLast = -1
    private val body = HashMap<Int, ByteArray>()
    private var bodyLast = -1

    private fun motDone(g: Group) {
        val n = motLen
        if (n < 2) return
        val ok = g.crcOk(n - 2)
        val dg = if (ok) g.buf.copyOf(n - 2) else null
        g.size = 0
        if (dg != null) motGroup(dg)
    }

    private fun motGroup(dg: ByteArray) {
        fun u(i: Int) = dg[i].toInt() and 0xFF
        if (dg.size < 2) return
        val ext = u(0) and 0x80 != 0
        val segFlag = u(0) and 0x20 != 0
        val access = u(0) and 0x10 != 0
        val type = u(0) and 0x0F
        var p = 2 + if (ext) 2 else 0
        if (!segFlag || !access || (type != 3 && type != 4) || dg.size < p + 3) return
        val last = u(p) and 0x80 != 0
        val segNo = ((u(p) and 0x7F) shl 8) or u(p + 1)
        val tidFlag = u(p + 2) and 0x10 != 0
        val li = u(p + 2) and 0x0F
        p += 3
        if (!tidFlag || li < 2 || dg.size < p + li + 2) return
        val tid = (u(p) shl 8) or u(p + 1)
        p += li
        val segSize = ((u(p) and 0x1F) shl 8) or u(p + 1)
        p += 2
        if (segSize != dg.size - p) return
        if (tid != objectId) { objectId = tid; header = null; headerSegs.clear(); headerLast = -1; body.clear(); bodyLast = -1 }
        val data = dg.copyOfRange(p, dg.size)
        if (type == 3) { headerSegs[segNo] = data; if (last) headerLast = segNo } else { body[segNo] = data; if (last) bodyLast = segNo }
        if (header == null && headerLast >= 0 && (0..headerLast).all { it in headerSegs }) {
            header = (0..headerLast).fold(ByteArray(0)) { acc, i -> acc + headerSegs.getValue(i) }
        }
        val h = header ?: return
        if (bodyLast < 0 || !(0..bodyLast).all { it in body }) return
        val bytes = (0..bodyLast).fold(ByteArray(0)) { acc, i -> acc + body.getValue(i) }
        body.clear(); bodyLast = -1
        if (h.size < 7) return
        fun hu(i: Int) = h[i].toInt() and 0xFF
        val bodySize = (hu(0) shl 20) or (hu(1) shl 12) or (hu(2) shl 4) or (hu(3) ushr 4)
        val contentType = (hu(5) and 0x7F) ushr 1
        val subType = ((hu(5) and 0x01) shl 8) or hu(6)
        // Pictures only: JFIF (JPEG) or PNG.
        if (bodySize != bytes.size || contentType != 2 || (subType != 1 && subType != 3)) return
        var name: String? = null
        var q = 7
        while (q < h.size) {
            val pli = hu(q) ushr 6
            val id = hu(q) and 0x3F
            q++
            var len = when (pli) { 0 -> 0; 1 -> 1; 2 -> 4; else -> -1 }
            if (len < 0) {
                if (q >= h.size) break
                val e = hu(q) and 0x80 != 0
                len = hu(q) and 0x7F
                q++
                if (e) { if (q >= h.size) break; len = (len shl 8) or hu(q); q++ }
            }
            if (q + len > h.size) break
            if (id == 0x0C && len > 1) name = Dab.text(h, q + 1, len - 1, hu(q) ushr 4)
            q += len
        }
        onSlide(DabSlide(bytes, subType == 3, name))
    }

    companion object {
        private val CI_LEN = intArrayOf(4, 6, 8, 12, 16, 24, 32, 48)
    }
}
