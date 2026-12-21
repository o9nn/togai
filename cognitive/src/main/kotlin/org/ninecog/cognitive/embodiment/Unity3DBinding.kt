package org.ninecog.cognitive.embodiment

import org.ninecog.cognitive.CognitiveTensor
import org.ninecog.cognitive.api.AgentType
import org.ninecog.cognitive.api.CognitiveMeshAPI
import org.ninecog.cognitive.api.JsonPlain
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Unity3D Embodiment Binding
 *
 * Provides integration layer between cognitive mesh and Unity3D game engines.
 * Supports GameObjects, Transforms, Animations, and Unity-specific operations.
 *
 * Transport: a Unity client opens a WebSocket to the mesh server's `/ws/unity` route
 * ([org.ninecog.cognitive.api.CognitiveMeshServer], started with this binding) and exchanges the
 * JSON messages described on [handleTransportMessage]; the same calls are available in-process.
 */
class Unity3DBinding(private val meshAPI: CognitiveMeshAPI) {
    
    private val unityAgents = java.util.concurrent.ConcurrentHashMap<String, UnityAgent>()
    private val activity = BindingActivityTracker("Unity3D")
    
    /**
     * Connect Unity3D client to cognitive mesh
     */
    fun connectUnityClient(
        clientName: String,
        gameObjectCapabilities: List<String>,
        sceneId: String = "MainScene"
    ): Unity3DConnection {
        
        val registrationRequest = org.ninecog.cognitive.api.AgentRegistrationRequest(
            name = "Unity3D-$clientName",
            type = AgentType.UNITY3D,
            capabilities = gameObjectCapabilities + listOf(
                "GameObject", "Transform", "Animation", "Physics", 
                "Rendering", "Audio", "Particles", "UI"
            ),
            autonomyLevel = 0.7f
        )
        
        val response = meshAPI.registerAgent(registrationRequest)
        
        val unityAgent = UnityAgent(
            agentId = response.agentId,
            clientName = clientName,
            sceneId = sceneId,
            gameObjects = java.util.concurrent.ConcurrentHashMap(),
            isConnected = response.success
        )
        
        unityAgents[response.agentId] = unityAgent
        activity.record(response.success, "registration of $clientName failed: ${response.message}")
        
        return Unity3DConnection(
            agentId = response.agentId,
            success = response.success,
            apiEndpoints = response.apiEndpoints
        )
    }
    
    /** The local record of a client connected through [connectUnityClient], or null for an unknown id. */
    fun getAgent(agentId: String): UnityAgent? = unityAgents[agentId]
    
    /** Agent counts, last activity and last error recorded by this binding's operations. */
    fun status(): EmbodimentBindingStatus =
        activity.snapshot(unityAgents.size, unityAgents.values.count { it.isConnected })

    /** Marks the client [agentId] as disconnected (its transport closed); false for an unknown id. */
    fun disconnectUnityClient(agentId: String): Boolean {
        val agent = unityAgents[agentId] ?: return false
        agent.isConnected = false
        return true
    }

    /**
     * Handles one JSON text message from a Unity client and returns the JSON reply. [session] holds
     * the agent the connection registered; every message has a `type`:
     *
     * - `{"type":"connect","clientName":"...","capabilities":[...],"sceneId":"..."}` runs
     *   [connectUnityClient] and replies `{"type":"connected","agentId":"...","success":true,"apiEndpoints":{...}}`.
     *   The following messages act for that agent.
     * - `{"type":"transform","gameObjectId":"...","name":"...","position":{x,y,z},"rotation":{x,y,z},"scale":{x,y,z}}`
     *   runs [updateGameObjectTransform] (rotation defaults to zero, scale to one) and replies
     *   `{"type":"transform-ack","gameObjectId":"...","accepted":true|false}`.
     * - `{"type":"event","eventType":"COLLISION","data":{...}}` runs [handleUnityEvent] and replies
     *   `{"type":"event-response","eventType":"...","processed":...,"cognitiveRecommendations":[...],"suggestedActions":[...]}`.
     * - `{"type":"recommendations"}` runs [getSceneRecommendations] and replies
     *   `{"type":"recommendations","actions":[{"action":"MoveGameObject","priority":...,"parameters":{...}}]}`.
     *
     * Malformed messages, unknown types and messages before `connect` get
     * `{"type":"error","message":"..."}`.
     */
    fun handleTransportMessage(session: UnitySession, message: String): String = try {
        val obj = JsonPlain.json.parseToJsonElement(message) as? JsonObject
            ?: throw IllegalArgumentException("message must be a JSON object")
        handleTransportObject(session, JsonPlain.toMap(obj)).toString()
    } catch (e: kotlinx.serialization.SerializationException) {
        transportError("invalid JSON: ${e.message}")
    } catch (e: IllegalArgumentException) {
        transportError(e.message ?: "invalid message")
    }

    private fun handleTransportObject(session: UnitySession, msg: Map<String, Any>): JsonElement {
        val type = msg["type"] as? String ?: throw IllegalArgumentException("message has no type")
        if (type == "connect") {
            val clientName = msg["clientName"] as? String ?: throw IllegalArgumentException("connect needs clientName")
            val capabilities = (msg["capabilities"] as? List<*>)?.filterIsInstance<String>() ?: emptyList()
            val connection = connectUnityClient(clientName, capabilities, msg["sceneId"] as? String ?: "MainScene")
            session.agentId = connection.agentId
            return reply("connected",
                "agentId" to connection.agentId,
                "success" to connection.success,
                "apiEndpoints" to mapOf(
                    "status" to connection.apiEndpoints.status,
                    "sensors" to connection.apiEndpoints.sensors,
                    "effectors" to connection.apiEndpoints.effectors,
                    "websocket" to connection.apiEndpoints.websocket
                ))
        }
        val agentId = session.agentId ?: throw IllegalArgumentException("send a connect message first")
        return when (type) {
            "transform" -> {
                val objectId = msg["gameObjectId"] as? String ?: throw IllegalArgumentException("transform needs gameObjectId")
                val transform = UnityTransform(
                    position = vector3(msg["position"]) ?: throw IllegalArgumentException("transform needs position {x, y, z}"),
                    rotation = vector3(msg["rotation"]) ?: Vector3(0f, 0f, 0f),
                    scale = vector3(msg["scale"]) ?: Vector3(1f, 1f, 1f)
                )
                val accepted = updateGameObjectTransform(agentId, objectId, transform, msg["name"] as? String)
                reply("transform-ack", "gameObjectId" to objectId, "accepted" to accepted)
            }
            "event" -> {
                val eventName = msg["eventType"] as? String ?: throw IllegalArgumentException("event needs eventType")
                val eventType = UnityEventType.values().firstOrNull { it.name.equals(eventName, ignoreCase = true) }
                    ?: throw IllegalArgumentException("unknown eventType $eventName")
                @Suppress("UNCHECKED_CAST")
                val data = msg["data"] as? Map<String, Any> ?: emptyMap()
                val response = handleUnityEvent(agentId, eventType, data)
                reply("event-response",
                    "eventType" to eventType.name,
                    "processed" to response.processed,
                    "cognitiveRecommendations" to response.cognitiveRecommendations,
                    "suggestedActions" to response.suggestedActions)
            }
            "recommendations" -> reply("recommendations",
                "actions" to getSceneRecommendations(agentId).map {
                    mapOf("action" to it::class.simpleName, "priority" to it.priority, "parameters" to it.parameters)
                })
            else -> throw IllegalArgumentException("unknown message type $type")
        }
    }

    private fun reply(type: String, vararg fields: Pair<String, Any?>): JsonElement =
        JsonPlain.fromPlain(mapOf("type" to type) + fields)

    private fun transportError(message: String): String =
        JsonObject(mapOf("type" to JsonPrimitive("error"), "message" to JsonPrimitive(message))).toString()

    private fun vector3(value: Any?): Vector3? =
        Payload.vector(value)?.let { Vector3(it[0].toFloat(), it[1].toFloat(), it[2].toFloat()) }
    
    /**
     * Update GameObject transform data from Unity. [name] is the game object's name as reported
     * by Unity; when omitted, the name recorded by an earlier update or event is kept, and it stays
     * null if none was ever supplied.
     */
    fun updateGameObjectTransform(
        agentId: String,
        gameObjectId: String,
        transform: UnityTransform,
        name: String? = null
    ): Boolean {
        val agent = unityAgents[agentId]
        if (agent == null) {
            activity.record(false, "transform update for unknown agent $agentId")
            return false
        }
        
        // Create cognitive tensor from transform data
        val transformTensor = CognitiveTensor(
            modality = 0.8f, // Spatial/visual modality
            depth = calculateTransformComplexity(transform),
            context = 0.7f,
            salience = calculateTransformSalience(transform),
            autonomyIndex = 0.7f
        )
        
        // Submit as sensor data to mesh
        val sensorRequest = org.ninecog.cognitive.api.SensorDataRequest(
            sensorType = "unity-transform",
            data = transform,
            modality = transformTensor.modality,
            processingDepth = transformTensor.depth,
            contextRelevance = transformTensor.context,
            importance = transformTensor.salience
        )
        
        val response = meshAPI.submitSensorData(agentId, sensorRequest)
        activity.record(response.success, "transform update rejected: ${response.message}")
        
        if (response.success) {
            // Update local tracking
            agent.gameObjects[gameObjectId] = UnityGameObject(
                id = gameObjectId,
                name = name ?: agent.gameObjects[gameObjectId]?.name,
                transform = transform,
                lastUpdate = System.currentTimeMillis()
            )
        }
        
        return response.success
    }
    
    /**
     * Get recommended actions for Unity scene
     */
    fun getSceneRecommendations(agentId: String): List<UnityAction> {
        val actionsResponse = meshAPI.getAvailableActions(agentId)
        
        return actionsResponse.actions.mapNotNull { action ->
            when (action.id) {
                "unity-move" -> UnityAction.MoveGameObject(
                    priority = action.priority,
                    parameters = action.parameters
                )
                "unity-animate" -> UnityAction.TriggerAnimation(
                    priority = action.priority,
                    parameters = action.parameters
                )
                else -> null
            }
        }
    }
    
    /**
     * Handle Unity event (collision, trigger, input, etc.). The tensor and [UnityEventResponse.suggestedActions]
     * are computed from [eventData] as described on [UnityEventResponse]. When the event carries a
     * `gameObjectId` already tracked for this agent and a `gameObjectName`, that name is recorded.
     */
    fun handleUnityEvent(
        agentId: String,
        eventType: UnityEventType,
        eventData: Map<String, Any>
    ): UnityEventResponse {
        
        val intensity = eventType.intensityFields.firstNotNullOfOrNull { Payload.magnitude(eventData[it]) }
        val spatialValues = eventData.count { (key, value) ->
            Payload.vector(value) != null || SPATIAL_KEYS.any { key.contains(it, ignoreCase = true) }
        }
        val eventTensor = CognitiveTensor(
            modality = Payload.fraction(spatialValues, eventData.size),
            depth = Payload.volume(Payload.leafCount(eventData), 100),
            context = Payload.fraction(IDENTITY_KEYS.count { eventData[it] != null }, IDENTITY_KEYS.size),
            salience = intensity?.let { Payload.unit(it / eventType.intensityScale) } ?: 0.1f,
            autonomyIndex = 0.7f
        )
        
        val sensorRequest = org.ninecog.cognitive.api.SensorDataRequest(
            sensorType = "unity-event-${eventType.name.lowercase()}",
            data = eventData,
            modality = eventTensor.modality,
            processingDepth = eventTensor.depth,
            contextRelevance = eventTensor.context,
            importance = eventTensor.salience
        )
        
        val response = meshAPI.submitSensorData(agentId, sensorRequest)
        activity.record(response.success, "${eventType.name} event rejected: ${response.message}")
        
        if (response.success) {
            val objectId = eventData["gameObjectId"] as? String
            val objectName = eventData["gameObjectName"] as? String
            val agent = unityAgents[agentId]
            val tracked = objectId?.let { agent?.gameObjects?.get(it) }
            if (agent != null && tracked != null && objectName != null) {
                agent.gameObjects[objectId] = tracked.copy(name = objectName)
            }
        }
        
        return UnityEventResponse(
            processed = response.success,
            cognitiveRecommendations = response.cognitiveResponse?.recommendations ?: emptyList(),
            suggestedActions = if (response.success) {
                generateEventResponseActions(eventType, eventData, intensity)
            } else emptyList()
        )
    }
    
    private fun calculateTransformComplexity(transform: UnityTransform): Float {
        // More complex transforms (rotation, scaling) get higher depth values
        var complexity = 0.3f // Base complexity
        
        if (transform.rotation.x != 0f || transform.rotation.y != 0f || transform.rotation.z != 0f) {
            complexity += 0.3f
        }
        
        if (transform.scale.x != 1f || transform.scale.y != 1f || transform.scale.z != 1f) {
            complexity += 0.2f
        }
        
        return complexity.coerceAtMost(1.0f)
    }
    
    private fun calculateTransformSalience(transform: UnityTransform): Float {
        // Distant objects are more salient
        val magnitude = Math.sqrt(
            (transform.position.x * transform.position.x + 
             transform.position.y * transform.position.y + 
             transform.position.z * transform.position.z).toDouble()
        ).toFloat()
        
        return (magnitude / 100f).coerceIn(0.1f, 1.0f)
    }
    
    private fun generateEventResponseActions(
        eventType: UnityEventType,
        eventData: Map<String, Any>,
        intensity: Double?
    ): List<String> {
        val actions = mutableListOf<String>()
        fun text(key: String) = (eventData[key] as? String)?.takeIf { it.isNotBlank() }
        val subject = IDENTITY_KEYS.firstNotNullOfOrNull { text(it) }
        when (eventType) {
            UnityEventType.COLLISION -> {
                if (intensity != null) {
                    actions += if (intensity >= eventType.intensityScale / 2) {
                        "ApplyImpactResponse: intensity ${Payload.fmt(intensity)}"
                    } else {
                        "RecordContact: intensity ${Payload.fmt(intensity)}"
                    }
                }
                Payload.vector(eventData["position"] ?: eventData["contactPoint"])?.let {
                    actions += "PlayCollisionEffectAt: ${it.joinToString(", ") { c -> Payload.fmt(c) }}"
                }
            }
            UnityEventType.TRIGGER -> {
                val zone = text("zone") ?: text("triggerName")
                when (eventData["entering"] as? Boolean) {
                    true -> actions += "ActivateTriggerZone: ${zone ?: "unnamed zone"}"
                    false -> actions += "DeactivateTriggerZone: ${zone ?: "unnamed zone"}"
                    null -> zone?.let { actions += "UpdateTriggerState: $it" }
                }
            }
            UnityEventType.INPUT -> {
                (text("key") ?: text("button"))?.let { actions += "HandleInput: $it" }
                if (intensity != null && intensity > 0.5) actions += "ApplyMovement: input magnitude ${Payload.fmt(intensity)}"
            }
            UnityEventType.ANIMATION_COMPLETE -> {
                text("animation")?.let { actions += "CleanupAnimation: $it" }
                text("nextState")?.let { actions += "TransitionToState: $it" }
            }
            UnityEventType.AUDIO -> {
                if (intensity != null && intensity > 0.8) actions += "ReduceVolume: level ${Payload.fmt(intensity)}"
                text("clip")?.let { actions += "UpdateAudioState: $it" }
            }
        }
        if (subject != null && actions.isNotEmpty()) actions += "UpdateGameObjectState: $subject"
        return actions
    }
    
    private companion object {
        /** Keys naming the objects involved in an event, in the order used to pick the subject. */
        val IDENTITY_KEYS = listOf("gameObjectName", "gameObjectId", "colliderName", "collider", "other")
        val SPATIAL_KEYS = listOf("position", "rotation", "velocity", "contactPoint", "normal")
    }
}

/**
 * One Unity client connection handled by [Unity3DBinding.handleTransportMessage]: [agentId] is
 * the agent its `connect` message registered, null before that.
 */
class UnitySession {
    /** Agent registered by this connection's `connect` message, or null. */
    @Volatile
    var agentId: String? = null
        internal set
}

/**
 * Unity3D specific data structures
 */

/** Result of [Unity3DBinding.connectUnityClient]: the registered agent id and its mesh endpoint paths. */
data class Unity3DConnection(
    val agentId: String,
    val success: Boolean,
    val apiEndpoints: org.ninecog.cognitive.api.ApiEndpoints
)

/**
 * Local record of a Unity client registered through [Unity3DBinding.connectUnityClient];
 * [gameObjects] is filled by successful [Unity3DBinding.updateGameObjectTransform] calls.
 */
data class UnityAgent(
    val agentId: String,
    val clientName: String,
    val sceneId: String,
    val gameObjects: MutableMap<String, UnityGameObject>,
    var isConnected: Boolean
)

/**
 * Last transform reported for a game object. [name] is the name Unity supplied through
 * [Unity3DBinding.updateGameObjectTransform] or a `gameObjectName` event field, or null when none
 * has been supplied.
 */
data class UnityGameObject(
    val id: String,
    val name: String?,
    val transform: UnityTransform,
    val lastUpdate: Long
)

/**
 * Position, rotation and scale of a game object as three [Vector3] values; the rotation convention
 * is not defined in this code.
 */
data class UnityTransform(
    val position: Vector3,
    val rotation: Vector3,
    val scale: Vector3
)

/**
 * Plain three-component float vector (x, y, z).
 */
data class Vector3(
    val x: Float,
    val y: Float, 
    val z: Float
)

/**
 * Unity event kinds accepted by [Unity3DBinding.handleUnityEvent]. [intensityFields] are the event
 * fields read, in order, for the event's intensity (a number or an `{x, y, z}` vector, whose length
 * is used), and [intensityScale] is the intensity that maps to salience 1.0.
 */
enum class UnityEventType(val intensityFields: List<String>, val intensityScale: Double) {
    COLLISION(listOf("impulse", "collisionForce", "force", "relativeVelocity"), 20.0),
    TRIGGER(emptyList(), 1.0),
    INPUT(listOf("axis", "value", "magnitude"), 1.0),
    ANIMATION_COMPLETE(emptyList(), 1.0),
    AUDIO(listOf("volume", "amplitude"), 1.0)
}

/**
 * A mesh action mapped by [Unity3DBinding.getSceneRecommendations], carrying the mesh action's
 * priority and parameter map.
 */
sealed class UnityAction(val priority: Float, val parameters: Map<String, String>) {
    /**
     * Produced for the mesh action id `unity-move`.
     */
    class MoveGameObject(
        priority: Float,
        parameters: Map<String, String>
    ) : UnityAction(priority, parameters)
    
    /**
     * Produced for the mesh action id `unity-animate`.
     */
    class TriggerAnimation(
        priority: Float,
        parameters: Map<String, String>
    ) : UnityAction(priority, parameters)
}

/**
 * Result of [Unity3DBinding.handleUnityEvent]; [suggestedActions] is empty on failure.
 *
 * The submitted tensor is computed from the event data: modality is the share of fields that are
 * spatial (vectors, or keys naming position, rotation, velocity, contact point or normal), depth
 * the number of values on a log scale (100 give 1.0), context the share of the identity fields
 * `gameObjectName`, `gameObjectId`, `colliderName`, `collider` and `other` that are present, and
 * salience the event intensity over [UnityEventType.intensityScale], 0.1 when no intensity field
 * is present.
 *
 * [suggestedActions] each carry the value that produced them: a collision with intensity at least
 * half the scale gives `ApplyImpactResponse`, a weaker one `RecordContact`, and a `position` or
 * `contactPoint` gives `PlayCollisionEffectAt`; a trigger's `entering` flag gives
 * `ActivateTriggerZone` or `DeactivateTriggerZone` (`UpdateTriggerState` when only a zone is named);
 * input `key`/`button` gives `HandleInput` and an intensity over 0.5 `ApplyMovement`; a finished
 * `animation` gives `CleanupAnimation` and a `nextState` `TransitionToState`; audio over 0.8 gives
 * `ReduceVolume` and a `clip` `UpdateAudioState`. When any action applies and the event names an
 * object, `UpdateGameObjectState` for that object is added. An event without these fields gets
 * no suggestions.
 */
data class UnityEventResponse(
    val processed: Boolean,
    val cognitiveRecommendations: List<String>,
    val suggestedActions: List<String>
)