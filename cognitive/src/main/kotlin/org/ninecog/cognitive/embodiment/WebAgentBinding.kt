package org.ninecog.cognitive.embodiment

import org.ninecog.cognitive.CognitiveTensor
import org.ninecog.cognitive.api.AgentType
import org.ninecog.cognitive.api.CognitiveMeshAPI
import kotlinx.serialization.Serializable

/**
 * Web Agent Embodiment Binding
 *
 * Provides integration layer between cognitive mesh and web-based agents.
 * Supports DOM manipulation, user interactions, data persistence, and web APIs.
 *
 * The JavaScript SDK returned by [connectWebClient] talks to the mesh server at [meshServerUrl]:
 * it posts to `/web/<agentId>/dom`, `/behavior` and `/media`, reads `/web/<agentId>/recommendations`
 * and listens on the WebSocket `/ws/agents/<agentId>`. Those routes are served by
 * [org.ninecog.cognitive.api.CognitiveMeshServer] when the mesh is started with this binding
 * (`meshAPI.start(webBinding = binding)`); a page on another origin must be listed in the server's
 * CORS origins.
 */
class WebAgentBinding(
    private val meshAPI: CognitiveMeshAPI,
    /**
     * Base URL of the mesh server as seen from the browser, used by the generated SDK. When null,
     * `http://localhost:<port>` with the port the mesh API is serving on ([CognitiveMeshAPI.boundPort])
     * at connection time, or 8080 when it is not started.
     */
    private val meshServerUrl: String? = null
) {
    
    private val webAgents = java.util.concurrent.ConcurrentHashMap<String, WebAgent>()
    private val activity = BindingActivityTracker("WebAgent")
    
    /**
     * Connect web client to cognitive mesh
     */
    fun connectWebClient(
        clientId: String,
        clientCapabilities: List<String>,
        userAgent: String = "WebAgent/1.0",
        origin: String = "localhost"
    ): WebConnection {
        
        val registrationRequest = org.ninecog.cognitive.api.AgentRegistrationRequest(
            name = "WebAgent-$clientId",
            type = AgentType.WEB_AGENT,
            capabilities = clientCapabilities + listOf(
                "DOM", "EventHandling", "Storage", "Notifications",
                "Geolocation", "Camera", "Audio", "WebRTC", "IndexedDB"
            ),
            autonomyLevel = 0.6f
        )
        
        val response = meshAPI.registerAgent(registrationRequest)
        
        val webAgent = WebAgent(
            agentId = response.agentId,
            clientId = clientId,
            userAgent = userAgent,
            origin = origin,
            domElements = java.util.concurrent.ConcurrentHashMap(),
            isConnected = response.success,
            lastActivity = System.currentTimeMillis()
        )
        
        webAgents[response.agentId] = webAgent
        activity.record(response.success, "registration of $clientId failed: ${response.message}")
        
        return WebConnection(
            agentId = response.agentId,
            clientId = clientId,
            success = response.success,
            apiEndpoints = response.apiEndpoints,
            jsSDK = generateJavaScriptSDK(response.agentId)
        )
    }
    
    /** The local record of a client connected through [connectWebClient], or null for an unknown id. */
    fun getAgent(agentId: String): WebAgent? = webAgents[agentId]
    
    /** Agent counts, last activity and last error recorded by this binding's operations. */
    fun status(): EmbodimentBindingStatus =
        activity.snapshot(webAgents.size, webAgents.values.count { it.isConnected })
    
    /**
     * Handle DOM interaction from web client. The tensor and recommendations are computed from the
     * interaction's element data and the element's interaction history, as described on
     * [DOMInteractionResponse].
     */
    fun handleDOMInteraction(
        agentId: String,
        interaction: DOMInteraction
    ): DOMInteractionResponse {
        
        val agent = webAgents[agentId]
        if (agent == null) {
            activity.record(false, "DOM interaction for unknown agent $agentId")
            return DOMInteractionResponse(false, "Web agent not found", null, emptyList())
        }
        val interactionCount = (agent.domElements[interaction.elementId]?.interactionCount ?: 0) + 1
        
        // Create cognitive tensor for DOM interaction
        val interactionTensor = CognitiveTensor(
            modality = Payload.fraction(DESCRIPTIVE_FIELDS.count { interaction.elementData[it] != null }, DESCRIPTIVE_FIELDS.size),
            depth = Payload.volume(Payload.leafCount(interaction.elementData), 100),
            context = calculateDOMContext(interaction),
            salience = (interactionCount.toFloat() / (interactionCount + 3)).coerceIn(0.1f, 1.0f),
            autonomyIndex = 0.6f
        )
        
        // Submit as sensor data
        val sensorRequest = org.ninecog.cognitive.api.SensorDataRequest(
            sensorType = "web-dom-${interaction.type.name.lowercase()}",
            data = interaction,
            modality = interactionTensor.modality,
            processingDepth = interactionTensor.depth,
            contextRelevance = interactionTensor.context,
            importance = interactionTensor.salience
        )
        
        val response = meshAPI.submitSensorData(agentId, sensorRequest)
        activity.record(response.success, "DOM interaction rejected: ${response.message}")
        
        if (response.success) {
            // Update DOM tracking
            agent.domElements[interaction.elementId] = DOMElement(
                id = interaction.elementId,
                tagName = interaction.elementData["tagName"] as? String ?: "div",
                className = interaction.elementData["className"] as? String ?: "",
                lastInteraction = System.currentTimeMillis(),
                interactionCount = interactionCount
            )
            
            agent.lastActivity = System.currentTimeMillis()
        }
        
        return DOMInteractionResponse(
            success = response.success,
            message = response.message,
            cognitiveInsights = response.cognitiveResponse,
            recommendedActions = if (response.success) {
                generateDOMRecommendations(interaction, interactionCount, response.cognitiveResponse?.recommendations ?: emptyList())
            } else emptyList()
        )
    }
    
    /**
     * Process user behavior analytics. The tensor and both recommendation lists are computed from
     * [behaviorData] as described on [UserBehaviorResponse].
     */
    fun processUserBehavior(
        agentId: String,
        behaviorData: UserBehaviorData
    ): UserBehaviorResponse {
        
        val behaviorTensor = CognitiveTensor(
            modality = Payload.fraction(behaviorData.actions.distinct().size, behaviorData.actions.size),
            depth = calculateBehaviorComplexity(behaviorData),
            context = behaviorData.engagementScore.coerceIn(0.1f, 1.0f),
            salience = calculateBehaviorSalience(behaviorData),
            autonomyIndex = 0.6f
        )
        
        val sensorRequest = org.ninecog.cognitive.api.SensorDataRequest(
            sensorType = "web-user-behavior",
            data = behaviorData,
            modality = behaviorTensor.modality,
            processingDepth = behaviorTensor.depth,
            contextRelevance = behaviorTensor.context,
            importance = behaviorTensor.salience
        )
        
        val response = meshAPI.submitSensorData(agentId, sensorRequest)
        activity.record(response.success, "behavior data rejected: ${response.message}")
        if (response.success) webAgents[agentId]?.lastActivity = System.currentTimeMillis()
        
        return UserBehaviorResponse(
            processed = response.success,
            behaviorAnalysis = response.cognitiveResponse,
            personalizedRecommendations = if (response.success) {
                generatePersonalizedRecommendations(behaviorData)
            } else emptyList(),
            uiOptimizations = if (response.success) {
                generateUIOptimizations(behaviorData)
            } else emptyList()
        )
    }
    
    /**
     * Get web-specific action recommendations
     */
    fun getWebActionRecommendations(agentId: String): List<WebActionRecommendation> {
        val actionsResponse = meshAPI.getAvailableActions(agentId)
        
        return actionsResponse.actions.mapNotNull { action ->
            when (action.id) {
                "web-update" -> WebActionRecommendation(
                    actionType = WebActionType.DOM_UPDATE,
                    element = action.parameters["element"] ?: "body",
                    method = "update",
                    data = action.parameters,
                    priority = action.priority,
                    description = action.description
                )
                "web-notify" -> WebActionRecommendation(
                    actionType = WebActionType.NOTIFICATION,
                    element = "notification",
                    method = "show",
                    data = action.parameters,
                    priority = action.priority,
                    description = action.description
                )
                else -> null
            }
        }
    }
    
    /**
     * Handle media capture (camera, microphone). The tensor and recommendations are computed from
     * [mediaData] as described on [MediaCaptureResponse].
     */
    fun handleMediaCapture(
        agentId: String,
        mediaType: WebMediaType,
        mediaData: Map<String, Any>
    ): MediaCaptureResponse {
        
        val trackPresent = mediaData[mediaType.trackField] == true
        val presentFields = mediaType.expectedFields.count { mediaData[it] != null }
        val mediaTensor = CognitiveTensor(
            modality = if (trackPresent) 1.0f else 0.1f,
            depth = Payload.volume(Payload.leafCount(mediaData), 100),
            context = Payload.fraction(presentFields, mediaType.expectedFields.size),
            salience = mediaQuality(mediaType, mediaData)?.let { Payload.unit(it) } ?: 0.1f,
            autonomyIndex = 0.6f
        )
        
        val sensorRequest = org.ninecog.cognitive.api.SensorDataRequest(
            sensorType = "web-media-${mediaType.name.lowercase()}",
            data = mediaData,
            modality = mediaTensor.modality,
            processingDepth = mediaTensor.depth,
            contextRelevance = mediaTensor.context,
            importance = mediaTensor.salience
        )
        
        val response = meshAPI.submitSensorData(agentId, sensorRequest)
        activity.record(response.success, "${mediaType.name} capture rejected: ${response.message}")
        if (response.success) webAgents[agentId]?.lastActivity = System.currentTimeMillis()
        
        return MediaCaptureResponse(
            processed = response.success,
            mediaType = mediaType,
            cognitiveAnalysis = response.cognitiveResponse,
            processingRecommendations = if (response.success) {
                generateMediaProcessingRecommendations(mediaType, mediaData, trackPresent)
            } else emptyList()
        )
    }
    
    /**
     * Generate JavaScript SDK for web integration
     */
    private fun generateJavaScriptSDK(agentId: String): String {
        val base = (meshServerUrl ?: "http://localhost:${meshAPI.boundPort ?: 8080}").trimEnd('/')
        return """
        class CognitiveMeshWebSDK {
            constructor(agentId, serverUrl = '$base') {
                this.agentId = agentId;
                this.serverUrl = serverUrl.replace(/\/+$/, '');
                this.wsUrl = this.serverUrl.replace(/^http/, 'ws');
                this.ws = null;
                this.actionListeners = [];
                this.init();
            }
            
            init() {
                // Mesh server WebSocket: agent snapshots and requested actions
                this.ws = new WebSocket(`${'$'}{this.wsUrl}/ws/agents/${'$'}{this.agentId}`);
                
                this.ws.onopen = () => {
                    console.log('Connected to Cognitive Mesh');
                };
                
                this.ws.onmessage = (event) => {
                    const data = JSON.parse(event.data);
                    this.handleMeshUpdate(data);
                };
                
                // Auto-track DOM interactions
                this.trackDOMInteractions();
            }
            
            trackDOMInteractions() {
                document.addEventListener('click', (e) => {
                    this.sendDOMInteraction('CLICK', e.target);
                });
                
                document.addEventListener('input', (e) => {
                    this.sendDOMInteraction('INPUT', e.target);
                });
                
                document.addEventListener('submit', (e) => {
                    this.sendDOMInteraction('FORM_SUBMIT', e.target);
                });
            }
            
            post(path, body) {
                return fetch(`${'$'}{this.serverUrl}${'$'}{path}`, {
                    method: 'POST',
                    headers: { 'Content-Type': 'application/json' },
                    body: JSON.stringify(body)
                }).then(r => r.json());
            }
            
            sendDOMInteraction(type, element) {
                const interaction = {
                    type: type,
                    elementId: element.id || this.generateElementId(element),
                    elementData: {
                        tagName: element.tagName,
                        className: typeof element.className === 'string' ? element.className : '',
                        innerText: element.innerText?.substring(0, 100)
                    },
                    timestamp: Date.now()
                };
                return this.post(`/web/${'$'}{this.agentId}/dom`, interaction);
            }
            
            sendUserBehavior(behaviorData) {
                return this.post(`/web/${'$'}{this.agentId}/behavior`, behaviorData);
            }
            
            captureMedia(type = 'camera') {
                return navigator.mediaDevices.getUserMedia({
                    video: type === 'camera',
                    audio: type === 'microphone'
                }).then(stream => {
                    // Send media metadata to cognitive mesh
                    const video = stream.getVideoTracks()[0]?.getSettings() || {};
                    const audio = stream.getAudioTracks()[0]?.getSettings() || {};
                    this.sendMediaCapture(type, {
                        hasVideo: stream.getVideoTracks().length > 0,
                        hasAudio: stream.getAudioTracks().length > 0,
                        width: video.width, height: video.height, frameRate: video.frameRate,
                        sampleRate: audio.sampleRate, channelCount: audio.channelCount,
                        timestamp: Date.now()
                    });
                    return stream;
                });
            }
            
            sendMediaCapture(type, data) {
                return this.post(`/web/${'$'}{this.agentId}/media`, { mediaType: type, data: data });
            }
            
            getRecommendations() {
                return fetch(`${'$'}{this.serverUrl}/web/${'$'}{this.agentId}/recommendations`)
                    .then(r => r.json());
            }
            
            onAction(listener) {
                this.actionListeners.push(listener);
            }
            
            handleMeshUpdate(data) {
                // Agent snapshots carry cognitiveState; requested actions have type 'action'
                if (data.type === 'action') {
                    this.actionListeners.forEach(listener => listener(data));
                } else if (data.cognitiveState) {
                    this.updateUI(data.cognitiveState);
                }
            }
            
            updateUI(cognitiveState) {
                // Update UI based on cognitive state
                const attentionLevel = cognitiveState.attention;
                document.body.style.filter = `brightness(${'$'}{0.8 + attentionLevel * 0.4})`;
            }
            
            generateElementId(element) {
                return 'elem-' + Math.random().toString(36).substr(2, 9);
            }
        }
        
        // Auto-initialize if in browser environment
        if (typeof window !== 'undefined') {
            window.CognitiveMesh = new CognitiveMeshWebSDK('$agentId');
        }
        """.trimIndent()
    }
    
    private fun calculateDOMContext(interaction: DOMInteraction): Float {
        // Interactive elements and elements carrying data attributes matter more to the page's task
        val tag = (interaction.elementData["tagName"] as? String)?.lowercase()
        var context = 0.4f
        if (tag != null && tag in INTERACTIVE_TAGS) context += 0.3f
        if (interaction.elementData["dataset"] != null) context += 0.2f
        if (interaction.elementId.isNotBlank()) context += 0.1f
        return context.coerceIn(0.1f, 1.0f)
    }
    
    private fun calculateBehaviorComplexity(behaviorData: UserBehaviorData): Float {
        var complexity = behaviorData.actions.size.toFloat() / 20f
        
        if (behaviorData.sessionDuration > 300000) complexity += 0.3f // 5+ minutes
        if (behaviorData.pageViews > 10) complexity += 0.2f
        
        return complexity.coerceIn(0.1f, 1.0f)
    }
    
    private fun calculateBehaviorSalience(behaviorData: UserBehaviorData): Float {
        return when {
            behaviorData.conversionEvent -> 0.9f
            behaviorData.engagementScore > 0.8f -> 0.8f
            behaviorData.bounceRate < 0.3f -> 0.7f
            else -> 0.5f
        }
    }
    
    private fun generateDOMRecommendations(
        interaction: DOMInteraction,
        interactionCount: Int,
        cognitiveRecommendations: List<String>
    ): List<String> {
        val data = interaction.elementData
        val id = interaction.elementId
        val recommendations = mutableListOf<String>()
        val tag = (data["tagName"] as? String)?.lowercase()
        val label = (data["innerText"] as? String) ?: (data["ariaLabel"] as? String)
        if (tag in LABELLED_TAGS && label.isNullOrBlank()) {
            recommendations += "AddAccessibleLabel: <$tag id=$id> has no text or aria label"
        }
        val value = data["value"] as? String
        if (value != null && value.isBlank() && data["required"] == true) {
            recommendations += "ValidateInput: required field $id is empty"
        }
        (data["fields"] as? Map<*, *>)?.let { fields ->
            val empty = fields.filter { (_, v) -> v == null || (v is String && v.isBlank()) }.keys.map { it.toString() }
            recommendations += if (empty.isNotEmpty()) {
                "ShowValidationErrors: empty fields ${empty.sorted().joinToString(", ")}"
            } else {
                "ShowConfirmation: all ${fields.size} fields filled"
            }
        }
        if (interactionCount >= REPEAT_INTERACTIONS) {
            recommendations += "HighlightElement: $id used $interactionCount times"
        }
        return recommendations + cognitiveRecommendations.take(3)
    }
    
    private fun generatePersonalizedRecommendations(behaviorData: UserBehaviorData): List<String> {
        val recommendations = mutableListOf<String>()
        if (behaviorData.engagementScore > 0.8f) {
            recommendations += "ShowAdvancedFeatures: engagement ${Payload.fmt(behaviorData.engagementScore.toDouble())}"
        }
        if (behaviorData.bounceRate > 0.7f) {
            recommendations += "ShowOnboarding: bounce rate ${Payload.fmt(behaviorData.bounceRate.toDouble())}"
        }
        if (behaviorData.conversionEvent) {
            recommendations += "RecommendRelatedContent: conversion recorded"
        }
        if (behaviorData.pageViews > 10) {
            recommendations += "PersonalizeNavigation: ${behaviorData.pageViews} page views"
        }
        behaviorData.actions.groupingBy { it }.eachCount().maxWithOrNull(compareBy<Map.Entry<String, Int>> { it.value }.thenByDescending { it.key })
            ?.takeIf { it.value > 1 }
            ?.let { recommendations += "PrioritiseAction: ${it.key} (${it.value} of ${behaviorData.actions.size} actions)" }
        return recommendations
    }
    
    private fun generateUIOptimizations(behaviorData: UserBehaviorData): List<String> {
        val optimizations = mutableListOf<String>()
        val seconds = behaviorData.sessionDuration / 1000.0
        if (behaviorData.actions.isEmpty()) {
            optimizations += "ContextualHelp: no actions recorded in ${Payload.fmt(seconds, 0)} s"
        }
        if (behaviorData.pageViews <= 1 && behaviorData.sessionDuration < 30_000) {
            optimizations += "SimplifyLandingPage: ${behaviorData.pageViews} page view in ${Payload.fmt(seconds, 0)} s"
        }
        if (behaviorData.pageViews > 0) {
            val perPage = seconds / behaviorData.pageViews
            if (perPage > 120) optimizations += "ImproveScannability: ${Payload.fmt(perPage, 0)} s per page"
        }
        if (behaviorData.actions.isNotEmpty()) {
            val scrollShare = behaviorData.actions.count { it.contains("scroll", ignoreCase = true) }.toDouble() / behaviorData.actions.size
            if (scrollShare > 0.5) optimizations += "SurfaceContentHigher: ${Payload.percent(scrollShare)} of actions are scrolls"
        }
        if (behaviorData.pageViews > 5) {
            optimizations += "SmartPreloading: ${behaviorData.pageViews} page views"
        }
        return optimizations
    }
    
    /** Captured data rate relative to 1920x1080 at 30 fps (video) or 48 kHz stereo (audio), or null when unknown. */
    private fun mediaQuality(mediaType: WebMediaType, data: Map<String, Any>): Double? = when (mediaType) {
        WebMediaType.MICROPHONE -> {
            val rate = Payload.number(data["sampleRate"])
            rate?.let { it * (Payload.number(data["channelCount"]) ?: 1.0) / (48_000.0 * 2) }
        }
        else -> {
            val width = Payload.number(data["width"])
            val height = Payload.number(data["height"])
            if (width == null || height == null) null
            else width * height * (Payload.number(data["frameRate"]) ?: 30.0) / (1920.0 * 1080 * 30)
        }
    }
    
    private fun generateMediaProcessingRecommendations(
        mediaType: WebMediaType,
        data: Map<String, Any>,
        trackPresent: Boolean
    ): List<String> {
        val source = mediaType.name.lowercase()
        if (!trackPresent) return listOf("RequestPermission: no ${mediaType.trackField.removePrefix("has").lowercase()} track from $source")
        val recommendations = mutableListOf<String>()
        when (mediaType) {
            WebMediaType.MICROPHONE -> {
                val rate = Payload.number(data["sampleRate"])
                if (rate != null) {
                    recommendations += if (rate < 16_000) {
                        "IncreaseSampleRate: ${rate.toLong()} Hz is below 16000 Hz for speech recognition"
                    } else {
                        "SpeechRecognitionReady: ${rate.toLong()} Hz"
                    }
                }
            }
            else -> {
                val width = Payload.number(data["width"])
                val height = Payload.number(data["height"])
                if (width != null && height != null) {
                    val size = "${width.toLong()}x${height.toLong()}"
                    recommendations += if (width * height < 640.0 * 480) {
                        "IncreaseResolution: $size is below 640x480"
                    } else {
                        "VisualAnalysisReady: $size"
                    }
                }
                Payload.number(data["frameRate"])?.takeIf { it < 15 }?.let {
                    recommendations += "IncreaseFrameRate: ${Payload.fmt(it, 0)} fps"
                }
            }
        }
        val missing = mediaType.expectedFields.filter { data[it] == null }
        if (missing.isNotEmpty()) recommendations += "ReportMediaSettings: missing ${missing.joinToString(", ")}"
        return recommendations
    }
    
    private companion object {
        val DESCRIPTIVE_FIELDS = listOf("tagName", "className", "innerText", "dataset")
        val INTERACTIVE_TAGS = setOf("button", "a", "input", "select", "textarea", "form")
        val LABELLED_TAGS = setOf("button", "a")
        const val REPEAT_INTERACTIONS = 3
    }
}

/**
 * Web-specific data structures
 */

/**
 * Result of [WebAgentBinding.connectWebClient]. [jsSDK] is browser code that posts to the mesh
 * server's `/web/<agentId>/...` routes and listens on its `/ws/agents/<agentId>` WebSocket (see
 * [WebAgentBinding]); `onAction(listener)` receives the actions requested for the agent.
 */
data class WebConnection(
    val agentId: String,
    val clientId: String,
    val success: Boolean,
    val apiEndpoints: org.ninecog.cognitive.api.ApiEndpoints,
    val jsSDK: String
)

/**
 * Local record of a web client registered through [WebAgentBinding.connectWebClient]. [domElements]
 * is updated on successful DOM interactions; [lastActivity] is refreshed on each successful DOM
 * interaction, behavior report or media capture.
 */
data class WebAgent(
    val agentId: String,
    val clientId: String,
    val userAgent: String,
    val origin: String,
    val domElements: MutableMap<String, DOMElement>,
    var isConnected: Boolean,
    var lastActivity: Long
)

/**
 * A DOM event reported by a web client and submitted as sensor data by
 * [WebAgentBinding.handleDOMInteraction]. The binding reads these [elementData] keys when present:
 * `tagName`, `className`, `innerText`, `ariaLabel`, `dataset`, `value`, `required` and `fields`
 * (a map of form field names to values).
 */
data class DOMInteraction(
    val type: DOMInteractionType,
    val elementId: String,
    val elementData: Map<String, Any>,
    val timestamp: Long = System.currentTimeMillis()
)

/**
 * Per-element interaction count and last-interaction time that
 * [WebAgentBinding.handleDOMInteraction] keeps in [WebAgent.domElements].
 */
data class DOMElement(
    val id: String,
    val tagName: String,
    val className: String,
    var lastInteraction: Long,
    var interactionCount: Int
)

/**
 * Kinds of DOM event; recorded in the sensor type that [WebAgentBinding.handleDOMInteraction]
 * submits.
 */
enum class DOMInteractionType {
    CLICK,
    INPUT,
    SCROLL,
    HOVER,
    FOCUS,
    FORM_SUBMIT
}

/**
 * Category of a [WebActionRecommendation]; [WebAgentBinding.getWebActionRecommendations] only
 * produces DOM_UPDATE and NOTIFICATION.
 */
enum class WebActionType {
    DOM_UPDATE,
    NOTIFICATION,
    STORAGE_UPDATE,
    NAVIGATION,
    MEDIA_CONTROL
}

/**
 * Media sources accepted by [WebAgentBinding.handleMediaCapture]. [trackField] is the boolean field
 * saying the requested track was delivered (as sent by the SDK's `captureMedia`) and
 * [expectedFields] the capture settings the binding reads.
 */
enum class WebMediaType(val trackField: String, val expectedFields: List<String>) {
    CAMERA("hasVideo", listOf("hasVideo", "width", "height", "frameRate")),
    MICROPHONE("hasAudio", listOf("hasAudio", "sampleRate", "channelCount")),
    SCREEN("hasVideo", listOf("hasVideo", "width", "height", "frameRate"))
}

/**
 * Session analytics reported by a web client to [WebAgentBinding.processUserBehavior].
 */
@Serializable
data class UserBehaviorData(
    val actions: List<String>,
    val sessionDuration: Long,
    val pageViews: Int,
    val bounceRate: Float,
    val engagementScore: Float,
    val conversionEvent: Boolean
)

/**
 * A mesh action mapped to a target element and method name by
 * [WebAgentBinding.getWebActionRecommendations]; [data] is the mesh action's parameter map.
 */
@Serializable
data class WebActionRecommendation(
    val actionType: WebActionType,
    val element: String,
    val method: String,
    val data: Map<String, String>,
    val priority: Float,
    val description: String
)

/**
 * Result of [WebAgentBinding.handleDOMInteraction]; [recommendedActions] is empty on failure.
 *
 * The submitted tensor is computed from the interaction: modality is the share of `tagName`,
 * `className`, `innerText` and `dataset` present in the element data, depth the number of element
 * data values on a log scale (100 give 1.0), context 0.4 plus 0.3 for an interactive tag (button,
 * a, input, select, textarea, form), 0.2 for a `dataset` and 0.1 for a non-blank element id, and
 * salience n / (n + 3) for the element's n-th interaction in this session.
 *
 * [recommendedActions] come from the element data, each naming the element or value involved:
 * `AddAccessibleLabel` for a button or link with no text or aria label, `ValidateInput` for an
 * empty `value` with `required` true, `ShowValidationErrors` or `ShowConfirmation` from whether any
 * of the submitted `fields` is empty, and `HighlightElement` from the third interaction on; then
 * up to three of the mesh's own recommendations.
 */
@Serializable
data class DOMInteractionResponse(
    val success: Boolean,
    val message: String,
    val cognitiveInsights: org.ninecog.cognitive.api.CognitiveProcessingResponse?,
    val recommendedActions: List<String>
)

/**
 * Result of [WebAgentBinding.processUserBehavior]; both lists are empty on failure.
 *
 * The submitted tensor's modality is the share of distinct action kinds among the actions, context
 * the engagement score, depth the action count / 20 plus 0.3 for sessions over five minutes and
 * 0.2 for more than ten page views, and salience 0.9 for a conversion, 0.8 for engagement over 0.8,
 * 0.7 for a bounce rate under 0.3, else 0.5 (all floored at 0.1).
 *
 * Each recommendation carries the value behind it. [personalizedRecommendations]:
 * `ShowAdvancedFeatures` (engagement over 0.8), `ShowOnboarding` (bounce rate over 0.7),
 * `RecommendRelatedContent` (conversion), `PersonalizeNavigation` (more than ten page views) and
 * `PrioritiseAction` for the most frequent action when it occurs more than once. [uiOptimizations]:
 * `ContextualHelp` (no actions), `SimplifyLandingPage` (at most one page view in under 30 s),
 * `ImproveScannability` (over 120 s per page), `SurfaceContentHigher` (more than half the actions
 * are scrolls) and `SmartPreloading` (more than five page views).
 */
@Serializable
data class UserBehaviorResponse(
    val processed: Boolean,
    val behaviorAnalysis: org.ninecog.cognitive.api.CognitiveProcessingResponse?,
    val personalizedRecommendations: List<String>,
    val uiOptimizations: List<String>
)

/**
 * Result of [WebAgentBinding.handleMediaCapture]; [processingRecommendations] is empty on failure.
 *
 * The submitted tensor's modality is 1.0 when the requested track was delivered
 * ([WebMediaType.trackField] true) and 0.1 otherwise, depth the number of media data values on a
 * log scale (100 give 1.0), context the share of [WebMediaType.expectedFields] present, and
 * salience the captured data rate relative to 1920x1080 at 30 fps or 48 kHz stereo (0.1 when the
 * settings are missing).
 *
 * [processingRecommendations] is just `RequestPermission` when the track is missing; otherwise it
 * reports the measured settings: `IncreaseResolution` below 640x480 or `VisualAnalysisReady`,
 * `IncreaseFrameRate` under 15 fps, `IncreaseSampleRate` under 16 kHz or `SpeechRecognitionReady`,
 * and `ReportMediaSettings` naming any expected fields that are missing.
 */
@Serializable
data class MediaCaptureResponse(
    val processed: Boolean,
    val mediaType: WebMediaType,
    val cognitiveAnalysis: org.ninecog.cognitive.api.CognitiveProcessingResponse?,
    val processingRecommendations: List<String>
)