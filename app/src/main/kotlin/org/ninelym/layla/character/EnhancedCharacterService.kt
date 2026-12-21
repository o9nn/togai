package org.ninelym.layla.character

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.ninelym.ai.Character
import org.ninelym.ai.CharacterSystem
import org.ninelym.ai.Register
import org.ninelym.layla.chat.ChatCharacter
import org.ninelym.llm.GenerationOptions
import org.ninelym.llm.LanguageModel
import org.ninelym.llm.LanguageModels
import org.ninelym.llm.ask
import org.ninelym.togai.character.Personalities
import org.ninelym.togai.character.PersonalityEngine
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * Receives animation commands for a rendered avatar: the Compose avatar ([AvatarAnimator]) or, when
 * the Live2D Cubism runtime and a character's model are packaged, a Live2D renderer.
 */
interface CharacterAnimationSink {
    /** Plays a Live2D motion file (only called when the character's Live2D model exists). */
    fun playMotion(characterId: String, motionFile: String)

    /** Animates the mouth through [keyframes] (one per syllable-like sound). */
    fun playLipSync(characterId: String, keyframes: List<Phoneme>)

    /** Shows [expression] on the character's face. */
    fun showExpression(characterId: String, expression: Expression) {}
}

/** Forwards every command to each of [sinks] (e.g. the Compose avatar and a Live2D renderer). */
class CompositeAnimationSink(private val sinks: List<CharacterAnimationSink>) : CharacterAnimationSink {
    override fun playMotion(characterId: String, motionFile: String) = sinks.forEach { it.playMotion(characterId, motionFile) }
    override fun playLipSync(characterId: String, keyframes: List<Phoneme>) = sinks.forEach { it.playLipSync(characterId, keyframes) }
    override fun showExpression(characterId: String, expression: Expression) = sinks.forEach { it.showExpression(characterId, expression) }
}

/**
 * The characters, their personality engines and their avatars.
 *
 * - The characters are [CharacterSystem]'s (Layla, Aria, Marcus, Ruby, Max and Himiko Toga); each
 *   has one [PersonalityEngine] with its traits, emotional state and relationship with the user.
 * - Each user message's sentiment is read by the model ([SentimentAnalyzer]) and moves the
 *   character's emotional state ([observeUserMessage]); traits and states are stored in
 *   [stateDao] when there is one and restored by [initialize].
 * - [chatCharacters] are the characters the chat offers; Toga's replies must pass [TogaEthics].
 * - Expressions are chosen by the model ([generateExpression]) and sent with lip-sync keyframes to
 *   [animationSink].
 */
class EnhancedCharacterService(
    private val modelProvider: () -> Result<LanguageModel> = { LanguageModels.current() },
    /** Root directory holding `<characterId>/model.moc3` etc. for Live2D models. */
    private val characterAssetsRoot: File? = null,
    /** Where expressions and lip sync go (see [AvatarAnimator]). */
    var animationSink: CharacterAnimationSink? = null,
    /** Persistent character states; null keeps them in memory only. */
    private val stateDao: CharacterStateDao? = null
) {

    private val characterSystem = CharacterSystem(SentimentAnalyzer(modelProvider))
    private val sentiment = SentimentAnalyzer(modelProvider)
    private val characterAnimations = ConcurrentHashMap<String, Live2DAnimation>()
    private val characterExpressions = ConcurrentHashMap<String, ExpressionState>()
    private val engines = LinkedHashMap<String, PersonalityEngine>()

    @Volatile private var isInitialized = false
    private var stateLoaded = false
    @Volatile private var activeCharacter: String? = null

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val writes = Channel<suspend () -> Unit>(Channel.UNLIMITED)
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    init {
        characterSystem.initializeDefaultCharacters()
        CHARACTER_ORDER.mapNotNull { characterSystem.getCharacter(it) }.forEach { character ->
            engines[character.id] = PersonalityEngine(character.id, personalityOf(character), modelProvider)
        }
        if (stateDao != null) scope.launch {
            for (write in writes) {
                try { write() } catch (e: Exception) {
                    android.util.Log.e("EnhancedCharacterService", "Failed to store a character state", e)
                }
            }
        }
    }

    /**
     * Restores the stored character states (once) and prepares the avatars.
     */
    suspend fun initialize(): Result<Unit> {
        return try {
            if (!stateLoaded && stateDao != null) {
                stateDao.all().forEach { stored ->
                    val engine = engines[stored.characterId] ?: return@forEach
                    runCatching { json.decodeFromString<PersonalityEngine.Snapshot>(stored.snapshotJson) }
                        .onSuccess { engine.restore(it) }
                }
            }
            stateLoaded = true
            engines.keys.forEach { loadCharacterAnimation(it) }
            isInitialized = true
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * Set active character
     */
    fun setActiveCharacter(characterId: String): Result<Unit> {
        if (characterId !in engines) return Result.failure(IllegalArgumentException("Unknown character: $characterId"))
        activeCharacter = characterId
        loadCharacterAnimation(characterId)
        return Result.success(Unit)
    }

    /**
     * Get active character
     */
    fun getActiveCharacter(): String? = activeCharacter

    /** The character's personality engine (traits, emotional state, relationship). */
    fun personality(characterId: String): PersonalityEngine? = engines[characterId]

    /** The character's current expression, if one was set. */
    fun currentExpression(characterId: String): Expression? = characterExpressions[characterId]?.current

    /**
     * Update character expression
     */
    fun setExpression(characterId: String, expression: Expression): Result<Unit> {
        if (!isInitialized) {
            return Result.failure(Exception("Service not initialized"))
        }

        characterExpressions[characterId] = ExpressionState(
            current = expression,
            intensity = 1.0f,
            transitionDuration = 500L,
            timestamp = System.currentTimeMillis()
        )
        triggerExpressionAnimation(characterId, expression)
        return Result.success(Unit)
    }

    /**
     * Decide the character's facial expression for what they are saying. The model reads the
     * line in light of the character's traits and current mood and picks one of [Expression].
     */
    suspend fun generateExpression(
        characterId: String,
        spokenText: String
    ): Result<Expression> {
        val model = modelProvider().getOrElse { return Result.failure(it) }
        val engine = engines[characterId]
        val traits = engine?.traits?.value
            ?.entries?.joinToString(", ") { "${it.key} ${"%.1f".format(it.value)}" } ?: "unspecified"
        val mood = engine?.emotionalState?.value?.let { " Current mood: ${it.dominantEmotion}." } ?: ""
        val options = Expression.values().joinToString(", ") { it.name }
        return model.ask(
            "You choose an animated character's facial expression. Character traits: $traits.$mood " +
                "Reply with exactly one word from: $options.",
            "The character says: \"$spokenText\"",
            GenerationOptions(temperature = 0f, maxTokens = 5)
        ).mapCatching { reply ->
            val word = reply.uppercase()
            Expression.values().firstOrNull { word.contains(it.name) }
                ?: throw IllegalStateException("Model did not name an expression: $reply")
        }
    }

    /**
     * Has the model pick the expression for [text], shows it and animates the mouth for the line.
     */
    suspend fun syncWithSpeech(characterId: String, text: String): Result<Expression> {
        val expression = generateExpression(characterId, text).getOrElse { return Result.failure(it) }
        return setExpression(characterId, expression).map {
            triggerLipSync(characterId, text)
            expression
        }
    }

    /**
     * Reads the sentiment of the user's [message] with the model and updates [characterId]'s
     * emotional state and relationship (stored).
     */
    suspend fun observeUserMessage(characterId: String, message: String): Result<SentimentReading> {
        val engine = engines[characterId] ?: return Result.failure(IllegalArgumentException("Unknown character: $characterId"))
        return runCatching { engine.observe(message, sentiment) }.onSuccess { persist(engine) }
    }

    /**
     * Get character personality traits
     */
    fun getPersonalityTraits(characterId: String): Map<String, Float>? = engines[characterId]?.traits?.value

    /**
     * Sets a personality trait (clamped to 0-1) and stores it.
     */
    fun updatePersonalityTrait(
        characterId: String,
        trait: String,
        value: Float
    ): Result<Unit> {
        val engine = engines[characterId] ?: return Result.failure(IllegalArgumentException("Unknown character: $characterId"))
        engine.updateTrait(trait, value)
        persist(engine)
        return Result.success(Unit)
    }

    /** Suspends until every state change made so far is stored. */
    suspend fun flush() {
        if (stateDao == null) return
        val done = CompletableDeferred<Unit>()
        if (writes.trySend { done.complete(Unit) }.isSuccess) done.await()
    }

    private fun persist(engine: PersonalityEngine) {
        val dao = stateDao ?: return
        val entity = CharacterStateEntity(engine.characterId, json.encodeToString(engine.snapshot()), System.currentTimeMillis())
        writes.trySend { dao.upsert(entity) }
    }

    /**
     * Checks a reply of [characterId] before it is shown: Toga's replies must pass
     * [TogaEthics.check] (made by the model); other characters have no check.
     */
    suspend fun checkReply(characterId: String, userMessage: String, reply: String): Result<Unit> {
        if (characterId != TOGA_ID) return Result.success(Unit)
        val model = modelProvider().getOrElse { return Result.failure(it) }
        return TogaEthics.check(model, userMessage, reply)
    }

    /**
     * The characters, in menu order: Layla, Aria, Marcus, Ruby, Max and Himiko Toga.
     */
    fun getAvailableCharacters(): List<CharacterInfo> = engines.keys.mapNotNull { id ->
        characterSystem.getCharacter(id)?.let { CharacterInfo(it.id, it.name, DESCRIPTIONS[it.id] ?: it.personality) }
    }

    /**
     * The characters as chat characters. Each persona carries the character's current traits and
     * mood; each exchange updates the character's emotional state; Toga's replies must pass
     * [TogaEthics.check].
     */
    fun chatCharacters(): List<ChatCharacter> = getAvailableCharacters().map { info ->
        val engine = engines.getValue(info.id)
        ChatCharacter(
            id = info.id,
            name = info.name,
            description = info.description,
            persona = engine.chatPersona(),
            replyCheck = if (info.id == TOGA_ID) ChatCharacter.ReplyCheck { user, reply -> checkReply(info.id, user, reply) } else null,
            onExchange = { user, _ -> observeUserMessage(info.id, user) }
        )
    }

    /**
     * Load character animation model
     */
    private fun loadCharacterAnimation(characterId: String) {
        // Live2D assets are only marked loaded when they actually exist
        val dir = characterAssetsRoot?.resolve(characterId)
        characterAnimations[characterId] = Live2DAnimation(
            modelPath = dir?.resolve("model.moc3")?.path ?: "",
            texturesPath = dir?.resolve("textures")?.path ?: "",
            motionsPath = dir?.resolve("motions")?.path ?: "",
            isLoaded = dir?.resolve("model.moc3")?.isFile == true
        )
    }

    /**
     * Shows the expression on the avatar, and plays the matching Live2D motion if the character
     * has a Live2D model.
     */
    private fun triggerExpressionAnimation(characterId: String, expression: Expression) {
        animationSink?.showExpression(characterId, expression)
        val animation = characterAnimations[characterId] ?: return
        if (animation.isLoaded) {
            val motionFile = "${if (expression == Expression.NEUTRAL) "idle" else expression.name.lowercase()}.motion3.json"
            animationSink?.playMotion(characterId, File(animation.motionsPath, motionFile).path)
        }
    }

    /**
     * Trigger lip-sync animation
     */
    private fun triggerLipSync(characterId: String, text: String) {
        animationSink?.playLipSync(characterId, analyzePhonemes(text))
    }

    /** Stops background persistence after the pending writes. */
    fun shutdown() {
        writes.close()
    }

    companion object {
        /** Id of Himiko Toga. */
        const val TOGA_ID = "toga"

        private val CHARACTER_ORDER = listOf("assistant", "creative", "analyst", "friendly", "professional", TOGA_ID)

        private val DESCRIPTIONS = mapOf(
            "assistant" to "Helpful AI Assistant",
            "creative" to "Creative Companion",
            "analyst" to "Analytical Advisor",
            "friendly" to "Friendly Conversationalist",
            "professional" to "Professional Assistant",
            TOGA_ID to "Cheerful, chaotic companion (fictional, within ethical limits)"
        )

        /** Approximate mouth shapes: one keyframe per syllable-like vowel group (~120 ms each). */
        fun analyzePhonemes(text: String): List<Phoneme> =
            Regex("[^aeiouy\\s]*[aeiouy]+", RegexOption.IGNORE_CASE).findAll(text).map { Phoneme(it.value, 120L) }.toList()

        /** The engine personality for a [CharacterSystem] character. */
        private fun personalityOf(character: Character): PersonalityEngine.Personality {
            if (character.id == TOGA_ID) {
                return Personalities.TOGA.copy(
                    description = character.personality,
                    traits = character.traits.toMap(),
                    backstory = character.backstory,
                    speechPatterns = Personalities.TOGA.speechPatterns + listOfNotNull(character.voiceGuide[Register.STANDARD])
                )
            }
            val baseline = when (character.id) {
                "assistant" -> Personalities.LAYLA.emotionalRange
                "creative" -> PersonalityEngine.EmotionalRange(mapOf("happy" to 0.6f, "excited" to 0.6f, "neutral" to 0.3f), 0.7f, 0.85f)
                "analyst" -> PersonalityEngine.EmotionalRange(mapOf("neutral" to 0.7f, "happy" to 0.3f), 0.3f, 0.4f)
                "friendly" -> PersonalityEngine.EmotionalRange(mapOf("happy" to 0.7f, "excited" to 0.4f, "neutral" to 0.3f), 0.6f, 0.8f)
                else -> PersonalityEngine.EmotionalRange(mapOf("neutral" to 0.6f, "happy" to 0.4f), 0.3f, 0.5f)
            }
            return PersonalityEngine.Personality(
                name = character.name,
                description = character.personality,
                traits = character.traits.toMap(),
                speechPatterns = listOfNotNull(character.voiceGuide[Register.STANDARD]),
                emotionalRange = baseline,
                backstory = character.backstory,
                rules = listOf("Answer the user's actual message; be concise unless detail is asked for.")
            )
        }
    }
}

/**
 * Facial expressions of a character's avatar (the model picks one per line).
 */
enum class Expression {
    /** Calm, at rest. */
    NEUTRAL,
    /** Smiling. */
    HAPPY,
    /** Downcast. */
    SAD,
    /** Wide-eyed. */
    SURPRISED,
    /** Frowning, brows lowered. */
    ANGRY,
    /** Looking up, one brow raised. */
    THINKING,
    /** Puzzled. */
    CONFUSED
}

/**
 * The expression a character currently shows.
 */
data class ExpressionState(
    /** The expression. */
    val current: Expression,
    /** Strength 0-1. */
    val intensity: Float,
    /** How long the change animates, ms. */
    val transitionDuration: Long,
    /** When it was set, epoch milliseconds. */
    val timestamp: Long
)

/**
 * A character's Live2D model files (used only when the Live2D runtime is packaged).
 */
data class Live2DAnimation(
    /** Path of `model.moc3`. */
    val modelPath: String,
    /** Directory of the textures. */
    val texturesPath: String,
    /** Directory of the `.motion3.json` files. */
    val motionsPath: String,
    /** True when the model file exists. */
    val isLoaded: Boolean
)

/**
 * A selectable character.
 */
data class CharacterInfo(
    /** Character id. */
    val id: String,
    /** Display name. */
    val name: String,
    /** One-line description. */
    val description: String
)

/**
 * One lip-sync keyframe: a syllable-like sound and how long the mouth holds it.
 */
data class Phoneme(
    /** The letters of the sound. */
    val sound: String,
    /** Duration, ms. */
    val duration: Long
)
