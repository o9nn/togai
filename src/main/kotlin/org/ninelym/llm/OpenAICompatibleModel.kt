package org.ninelym.llm

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.File
import java.util.Base64
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Endpoint of an OpenAI-compatible server: a locally served model (llama.cpp `llama-server`,
 * Ollama, LM Studio, vLLM...) or a remote API. [baseUrl] includes the API version prefix,
 * e.g. `http://127.0.0.1:8080/v1`.
 */
data class ModelEndpointConfig(
    val baseUrl: String,
    val model: String,
    val apiKey: String? = null,
    val timeoutSeconds: Long = 120
) {
    companion object {
        fun fromEnvironment(env: (String) -> String? = System::getenv): ModelEndpointConfig? {
            val baseUrl = env("TOGAI_LLM_BASE_URL")?.takeIf { it.isNotBlank() } ?: return null
            val model = env("TOGAI_LLM_MODEL")?.takeIf { it.isNotBlank() } ?: return null
            return ModelEndpointConfig(baseUrl.trimEnd('/'), model, env("TOGAI_LLM_API_KEY")?.takeIf { it.isNotBlank() })
        }
    }
}

class OpenAICompatibleModel(
    val config: ModelEndpointConfig,
    private val http: OkHttpClient = defaultClient(config.timeoutSeconds)
) : LanguageModel {

    override val modelId: String get() = config.model

    private val json = Json { ignoreUnknownKeys = true }
    private val jsonType = "application/json".toMediaType()
    private val base = config.baseUrl.trimEnd('/')

    override suspend fun chat(
        messages: List<ChatMessage>,
        options: GenerationOptions,
        onToken: ((String) -> Unit)?
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val streaming = onToken != null
            val body = buildJsonObject {
                put("model", config.model)
                put("messages", buildJsonArray {
                    messages.forEach { m -> add(buildJsonObject { put("role", m.role.wire); put("content", m.content) }) }
                })
                put("temperature", options.temperature)
                put("top_p", options.topP)
                put("max_tokens", options.maxTokens)
                if (options.stop.isNotEmpty()) put("stop", JsonArray(options.stop.map { JsonPrimitive(it) }))
                if (options.jsonObject) put("response_format", buildJsonObject { put("type", "json_object") })
                put("stream", streaming)
            }
            val request = authorized(Request.Builder().url("$base/chat/completions"))
                .post(body.toString().toRequestBody(jsonType))
                .build()

            execute(request).use { response ->
                if (!response.isSuccessful) {
                    throw ModelResponseException("Model server returned HTTP ${response.code}: ${response.body?.string()?.take(500)}")
                }
                val text = if (streaming) readStream(response, onToken!!) else readCompletion(response)
                if (text.isBlank()) throw ModelResponseException("Model returned an empty response")
                text
            }
        }
    }

    private fun readCompletion(response: Response): String {
        val root = json.parseToJsonElement(response.body!!.string()).jsonObject
        root["error"]?.let { throw ModelResponseException("Model error: $it") }
        val choice = root["choices"]?.jsonArray?.firstOrNull()?.jsonObject
            ?: throw ModelResponseException("Model response had no choices")
        return choice["message"]?.jsonObject?.get("content")?.jsonPrimitive?.contentOrNull ?: ""
    }

    /** Server-sent events: `data: {json}` lines, terminated by `data: [DONE]`. */
    private fun readStream(response: Response, onToken: (String) -> Unit): String {
        val out = StringBuilder()
        val source = response.body!!.source()
        while (!source.exhausted()) {
            val line = source.readUtf8Line() ?: break
            if (!line.startsWith("data:")) continue
            val data = line.removePrefix("data:").trim()
            if (data == "[DONE]") break
            if (data.isEmpty()) continue
            val event = json.parseToJsonElement(data).jsonObject
            event["error"]?.let { throw ModelResponseException("Model error: $it") }
            val delta = event["choices"]?.jsonArray?.firstOrNull()?.jsonObject
                ?.get("delta")?.jsonObject?.get("content")?.jsonPrimitive?.contentOrNull
            if (!delta.isNullOrEmpty()) {
                out.append(delta)
                onToken(delta)
            }
        }
        return out.toString()
    }

    /** `GET /models`: confirms the server is up and serving. */
    suspend fun listModels(): Result<List<String>> = withContext(Dispatchers.IO) {
        runCatching {
            execute(authorized(Request.Builder().url("$base/models")).get().build()).use { response ->
                if (!response.isSuccessful) throw ModelResponseException("Model server returned HTTP ${response.code}")
                val data = json.parseToJsonElement(response.body!!.string()).jsonObject["data"]?.jsonArray ?: JsonArray(emptyList())
                data.mapNotNull { it.jsonObject["id"]?.jsonPrimitive?.contentOrNull }
            }
        }
    }

    suspend fun embed(texts: List<String>, model: String = config.model): Result<List<FloatArray>> = withContext(Dispatchers.IO) {
        runCatching {
            val body = buildJsonObject {
                put("model", model)
                put("input", JsonArray(texts.map { JsonPrimitive(it) }))
            }
            execute(authorized(Request.Builder().url("$base/embeddings")).post(body.toString().toRequestBody(jsonType)).build()).use { response ->
                if (!response.isSuccessful) throw ModelResponseException("Embedding request failed: HTTP ${response.code}")
                json.parseToJsonElement(response.body!!.string()).jsonObject["data"]!!.jsonArray.map { item ->
                    item.jsonObject["embedding"]!!.jsonArray.map { it.jsonPrimitive.floatOrNull ?: 0f }.toFloatArray()
                }
            }
        }
    }

    /**
     * Speech-to-text via `POST /audio/transcriptions` (Whisper-compatible servers). [language] is
     * the spoken language as an ISO-639-1 code (e.g. `en`); null lets the server detect it.
     */
    suspend fun transcribe(audio: File, model: String = "whisper-1", language: String? = null): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val form = MultipartBody.Builder().setType(MultipartBody.FORM)
                .addFormDataPart("model", model)
                .addFormDataPart("file", audio.name, audio.asRequestBody("application/octet-stream".toMediaType()))
                .apply { if (!language.isNullOrBlank()) addFormDataPart("language", language) }
                .build()
            execute(authorized(Request.Builder().url("$base/audio/transcriptions")).post(form).build()).use { response ->
                if (!response.isSuccessful) throw ModelResponseException("Transcription failed: HTTP ${response.code}")
                json.parseToJsonElement(response.body!!.string()).jsonObject["text"]?.jsonPrimitive?.contentOrNull
                    ?: throw ModelResponseException("Transcription response had no text")
            }
        }
    }

    /**
     * Text-to-speech via `POST /audio/speech`; returns the encoded audio bytes (WAV by default).
     * [speed] is the OpenAI speech API's `speed` (0.25-4.0, 1.0 = normal); null leaves it out.
     */
    suspend fun speech(
        text: String,
        voice: String = "alloy",
        model: String = "tts-1",
        responseFormat: String = "wav",
        speed: Float? = null
    ): Result<ByteArray> = withContext(Dispatchers.IO) {
        runCatching {
            val body = buildJsonObject {
                put("model", model); put("input", text); put("voice", voice); put("response_format", responseFormat)
                if (speed != null) put("speed", speed.coerceIn(0.25f, 4f))
            }
            execute(authorized(Request.Builder().url("$base/audio/speech")).post(body.toString().toRequestBody(jsonType)).build()).use { response ->
                if (!response.isSuccessful) throw ModelResponseException("Speech synthesis failed: HTTP ${response.code}")
                response.body!!.bytes()
            }
        }
    }

    /**
     * Image generation via `POST /images/generations`; returns decoded image bytes.
     *
     * Besides the OpenAI fields (`model`, `prompt`, `size`, `response_format`), the sampler settings
     * that local Stable Diffusion servers accept as extension fields are sent when given:
     * `negative_prompt` ([negativePrompt]), `steps` ([steps]), `cfg_scale` ([guidanceScale]; also
     * sent as `guidance_scale`, the diffusers name) and `seed` ([seed], makes the render
     * reproducible). These are the names used by stable-diffusion.cpp's server, LocalAI and
     * AUTOMATIC1111-style APIs; a server that doesn't know a field ignores it.
     */
    suspend fun generateImage(
        prompt: String,
        size: String = "512x512",
        model: String = config.model,
        seed: Long? = null,
        negativePrompt: String? = null,
        steps: Int? = null,
        guidanceScale: Float? = null
    ): Result<ByteArray> =
        withContext(Dispatchers.IO) {
            runCatching {
                val body = buildJsonObject {
                    put("model", model); put("prompt", prompt); put("size", size); put("response_format", "b64_json")
                    if (seed != null) put("seed", seed)
                    if (!negativePrompt.isNullOrBlank()) put("negative_prompt", negativePrompt)
                    if (steps != null) put("steps", steps)
                    if (guidanceScale != null) { put("cfg_scale", guidanceScale); put("guidance_scale", guidanceScale) }
                }
                execute(authorized(Request.Builder().url("$base/images/generations")).post(body.toString().toRequestBody(jsonType)).build()).use { response ->
                    if (!response.isSuccessful) throw ModelResponseException("Image generation failed: HTTP ${response.code}")
                    val first = json.parseToJsonElement(response.body!!.string()).jsonObject["data"]?.jsonArray?.firstOrNull()?.jsonObject
                        ?: throw ModelResponseException("Image response had no data")
                    val b64 = first["b64_json"]?.jsonPrimitive?.contentOrNull
                        ?: throw ModelResponseException("Image response had no b64_json")
                    Base64.getDecoder().decode(b64)
                }
            }
        }

    /**
     * Vision chat: asks the model about an image using OpenAI-style `image_url` content parts.
     * Requires a multimodal model (e.g. llava / qwen2-vl served by llama.cpp or Ollama).
     */
    suspend fun describeImage(
        image: ByteArray,
        prompt: String,
        mimeType: String = "image/png",
        options: GenerationOptions = GenerationOptions()
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val dataUrl = "data:$mimeType;base64," + Base64.getEncoder().encodeToString(image)
            val body = buildJsonObject {
                put("model", config.model)
                put("messages", buildJsonArray {
                    add(buildJsonObject {
                        put("role", "user")
                        put("content", buildJsonArray {
                            add(buildJsonObject { put("type", "text"); put("text", prompt) })
                            add(buildJsonObject {
                                put("type", "image_url")
                                put("image_url", buildJsonObject { put("url", dataUrl) })
                            })
                        })
                    })
                })
                put("temperature", options.temperature)
                put("max_tokens", options.maxTokens)
            }
            execute(authorized(Request.Builder().url("$base/chat/completions")).post(body.toString().toRequestBody(jsonType)).build()).use { response ->
                if (!response.isSuccessful) {
                    throw ModelResponseException("Vision request failed: HTTP ${response.code}: ${response.body?.string()?.take(500)}")
                }
                readCompletion(response).ifBlank { throw ModelResponseException("Model returned an empty response") }
            }
        }
    }

    /** Image editing via `POST /images/edits`; returns decoded image bytes. */
    suspend fun editImage(image: File, prompt: String, size: String = "512x512", model: String = config.model): Result<ByteArray> =
        withContext(Dispatchers.IO) {
            runCatching {
                val form = MultipartBody.Builder().setType(MultipartBody.FORM)
                    .addFormDataPart("model", model)
                    .addFormDataPart("prompt", prompt)
                    .addFormDataPart("size", size)
                    .addFormDataPart("response_format", "b64_json")
                    .addFormDataPart("image", image.name, image.asRequestBody("image/png".toMediaType()))
                    .build()
                execute(authorized(Request.Builder().url("$base/images/edits")).post(form).build()).use { response ->
                    if (!response.isSuccessful) throw ModelResponseException("Image edit failed: HTTP ${response.code}")
                    val first = json.parseToJsonElement(response.body!!.string()).jsonObject["data"]?.jsonArray?.firstOrNull()?.jsonObject
                        ?: throw ModelResponseException("Image response had no data")
                    Base64.getDecoder().decode(first["b64_json"]?.jsonPrimitive?.contentOrNull
                        ?: throw ModelResponseException("Image response had no b64_json"))
                }
            }
        }

    private fun authorized(builder: Request.Builder): Request.Builder =
        config.apiKey?.let { builder.header("Authorization", "Bearer $it") } ?: builder

    private suspend fun execute(request: Request): Response = suspendCancellableCoroutine { cont ->
        val call: Call = http.newCall(request)
        cont.invokeOnCancellation { call.cancel() }
        try {
            cont.resume(call.execute())
        } catch (e: Exception) {
            if (!cont.isCancelled) cont.resumeWithException(e)
        }
    }

    companion object {
        fun defaultClient(timeoutSeconds: Long): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(timeoutSeconds, TimeUnit.SECONDS)
            .callTimeout(timeoutSeconds * 2, TimeUnit.SECONDS)
            .build()
    }
}

/** Process-wide model selection. There is no fallback model: unconfigured means failure. */
object LanguageModels {
    @Volatile
    private var configured: LanguageModel? = null

    /** The HTTP endpoint last configured, kept for embeddings/audio/images when chat runs on-device. */
    @Volatile
    private var endpoint: OpenAICompatibleModel? = null

    /**
     * Makes [model] the chat model. An on-device model (e.g. [LlamaCppModel]) leaves the HTTP
     * endpoint configured before in place for the operations only it serves.
     */
    fun configure(model: LanguageModel) {
        configured = model
        if (model is OpenAICompatibleModel) endpoint = model
    }

    /** Makes the OpenAI-compatible endpoint [config] the chat model (and the HTTP endpoint). */
    fun configure(config: ModelEndpointConfig) {
        configure(OpenAICompatibleModel(config))
    }

    /**
     * Sets the HTTP endpoint for embeddings, audio and images without changing the chat model
     * (used when chat runs on an on-device model).
     */
    fun configureEndpoint(config: ModelEndpointConfig) {
        endpoint = OpenAICompatibleModel(config)
    }

    fun current(): Result<LanguageModel> {
        configured?.let { return Result.success(it) }
        val fromEnv = ModelEndpointConfig.fromEnvironment() ?: return Result.failure(ModelNotConfiguredException())
        return Result.success(OpenAICompatibleModel(fromEnv).also { configured = it })
    }

    /** The configured OpenAI-compatible model, for endpoints beyond chat (embeddings, audio, images). */
    fun currentEndpoint(): Result<OpenAICompatibleModel> = current().mapCatching {
        it as? OpenAICompatibleModel
            ?: endpoint
            ?: throw IllegalStateException("The configured model (${it.modelId}) has no OpenAI-compatible endpoint for this operation")
    }

    @Volatile
    private var media: OpenAICompatibleModel? = null

    @Volatile
    private var vision: OpenAICompatibleModel? = null

    /** Server for speech and image models when it differs from the chat server. */
    fun configureMedia(config: ModelEndpointConfig) {
        media = OpenAICompatibleModel(config)
    }

    /** Server and model for image understanding when it differs from the chat model. */
    fun configureVision(config: ModelEndpointConfig) {
        vision = OpenAICompatibleModel(config)
    }

    /**
     * Applies the optional media and vision endpoints: a non-null config is configured as in
     * [configureMedia] / [configureVision]; null removes it, so that role falls back to the
     * environment or the main endpoint.
     */
    fun configureOptional(media: ModelEndpointConfig?, vision: ModelEndpointConfig?) {
        this.media = media?.let { OpenAICompatibleModel(it) }
        this.vision = vision?.let { OpenAICompatibleModel(it) }
    }

    /**
     * Endpoint serving speech (transcription, TTS) and image generation: the one configured with
     * [configureMedia] or TOGAI_MEDIA_BASE_URL, otherwise the main endpoint (one server for all).
     */
    fun currentMediaEndpoint(): Result<OpenAICompatibleModel> {
        media?.let { return Result.success(it) }
        System.getenv("TOGAI_MEDIA_BASE_URL")?.takeIf { it.isNotBlank() }?.let { url ->
            return Result.success(OpenAICompatibleModel(
                ModelEndpointConfig(url, System.getenv("TOGAI_MEDIA_MODEL") ?: "stable-diffusion", System.getenv("TOGAI_LLM_API_KEY"), 600)
            ).also { media = it })
        }
        return currentEndpoint()
    }

    /**
     * Endpoint serving a vision-capable chat model: the one configured with [configureVision] or
     * TOGAI_VISION_BASE_URL / TOGAI_VISION_MODEL, otherwise the main endpoint.
     */
    fun currentVisionEndpoint(): Result<OpenAICompatibleModel> {
        vision?.let { return Result.success(it) }
        System.getenv("TOGAI_VISION_BASE_URL")?.takeIf { it.isNotBlank() }?.let { url ->
            return Result.success(OpenAICompatibleModel(
                ModelEndpointConfig(url, System.getenv("TOGAI_VISION_MODEL") ?: "nanollava", System.getenv("TOGAI_LLM_API_KEY"), 600)
            ).also { vision = it })
        }
        return currentEndpoint()
    }

    /** Run [block] with the configured model, propagating "not configured" as a failure. */
    suspend fun <T> with(block: suspend (LanguageModel) -> Result<T>): Result<T> =
        current().fold(onSuccess = { block(it) }, onFailure = { Result.failure(it) })
}
