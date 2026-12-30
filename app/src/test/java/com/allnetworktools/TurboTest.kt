package com.allnetworktools

import com.allnetworktools.data.sdr.LteGold
import com.allnetworktools.data.sdr.TurboK1408
import java.util.Random
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The turbo code of LTE for blocks of 1408 bits, against a coder written from 3GPP TS 36.212. */
class TurboTest {
    private val k = 1408

    /** One constituent coder: parity bits, then the three tail steps as (bit, parity) pairs. */
    private fun rsc(bits: IntArray): Pair<IntArray, IntArray> {
        var s1 = 0; var s2 = 0; var s3 = 0
        val z = IntArray(bits.size)
        for (i in bits.indices) { val a = bits[i] xor s2 xor s3; z[i] = a xor s1 xor s3; s3 = s2; s2 = s1; s1 = a }
        val tail = IntArray(6)
        for (i in 0..2) { tail[2 * i] = s2 xor s3; tail[2 * i + 1] = s1 xor s3; s3 = s2; s2 = s1; s1 = 0 }
        return z to tail
    }

    private fun encode(bytes: ByteArray, count: Int): IntArray {
        val c = IntArray(k) { (bytes[it / 8].toInt() shr (7 - it % 8)) and 1 }
        val (z, t) = rsc(c)
        val (y, u) = rsc(IntArray(k) { c[((43L * it + 88L * it * it) % k).toInt()] })
        val d0 = c + intArrayOf(t[0], t[3], u[0], u[3])
        val d1 = z + intArrayOf(t[1], t[4], u[1], u[4])
        val d2 = y + intArrayOf(t[2], t[5], u[2], u[5])
        // Sub-block interleaver: written by rows of 32 after the padding, read by columns, the third stream one further.
        val p = intArrayOf(0, 16, 8, 24, 4, 20, 12, 28, 2, 18, 10, 26, 6, 22, 14, 30, 1, 17, 9, 25, 5, 21, 13, 29, 3, 19, 11, 27, 7, 23, 15, 31)
        val rows = 45
        val pad = rows * 32 - (k + 4)
        fun cell(d: IntArray, i: Int) = if (i < pad) null else d[i - pad]
        val v0 = (0 until rows * 32).map { cell(d0, p[it / rows] + 32 * (it % rows)) }
        val v1 = (0 until rows * 32).map { cell(d1, p[it / rows] + 32 * (it % rows)) }
        val v2 = (0 until rows * 32).map { cell(d2, (p[it / rows] + 32 * (it % rows) + 1) % (rows * 32)) }
        val w = v0 + v1.indices.flatMap { listOf(v1[it], v2[it]) }
        val out = ArrayList<Int>()
        var j = 2 * rows
        while (out.size < count) { w[j % w.size]?.let { out += it }; j++ }
        return out.toIntArray()
    }

    private fun block(seed: Long): ByteArray {
        val b = ByteArray(173).also { Random(seed).nextBytes(it) }
        val crc = TurboK1408.crc24a(b)
        return b + byteArrayOf((crc shr 16).toByte(), (crc shr 8).toByte(), crc.toByte())
    }

    @Test fun decodesUnderTheNoise() {
        var good = 0
        for (seed in 1L..20L) {
            val b = block(seed)
            val rnd = Random(seed)
            // 1 dB under the noise per bit received, at rate 1408 in 7200.
            val soft = encode(b, 7200).map { ((1 - 2 * it) + rnd.nextGaussian() * 1.3).toFloat() }.toFloatArray()
            if (TurboK1408.decode(soft)?.contentEquals(b.copyOf(173)) == true) good++
        }
        assertEquals(20, good)
        assertNull(TurboK1408.decode(FloatArray(7200) { Random(it.toLong()).nextGaussian().toFloat() }))
    }

    @Test fun crcAndScrambler() {
        // CRC-24/LTE-A of "123456789", the check value of its catalogue entry.
        assertEquals(0xCDE703, TurboK1408.crc24a("123456789".toByteArray()))
        // Straight from the two recurrences of TS 36.211.
        val init = 0x12345678
        val a = IntArray(1700); val b = IntArray(1700)
        a[0] = 1
        for (i in 0 until 31) b[i] = (init shr i) and 1
        for (i in 0 until 1700 - 31) { a[i + 31] = a[i + 3] xor a[i]; b[i + 31] = b[i + 3] xor b[i + 2] xor b[i + 1] xor b[i] }
        assertArrayEquals(BooleanArray(100) { a[1600 + it] xor b[1600 + it] == 1 }, LteGold.sequence(init, 100))
    }
}
