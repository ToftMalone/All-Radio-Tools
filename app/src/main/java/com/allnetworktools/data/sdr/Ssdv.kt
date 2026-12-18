package com.allnetworktools.data.sdr

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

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

/**
 * The bytes of 8N2 async FSK (RTTY style, least significant bit first) at one baud rate and one polarity. The level is
 * first averaged over half a bit, so that a single noisy sample cannot pass for a start bit; a start bit must still be
 * there at its middle, and each bit is the sum of the level over its middle 70 % (an integrate-and-dump), not a vote of
 * its samples.
 */
internal class AsyncBytes(private val sps: Double, private val invert: Boolean, private val onByte: (Int) -> Unit) {
    private val box = FloatArray(maxOf(1, (sps / 2).toInt()))
    private var boxPos = 0
    private var boxSum = 0f
    private var prev = 1
    private var countdown = 0.0
    private var active = false
    private var checked = false
    private var bitIdx = 0
    private var byte = 0
    private var acc = 0.0

    /** One level: positive is mark (1) before [invert]. */
    fun push(level: Float) {
        boxSum += level - box[boxPos]; box[boxPos] = level
        if (++boxPos == box.size) boxPos = 0
        val v = if (invert) -boxSum else boxSum
        val b = if (v > 0) 1 else 0
        if (!active) {
            if (prev == 1 && b == 0) { active = true; checked = false; countdown = sps * 1.5; bitIdx = 0; byte = 0; acc = 0.0 }
        } else {
            countdown -= 1.0
            // The middle of the start bit: still a space, or it was noise.
            if (!checked && countdown <= sps) { checked = true; if (b == 1) { active = false; prev = b; return } }
            if (countdown <= sps * 0.35 && countdown > -sps * 0.35) acc += v
            if (countdown <= -sps * 0.35) {
                val bit = if (acc >= 0) 1 else 0
                if (bitIdx < 8) byte = byte or (bit shl bitIdx)
                bitIdx++
                acc = 0.0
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
 * SSDV from the radio: 12 kS/s complex upper sideband (HfAudioFront) around an FSK carrier, read as 8N2 bytes at 300,
 * 600 and 1200 baud in both polarities, two ways: by a filter on each tone (the tones found in the averaged spectrum,
 * then followed), which reads far weaker signals, and by an FM discriminator sliced against its running middle, which
 * reads a strong signal of any shift. A 0x55 0x66/0x67 opens a packet of 256 bytes; the CRC and the Reed-Solomon code
 * decide, and a packet read both ways is given once.
 */
class SsdvReceiver(private val onPacket: (ByteArray, Ssdv.Info) -> Unit) {
    private val rate = HfAudioFront.RATE.toDouble()
    private val lp = kaiserLowPass(63, 4_500.0 / rate)
    private val hr = FloatArray(lp.size); private val hi = FloatArray(lp.size); private var hp = 0
    // The tones from the averaged spectrum (a discriminator's view of them fails in noise near its threshold).
    private val fft = Fft(NFFT)
    private val win = FloatArray(NFFT) { (0.5 - 0.5 * cos(2 * PI * it / NFFT)).toFloat() }
    private val bufR = FloatArray(NFFT); private val bufI = FloatArray(NFFT)
    private val wr = FloatArray(NFFT); private val wi = FloatArray(NFFT)
    private val psd = FloatArray(NFFT)
    private var fill = 0
    private var blocks = 0
    private class Framer(val onPacket: (ByteArray, Ssdv.Info) -> Unit) {
        private val buf = ByteArray(Ssdv.PKT)
        private var n = -1
        private var last = 0
        /** Inside a packet: its sync read, its bytes not all yet. */
        val busy get() = n >= 0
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
    /**
     * One baud rate: the signal mixed down by each tone and summed over half a bit (a filter that rate's bits pass
     * whole), the level the two magnitudes' difference over their sum, read in both polarities. Noncoherent FSK with a
     * filter per tone, as RTTY decoders do: a wide discriminator in noise near its threshold clicks, these do not.
     */
    private inner class Bank(baud: Double) {
        val len = maxOf(1, (rate / baud / 2).toInt())
        val mr = DoubleArray(len); val mi = DoubleArray(len); val sr = DoubleArray(len); val si = DoubleArray(len)
        var pos = 0
        var amr = 0.0; var ami = 0.0; var asr = 0.0; var asi = 0.0
        val framers = listOf(Framer(::emit), Framer(::emit))
        val readers = listOf(false, true).mapIndexed { i, inv -> AsyncBytes(rate / baud, inv) { framers[i].byte(it) } }

        fun push(xr: Double, xi: Double, yr: Double, yi: Double) {
            amr += xr - mr[pos]; ami += xi - mi[pos]; asr += yr - sr[pos]; asi += yi - si[pos]
            mr[pos] = xr; mi[pos] = xi; sr[pos] = yr; si[pos] = yi
            if (++pos == len) {
                pos = 0
                // The running sums from scratch now and then, against rounding.
                amr = mr.sum(); ami = mi.sum(); asr = sr.sum(); asi = si.sum()
            }
            val a = sqrt(amr * amr + ami * ami); val b = sqrt(asr * asr + asi * asi)
            val lv = if (a + b > 0) ((a - b) / (a + b)).toFloat() else 0f
            for (r in readers) r.push(lv)
        }
    }
    private val fmReaders = listOf(300.0, 600.0, 1200.0).flatMap { baud ->
        listOf(false, true).map { inv -> val f = Framer(::emit); AsyncBytes(rate / baud, inv) { f.byte(it) } }
    }
    private var lr = 0f; private var li = 0f
    private var hiAvg = 0f; private var loAvg = 0f
    private val sBox = FloatArray(4); private var sPos = 0; private var sSum = 0f
    private var banks = newBanks()
    private fun newBanks() = listOf(300.0, 600.0, 1200.0).map { Bank(it) }
    // The last samples, read again once the tones are found: the packet that showed them is not lost.
    private val histR = FloatArray(HIST); private val histI = FloatArray(HIST)
    private var histPos = 0
    private var histN = 0
    private var replay = false
    private var sinceFound = HIST
    private var replays = 0
    // Packets just given, so that one read again is not given twice.
    // (By picture and number: a packet whose CRC passed may still differ in its Reed-Solomon bytes, which it does not cover.)
    private val recent = ArrayDeque<String>()
    private fun emit(p: ByteArray, h: Ssdv.Info) {
        val key = "${h.callsign}/${h.imageId}/${h.packetId}"
        if (key in recent) return
        recent.addLast(key); if (recent.size > 32) recent.removeFirst()
        onPacket(p, h)
    }
    // The tones' frequencies and the oscillators at them.
    private var markHz = 0f; private var spaceHz = 0f
    private var mcr = 1.0; private var mci = 0.0; private var scr = 1.0; private var sci = 0.0
    private var c1 = 1.0; private var s1 = 0.0; private var c2 = 1.0; private var s2 = 0.0
    private var renorm = 0
    private var retune = 0
    private var tonesKnown = false
    private var disagree = 0
    private var pmr = 0.0; private var pmi = 0.0; private var psr = 0.0; private var psi = 0.0
    private var accMr = 0.0; private var accMi = 0.0; private var accSr = 0.0; private var accSi = 0.0
    /**
     * A filter on each line the spectrum shows (summed over half a bit at 300 baud), its magnitude compared with every
     * other's: the two tones of an FSK signal take turns, one strong while the other is weak, where a steady carrier
     * (a spur, the DC line, another station) stays on through both. It is the pair that alternates that is taken.
     */
    private inner class Probe {
        var hz = 0.0
        var cr = 1.0; var ci = 0.0; var c = 1.0; var s = 0.0
        val br = DoubleArray(PROBE_LEN); val bi = DoubleArray(PROBE_LEN)
        var pos = 0; var ar = 0.0; var ai = 0.0
        var mag = 0.0
        fun tune(f: Double) { hz = f; val w = -2 * PI * f / rate; c = cos(w); s = sin(w) }
        fun start(f: Double) { tune(f); br.fill(0.0); bi.fill(0.0); ar = 0.0; ai = 0.0; pos = 0 }
        fun push(yr: Float, yi: Float) {
            val xr = yr * cr - yi * ci; val xi = yr * ci + yi * cr
            ar += xr - br[pos]; ai += xi - bi[pos]; br[pos] = xr; bi[pos] = xi
            if (++pos == PROBE_LEN) { pos = 0; ar = br.sum(); ai = bi.sum(); val g = 1 / sqrt(cr * cr + ci * ci); cr *= g; ci *= g }
            mag = sqrt(ar * ar + ai * ai)
            val n = cr * c - ci * s; ci = cr * s + ci * c; cr = n
        }
    }
    private val probes = Array(PROBES) { Probe() }
    private val live = BooleanArray(PROBES)
    // Per pair of probes (i < j, at i * PROBES + j), decaying sums: weight, x, y, x², y², xy.
    private val pairSums = Array(PROBES * PROBES) { DoubleArray(6) }

    private fun probe(yr: Float, yi: Float) {
        for (i in 0 until PROBES) if (live[i]) probes[i].push(yr, yi)
        for (i in 0 until PROBES) {
            if (!live[i]) continue
            val x = probes[i].mag
            for (j in i + 1 until PROBES) {
                if (!live[j]) continue
                val y = probes[j].mag
                val q = pairSums[i * PROBES + j]
                q[0] = q[0] * DECAY + 1; q[1] = q[1] * DECAY + x; q[2] = q[2] * DECAY + y
                q[3] = q[3] * DECAY + x * x; q[4] = q[4] * DECAY + y * y; q[5] = q[5] * DECAY + x * y
            }
        }
    }

    /** How the magnitudes of probes [i] and [j] go together (-1: always one or the other), null if too short a look. */
    private fun correlation(i: Int, j: Int): Double? {
        val q = pairSums[minOf(i, j) * PROBES + maxOf(i, j)]
        if (q[0] < PROBE_MIN) return null
        val w = q[0]
        val vx = q[3] / w - (q[1] / w) * (q[1] / w); val vy = q[4] / w - (q[2] / w) * (q[2] / w)
        if (vx <= 0 || vy <= 0) return 0.0
        return (q[5] / w - (q[1] / w) * (q[2] / w)) / sqrt(vx * vy)
    }

    /** The probes set on [lines] (hertz): one already near a line follows it and keeps what it has seen. */
    private fun placeProbes(lines: DoubleArray): IntArray {
        val keep = BooleanArray(PROBES)
        val at = IntArray(lines.size) { -1 }
        for ((n, f) in lines.withIndex()) {
            var best = -1; var bd = PROBE_SNAP
            for (i in 0 until PROBES) if (live[i] && !keep[i] && abs(probes[i].hz - f) < bd) { bd = abs(probes[i].hz - f); best = i }
            if (best >= 0) { keep[best] = true; at[n] = best; probes[best].tune(f) }
        }
        for ((n, f) in lines.withIndex()) {
            if (at[n] >= 0) continue
            val i = (0 until PROBES).first { !keep[it] }
            keep[i] = true; at[n] = i; probes[i].start(f)
            for (j in 0 until PROBES) if (j != i) pairSums[minOf(i, j) * PROBES + maxOf(i, j)].fill(0.0)
        }
        for (i in 0 until PROBES) live[i] = keep[i]
        return at
    }
    @Volatile var levelDb = -120.0; private set

    fun feed(re: FloatArray, im: FloatArray, n: Int) {
        for (j in 0 until n) {
            hr[hp] = re[j]; hi[hp] = im[j]; hp = (hp + 1) % lp.size
            var yr = 0f; var yi = 0f; var k = hp
            for (q in lp.indices) { yr += hr[k] * lp[q]; yi += hi[k] * lp[q]; k++; if (k == lp.size) k = 0 }
            histR[histPos] = yr; histI[histPos] = yi
            if (++histPos == HIST) histPos = 0
            if (histN < HIST) histN++
            sinceFound++
            spectrum(yr, yi)
            if (replay) {
                replay = false
                banks = newBanks()
                for (m in 0 until histN) { val at = Math.floorMod(histPos - histN + m, HIST); tone(histR[at], histI[at]) }
            } else tone(yr, yi)
            refine()
            discriminate(yr, yi)
        }
    }

    /**
     * The second reading, kept from before the tone filters: FM-discriminated and sliced against the middle of the two
     * tones, followed by a fast attack and slow decay on each side. It wants a strong signal, but reads any shift,
     * even one too narrow for the bit rate to show two lines in the spectrum. Its packets join the others (once each).
     */
    private fun discriminate(yr: Float, yi: Float) {
        val zr = yr * lr + yi * li; val zi = yi * lr - yr * li
        lr = yr; li = yi
        val f = (atan2(zi, zr) * rate / (2 * PI)).toFloat()
        // The trackers follow the frequency averaged over a few samples, and no sample may pull them further than half
        // the shift past where they are: a click of the discriminator would otherwise throw one far out, and the slicer
        // with it. Each side decays faster with the samples on its own side, so a long idle mark leaves the space where
        // it was.
        sSum += f - sBox[sPos]; sBox[sPos] = f
        if (++sPos == sBox.size) sPos = 0
        val sm = sSum / sBox.size
        val lim = maxOf(MIN_LIM, 0.5f * (hiAvg - loAvg))
        val t = sm.coerceIn(loAvg - lim, hiAvg + lim)
        val mid = 0.5f * (hiAvg + loAvg)
        if (t > hiAvg) hiAvg += (t - hiAvg) * 0.05f else hiAvg += (t - hiAvg) * (if (t > mid) 0.0005f else 0.0001f)
        if (t < loAvg) loAvg += (t - loAvg) * 0.05f else loAvg += (t - loAvg) * (if (t < mid) 0.0005f else 0.0001f)
        val half = maxOf(MIN_LIM, 0.5f * (hiAvg - loAvg))
        val lv = (f - 0.5f * (hiAvg + loAvg)).coerceIn(-2 * half, 2 * half)
        for (r in fmReaders) r.push(lv)
    }

    /**
     * The tones followed between two looks at the spectrum (whose lines of a fast keyed FSK signal sit a little off its
     * tones): each tone's filter output, summed over the longest window, turns at what is left of that tone's offset;
     * its turn from one sample to the next, weighted by its power and taken while that tone is clearly the one sent,
     * corrects the tone.
     */
    private fun refine() {
        val b = banks[0]
        if (tonesKnown) {
            // Only while that tone clearly dominates: the other one leaks into the window, turning at the shift.
            val pm = b.amr * b.amr + b.ami * b.ami; val ps = b.asr * b.asr + b.asi * b.asi
            if (pm > 9 * ps) { accMr += b.amr * pmr + b.ami * pmi; accMi += b.ami * pmr - b.amr * pmi }
            if (ps > 9 * pm) { accSr += b.asr * psr + b.asi * psi; accSi += b.asi * psr - b.asr * psi }
        }
        pmr = b.amr; pmi = b.ami; psr = b.asr; psi = b.asi
        if (++retune < 256) return
        retune = 0
        if (!tonesKnown) return
        val k = rate / (2 * PI)
        markHz += (0.5 * atan2(accMi, accMr) * k).coerceIn(-AFC_STEP, AFC_STEP).toFloat()
        spaceHz += (0.5 * atan2(accSi, accSr) * k).coerceIn(-AFC_STEP, AFC_STEP).toFloat()
        accMr = 0.0; accMi = 0.0; accSr = 0.0; accSi = 0.0
        steps()
    }

    private fun steps() {
        val am = -2 * PI * markHz / rate; val asp = -2 * PI * spaceHz / rate
        c1 = cos(am); s1 = sin(am); c2 = cos(asp); s2 = sin(asp)
    }

    /** One sample mixed down by each tone (the oscillators turn at minus the tone), then each baud rate's filters. */
    private fun tone(yr: Float, yi: Float) {
        val xr = yr * mcr - yi * mci; val xi = yr * mci + yi * mcr
        val vr = yr * scr - yi * sci; val vi = yr * sci + yi * scr
        for (b in banks) b.push(xr, xi, vr, vi)
        val n1 = mcr * c1 - mci * s1; mci = mcr * s1 + mci * c1; mcr = n1
        val n2 = scr * c2 - sci * s2; sci = scr * s2 + sci * c2; scr = n2
        if (++renorm == 1024) {
            renorm = 0
            val g1 = 1 / sqrt(mcr * mcr + mci * mci); mcr *= g1; mci *= g1
            val g2 = 1 / sqrt(scr * scr + sci * sci); scr *= g2; sci *= g2
        }
    }

    /**
     * The spectrum averaged over about a second (half-overlapped Hann blocks), searched each block for the two tones:
     * of its strongest lines well over the median, two 150 Hz to 2 kHz apart with a dip between them, and of several
     * such pairs the one whose lines take turns most clearly (a steady carrier is often the strongest line of all).
     */
    private fun spectrum(yr: Float, yi: Float) {
        probe(yr, yi)
        bufR[fill] = yr; bufI[fill] = yi
        if (++fill < NFFT) return
        for (k in 0 until NFFT) { wr[k] = bufR[k] * win[k]; wi[k] = bufI[k] * win[k] }
        System.arraycopy(bufR, NFFT / 2, bufR, 0, NFFT / 2); System.arraycopy(bufI, NFFT / 2, bufI, 0, NFFT / 2)
        fill = NFFT / 2
        fft.forward(wr, wi)
        val alpha = if (blocks < 8) 1f / (blocks + 1) else 0.1f
        blocks++
        for (k in 0 until NFFT) psd[k] += alpha * (wr[k] * wr[k] + wi[k] * wi[k] - psd[k])
        val bin = rate / NFFT
        val maxBin = (4_200 / bin).toInt()
        fun at(k: Int) = psd[Math.floorMod(k, NFFT)]
        // Each tone spreads over a few bins (a bit is short): the search runs on three-bin sums.
        fun sm(k: Int) = at(k - 1) + at(k) + at(k + 1)
        val sorted = FloatArray(2 * maxBin + 1) { sm(it - maxBin) }.also { it.sort() }
        val median = sorted[sorted.size / 2]
        // The strongest lines (peaks of their own, none within a few bins of a stronger one).
        val peaks = (-maxBin..maxBin).filter { k -> val v = sm(k); v >= LINE * median && v >= sm(k - 1) && v > sm(k + 1) }
            .sortedByDescending { sm(it) }
        val lines = ArrayList<Int>()
        val apart = (PROBE_SNAP / bin).toInt() + 1
        for (k in peaks) { if (lines.size == PROBES) break; if (lines.none { abs(it - k) <= apart }) lines += k }
        fun peak(k: Int): Double {
            val a = sm(k - 1).toDouble(); val b = sm(k).toDouble(); val c = sm(k + 1).toDouble()
            val den = a - 2 * b + c
            return (k + if (den < 0) (0.5 * (a - c) / den).coerceIn(-0.5, 0.5) else 0.0) * bin
        }
        val hz = DoubleArray(lines.size) { peak(lines[it]) }
        val slot = placeProbes(hz)
        val minSep = (150 / bin).toInt(); val maxSep = (2_000 / bin).toInt()
        var p1 = -1; var p2 = -1; var pairs = 0; var bestCorr = CORR_MAX
        var lone1 = -1; var lone2 = -1
        for (a in lines.indices) for (b in a + 1 until lines.size) {
            val d = abs(lines[a] - lines[b])
            if (d < minSep || d > maxSep) continue
            // A line of its own, not the skirt of the other: the spectrum dips well between them.
            var valley = Float.MAX_VALUE
            for (k in minOf(lines[a], lines[b]) + 1 until maxOf(lines[a], lines[b])) valley = minOf(valley, sm(k))
            if (valley > 0.5f * minOf(sm(lines[a]), sm(lines[b]))) continue
            pairs++; lone1 = a; lone2 = b
            val r = correlation(slot[a], slot[b]) ?: continue
            if (r < bestCorr) { bestCorr = r; p1 = a; p2 = b }
        }
        if (p1 < 0) {
            // Too short a look to tell which lines take turns: a single pair is taken as it is (a signal starting).
            if (pairs != 1 || correlation(slot[lone1], slot[lone2]) != null) return
            p1 = lone1; p2 = lone2
        }
        val f1 = hz[p1].toFloat(); val f2 = hz[p2].toFloat()
        val m = maxOf(f1, f2); val sp = minOf(f1, f2)
        val moved = abs(m - markHz) > REPLAY_HZ || abs(sp - spaceHz) > REPLAY_HZ
        // Once the tones are followed, a look that disagrees is taken only if it keeps disagreeing (another signal).
        val far = !tonesKnown || abs(m - markHz) > FAR_HZ || abs(sp - spaceHz) > FAR_HZ
        disagree = if (far) disagree + 1 else 0
        // Not while a packet is being read on the tones followed (a passing burst of another signal would end it),
        // unless for longer than a packet lasts.
        val busy = banks.any { b -> b.framers.any { it.busy } }
        val first = !tonesKnown || (disagree >= 8 && (!busy || disagree >= HOLD_LOOKS))
        if (!first && !(sinceFound < HIST && replays < 3)) return
        // Tones first found (a signal starting, or another one): what came meanwhile is read again with them, and again
        // if they move in the moments after (the first look may have caught the idle mark before any space). Not when
        // they merely move later, which would throw away the bytes being read.
        if (first) { replay = true; sinceFound = 0; replays = 1 }
        else if (moved) { replay = true; replays++ }
        disagree = 0
        tonesKnown = true
        markHz = m; spaceHz = sp
        steps()
    }

    /** One burst for the tests: the bytes as 8N2 FSK at [baud] with [shiftHz], 12 kS/s complex, tones around [centreHz]. */
    companion object {
        private const val NFFT = 1024
        /** Hertz the discriminator's tone trackers may always move by: a new signal is caught within milliseconds. */
        private const val MIN_LIM = 150f
        /** Samples kept to be read again (0.68 s). */
        private const val HIST = 8192
        /** Tones found this far (hertz) from the last ones known make the kept samples be read again with them. */
        private const val REPLAY_HZ = 60f
        /** A look at the spectrum this far (hertz) from the tones followed disagrees with them. */
        private const val FAR_HZ = 150f
        /** The most a tone is corrected by between two looks (hertz). */
        private const val AFC_STEP = 30.0
        /** A tone stands this far over the spectrum's median (three-bin sums). */
        private const val LINE = 4f
        /** Lines given a probe, the most (each pair of them is compared). */
        private const val PROBES = 5
        /** A probe's filter: half a bit at 300 baud, so that it sees a tone of 300 or 600 baud come and go. */
        private const val PROBE_LEN = 20
        /** A probe follows a line that moved by less than this (hertz) and keeps what it has seen. */
        private const val PROBE_SNAP = 40.0
        /** Samples (weighted) two probes must have run together before their pair is judged (a quarter of a second). */
        private const val PROBE_MIN = 3_000.0
        /** The probes' memory: about a second. */
        private const val DECAY = 1 - 1.0 / 12_000
        /** Two lines whose magnitudes go together no less than this do not take turns: not the two tones. */
        private const val CORR_MAX = -0.15
        /** Looks at the spectrum (each 43 ms) of disagreement before a packet being read is given up: over 9.4 s. */
        private const val HOLD_LOOKS = 240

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
