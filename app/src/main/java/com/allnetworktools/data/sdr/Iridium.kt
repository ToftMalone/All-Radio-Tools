package com.allnetworktools.data.sdr

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.log10
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Iridium frames, after iridium-toolkit and gr-iridium (as OnAir reads them): ring alerts (IRA) carry the satellite's
 * number, spot beam and position; broadcast frames (IBC) the Iridium time; pager frames (MSG) short text messages.
 * Bits are in the toolkit's own order (both bits of each DQPSK symbol swapped against gr-iridium's RAW lines).
 * Voice and data slots are only counted from their link control word.
 */
object Iridium {
    const val SYMBOL_RATE = 25_000.0
    const val CHANNEL_HZ = 1e7 / 240
    const val BASE_HZ = 1616e6
    /** Unique word of a downlink burst, as QPSK symbol indices (index m: phase 45° + 90° m); the preamble is index 0. */
    val UW_DL = intArrayOf(0, 2, 2, 2, 2, 0, 0, 0, 2, 0, 0, 2)

    fun channelHz(ch: Int): Double = BASE_HZ + CHANNEL_HZ * (ch + 0.5)

    /** DQPSK: a step of k quarter turns carries the pair 0 → 00, 1 → 10, 2 → 11, 3 → 01 (gr-iridium order). */
    fun stepOf(b0: Int, b1: Int): Int = intArrayOf(0, 3, 1, 2)[(b0 shl 1) or b1]
    fun pairOf(step: Int): Int = intArrayOf(0, 2, 3, 1)[step and 3]

    // ---- bits

    fun rd(b: ByteArray, off: Int, n: Int): Int {
        var v = 0
        for (i in 0 until n) v = (v shl 1) or (if (off + i < b.size) b[off + i].toInt() and 1 else 0)
        return v
    }
    private fun rdU(b: ByteArray, off: Int, n: Int): Long {
        var v = 0L
        for (i in 0 until n) v = (v shl 1) or (if (off + i < b.size) (b[off + i].toInt() and 1).toLong() else 0L)
        return v
    }
    private fun ArrayList<Byte>.wr(v: Long, n: Int) { for (i in n - 1 downTo 0) add(((v shr i) and 1).toByte()) }
    private fun bits(s: String) = ByteArray(s.length) { if (s[it] == '1') 1 else 0 }
    private fun diff(a: ByteArray, off: Int, pat: ByteArray): Int { var n = 0; for (i in pat.indices) if ((if (off + i < a.size) a[off + i] else 0) != pat[i]) n++; return n }

    // ---- BCH (bch.py): a syndrome table for one and two errors

    private fun bitLen(v: Int): Int = 32 - Integer.numberOfLeadingZeros(v)
    fun gfMod(poly: Int, num0: Int): Int {
        var num = num0
        val pl = bitLen(poly)
        for (s in bitLen(num) - pl downTo 0) if ((num ushr (s + pl - 1)) and 1 != 0) num = num xor (poly shl s)
        return num
    }

    class Bch(val poly: Int, n: Int, maxErr: Int) {
        val deg = bitLen(poly) - 1
        private val pat = IntArray(1 shl deg) { -1 }
        private val cnt = ByteArray(1 shl deg)
        init {
            for (a in 0 until n) { val r = gfMod(poly, 1 shl a); pat[r] = 1 shl a; cnt[r] = 1 }
            if (maxErr >= 2) for (a in 0 until n) for (b in a + 1 until n) {
                val v = (1 shl a) or (1 shl b); val r = gfMod(poly, v)
                if (pat[r] < 0) { pat[r] = v; cnt[r] = 2 }
            }
        }
        fun encode(data: Int): Int { val s = data shl deg; return s or gfMod(poly, s) }
        /** Corrects [cw] ([nbits] wide): the corrected word and the bits fixed, or null. */
        fun repair(cw: Int, nbits: Int): Pair<Int, Int>? {
            val r = gfMod(poly, cw)
            if (r == 0) return cw to 0
            if (pat[r] < 0 || (pat[r] ushr nbits) != 0) return null
            return (cw xor pat[r]) to cnt[r].toInt()
        }
    }

    private val BCH29 = Bch(29, 7, 1)
    val BCH1897 = Bch(1897, 31, 2)   // messaging
    val BCH1207 = Bch(1207, 31, 2)   // ring alert, broadcast

    /** 31 BCH bits and an even-parity bit: the corrected word and the errors found, or null. */
    private fun block32(cw: Int, parity: Int, b: Bch): Pair<Int, Int>? {
        val (c, e) = b.repair(cw, 31) ?: return null
        if ((Integer.bitCount(c) + parity) and 1 == 0) return c to e
        return if (e >= 2) null else c to e + 1
    }

    // ---- de-interleaving (bitsparser.py)

    private fun deInt2(g: ByteArray, off: Int, len: Int): Pair<ByteArray, ByteArray> {
        val s = len / 2
        val odd = ArrayList<Byte>(); val even = ArrayList<Byte>()
        var z = s - 2; while (z >= 0) { even += g[off + 2 * z + 1]; even += g[off + 2 * z]; z -= 2 }
        z = s - 1; while (z >= 0) { odd += g[off + 2 * z + 1]; odd += g[off + 2 * z]; z -= 2 }
        return odd.toByteArray() to even.toByteArray()
    }
    private fun deInt3(g: ByteArray, len: Int): List<ByteArray> {
        val s = len / 2
        val out = List(3) { ArrayList<Byte>() }
        for (k in 0..2) { var z = s - 1 - k; while (z >= 0) { out[k] += g[2 * z + 1]; out[k] += g[2 * z]; z -= 3 } }
        return out.map { it.toByteArray() }
    }
    private fun inInt2(odd: ByteArray, even: ByteArray): ByteArray {
        val s = (odd.size + even.size) / 2
        val out = ByteArray(2 * s)
        var k = 0; var z = s - 2; while (z >= 0) { out[2 * z + 1] = even[k]; out[2 * z] = even[k + 1]; z -= 2; k += 2 }
        k = 0; z = s - 1; while (z >= 0) { out[2 * z + 1] = odd[k]; out[2 * z] = odd[k + 1]; z -= 2; k += 2 }
        return out
    }
    private fun inInt3(a: ByteArray, b: ByteArray, c: ByteArray): ByteArray {
        val src = listOf(a, b, c)
        val s = (a.size + b.size + c.size) / 2
        val out = ByteArray(2 * s)
        for (i in 0..2) { var k = 0; var z = s - 1 - i; while (z >= 0) { out[2 * z + 1] = src[i][k]; out[2 * z] = src[i][k + 1]; z -= 3; k += 2 } }
        return out
    }

    private val LCW_TBL = intArrayOf(
        40, 39, 36, 35, 32, 31, 28, 27, 24, 23, 20, 19, 16, 15, 12, 11, 8, 7, 4, 3,
        41, 38, 37, 34, 33, 30, 29, 26, 25, 22, 21, 18, 17, 14, 13, 10, 9, 6, 5, 2,
        1, 46, 45, 44, 43, 42,
    )
    private val HDR_MSG = bits("00110011111100110011001111110011")
    private val FILL_A = bits("10100010011100111011111101101101")
    private val FILL_B = bits("01010100010001011100001011100110")

    /** The 21 data bits of each good 32-bit block, until the first that cannot be corrected. */
    private fun ecc(blocks: List<ByteArray>, b: Bch): Pair<ByteArray, Int> {
        val out = ArrayList<Byte>(); var fixed = 0
        for (x in blocks) {
            val (c, e) = block32(rd(x, 0, 31), x[31].toInt(), b) ?: break
            fixed += e
            out.wr((c ushr 10).toLong(), 21)
        }
        return out.toByteArray() to fixed
    }
    private fun isFill(a: ByteArray, b: ByteArray) = diff(a, 0, FILL_A) <= 2 && diff(b, 0, FILL_B) <= 2

    enum class Kind { None, Msg, Bc, Lw, Ra }

    /** The frame type from its first code words (no correction first, then a few, scored against chance). */
    fun classify(d: ByteArray): Kind {
        val n = d.size
        if (n >= 32 && diff(d, 0, HDR_MSG) == 0) return Kind.Msg
        if (n > 70 && gfMod(29, rd(d, 0, 6)) == 0) {
            val (o, e) = deInt2(d, 6, 64)
            if (gfMod(1207, rd(o, 0, 31)) == 0 && gfMod(1207, rd(e, 0, 31)) == 0) return Kind.Bc
        }
        if (n > 64 && lcwOk(d)) return Kind.Lw
        if (n >= 96) {
            val t = deInt3(d, 96)
            if (t.all { gfMod(1207, rd(it, 0, 31)) == 0 }) return Kind.Ra
        }
        var best = Kind.None; var bestScore = 9
        fun offer(k: Kind, evidence: Int, cost: Int) { val s = evidence - 5 * cost; if (s > bestScore) { bestScore = s; best = k } }
        if (n >= 70) {
            val h = BCH29.repair(rd(d, 0, 6), 6)
            val (o, e) = deInt2(d, 6, 64)
            val a = block32(rd(o, 0, 31), o[31].toInt(), BCH1207); val b = block32(rd(e, 0, 31), e[31].toInt(), BCH1207)
            if (h != null && a != null && b != null && h.second + a.second + b.second <= 3) offer(Kind.Bc, 26, h.second + a.second + b.second)
        }
        if (n >= 96) {
            var tot = 0; var good = true
            for (x in deInt3(d, 96)) { val r = block32(rd(x, 0, 31), x[31].toInt(), BCH1207); if (r == null) { good = false; break }; tot += r.second }
            if (good && tot <= 4) offer(Kind.Ra, 33, tot)
        }
        if (n >= 32 && diff(d, 0, HDR_MSG) < 2) offer(Kind.Msg, 32, diff(d, 0, HDR_MSG))
        return best
    }

    private fun lcwOk(d: ByteArray): Boolean {
        val s = ByteArray(46) { d[LCW_TBL[it] - 1] }
        if (gfMod(29, rd(s, 0, 7)) != 0 || gfMod(41, rd(s, 20, 26)) != 0) return false
        val c2 = rd(s, 7, 13)
        return gfMod(465, c2 shl 1) == 0 || gfMod(465, (c2 shl 1) or 1) == 0
    }

    data class Frame(
        val type: String,
        val ok: Boolean = false,
        val corrected: Int = 0,
        val satId: Int = -1,
        val beamId: Int = -1,
        val lat: Double? = null,
        val lon: Double? = null,
        val altKm: Double? = null,
        val paged: Int = 0,
        val unixTime: Double? = null,
        val ric: Int = -1,
        val seq: Int = -1,
        val block: Int = -1,
        val blocks: Int = -1,
        val text: String? = null,
        val raw: String? = null,
        val checksum: Int = -1,
        val numeric: Boolean = false,
    )

    /** One burst's bits after the unique word, in the toolkit's order. */
    fun decode(d: ByteArray, refUnix: Double = System.currentTimeMillis() / 1000.0): Frame {
        if (d.size < 64) return Frame("short")
        return when (classify(d)) {
            Kind.Ra -> decodeRa(d)
            Kind.Bc -> decodeBc(d, refUnix)
            Kind.Msg -> decodeMsg(d)
            Kind.Lw -> Frame("LCW", ok = true)
            Kind.None -> Frame("unknown")
        }
    }

    private fun decodeRa(d: ByteArray): Frame {
        val blk = ArrayList(deInt3(d, 96))
        var p = 96
        while (p + 64 <= d.size) { val (o, e) = deInt2(d, p, 64); blk += o; blk += e; p += 64 }
        while (blk.size >= 5 && isFill(blk[blk.size - 2], blk.last())) { blk.removeAt(blk.size - 1); blk.removeAt(blk.size - 1) }
        val (b, fixed) = ecc(blk, BCH1207)
        if (b.size < 63) return Frame("IRA", corrected = fixed)
        val pos = IntArray(3) { var v = rd(b, 13 + 12 * it, 12); if (v >= 2048) v -= 4096; v }
        val x = pos[0].toDouble(); val y = pos[1].toDouble(); val z = pos[2].toDouble()
        val r = sqrt(x * x + y * y + z * z) * 4
        var n = 0
        for (i in 0 until (b.size - 63) / 42) {
            if ((0 until 42).all { b[63 + 42 * i + it].toInt() == 1 }) break
            n++
        }
        // after corrections it must also look like a ring alert: interval 48, a position near the Earth
        val plausible = fixed == 0 || (rd(b, 49, 7) == 48 && r in 6300.0..8200.0)
        return Frame(
            "IRA", ok = plausible, corrected = fixed, satId = rd(b, 0, 7), beamId = rd(b, 7, 6),
            lat = atan2(z, hypot(x, y)) * 180 / PI, lon = atan2(y, x) * 180 / PI, altKm = r - 6378 + 23, paged = n,
        )
    }

    private val ERA = doubleArrayOf(1173325821.0, 1399818235.0, 1739556857.0)
    private const val ERA2 = 1425405600.0
    private const val ERA3 = 1768414080.0

    /** Iridium time: a 32-bit count of 90 ms frames from one of three epochs, the one nearest [ref]. */
    fun timeFromLbfc(lbfc: Long, ref: Double): Double = ERA.map { it + lbfc * 0.09 }.minByOrNull { abs(it - ref) }!!
    fun lbfcFromTime(t: Double): Long { val era = if (t >= ERA3) ERA[2] else if (t >= ERA2) ERA[1] else ERA[0]; return Math.round((t - era) / 0.09) and 0xFFFFFFFFL }

    private fun decodeBc(d: ByteArray, ref: Double): Frame {
        val (h, e) = BCH29.repair(rd(d, 0, 6), 6) ?: return Frame("IBC")
        val blk = ArrayList<ByteArray>()
        var p = 6
        while (p + 64 <= d.size && p < 262) { val (o, ev) = deInt2(d, p, 64); blk += o; blk += ev; p += 64 }
        val (b, fixed) = ecc(blk, BCH1207)
        if (b.size < 84) return Frame("IBC", corrected = fixed + e)
        if (h shr 4 != 0) return Frame("IBC", ok = true, corrected = fixed + e)
        val beam = rd(b, 7, 6)
        val ok = fixed + e == 0 || (beam <= 47 && rd(b, 42, 6) <= 2)
        val time = if (rd(b, 42, 6) == 1) timeFromLbfc(rdU(b, 52, 32), ref) else null
        return Frame("IBC", ok = ok, corrected = fixed + e, satId = rd(b, 0, 7), beamId = beam, unixTime = time)
    }

    private fun printable(s: String) = s.map { if (it == '\n' || it.code in 32..126) it else '?' }.joinToString("")

    fun msgChecksum7(s: String): Int { var c = 0; for (x in s) c = (c + x.code) % 128; return c.inv() and 127 }

    private fun decodeMsg(d: ByteArray): Frame {
        val blk = ArrayList<ByteArray>()
        var p = 32
        while (p + 64 <= d.size) { val (o, e) = deInt2(d, p, 64); blk += o; blk += e; p += 64 }
        while (blk.size >= 3 && isFill(blk[blk.size - 2], blk.last())) { blk.removeAt(blk.size - 1); blk.removeAt(blk.size - 1) }
        if (blk.isEmpty()) return Frame("IMS")
        val (data0, fixed) = ecc(blk, BCH1897)
        val no = Frame("IMS", corrected = fixed)
        if (data0.isEmpty()) return no
        var b21 = (0 until data0.size / 21).map { data0.copyOfRange(21 * it, 21 * it + 21) }.toMutableList()
        val h = b21[0]
        if (rd(h, 1, 4) != 0) return no
        val bchBlocks = rd(h, 15, 4)
        if (bchBlocks < 2 || bchBlocks * 2 > b21.size) return no
        b21 = b21.subList(1, bchBlocks * 2).toMutableList()
        if (h[0].toInt() == 1) { if (b21.size < 2) return no; b21 = b21.drop(if (b21.size >= 4) 4 else 2).toMutableList() }
        for (t in 0..1) {
            if (b21.isEmpty() || b21.last()[0].toInt() == 0) break
            if (b21.last().any { it.toInt() == 0 }) return no
            b21.removeAt(b21.size - 1)
        }
        if (b21.size < 3) return no.copy(ok = true)
        val rest = b21.flatMap { it.drop(1) }.toByteArray()
        if (rest.size <= 27 + 16) return no
        var ric = 0
        for (i in 0 until 22) ric = ric or (rest[i].toInt() shl i)
        val fmt = rd(rest, 22, 5)
        val seq = rd(rest, 27, 6)
        if (rd(rest, 33, 4) != 0) return no
        val bl = b21.drop(1)
        var v = 0
        for (i in 0 until 3) v = v or (bl[0][18 + i].toInt() shl i)
        for (i in 0 until 7) v = v or (bl[1][1 + i].toInt() shl (3 + i))
        var sum = 0
        bl.forEachIndexed { i, x -> if (i != 1) sum += rd(x, 0, 8); sum += rd(x, 8, 8); if (i != 0) sum += rd(x, 16, 5) }
        val crcOk = (v + sum) % 1024 == 1023
        val data = rest.copyOfRange(43, rest.size)
        if (data.size < 5) return no
        when (fmt) {
            5 -> {
                var o = 5; var ctr = 0; var ctrMax = 0
                if (data[4].toInt() == 1) {
                    val lfl = rd(data, 5, 4)
                    if (lfl == 0 || lfl > 2 || data.size < 9 + 2 * lfl) return no
                    ctr = rd(data, 9, lfl); ctrMax = rd(data, 9 + lfl, lfl); o = 9 + 2 * lfl
                }
                if (data.size < o + 8 || data[o].toInt() != 0) return no
                val cs = rd(data, o + 1, 7)
                o += 8
                val raw = StringBuilder(); var etx = false; var bad = false
                var i = o
                while (i + 7 <= data.size) { val c = rd(data, i, 7); if (c == 3) etx = true else if (etx) bad = true; raw.append(c.toChar()); i += 7 }
                val txt = raw.toString().trimEnd('\u0003')
                return Frame("MSG", ok = crcOk && !bad, corrected = fixed, ric = ric, seq = seq, block = ctr, blocks = ctrMax + 1, text = printable(txt), raw = raw.toString(), checksum = cs)
            }
            3 -> {
                val sb = StringBuilder()
                var k = 1
                while (k + 4 <= data.size) { sb.append("0123456789abcdef"[rd(data, k, 4)]); k += 4 }
                val digits = sb.toString().trimEnd('c')
                return Frame("MSG", ok = true, corrected = fixed, ric = ric, seq = seq, block = 0, blocks = 1, text = digits, raw = digits, numeric = true)
            }
        }
        return no.copy(ok = true)
    }

    /** One pager message put together from its parts. */
    data class PagerMessage(val ric: Int, val seq: Int, val text: String)

    /** Joins the parts of pager messages; a message is given once its parts are all in and its checksum matches. */
    class MsgAssembler {
        private class Msg(val csum: Int, val parts: Array<String?>, var time: Double, var sent: Boolean = false)
        private val buf = HashMap<String, Msg>()

        fun feed(f: Frame, now: Double): PagerMessage? {
            buf.entries.removeAll { now - it.value.time > 2000 }
            if (f.type != "MSG" || !f.ok || f.blocks < 1 || f.block !in 0 until f.blocks) return null
            if (f.numeric) return PagerMessage(f.ric, f.seq, f.text ?: "").takeIf { it.text.isNotEmpty() && it.text.all(Char::isDigit) }
            val key = "${f.ric} ${f.seq}"
            var m = buf[key]
            if (m != null && (m.csum != f.checksum || f.block >= m.parts.size)) { buf.remove(key); m = null }
            if (m == null) { m = Msg(f.checksum, arrayOfNulls(f.blocks), now); buf[key] = m }
            m.parts[f.block] = f.raw
            if (m.sent || m.parts.any { it == null }) return null
            val text = m.parts.joinToString("").trimEnd('\u0003')
            if (msgChecksum7(text) != m.csum) return null
            m.sent = true
            return PagerMessage(f.ric, f.seq, printable(text))
        }
    }

    // ---- builders (test signals), in the toolkit's order

    private fun putBlock32(out: ArrayList<Byte>, data21: Int, b: Bch) { val cw = b.encode(data21); out.wr(cw.toLong(), 31); out += (Integer.bitCount(cw) and 1).toByte() }
    private fun group64(d42: ByteArray, off: Int, b: Bch): ByteArray {
        val o = ArrayList<Byte>(); val e = ArrayList<Byte>()
        putBlock32(o, rd(d42, off, 21), b); putBlock32(e, rd(d42, off + 21, 21), b)
        return inInt2(o.toByteArray(), e.toByteArray())
    }

    /** A ring alert: satellite, beam, position (geocentric latitude) and the number of pages. */
    fun buildIra(satId: Int, beamId: Int, lat: Double, lon: Double, altKm: Double, pages: Int = 0): ByteArray {
        val r = (altKm + 6378 - 23) / 4; val la = lat * PI / 180; val lo = lon * PI / 180
        fun q(v: Double) = v.coerceIn(-2047.0, 2047.0).roundToInt() and 0xFFF
        val b = ArrayList<Byte>()
        b.wr(satId.toLong() and 127, 7); b.wr(beamId.toLong() and 63, 6)
        b.wr(q(r * cos(la) * cos(lo)).toLong(), 12); b.wr(q(r * cos(la) * sin(lo)).toLong(), 12); b.wr(q(r * sin(la)).toLong(), 12)
        b.wr(48, 7); b.wr(1, 1); b.wr(0, 1); b.wr(7, 5)
        val np = pages.coerceAtMost(12)
        for (i in 0 until np) { b.wr(0x10000000L + i, 32); b.wr(0, 2); b.wr(2, 5); b.wr(0, 3) }
        var groups = np
        if (np < 12) { b.wr(0xFFFFFFFFL, 32); b.wr(0x3FF, 10); groups++ }
        val bb = b.toByteArray()
        val blk = List(3) { val o = ArrayList<Byte>(); putBlock32(o, rd(bb, 21 * it, 21), BCH1207); o.toByteArray() }
        val d = ArrayList<Byte>()
        d += inInt3(blk[0], blk[1], blk[2]).toList()
        for (g in 0 until groups) d += group64(bb, 63 + 42 * g, BCH1207).toList()
        for (g in groups until 12) d += inInt2(FILL_A, FILL_B).toList()
        return d.toByteArray()
    }

    /** A broadcast frame carrying the Iridium time. */
    fun buildIbc(satId: Int, beamId: Int, unixTime: Double): ByteArray {
        val b = ArrayList<Byte>()
        b.wr(satId.toLong() and 127, 7); b.wr(beamId.toLong() and 63, 6)
        b.wr(0, 3); b.wr(0xFFFF, 16); b.wr(22, 5); b.wr(2, 3); b.wr(0, 2)
        b.wr(1, 6); b.wr(0, 4); b.wr(lbfcFromTime(unixTime), 32)
        repeat(2) { b.wr(7, 3); b.wr(0, 16); b.wr(0, 16); b.wr(0, 7) }
        val bb = b.toByteArray()
        val d = ArrayList<Byte>()
        d.wr(0, 6)
        for (g in 0 until 4) d += group64(bb, 42 * g, BCH1207).toList()
        return d.toByteArray()
    }

    /** A one-part ASCII pager message. */
    fun buildMsg(ric: Int, seq: Int, text: String): ByteArray {
        val r = ArrayList<Byte>()
        for (i in 0 until 22) r += ((ric shr i) and 1).toByte()
        r.wr(5, 5); r.wr(seq.toLong() and 63, 6); r.wr(0, 4); r.wr(0, 6)
        r.wr(0, 4); r += 0; r += 0
        r.wr(msgChecksum7(text).toLong(), 7)
        for (c in text) r.wr(c.code.toLong() and 127, 7)
        val pad = (20 - r.size % 20) % 20
        repeat(pad / 7) { r.wr(3, 7) }
        repeat(pad % 7) { r += 1 }
        val nd = r.size / 20
        // the 10-bit packet checksum into r[37..46]
        var sum = 0
        for (i in 1 until nd) {
            val bl = byteArrayOf(0) + r.subList(20 * i, 20 * (i + 1)).toByteArray()
            val k = i - 1
            if (k != 1) sum += rd(bl, 0, 8)
            sum += rd(bl, 8, 8)
            if (k != 0) sum += rd(bl, 16, 5)
        }
        val cv = (1023 - sum % 1024) % 1024
        for (i in 0 until 10) r[37 + i] = ((cv shr i) and 1).toByte()
        val trailers = if ((1 + nd + 1) and 1 != 0) 2 else 1
        val total = 1 + nd + trailers
        val blocks = ArrayList<Byte>()
        blocks.wr(0, 5); blocks.wr((1 + seq % 14).toLong(), 4); blocks.wr(((ric xor seq) % 48).toLong(), 6); blocks.wr((total / 2).toLong() and 15, 4); blocks.wr(0, 2)
        for (i in 0 until nd) { blocks += 0; blocks += r.subList(20 * i, 20 * (i + 1)) }
        repeat(trailers) { repeat(21) { blocks += 1 } }
        val bb = blocks.toByteArray()
        val d = ArrayList<Byte>(HDR_MSG.toList())
        var g = 0
        while (g * 42 < bb.size) { d += group64(bb, 42 * g, BCH1897).toList(); g++ }
        return d.toByteArray()
    }
}

/** One frame heard: where (Hz), how strong (dB over the floor) and what. */
data class IridiumHeard(val hz: Long, val db: Double, val frame: Iridium.Frame, val message: Iridium.PagerMessage? = null)

/**
 * The receiver: 2 MS/s around the top of the Iridium band, bursts found by the power of 20 kHz slices, each one
 * mixed to 0 Hz (its centre measured from its own spectrum), brought to 4 samples a symbol, matched filtered, the
 * carrier's residual turn taken from the fourth power of the symbol steps, then DQPSK from the unique word on.
 */
class IridiumReceiver(private val centerHz: Long, private val onFrame: (IridiumHeard) -> Unit) {
    private val rate = SAMPLE_RATE.toDouble()
    private val ringR = FloatArray(RING); private val ringI = FloatArray(RING)
    private var n = 0L
    private var fill = 0
    private val fft = Fft(FFT)
    private val fr = FloatArray(FFT); private val fi = FloatArray(FFT)
    private val win = FloatArray(FFT) { (0.5 - 0.5 * cos(2 * PI * it / FFT)).toFloat() }
    private val chOff: DoubleArray
    private val floorDb: DoubleArray
    private val startAt: LongArray
    private val quiet: IntArray
    private val peakDb: DoubleArray
    private val lp = kaiserLowPass(31, 24_000.0 / 200_000.0)
    private val rrc = rrcTaps(4.0, 0.4, 5)
    private val recent = HashMap<Int, Long>()
    private val assembler = Iridium.MsgAssembler()
    var bursts = 0
        private set

    init {
        val offs = ArrayList<Double>()
        var o = -900_000.0
        while (o <= 900_000.0) { if (abs(o) > 20_000) offs += o; o += STEP }
        chOff = offs.toDoubleArray()
        floorDb = DoubleArray(chOff.size) { -200.0 }
        startAt = LongArray(chOff.size) { -1 }
        quiet = IntArray(chOff.size)
        peakDb = DoubleArray(chOff.size)
    }

    fun feed(buf: ByteArray, len: Int) {
        val k = len / 2
        val re = FloatArray(k); val im = FloatArray(k)
        for (i in 0 until k) { re[i] = buf[2 * i] / 128f; im[i] = buf[2 * i + 1] / 128f }
        feedComplex(re, im, k)
    }

    fun feedComplex(re: FloatArray, im: FloatArray, count: Int) {
        for (i in 0 until count) {
            ringR[(n and MASK).toInt()] = re[i]; ringI[(n and MASK).toInt()] = im[i]
            n++
            if (++fill == FFT) { fill = 0; block() }
        }
    }

    private fun block() {
        for (k in 0 until FFT) { val idx = ((n - FFT + k) and MASK).toInt(); fr[k] = ringR[idx] * win[k]; fi[k] = ringI[idx] * win[k] }
        fft.forward(fr, fi)
        val binHz = rate / FFT
        val ended = ArrayList<Triple<Int, Long, Double>>()
        for (c in chOff.indices) {
            var p = 0.0; var cnt = 0
            val lo = ((chOff[c] - 10_000) / binHz).roundToInt(); val hi = ((chOff[c] + 10_000) / binHz).roundToInt()
            for (b in lo..hi) { val j = ((b % FFT) + FFT) % FFT; p += fr[j] * fr[j] + fi[j] * fi[j]; cnt++ }
            val db = 10 * log10(p / cnt + 1e-20)
            if (floorDb[c] < -199) floorDb[c] = db
            if (startAt[c] < 0) {
                if (db > floorDb[c] + 9) { startAt[c] = n - 3 * FFT; quiet[c] = 0; peakDb[c] = db }
                else floorDb[c] += (db - floorDb[c]) * (if (db < floorDb[c]) 0.2 else 0.01)
            } else {
                if (db < floorDb[c] + 5) {
                    if (++quiet[c] >= 3) { ended += Triple(c, startAt[c], peakDb[c] - floorDb[c]); startAt[c] = -1 }
                } else { quiet[c] = 0; if (db > peakDb[c]) peakDb[c] = db }
                if (startAt[c] >= 0 && n - startAt[c] > MAX_BURST) { ended += Triple(c, startAt[c], peakDb[c] - floorDb[c]); startAt[c] = -1 }
            }
        }
        // a burst lights several slices: the strongest first, and a slice beside one already read in the same time is left
        val done = ArrayList<Pair<Double, LongRange>>()
        for ((c, s, db) in ended.sortedByDescending { it.third }) {
            if (done.any { abs(it.first - chOff[c]) < 45_000 && s in it.second }) continue
            if (n - s < 2_000 || s < n - RING + 1) continue
            val f = burst(chOff[c], s, n, db)
            if (f != null) done += f to (s - 4 * FFT..n)
        }
    }

    /** Demodulates one burst near [off] Hz; the centre it was read at, or null. */
    private fun burst(off: Double, from: Long, to: Long, db: Double): Double? {
        bursts++
        val len = (to - from).toInt()
        val centre = centreOf(off, from, len)
        // to 0 Hz, mean of 10 (200 kS/s), then a low-pass and every 2nd sample: 100 kS/s, 4 samples a symbol
        val w = -2 * PI * centre / rate
        val m1 = len / 10
        val ar = FloatArray(m1); val ai = FloatArray(m1)
        var ph = 0.0
        for (k in 0 until m1 * 10) {
            val idx = ((from + k) and MASK).toInt()
            val cr = cos(ph).toFloat(); val sn = sin(ph).toFloat(); ph += w
            ar[k / 10] += ringR[idx] * cr - ringI[idx] * sn; ai[k / 10] += ringR[idx] * sn + ringI[idx] * cr
        }
        val m2 = m1 / 2
        val br = FloatArray(m2); val bi = FloatArray(m2)
        for (k in 0 until m2) { var yr = 0f; var yi = 0f; for (t in lp.indices) { val j = 2 * k - t; if (j >= 0) { yr += ar[j] * lp[t]; yi += ai[j] * lp[t] } }; br[k] = yr; bi[k] = yi }
        val half = rrc.size / 2
        val zr = FloatArray(m2); val zi = FloatArray(m2)
        for (k in 0 until m2) { var yr = 0f; var yi = 0f; for (t in rrc.indices) { val j = k + t - half; if (j in 0 until m2) { yr += br[j] * rrc[t]; yi += bi[j] * rrc[t] } }; zr[k] = yr; zi[k] = yi }
        val bitsOut = demodSymbols(zr, zi) ?: return null
        val f = Iridium.decode(bitsOut)
        if (!f.ok) return null
        val key = bitsOut.copyOf(minOf(bitsOut.size, 200)).contentHashCode() xor f.hashCode()
        recent.entries.removeAll { n - it.value > SAMPLE_RATE }
        if (recent.put(key, n) != null) return centre
        val msg = assembler.feed(f, n / rate)
        onFrame(IridiumHeard(centerHz + centre.toLong(), db, f, msg))
        return centre
    }

    /** The burst's centre from its own spectrum: the power-weighted mean over ±40 kHz of where it was found. */
    private fun centreOf(off: Double, from: Long, len: Int): Double {
        val acc = DoubleArray(FFT)
        var seg = 0
        var s = 0
        while (s + FFT <= len && seg < 32) {
            for (k in 0 until FFT) { val idx = ((from + s + k) and MASK).toInt(); fr[k] = ringR[idx] * win[k]; fi[k] = ringI[idx] * win[k] }
            fft.forward(fr, fi)
            for (k in 0 until FFT) acc[k] += (fr[k] * fr[k] + fi[k] * fi[k]).toDouble()
            s += FFT; seg++
        }
        val binHz = rate / FFT
        val lo = ((off - 40_000) / binHz).roundToInt(); val hi = ((off + 40_000) / binHz).roundToInt()
        val vals = (lo..hi).map { acc[((it % FFT) + FFT) % FFT] }
        val floor = vals.sorted()[vals.size / 5]
        var sw = 0.0; var sf = 0.0
        for ((i, b) in (lo..hi).withIndex()) { val p = (vals[i] - floor).coerceAtLeast(0.0); sw += p; sf += p * b * binHz }
        return if (sw > 0) sf / sw else off
    }

    /** Symbols at 4 samples each: timing, residual carrier turn, the unique word, then the bits in the toolkit's order. */
    private fun demodSymbols(zr: FloatArray, zi: FloatArray): ByteArray? {
        var bestPh = 0; var bestMag = -1.0; var bestRot = 0.0
        val mags = DoubleArray(4)
        for (ph in 0 until 4) {
            var sr = 0.0; var si = 0.0
            var k = ph + 4
            while (k < zr.size) {
                val dr = zr[k] * zr[k - 4] + zi[k] * zi[k - 4]; val di = zi[k] * zr[k - 4] - zr[k] * zi[k - 4]
                // the fourth power of the step, weighted by its size
                val a = atan2(di, dr) * 4; val m = hypot(dr, di)
                sr += m * cos(a); si += m * sin(a)
                k += 4
            }
            val mag = hypot(sr, si)
            mags[ph] = mag
            if (mag > bestMag) { bestMag = mag; bestPh = ph; bestRot = atan2(si, sr) / 4 }
        }
        // Between the four phases: the peak of a parabola through the best one and its neighbours.
        val ma = mags[(bestPh + 3) and 3]; val mc = mags[(bestPh + 1) and 3]
        val den = ma - 2 * bestMag + mc
        val frac = if (den < 0) (0.5 * (ma - mc) / den).coerceIn(-0.5, 0.5) else 0.0
        val t0 = bestPh + frac + (if (bestPh + frac < 0) 4 else 0)
        val ns = ((zr.size - 1 - t0) / 4).toInt()
        val sr0 = FloatArray(maxOf(0, ns)); val si0 = FloatArray(sr0.size)
        for (s in sr0.indices) {
            val t = t0 + 4 * s; val i = t.toInt(); val mu = (t - i).toFloat()
            sr0[s] = zr[i] + (zr[i + 1] - zr[i]) * mu; si0[s] = zi[i] + (zi[i + 1] - zi[i]) * mu
        }
        if (ns < 40) return null
        val steps = IntArray(ns)
        val pow = FloatArray(ns)
        // Coherent decisions, then the steps between them: the symbols with the carrier's turn taken off, their phase
        // from the fourth power over [PHASE_WINDOW] symbols around each (Viterbi and Viterbi, unwrapped from one window
        // to the next). Each symbol is so judged against a phase averaged over many, not against the noisy symbol before
        // it as differential detection does: some 2 dB less signal for the same errors. A slip of the quarter-turn
        // estimate costs one step, as a wrong step would.
        val yr = FloatArray(ns); val yi = FloatArray(ns)
        val qr = DoubleArray(ns + 1); val qi = DoubleArray(ns + 1)
        // The turn per symbol measured again, finer: from the fourth powers of symbols eight apart, after the first estimate.
        var rot = bestRot
        run {
            val pr = DoubleArray(ns); val pi = DoubleArray(ns)
            for (s in 0 until ns) {
                val c = cos(-rot * s); val sn = sin(-rot * s)
                val a = sr0[s] * c - si0[s] * sn; val b = sr0[s] * sn + si0[s] * c
                val m = sqrt(a * a + b * b) + 1e-20
                val ur = a / m; val ui = b / m
                val u2r = ur * ur - ui * ui; val u2i = 2 * ur * ui
                pr[s] = m * (u2r * u2r - u2i * u2i); pi[s] = m * (2 * u2r * u2i)
            }
            var sr = 0.0; var si = 0.0
            for (s in FINE_LAG until ns) { sr += pr[s] * pr[s - FINE_LAG] + pi[s] * pi[s - FINE_LAG]; si += pi[s] * pr[s - FINE_LAG] - pr[s] * pi[s - FINE_LAG] }
            rot += atan2(si, sr) / (4 * FINE_LAG)
        }
        for (s in 0 until ns) {
            val c = cos(-rot * s); val sn = sin(-rot * s)
            val a = (sr0[s] * c - si0[s] * sn).toFloat(); val b = (sr0[s] * sn + si0[s] * c).toFloat()
            yr[s] = a; yi[s] = b
            pow[s] = a * a + b * b
            // The fourth power with the size of the symbol kept (|y|·(y/|y|)⁴): strong symbols count more, not quartically.
            val m = sqrt(pow[s].toDouble()) + 1e-20
            val ur = a / m; val ui = b / m
            val u2r = ur * ur - ui * ui; val u2i = 2 * ur * ui
            qr[s + 1] = qr[s] + m * (u2r * u2r - u2i * u2i); qi[s + 1] = qi[s] + m * (2 * u2r * u2i)
        }
        var prevPhi = Double.NaN
        var prevQ = 0
        for (s in 0 until ns) {
            val lo = maxOf(0, s - PHASE_WINDOW / 2); val hi = minOf(ns, s + PHASE_WINDOW / 2 + 1)
            // Constellation points at 45° + 90° m: their fourth power points to 180°, so the angle is taken off that.
            var phi = (atan2(-(qi[hi] - qi[lo]), -(qr[hi] - qr[lo]))) / 4
            if (!prevPhi.isNaN()) {
                while (phi - prevPhi > PI / 4) phi -= PI / 2
                while (phi - prevPhi < -PI / 4) phi += PI / 2
            }
            prevPhi = phi
            val q = Math.floorMod((atan2(yi[s].toDouble(), yr[s].toDouble()) - phi - PI / 4).let { (it / (PI / 2)).roundToInt() }, 4)
            if (s > 0) steps[s] = Math.floorMod(q - prevQ, 4)
            prevQ = q
        }
        // the unique word as steps: from the preamble's index 0 into UW[0], then UW[i] − UW[i−1]
        val uw = IntArray(12) { if (it == 0) Iridium.UW_DL[0] else (Iridium.UW_DL[it] - Iridium.UW_DL[it - 1] + 4) % 4 }
        var at = -1; var bestD = 99
        for (p in 1..minOf(ns - 13, 160)) {
            var d = 0
            for (i in 0 until 12) { val e = abs(steps[p + i] - uw[i]); d += if (e == 3) 1 else e; if (d > 2) break }
            if (d < bestD) { bestD = d; at = p; if (d == 0) break }
        }
        if (at < 0 || bestD > 2) return null
        // the burst ends where the symbols fade
        val ref = pow.copyOfRange(at, minOf(ns, at + 40)).average().toFloat()
        var end = ns
        var low = 0
        for (s in at + 12 until ns) { if (pow[s] < 0.15f * ref) { if (++low >= 3) { end = s - 2; break } } else low = 0 }
        val first = at + 12
        if (end - first < 32) return null
        val out = ByteArray(2 * (end - first))
        for (s in first until end) {
            val p = Iridium.pairOf(steps[s])
            out[2 * (s - first)] = (p and 1).toByte(); out[2 * (s - first) + 1] = (p shr 1).toByte()   // the toolkit's order
        }
        return out
    }

    companion object {
        const val SAMPLE_RATE = 2_000_000
        /** Tuned below the simplex channels (ring alerts at 1626.27 MHz, pagers 1626.4–1626.5), the DC spike out of them. */
        const val CENTER_HZ = 1_625_750_000L
        private const val FFT = 512
        private const val STEP = 20_833.333
        private const val RING = 1 shl 20
        private const val MASK = (RING - 1).toLong()
        private const val MAX_BURST = 70_000L
        /** Symbols the carrier phase is averaged over (about 1.3 ms). */
        private const val PHASE_WINDOW = 32
        private const val FINE_LAG = 8

        /** Root raised cosine taps, unit energy. */
        fun rrcTaps(sps: Double, alpha: Double, halfSpan: Int): FloatArray {
            val half = kotlin.math.ceil(halfSpan * sps).toInt()
            val h = DoubleArray(2 * half + 1) { i ->
                val t = (i - half) / sps
                when {
                    abs(t) < 1e-9 -> 1 - alpha + 4 * alpha / PI
                    abs(abs(4 * alpha * t) - 1) < 1e-9 -> alpha / sqrt(2.0) * ((1 + 2 / PI) * sin(PI / (4 * alpha)) + (1 - 2 / PI) * cos(PI / (4 * alpha)))
                    else -> (sin(PI * t * (1 - alpha)) + 4 * alpha * t * cos(PI * t * (1 + alpha))) / (PI * t * (1 - (4 * alpha * t) * (4 * alpha * t)))
                }
            }
            val g = 1 / sqrt(h.sumOf { it * it })
            return FloatArray(h.size) { (h[it] * g).toFloat() }
        }

        /**
         * A downlink burst at [sps] samples a symbol: 16 preamble symbols, the unique word, then [bits] (toolkit order),
         * RRC shaped. Complex samples.
         */
        fun modulate(bits: ByteArray, sps: Int): Pair<FloatArray, FloatArray> {
            val sym = ArrayList<Int>()
            repeat(16) { sym += 0 }
            Iridium.UW_DL.forEach { sym += it }
            var cur = Iridium.UW_DL.last()
            var i = 0
            while (i + 1 < bits.size) { cur = (cur + Iridium.stepOf(bits[i + 1].toInt(), bits[i].toInt())) and 3; sym += cur; i += 2 }
            val h = rrcTaps(sps.toDouble(), 0.4, 5)
            val n = (sym.size + 12) * sps
            val re = FloatArray(n); val im = FloatArray(n)
            for ((k, s) in sym.withIndex()) {
                val a = PI / 4 + PI / 2 * s
                val c = cos(a).toFloat(); val d = sin(a).toFloat()
                val at = (k + 6) * sps - h.size / 2
                for (t in h.indices) { val j = at + t; if (j in 0 until n) { re[j] += c * h[t]; im[j] += d * h[t] } }
            }
            return re to im
        }
    }
}
