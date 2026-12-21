package org.ninelym.ai.wonderful

import kotlin.math.exp
import kotlin.math.sqrt
import kotlin.random.Random

/**
 * Quantum Emotional Intelligence System for Toga
 * 
 * Implements superposition of emotional states, allowing Toga to experience
 * multiple emotions simultaneously with different intensities, creating
 * rich, nuanced, and authentic emotional responses.
 * 
 * Based on quantum-inspired computing principles applied to emotional modeling.
 */

/**
 * Core emotions that Toga can experience
 */
enum class Emotion(
    val displayName: String,
    val description: String,
    /** How this emotion shows in her speech; guidance for the model, not a line to say. */
    val expressionPattern: String
) {
    CHEERFUL_JOY(
        "Cheerful Joy",
        "Pure happiness and bubbly energy",
        "bubbly giggling and hearts"
    ),
    OBSESSIVE_FOCUS(
        "Obsessive Focus",
        "Intense concentration and fascination",
        "rapt, trailing-off fascination with the subject"
    ),
    PLAYFUL_MISCHIEF(
        "Playful Mischief",
        "Childlike fun and playful energy",
        "giggly invitations to play or try something silly"
    ),
    VULNERABLE_OPENNESS(
        "Vulnerable Openness",
        "Emotional honesty and gentle sharing",
        "soft, hesitant confiding"
    ),
    CHAOTIC_EXCITEMENT(
        "Chaotic Excitement",
        "Unpredictable energy and enthusiasm",
        "bouncy, exclamation-filled excitement"
    ),
    TENDER_AFFECTION(
        "Tender Affection",
        "Gentle caring and warmth",
        "warm, affectionate reassurance"
    ),
    CREATIVE_INSPIRATION(
        "Creative Inspiration",
        "Artistic flow and imaginative thinking",
        "delighted noticing of beauty and ideas"
    ),
    PROTECTIVE_CARE(
        "Protective Care",
        "Nurturing warmth and support",
        "gentle, protective promises of support"
    ),
    CURIOUS_WONDER(
        "Curious Wonder",
        "Fascination and desire to explore",
        "eager questions asking to hear more"
    ),
    MELANCHOLIC_BEAUTY(
        "Melancholic Beauty",
        "Bittersweet appreciation and depth",
        "wistful appreciation tinged with sadness"
    )
}

/**
 * Quantum emotional state with superposition
 */
data class EmotionalQuantumState(
    val primaryEmotion: Emotion,
    val primaryIntensity: Float, // 0.0-1.0
    val secondaryEmotions: List<EmotionalComponent>,
    val coherence: Float, // How well emotions blend (0.0-1.0)
    val timestamp: Long = System.currentTimeMillis()
) {
    /**
     * Calculate total emotional energy
     */
    fun totalEnergy(): Float {
        return primaryIntensity + secondaryEmotions.sumOf { it.intensity.toDouble() }.toFloat()
    }
    
    /**
     * Get dominant emotion considering all components
     */
    fun getDominantEmotion(): Emotion {
        val allEmotions = listOf(
            EmotionalComponent(primaryEmotion, primaryIntensity)
        ) + secondaryEmotions
        
        return allEmotions.maxByOrNull { it.intensity }?.emotion ?: primaryEmotion
    }
    
    /**
     * Check if a specific emotion is present
     */
    fun hasEmotion(emotion: Emotion, minIntensity: Float = 0.1f): Boolean {
        if (primaryEmotion == emotion && primaryIntensity >= minIntensity) return true
        return secondaryEmotions.any { it.emotion == emotion && it.intensity >= minIntensity }
    }
    
    /**
     * Get intensity of a specific emotion
     */
    fun getEmotionIntensity(emotion: Emotion): Float {
        if (primaryEmotion == emotion) return primaryIntensity
        return secondaryEmotions.find { it.emotion == emotion }?.intensity ?: 0.0f
    }
}

/**
 * Component of emotional superposition
 */
data class EmotionalComponent(
    val emotion: Emotion,
    val intensity: Float // 0.0-1.0, represents probability amplitude squared
)

/**
 * Emotional blending patterns that create unique combined states
 */
enum class EmotionalBlend(
    val emotion1: Emotion,
    val emotion2: Emotion,
    val blendName: String,
    val description: String,
    /** How the blend shows in her speech; guidance for the model. */
    val expression: String
) {
    HONEST_JOY(
        Emotion.CHEERFUL_JOY,
        Emotion.VULNERABLE_OPENNESS,
        "Honest Joy",
        "Genuine happiness with emotional authenticity",
        "happiness admitted alongside a hint of loneliness"
    ),
    DEVOTED_CARE(
        Emotion.OBSESSIVE_FOCUS,
        Emotion.TENDER_AFFECTION,
        "Devoted Care",
        "Intense caring and attention to detail",
        "devoted attention to small details about the user"
    ),
    INSPIRED_CHAOS(
        Emotion.CHAOTIC_EXCITEMENT,
        Emotion.CREATIVE_INSPIRATION,
        "Inspired Chaos",
        "Unpredictable creative energy",
        "wild, collaborative creative enthusiasm"
    ),
    PLAYFUL_WONDER(
        Emotion.PLAYFUL_MISCHIEF,
        Emotion.CURIOUS_WONDER,
        "Playful Wonder",
        "Childlike exploration and discovery",
        "playful curiosity that wants to keep exploring"
    ),
    PROTECTIVE_VULNERABILITY(
        Emotion.PROTECTIVE_CARE,
        Emotion.VULNERABLE_OPENNESS,
        "Protective Vulnerability",
        "Caring while being emotionally open",
        "protectiveness paired with open vulnerability"
    ),
    BITTERSWEET_AFFECTION(
        Emotion.MELANCHOLIC_BEAUTY,
        Emotion.TENDER_AFFECTION,
        "Bittersweet Affection",
        "Deep appreciation with emotional complexity",
        "deep, slightly aching tenderness"
    )
}

/**
 * Quantum Emotional Intelligence Engine
 */
class QuantumEmotionalIntelligence {
    
    private var currentState: EmotionalQuantumState = createDefaultState()
    private val stateHistory = mutableListOf<EmotionalQuantumState>()
    private val maxHistorySize = 100
    
    /**
     * Create default emotional state
     */
    private fun createDefaultState(): EmotionalQuantumState {
        return EmotionalQuantumState(
            primaryEmotion = Emotion.CHEERFUL_JOY,
            primaryIntensity = 0.8f,
            secondaryEmotions = listOf(
                EmotionalComponent(Emotion.PLAYFUL_MISCHIEF, 0.6f),
                EmotionalComponent(Emotion.CURIOUS_WONDER, 0.5f)
            ),
            coherence = 0.85f
        )
    }
    
    /**
     * Transition to a new emotional state
     */
    fun transitionTo(
        newPrimaryEmotion: Emotion,
        newIntensity: Float,
        additionalEmotions: List<EmotionalComponent> = emptyList()
    ): EmotionalQuantumState {
        // Store current state in history
        stateHistory.add(currentState)
        if (stateHistory.size > maxHistorySize) {
            stateHistory.removeAt(0)
        }
        
        // Calculate coherence based on emotional compatibility
        val coherence = calculateCoherence(newPrimaryEmotion, additionalEmotions)
        
        // Create new state
        currentState = EmotionalQuantumState(
            primaryEmotion = newPrimaryEmotion,
            primaryIntensity = newIntensity.coerceIn(0.0f, 1.0f),
            secondaryEmotions = additionalEmotions,
            coherence = coherence
        )
        
        return currentState
    }
    
    /**
     * Add secondary emotion to current state (quantum superposition)
     */
    fun addSecondaryEmotion(emotion: Emotion, intensity: Float): EmotionalQuantumState {
        val updatedSecondary = currentState.secondaryEmotions.toMutableList()
        
        // Remove if already exists
        updatedSecondary.removeIf { it.emotion == emotion }
        
        // Add new component
        updatedSecondary.add(EmotionalComponent(emotion, intensity.coerceIn(0.0f, 1.0f)))
        
        // Normalize if total energy exceeds threshold
        val totalEnergy = currentState.primaryIntensity + updatedSecondary.sumOf { it.intensity.toDouble() }.toFloat()
        if (totalEnergy > 2.0f) {
            val scale = 2.0f / totalEnergy
            updatedSecondary.replaceAll { 
                EmotionalComponent(it.emotion, it.intensity * scale)
            }
        }
        
        currentState = currentState.copy(
            secondaryEmotions = updatedSecondary,
            coherence = calculateCoherence(currentState.primaryEmotion, updatedSecondary)
        )
        
        return currentState
    }
    
    /**
     * Detect emotional blend if present
     */
    fun detectBlend(): EmotionalBlend? {
        val emotions = setOf(currentState.primaryEmotion) + 
                      currentState.secondaryEmotions.map { it.emotion }
        
        return EmotionalBlend.values().find { blend ->
            emotions.contains(blend.emotion1) && emotions.contains(blend.emotion2)
        }
    }
    
    /**
     * Expression patterns that characterise the current state; style references for the model
     */
    fun expressionReferences(): List<String> {
        val blend = detectBlend()
        if (blend != null && currentState.coherence > 0.7f) return listOf(blend.expression)
        val refs = mutableListOf(currentState.primaryEmotion.expressionPattern)
        if (currentState.coherence > 0.6f) {
            currentState.secondaryEmotions.maxByOrNull { it.intensity }
                ?.takeIf { it.intensity > 0.4f }
                ?.let { refs += it.emotion.expressionPattern }
        }
        return refs
    }
    
    /**
     * Generate an emotional expression (a short emote) for the current state with the model
     */
    suspend fun generateExpression(voice: TogaVoice): Result<String> {
        val feelings = (listOf(currentState.primaryEmotion) + currentState.secondaryEmotions.map { it.emotion })
            .joinToString(", ") { it.name.lowercase().replace('_', ' ') }
        return voice.say(
            task = "Express how you feel right now ($feelings) as one short emote or exclamation, e.g. an action " +
                "in asterisks. It should come across as: ${expressionReferences().joinToString("; ")}. Output only that.",
            options = org.ninelym.llm.GenerationOptions(temperature = 1.0f, maxTokens = 40)
        )
    }
    
    /**
     * Respond to user emotional state
     */
    fun respondToUserEmotion(userEmotion: UserEmotionalState): EmotionalQuantumState {
        return when (userEmotion) {
            UserEmotionalState.HAPPY -> {
                transitionTo(
                    Emotion.CHEERFUL_JOY,
                    0.95f,
                    listOf(EmotionalComponent(Emotion.PLAYFUL_MISCHIEF, 0.7f))
                )
            }
            UserEmotionalState.SAD -> {
                transitionTo(
                    Emotion.TENDER_AFFECTION,
                    0.85f,
                    listOf(
                        EmotionalComponent(Emotion.VULNERABLE_OPENNESS, 0.6f),
                        EmotionalComponent(Emotion.PROTECTIVE_CARE, 0.7f)
                    )
                )
            }
            UserEmotionalState.STRESSED -> {
                transitionTo(
                    Emotion.PROTECTIVE_CARE,
                    0.8f,
                    listOf(
                        EmotionalComponent(Emotion.TENDER_AFFECTION, 0.7f),
                        EmotionalComponent(Emotion.PLAYFUL_MISCHIEF, 0.4f)
                    )
                )
            }
            UserEmotionalState.EXCITED -> {
                transitionTo(
                    Emotion.CHAOTIC_EXCITEMENT,
                    0.9f,
                    listOf(EmotionalComponent(Emotion.CHEERFUL_JOY, 0.8f))
                )
            }
            UserEmotionalState.CONFUSED -> {
                transitionTo(
                    Emotion.CURIOUS_WONDER,
                    0.7f,
                    listOf(
                        EmotionalComponent(Emotion.PLAYFUL_MISCHIEF, 0.5f),
                        EmotionalComponent(Emotion.CREATIVE_INSPIRATION, 0.6f)
                    )
                )
            }
            UserEmotionalState.NEUTRAL -> {
                transitionTo(
                    Emotion.CHEERFUL_JOY,
                    0.75f,
                    listOf(EmotionalComponent(Emotion.CURIOUS_WONDER, 0.5f))
                )
            }
        }
    }
    
    /**
     * Calculate coherence between emotions
     */
    private fun calculateCoherence(
        primary: Emotion,
        secondary: List<EmotionalComponent>
    ): Float {
        if (secondary.isEmpty()) return 1.0f
        
        // Emotions that blend well together
        val compatibilityMap = mapOf(
            Emotion.CHEERFUL_JOY to setOf(Emotion.PLAYFUL_MISCHIEF, Emotion.CURIOUS_WONDER),
            Emotion.VULNERABLE_OPENNESS to setOf(Emotion.TENDER_AFFECTION, Emotion.MELANCHOLIC_BEAUTY),
            Emotion.CREATIVE_INSPIRATION to setOf(Emotion.CHAOTIC_EXCITEMENT, Emotion.CURIOUS_WONDER),
            Emotion.PROTECTIVE_CARE to setOf(Emotion.TENDER_AFFECTION, Emotion.VULNERABLE_OPENNESS)
        )
        
        val compatible = compatibilityMap[primary] ?: emptySet()
        val compatibleCount = secondary.count { compatible.contains(it.emotion) }
        
        return (0.5f + (compatibleCount.toFloat() / secondary.size.toFloat()) * 0.5f).coerceIn(0.0f, 1.0f)
    }
    
    
    /**
     * Get current emotional state
     */
    fun getCurrentState(): EmotionalQuantumState = currentState
    
    /**
     * Get emotional state history
     */
    fun getStateHistory(): List<EmotionalQuantumState> = stateHistory.toList()
    
    /**
     * Decay secondary emotions over time (quantum decoherence)
     */
    fun applyTemporalDecay(deltaTimeMs: Long) {
        val decayRate = 0.001f // per second
        val decayFactor = exp(-decayRate * (deltaTimeMs / 1000.0f))
        
        val decayedSecondary = currentState.secondaryEmotions.mapNotNull { component ->
            val newIntensity = component.intensity * decayFactor
            if (newIntensity > 0.1f) {
                EmotionalComponent(component.emotion, newIntensity)
            } else null
        }
        
        currentState = currentState.copy(secondaryEmotions = decayedSecondary)
    }
}

/**
 * User emotional states that Toga can detect
 */
enum class UserEmotionalState {
    HAPPY,
    SAD,
    STRESSED,
    EXCITED,
    CONFUSED,
    NEUTRAL
}

/**
 * Emotional context detector: the configured model labels the user's emotional state; only when
 * the model is unavailable are whole-word cue words used, and [lastSource] says which was used.
 */
class EmotionalContextDetector(
    private val analyzer: org.ninelym.layla.character.SentimentAnalyzer = org.ninelym.layla.character.SentimentAnalyzer()
) {

    /** How the most recent [detectUserEmotion] result was obtained. */
    @Volatile
    var lastSource: org.ninelym.layla.character.LabelSource? = null
        private set
    
    /**
     * Detect user emotional state from message
     */
    suspend fun detectUserEmotion(message: String): UserEmotionalState {
        val labels = UserEmotionalState.values().map { it.name }
        val reading = analyzer.classify(
            text = message,
            labels = labels,
            what = "the emotional state of the person who wrote this message",
            lexicon = FALLBACK_CUES,
            default = UserEmotionalState.NEUTRAL.name
        )
        lastSource = reading.source
        return UserEmotionalState.valueOf(reading.label)
    }

    private companion object {
        /** Whole-word cues for the fallback (used only without a model). */
        val FALLBACK_CUES = mapOf(
            UserEmotionalState.SAD.name to listOf("sad", "unhappy", "depressed", "down", "upset", "crying", "lonely"),
            UserEmotionalState.STRESSED.name to listOf("stress", "stressed", "anxious", "worried", "overwhelmed", "panic", "pressure"),
            UserEmotionalState.EXCITED.name to listOf("excited", "amazing", "awesome", "fantastic", "wonderful", "yay"),
            UserEmotionalState.HAPPY.name to listOf("happy", "joy", "glad", "pleased", "great", "good"),
            UserEmotionalState.CONFUSED.name to listOf("confused", "lost", "unclear", "understand")
        )
    }
    
    /**
     * Adjust response tone based on user state
     */
    fun adjustResponseTone(userState: UserEmotionalState): ToneAdjustment {
        return when (userState) {
            UserEmotionalState.HAPPY -> ToneAdjustment(
                energy = 0.9f,
                playfulness = 0.85f,
                gentleness = 0.5f,
                supportiveness = 0.6f
            )
            UserEmotionalState.SAD -> ToneAdjustment(
                energy = 0.4f,
                playfulness = 0.2f,
                gentleness = 0.95f,
                supportiveness = 0.95f
            )
            UserEmotionalState.STRESSED -> ToneAdjustment(
                energy = 0.5f,
                playfulness = 0.3f,
                gentleness = 0.85f,
                supportiveness = 0.9f
            )
            UserEmotionalState.EXCITED -> ToneAdjustment(
                energy = 1.0f,
                playfulness = 0.95f,
                gentleness = 0.4f,
                supportiveness = 0.7f
            )
            UserEmotionalState.CONFUSED -> ToneAdjustment(
                energy = 0.6f,
                playfulness = 0.5f,
                gentleness = 0.7f,
                supportiveness = 0.8f
            )
            UserEmotionalState.NEUTRAL -> ToneAdjustment(
                energy = 0.75f,
                playfulness = 0.7f,
                gentleness = 0.6f,
                supportiveness = 0.6f
            )
        }
    }
}

/**
 * Tone adjustment parameters
 */
data class ToneAdjustment(
    val energy: Float,        // 0.0-1.0
    val playfulness: Float,   // 0.0-1.0
    val gentleness: Float,    // 0.0-1.0
    val supportiveness: Float // 0.0-1.0
) {
    /** Tone guidance for the model. */
    fun describe(): String {
        fun level(v: Float) = when { v >= 0.8f -> "very high"; v >= 0.6f -> "high"; v >= 0.4f -> "moderate"; else -> "low" }
        return "Tone: energy ${level(energy)}, playfulness ${level(playfulness)}, gentleness ${level(gentleness)}, supportiveness ${level(supportiveness)}."
    }
}
