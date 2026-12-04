package com.allnetworktools.data.osnma

/** A string of bits, most significant first, as the Galileo documents write them. */
class Bits(private val v: BooleanArray) {
    val size: Int get() = v.size

    operator fun get(i: Int) = v[i]

    /** The [len] bits from [from] as an unsigned number (at most 63 bits). */
    fun uint(from: Int, len: Int): Long {
        var r = 0L
        for (i in from until from + len) r = (r shl 1) or (if (v[i]) 1L else 0L)
        return r
    }

    fun int(from: Int, len: Int): Int = uint(from, len).toInt()

    fun sub(from: Int, len: Int = size - from) = Bits(v.copyOfRange(from, from + len))

    operator fun plus(o: Bits) = Bits(v + o.v)

    val isZero: Boolean get() = v.none { it }

    /** Packed into bytes, the last one padded with zeros. */
    fun bytes(): ByteArray {
        val out = ByteArray((v.size + 7) / 8)
        v.forEachIndexed { i, b -> if (b) out[i shr 3] = (out[i shr 3].toInt() or (0x80 ushr (i and 7))).toByte() }
        return out
    }

    override fun equals(other: Any?) = other is Bits && v.contentEquals(other.v)
    override fun hashCode() = v.contentHashCode()
    override fun toString() = buildString { v.forEach { append(if (it) '1' else '0') } }

    companion object {
        fun of(bytes: ByteArray, from: Int = 0, len: Int = bytes.size * 8 - from) =
            Bits(BooleanArray(len) { i -> val k = from + i; (bytes[k shr 3].toInt() shr (7 - (k and 7))) and 1 == 1 })

        fun uint(value: Long, len: Int) = Bits(BooleanArray(len) { i -> (value shr (len - 1 - i)) and 1L == 1L })

        fun hex(s: String) = of(ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() })

        fun concat(parts: List<Bits>): Bits {
            val out = BooleanArray(parts.sumOf { it.size })
            var k = 0
            parts.forEach { p -> p.v.copyInto(out, k); k += p.size }
            return Bits(out)
        }
    }
}

/** Galileo System Time: week number and second of the week. */
data class Gst(val wn: Int, val tow: Int) : Comparable<Gst> {
    val seconds: Long get() = wn * Week + tow
    operator fun plus(s: Long) = of(seconds + s)
    operator fun minus(o: Gst): Long = seconds - o.seconds
    /** The start of the 30 s subframe this instant falls in. */
    val subframe: Gst get() = Gst(wn, tow - tow % 30)
    /** WN (12 bits) then TOW (20 bits), as the MACs and the key chain hash them. */
    val bits: Bits get() = Bits.uint((wn and 0xFFF).toLong(), 12) + Bits.uint(tow.toLong(), 20)
    override fun compareTo(other: Gst) = seconds.compareTo(other.seconds)
    override fun toString() = "$wn/$tow"

    companion object {
        const val Week = 604_800L
        fun of(seconds: Long) = Gst((seconds / Week).toInt(), (seconds % Week).toInt())
    }
}

/** CRC-24Q, the checksum of Galileo I/NAV pages (and of GPS L1C, SBAS…). */
object Crc24q {
    fun of(bits: Bits, from: Int, len: Int, crc0: Int = 0): Int {
        var crc = crc0
        for (i in from until from + len) {
            val top = ((crc ushr 23) and 1) xor (if (bits[i]) 1 else 0)
            crc = (crc shl 1) and 0xFFFFFF
            if (top == 1) crc = crc xor 0x864CFB
        }
        return crc
    }
}

/**
 * One nominal page of Galileo I/NAV on E1-B: 240 bits, the even part (120) then the odd part (120), tails included.
 * The 128-bit data word is split between the two; the odd part carries the 40 OSNMA bits.
 */
class InavPage(val bits: Bits) {
    init {
        require(bits.size == 240)
    }

    val crcOk: Boolean get() = Crc24q.of(bits, 120, 82, Crc24q.of(bits, 0, 114)) == bits.int(202, 24)

    /** An alert page carries no navigation data nor OSNMA. */
    val isAlert: Boolean get() = bits[1] || bits[121]

    val word: Bits by lazy { bits.sub(2, 112) + bits.sub(122, 16) }
    val wordType: Int get() = bits.int(2, 6)

    /** HKROOT (8 bits) then MACK (32 bits); all zeros when the satellite sends no OSNMA. */
    val osnma: Bits get() = bits.sub(138, 40)

    /** The time this page carries, if any: word types 5, 6 and 0 (with time field 2). WN is null in word 6. */
    val time: Pair<Int?, Int>?
        get() = when (wordType) {
            5 -> word.int(73, 12) to word.int(85, 20)
            6 -> null to word.int(105, 20)
            0 -> if (word.int(6, 2) == 2) word.int(96, 12) to word.int(108, 20) else null
            else -> null
        }

    companion object {
        /**
         * The ways Android's bytes can be read: the page without its tails, 114 + 114 bits, starting at bit 0 or after
         * 4 padding bits (some chips), the odd part first on a few. Each layout whose flags and CRC check is returned
         * with its padding. More than one can: shifted by 4 bits, a page whose bits next to the CRC are zeros checks
         * too, so the receiver settles on the padding its chip uses (see [Osnma.androidPage]).
         */
        fun androidLayouts(data: ByteArray): List<Pair<Int, InavPage>> {
            val tail = Bits.uint(0, 6)
            return listOf(0, 4).mapNotNull { pad ->
                if (data.size * 8 < pad + 228) return@mapNotNull null
                val a = Bits.of(data, pad, 228)
                val (even, odd) = if (a[0]) a.sub(114, 114) to a.sub(0, 114) else a.sub(0, 114) to a.sub(114, 114)
                if (even[0] || !odd[0]) return@mapNotNull null
                InavPage(even + tail + odd + tail).takeIf { it.crcOk }?.let { pad to it }
            }
        }

        /** The page in Android's bytes read with padding [pad], or, without it, when a single layout checks. */
        fun fromAndroid(data: ByteArray, pad: Int? = null): InavPage? {
            val all = androidLayouts(data)
            return if (pad != null) all.firstOrNull { it.first == pad }?.second else all.singleOrNull()?.second
        }
    }
}
