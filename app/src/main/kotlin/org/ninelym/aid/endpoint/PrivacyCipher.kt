package org.ninelym.aid.endpoint

import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** AES-GCM output: the nonce and the ciphertext (with its 128-bit tag appended). */
class SealedData(val iv: ByteArray, val ciphertext: ByteArray)

/**
 * Authenticated encryption with one persistent key, used by [PrivacyEndpoint]. Data encrypted
 * by one run of the app can be decrypted by later runs.
 */
interface PrivacyCipher {
    /** Identifier of the key; returned with every ciphertext and required to decrypt it. */
    val keyId: String

    /** Encrypt [plaintext] with a fresh nonce. */
    fun encrypt(plaintext: ByteArray): SealedData

    /** Decrypt and authenticate [sealed]; throws when it was not produced with this key or was altered. */
    fun decrypt(sealed: SealedData): ByteArray
}

/**
 * [PrivacyCipher] whose AES-256 key is generated inside, and never leaves, the Android Keystore
 * (`AndroidKeyStore` provider), under [alias]. The key survives app restarts and is removed with
 * the app's data. Fails with the provider's exception where no Android Keystore exists.
 */
class AndroidKeyStoreCipher(private val alias: String = "togai_aid_privacy") : PrivacyCipher {

    override val keyId: String get() = alias

    private fun key(): SecretKey {
        val keyStore = KeyStore.getInstance(PROVIDER).apply { load(null) }
        (keyStore.getKey(alias, null) as? SecretKey)?.let { return it }
        val spec = android.security.keystore.KeyGenParameterSpec.Builder(
            alias,
            android.security.keystore.KeyProperties.PURPOSE_ENCRYPT or android.security.keystore.KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(android.security.keystore.KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(android.security.keystore.KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        return KeyGenerator.getInstance(android.security.keystore.KeyProperties.KEY_ALGORITHM_AES, PROVIDER)
            .apply { init(spec) }
            .generateKey()
    }

    override fun encrypt(plaintext: ByteArray): SealedData {
        val cipher = Cipher.getInstance(TRANSFORMATION).apply { init(Cipher.ENCRYPT_MODE, key()) }
        return SealedData(cipher.iv, cipher.doFinal(plaintext))
    }

    override fun decrypt(sealed: SealedData): ByteArray =
        Cipher.getInstance(TRANSFORMATION)
            .apply { init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, sealed.iv)) }
            .doFinal(sealed.ciphertext)

    private companion object {
        const val PROVIDER = "AndroidKeyStore"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
    }
}
