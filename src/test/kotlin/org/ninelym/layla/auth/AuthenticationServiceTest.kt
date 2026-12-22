package org.ninelym.layla.auth

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.ninelym.togai.security.InMemoryJcaKeys
import org.ninelym.togai.security.KeyStoreCrypto
import java.io.File
import java.nio.file.Files

/** Session, storage, refresh and biometric-lock logic, with JCA keys standing in for the Android Keystore. */
@RunWith(RobolectricTestRunner::class)
class AuthenticationServiceTest {

    private val dir = Files.createTempDirectory("auth-test").toFile()

    /** Shared across "restarts", like the Android Keystore. */
    private val crypto = KeyStoreCrypto(InMemoryJcaKeys())
    private var now = 1_000_000L

    private fun service() = AuthenticationService(dir, crypto, clock = { now })

    /** A user who passes the biometric prompt: the cipher is returned as the prompt would unlock it. */
    private val userPasses = BiometricAuthenticator { cipher, _ -> cipher }
    private val userCancels = BiometricAuthenticator { _, _ -> throw SecurityException("cancelled") }

    @Test
    fun `sign in succeeds only with the registered password`(): Unit = runBlocking {
        val auth = service()
        assertTrue(auth.signIn("sam@example.com", "whatever1").isFailure)

        val user = auth.signUp("sam@example.com", "correct-horse", "Sam").getOrThrow()
        auth.signOut()

        assertTrue(auth.signIn("sam@example.com", "wrong-password").isFailure)
        assertEquals(user.id, auth.signIn("sam@example.com", "correct-horse").getOrThrow().id)
        assertTrue(auth.signUp("sam@example.com", "another-pass", "Sam").isFailure)
    }

    @Test
    fun `accounts and session are stored encrypted and survive a restart`(): Unit = runBlocking {
        service().signUp("kai@example.com", "long-password", "Kai").getOrThrow()
        dir.walkTopDown().filter { it.isFile }.forEach {
            val raw = String(it.readBytes(), Charsets.ISO_8859_1)
            assertFalse("${it.name} holds plaintext", raw.contains("kai@example.com") || raw.contains("Kai"))
        }

        val restarted = service()
        restarted.initialize().getOrThrow()
        assertTrue(restarted.isAuthenticated())
        assertEquals("kai@example.com", restarted.currentUser.value!!.email)

        // Without the keystore key the files are unreadable
        val otherDevice = AuthenticationService(dir, KeyStoreCrypto(InMemoryJcaKeys()), clock = { now })
        assertTrue(otherDevice.initialize().isFailure)
    }

    @Test
    fun `plaintext accounts from older builds are migrated and deleted`(): Unit = runBlocking {
        val salt = ByteArray(16)
        val hash = javax.crypto.SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            .generateSecret(javax.crypto.spec.PBEKeySpec("old-password".toCharArray(), salt, 120_000, 256)).encoded
        val b64 = java.util.Base64.getEncoder()
        dir.mkdirs()
        File(dir, "accounts.json").writeText(
            """{"old@example.com":{"id":"u1","email":"old@example.com","name":"Old","createdAt":1,"salt":"${b64.encodeToString(salt)}","hash":"${b64.encodeToString(hash)}"}}"""
        )
        val auth = service()
        auth.initialize().getOrThrow()
        assertFalse(File(dir, "accounts.json").exists())
        assertEquals("u1", auth.signIn("old@example.com", "old-password").getOrThrow().id)
    }

    @Test
    fun `local refresh issues a new token and an expired refresh token signs out`(): Unit = runBlocking {
        val auth = service()
        auth.signUp("ana@example.com", "long-password", "Ana").getOrThrow()
        val first = auth.getAccessToken()
        now += 25L * 60 * 60 * 1000 // access token expired
        val restarted = service()
        restarted.initialize().getOrThrow()
        assertTrue(restarted.isAuthenticated())
        assertNotEquals(first, restarted.getAccessToken())

        now += 31L * 24 * 60 * 60 * 1000 // refresh token expired too
        assertTrue(restarted.refreshSession().isFailure)
        assertFalse(restarted.isAuthenticated())
        assertFalse(File(dir, "session.enc").exists())
    }

    @Test
    fun `biometric lock keeps the session locked until the prompt unlocks its key`(): Unit = runBlocking {
        val auth = service()
        assertTrue(auth.enableBiometricLock(userPasses).isFailure) // nobody signed in
        auth.signUp("lee@example.com", "long-password", "Lee").getOrThrow()
        assertTrue(auth.authenticateWithBiometrics(userPasses).isFailure) // lock not enabled yet
        auth.enableBiometricLock(userPasses).getOrThrow()
        assertFalse(File(dir, "session.enc").exists())
        assertTrue(File(dir, "session.bio").exists())

        val restarted = service()
        restarted.initialize().getOrThrow()
        assertEquals(AuthState.Locked, restarted.authState.value)
        assertTrue(restarted.authenticateWithBiometrics(userCancels).isFailure)
        assertEquals(AuthState.Locked, restarted.authState.value)
        restarted.authenticateWithBiometrics(userPasses).getOrThrow()
        assertEquals("lee@example.com", restarted.currentUser.value!!.email)

        restarted.disableBiometricLock().getOrThrow()
        val again = service()
        again.initialize().getOrThrow()
        assertTrue(again.isAuthenticated())
    }

    @Test
    fun `a session saved by the Google sign-in of older builds is dropped on restore`(): Unit = runBlocking {
        crypto.writeEncryptedFile(
            File(dir, "session.enc"), "togai_auth_store",
            """{"userId":"uid-1","email":"g@example.com","name":"G User","createdAt":1,"provider":"google.com",
               "photoUrl":null,"accessToken":"firebase-id-token","expiresAt":${now + 60_000}}""".toByteArray()
        )
        val auth = service()
        auth.initialize().getOrThrow()
        assertFalse(auth.isAuthenticated())
        assertFalse(File(dir, "session.enc").exists())
    }
}
