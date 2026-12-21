package org.ninelym.layla.cloud

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.ninelym.testing.KeyValueHttpServer
import org.ninelym.togai.security.InMemoryJcaKeys
import org.ninelym.togai.security.KeyStoreCrypto
import java.nio.file.Files

/**
 * End-to-end encrypted sync between two "devices" through a real HTTP key/value server: the key
 * comes from the passphrase and the salt stored on the server, so a second device can decrypt.
 */
class CloudSyncServiceTest {
    private val server = KeyValueHttpServer()

    private class Device {
        val dir = Files.createTempDirectory("sync").toFile()
        val keys = InMemoryJcaKeys()
        fun service(url: String?) = CloudSyncService(serverUrl = url, crypto = KeyStoreCrypto(keys), storageDir = dir, kdfIterations = 2_000)
    }

    @After
    fun tearDown() = server.close()

    @Test
    fun `a second device with the passphrase decrypts what the first uploaded`(): Unit = runBlocking {
        val phone = Device().service(server.url)
        phone.setSyncEnabled(true)
        phone.initialize("user-1").getOrThrow()
        assertEquals(SyncState.NEEDS_PASSPHRASE, phone.syncState.value)
        assertTrue(phone.syncToCloud(SyncDataType.PREFERENCES, mapOf("theme" to "x")).isFailure) // no key yet
        phone.unlock("correct horse battery").getOrThrow()
        phone.syncToCloud(SyncDataType.PREFERENCES, mapOf("theme" to "midnight-blue")).getOrThrow()
        server.stored.values.forEach { assertFalse(String(it, Charsets.ISO_8859_1).contains("midnight-blue")) }

        val tablet = Device().service(server.url)
        tablet.setSyncEnabled(true)
        tablet.initialize("user-1").getOrThrow()
        assertTrue(tablet.unlock("wrong passphrase!").exceptionOrNull() is SecurityException)
        tablet.unlock("correct horse battery").getOrThrow()
        assertEquals("midnight-blue", tablet.syncFromCloud(SyncDataType.PREFERENCES).getOrThrow()["theme"])
    }

    @Test
    fun `the derived key is cached so a restart decrypts without the passphrase`(): Unit = runBlocking {
        val device = Device()
        device.service(server.url).apply {
            setSyncEnabled(true)
            initialize("user-2").getOrThrow()
            unlock("passphrase-123").getOrThrow()
            syncToCloud(SyncDataType.CHARACTERS, mapOf("toga" to "custom")).getOrThrow()
        }
        // Restart: settings (enabled, server) and the cached key come back from storage
        val restarted = device.service(null)
        assertTrue(restarted.isEnabled)
        restarted.initialize("user-2").getOrThrow()
        assertEquals(SyncState.CONNECTED, restarted.syncState.value)
        assertEquals("custom", restarted.syncFromCloud(SyncDataType.CHARACTERS).getOrThrow()["toga"])

        // A different user on the same device doesn't get that key
        restarted.initialize("someone-else").getOrThrow()
        assertEquals(SyncState.NEEDS_PASSPHRASE, restarted.syncState.value)
    }

    @Test
    fun `records are uploaded encrypted and deleted`(): Unit = runBlocking {
        val sync = Device().service(server.url)
        sync.setSyncEnabled(true)
        sync.initialize("u").getOrThrow()
        assertFalse(sync.isReadyForRecords())
        sync.unlock("passphrase-xyz").getOrThrow()
        assertTrue(sync.isReadyForRecords())
        sync.putRecord("notes", "n1", buildJsonObject { put("text", "buy milk") }).getOrThrow()
        val blob = server.stored.getValue("/u/records/notes/n1")
        assertFalse(String(blob, Charsets.ISO_8859_1).contains("buy milk"))
        assertEquals(JsonPrimitive("buy milk"), (sync.openRecord(blob) as kotlinx.serialization.json.JsonObject)["text"])
        sync.deleteRecord("notes", "n1").getOrThrow()
        assertFalse(server.stored.containsKey("/u/records/notes/n1"))
    }

    @Test
    fun `without a backend sync fails clearly, Firestore requires the matching Firebase user`(): Unit = runBlocking {
        val none = Device().service(null)
        none.setSyncEnabled(true)
        assertTrue(none.initialize("u").exceptionOrNull()!!.message!!.contains("No sync backend"))

        val firestore = FirestoreSyncBackend(firestore = { error("not used") }, currentUid = { null })
        assertTrue(runCatching { firestore.connect("u") }.exceptionOrNull()!!.message!!.contains("Sign in"))
        val other = FirestoreSyncBackend(firestore = { error("not used") }, currentUid = { "v" })
        assertTrue(runCatching { other.connect("u") }.isFailure)
        FirestoreSyncBackend(firestore = { error("not used") }, currentUid = { "u" }).connect("u")
    }
}
