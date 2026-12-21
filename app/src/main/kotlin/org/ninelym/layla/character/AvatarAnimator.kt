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
    val lipSync: Float = 0f,
    /** Last motion requested with [AvatarAnimator.playMotion] (a Live2D motion group or `.motion3.json` file), or null. */
    val motion: String? = null,
    /** Counts the motion requests, so a repeated request of the same motion is seen as new. */
    val motionSerial: Int = 0
)

/**
 * The state behind the app's avatars (the Avatar screen in `org.ninelym.togai.ui.avatar`): receives
 * expressions, lip-sync keyframes and motion requests as a [CharacterAnimationSink] and publishes
 * them as [state]. The screen draws either the Compose avatar (adding blinking, breathing and the
 * measured loudness of TTS playback) or, when the character has an imported Live2D model, the
 * model ([org.ninelym.animation.Live2DAvatar]), which maps the expression to the model's
 * expressions and motions and plays the requested motions.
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

    /** Publishes the motion request in [state] (the Live2D avatar plays it; the drawn avatar has no motions). */
    override fun playMotion(characterId: String, motionFile: String) {
        _state.update {
            val base = if (it.characterId == characterId) it else AvatarState(characterId, it.expression)
            base.copy(motion = motionFile, motionSerial = it.motionSerial + 1)
        }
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
