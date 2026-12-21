package org.ninelym.togai.sync

import android.content.Context
import androidx.work.*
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
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.encodeToJsonElement
import org.ninelym.togai.security.KeyStoreCrypto
import org.ninelym.togai.util.ErrorHandler
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Where [OfflineFirstSync] delivers queued records: the app's `CloudSyncService`, which encrypts
 * each payload with the sync key and writes it to the user's sync backend.
 */
interface RecordSink {
    /** Whether records can be delivered now (sync enabled, connected and the passphrase entered). */
    fun isReadyForRecords(): Boolean

    /** Uploads (creates or replaces) record [id] of [collection]. */
    suspend fun putRecord(collection: String, id: String, payload: JsonElement): Result<Long>

    /** Deletes record [id] of [collection]. */
    suspend fun deleteRecord(collection: String, id: String): Result<Unit>
}

/**
 * Offline-first record queue: changes are queued (encrypted on disk under filesDir), and
 * delivered to the [RecordSink] when the device is online and sync is ready — immediately, and
 * by a periodic WorkManager job. Items that fail are retried up to [MAX_RETRIES] times; while
 * sync isn't ready (disabled, no passphrase) items wait without using up retries.
 */
class OfflineFirstSync internal constructor(
    private val context: Context,
    private val storageDir: File = File(context.filesDir, "sync_queue"),
    private val crypto: KeyStoreCrypto = KeyStoreCrypto.default(),
    private val onlineCheck: () -> Boolean = { isOnline(context) },
    private val scheduleWork: Boolean = true
) {

    companion object {
        private const val TAG = "OfflineFirstSync"
        private const val SYNC_WORK_NAME = "togai_sync_work"
        private const val SYNC_INTERVAL_MINUTES = 15L
        private const val QUEUE_FILE = "queue.enc"
        private const val QUEUE_ALIAS = "togai_sync_queue"

        /** Attempts after which a failing item is dropped. */
        const val MAX_RETRIES = 3

        @Volatile
        private var instance: OfflineFirstSync? = null

        /** The process-wide queue. */
        fun getInstance(context: Context): OfflineFirstSync {
            return instance ?: synchronized(this) {
                instance ?: OfflineFirstSync(context.applicationContext).also { instance = it }
            }
        }

        private fun isOnline(context: Context): Boolean {
            val connectivityManager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
            val network = connectivityManager.activeNetwork ?: return false
            val capabilities = connectivityManager.getNetworkCapabilities(network) ?: return false
            return capabilities.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
        }
    }

    /** Sync operation types. */
    enum class SyncOperation {
        CREATE,
        UPDATE,
        DELETE
    }

    /** Sync status. */
    enum class SyncStatus {
        IDLE,
        SYNCING,
        SUCCESS,
        /** Items are queued but sync isn't ready (disabled, offline or no passphrase). */
        WAITING,
        ERROR
    }

    /** A queued change. [seq] orders items and identifies one queued change. */
    @Serializable
    data class PendingSyncItem(
        val seq: Long,
        val id: String,
        val entityType: String,
        val operation: String,
        val payload: JsonElement,
        val timestamp: Long,
        val retryCount: Int = 0,
        val lastError: String? = null
    )

    /** Sync state. */
    data class SyncState(
        val status: SyncStatus = SyncStatus.IDLE,
        val pendingCount: Int = 0,
        val lastSyncTime: Long = 0,
        val error: String? = null,
        /** Items dropped after [MAX_RETRIES] failures since start. */
        val droppedCount: Int = 0
    )

    private val _syncState = MutableStateFlow(SyncState())

    /** Queue state. */
    val syncState: StateFlow<SyncState> = _syncState.asStateFlow()

    private val pendingOperations = mutableListOf<PendingSyncItem>()
    private val lock = Mutex()
    private var nextSeq = 1L
    private var sink: RecordSink? = null
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    /** Snapshot of the queue. */
    val pending: List<PendingSyncItem> get() = synchronized(pendingOperations) { pendingOperations.toList() }

    /**
     * Loads the queue, connects it to [sink] and schedules the periodic sync job (when
     * WorkManager is available). Called from `TogaiApplication`.
     */
    fun initialize(sink: RecordSink) {
        this.sink = sink
        loadPendingOperations()
        if (scheduleWork) schedulePeriodicSync()
        ErrorHandler.logInfo(TAG, "OfflineFirstSync initialized with ${pendingOperations.size} pending operations")
    }

    /** Queue a change with a JSON [payload]; delivered on the next sync. */
    suspend fun queueOperation(
        entityType: String,
        operation: SyncOperation,
        payload: JsonElement,
        id: String = UUID.randomUUID().toString()
    ) = withContext(Dispatchers.IO) {
        lock.withLock {
            val item = PendingSyncItem(
                seq = nextSeq++, id = id, entityType = entityType, operation = operation.name,
                payload = payload, timestamp = System.currentTimeMillis()
            )
            synchronized(pendingOperations) { pendingOperations.add(item) }
            savePendingOperations()
            updateSyncState(pendingCount = pendingOperations.size)
        }
        if (scheduleWork && onlineCheck() && sink?.isReadyForRecords() == true) triggerSync()
    }

    /**
     * Delivers queued items in order. Each success removes that item; each failure increments its
     * retry count and drops it at [MAX_RETRIES]. Nothing is attempted while offline or while the
     * sink isn't ready.
     */
    suspend fun sync(): SyncState = withContext(Dispatchers.IO) {
        lock.withLock {
            val target = sink
            when {
                pendingOperations.isEmpty() -> return@withLock updateSyncState(status = SyncStatus.IDLE, pendingCount = 0)
                target == null || !target.isReadyForRecords() ->
                    return@withLock updateSyncState(status = SyncStatus.WAITING, error = "Cloud sync isn't set up; ${pendingOperations.size} changes are waiting")
                !onlineCheck() -> return@withLock updateSyncState(status = SyncStatus.WAITING, error = "Offline")
            }
            updateSyncState(status = SyncStatus.SYNCING)
            var failures = 0
            var dropped = 0
            var lastError: String? = null
            for (item in pending) {
                val result = deliver(target!!, item)
                synchronized(pendingOperations) {
                    val index = pendingOperations.indexOfFirst { it.seq == item.seq }
                    if (index < 0) return@synchronized
                    if (result.isSuccess) {
                        pendingOperations.removeAt(index)
                    } else {
                        failures++
                        lastError = result.exceptionOrNull()?.message
                        val updated = item.copy(retryCount = item.retryCount + 1, lastError = lastError)
                        if (updated.retryCount >= MAX_RETRIES) {
                            pendingOperations.removeAt(index)
                            dropped++
                            ErrorHandler.logError(TAG, "Dropping ${item.entityType}/${item.id} after $MAX_RETRIES failed attempts: $lastError")
                        } else {
                            pendingOperations[index] = updated
                        }
                    }
                }
            }
            savePendingOperations()
            updateSyncState(
                status = if (failures == 0) SyncStatus.SUCCESS else SyncStatus.ERROR,
                pendingCount = pendingOperations.size,
                lastSyncTime = System.currentTimeMillis(),
                error = lastError,
                droppedDelta = dropped
            )
        }
    }

    private suspend fun deliver(target: RecordSink, item: PendingSyncItem): Result<*> = try {
        when (SyncOperation.valueOf(item.operation)) {
            SyncOperation.CREATE, SyncOperation.UPDATE -> target.putRecord(item.entityType, item.id, item.payload)
            SyncOperation.DELETE -> target.deleteRecord(item.entityType, item.id)
        }
    } catch (e: Exception) {
        Result.failure<Unit>(e)
    }

    /** Enqueues an immediate sync job (needs network). */
    fun triggerSync() {
        runCatching {
            val request = OneTimeWorkRequestBuilder<SyncWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork("immediate_sync", ExistingWorkPolicy.REPLACE, request)
        }.onFailure { ErrorHandler.logError(TAG, "Could not enqueue sync", it as? Exception ?: Exception(it)) }
    }

    private fun schedulePeriodicSync() {
        runCatching {
            val request = PeriodicWorkRequestBuilder<SyncWorker>(SYNC_INTERVAL_MINUTES, TimeUnit.MINUTES)
                .setConstraints(
                    Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).setRequiresBatteryNotLow(true).build()
                )
                .build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(SYNC_WORK_NAME, ExistingPeriodicWorkPolicy.KEEP, request)
        }.onFailure { ErrorHandler.logError(TAG, "WorkManager unavailable; queued changes sync while the app runs", it as? Exception ?: Exception(it)) }
    }

    private fun loadPendingOperations() {
        try {
            val bytes = crypto.readEncryptedFile(File(storageDir, QUEUE_FILE), QUEUE_ALIAS) ?: return
            val items = json.decodeFromString<List<PendingSyncItem>>(String(bytes))
            synchronized(pendingOperations) {
                pendingOperations.clear()
                pendingOperations.addAll(items)
            }
            nextSeq = (items.maxOfOrNull { it.seq } ?: 0) + 1
            updateSyncState(pendingCount = items.size)
        } catch (e: Exception) {
            ErrorHandler.logError(TAG, "Failed to load pending operations", e)
        }
    }

    private fun savePendingOperations() {
        val snapshot = pending
        crypto.writeEncryptedFile(File(storageDir, QUEUE_FILE), QUEUE_ALIAS, json.encodeToString(snapshot).toByteArray())
    }

    /** Deletes every queued change (privacy "delete all data"). */
    suspend fun clear(): Int = lock.withLock {
        val count = synchronized(pendingOperations) { pendingOperations.size.also { pendingOperations.clear() } }
        File(storageDir, QUEUE_FILE).delete()
        updateSyncState(status = SyncStatus.IDLE, pendingCount = 0)
        count
    }

    private fun updateSyncState(
        status: SyncStatus? = null,
        pendingCount: Int? = null,
        lastSyncTime: Long? = null,
        error: String? = null,
        droppedDelta: Int = 0
    ): SyncState {
        _syncState.value = _syncState.value.copy(
            status = status ?: _syncState.value.status,
            pendingCount = pendingCount ?: _syncState.value.pendingCount,
            lastSyncTime = lastSyncTime ?: _syncState.value.lastSyncTime,
            error = error,
            droppedCount = _syncState.value.droppedCount + droppedDelta
        )
        return _syncState.value
    }
}

/** Background sync worker: delivers the queue; retries later if sync failed. */
class SyncWorker(
    context: Context,
    params: WorkerParameters
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        return try {
            val state = OfflineFirstSync.getInstance(applicationContext).sync()
            if (state.status == OfflineFirstSync.SyncStatus.ERROR) Result.retry() else Result.success()
        } catch (e: Exception) {
            ErrorHandler.logError("SyncWorker", "Sync work failed", e)
            Result.retry()
        }
    }
}

/** Queue creation of a `@Serializable` [data] value as record [id] of [entityType]. */
suspend inline fun <reified T> OfflineFirstSync.create(entityType: String, data: T, id: String = UUID.randomUUID().toString()) =
    queueOperation(entityType, OfflineFirstSync.SyncOperation.CREATE, Json.encodeToJsonElement(data), id)

/** Queue an update of record [id] of [entityType] to the `@Serializable` [data]. */
suspend inline fun <reified T> OfflineFirstSync.update(entityType: String, id: String, data: T) =
    queueOperation(entityType, OfflineFirstSync.SyncOperation.UPDATE, Json.encodeToJsonElement(data), id)

/** Queue deletion of record [id] of [entityType]. */
suspend fun OfflineFirstSync.delete(entityType: String, id: String) =
    queueOperation(entityType, OfflineFirstSync.SyncOperation.DELETE, JsonNull, id)
