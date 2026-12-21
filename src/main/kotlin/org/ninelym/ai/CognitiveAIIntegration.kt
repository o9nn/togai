package org.ninelym.ai

import org.ninecog.cognitive.CognitiveEngine
import org.ninecog.cognitive.CognitiveStatistics
import org.ninecog.cognitive.CognitiveTensor
import org.ninecog.cognitive.hypergraph.AtomType

/**
 * Connects the app's on-device AI layer to a [CognitiveEngine]: language, image and character
 * requests go to [aiProcessor], and their results are recorded in the engine as cognitive
 * primitives. The engine itself has no dependency on the AI layer.
 */
class CognitiveAIIntegration(
    val engine: CognitiveEngine,
    private val aiProcessor: OnDeviceAIProcessor = OnDeviceAIProcessor()
) {

    /** Initialize the AI processor with the models under [modelPath]. */
    fun initializeAI(modelPath: String = "/models"): Boolean = aiProcessor.initialize(modelPath)

    /**
     * Process [input] through the engine, then the AI processor. A successful response is recorded
     * as an EVALUATION atom named `ai-response-<millis>`.
     */
    suspend fun processNaturalLanguage(
        input: String,
        character: Character? = null,
        context: ConversationContext = ConversationContext.DEFAULT
    ): AIResponse {
        engine.processSchemeExpression("(input \"$input\")")

        val aiResponse = aiProcessor.processLanguageInput(input, character, context)
        if (aiResponse is AIResponse.Success) {
            engine.addCognitivePrimitive(
                name = "$AI_RESPONSE_PREFIX${System.currentTimeMillis()}",
                type = AtomType.EVALUATION,
                tensor = CognitiveTensor(
                    modality = aiResponse.confidenceScore,
                    depth = 0.8f,
                    context = 0.7f,
                    salience = aiResponse.confidenceScore,
                    autonomyIndex = character?.autonomyLevel ?: 0.5f
                )
            )
        }
        return aiResponse
    }

    /**
     * Generate an image for [prompt] after processing it through the engine. A successful
     * generation is recorded as a CONCEPT atom named `generated-image-<id>`.
     */
    suspend fun generateImage(
        prompt: String,
        style: ImageStyle = ImageStyle.DEFAULT,
        character: Character? = null
    ): ImageGenerationResult {
        engine.processSchemeExpression("(image-prompt \"$prompt\")")

        val result = aiProcessor.generateImage(prompt, style, character)
        if (result is ImageGenerationResult.Success) {
            engine.addCognitivePrimitive(
                name = "$GENERATED_IMAGE_PREFIX${result.image.id}",
                type = AtomType.CONCEPT,
                tensor = CognitiveTensor(
                    modality = 0.9f,
                    depth = 0.7f,
                    context = 0.6f,
                    salience = 0.8f,
                    autonomyIndex = character?.autonomyLevel ?: 0.5f
                )
            )
        }
        return result
    }

    /**
     * Create a character in the AI processor and record it as a CONCEPT atom named
     * `character-<id>`, with a tensor taken from its creativity, intelligence and empathy traits.
     */
    fun createCognitiveCharacter(
        name: String,
        personality: String,
        traits: Map<String, Float>,
        backstory: String = ""
    ): Character {
        val character = aiProcessor.createCharacter(name, personality, traits, backstory)
        engine.addCognitivePrimitive(
            name = "$CHARACTER_PREFIX${character.id}",
            type = AtomType.CONCEPT,
            tensor = CognitiveTensor(
                modality = traits["creativity"] ?: 0.5f,
                depth = traits["intelligence"] ?: 0.5f,
                context = traits["empathy"] ?: 0.5f,
                salience = if (traits.isEmpty()) 0.5f else traits.values.average().toFloat(),
                autonomyIndex = character.autonomyLevel
            )
        )
        return character
    }

    /** Combined AI and cognitive statistics. */
    fun getAIIntegrationStats(): AIIntegrationStats {
        val aiStats = aiProcessor.getSystemStats()
        val cognitiveStats = engine.getStatistics()
        return AIIntegrationStats(
            aiSystemStats = aiStats,
            cognitiveSystemStats = cognitiveStats,
            integrationHealth = (engine.verify().healthPercentage + aiStats.privacyScore) / 2.0f,
            totalProcessingNodes = cognitiveStats.totalAtoms + aiStats.activeCharacters,
            crossSystemConnections = engine.findAtoms { atom ->
                atom.type == AtomType.CONCEPT && AI_ATOM_PREFIXES.any { atom.name.contains(it) }
            }.size
        )
    }

    /**
     * Optimize the engine and the AI processor, then remove `ai-response-` atoms older than an hour.
     */
    fun optimizeIntegratedSystem() {
        engine.optimize()
        aiProcessor.optimize()

        val now = System.currentTimeMillis()
        engine.findAtoms { atom ->
            atom.type == AtomType.EVALUATION && atom.name.contains(AI_RESPONSE_PREFIX) &&
                atom.name.substringAfterLast("-").toLongOrNull()
                    ?.let { now - it > AI_RESPONSE_RETENTION_MS } == true
        }.forEach { engine.removeAtom(it.id) }
    }

    /** Atom-name prefixes and retention used for AI-originated atoms. */
    companion object {
        /** Prefix of atoms recording an AI language response. */
        const val AI_RESPONSE_PREFIX = "ai-response-"

        /** Prefix of atoms recording a generated image. */
        const val GENERATED_IMAGE_PREFIX = "generated-image-"

        /** Prefix of atoms recording an AI character. */
        const val CHARACTER_PREFIX = "character-"

        /** How long `ai-response-` atoms are kept by [optimizeIntegratedSystem]. */
        const val AI_RESPONSE_RETENTION_MS = 3_600_000L

        private val AI_ATOM_PREFIXES = listOf(CHARACTER_PREFIX, AI_RESPONSE_PREFIX, GENERATED_IMAGE_PREFIX)
    }
}

/**
 * AI integration statistics combining cognitive and AI metrics.
 */
data class AIIntegrationStats(
    val aiSystemStats: AISystemStats,
    val cognitiveSystemStats: CognitiveStatistics,
    val integrationHealth: Float,
    val totalProcessingNodes: Int,
    val crossSystemConnections: Int
)
