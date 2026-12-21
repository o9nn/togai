package org.ninelym.togai.ui.avatar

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
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.ninelym.layla.character.AvatarAnimator
import org.ninelym.layla.character.AvatarState
import org.ninelym.layla.character.CharacterInfo
import org.ninelym.layla.character.EnhancedCharacterService
import org.ninelym.layla.character.LabelSource
import org.ninelym.layla.voice.VoiceOutputService
import org.ninelym.togai.TogaiApplication
import org.ninelym.togai.character.PersonalityEngine

/** One line of the conversation on the Avatar screen. */
data class AvatarLine(
    /** True for the user's lines. */
    val fromUser: Boolean,
    /** The text. */
    val text: String
)

/**
 * State and actions of the Avatar screen: the chosen character's animated avatar, its emotional
 * state, and a short spoken conversation. The character's replies are written by the model; the
 * model also picks the expression; the reply is spoken with the character's voice and the mouth
 * follows the playback loudness (or text-timed lip sync when loudness can't be measured).
 */
class AvatarViewModel(
    private val characters: EnhancedCharacterService,
    private val animator: AvatarAnimator,
    private val voice: VoiceOutputService
) : ViewModel() {

    /** The selectable characters. */
    val available: List<CharacterInfo> = characters.getAvailableCharacters()

    private val _selected = MutableStateFlow(available.first().id)

    /** The character shown. */
    val selected: StateFlow<String> = _selected.asStateFlow()

    /** Expression and text-timed lip sync of the avatar. */
    val avatar: StateFlow<AvatarState> = animator.state

    /** How far the mouth is open: measured speech loudness while TTS plays, else text-timed lip sync. */
    val mouthOpen: StateFlow<Float> = combine(animator.state, voice.outputLevel, voice.speaking) { state, level, speaking ->
        if (speaking && voice.outputLevelAvailable) level else state.lipSync
    }.stateIn(viewModelScope, SharingStarted.Eagerly, 0f)

    /** The selected character's emotional state. */
    val emotion: StateFlow<PersonalityEngine.EmotionalState?> = _selected
        .flatMapLatest { id -> characters.personality(id)?.emotionalState ?: flowOf(null) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    private val _lines = MutableStateFlow<Map<String, List<AvatarLine>>>(emptyMap())

    /** The conversation on this screen, per character. */
    val lines: StateFlow<Map<String, List<AvatarLine>>> = _lines.asStateFlow()

    private val _busy = MutableStateFlow(false)

    /** True while the character is answering. */
    val busy: StateFlow<Boolean> = _busy.asStateFlow()

    private val _note = MutableStateFlow<String?>(null)

    /** A failure or notice (e.g. that the mood was read without the model), or null. */
    val note: StateFlow<String?> = _note.asStateFlow()

    private val _speakAloud = MutableStateFlow(true)

    /** Whether replies are spoken. */
    val speakAloud: StateFlow<Boolean> = _speakAloud.asStateFlow()

    init {
        viewModelScope.launch {
            characters.initialize()
            voice.initialize().onFailure { _speakAloud.value = false; _note.value = "Speech unavailable: ${it.message}" }
        }
        select(_selected.value)
    }

    /** Shows another character. */
    fun select(characterId: String) {
        _selected.value = characterId
        animator.show(characterId)
        characters.setActiveCharacter(characterId)
    }

    /** Turns speaking replies on or off. */
    fun setSpeakAloud(on: Boolean) {
        _speakAloud.value = on
        if (!on) voice.stop()
    }

    /** Says [message] to the selected character, who answers (model-written), reacts and speaks. */
    fun talk(message: String) {
        val text = message.trim()
        if (text.isEmpty() || _busy.value) return
        val id = _selected.value
        val engine = characters.personality(id) ?: return
        _busy.value = true
        _note.value = null
        val history = _lines.value[id].orEmpty()
        _lines.update { it + (id to (history + AvatarLine(true, text))) }
        viewModelScope.launch {
            try {
                characters.observeUserMessage(id, text).getOrNull()?.let { reading ->
                    if (reading.source == LabelSource.LEXICAL_FALLBACK) _note.value = "Mood read from keywords: the model was unavailable"
                }
                val reply = engine.generateResponse(
                    PersonalityEngine.ResponseContext(text, history.takeLast(10).map { it.text })
                ).getOrThrow()
                // Toga's ethical constraints are checked by the model before the reply is shown
                characters.checkReply(id, text, reply).getOrThrow()
                _lines.update { it + (id to (it[id].orEmpty() + AvatarLine(false, reply))) }
                characters.generateExpression(id, reply)
                    .onSuccess { characters.setExpression(id, it) }
                    .onFailure { _note.value = "Expression: ${it.message}" }
                val lipSync = EnhancedCharacterService.analyzePhonemes(reply)
                if (_speakAloud.value) {
                    // The mouth follows the measured loudness; without it, text timing from when the audio starts
                    val follower = launch {
                        voice.speaking.first { it }
                        if (!voice.outputLevelAvailable) animator.playLipSync(id, lipSync)
                    }
                    voice.speak(reply, id).onFailure { _note.value = "Speech: ${it.message}" }
                    follower.cancel()
                    animator.stopLipSync()
                } else {
                    animator.playLipSync(id, lipSync)
                }
            } catch (e: Exception) {
                _note.value = e.message ?: e.javaClass.simpleName
            } finally {
                _busy.value = false
            }
        }
    }

    /** Stops speaking. */
    fun stopSpeaking() {
        voice.stop()
        animator.stopLipSync()
    }

    override fun onCleared() {
        voice.stop()
    }

    companion object {
        /** Creates the view model from the app's service container. */
        val Factory: ViewModelProvider.Factory = viewModelFactory {
            initializer {
                val app = this[APPLICATION_KEY] as TogaiApplication
                AvatarViewModel(app.layla.characterService, app.layla.avatarAnimator, app.layla.voiceOutputService)
            }
        }
    }
}
