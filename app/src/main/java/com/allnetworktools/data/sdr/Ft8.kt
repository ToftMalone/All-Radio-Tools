package com.allnetworktools.data.sdr

import java.math.BigInteger
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * Complex FFT of any size made of the factors 2, 3 and 5 (FT8 needs 3840 points: two symbols at 12 kS/s).
 * Recursive decimation in time with one table of twiddles.
 */
class MixedFft(val n: Int) {
    private val factors: IntArray
    private val cosT = FloatArray(n) { cos(2 * PI * it / n).toFloat() }
    private val sinT = FloatArray(n) { -sin(2 * PI * it / n).toFloat() }
    private val outRe = FloatArray(n)
    private val outIm = FloatArray(n)
    private val tr = FloatArray(5)
    private val ti = FloatArray(5)

    init {
        val f = ArrayList<Int>()
        var m = n
        for (p in intArrayOf(4, 2, 3, 5)) while (m % p == 0 && (p != 4 || m % 4 == 0)) { if (p == 4) { f += 2; f += 2 } else f += p; m /= p }
        require(m == 1 && n > 1) { "FFT size must be made of 2, 3 and 5" }
        factors = f.toIntArray()
    }

    /** In place, forward (e^-j). */
    fun forward(re: FloatArray, im: FloatArray) {
        rec(re, im, 0, 1, n, 0, 0)
        outRe.copyInto(re); outIm.copyInto(im)
    }

    private fun rec(re: FloatArray, im: FloatArray, xo: Int, stride: Int, len: Int, oo: Int, fi: Int) {
        if (len == 1) { outRe[oo] = re[xo]; outIm[oo] = im[xo]; return }
        val p = factors[fi]
        val m = len / p
        for (q in 0 until p) rec(re, im, xo + q * stride, stride * p, m, oo + q * m, fi + 1)
        val step = n / len
        for (k in 0 until m) {
            for (q in 0 until p) {
                val a = outRe[oo + q * m + k]
                val b = outIm[oo + q * m + k]
                val w = (q * k * step) % n
                tr[q] = a * cosT[w] - b * sinT[w]
                ti[q] = a * sinT[w] + b * cosT[w]
            }
            for (s in 0 until p) {
                var sr = 0f
                var si = 0f
                for (q in 0 until p) {
                    val w = (q * s * m * step) % n
                    sr += tr[q] * cosT[w] - ti[q] * sinT[w]
                    si += tr[q] * sinT[w] + ti[q] * cosT[w]
                }
                outRe[oo + k + s * m] = sr
                outIm[oo + k + s * m] = si
            }
        }
    }

    companion object {
        /** The least size of [n] points or more that is a multiple of [of] and has no other factors than 2, 3 and 5. */
        fun sizeFor(n: Int, of: Int): Int {
            var m = (n + of - 1) / of
            while (true) {
                var x = m
                for (p in intArrayOf(2, 3, 5)) while (x % p == 0) x /= p
                if (x == 1) return m * of
                m++
            }
        }
    }
}

/** One FT8 message heard: when (seconds from the nominal start), where (audio Hz above the dial) and how strong. */
data class Ft8Decode(val text: String, val freqHz: Float, val dtS: Float, val snrDb: Int)

/** Callsigns heard in full, so that the hashed forms of later messages can be shown by name. */
class CallHashes {
    private val calls = LinkedHashMap<Int, String>()

    @Synchronized fun save(call: String) {
        val h = Ft8.hash22(call) ?: return
        calls[h] = call
        if (calls.size > 2000) calls.remove(calls.keys.first())
    }

    /** [bits] 22, 12 or 10. */
    @Synchronized fun lookup(hash: Int, bits: Int): String? = calls.entries.firstOrNull { (it.key shr (22 - bits)) == hash }?.value
}

/**
 * FT8 (WSJT-X, K1JT and K9AN): 79 symbols of 8-FSK, 6.25 Hz apart, 0.16 s each, in 15-second slots. Three 7x7
 * Costas arrays for sync, 174 bits of LDPC (174, 91) carrying 77 bits of message and a 14-bit CRC. [Ft8Slot] reads it.
 */
object Ft8 {
    val COSTAS = intArrayOf(3, 1, 4, 0, 6, 5, 2)
    val GRAY = intArrayOf(0, 1, 3, 2, 5, 6, 4, 7)
    const val NN = 79
    const val ND = 58
    const val TONE_HZ = 6.25f
    const val SYMBOL_S = 0.16f
    const val SAMPLE_RATE = 12_000

    // ---- bits ----

    private fun bit(b: ByteArray, i: Int) = (b[i shr 3].toInt() shr (7 - (i and 7))) and 1
    private fun setBit(b: ByteArray, i: Int) { b[i shr 3] = (b[i shr 3].toInt() or (0x80 shr (i and 7))).toByte() }

    fun crc14(msg: ByteArray, numBits: Int): Int {
        var r = 0
        var byte = 0
        for (i in 0 until numBits) {
            if (i % 8 == 0) { r = r xor ((msg[byte].toInt() and 0xFF) shl 6); byte++ }
            r = if (r and 0x2000 != 0) (r shl 1) xor 0x2757 else r shl 1
        }
        return r and 0x3FFF
    }

    /** The 77-bit payload (10 bytes, MSB first) with its CRC: 91 bits in 12 bytes. */
    fun withCrc(payload: ByteArray): ByteArray {
        val a = ByteArray(12)
        payload.copyInto(a, 0, 0, 10)
        a[9] = (a[9].toInt() and 0xF8).toByte()
        val c = crc14(a, 82)
        a[9] = (a[9].toInt() or (c shr 11)).toByte()
        a[10] = (c shr 3).toByte()
        a[11] = (c shl 5).toByte()
        return a
    }

    /** 91 bits to the 174-bit codeword (22 bytes). */
    fun ldpcEncode(a91: ByteArray): ByteArray {
        val cw = ByteArray(22)
        a91.copyInto(cw, 0, 0, 12)
        for (i in 0 until 83) {
            var p = 0
            for (j in 0 until 12) p = p xor Integer.bitCount(a91[j].toInt() and 0xFF and Ft8Tables.GENERATOR[i * 12 + j])
            if (p and 1 == 1) setBit(cw, 91 + i)
        }
        return cw
    }

    /** The 79 tones (0…7) of a payload. */
    fun tones(payload: ByteArray): IntArray {
        val cw = ldpcEncode(withCrc(payload))
        val out = IntArray(NN)
        var b = 0
        for (t in 0 until NN) {
            out[t] = when (t) {
                in 0..6 -> COSTAS[t]
                in 36..42 -> COSTAS[t - 36]
                in 72..78 -> COSTAS[t - 72]
                else -> { val v = (bit(cw, b) shl 2) or (bit(cw, b + 1) shl 1) or bit(cw, b + 2); b += 3; GRAY[v] }
            }
        }
        return out
    }

    /** The payload when the decoded bits pass the CRC. */
    fun payloadIfValid(plain: IntArray): ByteArray? {
        if (plain.all { it == 0 }) return null
        val a = ByteArray(12)
        for (i in 0 until 91) if (plain[i] == 1) setBit(a, i)
        val got = ((a[9].toInt() and 0x07) shl 11) or ((a[10].toInt() and 0xFF) shl 3) or ((a[11].toInt() and 0xFF) shr 5)
        a[9] = (a[9].toInt() and 0xF8).toByte(); a[10] = 0; a[11] = 0
        if (crc14(a, 82) != got) return null
        return a.copyOf(10)
    }

    // ---- messages ----

    private const val NTOKENS = 2063592L
    private const val MAX22 = 4194304L
    private const val MAXGRID4 = 32400
    private const val ALNUM_SP = " 0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ"
    private const val ALNUM = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ"
    private const val LETTERS_SP = " ABCDEFGHIJKLMNOPQRSTUVWXYZ"
    private const val ALNUM_SP_SLASH = " 0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ/"
    private const val FULL = " 0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ+-./?"

    fun hash22(call: String): Int? {
        var n = 0L
        val c = call.uppercase().take(11)
        for (ch in c) { val j = ALNUM_SP_SLASH.indexOf(ch); if (j < 0) return null; n = n * 38 + j }
        repeat(11 - c.length) { n *= 38 }
        // The top 22 bits of the product kept to 64 bits, as WSJT-X computes it.
        return ((47055833459L * n) ushr 42).toInt() and 0x3FFFFF
    }

    private fun bitsOf(p: ByteArray, from: Int, len: Int): Long {
        var v = 0L
        for (i in from until from + len) v = (v shl 1) or bit(p, i).toLong()
        return v
    }

    private fun unpack28(n28: Long, ip: Int, i3: Int, hashes: CallHashes?): String? {
        if (n28 < NTOKENS) {
            return when {
                n28 == 0L -> "DE"
                n28 == 1L -> "QRZ"
                n28 == 2L -> "CQ"
                n28 <= 1002 -> "CQ %03d".format(n28 - 3)
                n28 <= 532443 -> {
                    var n = n28 - 1003
                    val s = CharArray(4)
                    for (i in 3 downTo 0) { s[i] = LETTERS_SP[(n % 27).toInt()]; n /= 27 }
                    "CQ " + String(s).trim()
                }
                else -> null
            }
        }
        val m = n28 - NTOKENS
        if (m < MAX22) return hashes?.lookup(m.toInt(), 22)?.let { "<$it>" } ?: "<…>"
        var n = m - MAX22
        val c = CharArray(6)
        c[5] = LETTERS_SP[(n % 27).toInt()]; n /= 27
        c[4] = LETTERS_SP[(n % 27).toInt()]; n /= 27
        c[3] = LETTERS_SP[(n % 27).toInt()]; n /= 27
        c[2] = ALNUM[(n % 10).toInt()]; n /= 10
        c[1] = ALNUM[(n % 36).toInt()]; n /= 36
        if (n >= 37) return null
        c[0] = ALNUM_SP[n.toInt()]
        var call = String(c).trim()
        if (call.startsWith("3D0") && call.length > 3) call = "3DA0" + call.substring(3)
        else if (call.length > 1 && call[0] == 'Q' && call[1].isLetter()) call = "3X" + call.substring(1)
        if (call.length < 3 || call.contains(' ')) return null
        if (ip != 0) call += when (i3) { 1 -> "/R"; 2 -> "/P"; else -> return null }
        hashes?.save(call.removeSuffix("/R").removeSuffix("/P"))
        hashes?.save(call)
        return call
    }

    private fun unpackGrid(g: Int, ir: Int): String? {
        if (g <= MAXGRID4) {
            var n = g
            val d3 = '0' + n % 10; n /= 10
            val d2 = '0' + n % 10; n /= 10
            val l1 = 'A' + n % 18; n /= 18
            val l0 = 'A' + n % 18
            return (if (ir > 0) "R " else "") + "$l0$l1$d2$d3"
        }
        return when (val r = g - MAXGRID4) {
            1 -> ""
            2 -> "RRR"
            3 -> "RR73"
            4 -> "73"
            else -> (if (ir > 0) "R" else "") + "%+03d".format(r - 35)
        }
    }

    /** The text of a 77-bit payload, as WSJT-X shows it; null for a kind not decoded (contest exchanges…). */
    fun unpack(p: ByteArray, hashes: CallHashes? = null): String? {
        val i3 = bitsOf(p, 74, 3).toInt()
        val n3 = bitsOf(p, 71, 3).toInt()
        return when {
            i3 == 1 || i3 == 2 -> {
                val a = unpack28(bitsOf(p, 0, 28), bit(p, 28), i3, hashes) ?: return null
                val b = unpack28(bitsOf(p, 29, 28), bit(p, 57), i3, hashes) ?: return null
                val g = unpackGrid(bitsOf(p, 59, 15).toInt(), bit(p, 58)) ?: return null
                listOf(a, b, g).filter { it.isNotEmpty() }.joinToString(" ")
            }
            i3 == 4 -> {
                val n12 = bitsOf(p, 0, 12).toInt()
                var n58 = bitsOf(p, 12, 58)
                val flip = bit(p, 70)
                val rpt = bitsOf(p, 71, 2).toInt()
                val cq = bit(p, 73)
                val c = CharArray(11)
                for (i in 10 downTo 0) { c[i] = ALNUM_SP_SLASH[(n58 % 38).toInt()]; n58 /= 38 }
                val plain = String(c).trim()
                if (plain.length < 3) return null
                hashes?.save(plain)
                val hashed = hashes?.lookup(n12, 12)?.let { "<$it>" } ?: "<…>"
                if (cq == 1) "CQ $plain" else {
                    val (to, de) = if (flip == 1) plain to hashed else hashed to plain
                    listOf(to, de, when (rpt) { 1 -> "RRR"; 2 -> "RR73"; 3 -> "73"; else -> "" }).filter { it.isNotEmpty() }.joinToString(" ")
                }
            }
            i3 == 0 && n3 == 0 -> {
                // Free text: 71 bits, 13 characters in base 42.
                var v = BigInteger.valueOf(0)
                for (i in 0 until 71) v = v.shiftLeft(1).or(BigInteger.valueOf(bit(p, i).toLong()))
                val c = CharArray(13)
                val b42 = BigInteger.valueOf(42)
                for (i in 12 downTo 0) { val qr = v.divideAndRemainder(b42); c[i] = FULL[qr[1].toInt()]; v = qr[0] }
                String(c).trim().takeIf { it.isNotEmpty() }
            }
            i3 == 0 && n3 == 5 -> "Telemetry " + (0 until 71 step 4).joinToString("") { k -> "%X".format(bitsOf(p, k, minOf(4, 71 - k)).toInt()) }
            else -> null
        }
    }

    // ---- packing (the encoder side, for tests and to check a message fits) ----

    private fun putBits(p: ByteArray, from: Int, len: Int, v: Long) {
        for (k in 0 until len) if ((v shr (len - 1 - k)) and 1L == 1L) setBit(p, from + k)
    }

    private fun pack28(call: String): Pair<Long, Int>? {
        when (call) { "DE" -> return 0L to 0; "QRZ" -> return 1L to 0; "CQ" -> return 2L to 0 }
        var ip = 0
        var base = call
        if (call.endsWith("/P") || call.endsWith("/R")) { ip = 1; base = call.dropLast(2) }
        val c6 = CharArray(6) { ' ' }
        when {
            base.length in 3..6 && base[2].isDigit() -> base.forEachIndexed { i, ch -> c6[i] = ch }
            base.length in 2..5 && base[1].isDigit() -> base.forEachIndexed { i, ch -> c6[i + 1] = ch }
            else -> return null
        }
        val i0 = ALNUM_SP.indexOf(c6[0]); val i1 = ALNUM.indexOf(c6[1]); val i2 = "0123456789".indexOf(c6[2])
        val i3 = LETTERS_SP.indexOf(c6[3]); val i4 = LETTERS_SP.indexOf(c6[4]); val i5 = LETTERS_SP.indexOf(c6[5])
        if (listOf(i0, i1, i2, i3, i4, i5).any { it < 0 }) return null
        val n = ((((i0.toLong() * 36 + i1) * 10 + i2) * 27 + i3) * 27 + i4) * 27 + i5
        return NTOKENS + MAX22 + n to ip
    }

    private fun packGrid(g: String): Int? = when {
        g.isEmpty() -> MAXGRID4 + 1
        g == "RRR" -> MAXGRID4 + 2
        g == "RR73" -> MAXGRID4 + 3
        g == "73" -> MAXGRID4 + 4
        g.length == 4 && g[0] in 'A'..'R' && g[1] in 'A'..'R' && g[2].isDigit() && g[3].isDigit() -> (((g[0] - 'A') * 18 + (g[1] - 'A')) * 10 + (g[2] - '0')) * 10 + (g[3] - '0')
        g.startsWith("R") && g.length > 1 && (g[1] == '+' || g[1] == '-') -> g.substring(1).toIntOrNull()?.let { (MAXGRID4 + 35 + it) or 0x8000 }
        g.startsWith("+") || g.startsWith("-") -> g.toIntOrNull()?.let { MAXGRID4 + 35 + it }
        else -> null
    }

    /** A standard message ("CQ F4ABC JN18", "F4ABC K1ABC -12") or free text, packed in 77 bits; null when it fits neither. */
    fun pack(text: String): ByteArray? {
        val w = text.trim().uppercase().split(Regex("\\s+"))
        if (w.size in 2..4) {
            val words = w
            val a = pack28(words[0]); val b = pack28(words[1])
            val g = when {
                w.size == 2 -> MAXGRID4 + 1
                w.size == 3 -> packGrid(w[2])
                w[2] == "R" -> packGrid(w[3])?.takeIf { it <= MAXGRID4 }?.let { it or 0x8000 }
                else -> null
            }
            if (a != null && b != null && g != null) {
                val p = ByteArray(10)
                putBits(p, 0, 28, a.first); putBits(p, 28, 1, a.second.toLong())
                putBits(p, 29, 28, b.first); putBits(p, 57, 1, b.second.toLong())
                putBits(p, 58, 1, ((g shr 15) and 1).toLong()); putBits(p, 59, 15, (g and 0x7FFF).toLong())
                putBits(p, 74, 3, if (words[0].endsWith("/P") || words[1].endsWith("/P")) 2L else 1L)
                return p
            }
        }
        val t = text.trim().uppercase()
        if (t.length > 13 || t.any { FULL.indexOf(it) < 0 }) return null
        var v = BigInteger.ZERO
        for (ch in t.padEnd(13)) v = v.multiply(BigInteger.valueOf(42)).add(BigInteger.valueOf(FULL.indexOf(ch).toLong()))
        val p = ByteArray(10)
        for (i in 0 until 71) if (v.testBit(70 - i)) setBit(p, i)
        return p
    }

    // ---- receiving ----

    /** What [Ft8Slot] has to know of it. */
    internal val CODE by lazy {
        Ft8Code(
            COSTAS, GRAY,
            Array(83) { c -> IntArray(Ft8Tables.ROWS[c]) { Ft8Tables.NM[7 * c + it] - 1 } },
            Array(91) { k ->
                val a = ByteArray(12).also { setBit(it, k) }
                val cw = ldpcEncode(a)
                LongArray(3).also { w -> for (i in 0 until 174) if (bit(cw, i) == 1) w[i shr 6] = w[i shr 6] or (1L shl i) }
            },
            // "CQ", a plain call, no R before the grid, a standard message.
            IntArray(174) { i -> when (i) { 26, 76 -> 1; in 0..28, 58, 74, 75 -> 0; else -> -1 } },
        ) { bits -> payloadIfValid(bits)?.let { unpack(it) } != null }
    }

    /**
     * Decodes one 15-second slot of complex samples at 12 kS/s (USB: the audio tones at positive frequencies), from
     * the start of the slot. [minHz]…[maxHz] the audio range searched. A [reader] kept from slot to slot, each with its number in
     * [slot], adds up what a station repeats.
     */
    internal fun decode(
        re: FloatArray, im: FloatArray, n: Int, hashes: CallHashes? = null, minHz: Double = 100.0, maxHz: Double = 3_000.0,
        reader: Ft8Slot = Ft8Slot(CODE), slot: Long = 0,
    ): List<Ft8Decode> = reader.decode(re, im, n, minHz, maxHz, slot).mapNotNull { f ->
        val text = payloadIfValid(f.bits)?.let { unpack(it, hashes) } ?: return@mapNotNull null
        Ft8Decode(text, f.freqHz, f.startS - 0.5f, Math.round(f.snrDb).toInt().coerceIn(-30, 40))
    }.distinctBy { it.text }
}
