package org.ninelym.layla.auth

import android.app.Activity
import android.content.Intent
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.ninelym.togai.security.KeyStoreCrypto
import java.io.File
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/**
 * Authentication Service
 *
 * - **Local accounts**: on-device accounts whose passwords are stored as salted PBKDF2 hashes.
 * - **Google sign-in** (and other Firebase OAuth providers) through [identity]: Google's account
 *   picker returns an ID token that is exchanged for a Firebase session; the session's access
 *   token is the Firebase ID token, refreshed through Firebase. This needs the project's real
 *   `google-services.json` and web client id; without them sign-in fails with a message saying so.
 * - **Biometric lock**: the saved session is re-encrypted with an Android Keystore key created
 *   with `setUserAuthenticationRequired(true)`, so after a restart it can only be read after a
 *   `BiometricPrompt` unlocks that key ([authenticateWithBiometrics]).
 *
 * Accounts and sessions live in [storageDir] (the app's filesDir), encrypted with an AES-GCM key
 * held by [crypto] (the Android Keystore on a device).
 */
class AuthenticationService(
    private val storageDir: File,
    /** Encrypts the account and session files. */
    private val crypto: KeyStoreCrypto,
    /** External sign-in (Firebase); null where there is no Android context. */
    private val identity: FederatedIdentity? = null,
    private val clock: () -> Long = System::currentTimeMillis
) {

    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    private val json = Json { ignoreUnknownKeys = true }
    private val lock = Mutex()
    private val accountsFile get() = File(storageDir, "accounts.enc")
    private val sessionFile get() = File(storageDir, "session.enc")
    private val biometricSessionFile get() = File(storageDir, "session.bio")

    private val _authState = MutableStateFlow<AuthState>(AuthState.Unauthenticated)

    /** Current authentication state. */
    val authState: StateFlow<AuthState> = _authState

    private val _currentUser = MutableStateFlow<User?>(null)

    /** The signed-in user, or null. */
    val currentUser: StateFlow<User?> = _currentUser

    private var session: StoredSession? = null

    @Serializable
    private data class StoredAccount(
        val id: String,
        val email: String,
        val name: String,
        val createdAt: Long,
        val salt: String,
        val hash: String
    )

    @Serializable
    private data class StoredSession(
        val userId: String,
        val email: String,
        val name: String,
        val createdAt: Long,
        val provider: String? = null,
        val photoUrl: String? = null,
        val accessToken: String,
        /** Local sessions only: exchanged for a new access token until [refreshExpiresAt]. */
        val refreshToken: String? = null,
        val expiresAt: Long,
        val refreshExpiresAt: Long = 0
    ) {
        val federated: Boolean get() = provider != null
        fun toUser() = User(
            id = userId, email = email, name = name, createdAt = createdAt, profileImageUrl = photoUrl,
            oauthProvider = provider?.let { OAuthProvider.fromFirebaseId(it) }
        )
    }

    /** Whether the saved session is biometric-locked. */
    val biometricLockEnabled: Boolean get() = biometricSessionFile.isFile

    /**
     * Restores the saved session: a biometric-locked one puts the service in [AuthState.Locked];
     * an expired one is refreshed (local refresh token, or a new Firebase ID token).
     */
    suspend fun initialize(): Result<Unit> = withContext(Dispatchers.IO) {
        lock.withLock {
            runCatching {
                migratePlaintextFiles()
                if (biometricSessionFile.isFile) {
                    _authState.value = AuthState.Locked
                    return@runCatching
                }
                val saved = crypto.readEncryptedFile(sessionFile, STORE_ALIAS)
                    ?.let { json.decodeFromString<StoredSession>(String(it)) } ?: return@runCatching
                activate(saved)
                if (saved.expiresAt <= clock()) refreshLocked()
            }
        }
    }

    /** Sign in with email and password against the local account store. */
    suspend fun signIn(email: String, password: String): Result<User> = withContext(Dispatchers.IO) {
        lock.withLock {
            try {
                _authState.value = AuthState.Authenticating
                val account = loadAccounts()[email.lowercase()]
                    ?: throw SecurityException("No account for $email")
                if (!hash(password, Base64.getDecoder().decode(account.salt)).contentEquals(Base64.getDecoder().decode(account.hash))) {
                    throw SecurityException("Incorrect password")
                }
                Result.success(startLocalSession(account))
            } catch (e: Exception) {
                fail(e)
            }
        }
    }

    /** Sign up a new local account and sign in to it. */
    suspend fun signUp(email: String, password: String, name: String): Result<User> = withContext(Dispatchers.IO) {
        lock.withLock {
            try {
                _authState.value = AuthState.Authenticating
                require(isValidEmail(email)) { "Invalid email address" }
                require(password.length >= 8) { "Password must be at least 8 characters" }
                val accounts = loadAccounts().toMutableMap()
                check(email.lowercase() !in accounts) { "An account for $email already exists" }
                val salt = KeyStoreCrypto.randomBytes(16)
                val account = StoredAccount(
                    id = UUID.randomUUID().toString(), email = email, name = name, createdAt = clock(),
                    salt = Base64.getEncoder().encodeToString(salt),
                    hash = Base64.getEncoder().encodeToString(hash(password, salt))
                )
                accounts[email.lowercase()] = account
                saveAccounts(accounts)
                Result.success(startLocalSession(account))
            } catch (e: Exception) {
                fail(e)
            }
        }
    }

    /** Why external sign-in can't be used in this build, or null if it can. */
    fun federatedSignInProblem(): String? =
        identity?.configurationProblem() ?: if (identity == null) "External sign-in needs the Android app" else null

    /**
     * The Intent that opens Google's account picker. Launch it from an Activity and pass the
     * result to [completeGoogleSignIn]. Fails while Firebase / the web client id isn't configured.
     */
    fun googleSignInIntent(): Result<Intent> = runCatching {
        val id = identity ?: throw IllegalStateException("Google sign-in needs the Android app")
        id.configurationProblem()?.let { throw IllegalStateException(it) }
        id.googleSignInIntent()
    }

    /** Completes Google sign-in with the account picker's result Intent: Firebase `signInWithCredential`. */
    suspend fun completeGoogleSignIn(data: Intent?): Result<User> = federated { it.completeGoogleSignIn(data) }

    /**
     * Sign in with an OAuth provider through Firebase. [OAuthProvider.GOOGLE] uses the account
     * picker ([googleSignInIntent]) instead; the others open the provider's page from [activity]
     * and must be enabled in the Firebase console.
     */
    suspend fun signInWithOAuth(provider: OAuthProvider, activity: Activity? = null): Result<User> {
        if (provider == OAuthProvider.GOOGLE) {
            return fail(IllegalStateException("Google sign-in starts from the account picker: launch googleSignInIntent() and pass its result to completeGoogleSignIn()"))
        }
        if (activity == null) return fail(IllegalStateException("Sign-in with ${provider.name} must be started from an Activity"))
        return federated { it.signInWithProvider(activity, provider.firebaseId) }
    }

    private suspend fun federated(signIn: suspend (FederatedIdentity) -> FederatedUser): Result<User> = withContext(Dispatchers.IO) {
        lock.withLock {
            try {
                val id = identity ?: throw IllegalStateException("External sign-in needs the Android app")
                id.configurationProblem()?.let { throw IllegalStateException(it) }
                _authState.value = AuthState.Authenticating
                val user = signIn(id)
                val token = id.idToken(forceRefresh = false)
                val stored = StoredSession(
                    userId = user.uid, email = user.email ?: "", name = user.displayName ?: user.email ?: user.uid,
                    createdAt = clock(), provider = user.providerId, photoUrl = user.photoUrl,
                    accessToken = token.token, expiresAt = token.expiresAt
                )
                persistSession(stored)
                Result.success(activate(stored))
            } catch (e: Exception) {
                fail(e)
            }
        }
    }

    /** Sign out: clears the session (and Firebase's) from memory and storage. */
    suspend fun signOut(): Result<Unit> = withContext(Dispatchers.IO) {
        lock.withLock { runCatching { signOutLocked() } }
    }

    private fun signOutLocked() {
        if (session?.federated == true) runCatching { identity?.signOut() }
        session = null
        sessionFile.delete()
        biometricSessionFile.delete()
        crypto.keys.deleteKey(BIOMETRIC_ALIAS)
        _currentUser.value = null
        _authState.value = AuthState.Unauthenticated
    }

    /** The current access token (local session token or Firebase ID token), or null. */
    fun getAccessToken(): String? = session?.accessToken

    /** An access token valid for at least five more minutes, refreshing it first if needed. */
    suspend fun freshAccessToken(): Result<String> = withContext(Dispatchers.IO) {
        lock.withLock {
            runCatching {
                val current = session ?: throw SecurityException("Not signed in")
                if (current.expiresAt - clock() < 5 * 60_000) refreshLocked()
                session?.accessToken ?: throw SecurityException("The session expired; sign in again")
            }
        }
    }

    /**
     * Refreshes the session: a Firebase session gets a new ID token from Firebase; a local
     * session exchanges its refresh token for a new access token. Fails (and signs out) when the
     * refresh token has expired or Firebase no longer has the user.
     */
    suspend fun refreshSession(): Result<Unit> = withContext(Dispatchers.IO) {
        lock.withLock { runCatching { refreshLocked() } }
    }

    private suspend fun refreshLocked() {
        val current = session ?: throw SecurityException("Not signed in")
        val refreshed = if (current.federated) {
            val id = identity ?: throw IllegalStateException("External sign-in needs the Android app")
            val user = id.currentUser()
            if (user == null || user.uid != current.userId) {
                signOutLocked()
                throw SecurityException("The Google session ended; sign in again")
            }
            val token = id.idToken(forceRefresh = true)
            current.copy(accessToken = token.token, expiresAt = token.expiresAt)
        } else {
            if (current.refreshToken == null || current.refreshExpiresAt <= clock()) {
                signOutLocked()
                throw SecurityException("The session expired; sign in again")
            }
            current.copy(accessToken = generateToken(), expiresAt = clock() + ACCESS_TTL_MS)
        }
        persistSession(refreshed)
        activate(refreshed)
    }

    /** Check if user is authenticated (and the session isn't biometric-locked). */
    fun isAuthenticated(): Boolean = _authState.value is AuthState.Authenticated

    /**
     * Locks the current session behind biometrics: it is re-encrypted with a Keystore key that
     * requires user authentication, after [authenticator] unlocked that key once.
     */
    suspend fun enableBiometricLock(authenticator: BiometricAuthenticator): Result<Unit> = withContext(Dispatchers.IO) {
        lock.withLock {
            runCatching {
                val current = session ?: throw IllegalStateException("Sign in before enabling the biometric lock")
                val cipher = authenticator.authenticate(crypto.userAuthEncryptCipher(BIOMETRIC_ALIAS), "Lock Togai with biometrics")
                val sealed = crypto.sealWith(cipher, json.encodeToString(current).toByteArray())
                storageDir.mkdirs()
                biometricSessionFile.writeBytes(sealed)
                sessionFile.delete()
                Unit
            }
        }
    }

    /** Stores the session without the biometric lock again (needs an unlocked session). */
    suspend fun disableBiometricLock(): Result<Unit> = withContext(Dispatchers.IO) {
        lock.withLock {
            runCatching {
                val current = session ?: throw IllegalStateException("Unlock the session first")
                crypto.writeEncryptedFile(sessionFile, STORE_ALIAS, json.encodeToString(current).toByteArray())
                biometricSessionFile.delete()
                crypto.keys.deleteKey(BIOMETRIC_ALIAS)
                Unit
            }
        }
    }

    /**
     * Authenticate with biometrics. A locked session ([AuthState.Locked]) is decrypted with the
     * cipher the prompt unlocks and restored; for an unlocked session this re-confirms the user's
     * presence. Fails when there is nothing to unlock or the user cancels.
     */
    suspend fun authenticateWithBiometrics(authenticator: BiometricAuthenticator): Result<Unit> = withContext(Dispatchers.IO) {
        lock.withLock {
            runCatching {
                if (!biometricSessionFile.isFile) {
                    throw IllegalStateException("The biometric lock isn't enabled")
                }
                val sealed = biometricSessionFile.readBytes()
                val cipher = authenticator.authenticate(crypto.userAuthDecryptCipher(BIOMETRIC_ALIAS, sealed), "Unlock Togai")
                val restored = json.decodeFromString<StoredSession>(String(crypto.openWith(cipher, sealed)))
                activate(restored)
                if (restored.expiresAt <= clock()) refreshLocked()
            }.onFailure { e -> if (session == null) _authState.value = AuthState.Locked.also { lastError = e.message } }
        }
    }

    /** Message of the last failed biometric unlock, if any. */
    @Volatile
    var lastError: String? = null
        private set

    /** Stops background work. */
    fun shutdown() {
        scope.cancel()
    }

    /** Every file this service stores (for the privacy dashboard's inventory and deletion). */
    fun storedFiles(): List<File> = listOf(accountsFile, sessionFile, biometricSessionFile).filter { it.isFile }

    /** Number of local accounts on this device. */
    fun localAccountCount(): Int = runCatching { loadAccounts().size }.getOrDefault(0)

    /** Signs out and deletes every local account and the encryption keys protecting them. */
    suspend fun deleteAllData(): Result<Int> = withContext(Dispatchers.IO) {
        lock.withLock {
            runCatching {
                val count = loadAccounts().size
                signOutLocked()
                accountsFile.delete()
                crypto.keys.deleteKey(STORE_ALIAS)
                count
            }
        }
    }

    // Private helpers

    private fun activate(stored: StoredSession): User {
        session = stored
        val user = stored.toUser()
        _currentUser.value = user
        _authState.value = AuthState.Authenticated(user)
        lastError = null
        return user
    }

    private fun <T> fail(e: Exception): Result<T> {
        _authState.value = if (session != null) AuthState.Authenticated(session!!.toUser()) else AuthState.Error(e.message ?: "Authentication failed")
        return Result.failure(e)
    }

    private fun startLocalSession(account: StoredAccount): User {
        val now = clock()
        val stored = StoredSession(
            userId = account.id, email = account.email, name = account.name, createdAt = account.createdAt,
            accessToken = generateToken(), refreshToken = generateToken(),
            expiresAt = now + ACCESS_TTL_MS, refreshExpiresAt = now + REFRESH_TTL_MS
        )
        persistSession(stored)
        return activate(stored)
    }

    /** Saves the session in whichever form (plain-encrypted or biometric-locked) is active. */
    private fun persistSession(stored: StoredSession) {
        if (biometricSessionFile.isFile) {
            // The locked copy can only be rewritten after another prompt; keep the old one and
            // drop the lock if it would restore a different user
            if (session?.userId != stored.userId) {
                biometricSessionFile.delete()
                crypto.keys.deleteKey(BIOMETRIC_ALIAS)
            } else return
        }
        crypto.writeEncryptedFile(sessionFile, STORE_ALIAS, json.encodeToString(stored).toByteArray())
    }

    private fun hash(password: String, salt: ByteArray): ByteArray =
        SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            .generateSecret(PBEKeySpec(password.toCharArray(), salt, 120_000, 256)).encoded

    private fun loadAccounts(): Map<String, StoredAccount> =
        crypto.readEncryptedFile(accountsFile, STORE_ALIAS)?.let { json.decodeFromString(String(it)) } ?: emptyMap()

    private fun saveAccounts(accounts: Map<String, StoredAccount>) {
        crypto.writeEncryptedFile(accountsFile, STORE_ALIAS, json.encodeToString(accounts).toByteArray())
    }

    /** Earlier builds stored accounts as plaintext JSON: encrypt them and delete the plaintext. */
    private fun migratePlaintextFiles() {
        val legacyAccounts = File(storageDir, "accounts.json")
        if (legacyAccounts.isFile) {
            if (!accountsFile.isFile) {
                saveAccounts(json.decodeFromString<Map<String, StoredAccount>>(legacyAccounts.readText()))
            }
            legacyAccounts.delete()
        }
        File(storageDir, "session.json").delete()
    }

    private fun generateToken(): String {
        val bytes = ByteArray(32).also { SecureRandom().nextBytes(it) }
        return bytes.joinToString("") { "%02x".format(it) }
    }

    private fun isValidEmail(email: String): Boolean {
        val at = email.indexOf('@')
        return at > 0 && email.indexOf('.', at) > at + 1 && !email.endsWith(".")
    }

    private companion object {
        const val STORE_ALIAS = "togai_auth_store"
        const val BIOMETRIC_ALIAS = "togai_auth_biometric"
        const val ACCESS_TTL_MS = 24L * 60 * 60 * 1000
        const val REFRESH_TTL_MS = 30L * 24 * 60 * 60 * 1000
    }
}

/**
 * Authentication state
 */
sealed class AuthState {
    /** Nobody is signed in. */
    object Unauthenticated : AuthState()

    /** A sign-in is in progress. */
    object Authenticating : AuthState()

    /** A saved session exists but is biometric-locked; unlock it with `authenticateWithBiometrics`. */
    object Locked : AuthState()

    /** [user] is signed in. */
    data class Authenticated(val user: User) : AuthState()

    /** The last sign-in attempt failed with [message]. */
    data class Error(val message: String) : AuthState()
}

/**
 * User model
 */
data class User(
    val id: String,
    val email: String,
    val name: String,
    val createdAt: Long,
    val profileImageUrl: String? = null,
    /** Provider of an external sign-in; null for a local account. */
    val oauthProvider: OAuthProvider? = null
)

/**
 * Session model
 */
data class Session(
    val user: User,
    val accessToken: String,
    val refreshToken: String,
    val expiresAt: Long
)

/**
 * OAuth providers, with their Firebase provider ids.
 */
enum class OAuthProvider(
    /** Firebase Authentication provider id. */
    val firebaseId: String
) {
    GOOGLE("google.com"),
    GITHUB("github.com"),
    APPLE("apple.com"),
    MICROSOFT("microsoft.com");

    companion object {
        /** The provider with Firebase id [id], or null for one this app doesn't list. */
        fun fromFirebaseId(id: String): OAuthProvider? = values().firstOrNull { it.firebaseId == id }
    }
}
