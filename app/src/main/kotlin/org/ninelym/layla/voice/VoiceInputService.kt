package org.ninelym.layla.voice

import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.ninelym.llm.LanguageModels
import org.ninelym.llm.OpenAICompatibleModel
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.ConcurrentHashMap

/**
 * Voice Input Service: speech-to-text with one of two engines ([SpeechEngine]).
 *
 * - WHISPER (also DEFAULT): records the microphone (16 kHz mono PCM) and transcribes the recording
 *   with the served speech model (a Whisper-compatible `/audio/transcriptions` endpoint, e.g. a
 *   local whisper.cpp server). The session's language is sent with the request.
 * - GOOGLE: Android's [android.speech.SpeechRecognizer], on-device when the device has an
 *   on-device recognizer; needs an Android [context].
 *
 * Both need the RECORD_AUDIO permission. [getSupportedLanguages] reports the current engine's
 * languages.
 */
class VoiceInputService(
    /** Needed for the GOOGLE engine. */
    private val context: android.content.Context? = null,
    private val endpointProvider: () -> Result<OpenAICompatibleModel> = { LanguageModels.currentMediaEndpoint() },
    private val transcriptionModel: String = "whisper-1"
) {
    
    private var isInitialized = false
    @Volatile private var isRecording = false
    @Volatile private var currentEngine: SpeechEngine = SpeechEngine.DEFAULT

    /** The engine recordings are transcribed with. */
    val engine: SpeechEngine get() = currentEngine
    
    private val recognitionListeners = mutableListOf<RecognitionListener>()
    private val recordingSessions = ConcurrentHashMap<String, RecordingSession>()
    
    /**
     * Initialize voice input service
     */
    suspend fun initialize(): Result<Unit> {
        return try {
            // Initialize speech recognition engine
            initializeEngine(currentEngine)
            isInitialized = true
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }
    
    /**
     * Start voice recording and recognition
     */
    suspend fun startRecording(
        language: String = "en-US",
        continuous: Boolean = false
    ): Result<String> {
        if (!isInitialized) {
            return Result.failure(Exception("Service not initialized"))
        }
        
        if (isRecording) {
            return Result.failure(Exception("Already recording"))
        }
        
        val sessionId = generateSessionId()
        val session = RecordingSession(
            id = sessionId,
            startTime = System.currentTimeMillis(),
            language = language,
            continuous = continuous
        )
        
        if (currentEngine == SpeechEngine.GOOGLE) {
            val ctx = context ?: return Result.failure(IllegalStateException("The GOOGLE engine needs an Android Context"))
            val recognition = PlatformSpeechRecognition(ctx, language)
            try {
                recognition.start()
            } catch (e: Exception) {
                runCatching { recognition.cancel() }
                return Result.failure(e)
            }
            recordingSessions[sessionId] = session
            recognitions[sessionId] = recognition
            isRecording = true
            return Result.success(sessionId)
        }

        val recorder = try {
            startCapture()
        } catch (e: SecurityException) {
            return Result.failure(Exception("Microphone permission (RECORD_AUDIO) not granted", e))
        } catch (e: Exception) {
            return Result.failure(e)
        }
        recordingSessions[sessionId] = session
        captures[sessionId] = recorder
        isRecording = true
        
        return Result.success(sessionId)
    }

    private val recognitions = ConcurrentHashMap<String, PlatformSpeechRecognition>()
    
    private class Capture(val record: AudioRecord, val pcm: ByteArrayOutputStream, val thread: Thread)
    
    private val captures = ConcurrentHashMap<String, Capture>()
    
    private fun startCapture(): Capture {
        val minBuffer = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        if (minBuffer <= 0) throw IllegalStateException("Microphone recording is not supported on this device")
        val record = AudioRecord(
            MediaRecorder.AudioSource.VOICE_RECOGNITION, SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, minBuffer * 2
        )
        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            throw IllegalStateException("Could not open the microphone")
        }
        val pcm = ByteArrayOutputStream()
        record.startRecording()
        val thread = Thread {
            val buffer = ByteArray(minBuffer)
            while (record.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                val n = record.read(buffer, 0, buffer.size)
                if (n > 0) synchronized(pcm) { pcm.write(buffer, 0, n) }
            }
        }.apply { isDaemon = true; start() }
        return Capture(record, pcm, thread)
    }
    
    private fun finishCapture(capture: Capture): ByteArray {
        capture.record.stop()
        capture.thread.join(1000)
        capture.record.release()
        return synchronized(capture.pcm) { capture.pcm.toByteArray() }
    }
    
    /**
     * Stop recording and get transcribed text
     */
    suspend fun stopRecording(sessionId: String): Result<TranscriptionResult> {
        val session = recordingSessions[sessionId]
            ?: return Result.failure(Exception("Session not found"))

        recognitions.remove(sessionId)?.let { recognition ->
            isRecording = false
            recordingSessions.remove(sessionId)
            return try {
                val (text, confidence) = recognition.stop()
                val result = TranscriptionResult(text, confidence, System.currentTimeMillis() - session.startTime, session.language)
                recognitionListeners.forEach { it.onRecognitionComplete(result) }
                Result.success(result)
            } catch (e: Exception) {
                recognitionListeners.forEach { it.onRecognitionError(e.message ?: "Recognition failed") }
                Result.failure(e)
            }
        }
        
        val capture = captures.remove(sessionId)
            ?: return Result.failure(Exception("No audio captured for session"))
        return try {
            isRecording = false
            
            val wav = withContext(Dispatchers.IO) { writeWav(finishCapture(capture)) }
            val transcribedText = try {
                transcribe(wav, session.language).getOrThrow()
            } finally {
                wav.delete()
            }
            
            val result = TranscriptionResult(
                text = transcribedText,
                confidence = null,
                duration = System.currentTimeMillis() - session.startTime,
                language = session.language
            )
            
            recordingSessions.remove(sessionId)
            
            // Notify listeners
            recognitionListeners.forEach { it.onRecognitionComplete(result) }
            
            Result.success(result)
        } catch (e: Exception) {
            recordingSessions.remove(sessionId)
            recognitionListeners.forEach { it.onRecognitionError(e.message ?: "Transcription failed") }
            Result.failure(e)
        }
    }
    
    /**
     * Transcribes an existing audio file with the served speech model. [language] is a BCP-47 tag
     * such as `de-DE` (sent as its ISO-639-1 part, `de`); null lets the model detect the language.
     */
    suspend fun transcribe(audio: File, language: String? = null): Result<String> {
        val endpoint = endpointProvider().getOrElse { return Result.failure(it) }
        return endpoint.transcribe(audio, transcriptionModel, language?.let(::isoLanguage))
    }
    
    /**
     * Cancel ongoing recording
     */
    suspend fun cancelRecording(sessionId: String): Result<Unit> {
        return try {
            recordingSessions.remove(sessionId)
            recognitions.remove(sessionId)?.cancel()
            captures.remove(sessionId)?.let { finishCapture(it) }
            isRecording = false
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }
    
    /**
     * Add recognition listener
     */
    fun addListener(listener: RecognitionListener) {
        recognitionListeners.add(listener)
    }
    
    /**
     * Remove recognition listener
     */
    fun removeListener(listener: RecognitionListener) {
        recognitionListeners.remove(listener)
    }
    
    /**
     * Set speech recognition engine
     */
    suspend fun setEngine(engine: SpeechEngine): Result<Unit> {
        return try {
            currentEngine = engine
            initializeEngine(engine)
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }
    
    /**
     * Languages the current engine recognizes: for WHISPER the languages of the Whisper model
     * ([WHISPER_LANGUAGES], ISO-639-1 codes), for GOOGLE the languages the device's recognizer
     * reports (BCP-47 tags).
     */
    suspend fun getSupportedLanguages(): Result<List<String>> = runCatching {
        when (currentEngine) {
            SpeechEngine.GOOGLE -> PlatformSpeechRecognition.supportedLanguages(
                context ?: throw IllegalStateException("The GOOGLE engine needs an Android Context")
            )
            SpeechEngine.DEFAULT, SpeechEngine.WHISPER -> WHISPER_LANGUAGES
        }
    }
    
    /**
     * Check if currently recording
     */
    fun isRecording(): Boolean = isRecording
    
    private fun initializeEngine(engine: SpeechEngine) {
        when (engine) {
            SpeechEngine.GOOGLE -> {
                val ctx = context ?: throw IllegalStateException("The GOOGLE engine needs an Android Context")
                if (!android.speech.SpeechRecognizer.isRecognitionAvailable(ctx)) {
                    throw IllegalStateException("No speech recognition service is available on this device")
                }
            }
            SpeechEngine.DEFAULT, SpeechEngine.WHISPER -> endpointProvider().getOrThrow()
        }
    }
    
    /** Wraps 16-bit mono PCM in a WAV container. */
    private fun writeWav(pcm: ByteArray): File {
        val file = File.createTempFile("voice-input", ".wav")
        RandomAccessFile(file, "rw").use { out ->
            fun intLE(v: Int) = byteArrayOf(v.toByte(), (v shr 8).toByte(), (v shr 16).toByte(), (v shr 24).toByte())
            fun shortLE(v: Int) = byteArrayOf(v.toByte(), (v shr 8).toByte())
            out.write("RIFF".toByteArray()); out.write(intLE(36 + pcm.size)); out.write("WAVE".toByteArray())
            out.write("fmt ".toByteArray()); out.write(intLE(16)); out.write(shortLE(1)); out.write(shortLE(1))
            out.write(intLE(SAMPLE_RATE)); out.write(intLE(SAMPLE_RATE * 2)); out.write(shortLE(2)); out.write(shortLE(16))
            out.write("data".toByteArray()); out.write(intLE(pcm.size)); out.write(pcm)
        }
        return file
    }
    
    private fun generateSessionId(): String {
        return "rec_${System.currentTimeMillis()}_${(Math.random() * 10000).toInt()}"
    }
    
    companion object {
        private const val SAMPLE_RATE = 16000

        /** ISO-639-1 part of a BCP-47 tag (`de-DE` -> `de`), as Whisper expects. */
        fun isoLanguage(tag: String): String = tag.substringBefore('-').substringBefore('_').lowercase()

        /** Languages of OpenAI's Whisper models (multilingual), as ISO-639-1 codes. */
        val WHISPER_LANGUAGES: List<String> = listOf(
            "af", "am", "ar", "as", "az", "ba", "be", "bg", "bn", "bo", "br", "bs", "ca", "cs", "cy", "da", "de", "el",
            "en", "es", "et", "eu", "fa", "fi", "fo", "fr", "gl", "gu", "ha", "haw", "he", "hi", "hr", "ht", "hu", "hy",
            "id", "is", "it", "ja", "jw", "ka", "kk", "km", "kn", "ko", "la", "lb", "ln", "lo", "lt", "lv", "mg", "mi",
            "mk", "ml", "mn", "mr", "ms", "mt", "my", "ne", "nl", "nn", "no", "oc", "pa", "pl", "ps", "pt", "ro", "ru",
            "sa", "sd", "si", "sk", "sl", "sn", "so", "sq", "sr", "su", "sv", "sw", "ta", "te", "tg", "th", "tk", "tl",
            "tr", "tt", "uk", "ur", "uz", "vi", "yi", "yo", "zh", "yue"
        )
    }
}

/**
 * Speech recognition engines
 */
enum class SpeechEngine {
    /** Same as [WHISPER]. */
    DEFAULT,
    /** Android's SpeechRecognizer (on-device when available). */
    GOOGLE,
    /** The served Whisper-compatible transcription model. */
    WHISPER
}

/**
 * Recording session data
 */
data class RecordingSession(
    val id: String,
    val startTime: Long,
    val language: String,
    val continuous: Boolean
)

/**
 * Transcription result
 */
data class TranscriptionResult(
    val text: String,
    /** Null when the recognizer doesn't report confidence. */
    val confidence: Float?,
    val duration: Long,
    val language: String
)

/**
 * Recognition listener interface
 */
interface RecognitionListener {
    fun onRecognitionComplete(result: TranscriptionResult)
    fun onRecognitionError(error: String)
}
