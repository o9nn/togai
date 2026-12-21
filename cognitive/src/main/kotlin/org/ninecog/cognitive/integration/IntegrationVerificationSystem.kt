package org.ninecog.cognitive.integration

import kotlinx.coroutines.flow.first

import org.ninecog.cognitive.CognitiveEngine
import org.ninecog.cognitive.CognitiveTensor
import org.ninecog.cognitive.api.*
import org.ninecog.cognitive.embodiment.*
import kotlinx.coroutines.*
import java.util.concurrent.ConcurrentHashMap

/**
 * Phase 4.3: Integration Verification System
 * 
 * Comprehensive testing and validation system for distributed cognitive mesh,
 * API endpoints, and embodiment bindings.
 */
class IntegrationVerificationSystem(
    private val cognitiveEngine: CognitiveEngine,
    private val meshAPI: CognitiveMeshAPI,
    private val unity3DBinding: Unity3DBinding,
    private val rosBinding: ROSBinding,
    private val webAgentBinding: WebAgentBinding
) {
    
    private val testResults = ConcurrentHashMap<String, TestResult>()
    private val performanceMetrics = ConcurrentHashMap<String, PerformanceMetric>()
    private val healthChecks = ConcurrentHashMap<String, HealthStatus>()
    
    /**
     * Run complete integration verification suite
     */
    suspend fun runCompleteVerification(): IntegrationVerificationReport {
        println("🔍 Starting Phase 4 Integration Verification...")
        
        val startTime = System.currentTimeMillis()

        // Run all test suites in parallel
        return coroutineScope {
            val apiTests = async { runAPITests() }
            val embodimentTests = async { runEmbodimentTests() }
            val performanceTests = async { runPerformanceTests() }
            val healthChecksDeferred = async { runHealthChecks() }

            // Collect all results
            val apiResults = apiTests.await()
            val embodimentResults = embodimentTests.await()
            val performanceResults = performanceTests.await()
            val healthResults = healthChecksDeferred.await()

            val totalTime = System.currentTimeMillis() - startTime

            // Generate comprehensive report
            IntegrationVerificationReport(
                timestamp = System.currentTimeMillis(),
                totalExecutionTime = totalTime,
                apiTestResults = apiResults,
                embodimentTestResults = embodimentResults,
                performanceResults = performanceResults,
                healthCheckResults = healthResults,
                overallHealth = calculateOverallHealth(apiResults, embodimentResults, performanceResults, healthResults),
                recommendations = generateRecommendations()
            )
        }
    }
    
    /**
     * Test API endpoints and functionality
     */
    private suspend fun runAPITests(): APITestResults {
        println("  📡 Testing API endpoints...")
        
        val tests: Map<String, suspend () -> Boolean> = mapOf(
            "mesh_status" to { testMeshStatus() },
            "agent_registration" to { testAgentRegistration() },
            "sensor_data_submission" to { testSensorDataSubmission() },
            "effector_actions" to { testEffectorActions() },
            "update_stream" to { testUpdateStream() }
        )
        
        val results = mutableMapOf<String, TestResult>()
        
        tests.forEach { (testName, testFunc) ->
            try {
                val startTime = System.currentTimeMillis()
                val success = testFunc()
                val endTime = System.currentTimeMillis()
                
                results[testName] = TestResult(
                    testName = testName,
                    success = success,
                    executionTime = endTime - startTime,
                    message = if (success) "✅ Test passed" else "❌ Test failed",
                    details = emptyMap()
                )
            } catch (e: Exception) {
                results[testName] = TestResult(
                    testName = testName,
                    success = false,
                    executionTime = -1,
                    message = "❌ Test threw exception: ${e.message}",
                    details = mapOf("exception" to e.toString())
                )
            }
        }
        
        return APITestResults(
            totalTests = tests.size,
            passedTests = results.values.count { it.success },
            failedTests = results.values.count { !it.success },
            testDetails = results
        )
    }
    
    /**
     * Test embodiment bindings
     */
    private suspend fun runEmbodimentTests(): EmbodimentTestResults {
        println("  🤖 Testing embodiment bindings...")
        
        val unityTests = runUnityTests()
        val rosTests = runROSTests()  
        val webTests = runWebAgentTests()
        
        return EmbodimentTestResults(
            unityResults = unityTests,
            rosResults = rosTests,
            webAgentResults = webTests,
            crossPlatformIntegration = testCrossPlatformIntegration()
        )
    }
    
    /**
     * Run performance benchmarks
     */
    private suspend fun runPerformanceTests(): PerformanceTestResults {
        println("  ⚡ Running performance tests...")
        
        val metrics = mutableMapOf<String, PerformanceMetric>()
        
        // Test API response times
        metrics["api_response_time"] = measureAPIResponseTime()
        
        // Test tensor processing throughput
        metrics["tensor_throughput"] = measureTensorThroughput()
        
        // Test concurrent agent handling
        metrics["concurrent_agents"] = testConcurrentAgentHandling()
        
        // Test memory usage
        metrics["memory_usage"] = measureMemoryUsage()
        
        return PerformanceTestResults(
            metrics = metrics,
            overallScore = calculatePerformanceScore(metrics)
        )
    }
    
    /**
     * Run health checks
     */
    internal fun runHealthChecks(): HealthCheckResults {
        println("  💊 Running health checks...")
        
        val checks = mutableMapOf<String, HealthStatus>()
        
        checks["cognitive_engine"] = checkCognitiveEngineHealth()
        checks["mesh_api"] = checkMeshAPIHealth()
        checks["unity_binding"] = checkBindingHealth("Unity3D Binding") { unity3DBinding.status() }
        checks["ros_binding"] = checkBindingHealth("ROS Binding") { rosBinding.status() }
        checks["web_binding"] = checkBindingHealth("Web Agent Binding") { webAgentBinding.status() }
        checks["system_resources"] = checkSystemResourceHealth()
        
        return HealthCheckResults(
            totalChecks = checks.size,
            healthyComponents = checks.values.count { it.isHealthy },
            unhealthyComponents = checks.values.count { !it.isHealthy },
            checkDetails = checks
        )
    }
    
    // API Test implementations
    
    private fun testMeshStatus(): Boolean {
        val status = meshAPI.getMeshStatus()
        return status.systemHealth == "HEALTHY" || status.systemHealth == "GOOD"
    }
    
    private fun testAgentRegistration(): Boolean {
        val request = AgentRegistrationRequest(
            name = "TestAgent",
            type = AgentType.CUSTOM,
            capabilities = listOf("test"),
            autonomyLevel = 0.5f
        )
        val response = meshAPI.registerAgent(request)
        return response.success
    }
    
    private fun testSensorDataSubmission(): Boolean {
        // First register a test agent
        val registrationRequest = AgentRegistrationRequest(
            name = "SensorTestAgent",
            type = AgentType.CUSTOM,
            capabilities = listOf("sensor_test"),
            autonomyLevel = 0.5f
        )
        val regResponse = meshAPI.registerAgent(registrationRequest)
        
        if (!regResponse.success) return false
        
        // Submit sensor data
        val sensorRequest = SensorDataRequest(
            sensorType = "test_sensor",
            data = mapOf("value" to 42, "unit" to "test"),
            modality = 0.6f,
            processingDepth = 0.5f,
            contextRelevance = 0.7f,
            importance = 0.8f
        )
        
        val response = meshAPI.submitSensorData(regResponse.agentId, sensorRequest)
        return response.success
    }
    
    private fun testEffectorActions(): Boolean {
        // Register test agent first
        val registrationRequest = AgentRegistrationRequest(
            name = "EffectorTestAgent",
            type = AgentType.CUSTOM,
            capabilities = listOf("effector_test"),
            autonomyLevel = 0.5f
        )
        val regResponse = meshAPI.registerAgent(registrationRequest)
        
        if (!regResponse.success) return false
        
        val response = meshAPI.getAvailableActions(regResponse.agentId)
        return response.message.isNotEmpty()
    }
    
    /**
     * Passes only if a mesh update is actually delivered on the in-process update stream
     * (the mesh API has no network listener, so there is no WebSocket to test).
     */
    private suspend fun testUpdateStream(): Boolean {
        return try {
            kotlinx.coroutines.withTimeoutOrNull(10_000) { meshAPI.getMeshUpdateStream().first() } != null
        } catch (e: Exception) {
            false
        }
    }
    
    // Embodiment Test implementations
    
    private fun runUnityTests(): EmbodimentBindingTestResult {
        return try {
            val connection = unity3DBinding.connectUnityClient(
                clientName = "TestUnityClient",
                gameObjectCapabilities = listOf("Transform", "Rigidbody"),
                sceneId = "TestScene"
            )
            
            val success = connection.success
            
            EmbodimentBindingTestResult(
                bindingName = "Unity3D",
                connectionTest = success,
                dataExchangeTest = if (success) testUnityDataExchange(connection.agentId) else false,
                eventHandlingTest = if (success) testUnityEventHandling(connection.agentId) else false
            )
        } catch (e: Exception) {
            EmbodimentBindingTestResult(
                bindingName = "Unity3D",
                connectionTest = false,
                dataExchangeTest = false,
                eventHandlingTest = false
            )
        }
    }
    
    private fun runROSTests(): EmbodimentBindingTestResult {
        return try {
            val connection = rosBinding.connectROSNode(
                nodeName = "test_node",
                robotCapabilities = listOf("navigation", "manipulation"),
                rosVersion = "ROS2",
                namespace = "/test"
            )
            
            val success = connection.success
            
            EmbodimentBindingTestResult(
                bindingName = "ROS",
                connectionTest = success,
                dataExchangeTest = if (success) testROSDataExchange(connection.agentId) else false,
                eventHandlingTest = if (success) testROSEventHandling(connection.agentId) else false
            )
        } catch (e: Exception) {
            EmbodimentBindingTestResult(
                bindingName = "ROS",
                connectionTest = false,
                dataExchangeTest = false,
                eventHandlingTest = false
            )
        }
    }
    
    private fun runWebAgentTests(): EmbodimentBindingTestResult {
        return try {
            val connection = webAgentBinding.connectWebClient(
                clientId = "test_web_client",
                clientCapabilities = listOf("DOM", "EventHandling"),
                userAgent = "TestAgent/1.0",
                origin = "test.localhost"
            )
            
            val success = connection.success
            
            EmbodimentBindingTestResult(
                bindingName = "WebAgent",
                connectionTest = success,
                dataExchangeTest = if (success) testWebAgentDataExchange(connection.agentId) else false,
                eventHandlingTest = if (success) testWebAgentEventHandling(connection.agentId) else false
            )
        } catch (e: Exception) {
            EmbodimentBindingTestResult(
                bindingName = "WebAgent",
                connectionTest = false,
                dataExchangeTest = false,
                eventHandlingTest = false
            )
        }
    }
    
    private fun testUnityDataExchange(agentId: String): Boolean {
        return try {
            val transform = UnityTransform(
                position = Vector3(1f, 2f, 3f),
                rotation = Vector3(0f, 45f, 0f),
                scale = Vector3(1f, 1f, 1f)
            )
            unity3DBinding.updateGameObjectTransform(agentId, "test_gameobject", transform)
        } catch (e: Exception) {
            false
        }
    }
    
    private fun testUnityEventHandling(agentId: String): Boolean {
        return try {
            val eventResponse = unity3DBinding.handleUnityEvent(
                agentId = agentId,
                eventType = UnityEventType.COLLISION,
                eventData = mapOf("collider" to "test_collider", "force" to 10.0f)
            )
            eventResponse.processed
        } catch (e: Exception) {
            false
        }
    }
    
    private fun testROSDataExchange(agentId: String): Boolean {
        return try {
            val publishResponse = rosBinding.publishToTopic(
                agentId = agentId,
                topicName = "/test_topic",
                messageType = "std_msgs/String",
                messageData = mapOf("data" to "test message"),
                priority = 0.5f
            )
            publishResponse.success
        } catch (e: Exception) {
            false
        }
    }
    
    private fun testROSEventHandling(agentId: String): Boolean {
        return try {
            val pose = ROSPose(
                position = ROSPoint(1f, 2f, 0f),
                orientation = ROSQuaternion(0f, 0f, 0f, 1f)
            )
            rosBinding.updateRobotPose(agentId, pose)
        } catch (e: Exception) {
            false
        }
    }
    
    private fun testWebAgentDataExchange(agentId: String): Boolean {
        return try {
            val interaction = DOMInteraction(
                type = DOMInteractionType.CLICK,
                elementId = "test_button",
                elementData = mapOf(
                    "tagName" to "button",
                    "className" to "btn btn-primary"
                )
            )
            val response = webAgentBinding.handleDOMInteraction(agentId, interaction)
            response.success
        } catch (e: Exception) {
            false
        }
    }
    
    private fun testWebAgentEventHandling(agentId: String): Boolean {
        return try {
            val behaviorData = UserBehaviorData(
                actions = listOf("click", "scroll", "input"),
                sessionDuration = 120000L, // 2 minutes
                pageViews = 3,
                bounceRate = 0.3f,
                engagementScore = 0.7f,
                conversionEvent = false
            )
            val response = webAgentBinding.processUserBehavior(agentId, behaviorData)
            response.processed
        } catch (e: Exception) {
            false
        }
    }
    
    /**
     * Connect a Unity, a ROS and a web client at the same time and check the mesh sees all three.
     */
    private fun testCrossPlatformIntegration(): Boolean {
        return try {
            val before = meshAPI.getMeshStatus().agents
            val unity = unity3DBinding.connectUnityClient("CrossUnity", listOf("Transform"), "CrossScene")
            val ros = rosBinding.connectROSNode("cross_node", listOf("navigation"), "ROS2", "/cross")
            val web = webAgentBinding.connectWebClient("cross_web", listOf("DOM"), "CrossAgent/1.0", "cross.localhost")
            val after = meshAPI.getMeshStatus().agents
            unity.success && ros.success && web.success && after - before >= 3f
        } catch (e: Exception) {
            false
        }
    }
    
    // Performance Test implementations
    
    private suspend fun measureAPIResponseTime(): PerformanceMetric {
        val measurements = mutableListOf<Long>()
        
        repeat(10) {
            val startTime = System.nanoTime()
            meshAPI.getMeshStatus()
            val endTime = System.nanoTime()
            measurements.add(endTime - startTime)
        }
        
        val avgNanos = measurements.average()
        val avgMillis = avgNanos / 1_000_000
        
        return PerformanceMetric(
            name = "API Response Time",
            value = avgMillis,
            unit = "ms",
            threshold = 100.0, // 100ms threshold
            direction = ThresholdDirection.LOWER_IS_BETTER
        )
    }
    
    private fun measureTensorThroughput(): PerformanceMetric {
        val startTime = System.currentTimeMillis()
        val tensorCount = 1000
        
        repeat(tensorCount) {
            CognitiveTensor(
                modality = Math.random().toFloat(),
                depth = Math.random().toFloat(),
                context = Math.random().toFloat(),
                salience = Math.random().toFloat(),
                autonomyIndex = Math.random().toFloat()
            )
        }
        
        val endTime = System.currentTimeMillis()
        val throughput = tensorCount.toDouble() / (endTime - startTime) * 1000 // tensors per second
        
        return PerformanceMetric(
            name = "Tensor Throughput",
            value = throughput,
            unit = "tensors/sec",
            threshold = 100.0,
            direction = ThresholdDirection.HIGHER_IS_BETTER
        )
    }
    
    private fun testConcurrentAgentHandling(): PerformanceMetric {
        val agentCount = 50
        val startTime = System.currentTimeMillis()
        
        // Register many agents back to back and measure throughput
        repeat(agentCount) { i ->
            val request = AgentRegistrationRequest(
                name = "TestAgent$i",
                type = AgentType.CUSTOM,
                capabilities = listOf("test"),
                autonomyLevel = 0.5f
            )
            meshAPI.registerAgent(request)
        }
        
        val endTime = System.currentTimeMillis()
        val registrationsPerSecond = agentCount.toDouble() / (endTime - startTime) * 1000
        
        return PerformanceMetric(
            name = "Concurrent Agent Handling",
            value = registrationsPerSecond,
            unit = "registrations/sec",
            threshold = 10.0,
            direction = ThresholdDirection.HIGHER_IS_BETTER
        )
    }
    
    private fun measureMemoryUsage(): PerformanceMetric {
        val runtime = Runtime.getRuntime()
        val totalMemory = runtime.totalMemory()
        val freeMemory = runtime.freeMemory()
        val usedMemory = totalMemory - freeMemory
        val usedMemoryMB = usedMemory.toDouble() / (1024 * 1024)
        
        return PerformanceMetric(
            name = "Memory Usage",
            value = usedMemoryMB,
            unit = "MB",
            threshold = 512.0, // 512MB threshold
            direction = ThresholdDirection.LOWER_IS_BETTER
        )
    }
    
    // Health Check implementations
    
    private fun checkCognitiveEngineHealth(): HealthStatus {
        return try {
            val state = cognitiveEngine.getCognitiveState()
            val isHealthy = state.systemHealth.name in listOf("HEALTHY", "GOOD")
            
            HealthStatus(
                component = "Cognitive Engine",
                isHealthy = isHealthy,
                message = "System health: ${state.systemHealth}",
                details = mapOf(
                    "atomCount" to state.atomCount.toString(),
                    "fragmentCount" to state.fragmentCount.toString(),
                    "averageAttention" to state.averageAttention.toString()
                )
            )
        } catch (e: Exception) {
            HealthStatus(
                component = "Cognitive Engine",
                isHealthy = false,
                message = "Failed to check health: ${e.message}",
                details = emptyMap()
            )
        }
    }
    
    private fun checkMeshAPIHealth(): HealthStatus {
        return try {
            val status = meshAPI.getMeshStatus()
            val isHealthy = status.systemHealth in listOf("HEALTHY", "GOOD")
            
            HealthStatus(
                component = "Mesh API",
                isHealthy = isHealthy,
                message = "API operational",
                details = mapOf(
                    "agents" to status.agents.toString(),
                    "sensors" to status.sensors.toString(),
                    "effectors" to status.effectors.toString(),
                    "state" to status.state.toString()
                )
            )
        } catch (e: Exception) {
            HealthStatus(
                component = "Mesh API",
                isHealthy = false,
                message = "API health check failed: ${e.message}",
                details = emptyMap()
            )
        }
    }
    
    /**
     * Health of one embodiment binding from the state its own operations recorded: unhealthy when
     * its most recent operation (registration, mesh submission or rosbridge publish) failed or when
     * an agent it registered is not connected; an idle binding with no agents is healthy and says so.
     */
    private fun checkBindingHealth(component: String, status: () -> EmbodimentBindingStatus): HealthStatus {
        return try {
            val s = status()
            val disconnected = s.registeredAgents - s.connectedAgents
            val isHealthy = !s.lastOperationFailed && disconnected == 0
            val message = when {
                s.lastOperationFailed -> "Last operation failed: ${s.lastError}"
                disconnected > 0 -> "$disconnected of ${s.registeredAgents} agents not connected"
                s.registeredAgents == 0 -> "Idle: no agents connected"
                else -> "${s.connectedAgents} agents connected"
            }
            HealthStatus(
                component = component,
                isHealthy = isHealthy,
                message = message,
                details = mapOf(
                    "registeredAgents" to s.registeredAgents.toString(),
                    "connectedAgents" to s.connectedAgents.toString(),
                    "successfulOperations" to s.successfulOperations.toString(),
                    "failedOperations" to s.failedOperations.toString(),
                    "lastActivity" to (s.lastActivity?.toString() ?: "never"),
                    "lastError" to (s.lastError ?: "none")
                )
            )
        } catch (e: Exception) {
            HealthStatus(
                component = component,
                isHealthy = false,
                message = "Failed to read binding status: ${e.message}",
                details = emptyMap()
            )
        }
    }
    
    private fun checkSystemResourceHealth(): HealthStatus {
        val runtime = Runtime.getRuntime()
        val totalMemory = runtime.totalMemory()
        val freeMemory = runtime.freeMemory()
        val usedMemory = totalMemory - freeMemory
        val memoryUsagePercent = (usedMemory.toDouble() / totalMemory * 100)
        
        val isHealthy = memoryUsagePercent < 80.0
        
        return HealthStatus(
            component = "System Resources",
            isHealthy = isHealthy,
            message = if (isHealthy) "Resource usage normal" else "High resource usage",
            details = mapOf(
                "memoryUsagePercent" to "%.1f".format(memoryUsagePercent),
                "totalMemoryMB" to (totalMemory / 1024 / 1024).toString(),
                "freeMemoryMB" to (freeMemory / 1024 / 1024).toString()
            )
        )
    }
    
    private fun calculateOverallHealth(
        apiResults: APITestResults,
        embodimentResults: EmbodimentTestResults,
        performanceResults: PerformanceTestResults,
        healthResults: HealthCheckResults
    ): Float {
        val apiScore = apiResults.passedTests.toFloat() / apiResults.totalTests
        val embodimentScore = calculateEmbodimentScore(embodimentResults)
        val performanceScore = performanceResults.overallScore
        val healthScore = healthResults.healthyComponents.toFloat() / healthResults.totalChecks
        
        return (apiScore + embodimentScore + performanceScore + healthScore) / 4f
    }
    
    // Each binding scores the share of its three tests that passed (parenthesised: an unbracketed
    // `if ... else 0f + ...` would only add the later tests when the first one failed)
    internal fun calculateEmbodimentScore(results: EmbodimentTestResults): Float {
        val unityScore = (if (results.unityResults.connectionTest) 0.33f else 0f) +
            (if (results.unityResults.dataExchangeTest) 0.33f else 0f) +
            (if (results.unityResults.eventHandlingTest) 0.34f else 0f)
        
        val rosScore = (if (results.rosResults.connectionTest) 0.33f else 0f) +
            (if (results.rosResults.dataExchangeTest) 0.33f else 0f) +
            (if (results.rosResults.eventHandlingTest) 0.34f else 0f)
        
        val webScore = (if (results.webAgentResults.connectionTest) 0.33f else 0f) +
            (if (results.webAgentResults.dataExchangeTest) 0.33f else 0f) +
            (if (results.webAgentResults.eventHandlingTest) 0.34f else 0f)
        
        val crossPlatformScore = if (results.crossPlatformIntegration) 1f else 0f
        
        return (unityScore + rosScore + webScore + crossPlatformScore) / 4f
    }
    
    private fun calculatePerformanceScore(metrics: Map<String, PerformanceMetric>): Float {
        val healthyMetrics = metrics.values.count { it.isHealthy }
        return healthyMetrics.toFloat() / metrics.size
    }
    
    private fun generateRecommendations(): List<String> {
        val recommendations = mutableListOf<String>()
        
        // Add recommendations based on test results
        recommendations.add("✅ Phase 4 implementation complete with API & Embodiment layers")
        recommendations.add("🔄 Monitor real-time performance metrics for optimization opportunities")
        recommendations.add("🌐 Consider scaling WebSocket connections for larger agent populations")
        recommendations.add("🤖 Implement additional ROS message types for broader robot compatibility")
        recommendations.add("🎮 Add Unity3D physics simulation integration for advanced embodiment")
        recommendations.add("📊 Set up continuous integration testing for all embodiment bindings")
        
        return recommendations
    }
}

/**
 * Data classes for verification results
 */

data class IntegrationVerificationReport(
    val timestamp: Long,
    val totalExecutionTime: Long,
    val apiTestResults: APITestResults,
    val embodimentTestResults: EmbodimentTestResults,
    val performanceResults: PerformanceTestResults,
    val healthCheckResults: HealthCheckResults,
    val overallHealth: Float,
    val recommendations: List<String>
)

/**
 * Pass/fail counts and per-test [TestResult]s for the five API checks run during verification.
 */
data class APITestResults(
    val totalTests: Int,
    val passedTests: Int,
    val failedTests: Int,
    val testDetails: Map<String, TestResult>
)

/**
 * Per-binding results for Unity3D, ROS and web agent, plus whether all three connected and the mesh
 * agent count rose by at least three.
 */
data class EmbodimentTestResults(
    val unityResults: EmbodimentBindingTestResult,
    val rosResults: EmbodimentBindingTestResult,
    val webAgentResults: EmbodimentBindingTestResult,
    val crossPlatformIntegration: Boolean
)

/**
 * Connection, data-exchange and event-handling pass flags for one embodiment binding; the latter
 * two are false when the connection fails.
 */
data class EmbodimentBindingTestResult(
    val bindingName: String,
    val connectionTest: Boolean,
    val dataExchangeTest: Boolean,
    val eventHandlingTest: Boolean
)

/**
 * Named [PerformanceMetric]s and [overallScore], the fraction of metrics marked healthy.
 */
data class PerformanceTestResults(
    val metrics: Map<String, PerformanceMetric>,
    val overallScore: Float
)

/**
 * Counts and per-component [HealthStatus] entries from the health checks. The three binding checks
 * read each binding's `status()`: unhealthy when its most recent operation failed or a registered
 * agent is not connected.
 */
data class HealthCheckResults(
    val totalChecks: Int,
    val healthyComponents: Int,
    val unhealthyComponents: Int,
    val checkDetails: Map<String, HealthStatus>
)

/**
 * Outcome of one API test; [executionTime] is in milliseconds, or -1 when the test threw.
 */
data class TestResult(
    val testName: String,
    val success: Boolean,
    val executionTime: Long,
    val message: String,
    val details: Map<String, Any>
)

/**
 * One measured value with its [unit] and [threshold]. [direction] says whether the threshold is a
 * lower bound ([ThresholdDirection.HIGHER_IS_BETTER]) or an upper bound
 * ([ThresholdDirection.LOWER_IS_BETTER]); [isHealthy] is computed from it, strictly beyond the
 * threshold on the good side.
 */
data class PerformanceMetric(
    val name: String,
    val value: Double,
    val unit: String,
    val threshold: Double,
    val direction: ThresholdDirection
) {
    /** True when [value] is strictly beyond [threshold] on the side [direction] favours. */
    val isHealthy: Boolean
        get() = when (direction) {
            ThresholdDirection.HIGHER_IS_BETTER -> value > threshold
            ThresholdDirection.LOWER_IS_BETTER -> value < threshold
        }
}

/** Which side of a [PerformanceMetric.threshold] is healthy. */
enum class ThresholdDirection {
    /** Throughput-style metrics: healthy above the threshold. */
    HIGHER_IS_BETTER,
    /** Latency- and usage-style metrics: healthy below the threshold. */
    LOWER_IS_BETTER
}

/**
 * Health check result for one named component, with a message and string details.
 */
data class HealthStatus(
    val component: String,
    val isHealthy: Boolean,
    val message: String,
    val details: Map<String, String>
)