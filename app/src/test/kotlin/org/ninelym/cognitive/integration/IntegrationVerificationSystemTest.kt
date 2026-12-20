package org.ninelym.cognitive.integration

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.ninelym.cognitive.CognitiveEngine
import org.ninelym.cognitive.api.CognitiveMeshAPI
import org.ninelym.cognitive.embodiment.ROSActionRecommendation
import org.ninelym.cognitive.embodiment.ROSActionType
import org.ninelym.cognitive.embodiment.ROSBinding
import org.ninelym.cognitive.embodiment.Unity3DBinding
import org.ninelym.cognitive.embodiment.UnityTransform
import org.ninelym.cognitive.embodiment.Vector3
import org.ninelym.cognitive.embodiment.WebAgentBinding

/**
 * Binding health checks read the bindings' recorded state, and performance metrics judge their
 * threshold in the direction the metric declares.
 */
class IntegrationVerificationSystemTest {

    private val engine = CognitiveEngine()
    private val mesh = CognitiveMeshAPI(engine)
    private val unity = Unity3DBinding(mesh)
    private val ros = ROSBinding(mesh)
    private val web = WebAgentBinding(mesh)
    private val system = IntegrationVerificationSystem(engine, mesh, unity, ros, web)

    @Test
    fun `binding health follows the bindings' own operations`() {
        var checks = system.runHealthChecks().checkDetails
        for (key in listOf("unity_binding", "ros_binding", "web_binding")) {
            assertTrue(checks[key].toString(), checks[key]!!.isHealthy)
            assertEquals("Idle: no agents connected", checks[key]!!.message)
        }

        val rosId = ros.connectROSNode("node", listOf("navigation")).agentId
        ros.executeROSAction(rosId, ROSActionRecommendation(ROSActionType.NAVIGATION, "/cmd_vel",
            "geometry_msgs/Twist", emptyMap(), 0.5f, "move"))
        unity.updateGameObjectTransform("missing", "obj", UnityTransform(Vector3(0f, 0f, 0f), Vector3(0f, 0f, 0f), Vector3(1f, 1f, 1f)))
        web.connectWebClient("client", listOf("DOM"))

        checks = system.runHealthChecks().checkDetails
        assertFalse(checks["ros_binding"]!!.isHealthy)
        assertTrue(checks["ros_binding"]!!.message, "no rosbridge connection configured" in checks["ros_binding"]!!.message)
        assertEquals("1", checks["ros_binding"]!!.details["failedOperations"])
        assertFalse(checks["unity_binding"]!!.isHealthy)
        assertTrue(checks["web_binding"]!!.isHealthy)
        assertEquals("1 agents connected", checks["web_binding"]!!.message)

        // A later successful operation clears the failure state but keeps the last error
        assertTrue(ros.publishToTopic(rosId, "/status", "std_msgs/String", mapOf("data" to "ok")).success)
        val rosCheck = system.runHealthChecks().checkDetails["ros_binding"]!!
        assertTrue(rosCheck.toString(), rosCheck.isHealthy)
        assertTrue(rosCheck.details["lastError"]!!.contains("no rosbridge"))
    }

    @Test
    fun `metric health respects the declared threshold direction`() {
        assertTrue(PerformanceMetric("latency", 50.0, "ms", 100.0, ThresholdDirection.LOWER_IS_BETTER).isHealthy)
        assertFalse(PerformanceMetric("latency", 150.0, "ms", 100.0, ThresholdDirection.LOWER_IS_BETTER).isHealthy)
        assertTrue(PerformanceMetric("throughput", 150.0, "ops/s", 100.0, ThresholdDirection.HIGHER_IS_BETTER).isHealthy)
        assertFalse(PerformanceMetric("throughput", 50.0, "ops/s", 100.0, ThresholdDirection.HIGHER_IS_BETTER).isHealthy)
        assertFalse(PerformanceMetric("edge", 100.0, "ms", 100.0, ThresholdDirection.LOWER_IS_BETTER).isHealthy)
    }

    @Test
    fun `embodiment score gives full marks only when every binding test passes`() {
        fun binding(name: String, pass: Boolean) =
            EmbodimentBindingTestResult(name, pass, pass, pass)

        val allPass = EmbodimentTestResults(
            binding("unity", true), binding("ros", true), binding("web", true), true
        )
        assertEquals(1.0f, system.calculateEmbodimentScore(allPass), 1e-4f)

        val allFail = EmbodimentTestResults(
            binding("unity", false), binding("ros", false), binding("web", false), false
        )
        assertEquals(0.0f, system.calculateEmbodimentScore(allFail), 1e-4f)

        // Only Unity's later two tests pass: 0.67 of one binding out of four components.
        val partial = EmbodimentTestResults(
            EmbodimentBindingTestResult("unity", false, true, true),
            binding("ros", false), binding("web", false), false
        )
        assertEquals(0.67f / 4f, system.calculateEmbodimentScore(partial), 1e-4f)
    }
}
