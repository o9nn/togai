package org.ninelym.evolution

import android.util.Log
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.ninecog.cognitive.CognitiveTensor
import org.ninelym.quantum.QuantumNeuralProcessor
import org.ninelym.optimization.MemoryOptimizer
import org.ninelym.optimization.PerformanceMonitor
import org.ninelym.llm.ChatMessage
import org.ninelym.llm.LanguageModel
import org.ninelym.llm.LanguageModels
import org.ninelym.llm.OpenAICompatibleModel
import org.ninelym.llm.PersonaPrompt
import java.io.File

/**
 * Multimodal AI Orchestrator
 * 
 * Coordinates multiple AI modalities:
 * - Language models (LLaMA via GGML)
 * - Image generation (Stable Diffusion)
 * - Speech processing (Kaldi, Piper)
 * - Quantum circuit simulation (small state-vector simulator, on request only)
 * - Cognitive reasoning
 */
class MultimodalOrchestrator(
    private val memoryOptimizer: MemoryOptimizer,
    private val performanceMonitor: PerformanceMonitor,
    private val quantumProcessor: QuantumNeuralProcessor,
    private val modelProvider: () -> Result<LanguageModel> = { LanguageModels.current() },
    /** Server for speech and image models (the media endpoint, which may differ from the chat one). */
    private val mediaEndpointProvider: () -> Result<OpenAICompatibleModel> = { LanguageModels.currentMediaEndpoint() }
) {
    private val TAG = "MultimodalOrchestrator"
    
    private val _orchestrationState = MutableStateFlow(OrchestrationState())
    val orchestrationState: StateFlow<OrchestrationState> = _orchestrationState.asStateFlow()
    
    private val orchestrationScope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    
    private val persona = PersonaPrompt(
        name = "Togai",
        description = "an on-device AI assistant that helps the user with everyday tasks, " +
            "answering clearly, warmly and concisely."
    )

    // Availability as measured by the most recent probe (each request probes again)
    @Volatile private var languageModelLoaded = false
    @Volatile private var imageGeneratorLoaded = false
    @Volatile private var speechProcessorLoaded = false
    @Volatile private var quantumProcessorInitialized = false

    /**
     * Initialize the orchestrator: starts the quantum processor and takes a first availability
     * reading. Model availability is not fixed here; every request checks it again, so a model
     * server started (or reconfigured) later is used as soon as it answers.
     */
    suspend fun initialize() = withContext(Dispatchers.Default) {
        Log.i(TAG, "Initializing multimodal AI orchestrator...")
        try {
            quantumProcessor.initialize()
            quantumProcessorInitialized = true
            Log.i(TAG, "Available memory: ${memoryOptimizer.memoryStats.value.availableMemoryMB}MB")
            checkAvailability()
            Log.i(TAG, "Multimodal orchestrator initialized successfully")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to initialize orchestrator", e)
            throw e
        }
    }

    /**
     * Probes every modality now (the chat model on the chat endpoint, image generation and speech on
     * the media endpoint) and returns what is available.
     */
    suspend fun checkAvailability(): OrchestrationCapabilities = coroutineScope {
        val language = async { languageUnavailableReason() }
        val media = async { mediaUnavailableReason() }
        val mediaReason = media.await()
        languageModelLoaded = language.await() == null
        imageGeneratorLoaded = mediaReason == null
        speechProcessorLoaded = mediaReason == null
        updateOrchestrationState()
        getCapabilities()
    }

    /** Null when the configured chat model server answers and serves the configured model; otherwise why not. */
    private suspend fun languageUnavailableReason(): String? {
        val model = modelProvider().getOrElse { return "no language model is serving: ${it.message}" }
        val endpoint = model as? OpenAICompatibleModel ?: return null
        val served = endpoint.listModels().getOrElse {
            return "no language model is serving at ${endpoint.config.baseUrl}: ${it.message ?: it.javaClass.simpleName}"
        }
        return if (served.isEmpty() || model.modelId in served) null
        else "no language model is serving: ${model.modelId} is not served by ${endpoint.config.baseUrl} (serving: $served)"
    }

    /** Null when the media endpoint (speech and image models) answers; otherwise why not. */
    private suspend fun mediaUnavailableReason(): String? {
        val endpoint = mediaEndpointProvider().getOrElse { return "no media endpoint is configured: ${it.message}" }
        return endpoint.listModels().fold(
            onSuccess = { null },
            onFailure = { "the media endpoint ${endpoint.config.baseUrl} is not reachable: ${it.message ?: it.javaClass.simpleName}" }
        )
    }

    /**
     * Process multimodal input. Availability of each requested modality is checked for this
     * request; each modality runs concurrently and its result or failure is recorded on its own.
     */
    suspend fun processMultimodal(request: MultimodalRequest): MultimodalResponse {
        return performanceMonitor.measureOperation("multimodal_processing") {
            val started = System.currentTimeMillis()
            try {
                val results = java.util.concurrent.ConcurrentHashMap<Modality, Any>()
                val errors = java.util.concurrent.ConcurrentLinkedQueue<String>()

                coroutineScope {
                    // Probe only what this request needs, now
                    val languageCheck = if (request.textInput != null) async { languageUnavailableReason() } else null
                    val mediaCheck = if (request.imagePrompt != null || request.audioInput != null) {
                        async { mediaUnavailableReason() }
                    } else null
                    val languageReason = languageCheck?.await()
                    val mediaReason = mediaCheck?.await()
                    languageCheck?.let { languageModelLoaded = languageReason == null }
                    mediaCheck?.let { imageGeneratorLoaded = mediaReason == null; speechProcessorLoaded = mediaReason == null }
                    updateOrchestrationState()

                    suspend fun runModality(modality: Modality, block: suspend () -> Any) {
                        try {
                            results[modality] = block()
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            errors += "${modality.name.lowercase()} failed: ${e.message ?: e.javaClass.simpleName}"
                        }
                    }

                    request.textInput?.let { text ->
                        if (languageReason != null) errors += languageReason
                        else launch { runModality(Modality.LANGUAGE) { processLanguage(text) } }
                    }
                    request.imagePrompt?.let { prompt ->
                        if (mediaReason != null) errors += "no image model is serving: $mediaReason"
                        else launch { runModality(Modality.IMAGE) { generateImage(prompt) } }
                    }
                    request.audioInput?.let { audio ->
                        if (mediaReason != null) errors += "no speech model is serving: $mediaReason"
                        else launch { runModality(Modality.SPEECH) { processSpeech(audio) } }
                    }
                    if (request.quantumProcessing) {
                        if (!quantumProcessorInitialized) errors += "the quantum processor is not initialized"
                        else launch { runModality(Modality.QUANTUM) { processQuantum(request) } }
                    }
                }

                val finalResults = results.toMap()
                MultimodalResponse(
                    results = finalResults,
                    fusedResult = fuseMultimodalResults(finalResults),
                    // A requested modality that failed or isn't serving is a failure, never a silent success
                    success = errors.isEmpty(),
                    error = errors.toList().takeIf { it.isNotEmpty() }?.joinToString("; "),
                    processingTimeMs = System.currentTimeMillis() - started
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Multimodal processing error", e)
                MultimodalResponse(
                    success = false,
                    error = e.message
                )
            }
        }
    }
    
    /**
     * Process language input
     */
    private suspend fun processLanguage(text: String): LanguageResult {
        val model = modelProvider().getOrThrow()
        val reply = persona.respond(model, listOf(ChatMessage.user(text))).getOrThrow()
        return LanguageResult(response = reply, model = model.modelId)
    }
    
    /**
     * Generate image from prompt
     */
    private suspend fun generateImage(prompt: String): ImageResult {
        val endpoint = mediaEndpointProvider().getOrThrow()
        val bytes = endpoint.generateImage(prompt, size = "512x512").getOrThrow()
        val file = withContext(Dispatchers.IO) {
            File(System.getProperty("java.io.tmpdir"), "togai_image_${System.currentTimeMillis()}.png").apply { writeBytes(bytes) }
        }
        return ImageResult(imagePath = file.absolutePath, width = 512, height = 512)
    }
    
    /**
     * Process speech input
     */
    private suspend fun processSpeech(audioData: ByteArray): SpeechResult {
        val endpoint = mediaEndpointProvider().getOrThrow()
        val audio = withContext(Dispatchers.IO) {
            File.createTempFile("togai_audio_", ".wav").apply { writeBytes(audioData); deleteOnExit() }
        }
        try {
            return SpeechResult(transcription = endpoint.transcribe(audio).getOrThrow())
        } finally {
            audio.delete()
        }
    }
    
    /**
     * Process with quantum neural network
     */
    private suspend fun processQuantum(request: MultimodalRequest): QuantumResult {
        // Cognitive tensor from the model's embedding of the request text
        val text = request.textInput ?: request.imagePrompt
            ?: throw IllegalArgumentException("Quantum processing needs text to embed")
        val embedding = LanguageModels.currentEndpoint().getOrThrow().embed(listOf(text)).getOrThrow().first()
        val dims = CognitiveTensor.TENSOR_DIMENSIONS
        val folded = FloatArray(dims) { i ->
            // Average the embedding's components into `dims` buckets
            val from = i * embedding.size / dims
            val to = maxOf(from + 1, (i + 1) * embedding.size / dims)
            (from until minOf(to, embedding.size)).map { embedding[it] }.average().toFloat()
        }
        val lo = folded.minOrNull() ?: 0f
        val span = ((folded.maxOrNull() ?: 1f) - lo).takeIf { it > 0f } ?: 1f
        val tensor = CognitiveTensor.fromArray(FloatArray(dims) { (folded[it] - lo) / span })
        
        val quantumResult = quantumProcessor.processQuantum(tensor)
        check(quantumResult.success) { "Quantum circuit simulation failed: ${quantumResult.error}" }
        
        return QuantumResult(
            coherence = quantumResult.coherence,
            entanglement = quantumResult.entanglement,
            interference = quantumResult.interference,
            success = quantumResult.success
        )
    }
    
    /**
     * Fuse results from multiple modalities
     */
    private fun fuseMultimodalResults(results: Map<Modality, Any>): FusedResult {
        val confidences = mutableMapOf<Modality, Float>()
        
        results.forEach { (modality, result) ->
            // Only modalities that actually measure a confidence contribute
            if (result is QuantumResult) confidences[modality] = result.coherence
        }
        
        val overallConfidence = if (confidences.isNotEmpty()) confidences.values.average().toFloat() else null
        
        return FusedResult(
            modalityConfidences = confidences,
            overallConfidence = overallConfidence,
            fusionStrategy = "weighted_average"
        )
    }
    
    /**
     * Update orchestration state
     */
    private fun updateOrchestrationState() {
        _orchestrationState.value = OrchestrationState(
            languageModelLoaded = languageModelLoaded,
            imageGeneratorLoaded = imageGeneratorLoaded,
            speechProcessorLoaded = speechProcessorLoaded,
            quantumProcessorInitialized = quantumProcessorInitialized,
            totalModalities = listOf(
                languageModelLoaded,
                imageGeneratorLoaded,
                speechProcessorLoaded,
                quantumProcessorInitialized
            ).count { it }
        )
    }
    
    /**
     * Capabilities as measured by the most recent availability probe ([checkAvailability] or the
     * last request); call [checkAvailability] for a fresh reading.
     */
    fun getCapabilities(): OrchestrationCapabilities {
        return OrchestrationCapabilities(
            languageProcessing = languageModelLoaded,
            imageGeneration = imageGeneratorLoaded,
            speechProcessing = speechProcessorLoaded,
            quantumProcessing = quantumProcessorInitialized,
            multimodalFusion = languageModelLoaded && (imageGeneratorLoaded || speechProcessorLoaded)
        )
    }
    
    /**
     * Shutdown orchestrator
     */
    fun shutdown() {
        orchestrationScope.cancel()
        quantumProcessor.shutdown()
    }
}

/**
 * AI modality types
 */
enum class Modality {
    LANGUAGE,
    IMAGE,
    SPEECH,
    QUANTUM,
    COGNITIVE
}

/**
 * Multimodal request
 */
data class MultimodalRequest(
    val textInput: String? = null,
    val imagePrompt: String? = null,
    val audioInput: ByteArray? = null,
    val quantumProcessing: Boolean = false,
    val fusionStrategy: String = "weighted_average"
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (javaClass != other?.javaClass) return false
        other as MultimodalRequest
        return textInput == other.textInput &&
               imagePrompt == other.imagePrompt &&
               audioInput?.contentEquals(other.audioInput ?: byteArrayOf()) == true &&
               quantumProcessing == other.quantumProcessing
    }
    
    override fun hashCode(): Int {
        var result = textInput?.hashCode() ?: 0
        result = 31 * result + (imagePrompt?.hashCode() ?: 0)
        result = 31 * result + (audioInput?.contentHashCode() ?: 0)
        result = 31 * result + quantumProcessing.hashCode()
        return result
    }
}

/**
 * Multimodal response
 */
data class MultimodalResponse(
    val results: Map<Modality, Any> = emptyMap(),
    val fusedResult: FusedResult? = null,
    val success: Boolean,
    val error: String? = null,
    val processingTimeMs: Long = 0
)

/**
 * Language processing result
 */
data class LanguageResult(
    val response: String,
    val model: String
)

/**
 * Image generation result
 */
data class ImageResult(
    val imagePath: String,
    val width: Int,
    val height: Int
)

/**
 * Speech processing result
 */
data class SpeechResult(
    val transcription: String
)

/**
 * Measurements of the quantum circuit simulation (see [QuantumNeuralProcessor]): normalised
 * l1 coherence, entanglement entropy in bits and interference (total-variation distance).
 */
data class QuantumResult(
    val coherence: Float,
    val entanglement: Float,
    val interference: Float,
    val success: Boolean
)

/**
 * Fused multimodal result
 */
data class FusedResult(
    val modalityConfidences: Map<Modality, Float>,
    /** Null when no modality reported a measured confidence. */
    val overallConfidence: Float?,
    val fusionStrategy: String
)

/**
 * Orchestration state
 */
data class OrchestrationState(
    val languageModelLoaded: Boolean = false,
    val imageGeneratorLoaded: Boolean = false,
    val speechProcessorLoaded: Boolean = false,
    val quantumProcessorInitialized: Boolean = false,
    val totalModalities: Int = 0
)

/**
 * Orchestration capabilities
 */
data class OrchestrationCapabilities(
    val languageProcessing: Boolean,
    val imageGeneration: Boolean,
    val speechProcessing: Boolean,
    val quantumProcessing: Boolean,
    val multimodalFusion: Boolean
)
