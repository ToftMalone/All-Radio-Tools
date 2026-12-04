package com.allnetworktools.data.osnma

import java.math.BigInteger
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.PublicKey
import java.security.Signature
import java.security.spec.ECFieldFp
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/** A Galileo OSNMA public key: its id, its type (1 = ECDSA P-256, 3 = ECDSA P-521) and its compressed point. */
class OsnmaPublicKey(val id: Int, val type: Int, val point: ByteArray) {
    /** The Merkle tree leaf: NPKT (4 bits), NPKID (4 bits), then the key. */
    val leaf: ByteArray get() = byteArrayOf(((type shl 4) or id).toByte()) + point
}

/**
 * What the receiver trusts before hearing a single satellite: the root of the Merkle tree of the Galileo public keys,
 * and keys known in advance with their path up to it. A key is only used once its path leads to the root; later keys
 * come over the air (DSM-PKR) and are checked against the same root.
 */
class TrustAnchors(val merkleRoot: ByteArray, keys: List<Pair<OsnmaPublicKey, Pair<Int, List<ByteArray>>>>) {
    /** The keys whose path (leaf index, intermediate nodes) leads to the root. */
    val keys: List<OsnmaPublicKey> = keys.filter { (k, path) -> OsnmaCrypto.merkleRoot(k.leaf, path.first, path.second).contentEquals(merkleRoot) }.map { it.first }

    companion object {
        private fun hex(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

        /**
         * The public Galileo OSNMA trust anchors, as the European GNSS Service Centre publishes them: the Merkle root and
         * the keys PKID 1 (leaf 0) and PKID 2 (leaf 1, in use since 10 December 2025).
         */
        val Galileo: TrustAnchors by lazy {
            val pk1 = OsnmaPublicKey(1, 1, hex("0397EB43789AA0F6D052A638468ECF5278E6F6DF8465ECB8D8B84B8C7A3501F73B"))
            val pk2 = OsnmaPublicKey(2, 1, hex("02219204B5CA6C46B623EEED6CDD2CDDB1F7D6A7532767E5B8DA0DE1EBD695FC99"))
            val upper = listOf(
                hex("6AAFDE28017BF0744D42819CE40E3A0CDA1ECA3F7A4EA67E134E7AA714C1E843"),
                hex("DE73D209E4C5BCDC34CD117F2FE40FD08B110009997AD2B3291D3A2CF29943F9"),
                hex("84DE3669E6DA551292979E5B8D045787FA967C57CC23638A30237614EDD9171A"),
            )
            TrustAnchors(
                hex("832E15EDE55655EAC6E399A539477B7C034CCE24C3C93FFC904ACD9BF842F04E"),
                listOf(
                    pk1 to (0 to listOf(OsnmaCrypto.sha256(pk2.leaf)) + upper),
                    pk2 to (1 to listOf(OsnmaCrypto.sha256(pk1.leaf)) + upper),
                ),
            )
        }
    }
}

object OsnmaCrypto {
    fun sha256(data: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(data)

    /** The TESLA chain's hash: 0 = SHA-256, 1 = SHA3-224, 2 = SHA3-256; null when unknown or not available here. */
    fun hash(hf: Int, data: ByteArray): ByteArray? = when (hf) {
        0 -> sha256(data)
        1 -> runCatching { MessageDigest.getInstance("SHA3-224").digest(data) }.getOrNull()
        2 -> runCatching { MessageDigest.getInstance("SHA3-256").digest(data) }.getOrNull()
        else -> null
    }

    /** The tags' MAC: 0 = HMAC-SHA-256, 1 = CMAC-AES. */
    fun mac(mf: Int, key: ByteArray, message: ByteArray): ByteArray? = when (mf) {
        0 -> Mac.getInstance("HmacSHA256").run { init(SecretKeySpec(key, "HmacSHA256")); doFinal(message) }
        1 -> runCatching { cmacAes(key, message) }.getOrNull()
        else -> null
    }

    /** CMAC with AES (RFC 4493): a CBC-MAC with a zero IV whose last block is masked with a subkey. */
    fun cmacAes(key: ByteArray, message: ByteArray): ByteArray {
        fun cbc(data: ByteArray): ByteArray = Cipher.getInstance("AES/CBC/NoPadding").run {
            init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(ByteArray(16)))
            doFinal(data)
        }
        val k1 = double(cbc(ByteArray(16)))
        val k2 = double(k1)
        val n = if (message.isEmpty()) 1 else (message.size + 15) / 16
        val whole = message.isNotEmpty() && message.size % 16 == 0
        val start = (n - 1) * 16
        val last = ByteArray(16) { i ->
            val b = when {
                start + i < message.size -> message[start + i].toInt()
                start + i == message.size -> 0x80
                else -> 0
            }
            (b xor (if (whole) k1 else k2)[i].toInt()).toByte()
        }
        val blocks = message.copyOf(start) + last
        return cbc(blocks).copyOfRange(blocks.size - 16, blocks.size)
    }

    private fun double(b: ByteArray): ByteArray {
        val out = ByteArray(16)
        var carry = 0
        for (i in 15 downTo 0) {
            val v = b[i].toInt() and 0xFF
            out[i] = ((v shl 1) or carry).toByte()
            carry = v ushr 7
        }
        if (b[0].toInt() and 0x80 != 0) out[15] = (out[15].toInt() xor 0x87).toByte()
        return out
    }

    /** Climbs the Merkle tree from a leaf: at each level the node is hashed after its sibling when its index is odd. */
    fun merkleRoot(leaf: ByteArray, index: Int, siblings: List<ByteArray>): ByteArray {
        var node = sha256(leaf)
        var i = index
        siblings.forEach { s ->
            node = if (i % 2 == 0) sha256(node + s) else sha256(s + node)
            i /= 2
        }
        return node
    }

    /** Checks an ECDSA signature given as r ‖ s with a compressed (or uncompressed) public key. */
    fun ecdsaVerify(keyType: Int, point: ByteArray, message: ByteArray, rs: ByteArray): Boolean = runCatching {
        val (curve, algorithm) = when (keyType) {
            1 -> "secp256r1" to "SHA256withECDSA"
            3 -> "secp521r1" to "SHA512withECDSA"
            else -> return false
        }
        val key = publicKey(curve, point) ?: return false
        Signature.getInstance(algorithm).run {
            initVerify(key)
            update(message)
            verify(der(rs))
        }
    }.getOrDefault(false)

    private fun curveSpec(curve: String): ECParameterSpec =
        AlgorithmParameters.getInstance("EC").run { init(ECGenParameterSpec(curve)); getParameterSpec(ECParameterSpec::class.java) }

    fun publicKey(curve: String, point: ByteArray): PublicKey? {
        val spec = curveSpec(curve)
        val p = (spec.curve.field as ECFieldFp).p
        val len = (p.bitLength() + 7) / 8
        val w = when {
            point.size == len + 1 && (point[0].toInt() == 2 || point[0].toInt() == 3) -> {
                // y² = x³ + ax + b; p ≡ 3 (mod 4) on both curves, so a square root is a power.
                val x = BigInteger(1, point.copyOfRange(1, len + 1))
                val rhs = x.pow(3).add(spec.curve.a.multiply(x)).add(spec.curve.b).mod(p)
                var y = rhs.modPow(p.add(BigInteger.ONE).shiftRight(2), p)
                if (y.multiply(y).mod(p) != rhs) return null
                if (y.testBit(0) != (point[0].toInt() == 3)) y = p.subtract(y)
                ECPoint(x, y)
            }
            point.size == 2 * len + 1 && point[0].toInt() == 4 ->
                ECPoint(BigInteger(1, point.copyOfRange(1, len + 1)), BigInteger(1, point.copyOfRange(len + 1, 2 * len + 1)))
            else -> return null
        }
        return KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(w, spec))
    }

    /** r ‖ s as the DER sequence Java expects. */
    fun der(rs: ByteArray): ByteArray {
        val half = rs.size / 2
        fun integer(b: ByteArray): ByteArray {
            val v = BigInteger(1, b).toByteArray()
            return byteArrayOf(0x02) + length(v.size) + v
        }
        val body = integer(rs.copyOfRange(0, half)) + integer(rs.copyOfRange(half, rs.size))
        return byteArrayOf(0x30) + length(body.size) + body
    }

    private fun length(n: Int): ByteArray = when {
        n < 128 -> byteArrayOf(n.toByte())
        n < 256 -> byteArrayOf(0x81.toByte(), n.toByte())
        else -> byteArrayOf(0x82.toByte(), (n shr 8).toByte(), n.toByte())
    }
}
