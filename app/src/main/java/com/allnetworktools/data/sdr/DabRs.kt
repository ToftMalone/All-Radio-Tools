package com.allnetworktools.data.sdr

/**
 * The Reed-Solomon code of DAB+ superframes (TS 102 563 §6): RS(120, 110), shortened from RS(255, 245) over GF(2^8)
 * with x^8+x^4+x^3+x^2+1, roots α^0 to α^9. A codeword is 110 data bytes then 10 check bytes; up to 5 wrong bytes
 * are put right.
 */
object DabRs {
    const val N = 120
    const val K = 110
    private const val ROOTS = N - K

    private val exp = IntArray(512)
    private val log = IntArray(256)

    init {
        var x = 1
        for (i in 0 until 255) {
            exp[i] = x; log[x] = i
            x = x shl 1
            if (x and 0x100 != 0) x = x xor 0x11D
        }
        for (i in 255 until 512) exp[i] = exp[i - 255]
    }

    private fun mul(a: Int, b: Int) = if (a == 0 || b == 0) 0 else exp[log[a] + log[b]]
    private fun div(a: Int, b: Int) = if (a == 0) 0 else exp[(log[a] - log[b] + 255) % 255]

    /** g(x) = (x − α^0)…(x − α^9), highest degree first. */
    private val gen: IntArray = run {
        var g = intArrayOf(1)
        for (j in 0 until ROOTS) {
            val r = exp[j]
            val n = IntArray(g.size + 1)
            for (i in g.indices) { n[i] = n[i] xor g[i]; n[i + 1] = n[i + 1] xor mul(g[i], r) }
            g = n
        }
        g
    }

    /** The 10 check bytes of [data] (110 bytes from [off]). */
    fun encode(data: ByteArray, off: Int = 0): ByteArray {
        val rem = IntArray(ROOTS)
        for (i in 0 until K) {
            val fb = (data[off + i].toInt() and 0xFF) xor rem[0]
            for (j in 0 until ROOTS - 1) rem[j] = rem[j + 1] xor mul(fb, gen[j + 1])
            rem[ROOTS - 1] = mul(fb, gen[ROOTS])
        }
        return ByteArray(ROOTS) { rem[it].toByte() }
    }

    /**
     * Corrects the 120-byte codeword [cw] in place. Returns how many bytes were changed, or -1 when there are too many
     * errors to correct (the bytes are then left as they were).
     */
    fun decode(cw: IntArray): Int {
        val synd = IntArray(ROOTS)
        var any = 0
        for (j in 0 until ROOTS) {
            var s = 0
            val a = exp[j]
            for (i in 0 until N) s = mul(s, a) xor cw[i]
            synd[j] = s
            any = any or s
        }
        if (any == 0) return 0
        // Berlekamp-Massey: the error locator Λ(x), lowest degree first.
        val lambda = IntArray(ROOTS + 1).also { it[0] = 1 }
        var b = IntArray(ROOTS + 1).also { it[0] = 1 }
        var l = 0
        var m = 1
        var bb = 1
        for (n in 0 until ROOTS) {
            var d = synd[n]
            for (i in 1..l) d = d xor mul(lambda[i], synd[n - i])
            if (d == 0) { m++; continue }
            val t = lambda.copyOf()
            val coef = div(d, bb)
            for (i in 0..ROOTS - m) lambda[i + m] = lambda[i + m] xor mul(coef, b[i])
            if (2 * l <= n) { l = n + 1 - l; b = t; bb = d; m = 1 } else m++
        }
        if (l == 0 || l > ROOTS / 2) return -1
        // Ω(x) = S(x)Λ(x) mod x^10.
        val omega = IntArray(ROOTS)
        for (i in 0 until ROOTS) { var v = 0; for (j in 0..minOf(i, l)) v = v xor mul(lambda[j], synd[i - j]); omega[i] = v }
        // Chien search over the 120 positions: byte i has degree 119 − i, locator X = α^(119−i).
        val pos = IntArray(l)
        val value = IntArray(l)
        var found = 0
        for (i in 0 until N) {
            val deg = N - 1 - i
            val xInv = exp[(255 - deg) % 255]
            var v = 0
            for (j in l downTo 0) v = mul(v, xInv) xor lambda[j]
            if (v != 0) continue
            if (found == l) return -1
            // Forney with the first root α^0: e = X · Ω(X⁻¹) / Λ'(X⁻¹).
            var om = 0
            for (j in ROOTS - 1 downTo 0) om = mul(om, xInv) xor omega[j]
            var dl = 0
            var j = 1
            while (j <= l) { dl = dl xor mul(lambda[j], if (j == 1) 1 else exp[(log[xInv] * (j - 1)) % 255]); j += 2 }
            if (dl == 0) return -1
            pos[found] = i
            value[found] = mul(exp[deg % 255], div(om, dl))
            found++
        }
        if (found != l) return -1
        for (k in 0 until found) cw[pos[k]] = cw[pos[k]] xor value[k]
        return found
    }
}
