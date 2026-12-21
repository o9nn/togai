package org.ninecog.cognitive.api

import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.ninecog.cognitive.CognitiveEngine

class CognitiveMeshAPITest {

    private lateinit var engine: CognitiveEngine
    private lateinit var api: CognitiveMeshAPI

    @Before
    fun setUp() {
        engine = CognitiveEngine()
        api = CognitiveMeshAPI(engine)
    }

    private fun register(type: AgentType, caps: List<String> = emptyList(), autonomy: Float? = null): String =
        api.registerAgent(AgentRegistrationRequest("agent", type, caps, autonomy)).agentId

    private fun reading(type: String, importance: Float, relevance: Float = 0.7f) = SensorDataRequest(
        sensorType = type, data = mapOf("v" to 1), modality = 0.5f,
        processingDepth = 0.5f, contextRelevance = relevance, importance = importance
    )

    @Test
    fun `sensor reading is stored as an atom and processed reflects that`() {
        val id = register(AgentType.ROS_ROBOT)
        val before = engine.findAtoms { id in it.name && it.name.startsWith("sensor-") }.size

        val response = api.submitSensorData(id, reading("lidar", 0.9f))

        assertTrue(response.success)
        assertTrue(response.cognitiveResponse!!.processed)
        assertEquals(before + 1, engine.findAtoms { id in it.name && it.name.startsWith("sensor-") }.size)
    }

    @Test
    fun `unknown agent is not processed`() {
        val response = api.submitSensorData("nope", reading("lidar", 0.9f))
        assertFalse(response.success)
        assertNull(response.cognitiveResponse)
    }

    @Test
    fun `attention level comes from hypergraph atoms not the request echo`() {
        val id = register(AgentType.ROS_ROBOT)
        val response = api.submitSensorData(id, reading("lidar", 0.9f)).cognitiveResponse!!

        // Spreading reaches the agent atom (default STI 0.5), so the mean differs from the 0.9 importance
        assertEquals(1, response.relatedAtoms)
        assertEquals((0.9f + 0.5f) / 2f, response.attentionLevel, 0.001f)
    }

    @Test
    fun `related atoms grow with linked readings of the same stream`() {
        val id = register(AgentType.UNITY3D)
        val first = api.submitSensorData(id, reading("camera", 0.9f)).cognitiveResponse!!
        val second = api.submitSensorData(id, reading("camera", 0.9f)).cognitiveResponse!!

        assertEquals(1, first.relatedAtoms)
        assertTrue("second reading links to the agent and the previous reading", second.relatedAtoms >= 2)
    }

    @Test
    fun `recommendations are derived from the reading`() {
        val id = register(AgentType.WEB_AGENT, caps = listOf("click"))
        val high = api.submitSensorData(id, reading("click_events", 0.9f, relevance = 0.1f)).cognitiveResponse!!
        assertTrue(high.recommendations.any { it.startsWith("Prioritise click_events") })
        assertTrue(high.recommendations.any { it.startsWith("Check click_events context") })
        assertTrue(high.recommendations.any { it.contains("capability 'click'") })

        val low = api.submitSensorData(id, reading("click_events", 0.4f)).cognitiveResponse!!
        assertFalse(low.recommendations.any { it.startsWith("Prioritise") })
        assertTrue(low.recommendations.any { it.contains("fell from 0.90 to 0.40") })
    }

    @Test
    fun `agent cognitive state is per agent`() {
        val a = register(AgentType.ROS_ROBOT, autonomy = 0.9f)
        val b = register(AgentType.ROS_ROBOT)

        api.submitSensorData(a, reading("lidar", 0.9f))
        api.submitSensorData(a, reading("lidar", 0.7f))

        val stateA = api.getAgentCognitiveState(a)!!
        val stateB = api.getAgentCognitiveState(b)!!
        assertEquals(0.8f, stateA.attention, 0.001f)
        assertEquals(2, stateA.activeFragments)
        assertEquals(0.9f, stateA.autonomyLevel, 0.001f)
        assertEquals(0f, stateB.attention, 0.001f)
        assertEquals(0, stateB.activeFragments)
        assertEquals(AgentType.ROS_ROBOT.baseAutonomy(), stateB.autonomyLevel, 0.001f)
        assertNull(api.getAgentCognitiveState("missing"))
    }

    @Test
    fun `action priorities follow the agent's own attention once it has readings`() {
        val id = register(AgentType.CUSTOM)
        val base = api.getAvailableActions(id).actions.single().priority
        assertEquals(0.5f, base, 0.001f)

        api.submitSensorData(id, reading("data", 1.0f))
        val after = api.getAvailableActions(id).actions.single().priority
        assertEquals((0.5f + 1.0f) / 2f, after, 0.001f)
    }
}
