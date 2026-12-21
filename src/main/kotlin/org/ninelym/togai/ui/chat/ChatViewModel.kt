package org.ninelym.togai.ui.chat

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelProvider.AndroidViewModelFactory.Companion.APPLICATION_KEY
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import org.ninelym.layla.chat.ChatCharacter
import org.ninelym.layla.chat.ChatService
import org.ninelym.layla.chat.Conversation
import org.ninelym.togai.TogaiApplication
import org.ninelym.togai.service.AIInferenceService

/**
 * State and actions of the chat screen, backed by the app's [ChatService].
 *
 * @param keepAlive called after a message is submitted, to keep the app running until the reply is
 *   finished (the app starts [AIInferenceService]).
 */
class ChatViewModel(
    private val chat: ChatService,
    /** Exports and shares conversations; null hides nothing but makes sharing fail. */
    private val sharing: org.ninelym.layla.sharing.SharingService? = null,
    /** Speech-to-text for the microphone button; null makes voice input fail. */
    private val voice: org.ninelym.layla.voice.VoiceInputService? = null,
    private val keepAlive: () -> Unit
) : ViewModel() {

    private val _openConversationId = MutableStateFlow<String?>(null)

    /** The conversation shown in full, or null when the conversation list is shown. */
    val openConversationId: StateFlow<String?> = _openConversationId.asStateFlow()

    private val _loaded = MutableStateFlow(false)

    /** True once the stored conversations have been loaded. */
    val loaded: StateFlow<Boolean> = _loaded.asStateFlow()

    private val _loadError = MutableStateFlow<String?>(null)

    /** Why the stored conversations could not be loaded, if they couldn't. */
    val loadError: StateFlow<String?> = _loadError.asStateFlow()

    /** All conversations, most recently changed first. */
    val conversations: StateFlow<List<Conversation>> = chat.conversations
        .map { all -> all.values.sortedByDescending { it.updatedAt ?: it.createdAt } }
        .stateIn(viewModelScope, SharingStarted.Eagerly, chat.getAllConversations())

    /** The open conversation, with its messages as they stream in. */
    val openConversation: StateFlow<Conversation?> = combine(chat.conversations, _openConversationId) { all, id ->
        id?.let { all[it] }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /** Ids of conversations whose reply is being generated. */
    val generating: StateFlow<Set<String>> = chat.generating

    private val _notice = MutableStateFlow<String?>(null)

    /** A failure of sharing or voice input, or null. */
    val notice: StateFlow<String?> = _notice.asStateFlow()

    private val _recording = MutableStateFlow<String?>(null)

    /** Id of the voice recording in progress, or null. */
    val recording: StateFlow<String?> = _recording.asStateFlow()

    private val _transcribing = MutableStateFlow(false)

    /** True while a recording is being transcribed. */
    val transcribing: StateFlow<Boolean> = _transcribing.asStateFlow()

    /** Exports [conversationId] as [format] and opens the share sheet with it. */
    fun share(conversationId: String, format: org.ninelym.layla.sharing.ExportFormat) {
        viewModelScope.launch {
            val service = sharing ?: return@launch run { _notice.value = "Sharing is not available" }
            service.shareConversation(conversationId, format).onFailure { _notice.value = "Sharing failed: ${it.message}" }
        }
    }

    /** Starts recording the microphone (needs RECORD_AUDIO). */
    fun startVoice() {
        if (_recording.value != null || _transcribing.value) return
        viewModelScope.launch {
            val service = voice ?: return@launch run { _notice.value = "Voice input is not available" }
            service.initialize()
                .mapCatching { service.startRecording(java.util.Locale.getDefault().toLanguageTag()).getOrThrow() }
                .onSuccess { _recording.value = it }
                .onFailure { _notice.value = "Voice input failed: ${it.message}" }
        }
    }

    /** Stops recording and passes the transcription to [onText]. */
    fun stopVoice(onText: (String) -> Unit) {
        val session = _recording.value ?: return
        val service = voice ?: return
        _recording.value = null
        _transcribing.value = true
        viewModelScope.launch {
            try {
                service.stopRecording(session)
                    .onSuccess { onText(it.text) }
                    .onFailure { _notice.value = "Voice input failed: ${it.message}" }
            } finally {
                _transcribing.value = false
            }
        }
    }

    /** Clears [notice]. */
    fun dismissNotice() {
        _notice.value = null
    }

    /** Characters a conversation can be held with. */
    val characters: List<ChatCharacter> get() = chat.characters

    init {
        viewModelScope.launch {
            chat.awaitLoaded()
            _loadError.value = chat.loadError?.let { "Saved conversations could not be loaded: ${it.message}" }
            _loaded.value = true
        }
    }

    /** The character a conversation is held with. */
    fun characterOf(conversation: Conversation): ChatCharacter = chat.character(conversation.characterId)

    /** Creates a conversation with [characterId] and opens it. */
    fun newConversation(title: String, characterId: String) {
        val id = chat.createConversation(title.ifBlank { "New chat" }, characterId)
        _openConversationId.value = id
    }

    /** Shows a conversation in full. */
    fun open(conversationId: String) {
        chat.setActiveConversation(conversationId)
        _openConversationId.value = conversationId
    }

    /** Returns to the conversation list. */
    fun close() {
        _openConversationId.value = null
    }

    /** Renames a conversation. */
    fun rename(conversationId: String, title: String) = chat.renameConversation(conversationId, title)

    /** Deletes a conversation (closing it if open). */
    fun delete(conversationId: String) {
        chat.deleteConversation(conversationId)
        if (_openConversationId.value == conversationId) _openConversationId.value = null
    }

    /** Changes the character of a conversation. */
    fun setCharacter(conversationId: String, characterId: String) = chat.setConversationCharacter(conversationId, characterId)

    /** Empties a conversation. */
    fun clear(conversationId: String) = chat.clearConversation(conversationId)

    /** Deletes one message. */
    fun deleteMessage(conversationId: String, messageId: String) = chat.deleteMessage(conversationId, messageId)

    /**
     * Sends [text] in the open conversation. The reply streams into the conversation; a failure
     * shows as an error on the reply. Returns false if nothing was sent.
     */
    fun send(text: String): Boolean {
        val id = _openConversationId.value ?: return false
        val sent = chat.submitMessage(id, text.trim())
        if (sent) keepAlive()
        return sent
    }

    companion object {
        /** Creates the view model from the app's service container. */
        val Factory: ViewModelProvider.Factory = viewModelFactory {
            initializer {
                val app = this[APPLICATION_KEY] as TogaiApplication
                ChatViewModel(app.layla.chatService, app.layla.sharingService, app.layla.voiceInputService) { AIInferenceService.start(app) }
            }
        }
    }
}
