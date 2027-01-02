package com.allnetworktools.data.sdr

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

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
    /** The bits of each of a frame's two cyclic codes. */
    internal const val PART1 = 26
    internal const val PART2 = 50

    class DataFrame(val payload: ByteArray = ByteArray(PAYLOAD_BITS), val asb: ByteArray = ByteArray(2), var scramble: Int = 0)
    class VoiceFrame(val codec: ByteArray = ByteArray(VOICE_BITS), val asb: ByteArray = ByteArray(2), var scramble: Int = 0)
    /** [ok]: the check agrees and the frame, sent again, would look like what came; [metric]: how many of its bits came differently. */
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
    internal fun lag(j: Int): Int = LAG[j]

    /** s(k) = s(k−1) + s(k−7), s(0..6) = 1: the 127-bit scrambling sequence. */
    private val SCR = ByteArray(127).also { s -> for (k in 0 until 7) s[k] = 1; for (k in 7 until 127) s[k] = (s[k - 1].toInt() xor s[k - 7].toInt()).toByte() }

    fun scrambleBit(k: Int, scr: Int): Int = if (scr <= 0) 0 else SCR[(k + scr) % 127].toInt()

    private fun scramble(x: ByteArray, scr: Int) { if (scr > 0) for (k in 0 until DATA_BITS) x[k] = (x[k].toInt() xor SCR[(k + scr) % 127].toInt()).toByte() }
    private fun precode(x: ByteArray) { for (j in 1 until DATA_BITS) x[j] = (x[j].toInt() xor x[j - LAG[j]].toInt()).toByte() }

    /** Bit [j] of the cyclic rate-1/2 code of the [n] bits of [u] from [uOff] on: C2i = bi + bi−1 + bi−2, C2i+1 = bi + bi−2, the indices wrapping round. */
    internal fun codedBit(u: ByteArray, uOff: Int, n: Int, j: Int): Int {
        val i = j / 2
        val v = u[uOff + i].toInt() xor u[uOff + (i - 2 + n) % n].toInt()
        return if (j % 2 == 0) v xor u[uOff + (i - 1 + n) % n].toInt() else v
    }

    private fun convEncode(u: ByteArray, uOff: Int, n: Int, c: ByteArray, cOff: Int) { for (j in 0 until 2 * n) c[cOff + j] = codedBit(u, uOff, n, j).toByte() }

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

    /** Whether the bits [u] of both codes are a frame's: the check, and for data the three bits that never change. */
    internal fun intact(u: ByteArray, type: Int): Boolean {
        val r = if (type == VOICE) crc3(u, 23) else crc5(u, 69)
        val at = if (type == VOICE) 23 else 69
        for (i in r.indices) if (r[i] != u[at + i]) return false
        return type == VOICE || u[0].toInt() == 1 && u[74].toInt() == 0 && u[75].toInt() == 0
    }

    /** One frame's 152 data bits (the differential undone), all of them as sure, under one band coding and scrambling constant. */
    fun decode(bits152: ByteArray, band: Int, scr: Int): Frame = TetrapolDecoder().decode(FloatArray(DATA_BITS) { if (bits152[it].toInt() == 0) 4f else -4f }, band, scr)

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
 * The receiver: 2.048 MS/s to 64 kS/s (8 samples a bit), wide enough for a crystal 20 ppm off, the bits by [TetrapolDemod], the frames by
 * their headers added up in either polarity, then the band coding and scrambling constant that explain them best.
 * [short] is for a capture of under [LOOK_SECONDS], which has to give its carrier away sooner.
 */
class TetrapolReceiver(short: Boolean = false, private val onEvent: (TetrapolEvent) -> Unit) {
    private val d1 = Decimator(8, 0.03, taps = 48)
    private val d2 = FloatDecimator(4, 20_000.0 / 256_000.0, 64, 60.0)
    private val aR = FloatArray(65536); private val aI = FloatArray(65536)
    private val bR = FloatArray(16384); private val bI = FloatArray(16384)
    private val demod = TetrapolDemod(short, ::bits)
    private val decoder = TetrapolDecoder()

    /** The bits kept, the first of them being bit [base] since the start. */
    private var soft = FloatArray(1 shl 14); private var softN = 0
    private var base = 0L
    /**
     * How strongly each place looks like a frame's start: its first bit modulo 160, then the same with every other bit turned over (a carrier that is not
     * inverted). Older frames fade, by half in ten.
     */
    private val heads = FloatArray(2 * PLACES)
    private var top = 0
    /** Places that look like a frame's start while the coding is not known: a channel at rest repeats one frame, whose bits look like a header in several. */
    private class Place(val at: Int, var next: Long) { val score = FloatArray(256); var n = 0; var read = 0; var voices = 0; var coding = -1 }
    private val places = ArrayList<Place>()
    private val frame = FloatArray(Tetrapol.DATA_BITS)
    /** The place the frames are read from, and the first bit of the next one. */
    private var start = -1
    private var next = 0L
    private var waited = 0
    private var lostRun = 0
    /** [framesOk] when the coding was found. */
    private var okBefore = 0
    private var band = 0; private var scr = -1
    private val asmMain = Tetrapol.BlockAssembler(); private val asmVch = Tetrapol.BlockAssembler(); private val asmBch = Tetrapol.BlockAssembler()
    private val asmOther = Tetrapol.BlockAssembler()
    private var sfn = -1
    private var muxType = 0
    private var sawVoice = false
    private var talking = false
    private var doubtful = 0
    private var voiceRun = 0

    var framesOk = 0
        private set
    var framesBad = 0
        private set
    val locked: Boolean get() = scr >= 0
    val synced: Boolean get() = start >= 0

    fun takePowerDb(): Double = demod.takePowerDb()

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
    fun feedBaseband(re: FloatArray, im: FloatArray, count: Int) = demod.feed(re, im, count)

    private fun bits(s: FloatArray, n: Int) {
        if (softN + n > soft.size) soft = soft.copyOf(2 * soft.size)
        System.arraycopy(s, 0, soft, softN, n)
        for (i in maxOf(0, softN - Tetrapol.HDR_BITS + 1) until softN + n - Tetrapol.HDR_BITS + 1) {
            val m = ((base + i) % PLACES).toInt()
            heads[m] = heads[m] * FADE + abs(header(i, false)); heads[PLACES + m] = heads[PLACES + m] * FADE + abs(header(i, true))
        }
        softN += n
        top = 0
        for (m in 1 until heads.size) if (heads[m] > heads[top]) top = m
        if (scr < 0) settle() else if (lostRun >= 4 && top != start && heads[top] > 1.12f * heads[start] && heads[top] > least(5f)) {
            // The frames moved: a bit was lost or won, or another station took over. While they are read they have not, whatever else looks like a header; and only one that is read puts an end to the count of those that are not.
            start = top; next = firstAt(start, next); rest()
        }
        while (scr >= 0 && next + Tetrapol.FRAME_BITS <= base + softN) {
            load(start, next); next += Tetrapol.FRAME_BITS
            dispatch(decoder.decode(frame, band, scr))
            if (lostRun >= 60) lose()
        }
        val drop = if (scr >= 0) (next - base).toInt() else softN - KEPT
        if (drop > 2048) { System.arraycopy(soft, drop, soft, 0, softN - drop); softN -= drop; base += drop }
    }

    /** The eight bits at [i] against a header's, its sign not known; [turned]: with every other bit turned over. */
    private fun header(i: Int, turned: Boolean): Float {
        var v = 0f
        for (b in 0 until Tetrapol.HDR_BITS) v += if (((Tetrapol.HDR shr b) and 1 != 0) != (turned && (base + i + b) and 1L != 0L)) -soft[i + b] else soft[i + b]
        return v
    }

    /** What a place must reach to stand [sigmas] out of all of them. */
    private fun least(sigmas: Float): Float {
        var sum = 0.0; var sq = 0.0
        for (v in heads) { sum += v; sq += v * v }
        val mean = sum / heads.size
        return (mean + sigmas * sqrt(maxOf(0.0, sq / heads.size - mean * mean))).toFloat()
    }

    /** The first bit from [from] on, and still kept, where a frame begins at place [at]. */
    private fun firstAt(at: Int, from: Long): Long { val f = maxOf(base, from); return f + Math.floorMod(at - f, PLACES.toLong()) }

    /** The frame whose header is bit [from], its sign set by it. */
    private fun load(at: Int, from: Long) {
        val turned = at >= PLACES
        val i = (from - base).toInt()
        val minus = header(i, turned) < 0
        for (j in frame.indices) { val v = soft[i + Tetrapol.HDR_BITS + j]; frame[j] = if (minus != (turned && (from + j) and 1L != 0L)) -v else v }
    }

    /**
     * Looks for the frames and their coding. At each likely place the 256 codings add up how well they explain the frames that came. One is taken when
     * it stands alone and reads a data frame or three of voice; or when it reads three of data, for frames that are all alike tell no more together than one.
     */
    private fun settle() {
        val least = maxOf(0.85f * heads[top], least(2.5f))
        places.removeAll { heads[it.at] < least }
        for (m in heads.indices) if (heads[m] >= least && places.size < 8 && places.none { it.at == m }) places += Place(m, firstAt(m, base + maxOf(0, softN - 8 * PLACES)))
        for (p in places) while (p.next + Tetrapol.FRAME_BITS <= base + softN) {
            load(p.at, p.next); p.next += Tetrapol.FRAME_BITS
            if (weigh(p)) { lock(p); return }
        }
        // Nothing to read on this carrier, or no carrier.
        if (++waited >= 80) { demod.retune(); forget() }
    }

    /** One more frame at [p]; true when its coding is settled. */
    private fun weigh(p: Place): Boolean {
        decoder.weigh(frame, p.score)
        p.n++
        var best = 0; var second = -1f; var sum = 0.0; var sq = 0.0
        for (h in p.score.indices) { val v = p.score[h]; sum += v; sq += v * v; if (v > p.score[best]) best = h }
        for (h in p.score.indices) if (h != best && p.score[h] > second) second = p.score[h]
        if (best != p.coding) { p.coding = best; p.read = 0; p.voices = 0 }
        if (p.n < 4) return false
        val f = decoder.decode(frame, bandOf(best), best % 128)
        if (!f.ok) return false
        if (f.type == Tetrapol.DATA && ++p.read >= 3) return true
        // Anything passes for a voice frame now and then, and a voice in FM repeats itself enough for a coding to stand out.
        if (f.type == Tetrapol.VOICE && ++p.voices < 3) return false
        val sd = sqrt(maxOf(1e-9, sq / 256 - (sum / 256) * (sum / 256)))
        return p.score[best] > sum / 256 + 5.5 * sd && p.score[best] - second > 1.5 * sd
    }

    private fun bandOf(coding: Int) = if (coding < 128) Tetrapol.UHF else Tetrapol.VHF

    private fun lock(p: Place) {
        band = bandOf(p.coding); scr = p.coding % 128
        start = p.at
        // The frames already here are read too.
        next = firstAt(start, base)
        places.clear(); waited = 0; lostRun = 0; okBefore = framesOk
        onEvent(TetrapolEvent.Locked(band, scr, start < PLACES))
    }

    private fun lose() {
        // Another station may have come on another carrier: what followed the last frame read is gone through again, unless too little was read to trust the coding.
        val back = if (framesOk - okBefore >= 20) (base + softN - next).toInt() + lostRun * Tetrapol.FRAME_BITS else 0
        scr = -1; start = -1
        rest(); forget()
        onEvent(TetrapolEvent.Lost)
        demod.retune(back)
    }

    private fun forget() { heads.fill(0f); places.clear(); waited = 0; base += softN; softN = 0 }

    /** What the frames before said no longer holds. */
    private fun rest() {
        asmMain.reset(); asmVch.reset(); asmBch.reset(); asmOther.reset()
        sfn = -1; sawVoice = false; talking = false; doubtful = 0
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

    private fun dispatch(f: Tetrapol.Frame) {
        if (sfn >= 0) sfn = (sfn + 1) % 200
        if (f.ok && f.type == Tetrapol.VOICE) {
            // One frame in a hundred of anything else passes for voice: it is believed from three on, with no data between.
            doubtful++
            if (talking || doubtful >= 3) {
                lostRun = 0
                framesOk += doubtful
                sawVoice = true; talking = true
                voiceRun += doubtful; doubtful = 0
                if (voiceRun >= 50) { onEvent(TetrapolEvent.Voice(voiceRun)); voiceRun = 0 }
                return
            }
        } else if (f.ok) {
            lostRun = 0
            framesOk++
            framesBad += doubtful; doubtful = 0
            talking = false
            if (voiceRun > 0) { onEvent(TetrapolEvent.Voice(voiceRun)); voiceRun = 0 }
            val ch = route(f)
            assembler(ch).push(f.data, true)?.let { onBlock(it, ch) }
            return
        } else {
            framesBad++
            if (doubtful > 0) { doubtful--; framesBad++ }
        }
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
        const val BAUD = 8_000
        const val SPS = 8
        const val WORK_RATE = 64_000
        /** What one look for the carrier takes, and a little more. */
        const val LOOK_SECONDS = 0.55
        private const val PLACES = Tetrapol.FRAME_BITS
        private const val FADE = 0.93f
        /** The bits kept while the coding is not known: 50 frames. */
        private const val KEPT = 50 * Tetrapol.FRAME_BITS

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
