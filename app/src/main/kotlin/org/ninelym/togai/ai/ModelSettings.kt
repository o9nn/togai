package org.ninelym.togai.ai

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import org.ninelym.llm.LanguageModels
import org.ninelym.llm.ModelEndpointConfig
import org.ninelym.llm.OnDeviceModel
import java.io.File
import java.io.IOException

/**
 * Persisted language-model endpoints. Defaults to a locally served Ollama model; if nothing is
 * serving there, model calls fail and the failure is shown to the user.
 *
 * The chat endpoint is always set; the media endpoint (speech and image models) and the vision
 * endpoint are optional, and when absent the chat endpoint serves those roles.
 *
 * Instead of the chat endpoint, chat can run on an on-device GGUF model ([OnDeviceChoice]): the
 * file is imported into `filesDir/models` and run by llama.cpp; the HTTP endpoints then still serve
 * embeddings, speech and images.
 */
object ModelSettings {
    private const val PREFS = "togai_llm"

    /** Chat endpoint used until the user saves another one. */
    const val DEFAULT_BASE_URL = "http://127.0.0.1:11434/v1"

    /** Chat model used until the user saves another one. */
    const val DEFAULT_MODEL = "llama3.2"

    /** Image model name suggested for a media endpoint saved without a model. */
    const val DEFAULT_MEDIA_MODEL = "stable-diffusion"

    /** Vision model name suggested for a vision endpoint saved without a model. */
    const val DEFAULT_VISION_MODEL = "nanollava"

    /** Every stored endpoint setting. */
    data class Endpoints(
        /** The chat model endpoint. */
        val chat: ModelEndpointConfig,
        /** Optional server for speech and image models. */
        val media: ModelEndpointConfig? = null,
        /** Optional vision-capable model. */
        val vision: ModelEndpointConfig? = null
    )

    /** The stored chat endpoint (the defaults if none was saved). */
    fun load(context: Context): ModelEndpointConfig {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return ModelEndpointConfig(
            baseUrl = prefs.getString("base_url", null) ?: DEFAULT_BASE_URL,
            model = prefs.getString("model", null) ?: DEFAULT_MODEL,
            apiKey = prefs.getString("api_key", null)?.takeIf { it.isNotBlank() }
        )
    }

    /** Optional separate server for speech and image models (null: the main endpoint serves them). */
    fun loadMedia(context: Context): ModelEndpointConfig? = loadOptional(context, "media", DEFAULT_MEDIA_MODEL)

    /** Optional separate vision-capable model (null: the main model is used). */
    fun loadVision(context: Context): ModelEndpointConfig? = loadOptional(context, "vision", DEFAULT_VISION_MODEL)

    /** All stored endpoints. */
    fun loadAll(context: Context): Endpoints = Endpoints(load(context), loadMedia(context), loadVision(context))

    private fun loadOptional(context: Context, prefix: String, defaultModel: String): ModelEndpointConfig? {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val url = prefs.getString("${prefix}_base_url", null)?.takeIf { it.isNotBlank() } ?: return null
        // Settings saved before endpoints had their own key used the chat key
        val key = if (prefs.contains("${prefix}_api_key")) prefs.getString("${prefix}_api_key", null) else prefs.getString("api_key", null)
        return ModelEndpointConfig(
            url,
            prefs.getString("${prefix}_model", null)?.takeIf { it.isNotBlank() } ?: defaultModel,
            key?.takeIf { it.isNotBlank() }
        )
    }

    /** Stores the chat endpoint. */
    fun save(context: Context, config: ModelEndpointConfig) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString("base_url", config.baseUrl)
            .putString("model", config.model)
            .putString("api_key", config.apiKey)
            .apply()
    }

    /** Stores every endpoint; a null optional endpoint is removed. */
    fun saveAll(context: Context, endpoints: Endpoints) {
        save(context, endpoints.chat)
        val editor = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
        for ((prefix, config) in listOf("media" to endpoints.media, "vision" to endpoints.vision)) {
            if (config == null) {
                editor.remove("${prefix}_base_url").remove("${prefix}_model").remove("${prefix}_api_key")
            } else {
                editor.putString("${prefix}_base_url", config.baseUrl)
                    .putString("${prefix}_model", config.model)
                    .putString("${prefix}_api_key", config.apiKey.orEmpty())
            }
        }
        editor.apply()
    }

    /** Makes [endpoints] the process-wide models in [LanguageModels] (chat over HTTP). */
    fun apply(endpoints: Endpoints) {
        LanguageModels.configure(endpoints.chat)
        LanguageModels.configureOptional(endpoints.media, endpoints.vision)
    }

    /**
     * Makes the stored choice the process-wide models: [endpoints] as in [apply], and, when an
     * on-device model is selected and its file exists, that model for chat (the chat endpoint
     * then only serves embeddings/audio/images). Called at startup and after settings change.
     */
    fun apply(context: Context, endpoints: Endpoints = loadAll(context)) {
        val choice = loadOnDevice(context)
        if (choice == null) {
            apply(endpoints)
            releaseOnDevice()
            return
        }
        LanguageModels.configure(onDeviceModel(choice))
        LanguageModels.configureEndpoint(endpoints.chat)
        LanguageModels.configureOptional(endpoints.media, endpoints.vision)
    }

    // ------------------------------------------------------------------------------------------
    // On-device (GGUF) chat model
    // ------------------------------------------------------------------------------------------

    /** First bytes of every GGUF file. */
    private val GGUF_MAGIC = byteArrayOf('G'.code.toByte(), 'G'.code.toByte(), 'U'.code.toByte(), 'F'.code.toByte())

    /**
     * The selected on-device chat model.
     *
     * @property file the imported GGUF file.
     * @property contextSize context window in tokens.
     */
    data class OnDeviceChoice(val file: File, val contextSize: Int)

    /** Directory the imported GGUF models are kept in (`filesDir/models`). */
    fun modelsDir(context: Context): File = File(context.filesDir, "models")

    /** The imported GGUF models, by name. */
    fun importedModels(context: Context): List<File> =
        modelsDir(context).listFiles { f -> f.isFile && f.name.endsWith(".gguf", ignoreCase = true) }
            ?.sortedBy { it.name.lowercase() } ?: emptyList()

    /**
     * The on-device model chat runs on, or null when chat uses the HTTP endpoint (or the selected
     * file no longer exists).
     */
    fun loadOnDevice(context: Context): OnDeviceChoice? {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (prefs.getString("chat_backend", null) != "on_device") return null
        val name = prefs.getString("on_device_model", null) ?: return null
        val file = File(modelsDir(context), name).takeIf { it.isFile } ?: return null
        return OnDeviceChoice(file, prefs.getInt("on_device_context", OnDeviceModel.DEFAULT_CONTEXT))
    }

    /** The imported model that is (or was last) selected, whether or not chat currently uses it. */
    fun selectedModelName(context: Context): String? =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("on_device_model", null)

    /** Context size stored for the on-device model. */
    fun onDeviceContextSize(context: Context): Int =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt("on_device_context", OnDeviceModel.DEFAULT_CONTEXT)

    /** Stores [file] (in [modelsDir]) as the chat model with a [contextSize]-token context. */
    fun selectOnDevice(context: Context, file: File, contextSize: Int = onDeviceContextSize(context)) {
        require(file.parentFile?.canonicalFile == modelsDir(context).canonicalFile && file.isFile) {
            "${file.name} is not an imported model"
        }
        require(contextSize in 128..131_072) { "Context size must be between 128 and 131072 tokens" }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString("chat_backend", "on_device")
            .putString("on_device_model", file.name)
            .putInt("on_device_context", contextSize)
            .apply()
    }

    /** Stores that chat uses the HTTP endpoint again (the imported models are kept). */
    fun selectEndpoint(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString("chat_backend", "endpoint").apply()
    }

    /**
     * Copies the document at [uri] (picked with the system file picker) into [modelsDir] and
     * returns the new file. Rejects files that are not GGUF; [onProgress] receives bytes copied
     * and the total (-1 when unknown). Runs blocking I/O: call off the main thread.
     */
    fun importModel(context: Context, uri: Uri, onProgress: (Long, Long) -> Unit = { _, _ -> }): File {
        val resolver = context.contentResolver
        var displayName: String? = null
        var size = -1L
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                c.getColumnIndex(OpenableColumns.DISPLAY_NAME).takeIf { it >= 0 && !c.isNull(it) }?.let { displayName = c.getString(it) }
                c.getColumnIndex(OpenableColumns.SIZE).takeIf { it >= 0 && !c.isNull(it) }?.let { size = c.getLong(it) }
            }
        }
        val base = (displayName ?: uri.lastPathSegment ?: "model").substringAfterLast('/')
            .replace(Regex("[^A-Za-z0-9._-]"), "_").ifBlank { "model" }
        val name = if (base.endsWith(".gguf", ignoreCase = true)) base else "$base.gguf"
        val dir = modelsDir(context).apply { mkdirs() }
        val target = File(dir, name)
        val partial = File(dir, "$name.part")
        try {
            val input = resolver.openInputStream(uri) ?: throw IOException("Cannot open $uri")
            input.use { stream ->
                val magic = ByteArray(4)
                val n = stream.readNBytesCompat(magic)
                if (n < 4 || !magic.contentEquals(GGUF_MAGIC)) {
                    throw IllegalArgumentException("$name is not a GGUF model file (it does not start with \"GGUF\")")
                }
                partial.outputStream().use { out ->
                    out.write(magic)
                    var copied = 4L
                    val buffer = ByteArray(1 shl 20)
                    while (true) {
                        val read = stream.read(buffer)
                        if (read < 0) break
                        out.write(buffer, 0, read)
                        copied += read
                        onProgress(copied, size)
                    }
                    onProgress(copied, size)
                }
            }
            if (target.exists() && !target.delete()) throw IOException("Cannot replace $target")
            if (!partial.renameTo(target)) throw IOException("Cannot move the model into $dir")
            return target
        } finally {
            partial.delete()
        }
    }

    /** Deletes an imported model; when it was the chat model, chat goes back to the HTTP endpoint. */
    fun deleteModel(context: Context, file: File) {
        if (selectedModelName(context) == file.name) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .remove("on_device_model").putString("chat_backend", "endpoint").apply()
            if (sharedOnDevice?.file == file) releaseOnDevice()
        }
        file.delete()
    }

    @Volatile
    private var sharedOnDevice: OnDeviceModel? = null

    /**
     * The process-wide [OnDeviceModel] for [choice]: the same instance while the choice stays the
     * same (one copy of the weights in memory); a different choice frees the previous one.
     */
    @Synchronized
    fun onDeviceModel(choice: OnDeviceChoice): OnDeviceModel {
        sharedOnDevice?.let { current ->
            if (current.file == choice.file && current.contextSize == choice.contextSize) return current
            current.close()
        }
        return OnDeviceModel(choice.file, choice.contextSize).also { sharedOnDevice = it }
    }

    @Synchronized
    private fun releaseOnDevice() {
        sharedOnDevice?.close()
        sharedOnDevice = null
    }

    private fun java.io.InputStream.readNBytesCompat(buffer: ByteArray): Int {
        var total = 0
        while (total < buffer.size) {
            val n = read(buffer, total, buffer.size - total)
            if (n < 0) break
            total += n
        }
        return total
    }
}
