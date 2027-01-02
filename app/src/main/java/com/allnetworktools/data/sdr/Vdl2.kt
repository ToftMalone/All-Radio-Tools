// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Kristijonas Adomaitis and OnAir contributors
// Ported to Kotlin from OnAir SDR (https://on-air.dev) and changed for All Radio Tools, 2026.

package com.allnetworktools.data.sdr

import java.util.PriorityQueue
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * VDL Mode 2, the digital datalink of airliners on 136.725 to 136.975 MHz: D8PSK at 10.5 ksymbol/s, bursts with a
 * training sequence, a (25,20)-coded length header, Reed-Solomon (255,249) blocks interleaved column by column, an
 * x^15 + x + 1 scrambler, then HDLC frames (AVLC) carrying ACARS, XID link management and ATN (X.25) packets. Ported
 * from OnAir (core/src/vdl2 and rust/onair_vdl2, GPL-3.0-or-later; facts from ICAO Annex 10 Vol III and Doc 9776).
 */
object Vdl2 {
    const val SYMBOL_RATE = 10_500.0
    const val PREAMBLE = 16
    const val HEADER_BITS = 25
    const val RS_N = 255
    const val RS_K = 249
    /** Training symbols' phases relative to the first, in units of π/4. */
    val preamblePhase = intArrayOf(0, 3, -3, 1, 1, 2, 0, 4, -3, 4, -2, 3, 1, -2, -3, 0)
    /** Phase step (π/4 units) → its three bits, first sent most significant. */
    val grayBits = intArrayOf(0, 1, 3, 2, 6, 7, 5, 4)
    fun stepForBits(b: Int) = grayBits.indexOf(b and 7)

    /** Europe's channels; 136.975 MHz is the common signalling channel. */
    val EuropeHz = listOf(136_725_000L, 136_775_000L, 136_825_000L, 136_875_000L, 136_900_000L, 136_975_000L)
    const val CENTRE_HZ = 136_850_000L

    /** XORs the scrambler sequence over [bits] (one pass scrambles, the same pass descrambles). */
    fun scramble(bits: IntArray, from: Int = 0, to: Int = bits.size) {
        var s = 0x6959
        for (i in from until to) {
            val x = (s xor (s shr 14)) and 1
            s = (s shr 1) or (x shl 14)
            bits[i] = bits[i] xor x
        }
    }

    private val rows = arrayOf("0000000011111111111110000", "0011111100001111111101000", "1100011100110000111100100", "1101101101010011001100010", "0110100111100101010100001").map { it.toInt(2) }
    private val synd = arrayOf(
        "0000000000000000000000000", "0000000000000000000000001", "0000000000000000000000010", "0100000000000000000000100",
        "0000000000000000000000100", "0100000000000000000000010", "1000000000000000000000000", "0100000000000000000000000",
        "0000000000000000000001000", "0010000000000000000000000", "0001000000000000000000000", "0000100000000000000000000",
        "0000010000000000000000000", "1000100000000000000000000", "0000001000000000000000000", "0000000100000000000000000",
        "0000000000000000000010000", "0000000010000000000000000", "0100000000100000000000000", "0000000001000000000000000",
        "0100000001000000000000000", "0000000000100000000000000", "0000000000010000000000000", "1000000010000000000000000",
        "0000000000001000000000000", "0000000000000100000000000", "0000000000000010000000000", "0000000000000001000000000",
        "0000000000000000100000000", "0000000000000000010000000", "0000000000000000001000000", "0000000000000000000100000",
    ).map { it.toInt(2) }

    fun rev(v0: Int, n: Int): Int { var v = v0; var r = 0; repeat(n) { r = (r shl 1) or (v and 1); v = v ushr 1 }; return r }
    private fun par(v: Int) = Integer.bitCount(v) and 1

    fun headerWord(lenBits: Int): Int {
        var w = rev(lenBits and 0x1FFFF, 17) shl 5
        rows.forEachIndexed { i, r -> w = w or (par(w and r) shl (4 - i)) }
        return w
    }

    /** The data length in bits, or -1 when the header is not one. */
    fun headerDecode(word0: Int): Int {
        var word = word0 and ((1 shl 22) - 1)
        var s = 0
        rows.forEachIndexed { i, r -> s = s or (par(word and r) shl (4 - i)) }
        word = word xor synd[s]
        if (word ushr 22 != 0) return -1
        val len = rev((word shr 5) and 0x1FFFF, 17)
        return if (len != 0 && len <= (if (s != 0) 0x1FFF else 0x3FFF)) len else -1
    }

    fun lastFec(n: Int) = when { n < 3 -> 0; n <= 30 -> 2; n <= 67 -> 4; else -> 6 }

    class Layout(val dataOct: Int, val fecOct: Int, val blocks: Int, val lastLen: Int, val lastFec: Int)

    fun layout(lenBits: Int): Layout? {
        val dataOct = (lenBits + 7) / 8
        var blocks = dataOct / RS_K
        var fec = blocks * (RS_N - RS_K)
        var lastLen = dataOct % RS_K
        var lf = 6
        if (lastLen != 0) { blocks++; lf = lastFec(lastLen); fec += lf } else lastLen = RS_K
        return if (dataOct > 0 && fec > 0) Layout(dataOct, fec, blocks, lastLen, lf) else null
    }

    // ---- Reed-Solomon (255,249), field 0x187, first root α^120

    private val exp = IntArray(512)
    private val log = IntArray(256)
    init {
        var x = 1
        for (i in 0 until 255) { exp[i] = x; log[x] = i; x = x shl 1; if (x and 0x100 != 0) x = x xor 0x187 }
        for (i in 255 until 512) exp[i] = exp[i - 255]
    }
    private fun mul(a: Int, b: Int) = if (a != 0 && b != 0) exp[log[a] + log[b]] else 0
    private fun div(a: Int, b: Int) = if (a != 0) exp[(log[a] + 255 - log[b]) % 255] else 0
    private fun pw(e0: Int): Int { var e = e0 % 255; if (e < 0) e += 255; return exp[e] }
    private const val FCR = 120
    private val NONE = IntArray(0)
    /** The least reliable octets of a block, two of them erased, where the other errors must lie. */
    private const val WEAK_OCTETS = 10
    private const val ROOTS = 6
    private val gen: IntArray = run {
        var p = IntArray(ROOTS + 1).also { it[0] = 1 }
        for (deg in 0 until ROOTS) {
            val r = pw(FCR + deg)
            val q = IntArray(ROOTS + 1)
            for (k in 0..deg) { q[k] = q[k] xor p[k]; q[k + 1] = q[k + 1] xor mul(p[k], r) }
            p = q
        }
        p
    }

    fun rsEncode(data: IntArray): IntArray {
        val r = IntArray(ROOTS)
        for (d in data.take(RS_K)) {
            val fb = d xor r[0]
            for (k in 0 until ROOTS - 1) r[k] = r[k + 1] xor mul(fb, gen[k + 1])
            r[ROOTS - 1] = mul(fb, gen[ROOTS])
        }
        return r
    }

    /**
     * Corrects [cw] in place with [nParity] parity octets present (the rest erased), and the octets at [erased] (indices
     * in [cw]) taken as erased too: octets fixed, or -1.
     */
    fun rsDecode(cw: IntArray, nParity0: Int, erased: IntArray = NONE): Int {
        val nParity = nParity0.coerceIn(0, ROOTS)
        val n = RS_N
        val s = IntArray(ROOTS)
        syndromes(cw, s, 0)
        val zero = s.all { it == 0 }
        val nEr = ROOTS - nParity + erased.size
        if (nEr > ROOTS) return -1
        if (zero && nEr == 0) return 0
        val lam = locator(s, nParity, erased)
        val deg = degree(lam)
        if (deg == 0) return if (zero) 0 else -1
        val pos = IntArray(ROOTS)
        if (roots(lam, deg, pos) != deg) return -1
        val om = IntArray(ROOTS)
        for (i in 0 until ROOTS) for (k in 0..minOf(i, deg)) om[i] = om[i] xor mul(lam[k], s[i - k])
        var fixed = 0
        var errors = 0
        for (q in 0 until deg) {
            val j = pos[q]
            val e = n - 1 - j
            val xinv = pw(-e)
            var o = 0
            var xp = 1
            for (omi in om) { o = o xor mul(omi, xp); xp = mul(xp, xinv) }
            var dl = 0
            var k = 1
            while (k <= deg) { dl = dl xor mul(lam[k], pw(-e * (k - 1))); k += 2 }
            if (dl == 0) return -1
            val v = mul(div(o, dl), pw(e * (1 - FCR)))
            if (v != 0 && j < RS_K + nParity) { fixed++; if (j !in erased) errors++ }
            cw[j] = cw[j] xor v
        }
        if (2 * errors + nEr > ROOTS) return -1
        return fixed
    }

    /** The six syndromes of the word [cw], written in [s] from [at] on. */
    internal fun syndromes(cw: IntArray, s: IntArray, at: Int) {
        for (i in 0 until ROOTS) {
            val a = pw(FCR + i)
            var v = 0
            for (c in cw) v = mul(v, a) xor c
            s[at + i] = v
        }
    }

    /** Brings the syndromes in [s] from [at] on to those of the word whose octet [octet] is changed by [by]. */
    internal fun change(s: IntArray, at: Int, octet: Int, by: Int) {
        for (i in 0 until ROOTS) s[at + i] = s[at + i] xor mul(by, pw((FCR + i) * (RS_N - 1 - octet)))
    }

    /** Whether [rsDecode] may find a word near the one of the syndromes [s], all its errors among the [sent] octets or the check's: false is certain. */
    internal fun rsMay(s: IntArray, nParity: Int, sent: Int): Boolean {
        if (s.all { it == 0 }) return true
        val lam = locator(s, nParity, NONE)
        val deg = degree(lam)
        val pos = IntArray(ROOTS)
        return deg > 0 && roots(lam, deg, pos) == deg && (0 until deg).none { pos[it] in sent until RS_K }
    }

    /** The polynomial whose roots are the places of the errors, and of the erased octets. */
    private fun locator(s: IntArray, nParity: Int, erased: IntArray): IntArray {
        val n = RS_N
        val nEr = ROOTS - nParity + erased.size
        var lam = IntArray(ROOTS + 1).also { it[0] = 1 }
        for (e in 0 until nEr) {
            val j = if (e < ROOTS - nParity) RS_K + nParity + e else erased[e - (ROOTS - nParity)]
            val x = pw(n - 1 - j)
            for (k in ROOTS downTo 1) lam[k] = lam[k] xor mul(x, lam[k - 1])
        }
        var b = lam.copyOf()
        var l = nEr
        for (r in nEr + 1..ROOTS) {
            var d = 0
            for (i in 0 until r) d = d xor mul(lam[i], s[r - 1 - i])
            val xb = IntArray(ROOTS + 1)
            for (k in ROOTS downTo 1) xb[k] = b[k - 1]
            if (d == 0) { b = xb; continue }
            val t = IntArray(ROOTS + 1) { lam[it] xor mul(d, xb[it]) }
            if (2 * l < r + nEr) { l = r + nEr - l; b = IntArray(ROOTS + 1) { div(lam[it], d) } } else b = xb
            lam = t
        }
        return lam
    }

    private fun degree(lam: IntArray): Int { var deg = 0; for (k in lam.indices) if (lam[k] != 0) deg = k; return deg }

    /** The octets that [lam] says are wrong, in [pos]: how many, one more than there is room for when it makes no sense. */
    private fun roots(lam: IntArray, deg: Int, pos: IntArray): Int {
        // The power of each term at the octet looked at: the term [k] gains k from one octet to the next.
        val at = IntArray(deg + 1) { if (lam[it] != 0) (log[lam[it]] + it) % 255 else -1 }
        var nr = 0
        for (j in 0 until RS_N) {
            var v = 0
            for (k in 0..deg) {
                val e = at[k]
                if (e < 0) continue
                v = v xor exp[e]
                at[k] = if (e + k >= 255) e + k - 255 else e + k
            }
            if (v == 0) { if (nr == ROOTS) return ROOTS + 1; pos[nr++] = j }
        }
        return nr
    }

    // ---- burst body

    /** The bits after the training sequence for [dataBits]: header, data and FEC octets (LSB first), scrambled. */
    fun burstBits(dataBits: IntArray): IntArray {
        val l = layout(dataBits.size) ?: return IntArray(0)
        val data = IntArray(l.dataOct)
        for (i in dataBits.indices) data[i / 8] = data[i / 8] or ((dataBits[i] and 1) shl (i % 8))
        val rows = Array(l.blocks) { IntArray(RS_N) }
        for (i in 0 until l.dataOct) rows[i / RS_K][i % RS_K] = data[i]
        for (r in rows) rsEncode(r).copyInto(r, RS_K)
        val out = ArrayList<Int>()
        val hw = headerWord(dataBits.size)
        for (b in 24 downTo 0) out += (hw shr b) and 1
        fun octet(v: Int) { for (b in 0 until 8) out += (v shr b) and 1 }
        for (c in 0 until RS_K) for (r in 0 until l.blocks) { if (r == l.blocks - 1 && c >= l.lastLen) continue; octet(rows[r][c]) }
        val fecRows = if (l.lastFec != 0) l.blocks else l.blocks - 1
        for (c in 0 until RS_N - RS_K) for (r in 0 until fecRows) { if (r == l.blocks - 1 && c >= l.lastFec) continue; octet(rows[r][RS_K + c]) }
        return out.toIntArray().also { scramble(it) }
    }

    /**
     * Descrambled bits after the header → the data bits, every block corrected; null when one cannot be. With [rel], how
     * reliably each bit was read, a block with too many errors is decoded again with its two least reliable octets taken
     * as erasures (an erasure costs half an error, so up to four octets are mended instead of three).
     */
    fun burstData(bits: IntArray, from: Int, l: Layout, lenBits: Int, rel: FloatArray? = null): IntArray? {
        if (l.blocks > 70) return null
        fun octet(at: Int): Int { var v = 0; for (b in 0 until 8) v = v or ((bits.getOrElse(from + at + b) { 0 } and 1) shl b); return v }
        fun octetRel(at: Int): Float { var m = Float.MAX_VALUE; for (b in 0 until 8) m = minOf(m, rel!!.getOrElse(from + at + b) { 0f }); return m }
        val rows = Array(l.blocks) { IntArray(RS_N) }
        val rowRel = if (rel != null) Array(l.blocks) { FloatArray(RS_N) { Float.MAX_VALUE } } else null
        var k = 0
        for (c in 0 until RS_K) for (r in 0 until l.blocks) {
            if (r == l.blocks - 1 && c >= l.lastLen) continue
            rowRel?.let { it[r][c] = octetRel(8 * k) }
            rows[r][c] = octet(8 * k++)
        }
        val fecRows = if (l.lastFec != 0) l.blocks else l.blocks - 1
        for (c in 0 until RS_N - RS_K) for (r in 0 until fecRows) {
            if (r == l.blocks - 1 && c >= l.lastFec) continue
            rowRel?.let { it[r][RS_K + c] = octetRel(8 * k) }
            rows[r][RS_K + c] = octet(8 * k++)
        }
        for (r in 0 until l.blocks) {
            val np = if (r == l.blocks - 1) l.lastFec else 6
            if (np == 0) continue
            // The short last block's unsent octets are zeros: a decoding that changes one is wrong.
            val sent = if (r == l.blocks - 1) l.lastLen else RS_K
            fun fits(row: IntArray): Boolean { for (c in sent until RS_K) if (row[c] != 0) return false; return true }
            val raw = rows[r].copyOf()
            if (rsDecode(rows[r], np) >= 0 && fits(rows[r])) continue
            val rr = rowRel?.get(r)
            var ok = false
            if (rr != null) {
                val present = ((0 until sent) + (RS_K until RS_K + np)).sortedBy { rr[it] }
                if (np >= 4) {
                    val row = raw.copyOf()
                    val weak = present.take(WEAK_OCTETS)
                    // Two erasures leave room for two errors in a full block (four octets mended), but only one in the
                    // short last block with four or five parity octets, whose unsent ones are erasures already (three
                    // mended). The errors must fall among the least reliable octets too, as real errors do, which a wrong
                    // decoding (its changes spread over the block) seldom does.
                    if (rsDecode(row, np, weak.take(2).toIntArray()) >= 0 && fits(row) &&
                        (0 until RS_K + np).all { it in weak || row[it] == raw[it] }
                    ) { row.copyInto(rows[r]); ok = true }
                }
            }
            if (!ok) return null
        }
        val out = IntArray(lenBits)
        var n = 0
        for (r in 0 until l.blocks) {
            val cnt = if (r == l.blocks - 1) l.lastLen else RS_K
            for (c in 0 until cnt) for (b in 0 until 8) if (n < lenBits) out[n++] = (rows[r][c] shr b) and 1
        }
        return out
    }

    // ---- HDLC and AVLC

    private fun crcReg(p: IntArray, n: Int): Int {
        var c = 0xFFFF
        for (i in 0 until n) { c = c xor p[i]; repeat(8) { c = if (c and 1 != 0) (c ushr 1) xor 0x8408 else c ushr 1 } }
        return c
    }
    fun fcs(p: IntArray) = crcReg(p, p.size).inv() and 0xFFFF
    fun fcsOk(p: IntArray) = p.size >= 2 && crcReg(p, p.size) == 0xF0B8

    fun hdlcBits(frames: List<IntArray>): IntArray {
        val out = ArrayList<Int>()
        fun flag() { for (b in 0 until 8) out += (0x7E shr b) and 1 }
        flag()
        for (f in frames) {
            var ones = 0
            for (v in f) for (b in 0 until 8) {
                val bit = (v shr b) and 1
                out += bit
                if (bit == 1) { if (++ones == 5) { out += 0; ones = 0 } } else ones = 0
            }
            flag()
        }
        return out.toIntArray()
    }

    /** The octets between flags: whole octets only, at least two, none aborted by seven ones. */
    fun hdlcFrames(bits: IntArray): List<IntArray> {
        val res = ArrayList<IntArray>()
        val cur = ArrayList<Int>()
        var ones = 0
        var sync = false
        var abort = false
        for (bit in bits) {
            if (bit != 0) {
                ones++
                if (ones > 6) { abort = true; cur.clear() } else if (!abort) cur += 1
                continue
            }
            if (ones == 5) { ones = 0; continue }
            if (ones == 6) {
                repeat(minOf(7, cur.size)) { cur.removeAt(cur.size - 1) }
                if (sync && !abort && cur.size >= 16 && cur.size % 8 == 0) {
                    res += IntArray(cur.size / 8) { o -> var v = 0; for (b in 0 until 8) v = v or (cur[8 * o + b] shl b); v }
                }
                cur.clear(); abort = false; sync = true; ones = 0
                continue
            }
            if (!abort) cur += 0
            ones = 0
        }
        return res
    }

    /** A 24-bit address with its type (1 aircraft, 4 and 5 ground station, 7 all) and status bit. */
    data class Addr(val addr: Int, val type: Int, val status: Boolean = false)

    fun putAddr(a: Addr, last: Boolean): IntArray {
        val v = ((if (a.status) 1 else 0) shl 27) or ((a.type and 7) shl 24) or (a.addr and 0xFFFFFF)
        val t = rev(v, 28)
        return IntArray(4) { i -> (((t shr (7 * i)) and 0x7F) shl 1) or (if (last && i == 3) 1 else 0) }
    }

    fun getAddr(o: IntArray, at: Int): Addr {
        var t = 0
        for (i in 0 until 4) t = t or (((o[at + i] shr 1) and 0x7F) shl (7 * i))
        val v = rev(t, 28)
        return Addr(v and 0xFFFFFF, (v shr 24) and 7, (v shr 27) and 1 == 1)
    }

    fun frame(dst: Addr, src: Addr, control: Int, info: IntArray): IntArray {
        val f = putAddr(dst, false) + putAddr(src, true) + intArrayOf(control) + info
        val c = fcs(f)
        return f + intArrayOf(c and 0xFF, c ushr 8)
    }

    /** ACARS in an information field: the ARINC 618 block after 0xFF 0xFF, from SOH to the check sequence. */
    fun acarsInfo(reg: String, label: String, block: Char, text: String, mode: Char = '2'): IntArray {
        val f = Acars.frame(mode, reg, 0x15.toChar(), label, block, text)
        // Acars.frame starts with "+*" SYN SYN: VDL Mode 2 sends 0xFF 0xFF then SOH.
        return intArrayOf(0xFF, 0xFF) + IntArray(f.size - 4) { f[it + 4].toInt() and 0xFF }
    }

    fun xidGroundStation(lat: Double, lon: Double, airports: String): IntArray {
        val g = ArrayList<Int>()
        fun param(id: Int, v: List<Int>) { g += id; g += v.size; g += v }
        param(0x00, listOf('V'.code, '2'.code))
        param(0xC8, loc(lat, lon))
        param(0xC1, airports.map { it.code })
        return intArrayOf(0x82, 0x80, 0x00, 0x03, 0x01, 0x01, 0x00, 0xF0, g.size shr 8, g.size and 0xFF) + g.toIntArray()
    }

    private fun loc(lat: Double, lon: Double): List<Int> {
        val la = (lat * 10).roundToInt() and 0xFFF
        val lo = (lon * 10).roundToInt() and 0xFFF
        return listOf(la shr 4, ((la and 0xF) shl 4) or (lo shr 8), lo and 0xFF)
    }

    private fun signed12(v: Int) = if (v and 0x800 != 0) v - 0x1000 else v

    /** Reads a frame whose FCS was good ([f] without the FCS). */
    fun parse(f: IntArray, freqHz: Long, nowMs: Long, snrDb: Double): Vdl2Message? {
        if (f.size < 9) return null
        val d = getAddr(f, 0)
        val s = getAddr(f, 4)
        val c = f[8]
        val info = f.copyOfRange(9, f.size)
        var kind = Vdl2Message.Kind.Other
        var name: String
        var acars: AcarsMessage? = null
        var pos: Pair<Double, Double>? = null
        var altFt: Int? = null
        var airports: String? = null
        var dest: String? = null
        fun isAcars() = info.size > 3 && info[0] == 0xFF && info[1] == 0xFF && info[2] == 0x01
        fun readAcars() {
            kind = Vdl2Message.Kind.Acars
            var end = info.size
            if (end > 0 && info[end - 1] == 0x7F) end--
            if (end < 3 + 13 + 2) return
            val blk = ByteArray(end - 3) { info[3 + it].toByte() }
            if (Acars.crc(blk, 0, blk.size) != 0) return
            val body = ByteArray(blk.size - 2) { Acars.withParity(blk[it].toInt()).toByte() }
            acars = Acars.parse(body, body.size, freqHz / 1e6, nowMs)
        }
        when {
            c and 1 == 0 -> {
                name = "I"
                if (isAcars()) readAcars() else if (info.isNotEmpty()) kind = Vdl2Message.Kind.X25
            }
            c and 3 == 1 -> name = arrayOf("RR", "RNR", "REJ", "SREJ")[(c shr 2) and 3]
            else -> {
                val mf = (c shr 2) and 0x3B
                name = when (mf) { 0x00 -> "UI"; 0x03 -> "DM"; 0x10 -> "DISC"; 0x18 -> "UA"; 0x21 -> "FRMR"; 0x2B -> "XID"; 0x38 -> "TEST"; else -> "U" }
                if (mf == 0x2B) {
                    kind = Vdl2Message.Kind.Xid
                    // The VDL parameter group 0xF0 after the public group: locations, airports.
                    var o = 1
                    if (info.size >= 3 && info[0] == 0x82) while (o + 3 <= info.size) {
                        val gid = info[o]
                        val glen = (info[o + 1] shl 8) or info[o + 2]
                        o += 3
                        if (o + glen > info.size) break
                        var k = o
                        while (gid == 0xF0 && k + 2 <= o + glen) {
                            val id = info[k]
                            val len = info[k + 1]
                            if (k + 2 + len > o + glen) break
                            val v = info.copyOfRange(k + 2, k + 2 + len)
                            when (id) {
                                0x84, 0xC8 -> if (len >= 3) {
                                    pos = signed12((v[0] shl 4) or (v[1] shr 4)) / 10.0 to signed12(((v[1] and 0xF) shl 8) or v[2]) / 10.0
                                    if (id == 0x84 && len >= 4) altFt = v[3] * 1000
                                }
                                0xC1 -> airports = String(CharArray(len) { v[it].toChar() }).trim()
                                0x83 -> dest = String(CharArray(len) { v[it].toChar() }).trim()
                            }
                            k += 2 + len
                        }
                        o += glen
                    }
                } else if (mf == 0x00 && isAcars()) readAcars()
            }
        }
        return Vdl2Message(nowMs, freqHz, s, d, name, kind, acars, pos, altFt, airports, dest, snrDb)
    }
}

data class Vdl2Message(
    val timeMs: Long,
    val freqHz: Long,
    val src: Vdl2.Addr,
    val dst: Vdl2.Addr,
    /** The AVLC frame: I, UI, XID, RR… */
    val frame: String,
    val kind: Kind,
    val acars: AcarsMessage?,
    /** From XID: an aircraft's or a ground station's location, to 0.1°. */
    val position: Pair<Double, Double>?,
    val altFt: Int?,
    /** A ground station's airports (XID GSIF). */
    val airports: String?,
    /** An aircraft's destination (XID link establishment). */
    val destination: String?,
    val snrDb: Double,
) {
    enum class Kind { Acars, Xid, X25, Other }
    val fromAircraft get() = src.type == 1
    val fromGround get() = src.type == 4 || src.type == 5
    /** A ground station's own address is often its own, an aircraft's is its ICAO 24-bit address. */
    val srcHex get() = "%06X".format(src.addr)
    val dstHex get() = "%06X".format(dst.addr)
}

/**
 * One channel at 50 kS/s: the training sequence is hunted by its differential phases (which a frequency error only
 * turns), the burst is then timed on it, carrier and timing loops run over the symbols, and the header says how many
 * to read. Each symbol is then decided again against the phase of those around it, and a burst that Reed-Solomon cannot
 * mend is tried with its least clear symbols read the other way. The CRCs (Reed-Solomon, then each frame's FCS) decide.
 */
class Vdl2Channel(val freqHz: Long, private val fs: Double, private val onMessage: (Vdl2Message) -> Unit) {
    private val t = fs / Vdl2.SYMBOL_RATE
    private val xr = FloatArray(RING)
    private val xi = FloatArray(RING)
    private val pw = FloatArray(RING)
    private val filter = receiveFilter(fs, 49)
    private var n = 0L
    private var floor = 0f
    private var blk = 0.0
    private var blkN = 0
    /** The training's 16 symbols from the place searched, in samples, and how many samples they span. */
    private val place = IntArray(Vdl2.PREAMBLE) { (it * t).roundToInt() }
    private val span = place.last() + 1
    private var searchAt = 0L
    /** The energy of the [span] samples from [energyAt] on. */
    private var energy = 0.0
    private var energyAt = -1L
    private var peakOn = false
    private var peakM = 0f
    private var peakAt = 0L
    private var peakEnd = 0L
    private var peakDr = 0.0
    private var peakDi = 0.0
    private var state = 0
    private var bAt = 0L
    private var bCfo = 0.0
    private var bNeed = 0L
    private var bLen = 0
    private var bSyms = 0

    var bursts = 0
        private set
    var good = 0
        private set

    fun push(re: Float, im: Float) {
        val i = (n and MASK).toInt()
        val p = re * re + im * im
        xr[i] = re; xi[i] = im; pw[i] = p
        n++
        blk += p
        if (++blkN == 512) {
            val m = (blk / 512).toFloat()
            floor = if (floor <= 0) m else if (m < floor) 0.7f * floor + 0.3f * m else floor * 1.003f
            blk = 0.0; blkN = 0
        }
    }

    fun process() {
        search()
        if (state == 1 && n >= bNeed) {
            bLen = demod(HEADER_SYMS)?.let(::header) ?: -1
            val l = if (bLen > 0) Vdl2.layout(bLen) else null
            if (l == null) { fail(); return }
            bSyms = (Vdl2.HEADER_BITS + 8 * (l.dataOct + l.fecOct) + 2) / 3
            bNeed = bAt + ceil((Vdl2.PREAMBLE + bSyms + 4) * t).toLong() + filter.size
            if (bNeed - bAt > RING - 8192) { fail(); return }
            state = 2
        }
        if (state == 2 && n >= bNeed) {
            val o = demod(bSyms) ?: run { fail(); return }
            val l = Vdl2.layout(bLen)!!
            val frames = decode(o, l) ?: run { fail(); return }
            var any = false
            val now = System.currentTimeMillis()
            for (f in frames) Vdl2.parse(f.copyOf(f.size - 2), freqHz, now, o.snrDb)?.let { any = true; SdrHealth.good(); onMessage(it) }
            if (any) good++
            state = 0
            searchAt = bAt + floor((Vdl2.PREAMBLE + bSyms) * t).toLong()
            peakOn = false
        }
    }

    private fun fail() {
        state = 0
        searchAt = maxOf(searchAt, bAt + ceil((Vdl2.PREAMBLE + 4) * t).toLong())
        peakOn = false
    }

    private fun search() {
        while (state == 0 && searchAt + span < n) {
            val at = searchAt
            if (at < 10 * t + filter.size) { searchAt++; continue }
            if (n - at > RING - 4096) { searchAt = n - 1024; peakOn = false; continue }
            // A glance at the energy first: between bursts nothing more is done.
            if (energyAt == at - 1) energy += pw[((at + span - 1) and MASK).toInt()] - pw[((at - 1) and MASK).toInt()]
            else { energy = 0.0; for (i in 0 until span) energy += pw[((at + i) and MASK).toInt()] }
            energyAt = at
            if (!peakOn && !(floor > 0 && energy > 2.2 * span * floor)) { searchAt++; continue }
            var e = 0.0
            var dr = 0.0
            var di = 0.0
            var lr = 0f
            var li = 0f
            for (q in 0 until Vdl2.PREAMBLE) {
                val k = ((at + place[q]) and MASK).toInt()
                val r = xr[k]; val i = xi[k]
                e += r * r + i * i
                if (q > 0) {
                    // s[q] · conj(s[q-1]) · e^{-j dp}
                    val a = r * lr + i * li
                    val b = i * lr - r * li
                    dr += a * STEP_COS[q] + b * STEP_SIN[q]; di += b * STEP_COS[q] - a * STEP_SIN[q]
                }
                lr = r; li = i
            }
            e /= Vdl2.PREAMBLE
            // Energy over the window only: a real transmitter's raised-cosine shaping takes the envelope down to almost
            // nothing on the training sequence's half-turn steps, so its first or last symbols can be weak.
            val m = if (floor > 0 && e > 2.5 * floor) (hypot(dr, di) / (e * (Vdl2.PREAMBLE - 1))).toFloat() else 0f
            if (m >= DET && (!peakOn || m >= peakM)) {
                if (!peakOn) peakEnd = at + ceil((Vdl2.PREAMBLE + 2) * t).toLong()
                peakOn = true; peakM = m; peakAt = at; peakDr = dr; peakDi = di
            }
            if (peakOn && (at + 1 >= peakEnd || (m < peakM * DROP && m < DET))) {
                peakOn = false
                state = 1
                bAt = peakAt
                bCfo = atan2(peakDi, peakDr) * Vdl2.SYMBOL_RATE / (2 * PI)
                bNeed = bAt + ceil((Vdl2.PREAMBLE + HEADER_SYMS + 4) * t).toLong() + filter.size
                bursts++
            }
            searchAt++
        }
    }

    /**
     * The symbols behind the training (its last one first) in units of π/4; for each of the [count] others the next best
     * reading and how much clearer the one taken is; and the burst's SNR.
     */
    private class Demod(val count: Int) {
        val sym = IntArray(count + 1)
        val other = IntArray(count)
        val gap = FloatArray(count)
        var snrDb = 0.0
    }

    /** The descrambled bits of the symbols [sym], three for each step from one to the next. */
    private fun bits(sym: IntArray, out: IntArray) {
        for (q in 0 until sym.size - 1) {
            val b = Vdl2.grayBits[(sym[q + 1] - sym[q]) and 7]
            out[3 * q] = b shr 2; out[3 * q + 1] = (b shr 1) and 1; out[3 * q + 2] = b and 1
        }
        Vdl2.scramble(out)
    }

    /** The data length in bits: as the header reads, or after the cheapest change of one or two symbols that makes it a code word; -1 when none does. */
    private fun header(d: Demod): Int {
        val out = IntArray(3 * d.count)
        fun word(): Int { bits(d.sym, out); var w = 0; for (i in 0 until Vdl2.HEADER_BITS) w = (w shl 1) or out[i]; return w }
        val read = word()
        val len = Vdl2.headerDecode(read)
        if (len > 0 && (Vdl2.headerWord(len) xor read) and 0x3FFFFF == 0) return len
        var best = -1
        var least = Float.MAX_VALUE
        for (i in 0 until d.count) for (j in i until d.count) {
            val cost = d.gap[i] + if (j > i) d.gap[j] else 0f
            if (cost >= least) continue
            val a = d.sym[i + 1]; val b = d.sym[j + 1]
            d.sym[i + 1] = d.other[i]; d.sym[j + 1] = d.other[j]
            val w = word()
            d.sym[i + 1] = a; d.sym[j + 1] = b
            val l = Vdl2.headerDecode(w)
            if (l in 1..0x1FFF && Vdl2.headerWord(l) == w) { least = cost; best = l }
        }
        return best
    }

    /** Some of the least clear symbols read the other way, as the bits of [set], [last] the clearest of them. */
    private class Pick(val cost: Float, val last: Int, val set: Int)

    /**
     * The frames of a burst whose FCS is right: as its symbols read, else with the cheapest set of the [UNCLEAR] least
     * clear ones changed for their next best reading, [TRIES] sets at most (fewer of a long burst, whose tries cost more).
     */
    private fun decode(d: Demod, l: Vdl2.Layout): List<IntArray>? {
        val out = IntArray(3 * d.count)
        // A step's bits are as clear as the less clear of its two symbols.
        fun step(q: Int) = if (q > 0) minOf(d.gap[q], d.gap[q - 1]) else d.gap[0]
        bits(d.sym, out)
        frames(Vdl2.burstData(out, Vdl2.HEADER_BITS, l, bLen, FloatArray(out.size) { step(it / 3) }))?.let { return it }
        // How clear each octet is, and the middle of that: Reed-Solomon may only correct octets under it.
        val clear = FloatArray(l.dataOct) { k ->
            val at = Vdl2.HEADER_BITS + 8 * k
            var m = Float.MAX_VALUE
            for (q in at / 3..(at + 7) / 3) m = minOf(m, step(q))
            m
        }
        val middle = clear.sortedArray()[l.dataOct / 2]
        val weak = (0 until d.count).sortedBy { d.gap[it] }.take(UNCLEAR)
        val sym = d.sym.copyOf()
        val checks = Checks(l, out)
        val queue = PriorityQueue<Pick>(compareBy { it.cost })
        queue += Pick(d.gap[weak[0]], 0, 1)
        // With fewer than four check octets Reed-Solomon refuses little, and only the FCS is left.
        repeat(if (l.lastFec < 4) FEW_TRIES else TRIES / l.blocks) {
            val p = queue.poll() ?: return null
            for (j in 0..p.last) if ((p.set shr j) and 1 == 1) sym[weak[j] + 1] = d.other[weak[j]]
            if (checks.may(d.sym, sym, weak, p)) {
                bits(sym, out)
                val data = Vdl2.burstData(out, Vdl2.HEADER_BITS, l, bLen)
                if (data != null && !clearOctetChanged(data, out, l, clear, middle)) frames(data)?.let { return it }
            }
            for (j in 0..p.last) sym[weak[j] + 1] = d.sym[weak[j] + 1]
            val next = p.last + 1
            if (next < weak.size) {
                val step = d.gap[weak[next]]
                queue += Pick(p.cost + step, next, p.set or (1 shl next))
                queue += Pick(p.cost + step - d.gap[weak[p.last]], next, (p.set and (1 shl p.last).inv()) or (1 shl next))
            }
        }
        return null
    }

    /**
     * The Reed-Solomon syndromes of a burst's blocks as [bits] reads them. A change of a few symbols changes a few octets:
     * theirs are brought up to date, which refuses most sets for a fraction of what decoding the whole burst takes.
     */
    private class Checks(private val l: Vdl2.Layout, bits: IntArray) {
        private val octets = l.dataOct + l.fecOct
        /** The block of each octet as sent, and its place there. */
        private val row = IntArray(octets)
        private val col = IntArray(octets)
        private val read = IntArray(l.blocks * 6)
        private val now = IntArray(read.size)

        init {
            val words = Array(l.blocks) { IntArray(Vdl2.RS_N) }
            var k = 0
            for (c in 0 until Vdl2.RS_N) for (r in 0 until l.blocks) {
                if (r == l.blocks - 1 && (if (c < Vdl2.RS_K) c >= l.lastLen else c - Vdl2.RS_K >= l.lastFec)) continue
                row[k] = r; col[k] = c
                for (b in 0 until 8) words[r][c] = words[r][c] or (bits.getOrElse(Vdl2.HEADER_BITS + 8 * k + b) { 0 } shl b)
                k++
            }
            for (r in 0 until l.blocks) Vdl2.syndromes(words[r], read, 6 * r)
        }

        /** Whether Reed-Solomon may take every block once the symbols of [p] among the [weak] are as in [sym], not as in [was]. */
        fun may(was: IntArray, sym: IntArray, weak: List<Int>, p: Pick): Boolean {
            read.copyInto(now)
            for (j in 0..p.last) if ((p.set shr j) and 1 == 1) {
                val q = weak[j]
                step(q, was, sym)
                // The step after it too, unless the next symbol is changed as well and sees to it.
                if (q + 2 < sym.size && sym[q + 2] == was[q + 2]) step(q + 1, was, sym)
            }
            for (r in 0 until l.blocks) {
                val last = r == l.blocks - 1
                val np = if (last) l.lastFec else 6
                if (np > 0 && !Vdl2.rsMay(now.copyOfRange(6 * r, 6 * r + 6), np, if (last) l.lastLen else Vdl2.RS_K)) return false
            }
            return true
        }

        private fun step(q: Int, was: IntArray, sym: IntArray) {
            val x = Vdl2.grayBits[(sym[q + 1] - sym[q]) and 7] xor Vdl2.grayBits[(was[q + 1] - was[q]) and 7]
            for (b in 0 until 3) {
                val at = 3 * q + b - Vdl2.HEADER_BITS
                if ((x shr (2 - b)) and 1 == 1 && at >= 0 && at / 8 < octets) Vdl2.change(now, 6 * row[at / 8], col[at / 8], 1 shl (at % 8))
            }
        }
    }

    private fun frames(data: IntArray?): List<IntArray>? =
        data?.let { Vdl2.hdlcFrames(it).filter { f -> f.size >= 11 && Vdl2.fcsOk(f) }.ifEmpty { null } }

    /**
     * Whether Reed-Solomon changed an octet among the clearer half of the burst's. Of 236 frames won by the list 10 had
     * such a change, of 3166 words only Reed-Solomon accepted 2711: it is nearly always a word mended into a wrong one.
     */
    private fun clearOctetChanged(data: IntArray, air: IntArray, l: Vdl2.Layout, clear: FloatArray, middle: Float): Boolean {
        var k = 0
        for (c in 0 until Vdl2.RS_K) for (r in 0 until l.blocks) {
            if (r == l.blocks - 1 && c >= l.lastLen) continue
            if (clear[k] >= middle) for (b in 0 until 8) {
                val i = 8 * (r * Vdl2.RS_K + c) + b
                if (i < data.size && data[i] != air[Vdl2.HEADER_BITS + 8 * k + b]) return true
            }
            k++
        }
        return false
    }

    /** [nSym] symbols after the training sequence, carrier- and timing-tracked; null when the training does not fit. */
    private fun demod(nSym: Int): Demod? {
        val pre = 6
        val a = bAt - ceil(pre * t).toLong()
        val n = ceil((pre + Vdl2.PREAMBLE + nSym + 3) * t).toInt()
        val L = filter.size
        val m = L / 2
        val zr = FloatArray(n + L)
        val zi = FloatArray(n + L)
        val w = -2 * PI * bCfo / fs
        for (i in 0 until n + L) {
            val k = ((a + i - m) and MASK).toInt()
            val ph = w * (i - m)
            val c = cos(ph).toFloat(); val s = sin(ph).toFloat()
            zr[i] = xr[k] * c - xi[k] * s; zi[i] = xr[k] * s + xi[k] * c
        }
        val yr = FloatArray(n)
        val yi = FloatArray(n)
        for (i in 0 until n) { var ar = 0f; var ai = 0f; for (j in 0 until L) { ar += zr[i + j] * filter[j]; ai += zi[i + j] * filter[j] }; yr[i] = ar; yi[i] = ai }
        // The signal between two samples, left in atR and atI.
        var atR = 0.0
        var atI = 0.0
        fun interp(tt: Double) {
            val i = floor(tt).toInt()
            val f = tt - i
            if (i < 1 || i + 2 >= n) { atR = 0.0; atI = 0.0; return }
            val c0 = -f * (f - 1) * (f - 2) / 6; val c1 = (f + 1) * (f - 1) * (f - 2) / 2
            val c2 = -(f + 1) * f * (f - 2) / 2; val c3 = (f + 1) * f * (f - 1) / 6
            atR = yr[i - 1] * c0 + yr[i] * c1 + yr[i + 1] * c2 + yr[i + 2] * c3
            atI = yi[i - 1] * c0 + yi[i] * c1 + yi[i + 1] * c2 + yi[i + 2] * c3
        }
        // Place, drift and phase fitted together on the whole training.
        val t0 = (bAt - a).toDouble()
        val zR = DoubleArray(Vdl2.PREAMBLE)
        val zI = DoubleArray(Vdl2.PREAMBLE)
        var bestV = -1.0
        var tau = t0
        var om = 0.0
        var th = 0.0
        for (d in -12..12) {
            for (q in 0 until Vdl2.PREAMBLE) {
                interp(t0 + d * 0.25 + q * t)
                val c = COS8[TRAINING[q]]; val s = SIN8[TRAINING[q]]
                zR[q] = atR * c + atI * s; zI[q] = atI * c - atR * s
            }
            for (f in -6..6) {
                val dr = f * 0.02
                var u = 0.0; var v = 0.0
                for (q in 0 until Vdl2.PREAMBLE) { val c = cos(dr * (q - MIDDLE)); val s = sin(dr * (q - MIDDLE)); u += zR[q] * c + zI[q] * s; v += zI[q] * c - zR[q] * s }
                val p = u * u + v * v
                if (p > bestV) { bestV = p; tau = t0 + d * 0.25; om = dr; th = atan2(v, u) - MIDDLE * dr }
            }
        }
        val amp = sqrt(bestV) / Vdl2.PREAMBLE
        if (amp <= 0.0) return null
        val all = Vdl2.PREAMBLE + nSym
        val sr = DoubleArray(all)
        val si = DoubleArray(all)
        val phase = DoubleArray(all)
        var idx = IntArray(all)
        val ka = 0.12; val kb = 0.004; val kt = 0.02
        interp(tau - t)
        var prevR = atR
        var prevI = atI
        for (q in 0 until all) {
            val tq = tau + q * t
            interp(tq)
            val r = atR; val i = atI
            sr[q] = r; si[q] = i; phase[q] = th
            val c = cos(th); val s = sin(th)
            val x = r * c + i * s
            val y = i * c - r * s
            val k = if (q < Vdl2.PREAMBLE) TRAINING[q] else nearest(x, y)
            idx[q] = k
            val pe = atan2(y * COS8[k] - x * SIN8[k], x * COS8[k] + y * SIN8[k])
            om += kb * pe
            th += om + ka * pe
            interp(tq - t * 0.5)
            val ge = (prevR - r) * atR + (prevI - i) * atI
            if (q > 2) tau += (kt * ge / maxOf(1e-12, amp * amp)).coerceIn(-0.05, 0.05) * t * 0.1
            prevR = r; prevI = i
        }
        // The loop only looks back. Each symbol's phase is taken again from the decisions on both sides of it, turned by
        // the burst's mean drift (a radio 20 ppm off and the training's short fit leave some), and the symbol decided again.
        val drift = (phase[all - 1] - phase[Vdl2.PREAMBLE]) / maxOf(1, nSym - 1)
        val turnC = DoubleArray(2 * AROUND + 1) { (1 - abs(it - AROUND) / (AROUND + 1.0)) * cos(drift * (it - AROUND)) }
        val turnS = DoubleArray(2 * AROUND + 1) { (1 - abs(it - AROUND) / (AROUND + 1.0)) * sin(drift * (it - AROUND)) }
        repeat(2) {
            val again = idx.copyOf()
            for (q in 0 until all) {
                var u = 0.0; var v = 0.0
                for (j in maxOf(0, q - AROUND)..minOf(all - 1, q + AROUND)) {
                    if (j == q) continue
                    val c = COS8[idx[j]]; val s = SIN8[idx[j]]
                    val x = sr[j] * c + si[j] * s; val y = si[j] * c - sr[j] * s
                    val g = turnC[q - j + AROUND]; val h = turnS[q - j + AROUND]
                    u += x * g - y * h; v += x * h + y * g
                }
                phase[q] = atan2(v, u)
                if (q >= Vdl2.PREAMBLE) { val c = cos(phase[q]); val s = sin(phase[q]); again[q] = nearest(sr[q] * c + si[q] * s, si[q] * c - sr[q] * s) }
            }
            idx = again
        }
        val o = Demod(nSym)
        o.sym[0] = TRAINING.last()
        var sig = 0.0
        var err = 0.0
        for (q in 0 until all) {
            val c = cos(phase[q]); val s = sin(phase[q])
            val x = sr[q] * c + si[q] * s; val y = si[q] * c - sr[q] * s
            val k = idx[q]
            sig += x * x + y * y
            err += (x - amp * COS8[k]).let { it * it } + (y - amp * SIN8[k]).let { it * it }
            if (q < Vdl2.PREAMBLE) continue
            val up = (k + 1) and 7; val down = (k + 7) and 7
            val pu = x * COS8[up] + y * SIN8[up]; val pd = x * COS8[down] + y * SIN8[down]
            val i = q - Vdl2.PREAMBLE
            o.sym[i + 1] = k
            o.other[i] = if (pu > pd) up else down
            o.gap[i] = (x * COS8[k] + y * SIN8[k] - maxOf(pu, pd)).toFloat()
        }
        o.snrDb = 10 * log10(maxOf(1e-12, sig) / maxOf(1e-12, err))
        return o
    }

    private fun nearest(x: Double, y: Double) = (atan2(y, x) / (PI / 4)).roundToInt() and 7

    companion object {
        private const val RING = 1 shl 16
        private const val MASK = (RING - 1).toLong()
        /**
         * Training-sequence match that starts a burst (1 = perfect). Tuned on a real recording (sigidwiki's VDL-M2
         * IQ): the shaped training symbols of real bursts score 0.8 to 0.95, and below about 0.75 noise between
         * bursts starts to trigger, each false start holding the search a few symbols past where a real one began.
         */
        private const val DET = 0.78f
        private const val DROP = 0.88f
        /** Symbols that hold the header. */
        private const val HEADER_SYMS = (Vdl2.HEADER_BITS + 2) / 3
        private const val MIDDLE = (Vdl2.PREAMBLE - 1) / 2.0
        /** Symbols on each side that give one's phase, the nearer the more. */
        private const val AROUND = 14
        /**
         * Sets of changes tried, among the [UNCLEAR] least clear symbols. A wrong one passes Reed-Solomon some 4 times in
         * 100 and then the FCS once in 65536: with the clearer octets guarded, a false frame in some 28 000 unreadable
         * bursts. 400 tries win 0.4 dB over 64, and take some 2 ms of a fast processor on a burst that will not read.
         */
        private const val TRIES = 400
        private const val FEW_TRIES = 16
        private const val UNCLEAR = 24

        private val COS8 = DoubleArray(8) { cos(it * PI / 4) }
        private val SIN8 = DoubleArray(8) { sin(it * PI / 4) }
        private val TRAINING = IntArray(Vdl2.PREAMBLE) { Vdl2.preamblePhase[it] and 7 }
        /** The turn from each training symbol's predecessor to it. */
        private val STEP_COS = DoubleArray(Vdl2.PREAMBLE) { if (it > 0) COS8[(TRAINING[it] - TRAINING[it - 1]) and 7] else 0.0 }
        private val STEP_SIN = DoubleArray(Vdl2.PREAMBLE) { if (it > 0) SIN8[(TRAINING[it] - TRAINING[it - 1]) and 7] else 0.0 }

        /**
         * The receive filter for the standard's pulse, a raised cosine (roll-off 0.6) shaped by the sender alone: the one
         * with the least error at 13 dB Es/N0, near the limit, between noise let in and symbols run into each other.
         */
        private fun receiveFilter(fs: Double, taps: Int): FloatArray {
            val t = fs / Vdl2.SYMBOL_RATE
            // The pulse's spectrum, in units of the symbol rate.
            fun pulse(f: Double): Double { val a = abs(f); return if (a < 0.2) 1.0 else if (a > 0.8) 0.0 else 0.5 * (1 + cos(PI / 0.6 * (a - 0.2))) }
            val noise = 0.85 / 10.0.pow(1.3)
            val steps = 400
            return FloatArray(taps) { i ->
                val m = i - taps / 2
                var s = 0.0
                for (j in 0 until steps) {
                    val f = -0.8 + 1.6 * (j + 0.5) / steps
                    var folded = 0.0
                    for (q in -1..1) folded += pulse(f + q) * pulse(f + q)
                    s += pulse(f) / (folded + noise) * cos(2 * PI * f * m / t)
                }
                (s / steps * (0.5 + 0.5 * cos(PI * m / (taps / 2 + 1)))).toFloat()
            }
        }
    }
}

/** HackRF bytes at 2 MS/s with 136.85 MHz at +fs/4 → 500 kS/s → each channel mixed down and decimated to 50 kS/s. */
class Vdl2Receiver(channels: List<Long> = Vdl2.EuropeHz, private val centreHz: Long = Vdl2.CENTRE_HZ, onMessage: (Vdl2Message) -> Unit) {
    private class Chan(val off: Double, val ch: Vdl2Channel) {
        /**
         * To 50 kS/s in two steps, the second one sharp: flat over a signal 20 ppm off (11 kHz), and shut where a
         * station on the next channel, 25 kHz away, begins (16.6 kHz).
         */
        val d1 = FloatDecimator(5, 46_000.0 / 500_000.0, 40)
        val d2 = FloatDecimator(2, 14_500.0 / 100_000.0, 96)
        /** The mixer's phasor, stepped by a complex multiply and renormalised each block. */
        var pr = 1.0
        var pi = 0.0
        val mr = FloatArray(16384 + 8)
        val mi = FloatArray(16384 + 8)
        val hr = FloatArray(4096)
        val hi = FloatArray(4096)
        val or = FloatArray(2048)
        val oi = FloatArray(2048)
    }

    private val d1 = Decimator(4, 0.075, taps = 48)
    private val aRe = FloatArray(32768)
    private val aIm = FloatArray(32768)
    private val chans = channels.map { Chan((it - centreHz).toDouble(), Vdl2Channel(it, 50_000.0, onMessage)) }
    val channels get() = chans.map { it.ch }

    fun feed(buf: ByteArray, len: Int) {
        val k = d1.process(buf, len, aRe, aIm, 0)
        feedFloat(aRe, aIm, k)
    }

    /** Samples at 500 kS/s centred on [centreHz]. */
    fun feedFloat(re: FloatArray, im: FloatArray, k: Int) {
        for (c in chans) {
            val w = -2 * PI * c.off / 500_000.0
            val sr = cos(w)
            val sj = sin(w)
            var off = 0
            while (off < k) {
                val m = minOf(16384, k - off)
                var pr = c.pr
                var pi = c.pi
                for (i in 0 until m) {
                    val co = pr.toFloat(); val si = pi.toFloat()
                    c.mr[i] = re[off + i] * co - im[off + i] * si
                    c.mi[i] = re[off + i] * si + im[off + i] * co
                    val nr = pr * sr - pi * sj
                    pi = pr * sj + pi * sr
                    pr = nr
                }
                val g = 1 / hypot(pr, pi)
                c.pr = pr * g; c.pi = pi * g
                val n = c.d2.process(c.hr, c.hi, c.d1.process(c.mr, c.mi, m, c.hr, c.hi), c.or, c.oi)
                for (i in 0 until n) c.ch.push(c.or[i], c.oi[i])
                c.ch.process()
                off += m
            }
        }
    }

    companion object {
        const val SAMPLE_RATE = 2_000_000
    }
}
