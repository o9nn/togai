package org.ninelym.layla.chat

import org.ninelym.layla.inference.LaylaInferenceService
import org.ninelym.layla.inference.InferenceParameters
import org.ninelym.llm.ChatMessage
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import java.util.UUID

/**
 * Chat Service
 *
 * Manages chat conversations with Layla and the other characters ([ChatCharacter]).
 *
 * - Each conversation is its own context: a reply is generated from that conversation's messages
 *   only (via [LaylaInferenceService.generate]), so deleting or clearing messages changes what the
 *   model sees next, and nothing leaks between conversations.
 * - Replies stream into the conversation as the model produces them; a failed reply stays in the
 *   conversation as a message in the [MessageState.ERROR] state carrying the model's error.
 * - With a [dao], conversations and messages are persisted in [ChatDatabase]: they are loaded when
 *   the service is created and every change is written in order. Without one (plain JVM use and
 *   tests) conversations live in memory only.
 */
class ChatService(
    private val inferenceService: LaylaInferenceService,
    private val dao: ChatDao? = null,
    /** The characters conversations can be held with; read each time so late-loaded traits apply. */
    private val characterCatalog: () -> List<ChatCharacter> = { listOf(ChatCharacter.LAYLA) },
    /**
     * Extra context for the model about the user's new message (e.g. relevant saved memories),
     * appended to the system prompt; null or blank adds nothing. A failing lookup is logged and the
     * reply goes ahead without it.
     */
    private val promptContext: suspend (userMessage: String) -> String? = { null }
) {

    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())

    private val _conversations = MutableStateFlow<Map<String, Conversation>>(emptyMap())
    val conversations: StateFlow<Map<String, Conversation>> = _conversations

    private val _activeConversationId = MutableStateFlow<String?>(null)
    val activeConversationId: StateFlow<String?> = _activeConversationId

    private val _generating = MutableStateFlow<Set<String>>(emptySet())

    /** Ids of the conversations whose reply is being generated right now. */
    val generating: StateFlow<Set<String>> = _generating

    /** Persistence work, applied strictly in submission order by one consumer. */
    private val writes = Channel<suspend () -> Unit>(Channel.UNLIMITED)
    private val loaded = CompletableDeferred<Unit>()

    /** Why loading the stored conversations failed, or null. */
    @Volatile
    var loadError: Throwable? = null
        private set

    init {
        if (dao == null) {
            loaded.complete(Unit)
        } else {
            scope.launch(Dispatchers.IO) {
                try {
                    loadStored(dao)
                } catch (e: Exception) {
                    loadError = e
                } finally {
                    loaded.complete(Unit)
                }
                for (write in writes) {
                    try { write() } catch (e: CancellationException) { throw e } catch (e: Exception) {
                        android.util.Log.e("ChatService", "Failed to persist chat change", e)
                    }
                }
            }
        }
    }

    /** The characters available for conversations. */
    val characters: List<ChatCharacter> get() = characterCatalog().ifEmpty { listOf(ChatCharacter.LAYLA) }

    /** The character with [characterId], or the default character if it no longer exists. */
    fun character(characterId: String): ChatCharacter =
        characters.firstOrNull { it.id == characterId } ?: characters.first()

    /** Suspends until the stored conversations have been loaded (immediate without a database). */
    suspend fun awaitLoaded() = loaded.await()

    /** Suspends until every change made so far has been written to the database. */
    suspend fun flush() {
        if (dao == null) return
        val done = CompletableDeferred<Unit>()
        writes.send { done.complete(Unit) }
        done.await()
    }

    /**
     * Create a new conversation with [characterId] (the default character if omitted) and make it
     * the active conversation.
     */
    fun createConversation(title: String = "New Chat", characterId: String = ChatCharacter.DEFAULT_ID): String {
        val conversationId = UUID.randomUUID().toString()
        val conversation = Conversation(
            id = conversationId,
            title = title,
            createdAt = System.currentTimeMillis(),
            messages = emptyList(),
            characterId = characterId
        )

        _conversations.update { it + (conversationId to conversation) }
        _activeConversationId.value = conversationId
        persist { upsertConversation(conversation.toEntity()) }

        return conversationId
    }

    /**
     * Get a specific conversation
     */
    fun getConversation(conversationId: String): Conversation? {
        return _conversations.value[conversationId]
    }

    /**
     * Set active conversation
     */
    fun setActiveConversation(conversationId: String) {
        if (_conversations.value.containsKey(conversationId)) {
            _activeConversationId.value = conversationId
        }
    }

    /** Renames a conversation; false if it doesn't exist or [title] is blank. */
    fun renameConversation(conversationId: String, title: String): Boolean {
        if (title.isBlank()) return false
        return updateConversation(conversationId, persistConversation = true) {
            it.copy(title = title.trim(), updatedAt = System.currentTimeMillis())
        }
    }

    /** Changes the character a conversation is held with; later replies use its persona. */
    fun setConversationCharacter(conversationId: String, characterId: String): Boolean {
        if (characters.none { it.id == characterId }) return false
        return updateConversation(conversationId, persistConversation = true) {
            it.copy(characterId = characterId, updatedAt = System.currentTimeMillis())
        }
    }

    /**
     * Send a message in the active conversation; returns the character's reply message
     */
    suspend fun sendMessage(
        text: String,
        parameters: InferenceParameters = InferenceParameters.default()
    ): Result<Message> {
        val conversationId = _activeConversationId.value
            ?: return Result.failure(IllegalStateException("No active conversation"))

        return sendMessage(conversationId, text, parameters)
    }

    /**
     * Starts sending [text] in a conversation without waiting for the reply: the reply is generated
     * in this service's own scope, so it continues when the screen that asked for it goes away.
     * The conversation is marked in [generating] before this returns. Returns false if the
     * conversation doesn't exist, [text] is blank, or a reply is already being generated in it.
     */
    fun submitMessage(
        conversationId: String,
        text: String,
        parameters: InferenceParameters = InferenceParameters.default()
    ): Boolean {
        if (text.isBlank() || !_conversations.value.containsKey(conversationId)) return false
        if (!markGenerating(conversationId)) return false
        scope.launch {
            try {
                generateReply(conversationId, text, parameters)
            } finally {
                _generating.update { it - conversationId }
            }
        }
        return true
    }

    /**
     * Send a message in a specific conversation. The user's message and the model's reply are both
     * added to the conversation; the returned message is the reply, whose content is the model's text.
     * The model sees this conversation's messages (and the conversation's character) only.
     */
    suspend fun sendMessage(
        conversationId: String,
        text: String,
        parameters: InferenceParameters = InferenceParameters.default()
    ): Result<Message> {
        if (!_conversations.value.containsKey(conversationId)) {
            return Result.failure(IllegalArgumentException("Conversation not found"))
        }
        if (!markGenerating(conversationId)) {
            return Result.failure(IllegalStateException("A reply is already being generated in this conversation"))
        }
        return try {
            generateReply(conversationId, text, parameters)
        } finally {
            _generating.update { it - conversationId }
        }
    }

    private fun markGenerating(conversationId: String): Boolean {
        var added = false
        _generating.update { current ->
            if (conversationId in current) { added = false; current } else { added = true; current + conversationId }
        }
        return added
    }

    private suspend fun generateReply(
        conversationId: String,
        text: String,
        parameters: InferenceParameters
    ): Result<Message> = withContext(Dispatchers.Default) {
        val conversation = _conversations.value[conversationId]
            ?: return@withContext Result.failure(IllegalArgumentException("Conversation not found"))

        val userMessage = Message(
            id = UUID.randomUUID().toString(),
            conversationId = conversationId,
            role = MessageRole.USER,
            content = text,
            timestamp = System.currentTimeMillis(),
            state = MessageState.SENT
        )
        // The model's context: this conversation's earlier exchanges plus the new message
        val history = contextOf(conversation.messages) + ChatMessage.user(text)

        val assistantMessageId = UUID.randomUUID().toString()
        val assistantMessage = Message(
            id = assistantMessageId,
            conversationId = conversationId,
            role = MessageRole.ASSISTANT,
            content = "",
            timestamp = maxOf(System.currentTimeMillis(), userMessage.timestamp + 1),
            state = MessageState.GENERATING
        )
        updateConversation(conversationId, persistConversation = true) { conv ->
            conv.copy(messages = conv.messages + userMessage + assistantMessage, updatedAt = System.currentTimeMillis())
        }
        persist { upsertMessage(userMessage.toEntity()); upsertMessage(assistantMessage.toEntity()) }

        val character = character(conversation.characterId)
        val basePrompt = parameters.systemPrompt ?: character.persona.system()
        val extraContext = try {
            promptContext(text)?.takeIf { it.isNotBlank() }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            java.util.logging.Logger.getLogger("ChatService").warning("Prompt context lookup failed: ${e.message}")
            null
        }
        val systemPrompt = if (extraContext == null) basePrompt else "$basePrompt\n\n$extraContext"
        val streamed = StringBuilder()
        val inferenceResult = try {
            inferenceService.generate(history, parameters.copy(systemPrompt = systemPrompt)) { token ->
                val soFar = synchronized(streamed) { streamed.append(token); streamed.toString() }
                // A reply that must pass the character's check is shown only once it has passed
                if (character.replyCheck == null) {
                    updateMessage(conversationId, assistantMessageId, persist = false) { it.copy(content = soFar) }
                }
            }
        } catch (e: CancellationException) {
            updateMessage(conversationId, assistantMessageId) {
                it.copy(state = MessageState.ERROR, error = "Generation was cancelled")
            }
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }

        // The character's check (e.g. Toga's ethical constraints) must approve the reply
        val checked = inferenceResult.mapCatching { response ->
            character.replyCheck?.check(text, response.text)?.getOrThrow()
            response
        }

        checked.fold(
            onSuccess = { response ->
                character.onExchange?.let { hook ->
                    scope.launch {
                        try { hook(text, response.text) } catch (e: CancellationException) { throw e } catch (e: Exception) {
                            android.util.Log.w("ChatService", "Character update after reply failed", e)
                        }
                    }
                }
                val final = updateMessage(conversationId, assistantMessageId) { msg ->
                    msg.copy(content = response.text, state = MessageState.SENT, error = null, inferenceTimeMs = response.inferenceTimeMs)
                }
                Result.success(final ?: assistantMessage.copy(content = response.text, state = MessageState.SENT))
            },
            onFailure = { error ->
                val withheld = inferenceResult.isSuccess
                updateMessage(conversationId, assistantMessageId) { msg ->
                    // A reply the character's check rejected is not shown
                    msg.copy(
                        content = if (withheld) "" else msg.content,
                        state = MessageState.ERROR,
                        error = error.message ?: error.javaClass.simpleName
                    )
                }
                Result.failure(error)
            }
        )
    }

    /**
     * The model context for a conversation's [messages]: user messages and completed assistant
     * replies. Failed or unfinished replies are not context.
     */
    internal fun contextOf(messages: List<Message>): List<ChatMessage> = messages.mapNotNull { msg ->
        when {
            msg.role == MessageRole.USER -> ChatMessage.user(msg.content)
            msg.role == MessageRole.ASSISTANT && msg.state == MessageState.SENT && msg.content.isNotBlank() ->
                ChatMessage.assistant(msg.content)
            else -> null
        }
    }

    /**
     * Delete a message; it is no longer part of the conversation's context.
     */
    fun deleteMessage(conversationId: String, messageId: String): Boolean {
        val conversation = _conversations.value[conversationId] ?: return false
        if (conversation.messages.none { it.id == messageId }) return false

        updateConversation(conversationId, persistConversation = true) { conv ->
            conv.copy(messages = conv.messages.filter { it.id != messageId }, updatedAt = System.currentTimeMillis())
        }
        persist { deleteMessage(messageId) }
        return true
    }

    /**
     * Clear conversation history; the next reply starts from an empty context.
     */
    fun clearConversation(conversationId: String): Boolean {
        val cleared = updateConversation(conversationId, persistConversation = true) { conv ->
            conv.copy(messages = emptyList(), updatedAt = System.currentTimeMillis())
        }
        if (cleared) persist { deleteMessages(conversationId) }
        return cleared
    }

    /**
     * Delete a conversation
     */
    fun deleteConversation(conversationId: String): Boolean {
        var removed = false
        _conversations.update { current ->
            removed = conversationId in current
            current - conversationId
        }
        if (!removed) return false
        persist { deleteConversation(conversationId) }

        // Clear active conversation if it was deleted
        _activeConversationId.compareAndSet(conversationId, null)
        return true
    }

    /**
     * Get all conversations sorted by update time
     */
    fun getAllConversations(): List<Conversation> {
        return _conversations.value.values
            .sortedByDescending { it.updatedAt ?: it.createdAt }
    }

    /**
     * Shutdown the service
     */
    fun shutdown() {
        writes.close()
        scope.cancel()
    }

    // Private helper methods

    private suspend fun loadStored(dao: ChatDao) {
        val byConversation = dao.messages().map { it.toMessage() }.groupBy { it.conversationId }
        val stored = dao.conversations().associate { entity ->
            // A reply that was still generating when the app stopped will never finish
            val messages = byConversation[entity.id].orEmpty().map { msg ->
                if (msg.state == MessageState.GENERATING || msg.state == MessageState.SENDING) {
                    msg.copy(state = MessageState.ERROR, error = "Interrupted: the app stopped before the reply finished")
                        .also { dao.upsertMessage(it.toEntity()) }
                } else msg
            }
            entity.id to Conversation(
                id = entity.id,
                title = entity.title,
                createdAt = entity.createdAt,
                updatedAt = entity.updatedAt,
                messages = messages,
                characterId = entity.characterId
            )
        }
        // Conversations created before loading finished are kept
        _conversations.update { stored + it }
    }

    private fun persist(write: suspend ChatDao.() -> Unit) {
        val target = dao ?: return
        writes.trySend { target.write() }
    }

    private fun updateConversation(
        conversationId: String,
        persistConversation: Boolean = false,
        update: (Conversation) -> Conversation
    ): Boolean {
        var updated: Conversation? = null
        _conversations.update { current ->
            val conversation = current[conversationId] ?: return@update current.also { updated = null }
            val next = update(conversation)
            updated = next
            current + (conversationId to next)
        }
        val result = updated ?: return false
        if (persistConversation) persist { upsertConversation(result.toEntity()) }
        return true
    }

    /** Updates a message in memory (and in the database when [persist]); returns the new message. */
    private fun updateMessage(
        conversationId: String,
        messageId: String,
        persist: Boolean = true,
        update: (Message) -> Message
    ): Message? {
        var changed: Message? = null
        updateConversation(conversationId) { conv ->
            conv.copy(messages = conv.messages.map { msg ->
                if (msg.id == messageId) update(msg).also { changed = it } else msg
            })
        }
        val message = changed ?: return null
        if (persist) persist { upsertMessage(message.toEntity()) }
        return message
    }
}

/**
 * Conversation model
 */
data class Conversation(
    val id: String,
    val title: String,
    val createdAt: Long,
    val updatedAt: Long? = null,
    val messages: List<Message>,
    /** Id of the [ChatCharacter] the conversation is held with. */
    val characterId: String = ChatCharacter.DEFAULT_ID
)

/**
 * Message model
 */
data class Message(
    val id: String,
    val conversationId: String,
    val role: MessageRole,
    val content: String,
    val timestamp: Long,
    val state: MessageState = MessageState.SENT,
    val error: String? = null,
    val inferenceTimeMs: Long? = null
)

/**
 * Message role
 */
enum class MessageRole {
    USER,
    ASSISTANT,
    SYSTEM
}

/**
 * Message state
 */
enum class MessageState {
    SENDING,
    SENT,
    GENERATING,
    ERROR
}
