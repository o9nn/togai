package org.ninelym.layla.character

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** What the avatar of one character currently shows. */
data class AvatarState(
    /** The character shown. */
    val characterId: String,
    /** Facial expression. */
    val expression: Expression = Expression.NEUTRAL,
    /** Mouth opening from text-timed lip sync, 0 (closed) to 1 (wide open). */
    val lipSync: Float = 0f
)

/**
 * The state behind the app's own avatar renderer (the Compose avatar in
 * `org.ninelym.togai.ui.avatar`): receives expressions and lip-sync keyframes as a
 * [CharacterAnimationSink] and publishes them as [state]. The renderer adds blinking, breathing and
 * the measured loudness of TTS playback.
 *
 * Live2D motions ([playMotion]) are ignored here: they are for a Live2D renderer, which can be
 * added next to this one with [CompositeAnimationSink] (see
 * [org.ninelym.animation.CubismEngine]).
 */
class AvatarAnimator(
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
) : CharacterAnimationSink {

    private val _state = MutableStateFlow(AvatarState("assistant"))

    /** The avatar's current state. */
    val state: StateFlow<AvatarState> = _state.asStateFlow()

    private var lipSyncJob: Job? = null

    /** Shows [characterId]'s avatar (neutral, mouth closed). */
    fun show(characterId: String) {
        if (_state.value.characterId != characterId) {
            lipSyncJob?.cancel()
            _state.value = AvatarState(characterId)
        }
    }

    override fun showExpression(characterId: String, expression: Expression) {
        _state.update { if (it.characterId == characterId) it.copy(expression = expression) else AvatarState(characterId, expression) }
    }

    override fun playMotion(characterId: String, motionFile: String) {
        // Live2D motion files need a Live2D renderer; the drawn avatar animates from expressions
    }

    override fun playLipSync(characterId: String, keyframes: List<Phoneme>) {
        lipSyncJob?.cancel()
        if (_state.value.characterId != characterId) _state.value = AvatarState(characterId, _state.value.expression)
        lipSyncJob = scope.launch {
            for (frame in keyframes) {
                _state.update { it.copy(lipSync = mouthOpening(frame.sound)) }
                delay(frame.duration * 2 / 3)
                _state.update { it.copy(lipSync = mouthOpening(frame.sound) * 0.3f) }
                delay(frame.duration / 3)
            }
            _state.update { it.copy(lipSync = 0f) }
        }
    }

    /** Stops lip sync and closes the mouth. */
    fun stopLipSync() {
        lipSyncJob?.cancel()
        _state.update { it.copy(lipSync = 0f) }
    }

    companion object {
        /** How wide the mouth opens for a syllable, by its vowel. */
        fun mouthOpening(sound: String): Float {
            val vowel = sound.lowercase().lastOrNull { it in "aeiouy" } ?: return 0.3f
            return when (vowel) {
                'a' -> 1.0f
                'o' -> 0.8f
                'e' -> 0.65f
                'u' -> 0.5f
                else -> 0.4f
            }
        }
    }
}
