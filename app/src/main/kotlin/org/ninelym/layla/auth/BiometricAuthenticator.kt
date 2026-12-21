package org.ninelym.layla.auth

import android.content.Context
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricManager.Authenticators.BIOMETRIC_STRONG
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import javax.crypto.Cipher
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Unlocks a cipher whose Keystore key requires user authentication. [BiometricPromptAuthenticator]
 * shows the system biometric prompt; tests supply an implementation that returns the cipher.
 */
fun interface BiometricAuthenticator {
    /**
     * Asks the user to authenticate for [cipher] and returns the cipher the prompt unlocked;
     * throws [SecurityException] if the user cancels or authentication fails.
     */
    suspend fun authenticate(cipher: Cipher, title: String): Cipher
}

/** Shows `BiometricPrompt` (strong biometrics, bound to the cipher via `CryptoObject`) in [activity]. */
class BiometricPromptAuthenticator(private val activity: FragmentActivity) : BiometricAuthenticator {

    override suspend fun authenticate(cipher: Cipher, title: String): Cipher = withContext(Dispatchers.Main) {
        availabilityProblem(activity)?.let { throw IllegalStateException(it) }
        suspendCancellableCoroutine { cont ->
            val prompt = BiometricPrompt(activity, ContextCompat.getMainExecutor(activity), object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    val unlocked = result.cryptoObject?.cipher
                    if (unlocked == null) cont.resumeWithException(SecurityException("The prompt returned no cipher"))
                    else cont.resume(unlocked)
                }

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    if (cont.isActive) cont.resumeWithException(SecurityException("Biometric authentication ended: $errString"))
                }
                // onAuthenticationFailed (one unrecognised finger) keeps the prompt open; nothing to do
            })
            val info = BiometricPrompt.PromptInfo.Builder()
                .setTitle(title)
                .setAllowedAuthenticators(BIOMETRIC_STRONG)
                .setNegativeButtonText("Cancel")
                .build()
            prompt.authenticate(info, BiometricPrompt.CryptoObject(cipher))
            cont.invokeOnCancellation { prompt.cancelAuthentication() }
        }
    }

    companion object {
        /** Why strong biometrics can't be used on this device right now, or null if they can. */
        fun availabilityProblem(context: Context): String? =
            when (BiometricManager.from(context).canAuthenticate(BIOMETRIC_STRONG)) {
                BiometricManager.BIOMETRIC_SUCCESS -> null
                BiometricManager.BIOMETRIC_ERROR_NONE_ENROLLED -> "No fingerprint or face is enrolled; add one in system settings"
                BiometricManager.BIOMETRIC_ERROR_NO_HARDWARE -> "This device has no strong biometric hardware"
                BiometricManager.BIOMETRIC_ERROR_HW_UNAVAILABLE -> "Biometric hardware is unavailable right now"
                BiometricManager.BIOMETRIC_ERROR_SECURITY_UPDATE_REQUIRED -> "A security update is required before biometrics can be used"
                else -> "Strong biometric authentication isn't available"
            }
    }
}
