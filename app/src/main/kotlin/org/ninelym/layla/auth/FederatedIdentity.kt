package org.ninelym.layla.auth

import android.app.Activity
import android.content.Context
import android.content.Intent
import com.google.android.gms.auth.api.signin.GoogleSignIn
import com.google.android.gms.auth.api.signin.GoogleSignInOptions
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.tasks.Task
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.GoogleAuthProvider
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** A user signed in with an external identity provider (Firebase Authentication). */
data class FederatedUser(
    /** Stable Firebase user id (also the owner id of the user's cloud-sync documents). */
    val uid: String,
    /** Email address the provider reported, if any. */
    val email: String?,
    /** Display name the provider reported, if any. */
    val displayName: String?,
    /** Profile picture URL, if any. */
    val photoUrl: String?,
    /** Provider the user signed in with, e.g. `google.com`. */
    val providerId: String
)

/** A Firebase ID token and when it expires (epoch millis). */
data class IdToken(
    /** The JWT to send to backends as a bearer token. */
    val token: String,
    /** Expiry, epoch milliseconds. */
    val expiresAt: Long
)

/**
 * External sign-in, behind an interface so [AuthenticationService]'s session logic is tested
 * without Google Play services. [FirebaseIdentity] is the real implementation.
 */
interface FederatedIdentity {
    /** Why sign-in can't work in this build (e.g. placeholder `google-services.json`), or null. */
    fun configurationProblem(): String?

    /** The Intent that starts Google's account picker; its result goes to [completeGoogleSignIn]. */
    fun googleSignInIntent(): Intent

    /** Exchanges the Google account picker's result for a Firebase session. */
    suspend fun completeGoogleSignIn(data: Intent?): FederatedUser

    /**
     * Signs in with a generic OAuth provider through Firebase (`github.com`, `microsoft.com`,
     * `apple.com`); opens a browser tab from [activity]. The provider must be enabled in the
     * Firebase console.
     */
    suspend fun signInWithProvider(activity: Activity, providerId: String): FederatedUser

    /** The currently signed-in Firebase user, or null. */
    fun currentUser(): FederatedUser?

    /** The user's ID token; [forceRefresh] asks Firebase for a new one even if the cached one is valid. */
    suspend fun idToken(forceRefresh: Boolean): IdToken

    /** Signs out of Firebase and Google. */
    fun signOut()
}

/** Reads the Firebase / Google sign-in configuration that the google-services plugin generates. */
object FirebaseConfiguration {
    /** Values of the repository's template `google-services.json`, which no real project has. */
    private val placeholderMarkers = listOf("Dummy", "ReplaceMe", "123456789000", "abcdefghijklmnopqrstuvwxyz")

    /**
     * The OAuth 2.0 web client id Google sign-in requests an ID token for: the app's
     * `google_web_client_id` string if set, else `default_web_client_id` generated from
     * `google-services.json`.
     */
    fun webClientId(context: Context): String? =
        stringResource(context, "google_web_client_id")?.takeIf { it.isNotBlank() }
            ?: stringResource(context, "default_web_client_id")?.takeIf { it.isNotBlank() }

    /** Why Firebase can't be used, or null when a real project configuration is present. */
    fun problem(context: Context): String? {
        val apiKey = stringResource(context, "google_api_key")
        val appId = stringResource(context, "google_app_id")
        val clientId = webClientId(context)
        return when {
            apiKey.isNullOrBlank() || appId.isNullOrBlank() ->
                "Firebase isn't configured: add your project's google-services.json to app/ and rebuild"
            placeholderMarkers.any { apiKey.contains(it) || appId.contains(it) } ->
                "Firebase isn't configured: app/google-services.json is the repository's placeholder; replace it with your project's file and rebuild"
            clientId.isNullOrBlank() || placeholderMarkers.any { clientId.contains(it) } ->
                "Google sign-in isn't configured: set the web client id (google_web_client_id) from your Firebase project's OAuth settings"
            FirebaseApp.getApps(context).isEmpty() ->
                "Firebase didn't initialise in this process"
            else -> null
        }
    }

    private fun stringResource(context: Context, name: String): String? {
        val id = context.resources.getIdentifier(name, "string", context.packageName)
        return if (id == 0) null else context.getString(id)
    }
}

/** Awaits a Play services [Task] without blocking. */
internal suspend fun <T> Task<T>.awaitResult(): T = suspendCancellableCoroutine { cont ->
    addOnCompleteListener { task ->
        val error = task.exception
        when {
            error != null -> cont.resumeWithException(error)
            task.isCanceled -> cont.resumeWithException(IllegalStateException("Cancelled"))
            else -> cont.resume(task.result)
        }
    }
}

/**
 * Google sign-in (play-services-auth) exchanged for a Firebase Authentication session with
 * `signInWithCredential`; ID tokens come from Firebase and are refreshed by it.
 */
class FirebaseIdentity(private val context: Context) : FederatedIdentity {

    override fun configurationProblem(): String? = FirebaseConfiguration.problem(context)

    private fun requireConfigured() {
        configurationProblem()?.let { throw IllegalStateException(it) }
    }

    private val auth: FirebaseAuth get() = requireConfigured().let { FirebaseAuth.getInstance() }

    private fun googleClient() = GoogleSignIn.getClient(
        context,
        GoogleSignInOptions.Builder(GoogleSignInOptions.DEFAULT_SIGN_IN)
            .requestIdToken(FirebaseConfiguration.webClientId(context)!!)
            .requestEmail()
            .build()
    )

    override fun googleSignInIntent(): Intent {
        requireConfigured()
        return googleClient().signInIntent
    }

    override suspend fun completeGoogleSignIn(data: Intent?): FederatedUser {
        requireConfigured()
        val account = try {
            GoogleSignIn.getSignedInAccountFromIntent(data).awaitResult()
        } catch (e: ApiException) {
            throw SecurityException("Google sign-in failed (status ${e.statusCode}): ${e.message}", e)
        }
        val idToken = account.idToken
            ?: throw SecurityException("Google didn't return an ID token; check the web client id")
        val result = auth.signInWithCredential(GoogleAuthProvider.getCredential(idToken, null)).awaitResult()
        return result.user?.toFederated() ?: throw SecurityException("Firebase returned no user")
    }

    override suspend fun signInWithProvider(activity: Activity, providerId: String): FederatedUser {
        val provider = com.google.firebase.auth.OAuthProvider.newBuilder(providerId).build()
        val firebase = auth
        val pending = firebase.pendingAuthResult
        val result = (pending ?: firebase.startActivityForSignInWithProvider(activity, provider)).awaitResult()
        return result.user?.toFederated() ?: throw SecurityException("Firebase returned no user")
    }

    override fun currentUser(): FederatedUser? =
        if (configurationProblem() != null) null else FirebaseAuth.getInstance().currentUser?.toFederated()

    override suspend fun idToken(forceRefresh: Boolean): IdToken {
        val user = auth.currentUser ?: throw SecurityException("Not signed in to Firebase")
        val token = user.getIdToken(forceRefresh).awaitResult()
        return IdToken(token.token ?: throw SecurityException("Firebase returned no ID token"), token.expirationTimestamp * 1000)
    }

    override fun signOut() {
        if (configurationProblem() != null) return
        FirebaseAuth.getInstance().signOut()
        googleClient().signOut()
    }

    private fun com.google.firebase.auth.FirebaseUser.toFederated() = FederatedUser(
        uid = uid,
        email = email,
        displayName = displayName,
        photoUrl = photoUrl?.toString(),
        providerId = providerData.firstOrNull { it.providerId != "firebase" }?.providerId ?: providerId
    )
}
