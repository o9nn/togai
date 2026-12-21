package org.ninecog.cognitive.api

import org.ninecog.cognitive.CognitiveEngine
import org.ninecog.cognitive.CognitiveTensor
import org.ninecog.cognitive.ProcessingResult
import org.ninecog.cognitive.hypergraph.Atom
import org.ninecog.cognitive.hypergraph.AtomType
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

/**
 * Phase 4: Distributed Cognitive Mesh API
 * 
 * REST/WebSocket API server for exposing cognitive mesh capabilities
 * to external systems including Unity3D, ROS, and web agents.
 * 
 * Tensor signature: [agents, sensors, effectors, state]
 * - agents: Connected embodied agents count
 * - sensors: Active sensor inputs from agents
 * - effectors: Available action outputs for agents  
 * - state: Current mesh synchronization state
 */
class CognitiveMeshAPI(
    private val cognitiveEngine: CognitiveEngine,
    private val port: Int = 8080
) {
    
    private val connectedAgents = ConcurrentHashMap<String, ConnectedAgent>()
    private val sensorStreams = ConcurrentHashMap<String, SensorStream>()
    private val effectorChannels = ConcurrentHashMap<String, EffectorChannel>()
    private val meshState = MeshState()

    // Hypergraph atom id of each registered agent's own atom
    private val agentAtomIds = ConcurrentHashMap<String, String>()
    // Hypergraph atom ids of the sensor readings each agent submitted, in submission order
    private val agentSensorAtomIds = ConcurrentHashMap<String, MutableList<String>>()
    // Atom id of the latest reading per sensor stream ("<agentId>-<sensorType>")
    private val lastStreamAtomIds = ConcurrentHashMap<String, String>()
    private val sensorSequence = java.util.concurrent.atomic.AtomicLong(0)
    
    private val updateChannel = Channel<MeshUpdate>()
    
    /**
     * Start the API server with REST and WebSocket endpoints
     */
    suspend fun start() {
        println("🌐 Starting Cognitive Mesh API on port $port")
        
        // Initialize mesh state monitoring
        startMeshMonitoring()
        
        // The API is served in-process (call its methods directly); no network listener is opened
        println("✅ Cognitive Mesh API ready (in-process; no HTTP/WebSocket listener on port $port)")
        println("   🤖 Agents: ${connectedAgents.size}")
        println("   📊 Sensors: ${sensorStreams.size}")
        println("   ⚡ Effectors: ${effectorChannels.size}")
    }
    
    /**
     * REST API: Get current mesh status
     * GET /api/v1/mesh/status
     */
    fun getMeshStatus(): MeshStatusResponse {
        val cognitiveState = cognitiveEngine.getCognitiveState()
        val meshTensor = createMeshTensor()
        
        return MeshStatusResponse(
            agents = connectedAgents.size.toFloat(),
            sensors = sensorStreams.size.toFloat(), 
            effectors = effectorChannels.size.toFloat(),
            state = meshState.synchronizationLevel,
            totalAtoms = cognitiveState.atomCount,
            activeFragments = cognitiveState.fragmentCount,
            systemHealth = cognitiveState.systemHealth.name,
            averageAttention = cognitiveState.averageAttention,
            meshTensor = meshTensor
        )
    }
    
    /**
     * REST API: Register a new agent
     * POST /api/v1/agents/register
     */
    fun registerAgent(request: AgentRegistrationRequest): AgentRegistrationResponse {
        val agentId = "agent-${System.currentTimeMillis()}-${(Math.random() * 1000).toInt()}"
        
        val agent = ConnectedAgent(
            id = agentId,
            name = request.name,
            type = request.type,
            capabilities = request.capabilities,
            lastSeen = System.currentTimeMillis(),
            isActive = true,
            autonomyLevel = request.autonomyLevel ?: request.type.baseAutonomy()
        )
        
        connectedAgents[agentId] = agent
        
        // Add agent to cognitive system
        val agentTensor = CognitiveTensor(
            modality = when(request.type) {
                AgentType.UNITY3D -> 0.9f
                AgentType.ROS_ROBOT -> 0.8f
                AgentType.WEB_AGENT -> 0.7f
                AgentType.CUSTOM -> 0.6f
            },
            depth = request.capabilities.size.toFloat() / 10f,
            context = 0.8f,
            salience = 0.7f,
            autonomyIndex = agent.autonomyLevel
        )
        
        val agentAtomName = "agent-$agentId"
        if (cognitiveEngine.addCognitivePrimitive(
                name = agentAtomName,
                type = AtomType.CONCEPT,
                tensor = agentTensor
            )
        ) {
            cognitiveEngine.findAtoms { it.name == agentAtomName }.firstOrNull()?.let {
                agentAtomIds[agentId] = it.id
            }
        }
        
        updateMeshState()
        
        return AgentRegistrationResponse(
            agentId = agentId,
            success = true,
            message = "Agent registered successfully",
            apiEndpoints = ApiEndpoints(
                status = "/api/v1/agents/$agentId/status",
                sensors = "/api/v1/agents/$agentId/sensors", 
                effectors = "/api/v1/agents/$agentId/effectors",
                websocket = "/ws/agents/$agentId"
            )
        )
    }
    
    /**
     * REST API: Submit sensor data from agent
     * POST /api/v1/agents/{agentId}/sensors
     *
     * Stores the reading as an EVALUATION atom in the hypergraph (short-term importance = request importance,
     * truth confidence = context relevance), links it to the agent's atom and to the previous reading of the
     * same sensor, and spreads activation from it. The response reports:
     * - `processed`: whether the atom was actually stored;
     * - `attentionLevel`: mean short-term importance (clamped to 0..1) of the stored atom and every atom the
     *   spreading reached, read back from the hypergraph;
     * - `relatedAtoms`: how many other atoms the spreading reached;
     * - `recommendations`: derived from those results and the request: a resubmit hint when nothing was stored,
     *   importance at or above 0.8, context relevance below 0.3, no related atoms, an importance change of at
     *   least 0.2 against the previous reading of the same sensor, and agent capabilities whose name matches
     *   the sensor type.
     */
    fun submitSensorData(agentId: String, request: SensorDataRequest): SensorDataResponse {
        val agent = connectedAgents[agentId]
            ?: return SensorDataResponse(false, "Agent not found")

        val streamId = "${agentId}-${request.sensorType}"
        val atomId = "sensor-$streamId-${sensorSequence.incrementAndGet()}"
        val previousAtom = lastStreamAtomIds[streamId]?.let { previousId ->
            cognitiveEngine.findAtoms { it.id == previousId }.firstOrNull()
        }

        val stored = cognitiveEngine.addAtom(
            id = atomId,
            type = AtomType.EVALUATION,
            name = atomId,
            truthStrength = 1.0f, // the sensor did report this reading
            truthConfidence = request.contextRelevance.coerceIn(0f, 1f),
            attentionSTI = request.importance.coerceIn(0f, 1f),
            attentionLTI = 0f
        )
        val processed = stored is ProcessingResult.Success

        var attentionLevel = 0f
        var relatedCount = 0
        if (processed) {
            agentAtomIds[agentId]?.let { cognitiveEngine.addLink(atomId, it, "observed-by") }
            previousAtom?.let { cognitiveEngine.addLink(atomId, it.id, "follows") }
            lastStreamAtomIds[streamId] = atomId
            agentSensorAtomIds.getOrPut(agentId) { java.util.Collections.synchronizedList(mutableListOf()) }
                .add(atomId)

            val reached = cognitiveEngine.performActivationSpreading(listOf(atomId)).activationMap.keys
            relatedCount = (reached - atomId).size
            val touched = cognitiveEngine.findAtoms { it.id in reached || it.id == atomId }
            attentionLevel = meanAttention(touched)
        }

        // Update sensor stream
        sensorStreams[streamId] = SensorStream(
            agentId = agentId,
            sensorType = request.sensorType,
            lastUpdate = System.currentTimeMillis(),
            isActive = true,
            dataPoints = listOf(request.data)
        )

        agent.lastSeen = System.currentTimeMillis()
        updateMeshState()

        return SensorDataResponse(
            success = processed,
            message = if (processed) "Sensor data processed" else "Sensor data not stored: ${(stored as ProcessingResult.Failure).error}",
            cognitiveResponse = CognitiveProcessingResponse(
                processed = processed,
                attentionLevel = attentionLevel,
                relatedAtoms = relatedCount,
                recommendations = buildRecommendations(agent, request, processed, relatedCount, previousAtom)
            )
        )
    }

    /**
     * REST API: Get available actions for agent
     * GET /api/v1/agents/{agentId}/effectors
     */
    fun getAvailableActions(agentId: String): EffectorActionsResponse {
        val agent = connectedAgents[agentId]
            ?: return EffectorActionsResponse(emptyList(), "Agent not found")
        
        // Generate actions based on cognitive state and agent capabilities
        val actions = generateActionsForAgent(agent)
        
        return EffectorActionsResponse(
            actions = actions,
            message = "Available actions for ${agent.name}"
        )
    }
    
    /**
     * WebSocket: Stream real-time mesh updates
     */
    fun getMeshUpdateStream(): Flow<MeshUpdate> = flow {
        while (true) {
            val update = updateChannel.receive()
            emit(update)
        }
    }
    
    /**
     * WebSocket: Agent-specific real-time connection
     */
    fun getAgentStream(agentId: String): Flow<AgentUpdate> = flow {
        while (true) {
            delay(1000) // Update every second
            val agent = connectedAgents[agentId]
            if (agent != null) {
                emit(AgentUpdate(
                    agentId = agentId,
                    timestamp = System.currentTimeMillis(),
                    status = if (agent.isActive) "active" else "inactive",
                    cognitiveState = getAgentCognitiveState(agentId) ?: return@flow,
                    availableActions = generateActionsForAgent(agent).size,
                    sensorData = getSensorSummaryForAgent(agentId)
                ))
            }
        }
    }
    
    /**
     * Create distributed mesh tensor with current state
     */
    private fun createMeshTensor(): CognitiveTensor {
        return CognitiveTensor(
            modality = connectedAgents.size.toFloat() / 10f, // agents
            depth = sensorStreams.size.toFloat() / 20f,      // sensors
            context = effectorChannels.size.toFloat() / 15f,  // effectors  
            salience = meshState.synchronizationLevel,         // state
            autonomyIndex = calculateMeshAutonomy()
        )
    }
    
    private fun startMeshMonitoring() {
        CoroutineScope(Dispatchers.Default).launch {
            while (true) {
                delay(5000) // Update every 5 seconds
                updateMeshState()
                
                val update = MeshUpdate(
                    timestamp = System.currentTimeMillis(),
                    agents = connectedAgents.size,
                    sensors = sensorStreams.size,
                    effectors = effectorChannels.size,
                    state = meshState.synchronizationLevel,
                    cognitiveHealth = cognitiveEngine.verify().healthPercentage
                )
                
                updateChannel.trySend(update)
            }
        }
    }
    
    private fun updateMeshState() {
        val activeAgents = connectedAgents.values.count { 
            it.isActive && (System.currentTimeMillis() - it.lastSeen) < 60000 
        }
        val activeSensors = sensorStreams.values.count {
            it.isActive && (System.currentTimeMillis() - it.lastUpdate) < 30000
        }
        
        meshState.synchronizationLevel = when {
            activeAgents == 0 -> 0.0f
            activeSensors.toFloat() / activeAgents > 0.8f -> 0.9f
            activeSensors.toFloat() / activeAgents > 0.5f -> 0.7f
            else -> 0.4f
        }
        meshState.lastUpdate = System.currentTimeMillis()
    }
    
    private fun calculateMeshAutonomy(): Float {
        if (connectedAgents.isEmpty()) return 0.0f

        return connectedAgents.values.map { it.autonomyLevel }.average().toFloat()
    }

    /** Mean short-term importance of [atoms], each clamped to 0..1; 0 for no atoms. */
    private fun meanAttention(atoms: List<Atom>): Float =
        if (atoms.isEmpty()) 0f else atoms.map { it.attentionValue.sti.coerceIn(0f, 1f) }.average().toFloat()

    /** Sensor atoms submitted by [agentId] that are still in the hypergraph. */
    private fun sensorAtomsForAgent(agentId: String): List<Atom> {
        val submitted = agentSensorAtomIds[agentId] ?: return emptyList()
        val ids = synchronized(submitted) { submitted.toSet() }
        if (ids.isEmpty()) return emptyList()
        return cognitiveEngine.findAtoms { it.id in ids }
    }

    private fun buildRecommendations(
        agent: ConnectedAgent,
        request: SensorDataRequest,
        processed: Boolean,
        relatedCount: Int,
        previousAtom: Atom?
    ): List<String> {
        val sensor = request.sensorType
        if (!processed) return listOf("Resubmit $sensor reading: it was not stored in the hypergraph")

        val recommendations = mutableListOf<String>()
        if (request.importance >= 0.8f) {
            recommendations += "Prioritise $sensor: importance ${fmt(request.importance)} is at or above 0.80"
        }
        if (request.contextRelevance < 0.3f) {
            recommendations += "Check $sensor context: relevance ${fmt(request.contextRelevance)} is below 0.30"
        }
        if (relatedCount == 0) {
            recommendations += "No related atoms reached from $sensor reading; more readings are needed for context"
        }
        if (previousAtom != null) {
            val before = previousAtom.attentionValue.sti.coerceIn(0f, 1f)
            val now = request.importance.coerceIn(0f, 1f)
            if (now - before >= 0.2f) {
                recommendations += "$sensor importance rose from ${fmt(before)} to ${fmt(now)} since the previous reading"
            } else if (before - now >= 0.2f) {
                recommendations += "$sensor importance fell from ${fmt(before)} to ${fmt(now)} since the previous reading"
            }
        }
        val sensorLower = sensor.lowercase()
        agent.capabilities
            .filter { cap -> cap.isNotBlank() && (cap.lowercase() in sensorLower || sensorLower in cap.lowercase()) }
            .forEach { cap -> recommendations += "Respond to $sensor with capability '$cap'" }
        return recommendations
    }

    private fun fmt(value: Float): String = String.format(java.util.Locale.ROOT, "%.2f", value)

    /**
     * Actions for [agent]: its type's configured catalog, with priorities blended with the agent's own attention
     * once it has stored readings (see [AvailableAction]).
     */
    private fun generateActionsForAgent(agent: ConnectedAgent): List<AvailableAction> {
        val atoms = sensorAtomsForAgent(agent.id)
        if (atoms.isEmpty()) return actionCatalog(agent.type)
        val attention = meanAttention(atoms)
        return actionCatalog(agent.type).map { it.copy(priority = (it.priority + attention) / 2f) }
    }

    /** Configured action catalog per agent type; [AvailableAction.priority] holds the configured base priority. */
    private fun actionCatalog(type: AgentType): List<AvailableAction> = when (type) {
        AgentType.UNITY3D -> listOf(
            AvailableAction(
                id = "unity-move",
                name = "Move GameObject",
                description = "Move a GameObject to a new position",
                parameters = mapOf("position" to "Vector3", "duration" to "float"),
                priority = 0.8f
            ),
            AvailableAction(
                id = "unity-animate",
                name = "Trigger Animation",
                description = "Start an animation on the agent",
                parameters = mapOf("animation" to "string", "loop" to "boolean"),
                priority = 0.7f
            )
        )
        AgentType.ROS_ROBOT -> listOf(
            AvailableAction(
                id = "ros-move",
                name = "Move Robot",
                description = "Move robot to target position",
                parameters = mapOf("x" to "float", "y" to "float", "z" to "float"),
                priority = 0.8f
            ),
            AvailableAction(
                id = "ros-publish",
                name = "Publish Status",
                description = "Publish robot status to ROS topic",
                parameters = mapOf("topic" to "string", "message" to "object"),
                priority = 0.6f
            )
        )
        AgentType.WEB_AGENT -> listOf(
            AvailableAction(
                id = "web-update",
                name = "Update Interface",
                description = "Update web interface elements",
                parameters = mapOf("element" to "string", "content" to "object"),
                priority = 0.8f
            ),
            AvailableAction(
                id = "web-notify",
                name = "Send Notification",
                description = "Show notification to user",
                parameters = mapOf("message" to "string", "type" to "string"),
                priority = 0.6f
            )
        )
        AgentType.CUSTOM -> listOf(
            AvailableAction(
                id = "custom-process",
                name = "Process Data",
                description = "Process incoming data",
                parameters = mapOf("data" to "object"),
                priority = 0.5f
            )
        )
    }

    /**
     * Per-agent cognitive state computed from the atoms the agent submitted, or null if the agent is not registered.
     */
    fun getAgentCognitiveState(agentId: String): AgentCognitiveState? {
        val agent = connectedAgents[agentId] ?: return null
        val atoms = sensorAtomsForAgent(agentId)
        return AgentCognitiveState(
            attention = meanAttention(atoms),
            activeFragments = atoms.count { it.attentionValue.totalImportance() >= ACTIVE_ATTENTION_THRESHOLD },
            relatedAtoms = findRelatedAtomsForAgent(agentId).size,
            autonomyLevel = agent.autonomyLevel
        )
    }

    private fun findRelatedAtomsForAgent(agentId: String): List<Atom> {
        // Atoms this agent registered or that were named after it (e.g. "agent-<id>", "sensor-<id>-...")
        return cognitiveEngine.findAtoms { agentId in it.name }
    }

    private fun getSensorSummaryForAgent(agentId: String): Map<String, Any> {
        val agentSensors = sensorStreams.values.filter { it.agentId == agentId }
        
        return mapOf(
            "activeSensors" to agentSensors.size,
            "lastUpdate" to (agentSensors.maxByOrNull { it.lastUpdate }?.lastUpdate ?: 0L),
            "sensorTypes" to agentSensors.map { it.sensorType }.distinct()
        )
    }
}

// Data classes for API

/**
 * Connected agent representation
 */
data class ConnectedAgent(
    val id: String,
    val name: String,
    val type: AgentType,
    val capabilities: List<String>,
    var lastSeen: Long,
    var isActive: Boolean,
    /** Autonomy of this agent: the level given at registration, or its type's configured [AgentType.baseAutonomy]. */
    val autonomyLevel: Float = type.baseAutonomy()
)

/**
 * Types of embodied agents
 */
enum class AgentType {
    UNITY3D,
    ROS_ROBOT, 
    WEB_AGENT,
    CUSTOM;
    
    /**
     * Configured default autonomy for agents of this type (between 0.5 and 0.8). It is configuration, not a
     * measurement; it is used only for agents registered without an explicit autonomy level.
     */
    fun baseAutonomy(): Float = when (this) {
        UNITY3D -> 0.7f
        ROS_ROBOT -> 0.8f
        WEB_AGENT -> 0.6f
        CUSTOM -> 0.5f
    }
}

/**
 * Sensor data stream
 */
data class SensorStream(
    val agentId: String,
    val sensorType: String,
    var lastUpdate: Long,
    var isActive: Boolean,
    val dataPoints: List<Any>
)

/**
 * Effector action channel
 */
data class EffectorChannel(
    val agentId: String,
    val effectorType: String,
    var lastAction: Long,
    var isActive: Boolean
)

/**
 * Overall mesh synchronization state
 */
data class MeshState(
    var synchronizationLevel: Float = 0.0f,
    var lastUpdate: Long = System.currentTimeMillis()
)

// API Request/Response classes

/**
 * Response for `getMeshStatus`: agent, sensor and effector counts (as floats), the mesh synchronization level, and engine-wide atom, fragment, health and attention figures.
 */
data class MeshStatusResponse(
    val agents: Float,
    val sensors: Float, 
    val effectors: Float,
    val state: Float,
    val totalAtoms: Int,
    val activeFragments: Int,
    val systemHealth: String,
    val averageAttention: Float,
    val meshTensor: CognitiveTensor
)

/**
 * Request to register an agent; [autonomyLevel] becomes the agent's autonomy (and the autonomy index of its
 * tensors). When null, the type's configured [AgentType.baseAutonomy] is used.
 */
data class AgentRegistrationRequest(
    val name: String,
    val type: AgentType,
    val capabilities: List<String>,
    val autonomyLevel: Float? = null
)

/** Result of `registerAgent`, with the generated agent id and its per-agent endpoint paths. */
data class AgentRegistrationResponse(
    val agentId: String,
    val success: Boolean,
    val message: String,
    val apiEndpoints: ApiEndpoints
)

/**
 * Path strings built from the agent id at registration time for status, sensors, effectors and WebSocket.
 */
data class ApiEndpoints(
    val status: String,
    val sensors: String,
    val effectors: String,
    val websocket: String
)

/**
 * Sensor reading from an agent; the four numeric fields become the modality, depth, context and salience of the stored sensor tensor.
 */
data class SensorDataRequest(
    val sensorType: String,
    val data: Any,
    val modality: Float,
    val processingDepth: Float,
    val contextRelevance: Float,
    val importance: Float
)

/** Result of `submitSensorData`; [cognitiveResponse] is null when the agent is not found. */
data class SensorDataResponse(
    val success: Boolean,
    val message: String,
    val cognitiveResponse: CognitiveProcessingResponse? = null
)

/**
 * Processing summary returned for sensor data.
 *
 * [processed] is true only if the reading was stored as an atom in the hypergraph. [attentionLevel] is the
 * mean short-term importance (clamped to 0..1) of the stored atom and the atoms activation spreading from it
 * reached, read back from the hypergraph. [relatedAtoms] is the number of other atoms that spreading reached
 * through hypergraph links (the agent's atom and its earlier readings). [recommendations] are computed from
 * these results and the request values (see `CognitiveMeshAPI.submitSensorData`).
 */
data class CognitiveProcessingResponse(
    val processed: Boolean,
    val attentionLevel: Float,
    val relatedAtoms: Int,
    val recommendations: List<String>
)

/** Actions available to an agent, or an empty list with a message when the agent is not found. */
data class EffectorActionsResponse(
    val actions: List<AvailableAction>,
    val message: String
)

/**
 * An action an agent may perform. The catalog of actions per [AgentType] is configuration. [priority] is the
 * action's configured base priority while the agent has no stored readings; afterwards it is the mean of that
 * base and the agent's own attention (see [AgentCognitiveState.attention]).
 */
data class AvailableAction(
    val id: String,
    val name: String, 
    val description: String,
    val parameters: Map<String, String>,
    val priority: Float
)

// WebSocket update classes

/**
 * Mesh snapshot pushed every 5 seconds by the monitoring loop: counts, synchronization level and the engine's verification health percentage.
 */
data class MeshUpdate(
    val timestamp: Long,
    val agents: Int,
    val sensors: Int, 
    val effectors: Int,
    val state: Float,
    val cognitiveHealth: Float
)

/** Per-agent snapshot emitted every second by `getAgentStream` while the agent is registered. */
data class AgentUpdate(
    val agentId: String,
    val timestamp: Long,
    val status: String,
    val cognitiveState: AgentCognitiveState,
    val availableActions: Int,
    val sensorData: Map<String, Any>
)

/**
 * Cognitive state reported for an agent, computed from the atoms that agent submitted.
 *
 * [attention] is the mean short-term importance (clamped to 0..1) of the agent's sensor atoms still in the
 * hypergraph (0 if none); [activeFragments] is how many of those atoms are active (total importance at least
 * 0.1); [relatedAtoms] counts atoms whose name contains the agent id; [autonomyLevel] is the agent's
 * registered autonomy.
 */
data class AgentCognitiveState(
    val attention: Float,
    val activeFragments: Int, 
    val relatedAtoms: Int,
    val autonomyLevel: Float
)
/** Total importance at or above which an agent's sensor atom counts as active (same threshold as the engine's active tensors). */
private const val ACTIVE_ATTENTION_THRESHOLD = 0.1f
