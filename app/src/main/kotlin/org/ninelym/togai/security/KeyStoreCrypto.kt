package org.ninelym.togai.security

import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.File
import java.security.KeyStore
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Source of the AES keys [KeyStoreCrypto] encrypts with. On a device this is the Android Keystore
 * ([AndroidKeyStoreKeys]): key material never leaves secure hardware/the keystore daemon and
 * survives app restarts. Tests use [InMemoryJcaKeys], a plain JCA implementation.
 */
interface SecretKeyProvider {
    /**
     * The AES-256 key stored under [alias], created on first use. With [requireUserAuthentication]
     * the key can only be used by a cipher that the user has unlocked with a biometric prompt
     * (`setUserAuthenticationRequired(true)`); the flag only applies when the key is created.
     */
    fun getOrCreateKey(alias: String, requireUserAuthentication: Boolean = false): SecretKey

    /** Whether a key exists under [alias]. */
    fun hasKey(alias: String): Boolean

    /** Deletes the key under [alias]; everything encrypted with it becomes unreadable. */
    fun deleteKey(alias: String)
}

/** Keys held by the Android Keystore (`AndroidKeyStore` provider), AES-256-GCM, no padding. */
class AndroidKeyStoreKeys : SecretKeyProvider {
    private val keyStore: KeyStore = KeyStore.getInstance(PROVIDER).apply { load(null) }

    @Synchronized
    override fun getOrCreateKey(alias: String, requireUserAuthentication: Boolean): SecretKey {
        (keyStore.getKey(alias, null) as? SecretKey)?.let { return it }
        val spec = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .apply {
                if (requireUserAuthentication) {
                    setUserAuthenticationRequired(true)
                    // Every use needs a fresh biometric authentication bound to the cipher
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        setUserAuthenticationParameters(0, KeyProperties.AUTH_BIOMETRIC_STRONG)
                    }
                    // A new enrolment invalidates the key, so a newly added fingerprint can't unlock old data
                    setInvalidatedByBiometricEnrollment(true)
                }
            }
            .build()
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER).run {
            init(spec)
            generateKey()
        }
    }

    override fun hasKey(alias: String): Boolean = keyStore.containsAlias(alias)

    override fun deleteKey(alias: String) {
        if (keyStore.containsAlias(alias)) keyStore.deleteEntry(alias)
    }

    companion object {
        /** JCA provider name of the Android Keystore. */
        const val PROVIDER = "AndroidKeyStore"

        /** Whether the Android Keystore provider exists in this runtime (false on a host JVM / Robolectric). */
        fun isAvailable(): Boolean = try {
            KeyStore.getInstance(PROVIDER).load(null)
            true
        } catch (e: Exception) {
            false
        }
    }
}

/**
 * JCA AES keys kept in memory, for tests and host-JVM use. Keys live as long as this object, so
 * sharing one instance between two services simulates an app restart with the same keystore.
 * [requireUserAuthentication] is recorded but not enforced (there is no secure hardware).
 */
class InMemoryJcaKeys : SecretKeyProvider {
    private val keys = ConcurrentHashMap<String, SecretKey>()

    /** Aliases created with `requireUserAuthentication = true`. */
    val userAuthenticationAliases: MutableSet<String> = ConcurrentHashMap.newKeySet()

    override fun getOrCreateKey(alias: String, requireUserAuthentication: Boolean): SecretKey =
        keys.getOrPut(alias) {
            if (requireUserAuthentication) userAuthenticationAliases += alias
            KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        }

    override fun hasKey(alias: String): Boolean = keys.containsKey(alias)

    override fun deleteKey(alias: String) {
        keys.remove(alias)
        userAuthenticationAliases -= alias
    }
}

/**
 * AES-256-GCM encryption with keys from a [SecretKeyProvider] (the Android Keystore on a device).
 *
 * Every sealed blob is `iv (12 bytes) || ciphertext+tag`. Blobs are bound to their key alias:
 * deleting the alias makes them unreadable, which is how stores are wiped.
 */
class KeyStoreCrypto(
    /** Where the keys live. */
    val keys: SecretKeyProvider
) {
    /** Encrypts [plain] with the key under [alias] (created on first use). */
    fun encrypt(alias: String, plain: ByteArray, associatedData: ByteArray? = null): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, keys.getOrCreateKey(alias))
        associatedData?.let { cipher.updateAAD(it) }
        return cipher.iv + cipher.doFinal(plain)
    }

    /** Decrypts a blob made by [encrypt] with the same [alias]; throws if it was tampered with. */
    fun decrypt(alias: String, sealed: ByteArray, associatedData: ByteArray? = null): ByteArray {
        require(sealed.size > IV_BYTES) { "Encrypted data is truncated" }
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, keys.getOrCreateKey(alias), GCMParameterSpec(TAG_BITS, sealed, 0, IV_BYTES))
        associatedData?.let { cipher.updateAAD(it) }
        return cipher.doFinal(sealed, IV_BYTES, sealed.size - IV_BYTES)
    }

    /** [encrypt] for text, as Base64. */
    fun encryptString(alias: String, plain: String): String =
        Base64.getEncoder().encodeToString(encrypt(alias, plain.toByteArray(Charsets.UTF_8)))

    /** [decrypt] for text made by [encryptString]. */
    fun decryptString(alias: String, sealed: String): String =
        String(decrypt(alias, Base64.getDecoder().decode(sealed)), Charsets.UTF_8)

    /**
     * An encrypt-mode cipher for the user-authentication-bound key under [alias] (created with
     * `setUserAuthenticationRequired(true)` if missing). On a device it must be unlocked by a
     * `BiometricPrompt` with this cipher as its `CryptoObject` before [sealWith] can use it.
     */
    fun userAuthEncryptCipher(alias: String): Cipher =
        Cipher.getInstance(TRANSFORMATION).apply {
            init(Cipher.ENCRYPT_MODE, keys.getOrCreateKey(alias, requireUserAuthentication = true))
        }

    /** A decrypt-mode cipher for a blob sealed with the user-authentication-bound key under [alias]. */
    fun userAuthDecryptCipher(alias: String, sealed: ByteArray): Cipher {
        require(sealed.size > IV_BYTES) { "Encrypted data is truncated" }
        check(keys.hasKey(alias)) { "The biometric key is gone (biometrics changed?); sign in again" }
        return Cipher.getInstance(TRANSFORMATION).apply {
            init(Cipher.DECRYPT_MODE, keys.getOrCreateKey(alias, requireUserAuthentication = true), GCMParameterSpec(TAG_BITS, sealed, 0, IV_BYTES))
        }
    }

    /** Seals [plain] with an (authenticated) encrypt cipher from [userAuthEncryptCipher]. */
    fun sealWith(cipher: Cipher, plain: ByteArray): ByteArray = cipher.iv + cipher.doFinal(plain)

    /** Opens [sealed] with an (authenticated) decrypt cipher from [userAuthDecryptCipher]. */
    fun openWith(cipher: Cipher, sealed: ByteArray): ByteArray = cipher.doFinal(sealed, IV_BYTES, sealed.size - IV_BYTES)

    /** Writes [plain] to [file] encrypted under [alias], atomically (temp file + rename). */
    fun writeEncryptedFile(file: File, alias: String, plain: ByteArray) {
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeBytes(encrypt(alias, plain, file.name.toByteArray()))
        if (!tmp.renameTo(file)) {
            file.delete()
            check(tmp.renameTo(file)) { "Could not write ${file.name}" }
        }
    }

    /** Reads a file written by [writeEncryptedFile], or null if it doesn't exist. */
    fun readEncryptedFile(file: File, alias: String): ByteArray? =
        if (file.isFile) decrypt(alias, file.readBytes(), file.name.toByteArray()) else null

    companion object {
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val IV_BYTES = 12
        private const val TAG_BITS = 128

        /** Random bytes from [SecureRandom]. */
        fun randomBytes(size: Int): ByteArray = ByteArray(size).also { SecureRandom().nextBytes(it) }

        @Volatile
        private var shared: KeyStoreCrypto? = null

        /**
         * The app's crypto: Android Keystore keys on a device. Where the keystore doesn't exist
         * (Robolectric / host JVM) it uses [InMemoryJcaKeys], so data encrypted there does not
         * survive the process; on a real device a missing keystore is an error, never a silent
         * downgrade.
         */
        fun default(): KeyStoreCrypto = shared ?: synchronized(this) {
            shared ?: KeyStoreCrypto(
                when {
                    AndroidKeyStoreKeys.isAvailable() -> AndroidKeyStoreKeys()
                    isHostRuntime() -> InMemoryJcaKeys()
                    else -> throw IllegalStateException("The Android Keystore is unavailable on this device")
                }
            ).also { shared = it }
        }

        /** True on a JVM that isn't Android: Android's runtime (ART) reports the VM name "Dalvik". */
        private fun isHostRuntime(): Boolean = System.getProperty("java.vm.name") != "Dalvik"
    }
}
