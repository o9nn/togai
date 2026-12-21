package org.ninelym.aid.integration

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.ninelym.aid.core.AIDErrorCode
import org.ninelym.aid.core.AIDResult
import org.ninelym.layla.LaylaAssistant

/**
 * Route-table tests for the legacy Layla proxy endpoints. Only routes backed by
 * in-process state are exercised end to end; model-backed routes are covered
 * up to parameter validation, which runs before any model call.
 */
class LaylaLegacyRoutesTest {

    private lateinit var routes: LaylaLegacyRoutes

    @Before
    fun setUp() {
        routes = LaylaLegacyRoutes(LaylaAssistant())
    }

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
    }

    @Test
    fun `bad enum parameter is rejected before the model is called`(): Unit = runBlocking {
        val result = routes.dispatch("stable_diffusion", "generate", mapOf("prompt" to "a fox", "style" to "cubist"))
        assertEquals(AIDErrorCode.INVALID_REQUEST, result.errorCode())
    }

    @Test
    fun `remember then search reaches the text processing service`(): Unit = runBlocking {
        val stored = routes.dispatch(
            "text_processing", "remember",
            mapOf("text" to "Qubits hold superpositions", "tags" to listOf("physics"))
        ).data() as Map<*, *>
        assertEquals(listOf("physics"), stored["tags"])

        val found = routes.dispatch("text_processing", "search", mapOf("query" to "qubits", "limit" to "5")).data() as List<*>
        assertTrue(found.any { (it as Map<*, *>)["memoryId"] == stored["memoryId"] })
    }

    @Test
    fun `conversation round trip through chat routes`(): Unit = runBlocking {
        val created = routes.dispatch("chat", "create_conversation", mapOf("title" to "Routes")).data() as Map<*, *>
        val id = created["conversationId"] as String

        val conversation = routes.dispatch("chat", "get_conversation", mapOf("conversationId" to id)).data() as Map<*, *>
        assertEquals("Routes", conversation["title"])
        assertEquals(0, conversation["messageCount"])

        val missing = routes.dispatch("chat", "get_conversation", mapOf("conversationId" to "absent"))
        assertEquals(AIDErrorCode.ENDPOINT_NOT_AVAILABLE, missing.errorCode())
    }

    @Test
    fun `analytics track and health`(): Unit = runBlocking {
        routes.dispatch("analytics", "track", mapOf("event" to "route_test", "properties" to mapOf("k" to 1))).data()
        val health = routes.dispatch("analytics", "health", emptyMap()).data() as Map<*, *>
        assertTrue(health.containsKey("status"))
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
