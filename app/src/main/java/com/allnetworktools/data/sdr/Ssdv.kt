package com.allnetworktools.data.sdr

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.roundToInt

/**
 * SSDV (Slow Scan Digital Video, Philip Heron): the pictures of high-altitude balloons and small satellites. A
 * baseline JPEG cut into 256-byte packets: sync 0x55, type 0x66 (with Reed-Solomon (255,223), the CCSDS code) or 0x67,
 * a base-40 callsign, image and packet numbers, the size in 16-pixel units, quality and sampling, the first MCU that
 * starts in the packet and where, the entropy-coded payload with the standard Huffman tables, CRC-32. The first MCU of
 * each packet starts byte-aligned with absolute DC values, so a lost packet only blanks its own blocks. Decoded here
 * straight to pixels. After fsphil/ssdv (GPL-3), as OnAir uses it.
 */
object Ssdv {
    const val PKT = 256
    const val HEADER = 15
    /**
     * The largest picture taken, in pixels: the header allows 4080 × 4080 (117 MB to decode), balloons send 320 × 240 to
     * 1920 × 1080. A picture costs 7 bytes a pixel while it is received.
     */
    const val MAX_PIXELS = 2048 * 1536
    /** The pixels of all the pictures kept at once (some 44 MB). */
    const val MAX_KEPT_PIXELS = 2 * MAX_PIXELS
    private val DQT_SCALES = intArrayOf(5000, 357, 172, 116, 100, 58, 28, 0)
    private val DQT0 = intArrayOf(
        0x10, 0x0C, 0x0C, 0x0E, 0x0C, 0x0A, 0x10, 0x0E, 0x0E, 0x0E, 0x12, 0x12, 0x10, 0x14, 0x18,
        0x28, 0x1A, 0x18, 0x16, 0x16, 0x18, 0x32, 0x24, 0x26, 0x1E, 0x28, 0x3A, 0x34, 0x3E, 0x3C, 0x3A,
        0x34, 0x38, 0x38, 0x40, 0x48, 0x5C, 0x4E, 0x40, 0x44, 0x58, 0x46, 0x38, 0x38, 0x50, 0x6E, 0x52,
        0x58, 0x60, 0x62, 0x68, 0x68, 0x68, 0x3E, 0x4E, 0x72, 0x7A, 0x70, 0x64, 0x78, 0x5C, 0x66, 0x68, 0x64,
    )
    private val DQT1 = intArrayOf(0x12, 0x12, 0x12, 0x16, 0x16, 0x16, 0x30, 0x1A, 0x1A, 0x30, 0x64, 0x42, 0x38, 0x42) + IntArray(50) { 0x64 }

    /** The quantisation values in scan (zig-zag) order for [chroma], at SSDV quality 0…7. */
    fun dqt(chroma: Boolean, quality: Int): IntArray {
        val s = DQT_SCALES[quality.coerceIn(0, 7)]
        return (if (chroma) DQT1 else DQT0).map { ((it * s + 50) / 100).coerceIn(1, 255) }.toIntArray()
    }

    private val DC_CHROMA = HuffTable(intArrayOf(0, 3, 1, 1, 1, 1, 1, 1, 1, 1, 1, 0, 0, 0, 0, 0), IntArray(12) { it })
    private val AC_CHROMA = HuffTable(
        intArrayOf(0, 2, 1, 2, 4, 4, 3, 4, 7, 5, 4, 4, 0, 1, 2, 0x77),
        intArrayOf(
            0x00, 0x01, 0x02, 0x03, 0x11, 0x04, 0x05, 0x21, 0x31, 0x06, 0x12, 0x41, 0x51, 0x07, 0x61, 0x71,
            0x13, 0x22, 0x32, 0x81, 0x08, 0x14, 0x42, 0x91, 0xA1, 0xB1, 0xC1, 0x09, 0x23, 0x33, 0x52, 0xF0,
            0x15, 0x62, 0x72, 0xD1, 0x0A, 0x16, 0x24, 0x34, 0xE1, 0x25, 0xF1, 0x17, 0x18, 0x19, 0x1A, 0x26,
            0x27, 0x28, 0x29, 0x2A, 0x35, 0x36, 0x37, 0x38, 0x39, 0x3A, 0x43, 0x44, 0x45, 0x46, 0x47, 0x48,
            0x49, 0x4A, 0x53, 0x54, 0x55, 0x56, 0x57, 0x58, 0x59, 0x5A, 0x63, 0x64, 0x65, 0x66, 0x67, 0x68,
            0x69, 0x6A, 0x73, 0x74, 0x75, 0x76, 0x77, 0x78, 0x79, 0x7A, 0x82, 0x83, 0x84, 0x85, 0x86, 0x87,
            0x88, 0x89, 0x8A, 0x92, 0x93, 0x94, 0x95, 0x96, 0x97, 0x98, 0x99, 0x9A, 0xA2, 0xA3, 0xA4, 0xA5,
            0xA6, 0xA7, 0xA8, 0xA9, 0xAA, 0xB2, 0xB3, 0xB4, 0xB5, 0xB6, 0xB7, 0xB8, 0xB9, 0xBA, 0xC2, 0xC3,
            0xC4, 0xC5, 0xC6, 0xC7, 0xC8, 0xC9, 0xCA, 0xD2, 0xD3, 0xD4, 0xD5, 0xD6, 0xD7, 0xD8, 0xD9, 0xDA,
            0xE2, 0xE3, 0xE4, 0xE5, 0xE6, 0xE7, 0xE8, 0xE9, 0xEA, 0xF2, 0xF3, 0xF4, 0xF5, 0xF6, 0xF7, 0xF8,
            0xF9, 0xFA,
        ),
    )
    /** [ac][chroma]. */
    internal val TABLES = arrayOf(arrayOf(LrptJpeg.dc, DC_CHROMA), arrayOf(LrptJpeg.ac, AC_CHROMA))

    fun crc32(p: ByteArray, from: Int, n: Int): Int {
        var crc = -1
        for (i in from until from + n) {
            var x = (crc xor p[i].toInt()) and 0xFF
            repeat(8) { x = if (x and 1 != 0) (x ushr 1) xor 0xEDB88320.toInt() else x ushr 1 }
            crc = (crc ushr 8) xor x
        }
        return crc.inv()
    }

    fun encodeCallsign(cs: String): Int {
        var x = 0L
        for (c in cs.take(6).reversed()) {
            x *= 40
            x += when (c) { in 'A'..'Z' -> c - 'A' + 14; in 'a'..'z' -> c - 'a' + 14; in '0'..'9' -> c - '0' + 1; else -> 0 }
        }
        return x.toInt()
    }

    fun decodeCallsign(code0: Int): String {
        var code = code0.toLong() and 0xFFFFFFFFL
        if (code > 0xF423FFFFL) return ""
        val s = StringBuilder()
        while (code != 0L) {
            val v = (code % 40).toInt()
            s.append(when { v == 0 -> '-'; v < 11 -> '0' + v - 1; v < 14 -> '-'; else -> 'A' + v - 14 })
            code /= 40
        }
        return s.toString()
    }

    class Info(
        val fec: Boolean, val callsign: String, val imageId: Int, val packetId: Int, val width: Int, val height: Int,
        val eoi: Boolean, val quality: Int, val mcuMode: Int, val mcuOffset: Int, val mcuId: Int, val mcuCount: Int,
    ) {
        val payload get() = if (fec) PKT - HEADER - 4 - 32 else PKT - HEADER - 4
    }

    fun header(p: ByteArray): Info {
        fun u(i: Int) = p[i].toInt() and 0xFF
        val mode = u(11) and 3
        var mcus = u(9) * u(10)
        if (mode == 1 || mode == 2) mcus *= 2 else if (mode == 3) mcus *= 4
        return Info(
            u(1) == 0x66, decodeCallsign((u(2) shl 24) or (u(3) shl 16) or (u(4) shl 8) or u(5)), u(6), (u(7) shl 8) or u(8),
            u(9) * 16, u(10) * 16, (u(11) shr 2) and 1 != 0, ((u(11) shr 3) and 7) xor 4, mode, u(12), (u(13) shl 8) or u(14), mcus,
        )
    }

    /** Checks a 256-byte packet (byte 0 any value), mending it in place with its Reed-Solomon code: its header, or null. */
    fun check(p: ByteArray): Info? {
        if (p.size < PKT) return null
        p[0] = 0x55
        fun crcOk(fec: Boolean): Boolean {
            val n = if (fec) PKT - 4 - 32 - 1 else PKT - 4 - 1
            val c = crc32(p, 1, n)
            val at = 1 + n
            val got = ((p[at].toInt() and 0xFF) shl 24) or ((p[at + 1].toInt() and 0xFF) shl 16) or ((p[at + 2].toInt() and 0xFF) shl 8) or (p[at + 3].toInt() and 0xFF)
            return got == c
        }
        val t = p[1].toInt() and 0xFF
        val ok = when {
            t == 0x67 && crcOk(false) -> true
            t == 0x66 && crcOk(true) -> true
            else -> {
                val cw = p.copyOfRange(1, PKT)
                cw[0] = 0x66
                if (Rs255.decode(cw, false) < 0) false
                else { System.arraycopy(cw, 0, p, 1, cw.size); crcOk(true) }
            }
        }
        if (!ok) return null
        val h = header(p)
        if (h.width == 0 || h.height == 0 || h.width * h.height > MAX_PIXELS) return null
        if (h.mcuId != 0xFFFF && (h.mcuId >= h.mcuCount || h.mcuOffset >= h.payload)) return null
        return h
    }

    /**
     * The picture [h] belongs to in [images] (oldest first), made if new: the oldest are let go so that at most [max]
     * pictures and [MAX_KEPT_PIXELS] pixels are kept. Null for a packet whose size disagrees with its picture's.
     */
    fun imageFor(images: LinkedHashMap<String, Image>, h: Info, max: Int): Image? {
        val key = "${h.callsign}/${h.imageId}"
        images[key]?.let { return if (it.width == h.width && it.height == h.height) it else null }
        if (h.width * h.height > MAX_PIXELS) return null
        val need = h.width * h.height
        while (images.isNotEmpty() && (images.size >= max || images.values.sumOf { it.width * it.height } + need > MAX_KEPT_PIXELS)) {
            images.remove(images.keys.first())
        }
        return Image(h.callsign, h.imageId, h.width, h.height, h.quality, h.mcuMode).also { images[key] = it }
    }

    private fun jpegInt(bits: Int, width: Int) = if (width == 0) 0 else if (bits < (1 shl (width - 1))) bits - (1 shl width) + 1 else bits

    /** The MCU geometry of a sampling mode: (Y blocks across, Y blocks down). */
    fun mcuShape(mode: Int) = when (mode) { 0 -> 2 to 2; 1 -> 2 to 1; 2 -> 1 to 2; else -> 1 to 1 }

    /**
     * One picture being received: packets in any state of loss, decoded to pixels as they come. Missing blocks stay
     * grey. [pixels] is ARGB, [width] × [height].
     */
    class Image(val callsign: String, val imageId: Int, val width: Int, val height: Int, val quality: Int, val mode: Int) {
        val pixels = IntArray(width * height) { 0xFF808080.toInt() }
        private val ys = ByteArray(width * height) { -128 }
        private val cb = ByteArray(width * height) { -128 }
        private val cr = ByteArray(width * height) { -128 }
        private val hb = mcuShape(mode).first
        private val vb = mcuShape(mode).second
        private val ycParts = hb * vb
        private val mcuW = 8 * hb
        private val mcuH = 8 * vb
        private val mcusAcross = width / mcuW
        val mcuCount = (width / mcuW) * (height / mcuH)
        private val qY = dqt(false, quality)
        private val qC = dqt(true, quality)
        val packets = HashSet<Int>()
        var lastPacket = -1; private set
        var mcuDone = 0; private set
        var complete = false; private set

        // decoder state
        private var expected = -1
        private var synced = false
        private var work = 0L
        private var workLen = 0
        private var mcuId = 0
        private var mcuPart = 0
        private var acPart = 0
        private var component = 0
        private var needBits = 0
        private var inInt = false
        private var resetMcu = -1
        private var nextReset = -1
        private val dc = IntArray(3)
        private val block = IntArray(64)
        private val mcuBlocks = Array(6) { IntArray(64) }

        fun feed(p: ByteArray, h: Info) {
            if (h.packetId in packets) return
            packets += h.packetId
            lastPacket = maxOf(lastPacket, h.packetId)
            var i = 0
            if (h.packetId != expected || !synced) {
                if (h.mcuId == 0xFFFF) { expected = h.packetId + 1; synced = false; return }
                mcuId = h.mcuId; mcuPart = 0; acPart = 0; component = 0; inInt = false
                i = h.mcuOffset
                synced = true
            }
            if (h.mcuId != 0xFFFF) nextReset = h.mcuId
            expected = h.packetId + 1
            while (i < h.payload && synced && !complete) {
                if (h.mcuId != 0xFFFF && i == h.mcuOffset) {
                    work = 0; workLen = 0
                    if (mcuId != h.mcuId) { synced = false; return }
                }
                work = (work shl 8) or (p[HEADER + i].toLong() and 0xFF)
                workLen += 8
                while (step()) { /* until more bits are needed */ }
                i++
            }
            if (h.eoi && mcuDone >= mcuCount) complete = true
        }

        /** One decoding step; false when more bits are needed or the image is done. */
        private fun step(): Boolean {
            if (complete) return false
            if (!inInt) {
                if (mcuPart == 0 && acPart == 0 && nextReset > resetMcu) resetMcu = nextReset
                val t = TABLES[if (acPart == 0) 0 else 1][if (component == 0) 0 else 1]
                var code = 0; var len = 0; var sym = -1
                while (len < 16) {
                    if (len >= workLen) return false
                    code = (code shl 1) or ((work ushr (workLen - 1 - len)) and 1L).toInt()
                    len++
                    sym = t.symbolOf(code, len)
                    if (sym >= 0) break
                }
                if (sym < 0) { synced = false; return false }
                workLen -= len
                work = work and ((1L shl workLen) - 1)
                if (acPart == 0) {
                    if (sym == 0) { putDc(0); acPart++ } else { inInt = true; needBits = sym }
                } else {
                    when (sym) {
                        0x00 -> acPart = 64
                        0xF0 -> acPart += 16
                        else -> { acPart += sym shr 4; needBits = sym and 15; inInt = true }
                    }
                }
            } else {
                if (workLen < needBits) return false
                val v = jpegInt(((work ushr (workLen - needBits)) and ((1L shl needBits) - 1)).toInt(), needBits)
                workLen -= needBits
                work = work and ((1L shl workLen) - 1)
                if (acPart == 0) putDc(v) else if (acPart < 64) block[acPart] = v
                acPart++
                inInt = false
            }
            if (acPart >= 64) endBlock()
            return true
        }

        private fun putDc(v: Int) {
            if (resetMcu == mcuId && (mcuPart == 0 || mcuPart >= ycParts)) dc[component] = v else dc[component] += v
            block[0] = dc[component]
        }

        private fun endBlock() {
            block.copyInto(mcuBlocks[mcuPart])
            block.fill(0)
            mcuPart++
            if (mcuPart == ycParts + 2) {
                drawMcu()
                mcuPart = 0
                mcuId++
                mcuDone++
                if (mcuId >= mcuCount) complete = true
            }
            component = if (mcuPart < ycParts) 0 else mcuPart - ycParts + 1
            acPart = 0
        }

        private fun pixelsOf(scan: IntArray, q: IntArray): ByteArray {
            val coef = DoubleArray(64)
            for (k in 0 until 64) coef[LrptJpeg.zigzag[k]] = (scan[k] * q[k]).toDouble()
            return LrptJpeg.idct(coef)
        }

        private fun drawMcu() {
            if (mcuId >= mcuCount) return
            val x0 = (mcuId % mcusAcross) * mcuW
            val y0 = (mcuId / mcusAcross) * mcuH
            for (b in 0 until ycParts) {
                val px = pixelsOf(mcuBlocks[b], qY)
                val bx = x0 + 8 * (b % hb); val by = y0 + 8 * (b / hb)
                for (y in 0 until 8) for (x in 0 until 8) ys[(by + y) * width + bx + x] = px[y * 8 + x]
            }
            val pb = pixelsOf(mcuBlocks[ycParts], qC)
            val pr = pixelsOf(mcuBlocks[ycParts + 1], qC)
            for (y in 0 until mcuH) for (x in 0 until mcuW) {
                val s = (y * 8 / mcuH) * 8 + x * 8 / mcuW
                val at = (y0 + y) * width + x0 + x
                cb[at] = pb[s]; cr[at] = pr[s]
            }
            for (y in 0 until mcuH) for (x in 0 until mcuW) {
                val at = (y0 + y) * width + x0 + x
                val yy = (ys[at].toInt() and 0xFF).toDouble()
                val u = (cb[at].toInt() and 0xFF) - 128.0
                val v = (cr[at].toInt() and 0xFF) - 128.0
                val r = (yy + 1.402 * v).roundToInt().coerceIn(0, 255)
                val g = (yy - 0.344136 * u - 0.714136 * v).roundToInt().coerceIn(0, 255)
                val bl = (yy + 1.772 * u).roundToInt().coerceIn(0, 255)
                pixels[at] = (0xFF shl 24) or (r shl 16) or (g shl 8) or bl
            }
        }
    }

    // ---- encoder, for the tests

    /** Packets of an ARGB picture ([w] and [h] multiples of 16), 2×2 sampling, Reed-Solomon type. */
    fun encode(callsign: String, imageId: Int, w: Int, h: Int, argb: IntArray, quality: Int = 4): List<ByteArray> {
        val qY = dqt(false, quality); val qC = dqt(true, quality)
        val packets = ArrayList<ByteArray>()
        val payloadLen = PKT - HEADER - 4 - 32
        var cur = ByteArray(payloadLen); var curLen = 0
        var bitBuf = 0; var bitLen = 0
        var mcuId = 0xFFFF; var mcuOffset = 0xFF
        val mcuCount = (w / 16) * (h / 16)
        fun flushPacket(eoi: Boolean) {
            val p = ByteArray(PKT)
            p[0] = 0x55; p[1] = 0x66
            val cs = encodeCallsign(callsign)
            p[2] = (cs ushr 24).toByte(); p[3] = (cs ushr 16).toByte(); p[4] = (cs ushr 8).toByte(); p[5] = cs.toByte()
            p[6] = imageId.toByte(); p[7] = (packets.size shr 8).toByte(); p[8] = packets.size.toByte()
            p[9] = (w / 16).toByte(); p[10] = (h / 16).toByte()
            p[11] = (((quality xor 4) shl 3) or (if (eoi) 4 else 0) or 0).toByte()
            p[12] = mcuOffset.toByte(); p[13] = (mcuId shr 8).toByte(); p[14] = mcuId.toByte()
            System.arraycopy(cur, 0, p, HEADER, payloadLen)
            val c = crc32(p, 1, HEADER + payloadLen - 1)
            val at = HEADER + payloadLen
            p[at] = (c ushr 24).toByte(); p[at + 1] = (c ushr 16).toByte(); p[at + 2] = (c ushr 8).toByte(); p[at + 3] = c.toByte()
            val par = Rs255.encode(p.copyOfRange(1, 1 + 223), false)
            System.arraycopy(par, 0, p, 1 + 223, 32)
            packets += p
            cur = ByteArray(payloadLen); curLen = 0; mcuId = 0xFFFF; mcuOffset = 0xFF
        }
        fun putByte(b: Int) { if (curLen == payloadLen) flushPacket(false); cur[curLen++] = b.toByte() }
        fun putBits(v: Int, n: Int) {
            for (i in n - 1 downTo 0) {
                bitBuf = (bitBuf shl 1) or ((v shr i) and 1); bitLen++
                if (bitLen == 8) { putByte(bitBuf); bitBuf = 0; bitLen = 0 }
            }
        }
        fun align() { while (bitLen != 0) putBits(1, 1) }
        fun putValue(v: Int): Pair<Int, Int> { // (size, bits)
            if (v == 0) return 0 to 0
            val size = 32 - Integer.numberOfLeadingZeros(abs(v))
            return size to (if (v > 0) v else v + (1 shl size) - 1)
        }
        val prevDc = IntArray(3)
        fun block(px: IntArray, q: IntArray, comp: Int, absolute: Boolean) {
            val coef = LrptJpeg.fdct(px)
            val scan = IntArray(64) { k -> (coef[LrptJpeg.zigzag[k]] / q[k]).roundToInt() }
            val dcT = TABLES[0][if (comp == 0) 0 else 1]; val acT = TABLES[1][if (comp == 0) 0 else 1]
            val d = if (absolute) scan[0] else scan[0] - prevDc[comp]
            prevDc[comp] = scan[0]
            val (s, b) = putValue(d)
            putBits(dcT.codeOf[s], dcT.lenOf[s]); if (s > 0) putBits(b, s)
            var run = 0
            for (k in 1 until 64) {
                if (scan[k] == 0) { run++; continue }
                while (run >= 16) { putBits(acT.codeOf[0xF0], acT.lenOf[0xF0]); run -= 16 }
                val (sz, bits) = putValue(scan[k])
                val sym = (run shl 4) or sz
                putBits(acT.codeOf[sym], acT.lenOf[sym]); putBits(bits, sz)
                run = 0
            }
            if (run > 0) putBits(acT.codeOf[0], acT.lenOf[0])
        }
        for (m in 0 until mcuCount) {
            var reset = false
            if (mcuId == 0xFFFF) {
                align()
                if (curLen == payloadLen) flushPacket(false)
                mcuId = m; mcuOffset = curLen; reset = true
            }
            val x0 = (m % (w / 16)) * 16; val y0 = (m / (w / 16)) * 16
            fun yuv(x: Int, y: Int): Triple<Double, Double, Double> {
                val c = argb[y * w + x]
                val r = (c shr 16 and 255).toDouble(); val g = (c shr 8 and 255).toDouble(); val b = (c and 255).toDouble()
                return Triple(0.299 * r + 0.587 * g + 0.114 * b, 128 - 0.168736 * r - 0.331264 * g + 0.5 * b, 128 + 0.5 * r - 0.418688 * g - 0.081312 * b)
            }
            for (bi in 0 until 4) {
                val bx = x0 + 8 * (bi % 2); val by = y0 + 8 * (bi / 2)
                block(IntArray(64) { yuv(bx + it % 8, by + it / 8).first.roundToInt() }, qY, 0, reset && bi == 0)
            }
            block(IntArray(64) { val x = x0 + 2 * (it % 8); val y = y0 + 2 * (it / 8); yuv(x, y).second.roundToInt() }, qC, 1, reset)
            block(IntArray(64) { val x = x0 + 2 * (it % 8); val y = y0 + 2 * (it / 8); yuv(x, y).third.roundToInt() }, qC, 2, reset)
        }
        align()
        while (curLen < payloadLen) cur[curLen++] = 0
        flushPacket(true)
        return packets
    }
}

/** The bytes of 8N2 async FSK (RTTY style, least significant bit first) at one baud rate and one polarity. */
internal class AsyncBytes(private val sps: Double, private val invert: Boolean, private val onByte: (Int) -> Unit) {
    private var prev = 1
    private var countdown = 0.0
    private var active = false
    private var bitIdx = 0
    private var byte = 0
    private var acc = 0.0
    private var accN = 0

    /** One sliced level: positive is mark (1) before [invert]. */
    fun push(level: Float) {
        val b = if ((level > 0) != invert) 1 else 0
        if (!active) {
            if (prev == 1 && b == 0) { active = true; countdown = sps * 1.5; bitIdx = 0; byte = 0; acc = 0.0; accN = 0 }
        } else {
            countdown -= 1.0
            if (countdown <= sps * 0.35 && countdown > -sps * 0.35) { acc += if (b == 1) 1.0 else -1.0; accN++ }
            if (countdown <= -sps * 0.35) {
                val bit = if (acc >= 0) 1 else 0
                if (bitIdx < 8) byte = byte or (bit shl bitIdx)
                bitIdx++
                acc = 0.0; accN = 0
                if (bitIdx == 9) {
                    if (bit == 1) onByte(byte)
                    active = false
                } else countdown += sps
            }
        }
        prev = b
    }
}

/**
 * SSDV from the radio: 12 kS/s complex upper sideband (HfAudioFront) around an FSK carrier, FM-discriminated, sliced
 * against its running middle, read as 8N2 bytes at 300, 600 and 1200 baud in both polarities. A 0x55 0x66/0x67 opens
 * a packet of 256 bytes; the CRC and the Reed-Solomon code decide.
 */
class SsdvReceiver(private val onPacket: (ByteArray, Ssdv.Info) -> Unit) {
    private val rate = HfAudioFront.RATE.toDouble()
    private val lp = kaiserLowPass(63, 4_500.0 / rate)
    private val hr = FloatArray(lp.size); private val hi = FloatArray(lp.size); private var hp = 0
    private var lr = 0f; private var li = 0f
    private var hiAvg = 0f; private var loAvg = 0f
    private class Framer(val onPacket: (ByteArray, Ssdv.Info) -> Unit) {
        private val buf = ByteArray(Ssdv.PKT)
        private var n = -1
        private var last = 0
        fun byte(b: Int) {
            if (n < 0) {
                if (last == 0x55 && (b == 0x66 || b == 0x67)) { buf[0] = 0x55; buf[1] = b.toByte(); n = 2 }
                last = b
                return
            }
            buf[n++] = b.toByte()
            if (n == Ssdv.PKT) {
                n = -1; last = 0
                val p = buf.copyOf()
                Ssdv.check(p)?.let { onPacket(p, it) }
            }
        }
    }
    private val readers = listOf(300.0, 600.0, 1200.0).flatMap { baud ->
        listOf(false, true).map { inv -> val f = Framer(onPacket); AsyncBytes(rate / baud, inv) { f.byte(it) } }
    }
    @Volatile var levelDb = -120.0; private set

    fun feed(re: FloatArray, im: FloatArray, n: Int) {
        for (j in 0 until n) {
            hr[hp] = re[j]; hi[hp] = im[j]; hp = (hp + 1) % lp.size
            var yr = 0f; var yi = 0f; var k = hp
            for (q in lp.indices) { yr += hr[k] * lp[q]; yi += hi[k] * lp[q]; k++; if (k == lp.size) k = 0 }
            val zr = yr * lr + yi * li; val zi = yi * lr - yr * li
            lr = yr; li = yi
            val f = (atan2(zi, zr) * rate / (2 * PI)).toFloat()
            // the two tones: a fast attack, slow decay on each side, the slicer in the middle
            if (f > hiAvg) hiAvg += (f - hiAvg) * 0.05f else hiAvg += (f - hiAvg) * 0.0005f
            if (f < loAvg) loAvg += (f - loAvg) * 0.05f else loAvg += (f - loAvg) * 0.0005f
            val lv = f - 0.5f * (hiAvg + loAvg)
            for (r in readers) r.push(lv)
        }
    }

    /** One burst for the tests: the bytes as 8N2 FSK at [baud] with [shiftHz], 12 kS/s complex, tones around [centreHz]. */
    companion object {
        fun modulate(bytes: ByteArray, baud: Int, shiftHz: Double = 800.0, centreHz: Double = 1500.0, lead: Double = 0.3): Pair<FloatArray, FloatArray> {
            val sps = HfAudioFront.RATE.toDouble() / baud
            val bits = ArrayList<Int>()
            repeat((lead * baud).toInt()) { bits += 1 }
            for (b in bytes) { bits += 0; for (i in 0 until 8) bits += (b.toInt() shr i) and 1; bits += 1; bits += 1 }
            repeat(20) { bits += 1 }
            val n = (bits.size * sps).toInt()
            val re = FloatArray(n); val im = FloatArray(n)
            var ph = 0.0
            for (i in 0 until n) {
                val f = centreHz + (if (bits[(i / sps).toInt()] == 1) shiftHz / 2 else -shiftHz / 2)
                ph += 2 * PI * f / HfAudioFront.RATE
                re[i] = (0.3 * kotlin.math.cos(ph)).toFloat(); im[i] = (0.3 * kotlin.math.sin(ph)).toFloat()
            }
            return re to im
        }
    }
}
