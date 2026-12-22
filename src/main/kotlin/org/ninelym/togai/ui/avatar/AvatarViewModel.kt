package org.ninelym.togai.ui.avatar

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelProvider.AndroidViewModelFactory.Companion.APPLICATION_KEY
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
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
import kotlinx.coroutines.withContext
import android.net.Uri
import org.ninelym.animation.ImportedLive2DModel
import org.ninelym.animation.Live2DAvatar
import org.ninelym.animation.Live2DModelLibrary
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

/** What the avatar area of the screen shows for the selected character. */
sealed interface Live2DStatus {
    /** The character has no Live2D model: the drawn avatar is shown. */
    object None : Live2DStatus
    /** The character's Live2D model is loading. */
    data class Loading(
        /** The model. */
        val model: ImportedLive2DModel
    ) : Live2DStatus
    /** The character's Live2D model is shown. */
    data class Ready(
        /** The model. */
        val model: ImportedLive2DModel,
        /** The loaded model. */
        val avatar: Live2DAvatar
    ) : Live2DStatus
    /** The character's Live2D model could not be loaded (or drawn); [message] says why. */
    data class Failed(
        /** The model. */
        val model: ImportedLive2DModel,
        /** Why it failed. */
        val message: String
    ) : Live2DStatus
}

/**
 * State and actions of the Avatar screen: the chosen character's animated avatar, its emotional
 * state, and a short spoken conversation. The character's replies are written by the model; the
 * model also picks the expression; the reply is spoken with the character's voice and the mouth
 * follows the playback loudness (or text-timed lip sync when loudness can't be measured).
 *
 * A character can use an imported Live2D model ([live2dModels]; imported with [importZip] /
 * [importFolder], chosen with [assignLive2D]); the same expression, lip-sync and motion state then
 * drives the model ([Live2DAvatar]) instead of the drawn avatar.
 */
class AvatarViewModel(
    private val characters: EnhancedCharacterService,
    private val animator: AvatarAnimator,
    private val voice: VoiceOutputService,
    private val live2dModels: Live2DModelLibrary? = null,
    private val importer: Live2DUriImporter? = null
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

    private val _live2d = MutableStateFlow<Live2DStatus>(Live2DStatus.None)

    /** The selected character's Live2D model, if it has one. */
    val live2d: StateFlow<Live2DStatus> = _live2d.asStateFlow()

    private val _importedModels = MutableStateFlow<List<ImportedLive2DModel>>(emptyList())

    /** The imported Live2D models. */
    val importedModels: StateFlow<List<ImportedLive2DModel>> = _importedModels.asStateFlow()

    private val _importing = MutableStateFlow(false)

    /** True while a Live2D model is being imported. */
    val importing: StateFlow<Boolean> = _importing.asStateFlow()

    /** Whether Live2D models can be imported here. */
    val live2dAvailable: Boolean get() = live2dModels != null && importer != null

    private var live2dJob: Job? = null

    init {
        viewModelScope.launch {
            characters.initialize()
            voice.initialize().onFailure { _speakAloud.value = false; _note.value = "Speech unavailable: ${it.message}" }
        }
        select(_selected.value)
        refreshModels()
        // The avatar state (expression, lip sync, motions) drives the Live2D model too
        viewModelScope.launch {
            animator.state.map { it.expression }.distinctUntilChanged().collect { expression ->
                readyAvatar()?.showExpression(expression)
            }
        }
        viewModelScope.launch {
            mouthOpen.collect { level -> readyAvatar()?.setLipSync(level) }
        }
        viewModelScope.launch {
            animator.state.map { it.motion to it.motionSerial }.distinctUntilChanged().collect { (motion, _) ->
                if (motion != null) readyAvatar()?.playMotion(motion)
            }
        }
    }

    private fun readyAvatar(): Live2DAvatar? = (_live2d.value as? Live2DStatus.Ready)?.avatar

    /** Shows another character. */
    fun select(characterId: String) {
        _selected.value = characterId
        animator.show(characterId)
        characters.setActiveCharacter(characterId)
        loadLive2D(characterId)
    }

    private fun refreshModels() {
        val library = live2dModels ?: return
        viewModelScope.launch { _importedModels.value = withContext(Dispatchers.IO) { library.models() } }
    }

    /** Loads the Live2D model assigned to [characterId] (closing the previous one). */
    private fun loadLive2D(characterId: String) {
        live2dJob?.cancel()
        closeLive2D()
        val library = live2dModels ?: return
        live2dJob = viewModelScope.launch {
            val model = withContext(Dispatchers.IO) { library.assignedModel(characterId) } ?: return@launch
            _live2d.value = Live2DStatus.Loading(model)
            val loaded = withContext(Dispatchers.IO) { runCatching { Live2DAvatar.load(model.settingsFile) } }
            if (_selected.value != characterId) {
                loaded.getOrNull()?.close()
                return@launch
            }
            _live2d.value = loaded.fold(
                onSuccess = { avatar ->
                    avatar.showExpression(animator.state.value.expression)
                    if (avatar.limitations.isNotEmpty()) _note.value = "Live2D: " + avatar.limitations.joinToString("; ")
                    Live2DStatus.Ready(model, avatar)
                },
                onFailure = { Live2DStatus.Failed(model, it.message ?: it.javaClass.simpleName) }
            )
        }
    }

    private fun closeLive2D() {
        (_live2d.value as? Live2DStatus.Ready)?.avatar?.close()
        _live2d.value = Live2DStatus.None
    }

    /** Reports that the shown Live2D model could not be drawn. */
    fun live2dRenderingFailed(message: String) {
        val status = _live2d.value as? Live2DStatus.Ready ?: return
        _live2d.value = Live2DStatus.Failed(status.model, "Drawing failed: $message")
        status.avatar.close()
    }

    /** Reports a tap on the Live2D model's hit area [name]: the model plays its `Tap<name>` motion group if it has one. */
    fun live2dTapped(name: String) {
        val avatar = readyAvatar() ?: return
        val group = avatar.motionGroups.firstOrNull { it.equals("Tap$name", ignoreCase = true) }
            ?: avatar.motionGroups.firstOrNull { it.equals("Tap", ignoreCase = true) }
        if (group != null) avatar.playMotion(group)
    }

    /** Imports the Live2D model in the `.zip` [uri] and assigns it to the selected character. */
    fun importZip(uri: Uri) = import { it.importZip(uri) }

    /** Imports the Live2D model folder [treeUri] and assigns it to the selected character. */
    fun importFolder(treeUri: Uri) = import { it.importFolder(treeUri) }

    private fun import(action: (Live2DUriImporter) -> Result<ImportedLive2DModel>) {
        val source = importer ?: return
        if (_importing.value) return
        _importing.value = true
        _note.value = null
        val id = _selected.value
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) { action(source) }
                    .onSuccess { model ->
                        _note.value = "Imported Live2D model ${model.name}"
                        refreshModels()
                        assignLive2D(model.id, id)
                    }
                    .onFailure { _note.value = "Live2D import failed: ${it.message ?: it.javaClass.simpleName}" }
            } finally {
                _importing.value = false
            }
        }
    }

    /** Gives [characterId] (default: the selected character) the Live2D model [modelId]; null returns to the drawn avatar. */
    fun assignLive2D(modelId: String?, characterId: String = _selected.value) {
        val library = live2dModels ?: return
        viewModelScope.launch {
            withContext(Dispatchers.IO) { library.assign(characterId, modelId) }
                .onFailure { _note.value = "Live2D: ${it.message}" }
            if (_selected.value == characterId) loadLive2D(characterId)
        }
    }

    /** Deletes the imported Live2D model [modelId] (and its assignments). */
    fun deleteLive2D(modelId: String) {
        val library = live2dModels ?: return
        viewModelScope.launch {
            if ((_live2d.value as? Live2DStatus.Ready)?.model?.id == modelId) closeLive2D()
            withContext(Dispatchers.IO) { library.delete(modelId) }
            refreshModels()
            loadLive2D(_selected.value)
        }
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
        live2dJob?.cancel()
        closeLive2D()
    }

    companion object {
        /** Creates the view model from the app's service container. */
        val Factory: ViewModelProvider.Factory = viewModelFactory {
            initializer {
                val app = this[APPLICATION_KEY] as TogaiApplication
                AvatarViewModel(
                    app.layla.characterService, app.layla.avatarAnimator, app.layla.voiceOutputService,
                    app.layla.live2dModels, Live2DUriImporter(app, app.layla.live2dModels)
                )
            }
        }
    }
}
