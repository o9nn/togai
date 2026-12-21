package org.ninelym.layla.voice

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.ResolveInfo
import android.content.pm.ServiceInfo
import android.os.Bundle
import android.speech.RecognitionService
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.float
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.ninelym.llm.ModelEndpointConfig
import org.ninelym.llm.OpenAICompatibleModel
import org.ninelym.testing.MediaHttpServer
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowSpeechRecognizer
import java.io.File
import java.nio.file.Files

/**
 * The recording's language reaches the transcription model, the GOOGLE engine uses Android's
 * SpeechRecognizer, voice profiles shape the synthesized speech and are stored.
 */
@RunWith(RobolectricTestRunner::class)
class VoiceServicesTest {

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val dir: File = Files.createTempDirectory("voice").toFile()
    private val server = MediaHttpServer { path, _ ->
        when {
            path.endsWith("/audio/transcriptions") -> Triple(200, "application/json", """{"text":"Guten Morgen"}""".toByteArray())
            path.endsWith("/audio/speech") -> Triple(200, "audio/wav", ByteArray(64))
            else -> Triple(404, "application/json", "{}".toByteArray())
        }
    }
    private val endpoint = { Result.success(OpenAICompatibleModel(ModelEndpointConfig(server.baseUrl, "media"))) }

    @After
    fun tearDown() {
        server.close()
        dir.deleteRecursively()
        ShadowSpeechRecognizer.reset()
    }

    private fun multipartField(body: ByteArray, name: String): String? =
        Regex("name=\"$name\"\\r\\n(?:[^\\r\\n]+\\r\\n)*\\r\\n([^\\r\\n]*)").find(String(body, Charsets.ISO_8859_1))?.groupValues?.get(1)

    @Test
    fun `a recording is transcribed in the session's language`(): Unit = runBlocking {
        shadowOf(context as android.app.Application).grantPermissions(Manifest.permission.RECORD_AUDIO)
        val voice = VoiceInputService(context, endpoint)
        voice.initialize().getOrThrow()
        val session = voice.startRecording(language = "de-DE").getOrThrow()
        Thread.sleep(100)
        val result = voice.stopRecording(session).getOrThrow()
        assertEquals("Guten Morgen", result.text)
        assertEquals("de-DE", result.language)
        val request = server.requests.single()
        assertEquals("de", multipartField(request.body, "language"))
        assertEquals("whisper-1", multipartField(request.body, "model"))
    }

    @Test
    fun `the GOOGLE engine recognizes with Android's SpeechRecognizer`(): Unit = runBlocking {
        shadowOf(context.packageManager).addResolveInfoForIntent(
            Intent(RecognitionService.SERVICE_INTERFACE),
            ResolveInfo().apply { serviceInfo = ServiceInfo().apply { packageName = "com.example.asr"; name = "com.example.asr.Service" } }
        )
        val voice = VoiceInputService(context, endpoint)
        voice.setEngine(SpeechEngine.GOOGLE).getOrThrow()
        voice.initialize().getOrThrow()
        val session = voice.startRecording(language = "fr-FR").getOrThrow()
        shadowOf(android.os.Looper.getMainLooper()).idle()

        val recognizer = ShadowSpeechRecognizer.getLatestSpeechRecognizer()
        val shadow = shadowOf(recognizer)
        assertEquals("fr-FR", shadow.lastRecognizerIntent.getStringExtra(RecognizerIntent.EXTRA_LANGUAGE))
        shadow.triggerOnResults(Bundle().apply {
            putStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION, arrayListOf("bonjour tout le monde"))
            putFloatArray(SpeechRecognizer.CONFIDENCE_SCORES, floatArrayOf(0.87f))
        })
        val result = voice.stopRecording(session).getOrThrow()
        assertEquals("bonjour tout le monde", result.text)
        assertEquals(0.87f, result.confidence!!, 0.0001f)
        assertTrue("no request goes to the Whisper server", server.requests.isEmpty())
    }

    @Test
    fun `GOOGLE engine errors are reported, not turned into text`(): Unit = runBlocking {
        shadowOf(context.packageManager).addResolveInfoForIntent(
            Intent(RecognitionService.SERVICE_INTERFACE),
            ResolveInfo().apply { serviceInfo = ServiceInfo().apply { packageName = "com.example.asr"; name = "com.example.asr.Service" } }
        )
        val voice = VoiceInputService(context, endpoint)
        voice.setEngine(SpeechEngine.GOOGLE).getOrThrow()
        voice.initialize().getOrThrow()
        val session = voice.startRecording().getOrThrow()
        shadowOf(android.os.Looper.getMainLooper()).idle()
        shadowOf(ShadowSpeechRecognizer.getLatestSpeechRecognizer()).triggerOnError(SpeechRecognizer.ERROR_NO_MATCH)
        val result = voice.stopRecording(session)
        assertEquals("No speech was recognized", result.exceptionOrNull()?.message)
    }

    @Test
    fun `Whisper languages come from the model, not a short fixed list`(): Unit = runBlocking {
        val languages = VoiceInputService(context, endpoint).getSupportedLanguages().getOrThrow()
        assertTrue(languages.size > 90)
        assertTrue(languages.containsAll(listOf("en", "de", "ja", "sw", "yue")))
    }

    @Test
    fun `the voice profile's rate is sent as speed and profiles are stored`(): Unit = runBlocking {
        val store = File(dir, "voices.preferences_pb")
        val tts = VoiceOutputService(context, endpoint, profileFile = store)
        tts.initialize().getOrThrow()
        tts.setCharacterVoice("narrator", VoiceProfile("onyx", pitch = 0.8f, rate = 1.25f, language = "en-GB")).getOrThrow()
        tts.synthesize("Once upon a time", "narrator", rate = 2f).getOrThrow().delete()

        val body = Json.parseToJsonElement(String(server.requests.single().body)).jsonObject
        assertEquals("onyx", body["voice"]!!.jsonPrimitive.content)
        assertEquals(2.5f, body["speed"]!!.jsonPrimitive.float)

        val reloaded = VoiceOutputService(context, endpoint, profileFile = store)
        reloaded.initialize().getOrThrow()
        assertEquals(VoiceProfile("onyx", 0.8f, 1.25f, "en-GB"), reloaded.getCharacterVoice("narrator"))
    }

    @Test
    fun `waveform loudness follows the signal`() {
        assertEquals(0f, VoiceOutputService.waveformLevel(ByteArray(256) { 128.toByte() }), 0.001f)
        val loud = VoiceOutputService.waveformLevel(ByteArray(256) { if (it % 2 == 0) 0 else 255.toByte() })
        assertTrue("full-scale square wave should be loud: $loud", loud > 0.9f)
    }
}
