package org.ninelym.layla.cloud

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.URLEncoder

/**
 * Where encrypted sync data is stored. Backends only ever see ciphertext: [CloudSyncService]
 * encrypts every payload with the key derived from the user's sync passphrase. The app's backend
 * is [HttpSyncBackend], a key/value server the user runs.
 *
 * Layout per user: one blob per [SyncDataType], one metadata blob (the passphrase salt and key
 * check), and individual records written by `OfflineFirstSync`.
 */
interface SyncBackend {
    /** Short name for status displays. */
    val name: String

    /** Verifies that [userId]'s data can be reached (the server answers). */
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
