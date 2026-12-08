package com.allnetworktools

import com.allnetworktools.data.sdr.Dab
import com.allnetworktools.data.sdr.DabRs
import com.allnetworktools.data.sdr.DabSubchannelDecoder
import com.allnetworktools.data.sdr.Fft
import com.allnetworktools.data.sdr.Viterbi7

/**
 * A DAB+ transmitter for the tests, written from the standard the other way round: FIGs into FIBs, superframes into
 * logical frames, convolutional coding and puncturing, time and frequency interleaving, π/4-DQPSK and OFDM.
 */
object DabTx {
    private val coder = Viterbi7(Viterbi7.DAB)

    fun bitsOf(bytes: ByteArray): ByteArray {
        val out = ByteArray(bytes.size * 8)
        for (i in bytes.indices) for (b in 0 until 8) out[i * 8 + b] = ((bytes[i].toInt() ushr (7 - b)) and 1).toByte()
        return out
    }

    /** A FIB: the FIGs, padding, CRC. */
    fun fib(figs: ByteArray): ByteArray {
        require(figs.size <= 30)
        val f = ByteArray(32)
        figs.copyInto(f)
        for (i in figs.size until 30) f[i] = if (i == figs.size) 0xFF.toByte() else 0
        val c = Dab.crc16(f, 0, 30)
        f[30] = (c ushr 8).toByte(); f[31] = c.toByte()
        return f
    }

    fun fig0(ext: Int, body: ByteArray, pd: Boolean = false) = byteArrayOf(((0 shl 5) or (body.size + 1)).toByte(), ((if (pd) 0x20 else 0) or ext).toByte()) + body

    fun fig1Label(ext: Int, id: Int, label: String, mask: Int = 0xFF00): ByteArray {
        val l = label.padEnd(16).take(16).toByteArray(Charsets.ISO_8859_1)
        val body = byteArrayOf((id ushr 8).toByte(), id.toByte()) + l + byteArrayOf((mask ushr 8).toByte(), mask.toByte())
        return byteArrayOf(((1 shl 5) or (body.size + 1)).toByte(), ext.toByte()) + body
    }

    /** FIG 0/1 long form, EEP. */
    fun subchannel(id: Int, start: Int, size: Int, level: Int, optionB: Boolean) = byteArrayOf(
        ((id shl 2) or (start ushr 8)).toByte(), start.toByte(),
        (0x80 or ((if (optionB) 1 else 0) shl 4) or ((level - 1) shl 2) or (size ushr 8)).toByte(), size.toByte(),
    )

    /** FIG 0/2, one audio component. */
    fun service(sid: Int, sub: Int, dabPlus: Boolean = true) = byteArrayOf(
        (sid ushr 8).toByte(), sid.toByte(), 0x01,
        (if (dabPlus) 63 else 0).toByte(), ((sub shl 2) or 0x02).toByte(),
    )

    /** The 2304 coded bits of a FIC block from three FIBs. */
    fun ficBlock(fibs: List<ByteArray>): ByteArray {
        require(fibs.size == 3)
        val bits = bitsOf(fibs[0] + fibs[1] + fibs[2])
        val prbs = Dab.prbs(768)
        val input = ByteArray(774)
        for (i in 0 until 768) input[i] = (bits[i].toInt() xor prbs[i].toInt()).toByte()
        val coded = coder.encode(input)
        val out = ArrayList<Byte>(2304)
        val pi16 = Dab.puncture(16)
        val pi15 = Dab.puncture(15)
        var o = 0
        for (blk in 0 until 24) {
            val pi = if (blk < 21) pi16 else pi15
            for (k in 0 until 128) { if (pi[k and 31]) out += coded[o]; o++ }
        }
        for (k in 0 until 24) { if (Dab.PI_X[k]) out += coded[o]; o++ }
        check(out.size == 2304)
        return out.toByteArray()
    }

    /** One logical frame (3 × bitrate bytes) of an EEP sub-channel as its size × 64 coded bits, before time interleaving. */
    fun eepFrame(frame: ByteArray, bitrate: Int, level: Int, optionB: Boolean): ByteArray {
        val bits = bitsOf(frame)
        val prbs = Dab.prbs(bits.size)
        val input = ByteArray(bits.size + 6)
        for (i in bits.indices) input[i] = (bits[i].toInt() xor prbs[i].toInt()).toByte()
        val coded = coder.encode(input)
        val plan = Dab.eepPlan(bitrate, level, optionB)
        val pi1 = Dab.puncture(plan[1])
        val pi2 = Dab.puncture(plan[3])
        val out = ArrayList<Byte>()
        var o = 0
        repeat(plan[0]) { for (k in 0 until 128) { if (pi1[k and 31]) out += coded[o]; o++ } }
        repeat(plan[2]) { for (k in 0 until 128) { if (pi2[k and 31]) out += coded[o]; o++ } }
        for (k in 0 until 24) { if (Dab.PI_X[k]) out += coded[o]; o++ }
        return out.toByteArray()
    }

    /** Time interleaving of a sub-channel: bit i of a CIF leaves MAP[i mod 16] CIFs late. */
    class Interleaver(val size: Int) {
        private val past = ArrayDeque<ByteArray>()
        fun next(cif: ByteArray): ByteArray {
            past.addFirst(cif)
            while (past.size > 16) past.removeLast()
            return ByteArray(size) { i -> past.elementAtOrNull(DabSubchannelDecoder.MAP[i and 15])?.get(i) ?: 0 }
        }
    }

    /**
     * A DAB+ superframe of [frameBytes] × 5 bytes: [aus] access units (with room for the CRC each, spread over the
     * space), the header for [header], RS parity and the fire code.
     */
    fun superframe(frameBytes: Int, header: Int, aus: List<ByteArray>): ByteArray {
        val sfLen = 5 * frameBytes
        val span = sfLen / 120
        val data = ByteArray(span * 110)
        val n = aus.size
        val first = when (n) { 2 -> 5; 3 -> 6; 4 -> 8; else -> 11 }
        val starts = IntArray(n + 1)
        starts[0] = first
        starts[n] = data.size
        // Each AU gets an equal share of the space; its own bytes then zero padding before the CRC.
        val share = (data.size - first) / n
        for (i in 1 until n) starts[i] = first + i * share
        for (i in 0 until n) {
            val a = starts[i]
            val len = starts[i + 1] - a
            val au = aus[i]
            require(au.size <= len - 2) { "AU too long: ${au.size} > ${len - 2}" }
            au.copyInto(data, a)
            val c = Dab.crc16(data, a, len - 2)
            data[a + len - 2] = (c ushr 8).toByte(); data[a + len - 1] = c.toByte()
        }
        data[2] = header.toByte()
        val packed = ArrayList<Int>()
        for (i in 1 until n) packed += starts[i]
        // 12-bit start addresses packed from byte 3.
        var bitPos = 24
        for (v in packed) {
            for (b in 11 downTo 0) {
                val bit = (v ushr b) and 1
                val idx = bitPos / 8
                data[idx] = (data[idx].toInt() or (bit shl (7 - bitPos % 8))).toByte()
                bitPos++
            }
        }
        val fire = Dab.fireCode(data, 2, 9)
        data[0] = (fire ushr 8).toByte(); data[1] = fire.toByte()
        val sf = ByteArray(sfLen)
        for (c in 0 until span) {
            val cw = ByteArray(110) { p -> data[p * span + c] }
            val parity = DabRs.encode(cw)
            for (p in 0 until 110) sf[p * span + c] = cw[p]
            for (r in 0 until 10) sf[(110 + r) * span + c] = parity[r]
        }
        return sf
    }

    /** An access unit carrying [xpad] (normal order) and the F-PAD in a data stream element, then [audio] bytes. */
    fun auWithPad(xpad: ByteArray, fpad0: Int, fpad1: Int, audio: ByteArray): ByteArray {
        val pad = xpad.reversedArray() + byteArrayOf(fpad0.toByte(), fpad1.toByte())
        require(pad.size < 255)
        return byteArrayOf(0x80.toByte(), pad.size.toByte()) + pad + audio
    }

    /** X-PAD (variable size) with subfields (type, bytes padded to a CI length). */
    fun xpad(subfields: List<Pair<Int, ByteArray>>): ByteArray {
        val lens = intArrayOf(4, 6, 8, 12, 16, 24, 32, 48)
        val ci = ArrayList<Byte>()
        val data = ArrayList<Byte>()
        for ((type, bytes) in subfields) {
            val idx = lens.indexOfFirst { it >= bytes.size }
            require(idx >= 0)
            ci += ((idx shl 5) or type).toByte()
            data.addAll(bytes.toList())
            repeat(lens[idx] - bytes.size) { data += 0 }
        }
        if (subfields.size < 4) ci += 0
        return (ci + data).toByteArray()
    }

    fun withCrc(b: ByteArray): ByteArray { val c = Dab.crc16(b, 0, b.size); return b + byteArrayOf((c ushr 8).toByte(), c.toByte()) }

    /** Dynamic label segments (data groups with CRC) for [text], 16 characters each. */
    fun labelGroups(text: String, toggle: Boolean): List<ByteArray> {
        val chunks = text.chunked(16)
        return chunks.mapIndexed { i, c ->
            val first = i == 0
            val last = i == chunks.size - 1
            val p0 = (if (toggle) 0x80 else 0) or (if (first) 0x40 else 0) or (if (last) 0x20 else 0) or (c.length - 1)
            val p1 = if (first) 0x00 else (i shl 4)
            withCrc(byteArrayOf(p0.toByte(), p1.toByte()) + c.toByteArray(Charsets.ISO_8859_1))
        }
    }

    /** MOT data groups (header then body segments) of a picture. */
    fun motGroups(picture: ByteArray, png: Boolean, name: String, transportId: Int, segment: Int = 40): List<ByteArray> {
        val nameParam = byteArrayOf((0xC0 or 0x0C).toByte(), (name.length + 1).toByte(), 0x00) + name.toByteArray(Charsets.ISO_8859_1)
        val headerSize = 7 + nameParam.size
        val body = picture.size
        val core = ByteArray(7)
        core[0] = (body ushr 20).toByte(); core[1] = (body ushr 12).toByte(); core[2] = (body ushr 4).toByte()
        core[3] = (((body and 0x0F) shl 4) or (headerSize ushr 9)).toByte()
        core[4] = (headerSize ushr 1).toByte()
        core[5] = (((headerSize and 1) shl 7) or (2 shl 1) or 0).toByte()
        core[6] = (if (png) 3 else 1).toByte()
        val header = core + nameParam
        fun group(type: Int, segNo: Int, last: Boolean, data: ByteArray): ByteArray {
            val dgHeader = byteArrayOf((0x40 or 0x20 or 0x10 or type).toByte(), 0x00)
            val session = byteArrayOf(((if (last) 0x80 else 0) or (segNo ushr 8)).toByte(), segNo.toByte(), 0x12, (transportId ushr 8).toByte(), transportId.toByte())
            val seg = byteArrayOf((data.size ushr 8).toByte(), data.size.toByte())
            return withCrc(dgHeader + session + seg + data)
        }
        val out = ArrayList<ByteArray>()
        out += group(3, 0, true, header)
        val parts = picture.toList().chunked(segment).map { it.toByteArray() }
        parts.forEachIndexed { i, p -> out += group(4, i, i == parts.size - 1, p) }
        return out
    }

    /** Fills the 3072 bits of each data symbol, then modulates a frame (null, reference, 75 symbols) into samples. */
    class Modulator {
        private val fft = Fft(Dab.T_U)
        private val zRe = FloatArray(Dab.K + 1)
        private val zIm = FloatArray(Dab.K + 1)

        /** [bits]: 75 × 3072 (FIC symbols then MSC). Returns FRAME complex samples, unit average power. */
        fun frame(bits: ByteArray): Pair<FloatArray, FloatArray> {
            require(bits.size == 75 * Dab.BITS_PER_SYMBOL)
            val outRe = FloatArray(Dab.FRAME)
            val outIm = FloatArray(Dab.FRAME)
            var pos = Dab.T_NULL
            for (k in -768..768) { zRe[k + 768] = Dab.PRS_RE[k + 768]; zIm[k + 768] = Dab.PRS_IM[k + 768] }
            symbol(outRe, outIm, pos); pos += Dab.T_S
            val h = (1 / Math.sqrt(2.0)).toFloat()
            for (l in 0 until 75) {
                for (n in 0 until Dab.K) {
                    val yr = (1 - 2 * bits[l * Dab.BITS_PER_SYMBOL + n]) * h
                    val yi = (1 - 2 * bits[l * Dab.BITS_PER_SYMBOL + Dab.K + n]) * h
                    val k = Dab.CARRIER_OF[n] + 768
                    val r = zRe[k] * yr - zIm[k] * yi
                    val i = zRe[k] * yi + zIm[k] * yr
                    zRe[k] = r; zIm[k] = i
                }
                symbol(outRe, outIm, pos); pos += Dab.T_S
            }
            return outRe to outIm
        }

        private fun symbol(oRe: FloatArray, oIm: FloatArray, at: Int) {
            val re = FloatArray(Dab.T_U)
            val im = FloatArray(Dab.T_U)
            for (k in -768..768) {
                if (k == 0) continue
                val b = Math.floorMod(k, Dab.T_U)
                // Inverse transform through the forward one: conjugate in and out.
                re[b] = zRe[k + 768]; im[b] = -zIm[k + 768]
            }
            fft.forward(re, im)
            val g = (1 / Math.sqrt(Dab.K.toDouble())).toFloat()
            for (n in 0 until Dab.T_U) { re[n] *= g; im[n] = -im[n] * g }
            for (n in 0 until Dab.T_G) { oRe[at + n] = re[Dab.T_U - Dab.T_G + n]; oIm[at + n] = im[Dab.T_U - Dab.T_G + n] }
            for (n in 0 until Dab.T_U) { oRe[at + Dab.T_G + n] = re[n]; oIm[at + Dab.T_G + n] = im[n] }
        }
    }
}
