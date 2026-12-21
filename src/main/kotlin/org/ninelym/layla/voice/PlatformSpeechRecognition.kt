package org.ninelym.layla.voice

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.speech.RecognitionListener as AndroidRecognitionListener
import android.speech.RecognitionSupport
import android.speech.RecognitionSupportCallback
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.coroutines.resume

/**
 * One recognition with Android's [SpeechRecognizer] (the GOOGLE engine of [VoiceInputService]).
 * Uses the on-device recognizer when the device has one (Android 12+), otherwise the device's
 * default recognition service. The recognizer captures the microphone itself.
 */
internal class PlatformSpeechRecognition(private val context: Context, private val language: String) {

    private var recognizer: SpeechRecognizer? = null
    private val result = CompletableDeferred<Pair<String, Float?>>()

    /** Whether the on-device recognizer is used (rather than the default recognition service). */
    var onDevice: Boolean = false
        private set

    /** Starts listening. Must be followed by [stop] or [cancel]. */
    suspend fun start() = withContext(Dispatchers.Main.immediate) {
        if (!SpeechRecognizer.isRecognitionAvailable(context)) {
            throw IllegalStateException("No speech recognition service is available on this device")
        }
        onDevice = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && SpeechRecognizer.isOnDeviceRecognitionAvailable(context)
        val created = if (onDevice) SpeechRecognizer.createOnDeviceSpeechRecognizer(context) else SpeechRecognizer.createSpeechRecognizer(context)
        recognizer = created
        created.setRecognitionListener(object : AndroidRecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {}
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onPartialResults(partialResults: Bundle?) {}
            override fun onEvent(eventType: Int, params: Bundle?) {}

            override fun onResults(results: Bundle?) {
                val texts = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
                val confidence = results?.getFloatArray(SpeechRecognizer.CONFIDENCE_SCORES)?.firstOrNull()?.takeIf { it >= 0f }
                val best = texts.firstOrNull()
                if (best.isNullOrBlank()) result.completeExceptionally(IllegalStateException("No speech was recognized"))
                else result.complete(best to confidence)
            }

            override fun onError(error: Int) {
                result.completeExceptionally(IllegalStateException(describeError(error)))
            }
        })
        created.startListening(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, language)
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
        })
    }

    /** Stops listening and returns the recognized text and its confidence (if the recognizer reports one). */
    suspend fun stop(): Pair<String, Float?> {
        withContext(Dispatchers.Main.immediate) { recognizer?.stopListening() }
        return try {
            withTimeout(15_000) { result.await() }
        } finally {
            release()
        }
    }

    /** Abandons the recognition. */
    suspend fun cancel() {
        withContext(Dispatchers.Main.immediate) { recognizer?.cancel() }
        release()
    }

    private suspend fun release() = withContext(Dispatchers.Main.immediate) {
        recognizer?.destroy()
        recognizer = null
    }

    companion object {
        /** A readable message for a [SpeechRecognizer] error code. */
        fun describeError(error: Int): String = when (error) {
            SpeechRecognizer.ERROR_NO_MATCH -> "No speech was recognized"
            SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "No speech was heard"
            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Microphone permission (RECORD_AUDIO) not granted"
            SpeechRecognizer.ERROR_AUDIO -> "The microphone could not be recorded"
            SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "The speech recognizer needs a network connection"
            SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "The speech recognizer is busy"
            SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED -> "The speech recognizer doesn't support this language"
            SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE -> "This language isn't downloaded for on-device recognition"
            else -> "Speech recognition failed (error $error)"
        }

        /**
         * Languages the device's recognizer supports: on Android 13+ from
         * [SpeechRecognizer.checkRecognitionSupport] (on-device and online languages), otherwise
         * from the recognition service's language details broadcast.
         */
        suspend fun supportedLanguages(context: Context): List<String> {
            if (!withContext(Dispatchers.Main.immediate) { SpeechRecognizer.isRecognitionAvailable(context) }) {
                throw IllegalStateException("No speech recognition service is available on this device")
            }
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                return withContext(Dispatchers.Main.immediate) {
                    val onDevice = SpeechRecognizer.isOnDeviceRecognitionAvailable(context)
                    val recognizer = if (onDevice) SpeechRecognizer.createOnDeviceSpeechRecognizer(context) else SpeechRecognizer.createSpeechRecognizer(context)
                    try {
                        withTimeout(10_000) {
                            suspendCancellableCoroutine { cont ->
                                recognizer.checkRecognitionSupport(intent, context.mainExecutor, object : RecognitionSupportCallback {
                                    override fun onSupportResult(support: RecognitionSupport) {
                                        if (cont.isActive) cont.resume(
                                            (support.installedOnDeviceLanguages + support.supportedOnDeviceLanguages +
                                                support.onlineLanguages).distinct().sorted()
                                        )
                                    }

                                    override fun onError(error: Int) {
                                        if (cont.isActive) cont.resumeWith(Result.failure(IllegalStateException(describeError(error))))
                                    }
                                })
                            }
                        }
                    } finally {
                        recognizer.destroy()
                    }
                }
            }
            @Suppress("DEPRECATION")
            val details = RecognizerIntent.getVoiceDetailsIntent(context)
                ?: throw IllegalStateException("The speech recognizer doesn't report its languages")
            return withTimeout(10_000) {
                suspendCancellableCoroutine { cont ->
                    context.sendOrderedBroadcast(details, null, object : BroadcastReceiver() {
                        override fun onReceive(c: Context, i: Intent) {
                            val languages = getResultExtras(true).getStringArrayList(RecognizerIntent.EXTRA_SUPPORTED_LANGUAGES)
                            if (cont.isActive) {
                                if (languages == null) cont.resumeWith(Result.failure(IllegalStateException("The speech recognizer didn't report its languages")))
                                else cont.resume(languages.distinct().sorted())
                            }
                        }
                    }, null, android.app.Activity.RESULT_OK, null, null)
                }
            }
        }
    }
}
