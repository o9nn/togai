package org.ninelym.togai.sync

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.ninelym.layla.cloud.CloudSyncService
import org.ninelym.testing.KeyValueHttpServer
import org.ninelym.togai.security.InMemoryJcaKeys
import org.ninelym.togai.security.KeyStoreCrypto
import org.robolectric.RobolectricTestRunner
import java.nio.file.Files

/** Queue bookkeeping of [OfflineFirstSync] and delivery through [CloudSyncService]. */
@RunWith(RobolectricTestRunner::class)
class OfflineFirstSyncTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val dir = Files.createTempDirectory("queue").toFile()
    private val crypto = KeyStoreCrypto(InMemoryJcaKeys())
    private var online = true

    private fun queue() = OfflineFirstSync(context, dir, crypto, onlineCheck = { online }, scheduleWork = false)

    @Serializable
    data class Note(val title: String, val tags: List<String>)

    private class FakeSink(var ready: Boolean = true, var failing: Boolean = false) : RecordSink {
        val put = mutableListOf<Pair<String, JsonElement>>()
        val deleted = mutableListOf<String>()
        override fun isReadyForRecords() = ready
        override suspend fun putRecord(collection: String, id: String, payload: JsonElement): Result<Long> =
            if (failing) Result.failure(IllegalStateException("HTTP 500")) else Result.success(1L).also { put += "$collection/$id" to payload }
        override suspend fun deleteRecord(collection: String, id: String): Result<Unit> =
            if (failing) Result.failure(IllegalStateException("HTTP 500")) else Result.success(Unit).also { deleted += "$collection/$id" }
    }

    @Test
    fun `typed payloads are queued, persisted encrypted and delivered in order`(): Unit = runBlocking {
        val sink = FakeSink(ready = false)
        val first = queue().apply { initialize(sink) }
        first.create("notes", Note("Groceries", listOf("home")), id = "n1")
        first.delete("notes", "n0")
        assertFalse(dir.walkTopDown().filter { it.isFile }.any { String(it.readBytes(), Charsets.ISO_8859_1).contains("Groceries") })

        // Not ready: nothing is attempted and no retry is used up
        assertEquals(OfflineFirstSync.SyncStatus.WAITING, first.sync().status)
        assertTrue(first.pending.all { it.retryCount == 0 })

        // A restarted queue reloads the items and delivers them once sync is ready
        sink.ready = true
        val second = queue().apply { initialize(sink) }
        assertEquals(2, second.pending.size)
        assertEquals(OfflineFirstSync.SyncStatus.SUCCESS, second.sync().status)
        assertEquals("notes/n1", sink.put.single().first)
        assertEquals(JsonPrimitive("Groceries"), (sink.put.single().second as JsonObject)["title"])
        assertEquals(listOf("notes/n0"), sink.deleted)
        assertTrue(second.pending.isEmpty())
    }

    @Test
    fun `failing items count retries and are dropped at the limit, offline waits`(): Unit = runBlocking {
        val sink = FakeSink(failing = true)
        val q = queue().apply { initialize(sink) }
        q.create("notes", Note("x", emptyList()), id = "bad")
        online = false
        assertEquals(OfflineFirstSync.SyncStatus.WAITING, q.sync().status)
        online = true
        q.sync(); assertEquals(1, q.pending.single().retryCount)
        q.sync(); assertEquals(2, q.pending.single().retryCount)
        val state = q.sync()
        assertTrue(q.pending.isEmpty())
        assertEquals(1, state.droppedCount)
        assertEquals("HTTP 500", state.error)
    }

    @Test
    fun `records reach the sync server encrypted with the sync key`(): Unit = runBlocking {
        KeyValueHttpServer().use { server ->
            val cloud = CloudSyncService(serverUrl = server.url, crypto = crypto, storageDir = Files.createTempDirectory("s").toFile(), kdfIterations = 1_000)
            cloud.setSyncEnabled(true)
            cloud.initialize("me").getOrThrow()
            val q = queue().apply { initialize(cloud) }
            q.create("notes", Note("secret plan", listOf("a")), id = "n9")
            assertEquals(OfflineFirstSync.SyncStatus.WAITING, q.sync().status) // no passphrase yet
            cloud.unlock("my passphrase").getOrThrow()
            assertEquals(OfflineFirstSync.SyncStatus.SUCCESS, q.sync().status)
            val blob = server.stored.getValue("/me/records/notes/n9")
            assertFalse(String(blob, Charsets.ISO_8859_1).contains("secret plan"))
            assertEquals(JsonPrimitive("secret plan"), (cloud.openRecord(blob) as JsonObject)["title"])
        }
    }
}
