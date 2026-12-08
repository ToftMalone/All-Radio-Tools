package com.allnetworktools.data.sdr

/**
 * DAB and DAB+ digital radio (ETSI EN 300 401, TS 102 563): transmission mode I constants, the tables the receiver
 * needs (phase reference symbol, frequency interleaving, puncturing, energy dispersal), the CRCs and the Band III
 * channels. Checked against welle.io and DABlin, which decode the same broadcasts.
 */
object Dab {
    /** Samples per second: the useful part of a symbol is then 2048 samples, one per kHz of carrier spacing. */
    const val SAMPLE_RATE = 2_048_000
    const val T_U = 2048
    const val T_G = 504
    const val T_S = T_U + T_G
    const val T_NULL = 2656
    /** One transmission frame, 96 ms: the null symbol then [SYMBOLS] symbols. */
    const val FRAME = 196_608
    /** The phase reference, 3 FIC symbols and 72 MSC symbols. */
    const val SYMBOLS = 76
    const val FIC_SYMBOLS = 3
    /** Carriers in use, -768 to 768 kHz without the centre one. */
    const val K = 1536
    const val BITS_PER_SYMBOL = 2 * K
    /** Coded bits of one FIC block; mode I sends four a frame, each carrying three FIBs. */
    const val FIC_BLOCK = 2304
    const val FIC_BLOCKS = 4
    const val CU_BITS = 64
    const val CIF_CUS = 864
    const val CIF_BITS = CIF_CUS * CU_BITS
    const val CIFS_PER_FRAME = 4

    /** Band III, as receivers name the blocks; the frequency is the centre of the 1.5 MHz block. */
    val CHANNELS: List<Pair<String, Long>> = listOf(
        "5A" to 174_928_000L, "5B" to 176_640_000L, "5C" to 178_352_000L, "5D" to 180_064_000L,
        "6A" to 181_936_000L, "6B" to 183_648_000L, "6C" to 185_360_000L, "6D" to 187_072_000L,
        "7A" to 188_928_000L, "7B" to 190_640_000L, "7C" to 192_352_000L, "7D" to 194_064_000L,
        "8A" to 195_936_000L, "8B" to 197_648_000L, "8C" to 199_360_000L, "8D" to 201_072_000L,
        "9A" to 202_928_000L, "9B" to 204_640_000L, "9C" to 206_352_000L, "9D" to 208_064_000L,
        "10A" to 209_936_000L, "10B" to 211_648_000L, "10C" to 213_360_000L, "10D" to 215_072_000L,
        "11A" to 216_928_000L, "11B" to 218_640_000L, "11C" to 220_352_000L, "11D" to 222_064_000L,
        "12A" to 223_936_000L, "12B" to 225_648_000L, "12C" to 227_360_000L, "12D" to 229_072_000L,
        "13A" to 230_784_000L, "13B" to 232_496_000L, "13C" to 234_208_000L, "13D" to 235_776_000L,
        "13E" to 237_488_000L, "13F" to 239_200_000L,
    )

    fun channelHz(name: String): Long? = CHANNELS.firstOrNull { it.first == name }?.second

    // ---- Phase reference symbol (§14.3.2): φ_k = π/2·(h[i][k − k'] + n) for each group of 32 carriers ----

    /** Each row: k' (first carrier of the group), i, n; mode I. */
    private val PRS_GROUPS = intArrayOf(
        -768, 0, 1, -736, 1, 2, -704, 2, 0, -672, 3, 1, -640, 0, 3, -608, 1, 2, -576, 2, 2, -544, 3, 3,
        -512, 0, 2, -480, 1, 1, -448, 2, 2, -416, 3, 3, -384, 0, 1, -352, 1, 2, -320, 2, 3, -288, 3, 3,
        -256, 0, 2, -224, 1, 2, -192, 2, 2, -160, 3, 1, -128, 0, 1, -96, 1, 3, -64, 2, 1, -32, 3, 2,
        1, 0, 3, 33, 3, 1, 65, 2, 1, 97, 1, 1, 129, 0, 2, 161, 3, 2, 193, 2, 1, 225, 1, 0,
        257, 0, 2, 289, 3, 2, 321, 2, 3, 353, 1, 3, 385, 0, 0, 417, 3, 2, 449, 2, 1, 481, 1, 3,
        513, 0, 3, 545, 3, 3, 577, 2, 3, 609, 1, 0, 641, 0, 3, 673, 3, 0, 705, 2, 1, 737, 1, 1,
    )

    private val H = arrayOf(
        intArrayOf(0, 2, 0, 0, 0, 0, 1, 1, 2, 0, 0, 0, 2, 2, 1, 1, 0, 2, 0, 0, 0, 0, 1, 1, 2, 0, 0, 0, 2, 2, 1, 1),
        intArrayOf(0, 3, 2, 3, 0, 1, 3, 0, 2, 1, 2, 3, 2, 3, 3, 0, 0, 3, 2, 3, 0, 1, 3, 0, 2, 1, 2, 3, 2, 3, 3, 0),
        intArrayOf(0, 0, 0, 2, 0, 2, 1, 3, 2, 2, 0, 2, 2, 0, 1, 3, 0, 0, 0, 2, 0, 2, 1, 3, 2, 2, 0, 2, 2, 0, 1, 3),
        intArrayOf(0, 1, 2, 1, 0, 3, 3, 2, 2, 3, 2, 1, 2, 1, 3, 2, 0, 1, 2, 1, 0, 3, 3, 2, 2, 3, 2, 1, 2, 1, 3, 2),
    )

    /** The phase of carrier [k] (−768..768, not 0) in the phase reference symbol, in quarter turns. */
    fun prsQuarters(k: Int): Int {
        require(k in -768..768 && k != 0)
        var g = 0
        while (g + 3 < PRS_GROUPS.size && PRS_GROUPS[g + 3] <= k) g += 3
        return (H[PRS_GROUPS[g + 1]][k - PRS_GROUPS[g]] + PRS_GROUPS[g + 2]) and 3
    }

    /** Phase reference carriers, index k + 768 (the centre one is 0). */
    val PRS_RE = FloatArray(K + 1)
    val PRS_IM = FloatArray(K + 1)

    init {
        for (k in -768..768) {
            if (k == 0) continue
            when (prsQuarters(k)) {
                0 -> PRS_RE[k + 768] = 1f
                1 -> PRS_IM[k + 768] = 1f
                2 -> PRS_RE[k + 768] = -1f
                else -> PRS_IM[k + 768] = -1f
            }
        }
    }

    /** Frequency interleaving (§14.6): the carrier (−768..768) the n-th QPSK symbol of an OFDM symbol goes on. */
    val CARRIER_OF = IntArray(K).also { map ->
        var a = 0
        var n = 0
        for (i in 0 until T_U) {
            if (i > 0) a = (13 * a + 511) % T_U
            if (a == T_U / 2 || a < 256 || a > 256 + K) continue
            map[n++] = a - T_U / 2
        }
        check(n == K)
    }

    // ---- Convolutional code: puncturing vectors PI_1..PI_24 (§11.1.2) and the tail's PI_X ----

    /**
     * PI_v (v = 1..24) as 32 flags, v + 8 of them kept. The table of §11.1.2 in a rule: the 32 bits are eight groups
     * of four; the first bit of each group is always kept, and as v grows the second, then the third, then the fourth
     * bit is kept in one more group at a time, groups taken in the order 0, 4, 2, 6, 1, 5, 3, 7.
     */
    fun puncture(v: Int): BooleanArray {
        require(v in 1..24)
        val p = BooleanArray(32)
        val order = intArrayOf(0, 4, 2, 6, 1, 5, 3, 7)
        for (g in 0 until 8) p[4 * g] = true
        for (bit in 1..3) {
            val groups = (v - 8 * (bit - 1)).coerceIn(0, 8)
            for (j in 0 until groups) p[4 * order[j] + bit] = true
        }
        return p
    }

    val PI_X = BooleanArray(24) { it % 4 < 2 }

    // ---- Energy dispersal (§10): x^9 + x^5 + 1, all ones at the start of each block ----

    fun prbs(len: Int): ByteArray {
        val out = ByteArray(len)
        var reg = 0x1FF
        for (i in 0 until len) {
            val b = ((reg shr 8) xor (reg shr 4)) and 1
            reg = ((reg shl 1) or b) and 0x1FF
            out[i] = b.toByte()
        }
        return out
    }

    // ---- CRCs ----

    /** CRC-16/CCITT as DAB uses it (FIB, AU, data groups): x^16+x^12+x^5+1, register and result inverted. */
    fun crc16(data: ByteArray, off: Int, len: Int): Int {
        var crc = 0xFFFF
        for (i in off until off + len) {
            crc = crc xor ((data[i].toInt() and 0xFF) shl 8)
            repeat(8) { crc = if (crc and 0x8000 != 0) (crc shl 1) xor 0x1021 else crc shl 1 }
            crc = crc and 0xFFFF
        }
        return crc xor 0xFFFF
    }

    /** The fire code of a DAB+ superframe header (TS 102 563 §5.2): 0x782F, nothing inverted. */
    fun fireCode(data: ByteArray, off: Int, len: Int): Int {
        var crc = 0
        for (i in off until off + len) {
            crc = crc xor ((data[i].toInt() and 0xFF) shl 8)
            repeat(8) { crc = if (crc and 0x8000 != 0) (crc shl 1) xor 0x782F else crc shl 1 }
            crc = crc and 0xFFFF
        }
        return crc
    }

    // ---- Protection profiles ----

    /** Size in capacity units of an EEP sub-channel per 8 kbit/s (A) or 32 kbit/s (B), levels 1 to 4. */
    private val EEP_A_CU = intArrayOf(12, 8, 6, 4)
    private val EEP_B_CU = intArrayOf(27, 21, 18, 15)

    fun eepBitrate(sizeCu: Int, level: Int, optionB: Boolean): Int =
        if (optionB) sizeCu / EEP_B_CU[level - 1] * 32 else sizeCu / EEP_A_CU[level - 1] * 8

    /**
     * EEP puncturing (§11.3.2) of a sub-channel at [bitrate] kbit/s: L1 blocks of 128 coded bits with PI1, then L2 with
     * PI2, then the tail with PI_X. Returns (L1, PI1, L2, PI2).
     */
    fun eepPlan(bitrate: Int, level: Int, optionB: Boolean): IntArray {
        val n = if (optionB) bitrate / 32 else bitrate / 8
        return if (!optionB) when (level) {
            1 -> intArrayOf(6 * n - 3, 24, 3, 23)
            2 -> if (n == 1) intArrayOf(5, 13, 1, 12) else intArrayOf(2 * n - 3, 14, 4 * n + 3, 13)
            3 -> intArrayOf(6 * n - 3, 8, 3, 7)
            else -> intArrayOf(4 * n - 3, 3, 2 * n + 3, 2)
        } else when (level) {
            1 -> intArrayOf(24 * n - 3, 10, 3, 9)
            2 -> intArrayOf(24 * n - 3, 6, 3, 5)
            3 -> intArrayOf(24 * n - 3, 4, 3, 3)
            else -> intArrayOf(24 * n - 3, 2, 3, 1)
        }
    }

    // ---- Text ----

    private val EBU_LOW = charArrayOf(
        '\u0000', 'Ę', 'Į', 'Ų', 'Ă', 'Ė', 'Ď', 'Ș', 'Ț', 'Ċ', '\u0000', '\u0000', 'Ġ', 'Ĺ', 'Ż', 'Ń',
        'ą', 'ę', 'į', 'ų', 'ă', 'ė', 'ď', 'ș', 'ț', 'ċ', 'Ň', 'Ě', 'ġ', 'ĺ', 'ż', '\u0000',
    )

    private val EBU_HIGH = charArrayOf(
        '«', 'ů', '»', 'Ľ', 'Ħ',
        'á', 'à', 'é', 'è', 'í', 'ì', 'ó', 'ò', 'ú', 'ù', 'Ñ', 'Ç', 'Ş', 'ß', '¡', 'Ÿ',
        'â', 'ä', 'ê', 'ë', 'î', 'ï', 'ô', 'ö', 'û', 'ü', 'ñ', 'ç', 'ş', 'ğ', 'ı', 'ÿ',
        'Ķ', 'Ņ', '©', 'Ģ', 'Ğ', 'ě', 'ň', 'ő', 'Ő', '€', '£', '$', 'Ā', 'Ē', 'Ī', 'Ū',
        'ķ', 'ņ', 'Ļ', 'ģ', 'ļ', 'İ', 'ń', 'ű', 'Ű', '¿', 'ľ', '°', 'ā', 'ē', 'ī', 'ū',
        'Á', 'À', 'É', 'È', 'Í', 'Ì', 'Ó', 'Ò', 'Ú', 'Ù', 'Ř', 'Č', 'Š', 'Ž', 'Ð', 'Ŀ',
        'Â', 'Ä', 'Ê', 'Ë', 'Î', 'Ï', 'Ô', 'Ö', 'Û', 'Ü', 'ř', 'č', 'š', 'ž', 'đ', 'ŀ',
        'Ã', 'Å', 'Æ', 'Œ', 'ŷ', 'Ý', 'Õ', 'Ø', 'Þ', 'Ŋ', 'Ŕ', 'Ć', 'Ś', 'Ź', 'Ť', 'ð',
        'ã', 'å', 'æ', 'œ', 'ŵ', 'ý', 'õ', 'ø', 'þ', 'ŋ', 'ŕ', 'ć', 'ś', 'ź', 'ť', 'ħ',
    )

    /**
     * Text in one of the DAB character sets (TS 101 756): 0 the EBU Latin set, 4 ISO 8859-1, 6 UCS-2 big endian,
     * 15 UTF-8. Control characters (line breaks, end of headline) are dropped and the result trimmed.
     */
    fun text(data: ByteArray, off: Int, len: Int, charset: Int): String {
        val bytes = data.copyOfRange(off, off + len)
        val s = when (charset) {
            15 -> String(bytes, Charsets.UTF_8)
            6 -> String(bytes, Charsets.UTF_16BE)
            4 -> String(bytes, Charsets.ISO_8859_1)
            else -> buildString {
                for (b in bytes) {
                    val v = b.toInt() and 0xFF
                    val c = when {
                        v < 0x20 -> EBU_LOW[v]
                        v >= 0x7B -> EBU_HIGH[v - 0x7B]
                        v == 0x24 -> 'ł'
                        v == 0x5C -> 'Ů'
                        v == 0x5E -> 'Ł'
                        v == 0x60 -> 'Ą'
                        else -> v.toChar()
                    }
                    append(c)
                }
            }
        }
        return s.filter { it >= ' ' }.trim()
    }

    /** A 16-byte label's characters one for one, spaces kept, for its short-label mask (one-byte character sets). */
    fun labelChars(data: ByteArray, off: Int, charset: Int): String {
        if (charset != 0 && charset != 4) return text(data, off, 16, charset)
        return buildString { for (i in 0 until 16) append(text(data, off + i, 1, charset).ifEmpty { " " }) }
    }

    /** The characters a 16-bit short-label mask picks out of a 16-character label. */
    fun shortLabel(label: String, mask: Int): String? {
        if (mask == 0 || label.isEmpty()) return null
        val b = StringBuilder()
        for (i in 0 until minOf(16, label.length)) if (mask and (0x8000 ushr i) != 0) b.append(label[i])
        return b.toString().trim().ifEmpty { null }
    }
}
