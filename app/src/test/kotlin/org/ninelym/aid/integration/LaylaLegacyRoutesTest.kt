package org.ninelym.aid.integration

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.ninelym.aid.core.AIDErrorCode
import org.ninelym.aid.core.AIDResult
import org.ninelym.layla.LaylaAssistant
import org.robolectric.RobolectricTestRunner

/**
 * Route-table tests for the legacy Layla proxy endpoints, against a real LaylaAssistant
 * container (Robolectric context, so the memory store's Room database is live). Only routes
 * backed by in-process state are exercised end to end; model-backed routes are covered up to
 * parameter validation, which runs before any model call.
 */
@RunWith(RobolectricTestRunner::class)
class LaylaLegacyRoutesTest {

    @get:Rule
    val folder = TemporaryFolder()

    private lateinit var layla: LaylaAssistant
    private lateinit var routes: LaylaLegacyRoutes

    @Before
    fun setUp() {
        layla = LaylaAssistant(ApplicationProvider.getApplicationContext<Context>(), folder.newFolder("data"), folder.newFolder("cache"))
        routes = LaylaLegacyRoutes(layla)
    }

    @After
    fun tearDown() = closeAssistant(layla)

    private fun AIDResult<Any>.data(): Any {
        assertTrue("Expected success, got $this", this is AIDResult.Success)
        return (this as AIDResult.Success).data
    }

    private fun AIDResult<Any>.errorCode(): AIDErrorCode {
        assertTrue("Expected error, got $this", this is AIDResult.Error)
        return (this as AIDResult.Error).code
    }

    @Test
    fun `every bridged service has routes`() {
        val bridged = setOf(
            "inference", "chat", "text_processing", "file_access", "notification", "voice_input",
            "voice_output", "stable_diffusion", "calendar", "document", "cloud_sync", "analytics"
        )
        assertEquals(bridged, routes.table.keys)
        bridged.forEach { assertTrue("No actions for $it", routes.actions(it).isNotEmpty()) }
    }

    @Test
    fun `unknown action is rejected and lists the available ones`(): Unit = runBlocking {
        val result = routes.dispatch("chat", "teleport", emptyMap())
        assertEquals(AIDErrorCode.INVALID_REQUEST, result.errorCode())
        assertTrue((result as AIDResult.Error).message.contains("create_conversation"))
    }

    @Test
    fun `unknown service is not available`(): Unit = runBlocking {
        assertEquals(AIDErrorCode.ENDPOINT_NOT_AVAILABLE, routes.dispatch("nope", "x", emptyMap()).errorCode())
    }

    @Test
    fun `missing parameter is an invalid request`(): Unit = runBlocking {
        assertEquals(AIDErrorCode.INVALID_REQUEST, routes.dispatch("inference", "infer", emptyMap()).errorCode())
        assertEquals(AIDErrorCode.INVALID_REQUEST, routes.dispatch("text_processing", "search", emptyMap()).errorCode())
        assertEquals(AIDErrorCode.INVALID_REQUEST, routes.dispatch("calendar", "events", mapOf("startTime" to 1L)).errorCode())
    }

    @Test
    fun `bad enum parameter is rejected before the model is called`(): Unit = runBlocking {
        val result = routes.dispatch("stable_diffusion", "generate", mapOf("prompt" to "a fox", "style" to "cubist"))
        assertEquals(AIDErrorCode.INVALID_REQUEST, result.errorCode())
        assertTrue((result as AIDResult.Error).message.contains("anime"))
    }

    @Test
    fun `remember, search, get and forget reach the memory store`(): Unit = runBlocking {
        val stored = routes.dispatch(
            "text_processing", "remember",
            mapOf("text" to "Qubits hold superpositions", "sourceLabel" to "Notes", "tags" to listOf("physics"))
        ).data() as Map<*, *>
        assertEquals(listOf("physics"), stored["tags"])
        assertEquals("Notes", stored["source"])
        val id = stored["memoryId"] as String
        // No embedding endpoint is configured: the memory is kept and the route says why it isn't embedded
        assertNotNull(stored["embeddingError"])

        val found = routes.dispatch("text_processing", "search", mapOf("query" to "qubits", "limit" to "5")).data() as Map<*, *>
        assertEquals("lexical", found["ranking"])
        assertNotNull(found["fallbackReason"])
        assertTrue((found["hits"] as List<*>).any { (it as Map<*, *>)["memoryId"] == id })

        assertEquals("Qubits hold superpositions", (routes.dispatch("text_processing", "get", mapOf("memoryId" to id)).data() as Map<*, *>)["content"])
        assertEquals(true, (routes.dispatch("text_processing", "forget", mapOf("memoryId" to id)).data() as Map<*, *>)["deleted"])
        assertEquals(AIDErrorCode.ENDPOINT_NOT_AVAILABLE, routes.dispatch("text_processing", "get", mapOf("memoryId" to id)).errorCode())
    }

    @Test
    fun `remember without an explicit tag list uses the service's auto tags`(): Unit = runBlocking {
        val stored = routes.dispatch("text_processing", "remember", mapOf("text" to "See https://example.org")).data() as Map<*, *>
        assertEquals(listOf("url"), stored["tags"])
    }

    @Test
    fun `service failure carries the service error`(): Unit = runBlocking {
        // Without an Android context the memory store cannot open its database
        val bare = LaylaLegacyRoutes(LaylaAssistant(dataDir = folder.newFolder("bare"), cacheDir = folder.newFolder("bare-cache")))
        val result = bare.dispatch("text_processing", "remember", mapOf("text" to "x"))
        assertEquals(AIDErrorCode.ENDPOINT_NOT_AVAILABLE, result.errorCode())
        assertTrue((result as AIDResult.Error).message.contains("Android Context"))
    }

    @Test
    fun `conversation round trip through chat routes`(): Unit = runBlocking {
        val created = routes.dispatch("chat", "create_conversation", mapOf("title" to "Routes")).data() as Map<*, *>
        val id = created["conversationId"] as String

        val conversation = routes.dispatch("chat", "get_conversation", mapOf("conversationId" to id)).data() as Map<*, *>
        assertEquals("Routes", conversation["title"])
        assertEquals(0, conversation["messageCount"])
        assertTrue((routes.dispatch("chat", "list_conversations", emptyMap()).data() as List<*>)
            .any { (it as Map<*, *>)["conversationId"] == id })

        val missing = routes.dispatch("chat", "get_conversation", mapOf("conversationId" to "absent"))
        assertEquals(AIDErrorCode.ENDPOINT_NOT_AVAILABLE, missing.errorCode())

        assertEquals(true, (routes.dispatch("chat", "delete_conversation", mapOf("conversationId" to id)).data() as Map<*, *>)["deleted"])
    }

    @Test
    fun `file routes write, read, list and delete real files`(): Unit = runBlocking {
        val dir = folder.newFolder("files")
        val path = dir.resolve("note.txt").path
        routes.dispatch("file_access", "write", mapOf("path" to path, "content" to "hello routes")).data()
        assertEquals("hello routes", (routes.dispatch("file_access", "read", mapOf("path" to path)).data() as Map<*, *>)["content"])
        assertTrue((routes.dispatch("file_access", "list", mapOf("path" to dir.path)).data() as List<*>)
            .any { (it as Map<*, *>)["name"] == "note.txt" })
        routes.dispatch("file_access", "delete", mapOf("path" to path)).data()
        assertEquals(AIDErrorCode.ENDPOINT_NOT_AVAILABLE, routes.dispatch("file_access", "read", mapOf("path" to path)).errorCode())
    }

    @Test
    fun `analytics track, health and usage`(): Unit = runBlocking {
        routes.dispatch("analytics", "track", mapOf("event" to "route_test", "properties" to mapOf("k" to 1))).data()
        val health = routes.dispatch("analytics", "health", emptyMap()).data() as Map<*, *>
        assertTrue(health.containsKey("status"))
        val usage = routes.dispatch("analytics", "usage", emptyMap()).data() as Map<*, *>
        assertTrue(usage.containsKey("totalEvents"))
    }

    @Test
    fun `parameter coercion`() {
        val p = LegacyParams(mapOf("a" to "42", "b" to 3.0, "c" to "true", "d" to "x,y", "e" to "zz"))
        assertEquals(42, p.optInt("a"))
        assertEquals(3L, p.long("b"))
        assertEquals(true, p.optBoolean("c"))
        assertEquals(listOf("x", "y"), p.stringList("d"))
        assertNull(p.optInt("missing"))
        assertThrows(LegacyParameterException::class.java) { p.optInt("e") }
        assertThrows(LegacyParameterException::class.java) { p.string("missing") }
    }
}

/**
 * Shut down a test's LaylaAssistant once its background loads and queued writes are done, so
 * closing the Room databases cannot race a write still in flight.
 */
internal fun closeAssistant(layla: LaylaAssistant) = runBlocking {
    layla.chatService.awaitLoaded(); layla.chatService.flush()
    layla.analyticsService.awaitLoaded(); layla.analyticsService.flush()
    layla.documentService.awaitLoaded()
    runCatching { layla.memoryDatabase.close() }
    layla.shutdown()
}
