package org.ninelym.layla.privacy

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.ninelym.layla.analytics.AnalyticsMonitoringService
import org.ninelym.layla.auth.AuthenticationService
import org.ninelym.layla.chat.ChatService
import org.ninelym.layla.cloud.CloudSyncService
import java.io.File

/** What a [PersonalDataStore] currently holds. */
data class StoreInventory(
    /** Number of items (conversations, accounts, records, files...). */
    val itemCount: Int,
    /** Bytes on disk. */
    val bytes: Long,
    /** Short description of the items, e.g. "3 conversations, 41 messages". */
    val summary: String
)

/**
 * A place where the app keeps the user's data. The privacy dashboard lists every registered
 * store with its real inventory, and "export" / "delete all" act on the stores themselves.
 */
interface PersonalDataStore {
    /** Display name. */
    val name: String

    /** What kind of data it holds. */
    val category: DataCategory

    /** Why the data is kept. */
    val purpose: String

    /** Whether the data is encrypted at rest. */
    val encryptedAtRest: Boolean

    /** Files that make up the store (so the catch-all store doesn't list them twice). */
    fun files(): List<File>

    /** What the store holds now. */
    suspend fun inventory(): StoreInventory

    /** The store's contents as JSON, for the user's data export. */
    suspend fun export(): JsonElement

    /** Deletes everything in the store; returns how many items were deleted. */
    suspend fun deleteAll(): Int
}

internal fun sizeOf(files: List<File>): Long = files.sumOf { f -> if (f.isDirectory) f.walkTopDown().filter { it.isFile }.sumOf { it.length() } else f.length() }

/** Room database files: the db plus its -wal / -shm / -journal companions. */
internal fun databaseFiles(db: File?): List<File> =
    if (db == null) emptyList() else listOf(db, File(db.path + "-wal"), File(db.path + "-shm"), File(db.path + "-journal")).filter { it.exists() }

/** Chat conversations and messages ([ChatService], persisted in `chat.db`). */
class ChatDataStore(private val chat: ChatService, private val databaseFile: File?) : PersonalDataStore {
    override val name = "Chat history"
    override val category = DataCategory.CHAT_HISTORY
    override val purpose = "Conversations with the characters, kept so you can continue them"
    override val encryptedAtRest = false // Room/SQLite without SQLCipher; protected by Android's app sandbox and file-based encryption

    override fun files() = databaseFiles(databaseFile)

    override suspend fun inventory(): StoreInventory {
        chat.awaitLoaded()
        val conversations = chat.getAllConversations()
        val messages = conversations.sumOf { it.messages.size }
        return StoreInventory(conversations.size, sizeOf(files()), "${conversations.size} conversations, $messages messages")
    }

    override suspend fun export(): JsonElement {
        chat.awaitLoaded()
        return buildJsonArray {
            chat.getAllConversations().forEach { c ->
                add(buildJsonObject {
                    put("id", c.id); put("title", c.title); put("character", c.characterId); put("createdAt", c.createdAt)
                    put("messages", JsonArray(c.messages.map { m ->
                        buildJsonObject {
                            put("role", m.role.name); put("content", m.content); put("timestamp", m.timestamp); put("state", m.state.name)
                            m.error?.let { put("error", it) }
                        }
                    }))
                })
            }
        }
    }

    override suspend fun deleteAll(): Int {
        chat.awaitLoaded()
        val ids = chat.getAllConversations().map { it.id }
        ids.forEach { chat.deleteConversation(it) }
        chat.flush()
        return ids.size
    }
}

/** Local accounts and the saved session ([AuthenticationService]), Keystore-encrypted. */
class AccountDataStore(private val auth: AuthenticationService) : PersonalDataStore {
    override val name = "Accounts and sign-in"
    override val category = DataCategory.ACCOUNT
    override val purpose = "Signing in: local accounts (PBKDF2 password hashes) and the current session"
    override val encryptedAtRest = true

    override fun files() = auth.storedFiles()

    override suspend fun inventory(): StoreInventory {
        val accounts = auth.localAccountCount()
        val signedIn = auth.currentUser.value?.let { "signed in as ${it.email.ifBlank { it.name }}" } ?: "not signed in"
        return StoreInventory(accounts + if (auth.currentUser.value != null) 1 else 0, sizeOf(files()), "$accounts local accounts, $signedIn")
    }

    override suspend fun export(): JsonElement = buildJsonObject {
        put("localAccounts", auth.localAccountCount())
        auth.currentUser.value?.let { u ->
            put("currentUser", buildJsonObject {
                put("id", u.id); put("email", u.email); put("name", u.name); put("createdAt", u.createdAt)
                u.oauthProvider?.let { put("provider", it.firebaseId) }
            })
        }
        put("biometricLock", auth.biometricLockEnabled)
    }

    override suspend fun deleteAll(): Int = auth.deleteAllData().getOrThrow()
}

/** Usage analytics ([AnalyticsMonitoringService], `analytics.db`); local only. */
class AnalyticsDataStore(
    private val analytics: AnalyticsMonitoringService,
    private val databaseFile: File?,
    private val settingsFile: File?
) : PersonalDataStore {
    override val name = "Usage analytics"
    override val category = DataCategory.USAGE_ANALYTICS
    override val purpose = "On-device usage, error and performance statistics (never uploaded unless you opt in)"
    override val encryptedAtRest = false

    override fun files() = databaseFiles(databaseFile) + listOfNotNull(settingsFile?.takeIf { it.isFile })

    override suspend fun inventory(): StoreInventory {
        analytics.awaitLoaded()
        val count = analytics.storedRecordCount()
        return StoreInventory(count, sizeOf(files()), "$count events, errors, metrics and sessions")
    }

    override suspend fun export(): JsonElement = kotlinx.serialization.json.Json.parseToJsonElement(analytics.exportJson())

    override suspend fun deleteAll(): Int {
        analytics.awaitLoaded()
        return analytics.clearAll()
    }
}

/** Cloud-sync settings, cached key, local copies and the offline queue on this device. */
class SyncDataStore(
    private val sync: CloudSyncService,
    private val queueFiles: () -> List<File> = { emptyList() },
    private val clearQueue: suspend () -> Int = { 0 }
) : PersonalDataStore {
    override val name = "Cloud sync (this device)"
    override val category = DataCategory.SYNC
    override val purpose = "Encrypted copies of synced data and changes waiting to upload"
    override val encryptedAtRest = true

    override fun files() = sync.storedFiles() + queueFiles()

    override suspend fun inventory(): StoreInventory {
        val files = files()
        return StoreInventory(files.size, sizeOf(files), if (sync.isEnabled) "sync on via ${sync.backendName ?: "(not connected)"}" else "sync off")
    }

    override suspend fun export(): JsonElement = buildJsonObject {
        put("enabled", sync.isEnabled)
        sync.serverUrl?.let { put("serverUrl", it) }
        put("files", JsonArray(files().map { JsonPrimitive(it.name) }))
    }

    override suspend fun deleteAll(): Int = clearQueue() + sync.deleteLocalData()
}

/**
 * Every other file in the app's private storage (filesDir and databases) that no other store
 * claims, e.g. other features' databases and caches. Export lists them; delete removes them.
 */
class OtherAppFilesStore(
    private val roots: List<File>,
    private val claimed: () -> Set<File>,
    /** Deletes a database by name through the platform (closes nothing; Room reopens on next use). */
    private val deleteDatabase: (File) -> Boolean = { it.delete() }
) : PersonalDataStore {
    override val name = "Other app files"
    override val category = DataCategory.OTHER
    override val purpose = "Data other features keep in the app's private storage"
    override val encryptedAtRest = false

    override fun files(): List<File> {
        val taken = claimed().map { it.absoluteFile }.toSet()
        return roots.filter { it.isDirectory }.flatMap { root ->
            root.walkTopDown().filter { it.isFile && it.absoluteFile !in taken && taken.none { c -> c.isDirectory && it.startsWith(c) } }.toList()
        }
    }

    override suspend fun inventory(): StoreInventory {
        val files = files()
        return StoreInventory(files.size, sizeOf(files), files.take(8).joinToString { it.name } + if (files.size > 8) ", ..." else "")
    }

    override suspend fun export(): JsonElement = buildJsonArray {
        files().forEach { f -> add(buildJsonObject { put("path", f.path); put("bytes", f.length()) }) }
    }

    override suspend fun deleteAll(): Int = files().count { f -> if (f.extension == "db") deleteDatabase(f) else f.delete() }
}
