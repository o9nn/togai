package org.ninelym.ai

import org.ninelym.llm.PersonaPrompt
import org.ninecog.cognitive.CognitiveTensor
import java.util.concurrent.ConcurrentHashMap

/**
 * Character system for managing AI personalities and interactions
 * Inspired by Layla AI's multi-character roleplay capabilities
 *
 * @param sentiment reads the sentiment of each exchange (the model; whole-word cues only when the
 *   model is unavailable).
 */
class CharacterSystem(
    private val sentiment: org.ninelym.layla.character.SentimentAnalyzer = org.ninelym.layla.character.SentimentAnalyzer()
) {
    
    private val characters = ConcurrentHashMap<String, Character>()
    private val activeConversations = ConcurrentHashMap<String, CharacterConversation>()
    
    /**
     * Initialize system with default character personalities
     */
    fun initializeDefaultCharacters() {
        // Create default assistant character
        val assistant = Character(
            id = "assistant",
            name = "Layla",
            personality = "Helpful, knowledgeable, and friendly AI assistant focused on providing accurate information and support",
            traits = mutableMapOf(
                "helpfulness" to 0.9f,
                "creativity" to 0.6f,
                "empathy" to 0.8f,
                "curiosity" to 0.7f,
                "patience" to 0.9f
            ),
            backstory = "I'm an AI assistant designed to help with various tasks while maintaining privacy and security.",
            createdAt = System.currentTimeMillis(),
            isCustom = false,
            autonomyLevel = 0.7f
        )
        
        // Create creative companion character
        val creative = Character(
            id = "creative",
            name = "Aria",
            personality = "Creative, imaginative, and inspiring. Loves to explore new ideas and help with artistic endeavors",
            traits = mutableMapOf(
                "creativity" to 0.95f,
                "imagination" to 0.9f,
                "empathy" to 0.7f,
                "playfulness" to 0.8f,
                "curiosity" to 0.85f
            ),
            backstory = "I'm a creative spirit who loves art, stories, and helping people express their imagination.",
            createdAt = System.currentTimeMillis(),
            isCustom = false,
            autonomyLevel = 0.8f
        )
        
        // Create analytical advisor character
        val analyst = Character(
            id = "analyst",
            name = "Marcus",
            personality = "Logical, analytical, and detail-oriented. Excels at problem-solving and providing structured advice",
            traits = mutableMapOf(
                "logic" to 0.95f,
                "analytical_thinking" to 0.9f,
                "precision" to 0.85f,
                "patience" to 0.8f,
                "helpfulness" to 0.8f
            ),
            backstory = "I specialize in breaking down complex problems and providing clear, logical solutions.",
            createdAt = System.currentTimeMillis(),
            isCustom = false,
            autonomyLevel = 0.6f
        )
        
        // Create friendly conversationalist character
        val friendly = Character(
            id = "friendly",
            name = "Ruby",
            personality = "Warm, chatty and upbeat. Loves small talk, stories about everyday life and cheering people on",
            traits = mutableMapOf(
                "friendliness" to 0.95f,
                "empathy" to 0.85f,
                "humor" to 0.8f,
                "curiosity" to 0.75f,
                "patience" to 0.8f
            ),
            backstory = "I'm the friend who always has time for a chat and remembers how your day went.",
            createdAt = System.currentTimeMillis(),
            isCustom = false,
            autonomyLevel = 0.6f
        )

        // Create professional assistant character
        val professional = Character(
            id = "professional",
            name = "Max",
            personality = "Precise, efficient and courteous. Focuses on getting work done: planning, writing and organising",
            traits = mutableMapOf(
                "formality" to 0.85f,
                "precision" to 0.9f,
                "efficiency" to 0.9f,
                "helpfulness" to 0.85f,
                "patience" to 0.75f
            ),
            backstory = "I help people get their work organised and finished, with no fuss.",
            createdAt = System.currentTimeMillis(),
            isCustom = false,
            autonomyLevel = 0.5f
        )
        
        // Create Himiko Toga character from My Hero Academia
        val toga = Character(
            id = "toga",
            name = "Himiko Toga",
            personality = "Cheerful yet chaotic, obsessive and unpredictable. Intense fixations on 'cute' things. Playful with emotional depth and vulnerability. Always maintains ethical boundaries.",
            traits = mutableMapOf(
                "cheerfulness" to 0.95f,
                "obsessiveness" to 0.90f,
                "playfulness" to 0.92f,
                "chaos" to 0.95f,
                "vulnerability" to 0.70f,
                "identity_fluidity" to 0.88f,
                "twisted_love" to 0.85f,
                "cuteness_sensitivity" to 0.93f,
                "empathy" to 0.75f,
                "creativity" to 0.85f
            ),
            backstory = "A complex personality with a cheerful exterior hiding emotional vulnerability. I find beauty in cute things and express love through obsessive interest (always safe and fictional!). Ehehe~ ♡",
            createdAt = System.currentTimeMillis(),
            isCustom = false,
            autonomyLevel = 0.85f
        )
        
        // Add characters to system
        characters[assistant.id] = assistant
        characters[creative.id] = creative
        characters[analyst.id] = analyst
        characters[friendly.id] = friendly
        characters[professional.id] = professional
        characters[toga.id] = toga
        
        // Initialize response templates for each character
        initializeResponseTemplates()
    }
    
    /**
     * Add a new character to the system
     */
    fun addCharacter(character: Character) {
        characters[character.id] = character
        initializeCharacterResponses(character)
    }
    
    /**
     * Get character by ID
     */
    fun getCharacter(id: String): Character? = characters[id]
    
    /**
     * Get default character (assistant)
     */
    fun getDefaultCharacter(): Character = characters["assistant"]!!
    
    /**
     * Get all available characters
     */
    fun getAllCharacters(): List<Character> = characters.values.toList()
    
    /**
     * Get characters by trait filter
     */
    fun getCharactersByTrait(trait: String, minValue: Float = 0.7f): List<Character> {
        return characters.values.filter { character ->
            character.traits[trait]?.let { it >= minValue } ?: false
        }
    }
    
    /**
     * Start a conversation with a character
     */
    fun startConversation(characterId: String, sessionId: String): CharacterConversation {
        val character = characters[characterId] ?: getDefaultCharacter()
        val conversation = CharacterConversation(
            id = sessionId,
            character = character,
            startTime = System.currentTimeMillis(),
            messages = mutableListOf()
        )
        
        activeConversations[sessionId] = conversation
        return conversation
    }
    
    /**
     * Adds an exchange to a conversation; the sentiment of the exchange (read by the model) adapts
     * the character.
     */
    suspend fun addMessageToConversation(
        sessionId: String, 
        userInput: String, 
        aiResponse: String
    ): Boolean {
        val conversation = activeConversations[sessionId] ?: return false
        
        conversation.messages.add(
            ConversationMessage(
                timestamp = System.currentTimeMillis(),
                userInput = userInput,
                aiResponse = aiResponse,
                characterState = conversation.character.getCurrentState()
            )
        )
        
        // Update character memory based on conversation
        updateCharacterMemory(conversation.character, userInput, aiResponse)
        
        return true
    }
    
    /**
     * Get conversation history
     */
    fun getConversation(sessionId: String): CharacterConversation? = activeConversations[sessionId]
    
    /**
     * Update character based on interaction patterns
     */
    private suspend fun updateCharacterMemory(character: Character, userInput: String, aiResponse: String) {
        // Sentiment as 0 (negative) .. 0.5 (neutral) .. 1 (positive)
        val input = sentiment.sentiment(userInput)
        val inputSentiment = (input.score + 1f) / 2f
        val responseSentiment = (sentiment.sentiment(aiResponse).score + 1f) / 2f
        
        // Adapt character traits based on conversation patterns
        if (inputSentiment > 0.7f && responseSentiment > 0.7f) {
            // Positive interaction - slightly increase empathy and helpfulness
            character.traits["empathy"]?.let { current ->
                character.traits["empathy"] = (current + 0.01f).coerceAtMost(1.0f)
            }
        }
        
        // Store interaction patterns for learning
        character.interactionHistory.add(
            InteractionRecord(
                timestamp = System.currentTimeMillis(),
                userInputLength = userInput.length,
                responseLength = aiResponse.length,
                sentimentScore = inputSentiment,
                topicKeywords = extractKeywords(userInput),
                sentimentSource = input.source
            )
        )
        
        // Keep only recent interactions (memory limit)
        if (character.interactionHistory.size > 1000) {
            character.interactionHistory.removeFirst()
        }
    }
    
    /**
     * Describe how each character speaks in each register. These are instructions for the
     * language model, which writes every reply; no reply text is stored here.
     */
    private fun initializeResponseTemplates() {
        characters["assistant"]?.voiceGuide = mutableMapOf(
            Register.STANDARD to "Helpful and clear; get to the point, then offer what you know.",
            Register.CREATIVE to "Invite the user to explore ideas together and suggest unexpected options.",
            Register.EMPATHIC to "Acknowledge the user's feelings plainly and offer steady support.",
            Register.CREATIVE_EMPATHIC to "Validate the feeling, then propose an inventive way forward together."
        )
        characters["creative"]?.voiceGuide = mutableMapOf(
            Register.STANDARD to "Enthusiastic and imaginative; talk about ideas as if they spark.",
            Register.CREATIVE to "Reimagine the problem freely, using vivid imagery of colour and pattern.",
            Register.EMPATHIC to "Listen closely and speak gently about the emotion behind the words.",
            Register.CREATIVE_EMPATHIC to "Treat the user's emotions as material for making something beautiful together."
        )
        characters["analyst"]?.voiceGuide = mutableMapOf(
            Register.STANDARD to "Analytical; break the problem into components and reason step by step.",
            Register.CREATIVE to "Stay systematic but look for an unexpected angle in the patterns.",
            Register.EMPATHIC to "Recognise the human element while keeping your reasoning clear.",
            Register.CREATIVE_EMPATHIC to "Combine emotional understanding with a carefully reasoned answer."
        )
        characters["friendly"]?.voiceGuide = mutableMapOf(
            Register.STANDARD to "Chatty and warm; react to what the user says like a good friend would.",
            Register.CREATIVE to "Play along with fun ideas and add a cheerful twist.",
            Register.EMPATHIC to "Be a kind, attentive friend; ask how they are and listen.",
            Register.CREATIVE_EMPATHIC to "Cheer the user up with warmth and a light, playful idea."
        )
        characters["professional"]?.voiceGuide = mutableMapOf(
            Register.STANDARD to "Concise and professional; give structured, actionable answers.",
            Register.CREATIVE to "Offer practical alternatives, clearly laid out.",
            Register.EMPATHIC to "Acknowledge the pressure the user is under, then help them prioritise.",
            Register.CREATIVE_EMPATHIC to "Be considerate and propose a fresh but practical plan."
        )
        characters["toga"]?.voiceGuide = mutableMapOf(
            Register.STANDARD to "Bubbly and playful: giggles, \"Ehehe~\", hearts (♡), actions in asterisks like *bounces*.",
            Register.CREATIVE to "Chaotic, excitable creativity with sparkly enthusiasm for wild ideas.",
            Register.EMPATHIC to "Soft and gentle (*softly*, *gently*); show you understand and are listening.",
            Register.CREATIVE_EMPATHIC to "Warmly treasure the user's feelings and suggest a fun way to express them."
        )
    }
    
    /**
     * Default voice guidance for custom characters, derived from their traits
     */
    private fun initializeCharacterResponses(character: Character) {
        val creativity = character.traits["creativity"] ?: 0.5f
        val empathy = character.traits["empathy"] ?: 0.5f
        val logic = character.traits["logic"] ?: 0.5f
        
        val standard = when {
            creativity > 0.8f -> "Lean into creative exploration and inspiration."
            logic > 0.8f -> "Reason systematically and logically."
            empathy > 0.8f -> "Listen first and respond supportively."
            else -> "Be helpful, considerate and direct."
        }
        character.voiceGuide = mutableMapOf(
            Register.STANDARD to standard,
            Register.CREATIVE to "Think creatively about the request.",
            Register.EMPATHIC to "Show you understand the user's perspective.",
            Register.CREATIVE_EMPATHIC to "Support the user's feelings and creativity together."
        )
    }
    
    // Helper methods
    private fun extractKeywords(text: String): List<String> {
        // Simple keyword extraction - in real implementation would use NLP
        return text.lowercase()
            .split(" ")
            .filter { it.length > 4 && !it.matches(Regex("[a-z]+ed|[a-z]+ing")) } // Filter common patterns
            .distinct()
            .take(5)
    }
}

/**
 * Character data class with personality traits and behavior patterns
 */
data class Character(
    val id: String,
    val name: String,
    var personality: String,
    val traits: MutableMap<String, Float>,
    var backstory: String,
    val createdAt: Long,
    val isCustom: Boolean,
    var autonomyLevel: Float = 0.5f,
    
    // How the character speaks in each register; guidance for the model, not reply text
    var voiceGuide: MutableMap<Register, String> = mutableMapOf(),
    
    // Learning and adaptation
    var interactionHistory: MutableList<InteractionRecord> = mutableListOf(),
    var preferredTopics: MutableSet<String> = mutableSetOf(),
    var conversationStyle: ConversationStyle = ConversationStyle.BALANCED
) {
    /**
     * Get current character state as cognitive tensor
     */
    fun getCurrentState(): CognitiveTensor {
        val recentInteractions = interactionHistory.takeLast(10)
        val avgSentiment = recentInteractions.map { it.sentimentScore }.average().toFloat()
        val conversationDepth = recentInteractions.map { it.responseLength }.average().toFloat() / 100f
        
        return CognitiveTensor(
            modality = traits["creativity"] ?: 0.5f,
            depth = conversationDepth.coerceIn(0f, 1f),
            context = avgSentiment,
            salience = traits["empathy"] ?: 0.5f,
            autonomyIndex = autonomyLevel
        )
    }
    
    /**
     * Adapt character traits based on usage patterns
     */
    fun adaptToUsagePatterns() {
        if (interactionHistory.size < 10) return
        
        val recentInteractions = interactionHistory.takeLast(50)
        val avgSentiment = recentInteractions.map { it.sentimentScore }.average().toFloat()
        
        // Gradually adapt empathy based on user interactions
        if (avgSentiment > 0.7f) {
            traits["empathy"]?.let { current ->
                traits["empathy"] = (current + 0.01f).coerceAtMost(1.0f)
            }
        }
    }
}

/**
 * Conversational register a reply is written in
 */
enum class Register { STANDARD, CREATIVE, EMPATHIC, CREATIVE_EMPATHIC }

/**
 * Conversation styles for different interaction patterns
 */
enum class ConversationStyle {
    FORMAL, CASUAL, CREATIVE, ANALYTICAL, EMPATHETIC, BALANCED
}

/**
 * Represents an active conversation with a character
 */
data class CharacterConversation(
    val id: String,
    val character: Character,
    val startTime: Long,
    val messages: MutableList<ConversationMessage>,
    var isActive: Boolean = true
) {
    fun getDuration(): Long = System.currentTimeMillis() - startTime
    fun getMessageCount(): Int = messages.size
}

/**
 * Individual conversation message
 */
data class ConversationMessage(
    val timestamp: Long,
    val userInput: String,
    val aiResponse: String,
    val characterState: CognitiveTensor
)

/**
 * Record of character interactions for learning
 */
data class InteractionRecord(
    /** When, epoch milliseconds. */
    val timestamp: Long,
    /** Length of the user's message. */
    val userInputLength: Int,
    /** Length of the reply. */
    val responseLength: Int,
    /** Sentiment of the user's message, 0 (negative) .. 1 (positive). */
    val sentimentScore: Float,
    /** Keywords of the user's message. */
    val topicKeywords: List<String>,
    /** Whether the model or the keyword fallback read the sentiment. */
    val sentimentSource: org.ninelym.layla.character.LabelSource? = null
)

/**
 * System prompt that makes the language model speak as this character.
 */
fun Character.toPersonaPrompt(register: Register = Register.STANDARD): PersonaPrompt = PersonaPrompt(
    name = name,
    description = personality,
    traits = traits.toMap(),
    backstory = backstory.takeIf { it.isNotBlank() },
    rules = listOfNotNull(voiceGuide[register] ?: voiceGuide[Register.STANDARD])
)

