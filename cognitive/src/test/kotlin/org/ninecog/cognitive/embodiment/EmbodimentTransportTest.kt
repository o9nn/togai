package org.ninecog.cognitive.embodiment

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.ninecog.cognitive.CognitiveEngine
import org.ninecog.cognitive.api.CognitiveMeshAPI
import org.ninecog.cognitive.api.HttpTestClient
import org.ninecog.cognitive.api.str
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * The embodiment bindings over real transports: the web SDK's routes and the Unity WebSocket are
 * served by the mesh server, and ROS topics are received from a rosbridge server.
 */
class EmbodimentTransportTest {

    private val api = CognitiveMeshAPI(CognitiveEngine(), port = 0, agentUpdateIntervalMs = 100)

    @After
    fun tearDown() {
        api.stop()
    }

    // Web agents

    @Test
    fun `every route the web SDK calls is served by the mesh server`() {
        val web = WebAgentBinding(api, meshServerUrl = "http://127.0.0.1:0")
        val port = runBlocking { api.start(webBinding = web) }
        val client = HttpTestClient("http://127.0.0.1:$port")
        val connection = web.connectWebClient("page-1", listOf("DOM"))
        val id = connection.agentId
        val sdk = connection.jsSDK

        // Paths the SDK builds as `/web/${this.agentId}/<name>`
        val webPaths = Regex("""/web/\$\{this\.agentId}/(\w+)""").findAll(sdk).map { it.groupValues[1] }.toSet()
        assertEquals(setOf("dom", "behavior", "media", "recommendations"), webPaths)
        assertTrue(sdk, "/ws/agents/\${this.agentId}" in sdk)
        assertTrue(sdk, "'http://127.0.0.1:0'" in sdk)
        // Without an explicit URL the SDK targets the port the mesh is serving on
        assertTrue("'http://localhost:$port'" in WebAgentBinding(api).connectWebClient("page-2", emptyList()).jsSDK)

        val bodies = mapOf(
            "dom" to """{"type":"CLICK","elementId":"buy","elementData":{"tagName":"BUTTON","className":"cta","innerText":"Buy"},"timestamp":1}""",
            "behavior" to """{"actions":["scroll","click"],"sessionDuration":60000,"pageViews":3,"bounceRate":0.2,"engagementScore":0.9,"conversionEvent":false}""",
            "media" to """{"mediaType":"camera","data":{"hasVideo":true,"hasAudio":false,"width":1280,"height":720,"frameRate":30}}"""
        )
        for (name in webPaths) {
            val (code, body) = if (name == "recommendations") client.get("/web/$id/$name")
            else client.post("/web/$id/$name", bodies.getValue(name))
            assertEquals("$name: $body", 200, code)
        }

        val dom = Json.parseToJsonElement(client.post("/web/$id/dom", bodies.getValue("dom")).second).jsonObject
        assertEquals("true", dom.str("success"))
        assertEquals(2, web.getAgent(id)!!.domElements["buy"]!!.interactionCount)
        val media = Json.parseToJsonElement(client.post("/web/$id/media", bodies.getValue("media")).second).jsonObject
        assertTrue(media["processingRecommendations"].toString(), "VisualAnalysisReady: 1280x720" in media["processingRecommendations"].toString())
        val recs = Json.parseToJsonElement(client.get("/web/$id/recommendations").second).jsonArray
        assertEquals(listOf("DOM_UPDATE", "NOTIFICATION"), recs.map { it.jsonObject.str("actionType") })

        // The SDK's WebSocket receives the agent's snapshots
        val ws = client.webSocket("/ws/agents/$id")
        try {
            assertEquals(id, ws.nextOfType("agent-update").str("agentId"))
        } finally {
            ws.close()
        }
        assertEquals(404, client.post("/web/nobody/dom", bodies.getValue("dom")).first)
        assertEquals(400, client.post("/web/$id/media", """{"mediaType":"hologram"}""").first)
    }

    // Unity

    @Test
    fun `unity client drives the binding over the mesh WebSocket`() {
        val unity = Unity3DBinding(api)
        val port = runBlocking { api.start(unityBinding = unity) }
        val client = HttpTestClient("http://127.0.0.1:$port")
        val ws = client.webSocket("/ws/unity")
        try {
            assertEquals("error", ws.request("""{"type":"transform","gameObjectId":"cube"}""").str("type"))

            val connected = ws.request("""{"type":"connect","clientName":"Game","capabilities":["NavMesh"],"sceneId":"Arena"}""")
            assertEquals("connected", connected.str("type"))
            val id = connected.str("agentId")!!
            assertEquals("Arena", unity.getAgent(id)!!.sceneId)
            assertTrue(unity.getAgent(id)!!.isConnected)

            val ack = ws.request("""{"type":"transform","gameObjectId":"cube","name":"Cube","position":{"x":30,"y":0,"z":40}}""")
            assertEquals("true", ack.str("accepted"))
            val tracked = unity.getAgent(id)!!.gameObjects["cube"]!!
            assertEquals("Cube", tracked.name)
            assertEquals(Vector3(30f, 0f, 40f), tracked.transform.position)
            assertEquals(Vector3(1f, 1f, 1f), tracked.transform.scale)

            val event = ws.request("""{"type":"event","eventType":"COLLISION","data":{"impulse":15,"gameObjectName":"Cube","contactPoint":{"x":1,"y":2,"z":3}}}""")
            assertEquals("event-response", event.str("type"))
            val suggested = event["suggestedActions"]!!.jsonArray.map { it.jsonPrimitive.content }
            assertTrue(suggested.toString(), "ApplyImpactResponse: intensity 15.00" in suggested)
            assertTrue(suggested.toString(), "UpdateGameObjectState: Cube" in suggested)

            val recs = ws.request("""{"type":"recommendations"}""")
            assertEquals(listOf("MoveGameObject", "TriggerAnimation"), recs["actions"]!!.jsonArray.map { it.jsonObject.str("action") })

            assertEquals("error", ws.request("""{"type":"teleport"}""").str("type"))
            assertEquals("error", ws.request("not json").str("type"))

            // A requested action reaches the Unity socket
            val (code, body) = client.post("/api/v1/agents/$id/actions", """{"actionId":"unity-animate","parameters":{"animation":"Wave"}}""")
            assertEquals(body, 200, code)
            val action = ws.nextOfType("action")
            assertEquals("unity-animate", action.str("actionId"))
            assertEquals("Wave", action["parameters"]!!.jsonObject.str("animation"))

            ws.close()
            val deadline = System.currentTimeMillis() + 5000
            while (unity.getAgent(id)!!.isConnected && System.currentTimeMillis() < deadline) Thread.sleep(20)
            assertFalse(unity.getAgent(id)!!.isConnected)
        } finally {
            ws.close()
        }
    }

    // ROS

    @Test
    fun `rosbridge subscription feeds incoming topic messages into sensor and pose processing`() {
        val server = MockWebServer()
        val received = LinkedBlockingQueue<String>()
        val serverSocket = LinkedBlockingQueue<WebSocket>()
        server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) { serverSocket += webSocket }
            override fun onMessage(webSocket: WebSocket, text: String) { received += text }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(code, null) }
        }))
        server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) { serverSocket += webSocket }
            override fun onMessage(webSocket: WebSocket, text: String) { received += text }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(code, null) }
        }))
        server.start()
        try {
            val ros = ROSBinding(api, "ws://${server.hostName}:${server.port}")
            val id = ros.connectROSNode("robot", listOf("navigation")).agentId
            val results = LinkedBlockingQueue<ROSIncomingMessage>()

            val scan = ros.subscribeToTopic(id, "/scan", "sensor_msgs/LaserScan") { results += it }
            assertTrue(scan.lastError, scan.subscribed)
            val subscribe = Json.parseToJsonElement(received.poll(5, TimeUnit.SECONDS)!!).jsonObject
            assertEquals("subscribe", subscribe.str("op"))
            assertEquals("/scan", subscribe.str("topic"))
            assertEquals("sensor_msgs/LaserScan", subscribe.str("type"))

            val bridge = serverSocket.poll(5, TimeUnit.SECONDS)!!
            bridge.send("""{"op":"publish","topic":"/other","msg":{}}""") // not this subscription's topic
            bridge.send("""{"op":"publish","topic":"/scan","msg":{"angle_min":-1.0,"angle_max":1.0,"range_min":0.1,"range_max":10.0,"ranges":[0.4,2.0,3.0,4.0],"intensities":[]}}""")

            val result = results.poll(5, TimeUnit.SECONDS)!!
            assertEquals("sensor:LASER_SCAN", result.handledAs)
            assertTrue(result.processed)
            val nav = result.sensorResponse!!.navigationRecommendations
            assertTrue(nav.toString(), "SpeedReduction: nearest obstacle 0.40 m" in nav)
            assertEquals(1L, scan.messagesReceived.get())
            assertEquals(1L, scan.messagesProcessed.get())
            assertTrue(api.getMeshStatus().sensors >= 1f)

            val odom = ros.subscribeToTopic(id, "/odom", "nav_msgs/msg/Odometry") { results += it }
            assertTrue(odom.lastError, odom.subscribed)
            received.poll(5, TimeUnit.SECONDS)
            val odomBridge = serverSocket.poll(5, TimeUnit.SECONDS)!!
            odomBridge.send("""{"op":"publish","topic":"/odom","msg":{"header":{"frame_id":"map"},"child_frame_id":"base","pose":{"pose":{"position":{"x":0.3,"y":0.4,"z":0},"orientation":{"x":0,"y":0,"z":0,"w":1}}}}}""")
            val pose = results.poll(5, TimeUnit.SECONDS)!!
            assertEquals("pose", pose.handledAs)
            assertTrue(pose.processed)

            ros.closeSubscriptions()
            val unsubscribe = Json.parseToJsonElement(received.poll(5, TimeUnit.SECONDS)!!).jsonObject
            assertEquals("unsubscribe", unsubscribe.str("op"))
            assertFalse(scan.subscribed)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `subscription without rosbridge or for an unknown agent fails and says why`() {
        val ros = ROSBinding(api)
        val id = ros.connectROSNode("robot", emptyList()).agentId
        val noBridge = ros.subscribeToTopic(id, "/scan", "sensor_msgs/LaserScan")
        assertFalse(noBridge.subscribed)
        assertEquals("no rosbridge connection configured", noBridge.lastError)
        val unknown = ROSBinding(api, "ws://127.0.0.1:1").subscribeToTopic("nobody", "/scan", "sensor_msgs/LaserScan")
        assertFalse(unknown.subscribed)
        assertNotEquals(null, unknown.lastError)
        assertTrue(ros.status().lastOperationFailed)
    }
}
