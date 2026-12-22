package org.ninelym.layla.privacy

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.ninelym.layla.chat.ChatDatabase
import org.ninelym.layla.chat.ChatService
import org.ninelym.layla.inference.LaylaInferenceService
import org.ninelym.togai.security.InMemoryJcaKeys
import org.ninelym.togai.security.KeyStoreCrypto
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.nio.file.Files
import kotlin.math.abs

/** Status from real configuration, store-backed export/deletion and differential privacy. */
@RunWith(RobolectricTestRunner::class)
class PrivacyEnhancementServiceTest {

    private class MemoryStore(override val name: String, override val encryptedAtRest: Boolean, var items: Int) : PersonalDataStore {
        override val category = DataCategory.DOCUMENTS
        override val purpose = "test"
        override fun files() = emptyList<File>()
        override suspend fun inventory() = StoreInventory(items, 0, "$items items")
        override suspend fun export(): JsonElement = JsonPrimitive("contents of $name")
        override suspend fun deleteAll() = items.also { items = 0 }
    }

    @Test
    fun `local and remote endpoints are told apart`() {
        listOf("http://127.0.0.1:11434/v1", "http://localhost:8080", "http://192.168.1.20:8080/v1", "http://10.0.2.2:1234",
            "http://172.16.5.4", "http://[::1]:8080", "http://llm.local:8080", "http://[fd00::1]:80").forEach {
            assertTrue(it, PrivacyEnhancementService.isLocalEndpoint(it))
        }
        listOf("https://api.openai.com/v1", "http://8.8.8.8", "https://example.com", "http://172.32.0.1", "not a url").forEach {
            assertFalse(it, PrivacyEnhancementService.isLocalEndpoint(it))
        }
    }

    @Test
    fun `status follows the configuration and the stores`(): Unit = runBlocking {
        var config = PrivacyConfig(modelEndpoints = mapOf("chat" to "http://127.0.0.1:11434/v1"), localAnalyticsEnabled = true)
        val privacy = PrivacyEnhancementService(configProvider = { config })
        privacy.registerStore(MemoryStore("Encrypted", true, 3))
        val local = privacy.refreshStatus()
        assertTrue(local.localProcessingOnly)
        assertTrue(local.dataEncryptionEnabled)
        assertFalse(local.analyticsDisabled)
        assertEquals(0, local.thirdPartyServicesCount)

        privacy.registerStore(MemoryStore("Plain", false, 2))
        config = config.copy(
            modelEndpoints = mapOf("chat" to "https://api.example.com/v1", "vision" to "https://api.example.com/v1"),
            externalServices = listOf(ThirdPartyService("Sync server https://sync.example", "sync"))
        )
        val remote = privacy.refreshStatus()
        assertFalse(remote.localProcessingOnly)
        assertFalse(remote.dataEncryptionEnabled)
        assertEquals(listOf("Plain"), remote.unencryptedStores)
        assertEquals(2, remote.thirdPartyServicesCount) // one host, plus the sync server
        assertEquals(5, remote.totalDataPoints)
    }

    @Test
    fun `export and delete act on the stores, the audit log persists encrypted`(): Unit = runBlocking {
        val audit = File(Files.createTempDirectory("p").toFile(), "audit.enc")
        val crypto = KeyStoreCrypto(InMemoryJcaKeys())
        val privacy = PrivacyEnhancementService(auditFile = audit, crypto = crypto)
        val a = MemoryStore("A", true, 4)
        val b = MemoryStore("B", false, 1)
        privacy.registerStore(a); privacy.registerStore(b)

        val export = Json.parseToJsonElement(privacy.exportData().content).jsonObject
        val stores = export["stores"]!!.jsonArray.map { it.jsonObject }
        assertEquals(listOf("contents of A", "contents of B"), stores.map { it["data"]!!.jsonPrimitive.content })

        val result = privacy.deleteAllData()
        assertTrue(result.success)
        assertEquals(5, result.deletedCount)
        assertEquals(0, a.items + b.items)

        assertFalse(String(audit.readBytes(), Charsets.ISO_8859_1).contains("deleted"))
        val reloaded = PrivacyEnhancementService(auditFile = audit, crypto = crypto)
        assertTrue(reloaded.getAuditLog(action = PrivacyAction.DATA_DELETED).isNotEmpty())
    }

    @Test
    fun `chat history is deleted through the chat service`(): Unit = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = ChatDatabase.inMemory(context)
        val chat = ChatService(LaylaInferenceService({ Result.failure(IllegalStateException("no model")) }), db.chatDao())
        chat.awaitLoaded()
        chat.createConversation("one"); chat.createConversation("two")
        val store = ChatDataStore(chat, null)
        assertEquals(2, store.inventory().itemCount)
        assertEquals(2, store.export().jsonArray.size)
        assertEquals(2, store.deleteAll())
        assertTrue(chat.getAllConversations().isEmpty())
        chat.shutdown(); db.close()
    }

    @Test
    fun `other app files covers unclaimed files only`(): Unit = runBlocking {
        val root = Files.createTempDirectory("files").toFile()
        val claimedDir = File(root, "auth").apply { mkdirs() }
        File(claimedDir, "accounts.enc").writeText("x")
        val other = File(root, "memories.db").apply { writeText("y") }
        val store = OtherAppFilesStore(listOf(root), claimed = { setOf(claimedDir) })
        assertEquals(listOf(other), store.files())
        assertEquals(1, store.deleteAll())
        assertFalse(other.exists())
        assertTrue(File(claimedDir, "accounts.enc").exists())
    }

    @Test
    fun `Laplace noise scales with sensitivity over epsilon`() {
        val privacy = PrivacyEnhancementService()
        fun meanAbsNoise(sensitivity: Double) = (1..20_000).map { abs(privacy.applyDifferentialPrivacy(0.0, epsilon = 0.5, sensitivity = sensitivity)) }.average()
        // E|Laplace(b)| = b = sensitivity / epsilon
        assertEquals(2.0, meanAbsNoise(1.0), 0.15)
        assertEquals(20.0, meanAbsNoise(10.0), 1.5)
        assertTrue(runCatching { privacy.applyDifferentialPrivacy(1.0, epsilon = 0.0) }.isFailure)
        assertTrue(privacy.applyDifferentialPrivacyToCount(0) >= 0)
    }
}
