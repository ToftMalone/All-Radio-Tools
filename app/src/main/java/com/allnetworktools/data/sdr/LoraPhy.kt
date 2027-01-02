package com.allnetworktools.data.sdr

/**
 * LoRa bit-level coding, ported from the open-source gr-lora_sdr receiver (Tapparel et al., EPFL), which
 * interoperates with Semtech SX127x/SX126x chips: whitening, explicit header, Hamming codes, diagonal
 * interleaving and Gray mapping.
 */
object LoraPhy {
    /** Whitening sequence: LFSR x⁸+x⁶+x⁵+x⁴+1 seeded with 0xFF (identical to gr-lora_sdr's table). */
    val whitening: IntArray = IntArray(255).also { t ->
        var s = 0xFF
        for (i in t.indices) {
            t[i] = s
            val b = ((s shr 7) xor (s shr 5) xor (s shr 4) xor (s shr 3)) and 1
            s = ((s shl 1) or b) and 0xFF
        }
    }

    /** Symbol value from an FFT bin: undo the +1 shift, divide by 4 in reduced-rate blocks, then Gray-map. */
    fun binToValue(bin: Int, sf: Int, reduced: Boolean): Int {
        val n = 1 shl sf
        var v = Math.floorMod(bin - 1, n)
        if (reduced) v /= 4
        return v xor (v shr 1)
    }

    /**
     * One interleaving block: [symbols] (cwLen values of sfApp bits) back to sfApp codewords of cwLen bits.
     * deinter[(i - j - 1) mod sfApp][i] = inter[i][j], bits MSB first.
     */
    fun deinterleave(symbols: IntArray, sfApp: Int, cwLen: Int): IntArray {
        val out = IntArray(sfApp)
        for (i in 0 until cwLen) {
            for (j in 0 until sfApp) {
                val bit = (symbols[i] shr (sfApp - 1 - j)) and 1
                val row = Math.floorMod(i - j - 1, sfApp)
                if (bit == 1) out[row] = out[row] or (1 shl (cwLen - 1 - i))
            }
        }
        return out
    }

    /** Hard Hamming decoding of a codeword of 4 + [cr] bits into its data nibble, correcting single errors for CR 4/7 and 4/8. */
    fun hammingDecode(codeword: Int, cr: Int): Int {
        val len = cr + 4
        val c = IntArray(len) { (codeword shr (len - 1 - it)) and 1 } // MSB first
        val d = intArrayOf(c[3], c[2], c[1], c[0]) // data nibble, MSB first
        val correct = when (cr) {
            4 -> c.sum() % 2 == 1 // an even number of flipped bits cannot be corrected
            3 -> true
            else -> false
        }
        if (correct) {
            val s0 = c[0] xor c[1] xor c[2] xor c[4]
            val s1 = c[1] xor c[2] xor c[3] xor c[5]
            val s2 = c[0] xor c[1] xor c[3] xor c[6]
            when (s0 + (s1 shl 1) + (s2 shl 2)) {
                5 -> d[3] = d[3] xor 1
                7 -> d[2] = d[2] xor 1
                3 -> d[1] = d[1] xor 1
                6 -> d[0] = d[0] xor 1
            }
        }
        return (d[0] shl 3) or (d[1] shl 2) or (d[2] shl 1) or d[3]
    }

    /** The codeword of 4 + [cr] bits (MSB first, as [deinterleave] gives them) carrying [nibble] (gr-lora_sdr hamming_enc). */
    fun hammingEncode(nibble: Int, cr: Int): Int {
        val d0 = (nibble shr 3) and 1
        val d1 = (nibble shr 2) and 1
        val d2 = (nibble shr 1) and 1
        val d3 = nibble and 1
        if (cr == 1) return (d3 shl 4) or (d2 shl 3) or (d1 shl 2) or (d0 shl 1) or (d0 xor d1 xor d2 xor d3)
        val p0 = d3 xor d2 xor d1
        val p1 = d2 xor d1 xor d0
        val p2 = d3 xor d2 xor d0
        val p3 = d3 xor d1 xor d0
        return ((d3 shl 7) or (d2 shl 6) or (d1 shl 5) or (d0 shl 4) or (p0 shl 3) or (p1 shl 2) or (p2 shl 1) or p3) shr (4 - cr)
    }

    /**
     * Whether [codeword] decodes to [nibble] without an error the code saw and could not fix: CR 4/5 and 4/6 only
     * detect, CR 4/8 corrects one error and detects two, CR 4/7 always corrects (so never says).
     */
    fun hammingClean(codeword: Int, nibble: Int, cr: Int): Boolean {
        val diff = Integer.bitCount(codeword xor hammingEncode(nibble, cr))
        return when (cr) {
            1, 2 -> diff == 0
            4 -> diff <= 1
            else -> true
        }
    }

    /**
     * LoRa's payload CRC is XORed with the last two payload bytes, so an error in one of those bytes and the same
     * error in the CRC cancel out: the CRC cannot vouch for them. A frame passes only if the code did not see errors in
     * both a nibble of those bytes and the matching CRC nibble, the pattern such a forgery leaves. [dirty] flags the
     * nibbles (payload then CRC, low nibble first) where the code saw an error it did not fix.
     */
    fun crcTailTrusted(dirty: BooleanArray, payloadLen: Int): Boolean {
        val c = 2 * payloadLen
        if (payloadLen < 2) return true
        for (k in 0 until 4) {
            // p[n-1] pairs with the CRC's low byte (nibbles c, c+1), p[n-2] with its high byte (c+2, c+3).
            val data = if (k < 2) c - 2 + k else c - 4 + (k - 2)
            if (dirty[data] && dirty[c + k]) return false
        }
        return true
    }

    data class Header(val payloadLen: Int, val cr: Int, val hasCrc: Boolean)

    /** Explicit header from its 5 nibbles; null when the checksum does not match. */
    fun header(n: IntArray): Header? {
        fun b(x: Int, bit: Int) = (x shr bit) and 1
        val c4 = b(n[0], 3) xor b(n[0], 2) xor b(n[0], 1) xor b(n[0], 0)
        val c3 = b(n[0], 3) xor b(n[1], 3) xor b(n[1], 2) xor b(n[1], 1) xor b(n[2], 0)
        val c2 = b(n[0], 2) xor b(n[1], 3) xor b(n[1], 0) xor b(n[2], 3) xor b(n[2], 1)
        val c1 = b(n[0], 1) xor b(n[1], 2) xor b(n[1], 0) xor b(n[2], 2) xor b(n[2], 1) xor b(n[2], 0)
        val c0 = b(n[0], 0) xor b(n[1], 1) xor b(n[2], 3) xor b(n[2], 2) xor b(n[2], 1) xor b(n[2], 0)
        val expected = (c4 shl 4) or (c3 shl 3) or (c2 shl 2) or (c1 shl 1) or c0
        val got = ((n[3] and 1) shl 4) or n[4]
        val len = (n[0] shl 4) or n[1]
        val cr = n[2] shr 1
        if (got != expected || len == 0 || cr !in 1..4) return null
        return Header(len, cr, n[2] and 1 == 1)
    }

    /** CRC-16/CCITT (poly 0x1021, init 0) as LoRa computes it over all bytes but the last two. */
    fun crc16(data: ByteArray, len: Int): Int {
        var crc = 0
        for (i in 0 until len) {
            var b = data[i].toInt() and 0xFF
            repeat(8) {
                crc = if (((crc and 0x8000) shr 8) xor (b and 0x80) != 0) (crc shl 1) xor 0x1021 else crc shl 1
                crc = crc and 0xFFFF
                b = b shl 1
            }
        }
        return crc
    }

    /** LoRa payload CRC: CRC16 of payload[0 .. len-2) XOR the last two payload bytes. */
    fun payloadCrc(payload: ByteArray): Int {
        val n = payload.size
        if (n < 2) return 0
        return crc16(payload, n - 2) xor (payload[n - 1].toInt() and 0xFF) xor ((payload[n - 2].toInt() and 0xFF) shl 8)
    }

    /**
     * Number of payload symbols after the 8 header symbols. With the low-data-rate optimisation ([ldro]) every
     * block carries sf − 2 codewords, like the header block.
     */
    fun payloadSymbols(sf: Int, payloadLen: Int, cr: Int, hasCrc: Boolean, ldro: Boolean = false): Int {
        val nibbles = 5 + 2 * payloadLen + (if (hasCrc) 4 else 0)
        val rest = nibbles - (sf - 2)
        val rows = if (ldro) sf - 2 else sf
        return if (rest <= 0) 0 else ((rest + rows - 1) / rows) * (cr + 4)
    }

    /** Semtech chips switch the low-data-rate optimisation on when a symbol lasts 16 ms or more. */
    fun lowDataRate(sf: Int, bandwidthHz: Double): Boolean = (1 shl sf) / bandwidthHz >= 0.016

    /** The explicit header read from the first 8 symbols (FFT bins), with the payload nibbles that share its block. */
    fun readHeader(bins: List<Int>, sf: Int): Pair<Header, List<Int>>? {
        if (bins.size < 8) return null
        val vals = IntArray(8) { binToValue(bins[it], sf, reduced = true) }
        val nib = deinterleave(vals, sf - 2, 8).map { hammingDecode(it, 4) }
        val h = header(nib.take(5).toIntArray()) ?: return null
        return h to nib.drop(5)
    }

    class Decoded(val header: Header, val payload: ByteArray, val crcOk: Boolean)

    /** A whole frame from its symbols (FFT bins relative to the preamble); null when the header does not check out. */
    fun decode(bins: List<Int>, sf: Int, ldro: Boolean): Decoded? {
        val (h, first) = readHeader(bins, sf) ?: return null
        return decode(bins, sf, ldro, h, first)
    }

    /**
     * A whole frame from its symbols, its header [h] and the other nibbles of the header block ([first]) already read,
     * by hard or soft decisions: only the payload blocks (symbols from 8 on) are decoded from [bins].
     */
    fun decode(bins: List<Int>, sf: Int, ldro: Boolean, h: Header, first: List<Int>): Decoded? {
        val nibbles = ArrayList(first)
        // The header block's own nibbles are CR 4/8 and passed the header checksum; only payload blocks are judged.
        val dirty = ArrayList<Boolean>()
        repeat(first.size) { dirty += false }
        val block = h.cr + 4
        val rows = if (ldro) sf - 2 else sf
        var i = 8
        while (i + block <= bins.size) {
            val vals = IntArray(block) { binToValue(bins[i + it], sf, reduced = ldro) }
            deinterleave(vals, rows, block).forEach { cw ->
                val x = hammingDecode(cw, h.cr)
                nibbles += x
                dirty += !hammingClean(cw, x, h.cr)
            }
            i += block
        }
        return assemble(h, nibbles, dirty.toBooleanArray())
    }

    /** Payload and CRC check from the frame's nibbles (after the header's 5), with [dirty] as [crcTailTrusted] reads it. */
    private fun assemble(h: Header, nibbles: List<Int>, dirty: BooleanArray): Decoded? {
        val len = h.payloadLen
        if (nibbles.size < 2 * len + (if (h.hasCrc) 4 else 0)) return null
        val payload = ByteArray(len) { k ->
            val w = whitening[k]
            val lo = nibbles[2 * k] xor (w and 0x0F)
            val hi = nibbles[2 * k + 1] xor (w shr 4)
            ((hi shl 4) or lo).toByte()
        }
        val crcOk = if (h.hasCrc) {
            val got = nibbles[2 * len] or (nibbles[2 * len + 1] shl 4) or (nibbles[2 * len + 2] shl 8) or (nibbles[2 * len + 3] shl 12)
            got == payloadCrc(payload) && crcTailTrusted(dirty, len)
        } else true
        return Decoded(h, payload, crcOk)
    }

    // ---- soft decisions -------------------------------------------------------------------------------------

    /** For each FFT bin, the sfApp-bit label it carries (the value [binToValue] gives, before deinterleaving). */
    fun labels(sf: Int, reduced: Boolean): IntArray = IntArray(1 shl sf) { binToValue(it, sf, reduced) }

    /**
     * Soft information of one symbol from its dechirped spectrum [power] (|Y|² per bin), as max-log needs it: for each
     * of the [bits] label bits (MSB first), the largest magnitude among bins whose label has that bit at 1, then at 0,
     * then the peak magnitude, all over the noise rms ([noise] is the mean power of a bin without signal).
     * Layout: [0, bits) ones, [bits, 2·bits) zeros, [2·bits] peak.
     */
    fun softSymbol(power: FloatArray, label: IntArray, bits: Int, noise: Double): FloatArray {
        val one = FloatArray(bits)
        val zero = FloatArray(bits)
        var peak = 0f
        for (k in label.indices) {
            val p = power[k]
            if (p > peak) peak = p
            val lab = label[k]
            for (j in 0 until bits) {
                if ((lab shr (bits - 1 - j)) and 1 == 1) { if (p > one[j]) one[j] = p } else if (p > zero[j]) zero[j] = p
            }
        }
        val g = 1 / kotlin.math.sqrt(noise.coerceAtLeast(1e-30))
        val out = FloatArray(2 * bits + 1)
        for (j in 0 until bits) {
            out[j] = (kotlin.math.sqrt(one[j].toDouble()) * g).toFloat()
            out[bits + j] = (kotlin.math.sqrt(zero[j].toDouble()) * g).toFloat()
        }
        out[2 * bits] = (kotlin.math.sqrt(peak.toDouble()) * g).toFloat()
        return out
    }

    /** ln I₀(x), the log-likelihood of a non-coherent tone (series below 3, the asymptotic form above). */
    internal fun lnI0(x: Double): Double {
        if (x < 3.0) {
            val q = x * x / 4
            var term = 1.0
            var sum = 1.0
            for (k in 1..12) { term *= q / (k.toDouble() * k); sum += term }
            return kotlin.math.ln(sum)
        }
        return x - 0.5 * kotlin.math.ln(2 * Math.PI * x) + kotlin.math.ln(1 + 1 / (8 * x) + 9 / (128 * x * x))
    }

    /** The signal's amplitude over the noise rms, median over the frame's symbols (the peak's power less the noise). */
    private fun amplitude(soft: List<FloatArray>): Double {
        val a = DoubleArray(soft.size) { val pk = soft[it].last().toDouble(); kotlin.math.sqrt((pk * pk - 1).coerceAtLeast(0.0)) }
        a.sort()
        return if (a.isEmpty()) 0.0 else a[a.size / 2]
    }

    /** Log-likelihood ratios (positive: 1) of the label bits of [s], a signal of amplitude [amp] over the noise. */
    private fun llrs(s: FloatArray, amp: Double): DoubleArray {
        val bits = (s.size - 1) / 2
        return DoubleArray(bits) { lnI0(2 * amp * s[it]) - lnI0(2 * amp * s[bits + it]) }
    }

    /**
     * One interleaving block decoded by maximum likelihood: each codeword is the one of the 16 that agrees best with
     * the bit reliabilities. Returns (nibble, whether the choice overrode a hard decision) per row.
     */
    private fun softBlock(llr: List<DoubleArray>, sfApp: Int, cr: Int, out: MutableList<Int>, dirty: MutableList<Boolean>) {
        val cwLen = cr + 4
        val l = DoubleArray(cwLen)
        for (r in 0 until sfApp) {
            for (i in 0 until cwLen) l[i] = llr[i][Math.floorMod(i - r - 1, sfApp)]
            var best = 0
            var bestScore = Double.NEGATIVE_INFINITY
            var bestCw = 0
            for (x in 0 until 16) {
                val cw = hammingEncode(x, cr)
                var sc = 0.0
                for (i in 0 until cwLen) sc += if ((cw shr (cwLen - 1 - i)) and 1 == 1) l[i] else -l[i]
                if (sc > bestScore) { bestScore = sc; best = x; bestCw = cw }
            }
            var hard = 0
            for (i in 0 until cwLen) if (l[i] > 0) hard = hard or (1 shl (cwLen - 1 - i))
            out += best
            dirty += hard != bestCw
        }
    }

    /** The explicit header from the soft information of its 8 symbols (reduced labels), with its block's other nibbles. */
    fun readHeaderSoft(soft: List<FloatArray>, sf: Int): Pair<Header, List<Int>>? {
        if (soft.size < 8) return null
        val amp = amplitude(soft.subList(0, 8))
        val nib = ArrayList<Int>()
        softBlock(List(8) { llrs(soft[it], amp) }, sf - 2, 4, nib, ArrayList())
        val h = header(nib.take(5).toIntArray()) ?: return null
        return h to nib.drop(5)
    }

    /**
     * The frame decoded from soft decisions, its header [h] already known: [soft] holds one entry per symbol (header
     * symbols with reduced labels, payload symbols with reduced labels only under [ldro]), as [softSymbol] gives them.
     */
    fun decodeSoft(h: Header, soft: List<FloatArray>, sf: Int, ldro: Boolean): Decoded? {
        if (soft.size < 8) return null
        val amp = amplitude(soft)
        val nibbles = ArrayList<Int>()
        val dirty = ArrayList<Boolean>()
        val headNib = ArrayList<Int>()
        val headDirty = ArrayList<Boolean>()
        softBlock(List(8) { llrs(soft[it], amp) }, sf - 2, 4, headNib, headDirty)
        nibbles += headNib.drop(5); dirty += headDirty.drop(5)
        val block = h.cr + 4
        val rows = if (ldro) sf - 2 else sf
        var i = 8
        while (i + block <= soft.size) {
            softBlock(List(block) { llrs(soft[i + it], amp) }, rows, h.cr, nibbles, dirty)
            i += block
        }
        return assemble(h, nibbles, dirty.toBooleanArray())
    }
}
