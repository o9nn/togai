package org.ninelym.layla.voice

import android.media.MediaPlayer
import android.media.audiofx.Visualizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.ninelym.llm.LanguageModels
import org.ninelym.llm.OpenAICompatibleModel
import java.io.File
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.sqrt

/**
 * Voice Output Service: text-to-speech with one of two engines ([TTSEngine]).
 *
 * - DEFAULT: the served TTS model (an OpenAI-compatible `/audio/speech` endpoint, e.g. a local
 *   Kokoro/Piper server), played with [MediaPlayer].
 * - GOOGLE: the device's [TextToSpeech] engine; needs an Android [context].
 *
 * Each character has a [VoiceProfile] (voice, pitch, rate, language), stored in [profileFile] when
 * given. The profile's rate (times the call's `rate`) is sent to the server as the speech API's
 * `speed`; its pitch (times the call's `pitch`) is applied to playback with
 * [android.media.PlaybackParams]. With the GOOGLE engine both go to [TextToSpeech].
 *
 * While audio plays, [outputLevel] carries its loudness (0-1), measured with
 * [android.media.audiofx.Visualizer]; this drives avatar lip movement. The Visualizer needs the
 * RECORD_AUDIO permission; without it [outputLevelAvailable] is false and the level stays 0.
 * [stop] stops and releases the player.
 */
class VoiceOutputService(
    /** Needed for the GOOGLE engine. */
    private val context: android.content.Context? = null,
    private val endpointProvider: () -> Result<OpenAICompatibleModel> = { LanguageModels.currentMediaEndpoint() },
    private val ttsModel: String = "tts-1",
    /** Where voice profiles are stored (a DataStore `.preferences_pb` file); null keeps them in memory. */
    private val profileFile: File? = null
) {

    @Volatile private var isInitialized = false
    @Volatile private var currentEngine: TTSEngine = TTSEngine.DEFAULT
    private val characterVoices = ConcurrentHashMap<String, VoiceProfile>()

    private val speechQueue = mutableListOf<SpeechRequest>()

    private val _speaking = MutableStateFlow(false)

    /** True while speech is playing. */
    val speaking: StateFlow<Boolean> = _speaking.asStateFlow()

    private val _outputLevel = MutableStateFlow(0f)

    /** Loudness of the speech being played, 0 (silent) to 1. */
    val outputLevel: StateFlow<Float> = _outputLevel.asStateFlow()

    /** Whether [outputLevel] is measured for the current playback (false: no Visualizer access). */
    @Volatile
    var outputLevelAvailable: Boolean = false
        private set

    private val playbackLock = Any()
    private var currentPlayer: MediaPlayer? = null
    private var currentVisualizer: Visualizer? = null
    private var currentPlayback: CancellableContinuation<Unit>? = null
    private var platformTts: TextToSpeech? = null
    private val ttsUtterances = ConcurrentHashMap<String, CancellableContinuation<Unit>>()

    private val profileStore: DataStore<Preferences>? = profileFile?.let { storeFor(it) }
    private val json = Json { ignoreUnknownKeys = true }

    /**
     * Checks the engine and loads the stored voice profiles.
     */
    suspend fun initialize(): Result<Unit> {
        return try {
            initializeEngine(currentEngine)
            loadDefaultVoiceProfiles()
            profileStore?.data?.first()?.asMap()?.forEach { (key, value) ->
                runCatching { json.decodeFromString<VoiceProfile>(value as String) }.getOrNull()?.let { characterVoices[key.name] = it }
            }
            isInitialized = true
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * Speaks [text] with [characterId]'s voice profile; [pitch] and [rate] multiply the profile's.
     * Returns when playback finishes; fails if it is stopped with [stop].
     */
    suspend fun speak(
        text: String,
        characterId: String? = null,
        pitch: Float = 1.0f,
        rate: Float = 1.0f,
        volume: Float = 1.0f
    ): Result<Unit> {
        if (!isInitialized) {
            return Result.failure(Exception("Service not initialized"))
        }

        return try {
            performSpeech(request(text, characterId, pitch, rate, volume))
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private fun request(text: String, characterId: String?, pitch: Float, rate: Float, volume: Float) = SpeechRequest(
        text = text,
        voiceProfile = voiceFor(characterId),
        pitch = pitch,
        rate = rate,
        volume = volume,
        timestamp = System.currentTimeMillis()
    )

    /**
     * Queue speech for later playback
     */
    fun queueSpeech(
        text: String,
        characterId: String? = null,
        pitch: Float = 1.0f,
        rate: Float = 1.0f
    ): Result<Unit> {
        synchronized(speechQueue) { speechQueue.add(request(text, characterId, pitch, rate, 1.0f)) }
        return Result.success(Unit)
    }

    /**
     * Play queued speech
     */
    suspend fun playQueue(): Result<Unit> {
        return try {
            while (true) {
                val request = synchronized(speechQueue) { speechQueue.removeFirstOrNull() } ?: break
                performSpeech(request)
            }
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * Stops the speech being played (the player is stopped and released) and clears the queue.
     */
    fun stop(): Result<Unit> {
        synchronized(speechQueue) { speechQueue.clear() }
        val playback = synchronized(playbackLock) {
            releasePlayer()
            currentPlayback.also { currentPlayback = null }
        }
        playback?.let { if (it.isActive) it.resumeWithException(CancellationException("Speech was stopped")) }
        platformTts?.stop()
        ttsUtterances.values.forEach { if (it.isActive) it.resumeWithException(CancellationException("Speech was stopped")) }
        ttsUtterances.clear()
        _speaking.value = false
        _outputLevel.value = 0f
        return Result.success(Unit)
    }

    /**
     * Sets and stores a character's voice profile.
     */
    suspend fun setCharacterVoice(characterId: String, profile: VoiceProfile): Result<Unit> {
        return try {
            characterVoices[characterId] = profile
            profileStore?.edit { it[stringPreferencesKey(characterId)] = json.encodeToString(profile) }
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * Get character voice profile
     */
    fun getCharacterVoice(characterId: String): VoiceProfile? {
        return characterVoices[characterId]
    }

    /**
     * Set TTS engine
     */
    suspend fun setEngine(engine: TTSEngine): Result<Unit> {
        return try {
            initializeEngine(engine)
            currentEngine = engine
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /** The engine speech is synthesized with. */
    val engine: TTSEngine get() = currentEngine

    /**
     * Voices of the current engine: the OpenAI speech API's voice names for DEFAULT (local servers
     * may name theirs differently), the device's installed voices for GOOGLE.
     */
    suspend fun getAvailableVoices(): List<VoiceInfo> {
        if (currentEngine == TTSEngine.GOOGLE) {
            return platformEngine().voices.orEmpty().map { VoiceInfo(it.name, it.name, it.locale.toLanguageTag()) }.sortedBy { it.id }
        }
        return listOf(
            VoiceInfo("nova", "Nova", "en-US"),
            VoiceInfo("shimmer", "Shimmer", "en-US"),
            VoiceInfo("alloy", "Alloy", "en-US"),
            VoiceInfo("echo", "Echo", "en-US"),
            VoiceInfo("onyx", "Onyx", "en-US"),
            VoiceInfo("fable", "Fable", "en-US")
        )
    }

    /**
     * Check if currently speaking
     */
    fun isSpeaking(): Boolean = _speaking.value

    private fun initializeEngine(engine: TTSEngine) {
        when (engine) {
            TTSEngine.DEFAULT -> endpointProvider().getOrThrow()
            TTSEngine.GOOGLE -> if (context == null) throw IllegalStateException("The GOOGLE engine needs an Android Context")
        }
    }

    /**
     * Synthesizes [text] with the served model to a WAV file without playing it. The voice
     * profile's rate times [rate] is sent as the `speed`.
     */
    suspend fun synthesize(text: String, characterId: String? = null, rate: Float = 1.0f): Result<File> {
        val voice = voiceFor(characterId)
        val endpoint = endpointProvider().getOrElse { return Result.failure(it) }
        return endpoint.speech(text, voice.voiceId, ttsModel, speed = voice.rate * rate).map { bytes ->
            withContext(Dispatchers.IO) { File.createTempFile("voice-output", ".wav").apply { writeBytes(bytes) } }
        }
    }

    private fun voiceFor(characterId: String?): VoiceProfile = characterId?.let { characterVoices[it] } ?: getDefaultVoice()

    private fun loadDefaultVoiceProfiles() {
        val defaults = mapOf(
            "assistant" to VoiceProfile("nova", 1.0f, 1.0f, "en-US"),
            "creative" to VoiceProfile("shimmer", 1.1f, 1.05f, "en-US"),
            "analyst" to VoiceProfile("onyx", 0.95f, 0.95f, "en-US"),
            "friendly" to VoiceProfile("fable", 1.05f, 1.0f, "en-US"),
            "professional" to VoiceProfile("echo", 0.95f, 1.0f, "en-US"),
            "toga" to VoiceProfile("shimmer", 1.2f, 1.1f, "en-US")
        )
        defaults.forEach { (id, profile) -> characterVoices.putIfAbsent(id, profile) }
    }

    private fun getDefaultVoice(): VoiceProfile = VoiceProfile(voiceId = "alloy", pitch = 1.0f, rate = 1.0f, language = "en-US")

    private suspend fun performSpeech(request: SpeechRequest) {
        val pitch = request.voiceProfile.pitch * request.pitch
        val rate = request.voiceProfile.rate * request.rate
        if (currentEngine == TTSEngine.GOOGLE) {
            speakWithPlatform(request, pitch, rate)
            return
        }
        val endpoint = endpointProvider().getOrThrow()
        val audio = endpoint.speech(request.text, request.voiceProfile.voiceId, ttsModel, speed = rate).getOrThrow()
        val file = withContext(Dispatchers.IO) { File.createTempFile("voice-output", ".wav").apply { writeBytes(audio) } }
        _speaking.value = true
        try {
            play(file, pitch, request.volume)
        } finally {
            _speaking.value = false
            _outputLevel.value = 0f
            file.delete()
        }
    }

    private suspend fun play(file: File, pitch: Float, volume: Float) = withContext(Dispatchers.Main.immediate) {
        suspendCancellableCoroutine<Unit> { cont ->
            val player = MediaPlayer()
            synchronized(playbackLock) {
                releasePlayer()
                currentPlayer = player
                currentPlayback = cont
            }
            cont.invokeOnCancellation { synchronized(playbackLock) { if (currentPlayer === player) releasePlayer() } }
            try {
                player.setDataSource(file.path)
                player.setVolume(volume, volume)
                player.setOnCompletionListener {
                    synchronized(playbackLock) { if (currentPlayer === player) { releasePlayer(); currentPlayback = null } }
                    if (cont.isActive) cont.resume(Unit)
                }
                player.setOnErrorListener { _, what, extra ->
                    synchronized(playbackLock) { if (currentPlayer === player) { releasePlayer(); currentPlayback = null } }
                    if (cont.isActive) cont.resumeWithException(IllegalStateException("Playback failed ($what/$extra)"))
                    true
                }
                player.prepare()
                if (pitch != 1.0f) {
                    // Speed already came from the server; only the pitch is changed here
                    player.playbackParams = player.playbackParams.setSpeed(1.0f).setPitch(pitch.coerceIn(0.25f, 4f))
                }
                attachVisualizer(player)
                player.start()
            } catch (e: Exception) {
                synchronized(playbackLock) { if (currentPlayer === player) { releasePlayer(); currentPlayback = null } }
                if (cont.isActive) cont.resumeWithException(e)
            }
        }
    }

    /** Measures the playback's loudness into [outputLevel] (needs RECORD_AUDIO). */
    private fun attachVisualizer(player: MediaPlayer) {
        outputLevelAvailable = try {
            val visualizer = Visualizer(player.audioSessionId)
            visualizer.captureSize = Visualizer.getCaptureSizeRange()[0].coerceAtLeast(128)
            visualizer.setDataCaptureListener(object : Visualizer.OnDataCaptureListener {
                override fun onWaveFormDataCapture(v: Visualizer?, waveform: ByteArray?, samplingRate: Int) {
                    if (waveform != null) _outputLevel.value = waveformLevel(waveform)
                }

                override fun onFftDataCapture(v: Visualizer?, fft: ByteArray?, samplingRate: Int) {}
            }, Visualizer.getMaxCaptureRate() / 2, true, false)
            visualizer.enabled = true
            synchronized(playbackLock) { currentVisualizer = visualizer }
            true
        } catch (e: Exception) {
            // No RECORD_AUDIO permission or no audio effect support: no measured level
            false
        }
    }

    /** Must hold [playbackLock]. */
    private fun releasePlayer() {
        currentVisualizer?.let { runCatching { it.enabled = false }; it.release() }
        currentVisualizer = null
        currentPlayer?.let { player ->
            runCatching { if (player.isPlaying) player.stop() }
            player.release()
        }
        currentPlayer = null
    }

    private suspend fun platformEngine(): TextToSpeech {
        platformTts?.let { return it }
        val ctx = context ?: throw IllegalStateException("The GOOGLE engine needs an Android Context")
        return withContext(Dispatchers.Main.immediate) {
            suspendCancellableCoroutine<TextToSpeech> { cont ->
                var engine: TextToSpeech? = null
                engine = TextToSpeech(ctx.applicationContext) { status ->
                    if (status == TextToSpeech.SUCCESS) {
                        val tts = engine!!
                        tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                            override fun onStart(utteranceId: String) { _speaking.value = true }
                            override fun onDone(utteranceId: String) { ttsUtterances.remove(utteranceId)?.let { if (it.isActive) it.resume(Unit) } }
                            @Deprecated("Deprecated in Java")
                            override fun onError(utteranceId: String) {
                                ttsUtterances.remove(utteranceId)?.let { if (it.isActive) it.resumeWithException(IllegalStateException("Speech synthesis failed")) }
                            }
                            override fun onError(utteranceId: String, errorCode: Int) {
                                ttsUtterances.remove(utteranceId)?.let { if (it.isActive) it.resumeWithException(IllegalStateException("Speech synthesis failed (error $errorCode)")) }
                            }
                            override fun onRangeStart(utteranceId: String, start: Int, end: Int, frame: Int) {
                                // Word timing: open the mouth on each word (no audio stream to measure here)
                                _outputLevel.value = if (_outputLevel.value > 0.5f) 0.35f else 0.8f
                            }
                        })
                        platformTts = tts
                        if (cont.isActive) cont.resume(tts)
                    } else {
                        engine?.shutdown()
                        if (cont.isActive) cont.resumeWithException(IllegalStateException("The device's text-to-speech engine failed to start"))
                    }
                }
            }
        }
    }

    private suspend fun speakWithPlatform(request: SpeechRequest, pitch: Float, rate: Float) {
        val tts = platformEngine()
        val locale = Locale.forLanguageTag(request.voiceProfile.language)
        if (tts.isLanguageAvailable(locale) < TextToSpeech.LANG_AVAILABLE) {
            throw IllegalStateException("The device's text-to-speech engine has no voice for ${request.voiceProfile.language}")
        }
        val id = UUID.randomUUID().toString()
        try {
            withContext(Dispatchers.Main.immediate) {
                suspendCancellableCoroutine<Unit> { cont ->
                    ttsUtterances[id] = cont
                    cont.invokeOnCancellation { tts.stop(); ttsUtterances.remove(id) }
                    tts.language = locale
                    tts.voices?.firstOrNull { it.name == request.voiceProfile.voiceId }?.let { tts.voice = it }
                    tts.setPitch(pitch)
                    tts.setSpeechRate(rate)
                    val params = android.os.Bundle().apply { putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, request.volume) }
                    if (tts.speak(request.text, TextToSpeech.QUEUE_FLUSH, params, id) != TextToSpeech.SUCCESS) {
                        ttsUtterances.remove(id)
                        if (cont.isActive) cont.resumeWithException(IllegalStateException("The device's text-to-speech engine refused the text"))
                    }
                }
            }
        } finally {
            _speaking.value = false
            _outputLevel.value = 0f
        }
    }

    /** Releases the player and the device TTS engine. */
    fun shutdown() {
        stop()
        platformTts?.shutdown()
        platformTts = null
    }

    companion object {
        private val stores = ConcurrentHashMap<String, DataStore<Preferences>>()

        /** One DataStore per file per process, as DataStore requires. */
        private fun storeFor(file: File): DataStore<Preferences> = stores.getOrPut(file.absolutePath) {
            PreferenceDataStoreFactory.create(produceFile = { file })
        }

        /** RMS loudness (0-1) of an 8-bit unsigned PCM waveform from [Visualizer]. */
        fun waveformLevel(waveform: ByteArray): Float {
            if (waveform.isEmpty()) return 0f
            var sum = 0.0
            for (b in waveform) {
                val sample = ((b.toInt() and 0xFF) - 128) / 128.0
                sum += sample * sample
            }
            return (sqrt(sum / waveform.size) * 3.0).coerceIn(0.0, 1.0).toFloat()
        }
    }
}

/**
 * TTS engines
 */
enum class TTSEngine {
    /** The served TTS model behind `/audio/speech`. */
    DEFAULT,
    /** The device's text-to-speech engine. */
    GOOGLE
}

/**
 * Voice profile for character-specific voices
 */
@Serializable
data class VoiceProfile(
    /** Voice name on the TTS server (or the device voice name for the GOOGLE engine). */
    val voiceId: String,
    /** Pitch multiplier (1 = unchanged). */
    val pitch: Float,
    /** Speaking-rate multiplier (1 = normal). */
    val rate: Float,
    /** BCP-47 language tag. */
    val language: String
)

/**
 * Voice information
 */
data class VoiceInfo(
    /** Voice id. */
    val id: String,
    /** Display name. */
    val name: String,
    /** BCP-47 language tag. */
    val language: String
)

/**
 * Speech request
 */
data class SpeechRequest(
    /** Text to speak. */
    val text: String,
    /** The speaking character's profile. */
    val voiceProfile: VoiceProfile,
    /** Pitch multiplier on top of the profile's. */
    val pitch: Float,
    /** Rate multiplier on top of the profile's. */
    val rate: Float,
    /** Playback volume 0-1. */
    val volume: Float,
    /** When it was requested, epoch milliseconds. */
    val timestamp: Long
)
