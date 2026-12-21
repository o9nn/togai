package org.ninelym.layla.auth

import android.app.Activity
import android.content.Intent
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

    private fun service(identity: FederatedIdentity? = null) = AuthenticationService(dir, crypto, identity, clock = { now })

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

    private class FakeIdentity(var problem: String? = null) : FederatedIdentity {
        var user: FederatedUser? = null
        var tokens = 0
        override fun configurationProblem() = problem
        override fun googleSignInIntent() = Intent("pick-account")
        override suspend fun completeGoogleSignIn(data: Intent?): FederatedUser {
            if (data == null) throw SecurityException("cancelled")
            return FederatedUser("uid-1", "g@example.com", "G User", null, "google.com").also { user = it }
        }
        override suspend fun signInWithProvider(activity: Activity, providerId: String) = throw UnsupportedOperationException()
        override fun currentUser() = user
        override suspend fun idToken(forceRefresh: Boolean) = IdToken("token-${++tokens}", 2_000_000L + tokens)
        override fun signOut() { user = null }
    }

    @Test
    fun `Google sign-in becomes a Firebase session whose token refreshes through Firebase`(): Unit = runBlocking {
        val identity = FakeIdentity()
        val auth = service(identity)
        assertTrue(auth.completeGoogleSignIn(null).isFailure)
        val user = auth.completeGoogleSignIn(Intent()).getOrThrow()
        assertEquals("uid-1", user.id)
        assertEquals(OAuthProvider.GOOGLE, user.oauthProvider)
        assertEquals("token-1", auth.getAccessToken())

        auth.refreshSession().getOrThrow()
        assertEquals("token-2", auth.getAccessToken())

        // Firebase lost the user (revoked / signed out elsewhere): refresh signs out
        identity.user = null
        assertTrue(auth.refreshSession().isFailure)
        assertFalse(auth.isAuthenticated())
    }

    @Test
    fun `unconfigured Firebase fails with the configuration message`(): Unit = runBlocking {
        val auth = service(FakeIdentity(problem = "Firebase isn't configured: placeholder"))
        assertEquals("Firebase isn't configured: placeholder", auth.federatedSignInProblem())
        assertTrue(auth.googleSignInIntent().exceptionOrNull()!!.message!!.contains("placeholder"))
        assertTrue(auth.completeGoogleSignIn(Intent()).isFailure)
        assertTrue(service().googleSignInIntent().isFailure) // no identity at all
    }
}
