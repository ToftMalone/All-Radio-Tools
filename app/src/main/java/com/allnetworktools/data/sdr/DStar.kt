package com.allnetworktools.data.sdr

/**
 * D-STAR (JARL), DV mode: GMSK at 4800 bit/s. A transmission opens with a bit sync, the frame sync and the radio
 * header (flags, RPT2, RPT1, UR, MY callsigns, CRC; K=3 code, 24-column interleaver, scrambler), then voice frames
 * of 72 AMBE bits and 24 slow data bits; every 21st frame's slow data is the data sync. The slow data carries a
 * 20-character text message. The voice codec (AMBE 2400) is not decoded. Ported from OnAir (GPL-3).
 */
object DStar {
    const val HEADER_BITS = 660
    val FRAME_SYNC = intArrayOf(1, 1, 1, 0, 1, 1, 0, 0, 1, 0, 1, 0, 0, 0, 0)
    private val SLOW_SCRAMBLE = intArrayOf(0x70, 0x4F, 0x93)
    private val DATA_SYNC_BYTES = intArrayOf(0x55, 0x2D, 0x16)
    val DATA_SYNC = bitsOf(DATA_SYNC_BYTES)

    fun bitsOf(bytes: IntArray) = IntArray(bytes.size * 8) { (bytes[it / 8] shr (it % 8)) and 1 }
    fun bytesOf(bits: IntArray, from: Int, n: Int) = IntArray(n) { i -> var v = 0; for (k in 0 until 8) v = v or ((bits[from + 8 * i + k] and 1) shl k); v }

    fun crc(p: IntArray, n: Int): Int {
        var c = 0xFFFF
        for (i in 0 until n) { c = c xor (p[i] and 0xFF); repeat(8) { c = if (c and 1 != 0) (c ushr 1) xor 0x8408 else c ushr 1 } }
        return c.inv() and 0xFFFF
    }

    data class Header(val flags: IntArray, val rpt2: String, val rpt1: String, val ur: String, val my: String, val sfx: String) {
        val emergency get() = flags[0] and 0x08 != 0
        val viaRepeater get() = flags[0] and 0x40 != 0
        override fun equals(other: Any?) = other is Header && other.my == my && other.ur == ur && other.rpt1 == rpt1 && other.rpt2 == rpt2 && other.sfx == sfx
        override fun hashCode() = my.hashCode()
    }

    fun pack(h: Header): IntArray {
        val o = IntArray(41)
        for (i in 0 until 3) o[i] = h.flags[i]
        fun call(at: Int, s: String, n: Int) { for (i in 0 until n) o[at + i] = (s.getOrNull(i) ?: ' ').code }
        call(3, h.rpt2, 8); call(11, h.rpt1, 8); call(19, h.ur, 8); call(27, h.my, 8); call(35, h.sfx, 4)
        val c = crc(o, 39)
        o[39] = c and 0xFF; o[40] = c ushr 8
        return o
    }

    fun unpack(b: IntArray): Header? {
        val c = crc(b, 39)
        if (b[39] != (c and 0xFF) || b[40] != (c ushr 8)) return null
        fun call(at: Int, n: Int) = (at until at + n).map { val x = b[it]; if (x in 32..126) x.toChar() else '?' }.joinToString("").trimEnd()
        return Header(intArrayOf(b[0], b[1], b[2]), call(3, 8), call(11, 8), call(19, 8), call(27, 8), call(35, 4))
    }

    private val ILV = IntArray(HEADER_BITS).also { t ->
        var k = 0
        for (i in 0 until HEADER_BITS) {
            t[i] = k
            k += 24
            if (k >= 672) k -= 671 else if (k >= 660) k -= 647
        }
    }

    private fun scramble(n: Int): IntArray {
        var s = 0x7F
        return IntArray(n) { val o = ((s shr 3) xor (s shr 6)) and 1; s = ((s shl 1) or o) and 0x7F; o }
    }

    fun headerEncode(h: Header): IntArray {
        val inp = bitsOf(pack(h)) + IntArray(2)
        val c = IntArray(HEADER_BITS)
        var d1 = 0; var d2 = 0
        for (i in inp.indices) { val b = inp[i]; c[2 * i] = b xor d1 xor d2; c[2 * i + 1] = b xor d2; d2 = d1; d1 = b }
        val out = IntArray(HEADER_BITS)
        for (i in 0 until HEADER_BITS) out[ILV[i]] = c[i]
        val sc = scramble(HEADER_BITS)
        return IntArray(HEADER_BITS) { out[it] xor sc[it] }
    }

    /** 660 soft values (positive = 1) → the header, or null when its CRC fails. */
    fun headerDecode(soft: FloatArray, from: Int): Header? {
        val sc = scramble(HEADER_BITS)
        val c = FloatArray(HEADER_BITS) { val v = soft[from + ILV[it]]; if (sc[ILV[it]] != 0) -v else v }
        val n = 330
        val prevState = Array(n) { IntArray(4) }
        var m = doubleArrayOf(0.0, -1e30, -1e30, -1e30)
        for (i in 0 until n) {
            val nm = DoubleArray(4) { -1e30 }
            val nf = IntArray(4)
            for (s in 0 until 4) {
                if (m[s] < -1e29) continue
                val d1 = s and 1; val d2 = s shr 1
                for (b in 0..1) {
                    val g1 = b xor d1 xor d2; val g2 = b xor d2
                    val v = m[s] + (if (g1 != 0) c[2 * i] else -c[2 * i]) + (if (g2 != 0) c[2 * i + 1] else -c[2 * i + 1])
                    val ns = b or (d1 shl 1)
                    if (v > nm[ns]) { nm[ns] = v; nf[ns] = s }
                }
            }
            m = nm; prevState[i] = nf
        }
        val out = IntArray(n); var s = 0
        for (i in n - 1 downTo 0) { out[i] = s and 1; s = prevState[i][s] }
        return unpack(bytesOf(out, 0, 41))
    }

    /** The 24 slow data bits of a frame → 3 bytes, descrambled. */
    fun slowBytes(bits: IntArray, from: Int) = bytesOf(bits, from, 3).mapIndexed { i, v -> v xor SLOW_SCRAMBLE[i] }

    fun slowBits(bytes: IntArray) = bitsOf(IntArray(3) { bytes[it] xor SLOW_SCRAMBLE[it] })

    // ---- test signal

    /** The bits of a transmission: bit sync, frame sync, header, [frames] voice frames with the message in the slow data. */
    fun transmission(h: Header, message: String, frames: Int): IntArray {
        val out = ArrayList<Int>()
        repeat(64) { out += 1 - it % 2 }
        out += FRAME_SYNC.toList()
        out += headerEncode(h).toList()
        val msg = message.padEnd(20).take(20)
        val slow = ArrayList<Int>()
        for (p in 0 until 4) { slow += 0x40 + p; for (k in 0 until 5) slow += msg[5 * p + k].code }
        repeat(frames) { f ->
            repeat(72) { out += (f * 31 + it * 7) % 3 % 2 }
            val i = f % 21
            if (i == 0) out += DATA_SYNC.toList()
            else {
                val k = (i - 1) * 3
                out += slowBits(IntArray(3) { j -> if (k + j < slow.size) slow[k + j] else 0x66 }).toList()
            }
        }
        repeat(32) { out += 1 - it % 2 }
        return out.toIntArray()
    }
}

/** What a D-STAR reader heard. */
sealed class DStarEvent {
    class Call(val header: DStar.Header) : DStarEvent()
    class Message(val text: String) : DStarEvent()
}

/**
 * D-STAR from an FM discriminator (Hz) at [rate]: the header is found by the end of the bit sync and the frame sync,
 * the slow data by its data sync; both polarities are searched.
 */
class DStarReader(rate: Double = 50_000.0, private val onEvent: (DStarEvent) -> Unit) {
    private val hdrSync = IntArray(16) { if (it % 2 == 0) 1 else -1 } + DStar.FRAME_SYNC.map { if (it == 1) 1 else -1 }
    private val dataSync = DStar.DATA_SYNC.map { if (it == 1) 1 else -1 }.toIntArray()
    private val header = FourFskSync(rate, 4800.0, listOf(hdrSync, IntArray(hdrSync.size) { -hdrSync[it] }), 0, intArrayOf(DStar.HEADER_BITS, DStar.HEADER_BITS), threshold = 0.8f, boxSymbols = 0.6) { f ->
        val sign = if (f.sync == 0) 1f else -1f
        val soft = FloatArray(DStar.HEADER_BITS) { sign * f.symbols[hdrSync.size + it] }
        DStar.headerDecode(soft, 0)?.let { onEvent(DStarEvent.Call(it)) }
    }
    private val slow = FourFskSync(rate, 4800.0, listOf(dataSync, IntArray(dataSync.size) { -dataSync[it] }), 0, intArrayOf(SLOW_SPAN, SLOW_SPAN), threshold = 0.85f, boxSymbols = 0.6) { f ->
        val sign = if (f.sync == 0) 1f else -1f
        val bits = IntArray(SLOW_SPAN) { if (sign * f.symbols[dataSync.size + it] > 0) 1 else 0 }
        val bytes = ArrayList<Int>()
        for (i in 1..8) bytes += DStar.slowBytes(bits, (i - 1) * 96 + 72)
        val parts = arrayOfNulls<String>(4)
        var k = 0
        while (k + 6 <= bytes.size) {
            val t = bytes[k]
            if (t in 0x40..0x43) parts[t - 0x40] = (1..5).map { val c = bytes[k + it]; if (c in 32..126) c.toChar() else '?' }.joinToString("")
            k += 6
        }
        if (parts.all { it != null }) {
            val text = parts.joinToString("").trimEnd()
            if (text.isNotEmpty() && text != lastText) { lastText = text; onEvent(DStarEvent.Message(text)) }
        }
    }
    private var lastText: String? = null

    fun push(hz: Float) { header.push(hz); slow.push(hz) }

    /** The eight frames after the data sync: the four parts of the message, two frames each. */
    private companion object { const val SLOW_SPAN = 8 * 96 }
}
