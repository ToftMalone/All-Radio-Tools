package com.allnetworktools.util

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Secrets kept by the app (the WiGLE API token): sealed with AES-GCM under a key that the Android Keystore holds and
 * never lets out, so the stored text is useless copied off the phone, even from a rooted one. A value stored before
 * (plain) is read as it is, and sealed again by its owner.
 */
object Secrets {
    /** What seals and opens: the Keystore on a phone, something else in tests. */
    interface Box {
        fun seal(plain: ByteArray): ByteArray
        fun open(sealed: ByteArray): ByteArray
    }

    @Volatile var box: Box = KeystoreBox

    private const val PREFIX = "ks1:"

    fun isSealed(stored: String) = stored.startsWith(PREFIX)

    /** The form to store. Should the Keystore fail (it is on every phone), the plain text, so the app still works. */
    fun seal(plain: String): String {
        if (plain.isEmpty()) return ""
        return runCatching { PREFIX + Base64.encodeToString(box.seal(plain.toByteArray()), Base64.NO_WRAP) }
            .getOrElse { DebugLog.w("Secrets", "Keystore unavailable, kept as it was: ${it.javaClass.simpleName}"); plain }
    }

    /** The secret from what was stored: plain text as it is, a sealed one opened, "" when it cannot be (key gone). */
    fun open(stored: String): String {
        if (!isSealed(stored)) return stored
        return runCatching { String(box.open(Base64.decode(stored.removePrefix(PREFIX), Base64.NO_WRAP))) }
            .getOrElse { DebugLog.w("Secrets", "A sealed secret could not be opened: ${it.javaClass.simpleName}"); "" }
    }

    /** AES-256-GCM: a fresh 12-byte IV in front of the ciphertext and its tag. */
    open class Gcm(private val key: () -> SecretKey) : Box {
        override fun seal(plain: ByteArray): ByteArray {
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.ENCRYPT_MODE, key())
            return c.iv + c.doFinal(plain)
        }

        override fun open(sealed: ByteArray): ByteArray {
            require(sealed.size > 12 + 16)
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, sealed, 0, 12))
            return c.doFinal(sealed, 12, sealed.size - 12)
        }
    }

    private object KeystoreBox : Gcm({ keystoreKey() })

    private const val ALIAS = "all_radio_tools_secrets"

    @Synchronized private fun keystoreKey(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return gen.generateKey()
    }
}
