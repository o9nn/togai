package org.ninelym.layla.cloud

import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.Blob
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.ninelym.layla.auth.awaitResult
import java.net.URLEncoder

/**
 * Where encrypted sync data is stored. Backends only ever see ciphertext: [CloudSyncService]
 * encrypts every payload with the key derived from the user's sync passphrase.
 *
 * Layout per user: one blob per [SyncDataType], one metadata blob (the passphrase salt and key
 * check), and individual records written by `OfflineFirstSync`.
 */
interface SyncBackend {
    /** Short name for status displays. */
    val name: String

    /** Verifies that [userId]'s data can be reached (server answers / Firebase user matches). */
    suspend fun connect(userId: String)

    /** Stores the encrypted blob of [dataType]. */
    suspend fun put(userId: String, dataType: SyncDataType, blob: ByteArray)

    /** The encrypted blob of [dataType], or null if nothing is stored yet. */
    suspend fun get(userId: String, dataType: SyncDataType): ByteArray?

    /** The user's sync metadata (salt and key check, not secret), or null before first use. */
    suspend fun getMeta(userId: String): ByteArray?

    /** Stores the user's sync metadata. */
    suspend fun putMeta(userId: String, meta: ByteArray)

    /** Stores one encrypted record [id] of [collection]. */
    suspend fun putRecord(userId: String, collection: String, id: String, blob: ByteArray)

    /** Deletes record [id] of [collection] (no error if it doesn't exist). */
    suspend fun deleteRecord(userId: String, collection: String, id: String)
}

/**
 * Key/value HTTP server backend: `GET`/`PUT {serverUrl}/{userId}/{dataType}`, metadata at
 * `{serverUrl}/{userId}/_meta`, records at `{serverUrl}/{userId}/records/{collection}/{id}`
 * (`PUT`/`DELETE`). Any server that stores bodies by path works (e.g. a WebDAV share).
 */
class HttpSyncBackend(
    private val serverUrl: String,
    private val http: OkHttpClient = OkHttpClient()
) : SyncBackend {
    override val name: String get() = "Server $serverUrl"

    private fun url(vararg parts: String) =
        serverUrl.trimEnd('/') + parts.joinToString("") { "/" + URLEncoder.encode(it, "UTF-8") }

    override suspend fun connect(userId: String) = withContext(Dispatchers.IO) {
        // Any HTTP answer means the server is reachable
        http.newCall(Request.Builder().url(serverUrl).get().build()).execute().close()
    }

    override suspend fun put(userId: String, dataType: SyncDataType, blob: ByteArray) = putBytes(url(userId, dataType.name.lowercase()), blob)
    override suspend fun get(userId: String, dataType: SyncDataType): ByteArray? = getBytes(url(userId, dataType.name.lowercase()))
    override suspend fun getMeta(userId: String): ByteArray? = getBytes(url(userId, "_meta"))
    override suspend fun putMeta(userId: String, meta: ByteArray) = putBytes(url(userId, "_meta"), meta)
    override suspend fun putRecord(userId: String, collection: String, id: String, blob: ByteArray) =
        putBytes(url(userId, "records", collection, id), blob)

    override suspend fun deleteRecord(userId: String, collection: String, id: String) = withContext(Dispatchers.IO) {
        http.newCall(Request.Builder().url(url(userId, "records", collection, id)).delete().build()).execute().use { response ->
            if (!response.isSuccessful && response.code != 404) throw IllegalStateException("Delete failed: HTTP ${response.code}")
        }
    }

    private suspend fun putBytes(target: String, blob: ByteArray) = withContext(Dispatchers.IO) {
        val request = Request.Builder().url(target).put(blob.toRequestBody("application/octet-stream".toMediaType())).build()
        http.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IllegalStateException("Upload failed: HTTP ${response.code}")
        }
    }

    private suspend fun getBytes(target: String): ByteArray? = withContext(Dispatchers.IO) {
        http.newCall(Request.Builder().url(target).get().build()).execute().use { response ->
            when {
                response.code == 404 -> null
                !response.isSuccessful -> throw IllegalStateException("Download failed: HTTP ${response.code}")
                else -> response.body!!.bytes()
            }
        }
    }
}

/**
 * Cloud Firestore backend: documents under `users/{uid}/` of the signed-in Firebase user —
 * `sync/{dataType}` (field `payload`), `sync/_meta` (field `meta`) and
 * `records/{collection}__{id}` (field `payload`). Needs Firestore enabled in the user's Firebase
 * project with rules that let each user read and write only their own `users/{uid}` subtree:
 * `match /users/{uid}/{doc=**} { allow read, write: if request.auth != null && request.auth.uid == uid; }`.
 */
class FirestoreSyncBackend(
    private val firestore: () -> FirebaseFirestore = { FirebaseFirestore.getInstance() },
    private val currentUid: () -> String? = { FirebaseAuth.getInstance().currentUser?.uid }
) : SyncBackend {
    override val name: String get() = "Firebase Firestore"

    private fun user(uid: String) = firestore().collection("users").document(uid)

    override suspend fun connect(userId: String) {
        val signedIn = currentUid() ?: throw IllegalStateException("Sign in with Google (Firebase) to sync through Firestore")
        check(signedIn == userId) { "The Firebase user ($signedIn) isn't the user being synced ($userId)" }
    }

    override suspend fun put(userId: String, dataType: SyncDataType, blob: ByteArray) {
        user(userId).collection("sync").document(dataType.name.lowercase())
            .set(mapOf("payload" to Blob.fromBytes(blob), "updatedAt" to FieldValue.serverTimestamp())).awaitResult()
    }

    override suspend fun get(userId: String, dataType: SyncDataType): ByteArray? =
        user(userId).collection("sync").document(dataType.name.lowercase()).get().awaitResult().getBlob("payload")?.toBytes()

    override suspend fun getMeta(userId: String): ByteArray? =
        user(userId).collection("sync").document("_meta").get().awaitResult().getBlob("meta")?.toBytes()

    override suspend fun putMeta(userId: String, meta: ByteArray) {
        user(userId).collection("sync").document("_meta").set(mapOf("meta" to Blob.fromBytes(meta))).awaitResult()
    }

    override suspend fun putRecord(userId: String, collection: String, id: String, blob: ByteArray) {
        user(userId).collection("records").document(recordId(collection, id))
            .set(mapOf("collection" to collection, "payload" to Blob.fromBytes(blob), "updatedAt" to FieldValue.serverTimestamp())).awaitResult()
    }

    override suspend fun deleteRecord(userId: String, collection: String, id: String) {
        user(userId).collection("records").document(recordId(collection, id)).delete().awaitResult()
    }

    private fun recordId(collection: String, id: String) = "${collection}__$id".replace('/', '_')
}
