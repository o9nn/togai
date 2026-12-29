package org.ninecog.cognitive.api

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.ninecog.cognitive.CognitiveEngine

/**
 * The mesh API is served over real HTTP and WebSocket on an ephemeral port, and is reached here
 * with an OkHttp client.
 */
class CognitiveMeshServerTest {

    private lateinit var api: CognitiveMeshAPI
    private lateinit var client: HttpTestClient
    private var port = 0

    @Before
    fun setUp() {
        api = CognitiveMeshAPI(CognitiveEngine(), port = 0, meshUpdateIntervalMs = 200, agentUpdateIntervalMs = 100)
        port = runBlocking { api.start() }
        client = HttpTestClient("http://127.0.0.1:$port")
    }

    @After
    fun tearDown() {
        api.stop()
    }

    private fun register(name: String = "bot", type: String = "ROS_ROBOT"): String {
        val (code, body) = client.post("/api/v1/agents/register", """{"name":"$name","type":"$type","capabilities":["lidar"]}""")
        assertEquals(body, 200, code)
        return Json.parseToJsonElement(body).jsonObject.str("agentId")!!
    }

    @Test
    fun `server binds an ephemeral port and answers health`() {
        assertTrue(port > 0)
        assertEquals(port, api.boundPort)
        val (code, body) = client.get("/api/v1/health")
        assertEquals(200, code)
        val health = Json.parseToJsonElement(body).jsonObject
        assertEquals("ok", health.str("status"))
        assertEquals("false", health.str("webRoutes"))
    }

    @Test
    fun `time crystal endpoint serves the engine's neuron, model and state`() {
        val (code, body) = client.get("/api/v1/timecrystal")
        assertEquals(body, 200, code)
        val snapshot = Json.decodeFromString(org.ninecog.cognitive.timecrystal.TimeCrystalSnapshot.serializer(), body)
        assertEquals("deep tree echo agent", snapshot.context)
        assertEquals(listOf(3, 4, 3, 3), snapshot.structure)
        assertEquals(1_716_000L, snapshot.cycleLengthMs)
        assertEquals(9, snapshot.scales.size)
        assertEquals(listOf(0.008, 0.026, 0.052, 0.11, 0.16, 0.25, 0.33, 0.5, 1.0), snapshot.scales.map { it.periodSeconds })
        assertTrue(snapshot.scales.all { it.orderParameter in 0.0..1.0 && it.amplitude in 0.0..1.0 })
        assertEquals(6, snapshot.universal.size)
        assertEquals(20, snapshot.particular.size)
        assertEquals(snapshot.universal.filter { it.active }.map { "${it.abbreviation}@${it.scale}" }, snapshot.activeUniversal)
        assertTrue(snapshot.universalRhythm in 0.0..1.0)
        assertFalse(snapshot.attentionModulation)
        assertEquals(1.0, snapshot.attentionGain, 0.0)
        // Each request advances the neuron to now
        Thread.sleep(20)
        val later = api.getTimeCrystalState()
        assertTrue(later.timeSeconds > snapshot.timeSeconds)
        assertTrue(Json.parseToJsonElement(body).jsonObject.containsKey("activeParticular"))
    }

    @Test
    fun `register, submit a reading and query state over REST`() {
        val id = register()

        val reading = """{"sensorType":"lidar","data":{"ranges":[1.0,2.5]},"modality":0.8,"processingDepth":0.5,"contextRelevance":0.7,"importance":0.9}"""
        val (code, body) = client.post("/api/v1/agents/$id/sensors", reading)
        assertEquals(body, 200, code)
        val response = Json.parseToJsonElement(body).jsonObject
        assertEquals("true", response.str("success"))
        assertEquals("true", response["cognitiveResponse"]!!.jsonObject.str("processed"))

        val (stateCode, stateBody) = client.get("/api/v1/agents/$id/status")
        assertEquals(200, stateCode)
        val state = Json.decodeFromString(AgentCognitiveState.serializer(), stateBody)
        assertEquals(api.getAgentCognitiveState(id), state)
        assertTrue(state.attention > 0f)

        val (statusCode, statusBody) = client.get("/api/v1/mesh/status")
        assertEquals(200, statusCode)
        val status = Json.parseToJsonElement(statusBody).jsonObject
        assertEquals("1.0", status.str("agents"))
        assertEquals("1.0", status.str("sensors"))
        assertNotNull(status["meshTensor"]!!.jsonObject["modality"])
    }

    @Test
    fun `unknown agents get 404 and malformed bodies 400`() {
        assertEquals(404, client.get("/api/v1/agents/nobody/status").first)
        assertEquals(404, client.get("/api/v1/agents/nobody/effectors").first)
        val reading = """{"sensorType":"x","data":1,"modality":0.5,"processingDepth":0.5,"contextRelevance":0.5,"importance":0.5}"""
        assertEquals(404, client.post("/api/v1/agents/nobody/sensors", reading).first)
        assertEquals(400, client.post("/api/v1/agents/register", "{not json").first)
        assertEquals(400, client.post("/api/v1/agents/register", """{"name":"x","type":"SPACESHIP","capabilities":[]}""").first)
        val id = register()
        assertEquals(400, client.post("/api/v1/agents/$id/sensors", """{"sensorType":"x"}""").first)
    }

    @Test
    fun `requested actions are validated and delivered to the agent WebSocket`() {
        val id = register()
        val (code, body) = client.get("/api/v1/agents/$id/effectors")
        assertEquals(200, code)
        val actions = Json.parseToJsonElement(body).jsonObject["actions"]!!.jsonArray.map { it.jsonObject.str("id") }
        assertEquals(listOf("ros-move", "ros-publish"), actions)

        val ws = client.webSocket("/ws/agents/$id")
        try {
            val snapshot = ws.nextOfType("agent-update")
            assertEquals(id, snapshot.str("agentId"))
            assertNotNull(snapshot["cognitiveState"]!!.jsonObject["attention"])

            assertEquals(400, client.post("/api/v1/agents/$id/actions", """{"actionId":"unity-move"}""").first)
            assertEquals(400, client.post("/api/v1/agents/$id/actions", """{"actionId":"ros-move","parameters":{"speed":"1"}}""").first)

            val (actionCode, actionBody) = client.post("/api/v1/agents/$id/actions", """{"actionId":"ros-move","parameters":{"x":"1.5"}}""")
            assertEquals(actionBody, 200, actionCode)
            val response = Json.decodeFromString(ActionRequestResponse.serializer(), actionBody)
            assertTrue(response.accepted)
            assertEquals(1, response.deliveredToStreams)

            val action = ws.nextOfType("action")
            assertEquals("ros-move", action.str("actionId"))
            assertEquals("1.5", action["parameters"]!!.jsonObject.str("x"))
            assertEquals(1f, api.getMeshStatus().effectors)
        } finally {
            ws.close()
        }
    }

    @Test
    fun `agent WebSocket for an unknown agent is closed`() {
        val ws = client.webSocket("/ws/agents/nobody")
        val deadline = System.currentTimeMillis() + 5000
        while (ws.closed == null && System.currentTimeMillis() < deadline) Thread.sleep(20)
        assertEquals(1008, ws.closed?.first)
    }

    @Test
    fun `mesh WebSocket sends the current snapshot and later updates`() {
        register()
        val ws = client.webSocket("/ws/mesh")
        try {
            val first = ws.nextOfType("mesh-update")
            assertEquals("1", first.str("agents"))
            register("second")
            val deadline = System.currentTimeMillis() + 5000
            var agents = "1"
            while (agents != "2" && System.currentTimeMillis() < deadline) agents = ws.nextOfType("mesh-update").str("agents")!!
            assertEquals("2", agents)
        } finally {
            ws.close()
        }
    }

    @Test
    fun `stop closes the listener and start is explicit`() {
        api.stop()
        assertNull(api.boundPort)
        assertFalse(runCatching { client.get("/api/v1/health") }.isSuccess)
        val again = runBlocking { api.start() }
        assertEquals(200, HttpTestClient("http://127.0.0.1:$again").get("/api/v1/health").first)
        assertTrue(runCatching { runBlocking { api.start() } }.exceptionOrNull() is IllegalStateException)
    }

    @Test
    fun `starting on a port that is in use fails instead of pretending to serve`() {
        val other = CognitiveMeshAPI(CognitiveEngine(), port = port)
        var failure: Throwable? = null
        val starter = Thread { failure = runCatching { runBlocking { other.start() } }.exceptionOrNull() }
        starter.start()
        starter.join(10_000)
        other.stop()
        assertFalse("start did not return", starter.isAlive)
        assertNotNull("start succeeded on a bound port", failure)
        assertNull(other.boundPort)
    }

    @Test
    fun `synchronization level is the share of active agents with fresh readings`() {
        assertEquals(0f, api.getMeshStatus().state)
        val a = register("a")
        register("b")
        assertEquals(0f, api.getMeshStatus().state)
        api.submitSensorData(a, SensorDataRequest("lidar", 1, 0.5f, 0.5f, 0.5f, 0.5f))
        assertEquals(0.5f, api.getMeshStatus().state)
    }
}
