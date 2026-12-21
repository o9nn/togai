/**
 * LaylaAIDIntegration.kt - Bridge between LaylaAssistant and AID Framework
 *
 * This file provides the integration layer that connects the existing
 * Layla service architecture (4-phase design) with the generalized
 * AID Framework, enabling seamless migration and coexistence.
 *
 * Integration Flow:
 * ┌─────────────────────────────────────────────────────────────────┐
 * │                      LaylaAssistant                             │
 * │  ┌──────────────────────────────────────────────────────────┐  │
 * │  │               LaylaAIDIntegration                         │  │
 * │  │                       │                                   │  │
 * │  │  ┌────────────────────▼─────────────────────────────┐    │  │
 * │  │  │               AIDFramework                        │    │  │
 * │  │  │  ┌─────────┐  ┌─────────┐  ┌─────────────────┐  │    │  │
 * │  │  │  │AIDCore  │  │SelfKernel│ │IntegrationHub   │  │    │  │
 * │  │  │  └─────────┘  └─────────┘  └─────────────────┘  │    │  │
 * │  │  │                     │                            │    │  │
 * │  │  │  ┌─────────────────▼─────────────────────────┐  │    │  │
 * │  │  │  │            PersonaBus                      │  │    │  │
 * │  │  │  │  ┌─────┐  ┌─────┐  ┌──────┐  ┌──────┐    │  │    │  │
 * │  │  │  │  │Layla│  │Aria │  │Marcus│  │ Toga │    │  │    │  │
 * │  │  │  │  └─────┘  └─────┘  └──────┘  └──────┘    │  │    │  │
 * │  │  │  └───────────────────────────────────────────┘  │    │  │
 * │  │  └─────────────────────────────────────────────────┘    │  │
 * │  └──────────────────────────────────────────────────────────┘  │
 * └─────────────────────────────────────────────────────────────────┘
 */
package org.ninelym.aid.integration

import kotlinx.coroutines.*
import org.ninelym.aid.*
import org.ninelym.aid.adapter.*
import org.ninelym.aid.core.*
import org.ninelym.aid.driver.*
import org.ninelym.aid.endpoint.*
import org.ninelym.aid.hub.*
import org.ninelym.aid.kernel.*
import org.ninelym.aid.persona.*
import org.ninelym.layla.LaylaAssistant
import java.util.concurrent.ConcurrentHashMap

/**
 * Integration state between LaylaAssistant and AIDFramework
 */
enum class IntegrationState {
    DISCONNECTED,
    INITIALIZING,
    CONNECTED,
    DEGRADED,
    SHUTTING_DOWN
}

/**
 * Configuration for the Layla-AID integration
 */
data class IntegrationConfig(
    val enableLegacyBridge: Boolean = true,
    val migrateCharactersToPersonas: Boolean = true,
    val registerAllStandardEndpoints: Boolean = true,
    val preserveLaylaServiceAccess: Boolean = true,
    val defaultPersona: String = "layla",
    val enableIntrospection: Boolean = true,
    val memoryPersistencePath: String? = null
)

/**
 * Main integration class that bridges LaylaAssistant with AIDFramework
 */
class LaylaAIDIntegration private constructor(
    private val config: IntegrationConfig
) {
    private var framework: AIDFramework? = null
    private var assistant: LaylaAssistant? = null
    private var state: IntegrationState = IntegrationState.DISCONNECTED

    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    private val serviceAdapters = ConcurrentHashMap<String, ServiceAdapter<*>>()
    private val endpointMappings = ConcurrentHashMap<String, String>()

    companion object {
        @Volatile
        private var instance: LaylaAIDIntegration? = null

        fun getInstance(config: IntegrationConfig = IntegrationConfig()): LaylaAIDIntegration {
            return instance ?: synchronized(this) {
                instance ?: LaylaAIDIntegration(config).also { instance = it }
            }
        }

        fun reset() {
            synchronized(this) {
                instance?.scope?.cancel()
                instance = null
            }
        }
    }

    /**
     * Initialize the integration between LaylaAssistant and AIDFramework
     */
    suspend fun initialize(
        laylaAssistant: LaylaAssistant? = null,
        existingFramework: AIDFramework? = null
    ): AIDResult<AIDFramework> {
        if (state != IntegrationState.DISCONNECTED) {
            return AIDResult.Error(
                AIDErrorCode.DRIVER_INITIALIZATION_FAILED,
                "Integration already initialized in state: $state"
            )
        }

        state = IntegrationState.INITIALIZING

        return try {
            // Use existing or create new framework
            framework = existingFramework ?: AIDFramework.getInstance()
            assistant = laylaAssistant

            // Initialize framework if needed
            val fw = framework!!
            if (fw.getState() != FrameworkState.READY) {
                val initResult = fw.initialize()
                if (initResult is AIDResult.Error) {
                    state = IntegrationState.DISCONNECTED
                    return initResult
                }
            }

            // Register standard endpoints
            if (config.registerAllStandardEndpoints) {
                registerStandardEndpoints(fw)
            }

            // Migrate characters to personas
            if (config.migrateCharactersToPersonas) {
                migrateCharactersToPersonas(fw)
            }

            // Set up service adapters for legacy bridge
            if (config.enableLegacyBridge && assistant != null) {
                setupLegacyServiceAdapters(assistant!!, fw)
            }

            state = IntegrationState.CONNECTED
            AIDResult.Success(fw)
        } catch (e: Exception) {
            state = IntegrationState.DISCONNECTED
            AIDResult.Error(
                AIDErrorCode.INTERNAL_ERROR,
                "Failed to initialize integration: ${e.message}",
                e
            )
        }
    }

    /**
     * Register standard AID endpoints with the framework
     */
    private suspend fun registerStandardEndpoints(fw: AIDFramework) {
        val hub = fw.getIntegrationHub()
        EndpointFactory.registerAllEndpoints(hub)
    }

    /**
     * Migrate existing Layla characters to PersonaDriver instances
     */
    private suspend fun migrateCharactersToPersonas(fw: AIDFramework) {
        val personaBus = fw.getPersonaBus()

        // Create persona drivers for each character
        val laylaDriver = PersonaFactory.createLayla().let { persona ->
            object : BasePersonaDriver(persona) {}
        }

        val ariaDriver = PersonaFactory.createAria().let { persona ->
            object : BasePersonaDriver(persona) {}
        }

        val marcusDriver = PersonaFactory.createMarcus().let { persona ->
            object : BasePersonaDriver(persona) {}
        }

        val togaDriver = PersonaFactory.createToga().let { persona ->
            object : BasePersonaDriver(persona) {}
        }

        // Register drivers with the bus
        personaBus.registerDriver(laylaDriver)
        personaBus.registerDriver(ariaDriver)
        personaBus.registerDriver(marcusDriver)
        personaBus.registerDriver(togaDriver)

        // Initialize all drivers
        listOf(laylaDriver, ariaDriver, marcusDriver, togaDriver).forEach { driver ->
            driver.initialize()
        }

        // Activate default persona
        personaBus.activateDriver(config.defaultPersona)
    }

    /**
     * Set up service adapters to bridge legacy Layla services
     */
    private suspend fun setupLegacyServiceAdapters(
        assistant: LaylaAssistant,
        fw: AIDFramework
    ) {
        val hub = fw.getIntegrationHub()

        // Map of service name to endpoint name and capabilities
        val serviceEndpointMap = listOf(
            Triple("inference", setOf(ServiceCapability.INFERENCE, ServiceCapability.GENERATION), "AI inference processing"),
            Triple("chat", setOf(ServiceCapability.TEXT_INPUT, ServiceCapability.TEXT_OUTPUT), "Chat conversation handling"),
            Triple("text_processing", setOf(ServiceCapability.TRANSFORMATION, ServiceCapability.ANALYSIS), "Text manipulation and analysis"),
            Triple("file_access", setOf(ServiceCapability.PERSISTENCE, ServiceCapability.CACHING), "File system access"),
            Triple("notification", setOf(ServiceCapability.NOTIFICATION), "Push notifications"),
            Triple("voice_input", setOf(ServiceCapability.VOICE_INPUT), "Voice recognition"),
            Triple("voice_output", setOf(ServiceCapability.VOICE_OUTPUT), "Speech synthesis"),
            Triple("stable_diffusion", setOf(ServiceCapability.IMAGE_OUTPUT, ServiceCapability.GENERATION), "Image generation"),
            Triple("calendar", setOf(ServiceCapability.CALENDAR), "Calendar management"),
            Triple("document", setOf(ServiceCapability.DOCUMENT_INPUT, ServiceCapability.ANALYSIS), "Document processing"),
            Triple("cloud_sync", setOf(ServiceCapability.PERSISTENCE, ServiceCapability.CACHING), "Cloud synchronization"),
            Triple("analytics", setOf(ServiceCapability.ANALYTICS, ServiceCapability.HEALTH_CHECK), "Usage analytics")
        )

        // Create proxy endpoints for each legacy service
        for ((name, capabilities, description) in serviceEndpointMap) {
            val proxyEndpoint = createLegacyProxyEndpoint(name, description, capabilities)
            hub.registerEndpoint(
                name = "layla_$name",
                description = "Layla legacy service: $description",
                capabilities = capabilities,
                handler = proxyEndpoint
            )
            endpointMappings[name] = "layla_$name"
        }
    }

    /**
     * Create a proxy endpoint that bridges to legacy Layla services
     */
    private fun createLegacyProxyEndpoint(
        serviceName: String,
        description: String,
        capabilities: Set<ServiceCapability>
    ): EndpointHandler {
        return object : BaseEndpointAdapter(
            endpointName = "layla_$serviceName",
            endpointDescription = description,
            endpointCapabilities = capabilities
        ) {
            override suspend fun doInitialize(): AIDResult<Unit> {
                return AIDResult.Success(Unit)
            }

            override suspend fun doHandle(request: EndpointRequest, tensor: AIDTensor): AIDResult<Any> {
                return AIDResult.Success(mapOf(
                    "service" to serviceName,
                    "action" to request.action,
                    "parameters" to request.parameters,
                    "note" to "Legacy service proxy - implement actual service call"
                ))
            }
        }
    }

    /**
     * Process input through the integrated system
     */
    suspend fun processInput(
        input: String,
        context: Map<String, Any> = emptyMap(),
        usePersona: String? = null
    ): AIDResult<ProcessingOutput> {
        val fw = framework ?: return AIDResult.Error(
            AIDErrorCode.SYSTEM_NOT_INITIALIZED,
            "Integration not initialized"
        )

        // Switch persona if requested
        usePersona?.let { persona ->
            fw.switchPersona(persona)
        }

        return fw.processInput(input, context)
    }

    /**
     * Invoke a specific endpoint through the integration
     */
    suspend fun invokeEndpoint(
        endpoint: String,
        action: String,
        parameters: Map<String, Any> = emptyMap()
    ): AIDResult<Any> {
        val fw = framework ?: return AIDResult.Error(
            AIDErrorCode.SYSTEM_NOT_INITIALIZED,
            "Integration not initialized"
        )

        return fw.invokeEndpoint(endpoint, action, parameters)
    }

    /**
     * Get the current integration state
     */
    fun getState(): IntegrationState = state

    /**
     * Get the underlying AIDFramework instance
     */
    fun getFramework(): AIDFramework? = framework

    /**
     * Get the underlying LaylaAssistant instance
     */
    fun getAssistant(): LaylaAssistant? = assistant

    /**
     * Get registered service adapters
     */
    fun getServiceAdapters(): Map<String, ServiceAdapter<*>> = serviceAdapters.toMap()

    /**
     * Get endpoint mappings (legacy service -> AID endpoint)
     */
    fun getEndpointMappings(): Map<String, String> = endpointMappings.toMap()

    /**
     * Get introspection report for the integrated system
     */
    suspend fun getIntrospectionReport(): Map<String, Any> {
        val fw = framework ?: return mapOf("error" to "Not initialized")

        val coreReport = when (val result = fw.introspect()) {
            is AIDResult.Success -> mapOf(
                "identity" to result.data.identityState,
                "memory" to result.data.memoryStats,
                "insights" to result.data.insights
            )
            is AIDResult.Error -> mapOf("error" to result.message)
            else -> emptyMap<String, Any>()
        }

        return mapOf(
            "integration_state" to state.name,
            "framework_state" to fw.getState().name,
            "legacy_bridge_enabled" to config.enableLegacyBridge,
            "personas_migrated" to config.migrateCharactersToPersonas,
            "endpoint_mappings" to endpointMappings.toMap(),
            "service_adapter_count" to serviceAdapters.size,
            "core_introspection" to coreReport
        )
    }

    /**
     * Shutdown the integration
     */
    suspend fun shutdown() {
        state = IntegrationState.SHUTTING_DOWN

        scope.cancel()

        framework?.shutdown()
        framework = null
        assistant = null

        serviceAdapters.clear()
        endpointMappings.clear()

        state = IntegrationState.DISCONNECTED
    }
}

// ============= Extension Functions for LaylaAssistant =============

/**
 * Initialize LaylaAssistant with AID Framework integration
 */
suspend fun LaylaAssistant.initializeWithAID(
    config: IntegrationConfig = IntegrationConfig()
): AIDResult<LaylaAIDIntegration> {
    val integration = LaylaAIDIntegration.getInstance(config)

    return when (val result = integration.initialize(laylaAssistant = this)) {
        is AIDResult.Success -> AIDResult.Success(integration)
        is AIDResult.Error -> result
        else -> AIDResult.Error(
            AIDErrorCode.INTERNAL_ERROR,
            "Unexpected result type"
        )
    }
}

/**
 * Quick setup for AID-enabled LaylaAssistant
 */
suspend fun LaylaAssistant.Companion.withAID(
    config: IntegrationConfig = IntegrationConfig()
): Pair<LaylaAssistant, LaylaAIDIntegration> {
    val assistant = LaylaAssistant()
    val integration = LaylaAIDIntegration.getInstance(config)

    integration.initialize(laylaAssistant = assistant)

    return assistant to integration
}

// ============= Unified Processing Interface =============

/**
 * Unified interface for processing through either Layla or AID
 */
class UnifiedProcessor(
    private val integration: LaylaAIDIntegration
) {
    /**
     * Process input using the integrated system with automatic routing
     */
    suspend fun process(
        input: String,
        context: Map<String, Any> = emptyMap(),
        preferPersona: String? = null
    ): AIDResult<ProcessingOutput> {
        return integration.processInput(input, context, preferPersona)
    }

    /**
     * Chat with a specific persona
     */
    suspend fun chat(
        message: String,
        persona: String = "layla",
        conversationHistory: List<Map<String, String>> = emptyList()
    ): AIDResult<String> {
        val context = mapOf(
            "conversation_history" to conversationHistory,
            "mode" to "chat"
        )

        return when (val result = integration.processInput(message, context, persona)) {
            is AIDResult.Success -> AIDResult.Success(result.data.personaResponse)
            is AIDResult.Error -> result
            else -> AIDResult.Error(AIDErrorCode.INTERNAL_ERROR, "Unexpected result")
        }
    }

    /**
     * Generate an image using available endpoints
     */
    suspend fun generateImage(
        prompt: String,
        width: Int = 512,
        height: Int = 512
    ): AIDResult<Any> {
        return integration.invokeEndpoint(
            endpoint = "image",
            action = "generate",
            parameters = mapOf(
                "prompt" to prompt,
                "width" to width,
                "height" to height
            )
        )
    }

    /**
     * Process a document
     */
    suspend fun processDocument(
        path: String,
        action: String = "summarize"
    ): AIDResult<Any> {
        // First load the document
        val loadResult = integration.invokeEndpoint(
            endpoint = "document",
            action = "load",
            parameters = mapOf("path" to path)
        )

        if (loadResult is AIDResult.Error) return loadResult

        val documentId = (loadResult as? AIDResult.Success)?.data
            ?.let { (it as? Map<*, *>)?.get("documentId") as? String }
            ?: return AIDResult.Error(AIDErrorCode.INVALID_REQUEST, "Failed to get document ID")

        // Then perform the requested action
        return integration.invokeEndpoint(
            endpoint = "document",
            action = action,
            parameters = mapOf("documentId" to documentId)
        )
    }
}
