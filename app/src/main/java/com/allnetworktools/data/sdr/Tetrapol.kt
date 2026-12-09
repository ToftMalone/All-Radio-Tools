package com.allnetworktools.data.sdr

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.roundToLong
import kotlin.math.sin

/**
 * TETRAPOL, the 8 kbit/s GMSK trunked radio of the French police and gendarmerie (Acropol, Rubis) and others, from the
 * public PAS 0001-2 and 0001-3 texts (after OnAir's reading of them). One frame is 160 bits in 20 ms: the header 0x46
 * sent LSB first, then 152 coded bits. The whole stream is coded differentially, and the downlink is inverted.
 *
 * Only what is sent in the clear is read: the cell (country, system, base station), the group calls a control channel
 * announces with their key reference (clear or encrypted), and the names of the other signalling messages. Voice is
 * counted, never decoded: no codec, no key.
 */
object Tetrapol {
    const val FRAME_BITS = 160
    const val HDR_BITS = 8
    const val DATA_BITS = 152
    const val PAYLOAD_BITS = 66
    const val VOICE_BITS = 120
    const val HDR = 0x46
    const val VHF = 1
    const val UHF = 2
    const val VOICE = 0
    const val DATA = 1
    private const val PART1 = 26
    private const val PART2 = 50

    class DataFrame(val payload: ByteArray = ByteArray(PAYLOAD_BITS), val asb: ByteArray = ByteArray(2), var scramble: Int = 0)
    class VoiceFrame(val codec: ByteArray = ByteArray(VOICE_BITS), val asb: ByteArray = ByteArray(2), var scramble: Int = 0)
    class Frame(val type: Int, val ok: Boolean, val metric: Int, val data: DataFrame = DataFrame(), val voice: VoiceFrame = VoiceFrame())

    private fun vhfIndex(j: Int): Int = 19 * intArrayOf(0, 4, 2, 6, 1, 5, 3, 7)[j % 8] + (3 * (j / 8)) % 19

    private val UHF_VOICE = intArrayOf(
        1, 77, 38, 114, 20, 96, 59, 135, 3, 79, 41, 117, 23, 99, 62, 138, 5, 81, 44, 120, 26, 102, 65, 141,
        8, 84, 47, 123, 29, 105, 68, 144, 11, 87, 50, 126, 32, 108, 71, 147, 14, 90, 53, 129, 35, 111, 74, 150,
        17, 93, 56, 132, 37, 113, 73, 4, 0, 76, 40, 119, 19, 95, 58, 137, 151, 80, 42, 115, 24, 100, 60, 133,
        12, 88, 48, 121, 30, 106, 66, 139, 18, 91, 51, 124, 28, 104, 67, 146, 10, 89, 52, 131, 34, 110, 70, 149,
        13, 97, 57, 130, 36, 112, 75, 148, 6, 82, 39, 116, 16, 92, 55, 134, 2, 78, 43, 122, 22, 98, 61, 140,
        9, 85, 45, 118, 27, 103, 63, 136, 15, 83, 46, 125, 25, 101, 64, 143, 7, 86, 49, 128, 31, 107, 69, 142,
        21, 94, 54, 127, 33, 109, 72, 145,
    )
    private val UHF_DATA = intArrayOf(
        1, 77, 38, 114, 20, 96, 59, 135, 3, 79, 41, 117, 23, 99, 62, 138, 5, 81, 44, 120, 26, 102, 65, 141,
        8, 84, 47, 123, 29, 105, 68, 144, 11, 87, 50, 126, 32, 108, 71, 147, 14, 90, 53, 129, 35, 111, 74, 150,
        17, 93, 56, 132, 37, 112, 76, 148, 2, 88, 40, 115, 19, 97, 58, 133, 4, 75, 43, 118, 22, 100, 61, 136,
        7, 85, 46, 121, 25, 103, 64, 139, 10, 82, 49, 124, 28, 106, 67, 142, 13, 91, 52, 127, 31, 109, 73, 145,
        16, 94, 55, 130, 34, 113, 70, 151, 0, 80, 39, 116, 21, 95, 57, 134, 6, 78, 42, 119, 24, 98, 60, 137,
        9, 83, 45, 122, 27, 101, 63, 140, 12, 86, 48, 125, 30, 104, 66, 143, 15, 89, 51, 128, 33, 107, 69, 146,
        18, 92, 54, 131, 36, 110, 72, 149,
    )
    private val VHF_INDEX = IntArray(DATA_BITS) { vhfIndex(it) }

    fun interleaveIndex(j: Int, band: Int, type: Int): Int = if (band != UHF) VHF_INDEX[j] else if (type == VOICE) UHF_VOICE[j] else UHF_DATA[j]

    /** UHF precoding: bit j with bit j−2 at the PRE_COD positions, with bit j−1 elsewhere. */
    private fun precodeLag(j: Int): Int = if ((j in 7..76 && (j - 7) % 3 == 0) || (j in 83..149 && (j - 83) % 3 == 0)) 2 else 1
    private val LAG = IntArray(DATA_BITS) { precodeLag(it) }

    /** s(k) = s(k−1) + s(k−7), s(0..6) = 1: the 127-bit scrambling sequence. */
    private val SCR = ByteArray(127).also { s -> for (k in 0 until 7) s[k] = 1; for (k in 7 until 127) s[k] = (s[k - 1].toInt() xor s[k - 7].toInt()).toByte() }

    fun scrambleBit(k: Int, scr: Int): Int = if (scr <= 0) 0 else SCR[(k + scr) % 127].toInt()

    private fun scramble(x: ByteArray, scr: Int) { if (scr > 0) for (k in 0 until DATA_BITS) x[k] = (x[k].toInt() xor SCR[(k + scr) % 127].toInt()).toByte() }
    private fun precode(x: ByteArray) { for (j in 1 until DATA_BITS) x[j] = (x[j].toInt() xor x[j - LAG[j]].toInt()).toByte() }
    private fun unprecode(x: ByteArray) { for (j in DATA_BITS - 1 downTo 1) x[j] = (x[j].toInt() xor x[j - LAG[j]].toInt()).toByte() }

    /** The cyclic rate-1/2 code: C2j = bj + bj−1 + bj−2, C2j+1 = bj + bj−2, the indices wrapping round. */
    private fun convEncode(u: ByteArray, uOff: Int, n: Int, c: ByteArray, cOff: Int) {
        for (i in 0 until n) {
            val a = u[uOff + i].toInt(); val b = u[uOff + (i - 1 + n) % n].toInt(); val d = u[uOff + (i - 2 + n) % n].toInt()
            c[cOff + 2 * i] = (a xor b xor d).toByte(); c[cOff + 2 * i + 1] = (a xor d).toByte()
        }
    }

    /** Tail-biting Viterbi over 4 states, every start state tried. [w] weighs each coded bit (soft decisions). Returns the hard errors. */
    private fun convDecode(c: ByteArray, cOff: Int, n: Int, u: ByteArray, uOff: Int, w: FloatArray?, wOff: Int): Int {
        var bestCost = Float.MAX_VALUE
        val path = IntArray(n * 4)
        val best = ByteArray(n)
        val inf = 1e29f
        val met = FloatArray(4); val nm = FloatArray(4)
        for (s0 in 0 until 4) {
            for (s in 0 until 4) met[s] = if (s == s0) 0f else inf
            for (i in 0 until n) {
                nm.fill(2 * inf)
                val w0 = w?.get(wOff + 2 * i) ?: 1f; val w1 = w?.get(wOff + 2 * i + 1) ?: 1f
                val c0 = c[cOff + 2 * i].toInt(); val c1 = c[cOff + 2 * i + 1].toInt()
                for (s in 0 until 4) {
                    if (met[s] >= inf) continue
                    val p1 = (s shr 1) and 1; val p2 = s and 1
                    for (b in 0..1) {
                        val m = met[s] + (if ((b xor p1 xor p2) != c0) w0 else 0f) + (if ((b xor p2) != c1) w1 else 0f)
                        val ns = (b shl 1) or p1
                        if (m < nm[ns]) { nm[ns] = m; path[i * 4 + ns] = s }
                    }
                }
                System.arraycopy(nm, 0, met, 0, 4)
            }
            if (met[s0] >= bestCost) continue
            bestCost = met[s0]
            var s = s0
            for (i in n - 1 downTo 0) { best[i] = ((s shr 1) and 1).toByte(); s = path[i * 4 + s] }
        }
        System.arraycopy(best, 0, u, uOff, n)
        var err = 0
        for (i in 0 until n) {
            val a = best[i].toInt(); val b = best[(i - 1 + n) % n].toInt(); val d = best[(i - 2 + n) % n].toInt()
            if ((a xor b xor d) != c[cOff + 2 * i].toInt()) err++
            if ((a xor d) != c[cOff + 2 * i + 1].toInt()) err++
        }
        return err
    }

    /** CRC-5, I + D² + D⁵. */
    fun crc5(b: ByteArray, n: Int): ByteArray {
        val r = ByteArray(5)
        for (i in 0 until n) {
            val inv = (b[i].toInt() xor r[0].toInt()) and 1
            r[0] = r[1]; r[1] = r[2]; r[2] = (r[3].toInt() xor inv).toByte(); r[3] = r[4]; r[4] = inv.toByte()
        }
        return r
    }

    /** CRC-3, I + D + D³, the three bits complemented. */
    fun crc3(b: ByteArray, n: Int): ByteArray {
        val r = ByteArray(3)
        for (i in 0 until n) {
            val inv = (b[i].toInt() xor r[0].toInt()) and 1
            r[0] = r[1]; r[1] = (r[2].toInt() xor inv).toByte(); r[2] = inv.toByte()
        }
        for (i in 0 until 3) r[i] = (r[i].toInt() xor 1).toByte()
        return r
    }

    private fun finishFrame(coded: ByteArray, band: Int, type: Int, scr: Int): ByteArray {
        val x = ByteArray(DATA_BITS)
        for (j in 0 until DATA_BITS) x[interleaveIndex(j, band, type)] = coded[j]
        if (band == UHF) precode(x)
        scramble(x, scr)
        val out = ByteArray(FRAME_BITS)
        for (i in 0 until HDR_BITS) out[i] = ((HDR shr i) and 1).toByte()
        System.arraycopy(x, 0, out, HDR_BITS, DATA_BITS)
        return out
    }

    /** The 160 bits of a data frame, before the transmission differential (test signals). */
    fun encodeData(f: DataFrame, band: Int): ByteArray {
        val u = ByteArray(PART1 + PART2)
        u[0] = 1
        for (i in 0 until PAYLOAD_BITS) u[1 + i] = (f.payload[i].toInt() and 1).toByte()
        u[67] = f.asb[0]; u[68] = f.asb[1]
        crc5(u, 69).copyInto(u, 69)
        val coded = ByteArray(DATA_BITS)
        convEncode(u, 0, PART1, coded, 0)
        convEncode(u, PART1, PART2, coded, 2 * PART1)
        return finishFrame(coded, band, DATA, f.scramble)
    }

    fun encodeVoice(v: VoiceFrame, band: Int): ByteArray {
        val u = ByteArray(PART1)
        for (i in 0 until 20) u[1 + i] = (v.codec[i].toInt() and 1).toByte()
        u[21] = v.asb[0]; u[22] = v.asb[1]
        crc3(u, 23).copyInto(u, 23)
        val coded = ByteArray(DATA_BITS)
        convEncode(u, 0, PART1, coded, 0)
        for (i in 0 until 100) coded[2 * PART1 + i] = (v.codec[20 + i].toInt() and 1).toByte()
        return finishFrame(coded, band, VOICE, v.scramble)
    }

    /**
     * One frame's 152 data bits (the differential undone) under one band coding and scrambling constant. [forceType]
     * −1 lets the d bit decide. [rel] the reliability of each received bit, for soft decisions.
     */
    fun decode(bits152: ByteArray, band: Int, scr: Int, forceType: Int = -1, rel: FloatArray? = null): Frame? {
        val x = bits152.copyOf()
        scramble(x, scr)
        if (band == UHF) unprecode(x)
        var r: FloatArray? = null
        if (rel != null) {
            var mean = 0f
            for (j in 0 until DATA_BITS) mean += rel[j]
            mean = mean / DATA_BITS + 1e-9f
            var run = Float.MAX_VALUE
            r = FloatArray(DATA_BITS) { j ->
                val a = min(rel[j] / mean, 2f)
                if (band == UHF) { if (LAG[j] == 2 && j > 0) min(a, min(rel[j - 1] / mean, 2f)) else a } else { run = min(run, a); run }
            }
        }
        val c = ByteArray(DATA_BITS)
        val w = FloatArray(DATA_BITS) { 1f }
        for (j in 0 until 2 * PART1) { val k = interleaveIndex(j, band, DATA); c[j] = x[k]; if (r != null) w[j] = r[k] }
        val u = ByteArray(PART1 + PART2)
        val e1 = convDecode(c, 0, PART1, u, 0, r?.let { w }, 0)
        val type = if (forceType >= 0) forceType else u[0].toInt()
        if (u[0].toInt() != type) return null
        for (j in 2 * PART1 until DATA_BITS) { val k = interleaveIndex(j, band, type); c[j] = x[k]; if (r != null) w[j] = r[k] }
        if (type == VOICE) {
            val v = VoiceFrame(scramble = scr)
            for (i in 0 until 20) v.codec[i] = u[1 + i]
            for (i in 0 until 100) v.codec[20 + i] = c[2 * PART1 + i]
            v.asb[0] = u[21]; v.asb[1] = u[22]
            val ok = crc3(u, 23).contentEquals(u.copyOfRange(23, 26))
            return Frame(VOICE, ok, e1, voice = v)
        }
        val e2 = convDecode(c, 2 * PART1, PART2, u, PART1, r?.let { w }, 2 * PART1)
        val d = DataFrame(scramble = scr)
        for (i in 0 until PAYLOAD_BITS) d.payload[i] = u[1 + i]
        d.asb[0] = u[67]; d.asb[1] = u[68]
        val ok = crc5(u, 69).contentEquals(u.copyOfRange(69, 74)) && u[74].toInt() == 0 && u[75].toInt() == 0
        return Frame(DATA, ok, e1 + e2, data = d)
    }

    /** The transmission differential over a stream; returns the carry into the next frame. */
    fun diffEncode(bits: ByteArray, prev0: Int): Int {
        var prev = prev0
        for (i in bits.indices) { val x = bits[i].toInt() and 1; bits[i] = (x xor prev).toByte(); prev = x }
        return prev
    }

    /** Received bits from a frame header (160) to the 152 data bits: the header's last bit is 0. */
    fun frameBits152(raw: ByteArray, off: Int, invert: Boolean): ByteArray {
        var prev = 0
        val f = if (invert) 1 else 0
        return ByteArray(DATA_BITS) { i -> prev = (raw[off + HDR_BITS + i].toInt() xor f) and 1 xor prev; prev.toByte() }
    }

    private val SYNC = intArrayOf(1, 0, 1, 0, 0, 1, 1)

    /** Errors of the 7 header bits after the differential. */
    fun syncErrors(raw: ByteArray, off: Int, invert: Boolean): Int {
        val f = if (invert) 1 else 0
        var e = 0
        for (i in 0 until 7) if (((raw[off + 1 + i].toInt() xor f) and 1) != SYNC[i]) e++
        return e
    }

    // ---- data blocks, HDLC and messages (PAS 0001-3-3, 0001-3-2)

    private fun fnOf(f: DataFrame) = (f.payload[0].toInt() and 1) or ((f.payload[1].toInt() and 1) shl 1)

    /** A data block of bytes (a multiple of 8) as frames with their frame numbers, and the parity frame of a long one. */
    fun blockFrames(bytes: ByteArray, scramble: Int): List<DataFrame> {
        val n = bytes.size / 8
        val out = List(if (n >= 3) n + 1 else n) { DataFrame(scramble = scramble) }
        for (i in 0 until n) for (b in 0 until 64) out[i].payload[2 + b] = ((bytes[i * 8 + b / 8].toInt() shr (b % 8)) and 1).toByte()
        fun fn(f: DataFrame, v: Int) { f.payload[0] = (v and 1).toByte(); f.payload[1] = ((v shr 1) and 1).toByte() }
        when {
            n == 1 -> fn(out[0], 0)
            n == 2 -> { fn(out[0], 1); fn(out[1], 3) }
            n >= 3 -> {
                fn(out[0], 1); fn(out[1], 2)
                for (i in 2 until n - 1) fn(out[i], 3)
                fn(out[n - 1], 2)
                fn(out[n], 1)
                for (b in 2 until PAYLOAD_BITS) { var v = 0; for (i in 0 until n) v = v xor out[i].payload[b].toInt(); out[n].payload[b] = v.toByte() }
            }
        }
        return out
    }

    /** Gathers data frames into blocks: 00 alone; 01 11; 01 10 11 … 11 10 then the parity frame 01. */
    class BlockAssembler {
        private val fr = arrayOfNulls<DataFrame>(MAX + 1)
        private val ok = BooleanArray(MAX + 1)
        private val fns = IntArray(MAX + 1)
        private var n = 0
        private var bad = 0
        var repaired = 0
            private set

        fun reset() { n = 0; bad = 0 }

        private fun finish(dataFrames: Int): ByteArray? {
            if (bad > 0) {
                if (n < 3 || bad > 1) { reset(); return null }
                val k = (0 until n).lastOrNull { !ok[it] } ?: -1
                if (k in 0 until n - 1) {
                    val rebuilt = DataFrame()
                    for (b in 2 until PAYLOAD_BITS) { var v = 0; for (i in 0 until n) if (i != k) v = v xor fr[i]!!.payload[b].toInt(); rebuilt.payload[b] = v.toByte() }
                    fr[k] = rebuilt
                    repaired++
                }
            }
            val bytes = ByteArray(dataFrames * 8)
            for (i in 0 until dataFrames) for (b in 0 until 64) if (fr[i]!!.payload[2 + b].toInt() and 1 != 0) bytes[i * 8 + b / 8] = (bytes[i * 8 + b / 8].toInt() or (1 shl (b % 8))).toByte()
            reset()
            return bytes
        }

        /** A frame (or a lost one, [good] false); the block's bytes once it is complete. */
        fun push(f: DataFrame?, good: Boolean): ByteArray? {
            if (n > MAX) reset()
            val fn = if (good && f != null) fnOf(f) else -1
            if (n == 0) {
                if (!good || f == null) return null
                if (fn == 0) { fr[0] = f; ok[0] = true; n = 1; return finish(1) }
                if (fn != 1) return null
                fr[0] = f; ok[0] = true; fns[0] = 1; n = 1
                return null
            }
            fr[n] = f ?: DataFrame(); ok[n] = good; fns[n] = fn
            n++
            if (!good) { if (++bad > 1) reset(); return null }
            if (n == 2) {
                if (fn == 3) return finish(2)
                if (fn == 2) return null
                reset()
                return if (fn == 0 || fn == 1) push(f, true) else null
            }
            if (fn == 1) {
                val prev = fns[n - 2]
                if (n - 1 >= 3 && (prev == 2 || prev == -1)) return finish(n - 1)
                reset()
                return push(f, true)
            }
            if (fn == 0) { reset(); return push(f, true) }
            return null
        }

        companion object { const val MAX = 16 }
    }

    /** FCS-16 over the bits as sent (LSB of each byte first), x¹⁶ + x¹² + x⁵ + 1, the first 16 bits inverted. */
    private fun fcsRun(bytes: ByteArray, nbits: Int, zeros: Int): Int {
        var r = 0
        for (i in 0 until nbits + zeros) {
            var bit = if (i < nbits) (bytes[i / 8].toInt() shr (i % 8)) and 1 else 0
            if (i < 16) bit = bit xor 1
            r = (r shl 1) or bit
            if (r and 0x10000 != 0) r = r xor 0x11021
        }
        return r and 0xFFFF
    }

    fun fcsOk(b: ByteArray): Boolean = b.size >= 3 && fcsRun(b, b.size * 8, 0) == 0xFFFF

    class Hdlc(val z: Int, val y: Int, val x: Int, val cmd: Int, val info: ByteArray)

    private fun field(t: ByteArray, off: Int, bitOff: Int, n: Int): Int {
        var v = 0
        for (i in 0 until n) { val b = bitOff + i; v = (v shl 1) or ((t[off + b / 8].toInt() shr (7 - b % 8)) and 1) }
        return v
    }

    fun parseHdlc(b: ByteArray): Hdlc? {
        if (b.size < 5 || !fcsOk(b)) return null
        return Hdlc(field(b, 0, 0, 1), field(b, 0, 1, 3), field(b, 0, 4, 12), b[2].toInt() and 0xFF, b.copyOfRange(3, b.size - 2))
    }

    /** An HDLC frame of exactly [nbytes] with its FCS at the end (test signals). */
    fun buildHdlc(z: Int, y: Int, x: Int, cmd: Int, info: ByteArray, nbytes: Int): ByteArray {
        val b = ByteArray(nbytes)
        b[0] = (((z and 1) shl 7) or ((y and 7) shl 4) or ((x shr 8) and 15)).toByte()
        b[1] = (x and 255).toByte()
        b[2] = cmd.toByte()
        for (i in info.indices) if (3 + i < nbytes - 2) b[3 + i] = info[i]
        val f = fcsRun(b, (nbytes - 2) * 8, 16) xor 0xFFFF
        for (i in 0 until 16) { val pos = (nbytes - 2) * 8 + i; if ((f shr (15 - i)) and 1 != 0) b[pos / 8] = (b[pos / 8].toInt() or (1 shl (pos % 8))).toByte() }
        return b
    }

    const val CMD_UI = 0x03
    const val CMD_UI_VCH = 0xC3
    const val CMD_UI_CD = 0xA3

    /** The TSDU in an HDLC frame: an unsegmented UI, or a connection-oriented DT / DTE. */
    fun tsduOf(h: Hdlc): ByteArray? {
        val d = h.info
        val n = d.size
        if (n == 0 || h.cmd == CMD_UI_VCH || h.cmd == CMD_UI_CD) return null
        val ext = (d[0].toInt() shr 7) and 1 != 0; val seg = (d[0].toInt() shr 6) and 1 != 0
        if ((h.cmd and 0xEF) == CMD_UI || (h.cmd and 0xEF) == 0x07) {
            if (ext || seg) return null
            val t = if (n > 3) { val len = d[1].toInt() and 0xFF; if (len < 1 || len > n - 2) return null; d.copyOfRange(2, 2 + len) } else d.copyOfRange(1, n)
            return t.takeIf { it.isNotEmpty() }
        }
        if (h.cmd and 1 == 0) {
            val hasData = (d[0].toInt() shr 5) and 1 != 0
            val code = d[0].toInt() and 0x1F
            if (ext || seg || !hasData || n < 3 || (code != 0x1B && code != 0x1C)) return null
            val len = d[2].toInt() and 0xFF
            if (len < 1 || len > n - 3) return null
            return d.copyOfRange(3, 3 + len)
        }
        return null
    }

    /** UI information carrying one TSDU, for a block of [nbytes] (a single frame has no length byte). */
    fun uiInfo(tsdu: ByteArray, nbytes: Int): ByteArray = if (nbytes > 8) byteArrayOf(0, tsdu.size.toByte()) + tsdu else byteArrayOf(0) + tsdu

    /** The smallest block that holds this TSDU as a UI frame. */
    fun uiBlockBytes(len: Int): Int { if (len <= 2) return 8; var n = 16; while (n - 7 < len) n += 8; return n }

    const val D_SYSTEM_INFO = 0x90
    const val D_GROUP_ACTIVATION = 0x55
    const val D_CALL_CONNECT = 0x34
    const val D_CALL_START = 0x3E
    const val D_CALL_END = 0xE2
    const val D_NEIGHBOURING_CELL = 0x94

    data class SysInfo(
        val country: Int = -1, val systemId: Int = -1, val locArea: Int = -1, val bnId: Int = -1, val bsId: Int = -1, val rswId: Int = -1,
        val uScramble: Int = -1, val channelId: Int = -1, val disconnected: Boolean = false, val bch: Int = 0, val cellConfig: Int = -1,
    ) {
        val muxType: Int get() = if (cellConfig < 0) 0 else (cellConfig shr 2) and 7
    }

    /** D_SYSTEM_INFO (PAS 0001-3-2 4.4.76): the normal form, or the one of a cell cut from its switch. */
    fun parseSysInfo(t: ByteArray): SysInfo? {
        if (t.size < 9 || (t[0].toInt() and 0xFF) != D_SYSTEM_INFO) return null
        val mode = (t[1].toInt() shr 5) and 7
        val bch = (t[1].toInt() shr 4) and 1
        fun cell(off: Int, bit: Int): Pair<Int, Int> = when (field(t, off, bit, 2)) {
            0 -> field(t, off, bit + 2, 6) to field(t, off, bit + 8, 4)
            1 -> field(t, off, bit + 8, 4) to field(t, off, bit + 2, 6)
            else -> -1 to -1
        }
        if (mode == 0) {
            if (t.size < 17) return null
            val (bs, rsw) = cell(7, 0)
            return SysInfo(
                country = t[3].toInt() and 0xFF, systemId = t[4].toInt() and 0xFF, locArea = t[5].toInt() and 0xFF, bnId = t[6].toInt() and 0xFF,
                bsId = bs, rswId = rsw, uScramble = t[10].toInt() and 0xFF, bch = bch, cellConfig = t[2].toInt() and 0xFF,
            )
        }
        if (mode > 4) return null
        val (bs, rsw) = cell(1, 4)
        return SysInfo(bnId = t[3].toInt() and 0xFF, bsId = bs, rswId = rsw, uScramble = t[4].toInt() and 0xFF, channelId = field(t, 7, 4, 12), disconnected = true, bch = bch)
    }

    fun buildSysInfo(s: SysInfo): ByteArray {
        val t = ByteArray(17)
        t[0] = D_SYSTEM_INFO.toByte()
        t[1] = ((s.bch and 1) shl 4).toByte()
        t[2] = s.cellConfig.coerceAtLeast(0).toByte()
        t[3] = s.country.toByte(); t[4] = s.systemId.toByte(); t[5] = s.locArea.toByte(); t[6] = s.bnId.toByte()
        t[7] = (s.bsId and 63).toByte(); t[8] = ((s.rswId and 15) shl 4).toByte()
        t[10] = s.uScramble.toByte()
        return t
    }

    /** What a TSDU says about a call. keyRef −1: no key reference. */
    data class CallSignal(val kind: Kind, val groupId: Int = -1, val channelId: Int = -1, val keyRef: Int = -1, val dScramble: Int = -1) {
        enum class Kind { GroupActivation, CallConnect, CallStart, CallEnd }
    }

    /** A clear call is key type 0 or 15 with key index 0 (PAS 0001-3-2 5.3.41); every other value is a key. */
    fun keyRefClear(k: Int): Boolean = k == 0x00 || k == 0xF0

    fun parseCallSignal(t: ByteArray): CallSignal? {
        if (t.isEmpty()) return null
        val u = { i: Int -> t[i].toInt() and 0xFF }
        return when (u(0)) {
            D_GROUP_ACTIVATION -> if (t.size < 9) null else CallSignal(CallSignal.Kind.GroupActivation, field(t, 1, 4, 12), field(t, 4, 4, 12), u(8), u(7))
            D_CALL_CONNECT -> if (t.size < 15) null else CallSignal(CallSignal.Kind.CallConnect, channelId = field(t, 2, 4, 12), keyRef = u(6), dScramble = u(5))
            D_CALL_START -> {
                var i = 1; var key = -1
                while (i < t.size) {
                    when (u(i++)) {
                        0x83 -> { if (i >= t.size) return null; key = u(i++) }
                        0x03 -> { if (i >= t.size) return null; i += 1 + u(i) }
                        else -> return if (key >= 0) CallSignal(CallSignal.Kind.CallStart, keyRef = key) else null
                    }
                }
                if (i == t.size) CallSignal(CallSignal.Kind.CallStart, keyRef = key) else null
            }
            D_CALL_END, 0x57, 0x0C, 0x0B, 0x58 -> CallSignal(CallSignal.Kind.CallEnd)
            else -> null
        }
    }

    fun buildGroupActivation(groupId: Int, channelId: Int, dScramble: Int, keyRef: Int): ByteArray = byteArrayOf(
        D_GROUP_ACTIVATION.toByte(), ((groupId shr 8) and 15).toByte(), (groupId and 255).toByte(), 0,
        ((channelId shr 8) and 15).toByte(), (channelId and 255).toByte(), dScramble.toByte(), dScramble.toByte(), keyRef.toByte(),
    )

    /** The downlink CODOP names of PAS 0001-3-2 4.5; null for a code it does not list. */
    fun codopName(c: Int): String? = CODOPS[c]

    private val CODOPS = mapOf(
        0x08 to "D_REJECT", 0x09 to "D_REFUSAL", 0x0A to "D_END", 0x0B to "D_BACK_CCH", 0x0C to "D_RELEASE", 0x0F to "D_HOOK_ON_INVITATION",
        0x10 to "D_RETURN", 0x12 to "D_CALL_WAITING", 0x13 to "D_AUTHENTICATION", 0x16 to "D_AUTHORISATION", 0x18 to "D_CHANNEL_INIT",
        0x21 to "D_REGISTRATION_NAK", 0x22 to "D_REGISTRATION_ACK", 0x23 to "D_FORCED_REGISTRATION", 0x25 to "D_LOCATION_ACTIVITY_ACK",
        0x31 to "D_CALL_ALERT", 0x32 to "D_CALL_SETUP", 0x34 to "D_CALL_CONNECT", 0x35 to "D_CALL_SWITCH", 0x39 to "D_TRANSFER_NAK",
        0x3E to "D_CALL_START", 0x42 to "D_FUNCTIONAL_SHORT_DATA", 0x45 to "D_DATA_MSG_DOWN", 0x46 to "D_EXPLICIT_SHORT_DATA",
        0x48 to "D_DATA_END", 0x49 to "D_DATAGRAM_NOTIFY", 0x4A to "D_DATAGRAM", 0x4B to "D_BROADCAST", 0x4C to "D_DATA_SERV",
        0x4E to "D_DATA_DOWN_STATUS", 0x53 to "D_EMERGENCY_NOTIFICATION", 0x55 to "D_GROUP_ACTIVATION", 0x56 to "D_ECH_ACTIVATION",
        0x57 to "D_GROUP_END", 0x58 to "D_GROUP_IDLE", 0x59 to "D_GROUP_REJECT", 0x5A to "D_ECH_REJECT", 0x5B to "D_GROUP_PAGING",
        0x5C to "D_BROADCAST_NOTIFICATION", 0x5F to "D_EMERGENCY_ACK", 0x60 to "D_CONNECT_DCH", 0x62 to "D_CONNECT_CCH",
        0x63 to "D_DATA_AUTHENTICATION", 0x64 to "D_DATA_REQUEST", 0x65 to "D_DCH_OPEN", 0x67 to "D_EXTENDED_STATUS", 0x68 to "D_CCH_OPEN",
        0x69 to "D_BROADCAST_WAITING", 0x70 to "D_ACCESS_DISABLED", 0x71 to "D_TRAFFIC_ENABLED", 0x72 to "D_TRAFFIC_DISABLED",
        0x76 to "D_DEVIATION_ON", 0x77 to "D_ABILITY_MNGT", 0x78 to "D_SERVICE_DISABLED", 0x80 to "D_EMERGENCY_NAK",
        0x82 to "D_GROUP_OVERLOAD_ID", 0x83 to "D_ECH_OVERLOAD_ID", 0x84 to "D_PRIORITY_GRP_WAITING", 0x86 to "D_OC_ACTIVATION",
        0x87 to "D_OC_REJECT", 0x88 to "D_OC_PAGING", 0x90 to "D_SYSTEM_INFO", 0x92 to "D_GROUP_LIST", 0x93 to "D_GROUP_COMPOSITION",
        0x94 to "D_NEIGHBOURING_CELL", 0x95 to "D_ECCH_DESCRIPTION", 0x96 to "D_ADDITIONAL_PARTICIPANTS", 0x97 to "D_DDCH_DESCRIPTION",
        0x98 to "D_TKG_PRIO_LIST", 0x99 to "D_GROUP_MASTER", 0xC5 to "D_INFORMATION_DELIVERY", 0xE0 to "D_CALL_ACTIVATION",
        0xE1 to "D_CALL_COMPOSITION", 0xE2 to "D_CALL_END", 0xE3 to "D_CALL_OVERLOAD_ID",
    )
}

sealed interface TetrapolEvent {
    /** The frames were found: band coding, scrambling constant and polarity. */
    data class Locked(val band: Int, val scramble: Int, val inverted: Boolean) : TetrapolEvent
    data class Cell(val info: Tetrapol.SysInfo, val scramble: Int) : TetrapolEvent
    /** A group call a control channel announces, on [channelId], clear or encrypted by its key reference. */
    data class Group(val groupId: Int, val channelId: Int, val dScramble: Int, val keyRef: Int) : TetrapolEvent {
        val clear: Boolean get() = Tetrapol.keyRefClear(keyRef)
    }
    /** Any other signalling message, by name. */
    data class Message(val codop: Int, val name: String) : TetrapolEvent
    /** Voice frames on a traffic channel (counted, never decoded). */
    data class Voice(val frames: Int) : TetrapolEvent
    data object Lost : TetrapolEvent
}

/**
 * The receiver: 2.048 MS/s to 64 kS/s (8 samples a bit), an FM discriminator, symbol timing, frame sync on three
 * headers in a row in either polarity, then the band coding and scrambling constant found by the frames' CRCs.
 */
class TetrapolReceiver(private val onEvent: (TetrapolEvent) -> Unit) {
    private val d1 = Decimator(8, 0.03, taps = 48)
    private val d2 = FloatDecimator(4, 6_000.0 / 256_000.0, 64)
    private val aR = FloatArray(65536); private val aI = FloatArray(65536)
    private val bR = FloatArray(16384); private val bI = FloatArray(16384)
    private var lr = 0f; private var li = 0f
    private var dc = 0.0; private var dcN = 0
    private var dq = FloatArray(1 shl 15); private var dqN = 0
    private var tsym = SPS.toDouble()

    private var raw = ByteArray(1 shl 15); private var rel = FloatArray(1 shl 15); private var rawN = 0
    private var scan = 0
    private var sync = 0
    private var frameAt = 0
    private var invert = false
    private var candFrames = 0; private var misses = 0; private var lostRun = 0
    private var band = 0; private var scr = -1
    private val stat = Array(2) { IntArray(128) }
    private val pending = ArrayDeque<Pair<ByteArray, FloatArray>>()
    private val asmMain = Tetrapol.BlockAssembler(); private val asmVch = Tetrapol.BlockAssembler(); private val asmBch = Tetrapol.BlockAssembler()
    private val asmOther = Tetrapol.BlockAssembler()
    private var sfn = -1
    private var muxType = 0
    private var sawVoice = false
    private var voiceRun = 0
    private var powerSum = 0.0; private var powerN = 0

    var framesOk = 0
        private set
    var framesBad = 0
        private set
    val locked: Boolean get() = scr >= 0
    val synced: Boolean get() = sync == 2

    fun takePowerDb(): Double { val v = if (powerN > 0) 10 * kotlin.math.log10(powerSum / powerN + 1e-15) else -150.0; powerSum = 0.0; powerN = 0; return v }

    fun feed(buf: ByteArray, len: Int) {
        var off = 0
        while (off < len) {
            val n = minOf(len - off, 2 * 8 * 8192)
            val chunk = if (off == 0 && n == len) buf else buf.copyOfRange(off, off + n)
            val k = d1.process(chunk, n, aR, aI, 0)
            val m = d2.process(aR, aI, k, bR, bI)
            feedBaseband(bR, bI, m)
            off += n
        }
    }

    /** Complex samples at 64 kS/s, the channel at 0 Hz. */
    fun feedBaseband(re: FloatArray, im: FloatArray, count: Int) {
        for (i in 0 until count) {
            val zr = re[i]; val zi = im[i]
            powerSum += (zr * zr + zi * zi).toDouble(); powerN++
            val d = atan2(zi * lr - zr * li, zr * lr + zi * li)
            val first = lr == 0f && li == 0f
            lr = zr; li = zi
            if (first) continue
            if (dcN < 8000) dcN++
            dc += (d - dc) / dcN
            if (dqN == dq.size) dq = dq.copyOf(dq.size * 2)
            dq[dqN++] = (d - dc).toFloat()
        }
        symbols()
        frames()
    }

    private fun soft(c: Double): Float {
        val i0 = c.roundToLong().toInt() - SPS / 2
        var s = 0f
        for (k in 0 until SPS) s += dq[i0 + k]
        return s
    }

    private fun symbols() {
        while (tsym + SPS / 2 + 3 < dqN) {
            if (tsym < SPS / 2 + 3) { tsym += SPS; continue }
            val s = soft(tsym); val ae = abs(soft(tsym - 2)); val al = abs(soft(tsym + 2))
            var err = (al - ae) / (ae + al + 1e-9f)
            if (!err.isFinite()) err = 0f
            if (rawN == raw.size) { raw = raw.copyOf(raw.size * 2); rel = rel.copyOf(rel.size * 2) }
            raw[rawN] = if (s < 0f) 1 else 0; rel[rawN] = abs(s); rawN++
            tsym += SPS + 0.4 * err
        }
        val drop = tsym.toInt() - SPS * 2
        if (drop > 4096) { System.arraycopy(dq, drop, dq, 0, dqN - drop); dqN -= drop; tsym -= drop }
    }

    private fun frames() {
        val f = Tetrapol.FRAME_BITS
        while (true) {
            if (sync == 0) {
                if (rawN < scan + 3 * f + 8) break
                var found = false
                for (inv in booleanArrayOf(false, true)) {
                    if (found) break
                    if (Tetrapol.syncErrors(raw, scan, inv) + Tetrapol.syncErrors(raw, scan + f, inv) + Tetrapol.syncErrors(raw, scan + 2 * f, inv) <= 1) { found = true; invert = inv }
                }
                if (!found) { scan++; continue }
                sync = 1; frameAt = scan; candFrames = 0; misses = 0; scr = -1; clearStat()
                continue
            }
            if (rawN < frameAt + f + 8) break
            var e = Tetrapol.syncErrors(raw, frameAt, invert)
            if (e > 1) {
                loop@ for (d in 1..2) for (sg in intArrayOf(-1, 1)) {
                    val at = frameAt + sg * d
                    if (at >= 0 && Tetrapol.syncErrors(raw, at, invert) == 0) { frameAt = at; e = 0; break@loop }
                }
            }
            if (e > 1) { if (++misses >= 6) { loseSync(); continue } } else if (misses > 0) misses--
            onFrame(frameAt)
            if (sync == 0) continue
            frameAt += f
        }
        val keep = if (sync == 0) scan else maxOf(0, frameAt - 4)
        if (keep > 4096) {
            System.arraycopy(raw, keep, raw, 0, rawN - keep); System.arraycopy(rel, keep, rel, 0, rawN - keep)
            rawN -= keep
            if (sync == 0) { scan -= keep; frameAt = 0 } else frameAt -= keep
        }
    }

    private fun clearStat() { for (s in stat) s.fill(0) }

    private fun good(f: Tetrapol.Frame?, search: Boolean = false): Boolean {
        if (f == null || !f.ok) return false
        return if (f.type == Tetrapol.VOICE) f.metric <= (if (search) 3 else 6) else f.metric <= (if (search) 10 else 20)
    }

    private fun detect(bits: ByteArray, r: FloatArray) {
        for (b in 0..1) {
            val bd = if (b == 0) Tetrapol.UHF else Tetrapol.VHF
            for (s in 0 until 128) {
                if (good(Tetrapol.decode(bits, bd, s, -1, r), true)) stat[b][s] += 2 else if (stat[b][s] > 0) stat[b][s]--
            }
        }
        var bb = 0; var bs = 0; var best = -1; var second = -1
        for (b in 0..1) for (s in 0 until 128) {
            val v = stat[b][s]
            if (v > best) { second = best; best = v; bb = b; bs = s } else if (v > second) second = v
        }
        if (best >= 4 && best >= second + 4) {
            band = if (bb == 0) Tetrapol.UHF else Tetrapol.VHF
            scr = bs
            clearStat()
            onEvent(TetrapolEvent.Locked(band, scr, invert))
        }
    }

    private fun onFrame(at: Int) {
        val bits = Tetrapol.frameBits152(raw, at, invert)
        val r = rel.copyOfRange(at + Tetrapol.HDR_BITS, at + Tetrapol.FRAME_BITS)
        if (sync == 1) {
            candFrames++
            detect(bits, r)
            if (scr >= 0) sync = 2
            else if (candFrames >= 12) { loseSync(); return }
        } else if (scr < 0) detect(bits, r)
        if (scr < 0) {
            pending.addLast(bits to r)
            if (pending.size > 50) pending.removeFirst()
            return
        }
        while (pending.isNotEmpty()) { val (pb, pr) = pending.removeFirst(); dispatch(Tetrapol.decode(pb, band, scr, -1, pr)) }
        dispatch(Tetrapol.decode(bits, band, scr, -1, r))
        if (lostRun >= 25) {
            scr = -1; lostRun = 0; sfn = -1; sawVoice = false; clearStat()
            onEvent(TetrapolEvent.Lost)
        }
    }

    private fun loseSync() {
        sync = 0; scan = frameAt + 1; scr = -1
        pending.clear()
        asmMain.reset(); asmVch.reset(); asmBch.reset(); asmOther.reset()
        sfn = -1; sawVoice = false; clearStat()
    }

    private enum class Chan { Sdch, Bch, Other, Vch }

    /** Where a data frame goes: the superframe position of a control channel, or the ASB bit of a traffic channel. */
    private fun route(f: Tetrapol.Frame?): Chan {
        if (sfn >= 0) {
            val m = sfn % 100
            return when {
                m <= 3 -> Chan.Bch
                m == 98 || m == 99 || (muxType == 1 && (m == 48 || m == 49)) || m % 25 == 14 -> Chan.Other
                else -> Chan.Sdch
            }
        }
        if (sawVoice && f != null && f.data.asb[0].toInt() != 0) return Chan.Vch
        return Chan.Sdch
    }

    private fun assembler(c: Chan) = when (c) { Chan.Bch -> asmBch; Chan.Other -> asmOther; Chan.Vch -> asmVch; Chan.Sdch -> asmMain }

    private fun dispatch(f: Tetrapol.Frame?) {
        if (sfn >= 0) sfn = (sfn + 1) % 200
        if (f != null && good(f)) {
            lostRun = 0
            framesOk++
            if (f.type == Tetrapol.VOICE) {
                sawVoice = true
                if (++voiceRun >= 50) { onEvent(TetrapolEvent.Voice(voiceRun)); voiceRun = 0 }
                return
            }
            if (voiceRun > 0) { onEvent(TetrapolEvent.Voice(voiceRun)); voiceRun = 0 }
            val ch = route(f)
            assembler(ch).push(f.data, true)?.let { onBlock(it, ch) }
            return
        }
        framesBad++
        lostRun++
        assembler(route(null)).push(null, false)
    }

    private fun onBlock(bytes: ByteArray, ch: Chan) {
        if (ch == Chan.Other || ch == Chan.Vch) return
        val h = Tetrapol.parseHdlc(bytes) ?: return
        val t = Tetrapol.tsduOf(h) ?: return
        val si = Tetrapol.parseSysInfo(t)
        if (si != null) {
            // the BCH's D_SYSTEM_INFO ends in frame 3 or 103 of the superframe
            if ((ch == Chan.Bch || sfn < 0) && bytes.size == 24 && !si.disconnected) { sfn = 100 * si.bch + 3; muxType = si.muxType }
            onEvent(TetrapolEvent.Cell(si, scr))
            return
        }
        val cs = Tetrapol.parseCallSignal(t)
        if (cs?.kind == Tetrapol.CallSignal.Kind.GroupActivation) { onEvent(TetrapolEvent.Group(cs.groupId, cs.channelId, cs.dScramble, cs.keyRef)); return }
        val c = t[0].toInt() and 0xFF
        onEvent(TetrapolEvent.Message(c, Tetrapol.codopName(c) ?: "0x%02X".format(c)))
    }

    companion object {
        const val SAMPLE_RATE = 2_048_000
        const val SPS = 8
        const val WORK_RATE = 64_000

        /**
         * A baseband test signal at 64 kS/s: [bits] (the frames' bits before the differential) as GMSK-like FM, ±2 kHz.
         */
        fun modulate(bits: ByteArray, invert: Boolean = true): Pair<FloatArray, FloatArray> {
            val coded = bits.copyOf()
            Tetrapol.diffEncode(coded, 0)
            val n = coded.size * SPS
            val re = FloatArray(n); val im = FloatArray(n)
            var ph = 0.0
            // a short Gaussian-ish smoothing of the ±1 levels
            val lvl = FloatArray(n) { val b = coded[it / SPS].toInt(); val v = if (b == 0) 1f else -1f; if (invert) -v else v }
            val sm = FloatArray(n)
            for (i in 0 until n) { var s = 0f; var c = 0; for (k in -3..3) { val j = i + k; if (j in 0 until n) { s += lvl[j]; c++ } }; sm[i] = s / c }
            for (i in 0 until n) {
                ph += 2 * PI * 2000.0 * sm[i] / WORK_RATE
                re[i] = cos(ph).toFloat(); im[i] = sin(ph).toFloat()
            }
            return re to im
        }
    }
}
