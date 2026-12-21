package org.ninecog.cognitive.embodiment

import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.spyk
import io.mockk.verify
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.ninecog.cognitive.CognitiveEngine
import org.ninecog.cognitive.api.CognitiveMeshAPI
import org.ninecog.cognitive.api.SensorDataRequest

/**
 * The embodiment bindings derive tensors and recommendations from the data they receive, record
 * what agents actually do, and report the outcome of rosbridge publishes as it is.
 */
class EmbodimentBindingsTest {

    private val mesh = spyk(CognitiveMeshAPI(CognitiveEngine()))

    /** The sensor request most recently submitted to the mesh. */
    private fun lastSubmitted(): SensorDataRequest {
        val requests = mutableListOf<SensorDataRequest>()
        verify(atLeast = 1) { mesh.submitSensorData(any(), capture(requests)) }
        return requests.last()
    }

    // ROS

    private fun rosNode(binding: ROSBinding) = binding.connectROSNode("node", listOf("navigation")).agentId

    @Test
    fun `laser scan recommendations and salience follow the nearest range`() {
        val ros = ROSBinding(mesh)
        val id = rosNode(ros)
        val scan = mapOf<String, Any>("angle_min" to -1.0, "angle_max" to 1.0, "range_min" to 0.1, "range_max" to 5.0,
            "intensities" to listOf(1f, 1f, 1f, 1f))

        val near = ros.processSensorData(id, ROSSensorType.LASER_SCAN, scan + ("ranges" to listOf(2.5f, 1.8f, 0.3f, 4.0f)))
        val nearSalience = lastSubmitted().importance
        val far = ros.processSensorData(id, ROSSensorType.LASER_SCAN, scan + ("ranges" to listOf(3.0f, 4.0f, 4.5f, 3.5f)))
        val farSalience = lastSubmitted().importance

        assertTrue(near.navigationRecommendations.toString(), "SpeedReduction: nearest obstacle 0.30 m" in near.navigationRecommendations)
        assertTrue(near.navigationRecommendations.any { it.startsWith("ObstacleAvoidance") })
        assertTrue(far.navigationRecommendations.toString(), far.navigationRecommendations.none { it.startsWith("SpeedReduction") || it.startsWith("ObstacleAvoidance") })
        assertEquals(1 - 0.3f / 5f, nearSalience, 1e-4f)
        assertEquals(1 - 3.0f / 5f, farSalience, 1e-4f)
        assertTrue(far.perceptionInsights.toString(), "Coverage: 4 of 4 readings valid" in far.perceptionInsights)
        assertTrue("RangeSpread: 3.00-4.50 m" in far.perceptionInsights)
    }

    @Test
    fun `sensor tensor modality reflects which expected fields are present`() {
        val ros = ROSBinding(mesh)
        val id = rosNode(ros)
        val partial = ros.processSensorData(id, ROSSensorType.LASER_SCAN, mapOf("ranges" to listOf(2.0, 3.0)))
        assertEquals(1f / 6f, lastSubmitted().modality, 1e-4f)
        assertTrue(partial.perceptionInsights.toString(),
            "MissingFields: angle_min, angle_max, range_min, range_max, intensities" in partial.perceptionInsights)

        ros.processSensorData(id, ROSSensorType.SONAR, mapOf("range" to 0.8, "min_range" to 0.02, "max_range" to 4.0, "field_of_view" to 0.5))
        assertEquals(1f, lastSubmitted().modality, 1e-4f)
    }

    @Test
    fun `imu advice comes from the measured rates`() {
        val ros = ROSBinding(mesh)
        val id = rosNode(ros)
        val calm = ros.processSensorData(id, ROSSensorType.IMU, mapOf(
            "linear_acceleration" to mapOf("x" to 0.0, "y" to 0.0, "z" to 9.81),
            "angular_velocity" to listOf(0.0, 0.0, 0.1)))
        val spinning = ros.processSensorData(id, ROSSensorType.IMU, mapOf(
            "linear_acceleration" to mapOf("x" to 8.0, "y" to 0.0, "z" to 9.81),
            "angular_velocity" to listOf(0.0, 0.0, 2.0)))
        assertTrue(calm.navigationRecommendations.toString(), calm.navigationRecommendations.isEmpty())
        assertTrue("StabilizeHeading: angular rate 2.00 rad/s" in spinning.navigationRecommendations)
        assertTrue(spinning.navigationRecommendations.any { it.startsWith("SpeedReduction: acceleration deviates") })
    }

    @Test
    fun `publishing records the topic on the agent`() {
        val ros = ROSBinding(mesh)
        val id = rosNode(ros)
        assertTrue(ros.getAgent(id)!!.topics.isEmpty())
        assertTrue(ros.publishToTopic(id, "/cmd_vel", "geometry_msgs/Twist", mapOf("linear" to mapOf("x" to 0.5))).success)
        assertEquals(mapOf("/cmd_vel" to "geometry_msgs/Twist"), ros.getAgent(id)!!.topics)
    }

    @Test
    fun `pose salience is the distance moved since the previous pose`() {
        val ros = ROSBinding(mesh)
        val id = rosNode(ros)
        val q = ROSQuaternion(0f, 0f, 0f, 1f)
        ros.updateRobotPose(id, ROSPose(ROSPoint(5f, 0f, 0f), q))
        ros.updateRobotPose(id, ROSPose(ROSPoint(5.5f, 0f, 0f), q))
        assertEquals(0.5f, lastSubmitted().importance, 1e-4f)
        ros.updateRobotPose(id, ROSPose(ROSPoint(5.5f, 0f, 0f), q))
        assertEquals(0.1f, lastSubmitted().importance, 1e-4f)
    }

    private val twist = ROSActionRecommendation(ROSActionType.NAVIGATION, "/cmd_vel", "geometry_msgs/Twist",
        mapOf("x" to "0.5", "y" to "0"), 0.5f, "move")

    @Test
    fun `action without rosbridge reports that no frame was sent and marks the binding failed`() {
        val ros = ROSBinding(mesh)
        val id = rosNode(ros)
        val result = ros.executeROSAction(id, twist)
        assertFalse(result.framesSent)
        assertTrue(result.feedback, "no rosbridge connection configured" in result.feedback)
        assertTrue(ros.getAgent(id)!!.topics.isEmpty())
        val status = ros.status()
        assertTrue(status.lastOperationFailed)
        assertEquals(1L, status.failedOperations)
    }

    @Test
    fun `action over rosbridge sends advertise and publish and says delivery is unconfirmed`() {
        val sent = mutableListOf<String>()
        val socket = mockk<okhttp3.WebSocket>(relaxed = true)
        every { socket.send(any<String>()) } answers { sent += firstArg<String>(); true }
        val http = mockk<okhttp3.OkHttpClient>()
        every { http.newWebSocket(any(), any()) } answers {
            secondArg<okhttp3.WebSocketListener>().onOpen(socket, mockk(relaxed = true)); socket
        }
        val ros = ROSBinding(mesh, "ws://robot.test:9090", http)
        val id = rosNode(ros)

        val result = ros.executeROSAction(id, twist)

        assertTrue(result.framesSent)
        assertEquals(2, sent.size)
        assertTrue(sent[0], "\"op\":\"advertise\"" in sent[0])
        assertTrue(sent[1], "\"op\":\"publish\"" in sent[1] && "\"x\":0.5" in sent[1])
        assertTrue(result.feedback, "ws://robot.test:9090" in result.feedback && "[x, y]" in result.feedback)
        assertTrue(result.feedback, "unconfirmed" in result.feedback)
        assertEquals("geometry_msgs/Twist", ros.getAgent(id)!!.topics["/cmd_vel"])
        assertFalse(ros.status().lastOperationFailed)
    }

    // Unity

    private val transform = UnityTransform(Vector3(1f, 2f, 3f), Vector3(0f, 0f, 0f), Vector3(1f, 1f, 1f))

    @Test
    fun `game object name comes from the caller or event and is null when never supplied`() {
        val unity = Unity3DBinding(mesh)
        val id = unity.connectUnityClient("client", listOf("Transform")).agentId

        assertTrue(unity.updateGameObjectTransform(id, "42", transform))
        assertNull(unity.getAgent(id)!!.gameObjects["42"]!!.name)

        unity.updateGameObjectTransform(id, "42", transform, name = "Player")
        assertEquals("Player", unity.getAgent(id)!!.gameObjects["42"]!!.name)
        unity.updateGameObjectTransform(id, "42", transform)
        assertEquals("Player", unity.getAgent(id)!!.gameObjects["42"]!!.name)

        unity.handleUnityEvent(id, UnityEventType.TRIGGER, mapOf("gameObjectId" to "42", "gameObjectName" to "Hero"))
        assertEquals("Hero", unity.getAgent(id)!!.gameObjects["42"]!!.name)
    }

    @Test
    fun `collision actions and salience follow the collision intensity`() {
        val unity = Unity3DBinding(mesh)
        val id = unity.connectUnityClient("client", listOf("Transform")).agentId

        val hard = unity.handleUnityEvent(id, UnityEventType.COLLISION, mapOf(
            "colliderName" to "Wall", "collisionForce" to 15.0, "position" to mapOf("x" to 1, "y" to 2, "z" to 3)))
        assertEquals(0.75f, lastSubmitted().importance, 1e-4f)
        val soft = unity.handleUnityEvent(id, UnityEventType.COLLISION, mapOf("colliderName" to "Leaf", "collisionForce" to 2.0))
        val bare = unity.handleUnityEvent(id, UnityEventType.COLLISION, emptyMap())
        assertEquals(0.1f, lastSubmitted().importance, 1e-4f)

        assertEquals(listOf("ApplyImpactResponse: intensity 15.00", "PlayCollisionEffectAt: 1.00, 2.00, 3.00",
            "UpdateGameObjectState: Wall"), hard.suggestedActions)
        assertEquals(listOf("RecordContact: intensity 2.00", "UpdateGameObjectState: Leaf"), soft.suggestedActions)
        assertTrue(bare.suggestedActions.isEmpty())
    }

    // Web

    @Test
    fun `dom recommendations come from the element data and its interaction history`() {
        val web = WebAgentBinding(mesh)
        val id = web.connectWebClient("c", listOf("DOM")).agentId
        val unlabeled = DOMInteraction(DOMInteractionType.CLICK, "go", mapOf("tagName" to "button"))

        val first = web.handleDOMInteraction(id, unlabeled)
        val firstSalience = lastSubmitted().importance
        web.handleDOMInteraction(id, unlabeled)
        val third = web.handleDOMInteraction(id, unlabeled)
        val thirdSalience = lastSubmitted().importance

        assertTrue(first.recommendedActions.toString(), "AddAccessibleLabel: <button id=go> has no text or aria label" in first.recommendedActions)
        assertTrue(first.recommendedActions.none { it.startsWith("HighlightElement") })
        assertTrue(third.recommendedActions.toString(), "HighlightElement: go used 3 times" in third.recommendedActions)
        assertEquals(0.25f, firstSalience, 1e-4f)
        assertEquals(0.5f, thirdSalience, 1e-4f)

        val form = web.handleDOMInteraction(id, DOMInteraction(DOMInteractionType.FORM_SUBMIT, "signup",
            mapOf("tagName" to "form", "fields" to mapOf("email" to "", "name" to "Ann"))))
        assertTrue(form.recommendedActions.toString(), "ShowValidationErrors: empty fields email" in form.recommendedActions)
    }

    @Test
    fun `behavior recommendations depend on the session figures`() {
        val web = WebAgentBinding(mesh)
        val id = web.connectWebClient("c", listOf("DOM")).agentId
        val engaged = web.processUserBehavior(id, UserBehaviorData(
            listOf("click", "click", "input"), 900_000L, 12, 0.1f, 0.9f, true))
        val bounced = web.processUserBehavior(id, UserBehaviorData(
            listOf("scroll", "scroll", "scroll", "click"), 20_000L, 1, 0.9f, 0.2f, false))

        assertTrue(engaged.personalizedRecommendations.toString(), "ShowAdvancedFeatures: engagement 0.90" in engaged.personalizedRecommendations)
        assertTrue("PersonalizeNavigation: 12 page views" in engaged.personalizedRecommendations)
        assertTrue("PrioritiseAction: click (2 of 3 actions)" in engaged.personalizedRecommendations)
        assertTrue(bounced.personalizedRecommendations.toString(), "ShowOnboarding: bounce rate 0.90" in bounced.personalizedRecommendations)
        assertTrue(bounced.uiOptimizations.toString(), "SurfaceContentHigher: 75% of actions are scrolls" in bounced.uiOptimizations)
        assertTrue("SimplifyLandingPage: 1 page view in 20 s" in bounced.uiOptimizations)
        assertNotEquals(engaged.uiOptimizations, bounced.uiOptimizations)
    }

    @Test
    fun `media recommendations come from the delivered track and settings`() {
        val web = WebAgentBinding(mesh)
        val id = web.connectWebClient("c", listOf("DOM")).agentId
        val denied = web.handleMediaCapture(id, WebMediaType.CAMERA, mapOf("hasVideo" to false))
        assertEquals(listOf("RequestPermission: no video track from camera"), denied.processingRecommendations)
        assertEquals(0.1f, lastSubmitted().modality, 1e-4f)

        val small = web.handleMediaCapture(id, WebMediaType.CAMERA, mapOf("hasVideo" to true, "width" to 320, "height" to 240))
        assertEquals(1f, lastSubmitted().modality, 1e-4f)
        assertEquals(listOf("IncreaseResolution: 320x240 is below 640x480", "ReportMediaSettings: missing frameRate"),
            small.processingRecommendations)

        val mic = web.handleMediaCapture(id, WebMediaType.MICROPHONE, mapOf("hasAudio" to true, "sampleRate" to 48000, "channelCount" to 2))
        assertEquals(listOf("SpeechRecognitionReady: 48000 Hz"), mic.processingRecommendations)
        assertEquals(1f, lastSubmitted().importance, 1e-4f)
    }

    @Test
    fun `binding status counts agents and remembers the last failure`() {
        val web = WebAgentBinding(mesh)
        assertNull(web.status().lastActivity)
        val id = web.connectWebClient("c", listOf("DOM")).agentId
        web.handleDOMInteraction("missing", DOMInteraction(DOMInteractionType.CLICK, "x", emptyMap()))
        var status = web.status()
        assertEquals(1, status.connectedAgents)
        assertTrue(status.lastOperationFailed)
        assertEquals("DOM interaction for unknown agent missing", status.lastError)

        web.handleDOMInteraction(id, DOMInteraction(DOMInteractionType.CLICK, "x", emptyMap()))
        status = web.status()
        assertFalse(status.lastOperationFailed)
        assertEquals(2L, status.successfulOperations)
    }
}
