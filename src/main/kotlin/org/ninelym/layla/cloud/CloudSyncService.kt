package org.ninelym.layla.cloud

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import okhttp3.OkHttpClient
import org.ninelym.llm.GenerationOptions
import org.ninelym.llm.LanguageModel
import org.ninelym.llm.LanguageModels
import org.ninelym.llm.ask
import org.ninelym.togai.security.InMemoryJcaKeys
import org.ninelym.togai.security.KeyStoreCrypto
import java.io.File
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * Cloud Sync Service
 *
 * Optional, end-to-end encrypted synchronisation of settings and data across the user's devices.
 *
 * - **Key**: AES-256 derived from the user's sync passphrase with PBKDF2-HMAC-SHA256 and a random
 *   salt stored (with a key check value) in the backend, so every device that knows the
 *   passphrase derives the same key. On this device the derived key is cached encrypted with an
 *   Android Keystore key ([crypto]), so the passphrase is asked for once.
 * - **Backends** ([SyncBackend]): Cloud Firestore under the signed-in Firebase user's uid (the
 *   default; needs the project's real `google-services.json`), or a key/value HTTP server when a
 *   server URL is set.
 * - Every payload is encrypted before it leaves the device; backends only see ciphertext.
 *
 * Sync is disabled by default; [setSyncEnabled] and the server URL are persisted in [storageDir].
 */
class CloudSyncService(
    /** Initial key/value server URL (tests, or before a persisted setting exists). */
    serverUrl: String? = null,
    private val http: OkHttpClient = OkHttpClient(),
    /** Resolves MERGE conflicts by asking the language model to reconcile both versions. */
    private val modelProvider: () -> Result<LanguageModel> = { LanguageModels.current() },
    /** Caches the derived sync key and local copies, encrypted with a Keystore key. */
    private val crypto: KeyStoreCrypto = KeyStoreCrypto(InMemoryJcaKeys()),
    /** Where settings, the cached key and local copies are kept; null = memory only. */
    private val storageDir: File? = null,
    /** Firestore backend factory (fails while Firebase isn't configured); null = not available. */
    private val firestoreBackend: (() -> Result<SyncBackend>)? = null,
    /** PBKDF2 iterations for the passphrase (lower only in tests). */
    private val kdfIterations: Int = 210_000
) : org.ninelym.togai.sync.RecordSink {

    private val _syncState = MutableStateFlow(SyncState.DISCONNECTED)

    /** Connection / sync state. */
    val syncState: StateFlow<SyncState> = _syncState.asStateFlow()

    private val _syncedDevices = MutableStateFlow<List<SyncedDevice>>(emptyList())

    /** Devices registered on this device's sync settings. */
    val syncedDevices: StateFlow<List<SyncedDevice>> = _syncedDevices.asStateFlow()

    private val _pendingOperations = MutableStateFlow<List<SyncOperation>>(emptyList())

    /** Operations queued while offline. */
    val pendingOperations: StateFlow<List<SyncOperation>> = _pendingOperations.asStateFlow()

    private val _lastSyncTime = MutableStateFlow<Long?>(null)

    /** When the last sync succeeded. */
    val lastSyncTime: StateFlow<Long?> = _lastSyncTime.asStateFlow()

    private val _lastError = MutableStateFlow<String?>(null)

    /** Message of the last failure, for the UI. */
    val lastError: StateFlow<String?> = _lastError.asStateFlow()

    private val json = Json { ignoreUnknownKeys = true }
    private val lock = Mutex()

    @Serializable
    private data class Settings(val enabled: Boolean = false, val serverUrl: String? = null)

    @Serializable
    private data class CachedKey(val userId: String, val key: String)

    /** Backend metadata: the PBKDF2 salt and the key check (a known value sealed with the key). */
    @Serializable
    private data class Meta(val version: Int = 1, val salt: String, val iterations: Int, val check: String)

    private var settings: Settings = loadSettings() ?: Settings(serverUrl = serverUrl)
    private var backend: SyncBackend? = null
    private var userId: String? = null
    private var syncKey: SecretKey? = null
    private var totalBytes = 0L

    /** Local copy of each data type, as last written or merged here. */
    private val localData = java.util.concurrent.ConcurrentHashMap<SyncDataType, Map<String, String>>().apply {
        loadLocal()?.let { putAll(it) }
    }

    /** Unresolved conflicts: id -> (type, key, local value, remote value). */
    private data class Conflict(val dataType: SyncDataType, val key: String, val local: String, val remote: String)
    private val conflicts = java.util.concurrent.ConcurrentHashMap<String, Conflict>()

    /** Whether sync is enabled. */
    val isEnabled: Boolean get() = settings.enabled

    /** The key/value server URL, or null for Firestore. */
    val serverUrl: String? get() = settings.serverUrl

    /** Name of the backend in use, or null before [initialize]. */
    val backendName: String? get() = backend?.name

    /** Whether the sync key is available (passphrase entered on this device). */
    val hasKey: Boolean get() = syncKey != null

    /**
     * Connects [userId]'s sync storage: picks the backend (server URL if set, else Firestore),
     * checks it can be reached, and restores the cached sync key. Without a cached key the state
     * becomes [SyncState.NEEDS_PASSPHRASE]; call [unlock].
     */
    suspend fun initialize(userId: String): Result<Unit> = lock.withLock {
        runCatching {
            if (!settings.enabled) {
                _syncState.value = SyncState.DISABLED
                return@runCatching
            }
            _syncState.value = SyncState.CONNECTING
            val chosen = settings.serverUrl?.let { HttpSyncBackend(it, http) }
                ?: firestoreBackend?.invoke()?.getOrThrow()
                ?: throw IllegalStateException("No sync backend: configure Firebase (google-services.json) or set a sync server URL")
            chosen.connect(userId)
            if (this.userId != userId) syncKey = null
            backend = chosen
            this.userId = userId
            if (syncKey == null) syncKey = loadCachedKey(userId)
            _syncState.value = if (syncKey == null) SyncState.NEEDS_PASSPHRASE else SyncState.CONNECTED
        }.onFailure { fail(it) }
    }

    /**
     * Derives the sync key from [passphrase]. The first device creates the salt and key check in
     * the backend; later devices read them and fail on a wrong passphrase. The key is cached on
     * this device (Keystore-encrypted).
     */
    suspend fun unlock(passphrase: String): Result<Unit> = lock.withLock {
        runCatching {
            require(passphrase.length >= 8) { "Use a sync passphrase of at least 8 characters" }
            val b = backend ?: throw IllegalStateException("Cloud sync is not connected")
            val uid = userId!!
            val existing = b.getMeta(uid)?.let { json.decodeFromString<Meta>(String(it)) }
            val key = if (existing == null) {
                val salt = KeyStoreCrypto.randomBytes(16)
                val key = deriveKey(passphrase, salt, kdfIterations)
                val meta = Meta(salt = b64(salt), iterations = kdfIterations, check = b64(seal(key, KEY_CHECK)))
                b.putMeta(uid, json.encodeToString(meta).toByteArray())
                key
            } else {
                val key = deriveKey(passphrase, unb64(existing.salt), existing.iterations)
                val ok = runCatching { open(key, unb64(existing.check)).contentEquals(KEY_CHECK) }.getOrDefault(false)
                if (!ok) throw SecurityException("Wrong sync passphrase")
                key
            }
            syncKey = key
            storageDir?.let {
                crypto.writeEncryptedFile(File(it, KEY_FILE), KEY_ALIAS, json.encodeToString(CachedKey(uid, b64(key.encoded))).toByteArray())
            }
            _syncState.value = SyncState.CONNECTED
        }.onFailure { fail(it) }
    }

    /** Forgets the cached sync key on this device (the passphrase is needed again). */
    fun forgetKey() {
        syncKey = null
        storageDir?.let { File(it, KEY_FILE).delete() }
        crypto.keys.deleteKey(KEY_ALIAS)
        if (backend != null) _syncState.value = SyncState.NEEDS_PASSPHRASE
    }

    /** Enable or disable sync (persisted). */
    fun setSyncEnabled(enabled: Boolean) {
        settings = settings.copy(enabled = enabled)
        saveSettings()
        if (!enabled) _syncState.value = SyncState.DISABLED
    }

    /** Uses the key/value server at [url] instead of Firestore (null = Firestore); takes effect at [initialize]. */
    fun setServerUrl(url: String?) {
        settings = settings.copy(serverUrl = url?.trim()?.takeIf { it.isNotEmpty() })
        saveSettings()
        backend = null
        _syncState.value = if (settings.enabled) SyncState.DISCONNECTED else SyncState.DISABLED
    }

    /** Sync data to cloud: merges [data] into the local copy and uploads it encrypted. */
    suspend fun syncToCloud(dataType: SyncDataType, data: Map<String, Any>): Result<SyncResult> = runCatching {
        val (b, uid, key) = requireReady()
        _syncState.value = SyncState.SYNCING
        val merged = (localData[dataType] ?: emptyMap()) + data.mapValues { it.value.toString() }
        localData[dataType] = merged
        saveLocal()
        val payload = seal(key, json.encodeToString(merged).toByteArray())
        b.put(uid, dataType, payload)
        totalBytes += payload.size
        done()
        SyncResult(success = true, timestamp = System.currentTimeMillis(), bytesTransferred = payload.size.toLong())
    }.onFailure { fail(it) }

    /** Sync data from cloud: downloads, decrypts and merges with the local copy. */
    suspend fun syncFromCloud(dataType: SyncDataType): Result<Map<String, Any>> = runCatching {
        val (b, uid, key) = requireReady()
        _syncState.value = SyncState.SYNCING
        val blob = b.get(uid, dataType)
        val remote: Map<String, String> = blob?.let {
            totalBytes += it.size
            json.decodeFromString(String(open(key, it)))
        } ?: emptyMap()
        val merged = mergeData(dataType, remote)
        saveLocal()
        done()
        merged
    }.onFailure { fail(it) }

    /** Perform full bidirectional sync of every data type. */
    suspend fun performFullSync(): Result<FullSyncResult> = runCatching {
        requireReady()
        val synced = mutableListOf<SyncDataType>()
        val failures = mutableListOf<String>()
        for (dataType in SyncDataType.values()) {
            val result = syncFromCloud(dataType).fold(onSuccess = { syncToCloud(dataType, emptyMap()) }, onFailure = { Result.failure(it) })
            if (result.isSuccess) synced += dataType else failures += "${dataType.name}: ${result.exceptionOrNull()?.message}"
        }
        _syncState.value = if (failures.isEmpty()) SyncState.CONNECTED else SyncState.ERROR
        if (failures.isNotEmpty()) _lastError.value = failures.joinToString("; ")
        FullSyncResult(success = failures.isEmpty(), syncedTypes = synced, timestamp = System.currentTimeMillis())
    }

    /** Whether records can be written now (enabled, connected and unlocked). */
    override fun isReadyForRecords(): Boolean = settings.enabled && backend != null && userId != null && syncKey != null

    /** Uploads one record ([payload] encrypted with the sync key); used by `OfflineFirstSync`. */
    override suspend fun putRecord(collection: String, id: String, payload: JsonElement): Result<Long> = runCatching {
        val (b, uid, key) = requireReady()
        val blob = seal(key, json.encodeToString(JsonElement.serializer(), payload).toByteArray())
        b.putRecord(uid, collection, id, blob)
        totalBytes += blob.size
        blob.size.toLong()
    }

    /** Deletes one record from the backend; used by `OfflineFirstSync`. */
    override suspend fun deleteRecord(collection: String, id: String): Result<Unit> = runCatching {
        val (b, uid, _) = requireReady()
        b.deleteRecord(uid, collection, id)
    }

    /** Decrypts a record blob made by [putRecord] (e.g. read back from the backend). */
    fun openRecord(blob: ByteArray): JsonElement {
        val key = syncKey ?: throw IllegalStateException("Enter the sync passphrase first")
        return json.parseToJsonElement(String(open(key, blob)))
    }

    /** Unresolved conflicts found while merging remote data, by id. */
    fun getConflicts(): Map<String, Pair<String, String>> = conflicts.mapValues { it.value.local to it.value.remote }

    /** Resolve sync conflict. */
    suspend fun resolveConflict(dataType: SyncDataType, conflictId: String, resolution: ConflictResolution): Result<Unit> = runCatching {
        val conflict = conflicts[conflictId]?.takeIf { it.dataType == dataType }
            ?: throw IllegalArgumentException("No conflict $conflictId for $dataType")
        val value = when (resolution) {
            ConflictResolution.USE_LOCAL -> conflict.local
            ConflictResolution.USE_REMOTE -> conflict.remote
            ConflictResolution.MERGE -> performIntelligentMerge(conflict)
        }
        syncToCloud(dataType, mapOf(conflict.key to value)).getOrThrow()
        conflicts.remove(conflictId)
    }

    /** Register a device in this device's list of synced devices. */
    suspend fun registerDevice(deviceName: String, deviceType: DeviceType): Result<SyncedDevice> = runCatching {
        val device = SyncedDevice(
            id = "device_${System.currentTimeMillis()}", name = deviceName, type = deviceType,
            registeredAt = System.currentTimeMillis(), lastSyncTime = null
        )
        _syncedDevices.value = _syncedDevices.value + device
        device
    }

    /** Remove a device from the list. */
    suspend fun removeDevice(deviceId: String): Result<Unit> = runCatching {
        _syncedDevices.value = _syncedDevices.value.filter { it.id != deviceId }
    }

    /** Queue operation for later sync (offline mode). */
    fun queueOperation(operation: SyncOperation) {
        _pendingOperations.value = _pendingOperations.value + operation
    }

    /** Process pending operations when connection is restored; failed ones stay queued. */
    suspend fun processPendingOperations(): Result<Int> = runCatching {
        var processed = 0
        val remaining = mutableListOf<SyncOperation>()
        for (operation in _pendingOperations.value) {
            if (executeOperation(operation).isSuccess) processed++ else remaining += operation
        }
        _pendingOperations.value = remaining
        processed
    }

    /** Get sync statistics. */
    fun getSyncStatistics(): SyncStatistics = SyncStatistics(
        enabled = settings.enabled,
        lastSyncTime = _lastSyncTime.value,
        deviceCount = _syncedDevices.value.size,
        pendingOperations = _pendingOperations.value.size,
        totalDataSynced = totalBytes
    )

    /** Files this service keeps on the device (settings, cached key, local copies). */
    fun storedFiles(): List<File> = storageDir?.listFiles()?.filter { it.isFile }.orEmpty()

    /** Deletes the local copies and the cached key on this device (cloud data is left as is). */
    fun deleteLocalData(): Int {
        val files = storedFiles().size
        localData.clear()
        conflicts.clear()
        syncKey = null
        storageDir?.listFiles()?.forEach { it.delete() }
        crypto.keys.deleteKey(KEY_ALIAS)
        crypto.keys.deleteKey(STORE_ALIAS)
        settings = Settings()
        _syncState.value = SyncState.DISABLED
        return files
    }

    /** Disconnect from cloud sync. */
    fun disconnect() {
        backend = null
        _syncState.value = SyncState.DISCONNECTED
    }

    // Private helpers

    private data class Ready(val backend: SyncBackend, val userId: String, val key: SecretKey)

    private fun requireReady(): Ready {
        if (!settings.enabled) throw IllegalStateException("Cloud sync is disabled")
        val b = backend ?: throw IllegalStateException("Cloud sync is not connected")
        val key = syncKey ?: throw IllegalStateException("Enter the sync passphrase first")
        return Ready(b, userId!!, key)
    }

    private fun done() {
        _lastSyncTime.value = System.currentTimeMillis()
        _syncState.value = SyncState.CONNECTED
        _lastError.value = null
    }

    private fun fail(e: Throwable) {
        _syncState.value = SyncState.ERROR
        _lastError.value = e.message ?: e.javaClass.simpleName
    }

    private fun seal(key: SecretKey, plain: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key) }
        return cipher.iv + cipher.doFinal(plain)
    }

    private fun open(key: SecretKey, sealed: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, sealed, 0, 12))
        }
        return cipher.doFinal(sealed, 12, sealed.size - 12)
    }

    private fun loadCachedKey(uid: String): SecretKey? {
        val dir = storageDir ?: return null
        val cached = runCatching { crypto.readEncryptedFile(File(dir, KEY_FILE), KEY_ALIAS) }.getOrNull() ?: return null
        val parsed = json.decodeFromString<CachedKey>(String(cached))
        return if (parsed.userId == uid) SecretKeySpec(unb64(parsed.key), "AES") else null
    }

    private fun loadSettings(): Settings? = storageDir?.let { File(it, SETTINGS_FILE) }?.takeIf { it.isFile }
        ?.let { runCatching { json.decodeFromString<Settings>(it.readText()) }.getOrNull() }

    private fun saveSettings() {
        val dir = storageDir ?: return
        dir.mkdirs()
        File(dir, SETTINGS_FILE).writeText(json.encodeToString(settings))
    }

    private fun loadLocal(): Map<SyncDataType, Map<String, String>>? {
        val dir = storageDir ?: return null
        return runCatching {
            crypto.readEncryptedFile(File(dir, LOCAL_FILE), STORE_ALIAS)?.let { json.decodeFromString<Map<SyncDataType, Map<String, String>>>(String(it)) }
        }.getOrNull()
    }

    private suspend fun saveLocal() = withContext(Dispatchers.IO) {
        val dir = storageDir ?: return@withContext
        crypto.writeEncryptedFile(File(dir, LOCAL_FILE), STORE_ALIAS, json.encodeToString(localData.toMap()).toByteArray())
    }

    /**
     * Key-wise merge: keys present on one side are taken; differing values are kept local and
     * recorded as conflicts for [resolveConflict].
     */
    private fun mergeData(dataType: SyncDataType, remoteData: Map<String, String>): Map<String, Any> {
        val local = localData[dataType] ?: emptyMap()
        val merged = remoteData.toMutableMap()
        for ((key, value) in local) {
            val remote = remoteData[key]
            if (remote != null && remote != value) {
                conflicts["${dataType.name}:$key"] = Conflict(dataType, key, value, remote)
            }
            merged[key] = value
        }
        localData[dataType] = merged
        return merged
    }

    /** The model reconciles both versions of the value into one. */
    private suspend fun performIntelligentMerge(conflict: Conflict): String =
        modelProvider().getOrThrow().ask(
            "Two devices edited the same synced setting differently. Merge them into a single value that " +
                "preserves the intent of both. Output only the merged value.",
            "Key: ${conflict.key}\nThis device: ${conflict.local}\nOther device: ${conflict.remote}",
            GenerationOptions(temperature = 0f, maxTokens = 256)
        ).getOrThrow().trim()

    private suspend fun executeOperation(operation: SyncOperation): Result<*> = when (operation) {
        is SyncOperation.Upload -> syncToCloud(operation.dataType, operation.data)
        is SyncOperation.Download -> syncFromCloud(operation.dataType)
        is SyncOperation.Delete -> runCatching {
            val (b, uid, key) = requireReady()
            localData[operation.dataType] = (localData[operation.dataType] ?: emptyMap()) - operation.id
            saveLocal()
            b.put(uid, operation.dataType, seal(key, json.encodeToString(localData[operation.dataType]!!).toByteArray()))
        }
    }

    private companion object {
        const val SETTINGS_FILE = "settings.json"
        const val KEY_FILE = "sync_key.enc"
        const val LOCAL_FILE = "local.enc"
        const val KEY_ALIAS = "togai_sync_key"
        const val STORE_ALIAS = "togai_sync_store"
        val KEY_CHECK = "togai-sync-key-check-v1".toByteArray()

        fun deriveKey(passphrase: String, salt: ByteArray, iterations: Int): SecretKey {
            val raw = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
                .generateSecret(PBEKeySpec(passphrase.toCharArray(), salt, iterations, 256)).encoded
            return SecretKeySpec(raw, "AES")
        }

        fun b64(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)
        fun unb64(s: String): ByteArray = Base64.getDecoder().decode(s)
    }
}

// Data classes

/** A device registered for sync. */
data class SyncedDevice(
    val id: String,
    val name: String,
    val type: DeviceType,
    val registeredAt: Long,
    val lastSyncTime: Long?
)

/** Kind of device. */
enum class DeviceType {
    PHONE,
    TABLET,
    DESKTOP,
    WEB
}

/** What is synced; each type is one encrypted blob in the backend. */
enum class SyncDataType {
    PREFERENCES,
    CHAT_HISTORY,
    CHARACTERS,
    WORKFLOWS,
    DOCUMENTS,
    CUSTOM
}

/** An operation queued while offline. */
sealed class SyncOperation {
    /** Upload [data] into [dataType]. */
    data class Upload(val dataType: SyncDataType, val data: Map<String, Any>) : SyncOperation()
    /** Download [dataType]. */
    data class Download(val dataType: SyncDataType) : SyncOperation()
    /** Delete key [id] from [dataType]. */
    data class Delete(val dataType: SyncDataType, val id: String) : SyncOperation()
}

/** Outcome of one upload. */
data class SyncResult(
    val success: Boolean,
    val timestamp: Long,
    val bytesTransferred: Long = 0L
)

/** Outcome of a full sync. */
data class FullSyncResult(
    val success: Boolean,
    val syncedTypes: List<SyncDataType>,
    val timestamp: Long
)

/** How to resolve a conflict. */
enum class ConflictResolution {
    USE_LOCAL,
    USE_REMOTE,
    MERGE
}

/** Sync state. */
enum class SyncState {
    DISABLED,
    DISCONNECTED,
    CONNECTING,
    /** Connected, but the sync passphrase hasn't been entered on this device. */
    NEEDS_PASSPHRASE,
    CONNECTED,
    SYNCING,
    ERROR
}

/** Sync statistics. */
data class SyncStatistics(
    val enabled: Boolean,
    val lastSyncTime: Long?,
    val deviceCount: Int,
    val pendingOperations: Int,
    val totalDataSynced: Long
)
