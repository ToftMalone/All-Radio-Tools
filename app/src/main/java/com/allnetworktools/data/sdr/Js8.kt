package com.allnetworktools.data.sdr

import kotlin.math.PI
import kotlin.math.atanh
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tanh

/** One JS8 frame heard: what JS8Call would show, its audio frequency, time offset and SNR. */
data class Js8Decode(val text: String, val freqHz: Float, val dtS: Float, val snrDb: Int, val from: String?, val grid: String?)

/**
 * JS8 (JS8Call), normal speed: 8-FSK at 6.25 Bd in 15 s slots, three Costas arrays, a (174,87) LDPC code over 72
 * message bits, 3 flags and a CRC-12, and the message layer (heartbeats and CQ, directed messages and commands,
 * Huffman-coded free text). Ported from OnAir (GPL-3.0-or-later, Copyright (C) 2026 Kristijonas Adomaitis and OnAir
 * contributors), after JS8Call (KN4CRD et al., GPL-3); the search is the FT8 decoder's.
 */
object Js8 {
    const val N = 174
    const val K = 87
    const val M = 87
    val COSTAS = intArrayOf(4, 2, 5, 6, 1, 3, 0)
    /** JS8 puts the three bits of a symbol straight on the tone (no Gray code). */
    private val PLAIN = IntArray(8) { it }

    fun dataSymbol(j: Int) = if (j < 29) 7 + j else 43 + (j - 29)

    // ---- the code ----

    fun crc12(bytes: IntArray): Int {
        var reg = 0
        for (i in 0 until 11) for (b in 7 downTo 0) {
            val top = reg and 0x800
            reg = ((reg shl 1) or ((bytes[i] shr b) and 1)) and 0xFFF
            if (top != 0) reg = reg xor 0xC06
        }
        return reg xor 42
    }

    private fun toBytes(msg72: IntArray, flags: Int): IntArray {
        val b = IntArray(11)
        for (i in 0 until 72) if (msg72[i] != 0) b[i / 8] = b[i / 8] or (0x80 shr (i % 8))
        b[9] = (flags and 7) shl 5
        return b
    }

    fun frameBits(msg72: IntArray, flags: Int): IntArray {
        val crc = crc12(toBytes(msg72, flags))
        return IntArray(87) { i -> when { i < 72 -> msg72[i] and 1; i < 75 -> (flags shr (2 - (i - 72))) and 1; else -> (crc shr (11 - (i - 75))) and 1 } }
    }

    fun checkCrc(b87: IntArray): Boolean {
        var flags = 0
        for (i in 0 until 3) flags = (flags shl 1) or (b87[72 + i] and 1)
        var crc = 0
        for (i in 0 until 12) crc = (crc shl 1) or (b87[75 + i] and 1)
        return crc == crc12(toBytes(b87, flags))
    }

    private val GEN: Array<IntArray> by lazy {
        Array(M) { i -> IntArray(K) { k -> val c = Js8Tables.PARITY_HEX[i][k / 4]; val v = Character.digit(c, 16); (v shr (3 - k % 4)) and 1 } }
    }

    fun encode174(b87: IntArray): IntArray {
        val cw = IntArray(N)
        for (i in 0 until M) { var s = 0; for (k in 0 until K) s += GEN[i][k] and b87[k]; cw[i] = s and 1 }
        for (k in 0 until K) cw[M + k] = b87[k] and 1
        return cw
    }

    /** Belief propagation; llr > 0 means 1. The codeword and the checks still wrong. */
    fun ldpcDecode(llr: FloatArray, iters: Int = 40): Pair<IntArray, Int> {
        val nm = Js8Tables.NM; val cnt = Js8Tables.NM_COUNT
        val tov = Array(M) { FloatArray(7) }
        val zn = FloatArray(N)
        val cw = IntArray(N)
        var bad = M
        for (it in 0..iters) {
            for (n in 0 until N) zn[n] = llr[n]
            for (i in 0 until M) for (j in 0 until cnt[i]) zn[nm[i][j]] += tov[i][j]
            for (n in 0 until N) cw[n] = if (zn[n] > 0) 1 else 0
            bad = 0
            for (i in 0 until M) { var s = 0; for (j in 0 until cnt[i]) s += cw[nm[i][j]]; bad += s and 1 }
            if (bad == 0 || it == iters) break
            for (i in 0 until M) {
                val nb = cnt[i]
                val t = FloatArray(nb) { j -> tanh(-(zn[nm[i][j]] - tov[i][j]) / 2) }
                for (j in 0 until nb) {
                    var p = 1f
                    for (k in 0 until nb) if (k != j) p *= t[k]
                    tov[i][j] = -2 * atanh(p.coerceIn(-0.999999f, 0.999999f))
                }
            }
        }
        return cw to bad
    }

    fun tones(b87: IntArray): IntArray {
        val cw = encode174(b87)
        val t = IntArray(79)
        for (c in 0 until 3) for (k in 0 until 7) t[36 * c + k] = COSTAS[k]
        for (j in 0 until 58) t[dataSymbol(j)] = cw[3 * j] * 4 + cw[3 * j + 1] * 2 + cw[3 * j + 2]
        return t
    }

    // ---- the message layer ----

    private const val ALNUM = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ /@"
    private const val NBASECALL = 37L * 36 * 10 * 27 * 27 * 27
    private const val NBASEGRID = 180 * 180
    private const val NUSERGRID = NBASEGRID + 10
    private const val NMAXGRID = (1 shl 15) - 1
    private val GROUPS = listOf("<....>", "@ALLCALL", "@JS8NET", "@DX/NA", "@DX/SA", "@DX/EU", "@DX/AS", "@DX/AF", "@DX/OC", "@DX/AN",
        "@REGION/1", "@REGION/2", "@REGION/3", "@GROUP/0", "@GROUP/1", "@GROUP/2", "@GROUP/3", "@GROUP/4", "@GROUP/5", "@GROUP/6", "@GROUP/7",
        "@GROUP/8", "@GROUP/9", "@COMMAND", "@CONTROL", "@NET", "@NTS", "@RESERVE/0", "@RESERVE/1", "@RESERVE/2", "@RESERVE/3", "@RESERVE/4",
        "@APRSIS", "@RAGCHEW", "@JS8", "@EMCOMM", "@ARES", "@MARS", "@AMRRON", "@RACES", "@RAYNET", "@RADAR", "@SKYWARN", "@CQ", "@HB", "@QSO",
        "@QSOPARTY", "@CONTEST", "@FIELDDAY", "@SOTA", "@IOTA", "@POTA", "@QRP", "@QRO")
    private val CQS = listOf("CQ CQ CQ", "CQ DX", "CQ QRP", "CQ CONTEST", "CQ FIELD", "CQ FD", "CQ CQ", "CQ")
    private val CMDS = listOf(" SNR?", " DIT DIT", " NACK", " HEARING?", " GRID?", ">", " STATUS?", " STATUS", " HEARING", " MSG", " MSG TO:",
        " QUERY", " QUERY MSGS", " QUERY CALL", " ACK", " GRID", " INFO?", " INFO", " FB", " HW CPY?", " SK", " RR", " QSL?", " QSL", " CMD",
        " SNR", " NO", " YES", " 73", " HEARTBEAT SNR", " AGN?", " ")
    private val HUFF = listOf(' ' to "01", 'E' to "100", 'T' to "1101", 'A' to "0011", 'O' to "11111", 'I' to "11100", 'N' to "10111", 'S' to "10100", 'H' to "00011",
        'R' to "00000", 'D' to "111011", 'L' to "110011", 'C' to "110001", 'U' to "101101", 'M' to "101011", 'W' to "001011", 'F' to "001001",
        'G' to "000101", 'Y' to "000011", 'P' to "1111011", 'B' to "1111001", '.' to "1110100", 'V' to "1100101", 'K' to "1100100",
        '-' to "1100001", '+' to "1100000", '?' to "1011001", '!' to "1011000", 'X' to "1010100", '0' to "0010101", 'J' to "0010100",
        '1' to "0010001", 'Q' to "0010000", '2' to "0001001", 'Z' to "0001000", '3' to "0000101", '5' to "0000100", '4' to "11110101",
        '9' to "11110100", '8' to "11110001", '6' to "11110000", '7' to "11101011", '/' to "11101010")

    private fun get(b: IntArray, from: Int, n: Int): Long { var v = 0L; for (i in 0 until n) v = (v shl 1) or b[from + i].toLong(); return v }
    private fun put(b: IntArray, from: Int, n: Int, v: Long) { for (i in 0 until n) b[from + i] = ((v shr (n - 1 - i)) and 1).toInt() }
    private fun alIdx(c: Char) = ALNUM.indexOf(c)
    private fun snr(v: Int) = if (v >= 0) "+%02d".format(v) else "-%02d".format(-v)

    fun unpackCallsign(v0: Long, portable: Boolean): String {
        GROUPS.forEachIndexed { i, g -> if (NBASECALL + 1 + i == v0) return g }
        if (v0 >= NBASECALL) return ""
        var v = v0
        val w = CharArray(6)
        w[5] = ALNUM[(v % 27 + 10).toInt()]; v /= 27
        w[4] = ALNUM[(v % 27 + 10).toInt()]; v /= 27
        w[3] = ALNUM[(v % 27 + 10).toInt()]; v /= 27
        w[2] = ALNUM[(v % 10).toInt()]; v /= 10
        w[1] = ALNUM[(v % 36).toInt()]; v /= 36
        w[0] = ALNUM[minOf(v, 38L).toInt()]
        var cs = String(w)
        if (cs.startsWith("3D0")) cs = "3DA0" + cs.substring(3)
        if (cs[0] == 'Q' && cs[1] in 'A'..'Z') cs = "3X" + cs.substring(1)
        cs = cs.trim()
        return if (portable) "$cs/P" else cs
    }

    fun packCallsign(value: String): Pair<Long, Boolean>? {
        var cs = value.filter { it != ' ' }.uppercase()
        GROUPS.indexOf(cs).takeIf { it >= 0 }?.let { return NBASECALL + 1 + it to false }
        var portable = false
        if (cs.length > 2 && cs.endsWith("/P")) { cs = cs.dropLast(2); portable = true }
        val n = cs.length
        if (n < 2 || n > 6) return null
        val perm = mutableListOf(cs)
        when (n) { 2 -> perm += " $cs   "; 3 -> { perm += " $cs  "; perm += "$cs   " }; 4 -> { perm += " $cs "; perm += "$cs  " }; 5 -> { perm += " $cs"; perm += "$cs " } }
        fun an(c: Char) = c in '0'..'9' || c in 'A'..'Z'
        fun al(c: Char) = c in 'A'..'Z' || c == ' '
        val m = perm.lastOrNull { p -> p.length == 6 && (an(p[0]) || p[0] == ' ') && an(p[1]) && p[2] in '0'..'9' && al(p[3]) && al(p[4]) && al(p[5]) } ?: return null
        var v = alIdx(m[0]).toLong()
        v = 36 * v + alIdx(m[1]); v = 10 * v + alIdx(m[2])
        v = 27 * v + (alIdx(m[3]) - 10); v = 27 * v + (alIdx(m[4]) - 10); v = 27 * v + (alIdx(m[5]) - 10)
        return v to portable
    }

    fun unpackAlphaNumeric50(v0: Long): String {
        var v = v0
        val w = CharArray(11)
        w[10] = ALNUM[(v % 38).toInt()]; v /= 38
        w[9] = ALNUM[(v % 38).toInt()]; v /= 38
        w[8] = ALNUM[(v % 38).toInt()]; v /= 38
        w[7] = if (v % 2 == 1L) '/' else ' '; v /= 2
        w[6] = ALNUM[(v % 38).toInt()]; v /= 38
        w[5] = ALNUM[(v % 38).toInt()]; v /= 38
        w[4] = ALNUM[(v % 38).toInt()]; v /= 38
        w[3] = if (v % 2 == 1L) '/' else ' '; v /= 2
        w[2] = ALNUM[(v % 38).toInt()]; v /= 38
        w[1] = ALNUM[(v % 38).toInt()]; v /= 38
        w[0] = ALNUM[(v % 39).toInt()]
        return String(w).filter { it != ' ' }
    }

    fun packAlphaNumeric50(value: String): Long {
        val sb = StringBuilder(value.uppercase().filter { alIdx(it) >= 0 })
        if (sb.length > 3 && sb[3] != '/') sb.insert(3, ' ')
        if (sb.length > 7 && sb[7] != '/') sb.insert(7, ' ')
        while (sb.length < 11) sb.append(' ')
        if (sb.length > 11) return 0
        val w = sb.toString()
        var v = alIdx(w[0]).toLong()
        v = v * 38 + alIdx(w[1]); v = v * 38 + alIdx(w[2]); v = v * 2 + (if (w[3] == '/') 1 else 0)
        v = v * 38 + alIdx(w[4]); v = v * 38 + alIdx(w[5]); v = v * 38 + alIdx(w[6]); v = v * 2 + (if (w[7] == '/') 1 else 0)
        v = v * 38 + alIdx(w[8]); v = v * 38 + alIdx(w[9]); v = v * 38 + alIdx(w[10])
        return v
    }

    private fun deg2grid4(dlong0: Double, dlat: Double): String {
        var dlong = dlong0
        if (dlong < -180) dlong += 360
        if (dlong > 180) dlong -= 360
        val nlong = (60.0 * (180.0 - dlong) / 5).toInt()
        val nlat = (60.0 * (dlat + 90) / 2.5).toInt()
        return charArrayOf('A' + nlong / 240, 'A' + nlat / 240, '0' + (nlong - 240 * (nlong / 240)) / 24, '0' + (nlat - 240 * (nlat / 240)) / 24).concatToString()
    }

    fun unpackGrid(v: Int): String {
        if (v > NBASEGRID) return ""
        return deg2grid4((v / 180 * 2 - 180 + 2).toDouble(), (v % 180 - 90).toDouble())
    }

    fun packGrid(grid: String): Int {
        val g = grid.trim().uppercase()
        if (g.length < 4 || g[0] !in 'A'..'R' || g[1] !in 'A'..'R' || !g[2].isDigit() || !g[3].isDigit()) return NMAXGRID
        // JS8Call's grid2deg: longitude positive to the west.
        val dlong = (180 - 20 * (g[0] - 'A')) - 2 * (g[2] - '0') - 5 * (12 + 0.5) / 60.0
        val dlat = (-90 + 10 * (g[1] - 'A') + (g[3] - '0')) + 2.5 * (12 + 0.5) / 60.0
        return ((dlong.toInt() + 180) / 2) * 180 + (dlat + 90).toInt()
    }

    /** A frame's text as JS8Call shows it, with its sender and grid when it carries them. */
    data class Frame(val text: String, val from: String?, val grid: String?)

    fun unpack(m: IntArray, flags: Int): Frame? {
        if (flags and 4 != 0) return Frame("[compressed]", null, null)
        if (m[0] == 1) {
            if (m[1] != 0) return Frame("[compressed]", null, null)
            var last0 = -1
            for (i in 1 until 72) if (m[i] == 0) last0 = i
            val bits = StringBuilder(); for (i in 2 until last0) bits.append(m[i])
            val out = StringBuilder()
            var p = 0
            while (p < bits.length) {
                val h = HUFF.firstOrNull { bits.startsWith(it.second, p) } ?: break
                out.append(h.first); p += h.second.length
            }
            return Frame(out.toString(), null, null)
        }
        val type = get(m, 0, 3).toInt()
        if (type == 3) {
            val cmd = get(m, 59, 5).toInt()
            var extra = get(m, 64, 8).toInt()
            val pf = (extra shr 7) and 1 == 1; val pt = (extra shr 6) and 1 == 1
            extra %= 64
            val from = unpackCallsign(get(m, 3, 28), pf); val to = unpackCallsign(get(m, 31, 28), pt)
            if (from.isEmpty() || to.isEmpty()) return null
            val num = if (extra != 0) (if (cmd == 25 || cmd == 29) snr(extra - 31) else (extra - 31).toString()) else ""
            return Frame("$from: $to${CMDS[cmd]}${if (num.isEmpty()) "" else " $num"}", from, null)
        }
        val from = unpackAlphaNumeric50(get(m, 3, 50))
        if (from.isEmpty()) return null
        val num = ((get(m, 53, 11) shl 5) or get(m, 64, 5)).toInt()
        val bits3 = get(m, 69, 3).toInt()
        return when (type) {
            0 -> {
                val grid = unpackGrid(num and 0x7FFF).ifEmpty { null }
                val cq = (num shr 15) and 1 == 1
                Frame("$from: ${if (cq) "@ALLCALL ${CQS[bits3]}" else "@HB HEARTBEAT"}${grid?.let { " $it" } ?: ""}", from, grid)
            }
            1, 2 -> {
                var grid: String? = null; var cmd = ""; var n = ""
                if (num <= NBASEGRID) grid = unpackGrid(num)
                else if (num in NUSERGRID until NMAXGRID) {
                    val v = num - NUSERGRID
                    val code = if (v and 0x80 != 0) { n = snr((v and 0x3F) - 31); if (v and 0x40 != 0) 29 else 25 } else v and 0x7F
                    cmd = CMDS.getOrElse(code) { "" }
                }
                Frame("$from:${grid?.let { " $it" } ?: ""}$cmd${if (n.isEmpty()) "" else " $n"}", from, grid)
            }
            else -> null
        }
    }

    /** The 72 bits of a heartbeat or CQ (for the tests). */
    fun packHeartbeat(call: String, grid: String, cq: Int = -1): IntArray {
        val m = IntArray(72)
        put(m, 0, 3, 0); put(m, 3, 50, packAlphaNumeric50(call))
        val num = packGrid(grid) or (if (cq >= 0) 1 shl 15 else 0)
        put(m, 53, 11, (num shr 5).toLong()); put(m, 64, 5, (num and 31).toLong()); put(m, 69, 3, (if (cq >= 0) cq else 0).toLong())
        return m
    }

    /** The 72 bits of a directed command (for the tests). */
    fun packDirected(from: String, to: String, cmd: Int, num: Int = 0): IntArray {
        val m = IntArray(72)
        val (f, pf) = packCallsign(from)!!; val (t, pt) = packCallsign(to)!!
        val inum = if (cmd == 25 || cmd == 29) num.coerceIn(-30, 31) + 31 else 0
        put(m, 0, 3, 3); put(m, 3, 28, f); put(m, 31, 28, t); put(m, 59, 5, cmd.toLong())
        put(m, 64, 8, (((if (pf) 1 else 0) shl 7) or ((if (pt) 1 else 0) shl 6) or inum).toLong())
        return m
    }

    /** The 72 bits of free text (as much as fits; for the tests). */
    fun packData(text: String): IntArray {
        val b = mutableListOf(1, 0)
        for (ch in text.uppercase()) {
            val code = HUFF.firstOrNull { it.first == ch }?.second ?: break
            if (b.size + code.length >= 72) break
            code.forEach { b += it - '0' }
        }
        var i = 0
        while (b.size < 72) { b += if (i == 0) 0 else 1; i++ }
        return b.toIntArray()
    }

    // ---- receiving ----

    /** Complex 12 kS/s of one frame starting [startS] into the slot, at [freqHz] (for the tests). */
    fun modulate(b87: IntArray, freqHz: Double, startS: Double = 0.5, slotS: Double = 15.0): Pair<FloatArray, FloatArray> {
        val n = (slotS * 12_000).toInt()
        val re = FloatArray(n); val im = FloatArray(n)
        val tn = tones(b87)
        var ph = 0.0
        val s0 = (startS * 12_000).toInt()
        for (k in 0 until 79 * 1920) {
            val f = freqHz + tn[k / 1920] * 6.25
            ph += 2 * PI * f / 12_000
            val idx = s0 + k
            if (idx in 0 until n) { re[idx] = cos(ph).toFloat(); im[idx] = sin(ph).toFloat() }
        }
        return re to im
    }

    /**
     * One 15-second slot of complex 12 kS/s from the slot's start: the Costas search of the FT8 decoder (half-symbol
     * steps in time and frequency), the tones' magnitudes as soft bits (no Gray code), belief propagation, the CRC-12;
     * the candidates that fail get FT8's finer second look ([Ft8Fine]).
     */
    fun decode(re: FloatArray, im: FloatArray, n: Int, minHz: Float = 100f, maxHz: Float = 3_000f, maxCandidates: Int = 200): List<Js8Decode> {
        val block = 1920; val step = block / 2; val nfft = 2 * block
        val frames = if (n >= nfft) (n - nfft) / step + 1 else 0
        if (frames < 40) return emptyList()
        val blocks = frames / 2
        val toneHz = 6.25f
        val bin0 = (minHz / toneHz).toInt()
        val bins = ((maxHz - minHz) / toneHz).toInt()
        val stride = 4 * bins
        val mag = FloatArray(blocks * stride)
        val fft = MixedFft(nfft)
        val window = FloatArray(nfft) { (0.5 - 0.5 * cos(2 * PI * it / nfft)).toFloat() }
        val fr = FloatArray(nfft); val fi = FloatArray(nfft)
        for (f in 0 until blocks * 2) {
            val off = f * step
            for (k in 0 until nfft) { fr[k] = re[off + k] * window[k]; fi[k] = im[off + k] * window[k] }
            fft.forward(fr, fi)
            val b = f shr 1; val ts = f and 1
            for (fs in 0 until 2) for (k in 0 until bins) {
                val idx = 2 * (bin0 + k) + fs
                mag[b * stride + (ts * 2 + fs) * bins + k] = (10 * log10(fr[idx] * fr[idx] + fi[idx] * fi[idx] + 1e-12)).toFloat()
            }
        }
        fun m(b: Int, ts: Int, fs: Int, k: Int) = mag[b * stride + (ts * 2 + fs) * bins + k]
        val noise = mag.copyOf().also { it.sort() }[mag.size / 2]
        class Cand(val t: Int, val ts: Int, val fs: Int, val f: Int, val score: Float)
        val cands = ArrayList<Cand>()
        for (ts in 0 until 2) for (fs in 0 until 2) for (t in -10 until 20) for (f in 0 until bins - 7) {
            var score = 0f; var count = 0
            for (s in 0 until 3) for (k in 0 until 7) {
                val b = t + 36 * s + k
                if (b < 0) continue
                if (b >= blocks) break
                val sm = COSTAS[k]
                val v = m(b, ts, fs, f + sm)
                if (sm > 0) { score += v - m(b, ts, fs, f + sm - 1); count++ }
                if (sm < 7) { score += v - m(b, ts, fs, f + sm + 1); count++ }
            }
            if (count > 0 && score / count >= 2f) cands += Cand(t, ts, fs, f, score / count)
        }
        cands.sortByDescending { it.score }
        val out = LinkedHashMap<String, Js8Decode>()
        val llr = FloatArray(N)
        var finer: Ft8Fine? = null
        val fineTried = ArrayList<Pair<Int, Int>>()
        for (c in cands.take(maxCandidates)) {
            var sig = 0f; var sigN = 0
            // Soft bits in codeword order: symbol j carries codeword bits 3j, 3j+1, 3j+2 (MSB first).
            for (j in 0 until 58) {
                val b = c.t + dataSymbol(j)
                if (b < 0 || b >= blocks) { llr[3 * j] = 0f; llr[3 * j + 1] = 0f; llr[3 * j + 2] = 0f; continue }
                val s2 = FloatArray(8) { tone -> m(b, c.ts, c.fs, c.f + tone) }
                llr[3 * j] = maxOf(s2[4], s2[5], s2[6], s2[7]) - maxOf(s2[0], s2[1], s2[2], s2[3])
                llr[3 * j + 1] = maxOf(s2[2], s2[3], s2[6], s2[7]) - maxOf(s2[0], s2[1], s2[4], s2[5])
                llr[3 * j + 2] = maxOf(s2[1], s2[3], s2[5], s2[7]) - maxOf(s2[0], s2[2], s2[4], s2[6])
                sig += s2.max(); sigN++
            }
            var sum = 0f; var sum2 = 0f
            for (v in llr) { sum += v; sum2 += v * v }
            val variance = (sum2 - sum * sum / N) / N
            var freq = (bin0 + c.f + c.fs / 2f) * toneHz
            var start = ((2 * c.t + c.ts) * step + block / 2) / 12_000f
            var b87: IntArray? = null
            if (variance > 0f) {
                val norm = sqrt(24f / variance)
                for (i in llr.indices) llr[i] *= norm
                val (cw, errors) = ldpcDecode(llr)
                if (errors == 0) b87 = cw.copyOfRange(M, N).takeIf { checkCrc(it) }
            }
            if (b87 == null) {
                // Not from the waterfall: FT8's finer second look (once per spot of the grid).
                val tt = 2 * c.t + c.ts; val ff = 2 * c.f + c.fs
                if (fineTried.any { kotlin.math.abs(it.first - tt) <= 1 && kotlin.math.abs(it.second - ff) <= 1 }) continue
                fineTried += tt to ff
                val fine = (finer ?: Ft8Fine(re, im, n, COSTAS, PLAIN).also { finer = it }).demod(freq, tt * step + block / 2) ?: continue
                for (l in fine.llrs) {
                    val (cw, errors) = ldpcDecode(l)
                    if (errors > 0) continue
                    b87 = cw.copyOfRange(M, N).takeIf { checkCrc(it) } ?: continue
                    freq = fine.freqHz; start = fine.startS
                    break
                }
            }
            if (b87 == null) continue
            var flags = 0
            for (i in 0 until 3) flags = (flags shl 1) or b87[72 + i]
            val fr2 = unpack(b87.copyOf(72), flags) ?: continue
            if (fr2.text.isBlank() || fr2.text in out) continue
            val snr = (if (sigN > 0) sig / sigN - noise else 0f) - 26f
            out[fr2.text] = Js8Decode(fr2.text, freq, start - 0.5f, Math.round(snr).coerceIn(-30, 40), fr2.from, fr2.grid)
        }
        finer?.release()
        return out.values.toList()
    }
}
