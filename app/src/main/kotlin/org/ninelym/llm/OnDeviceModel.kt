package org.ninelym.llm

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.Closeable
import java.io.File

/**
 * The on-device chat model chosen in the settings: a GGUF file run by llama.cpp
 * ([LlamaCppModel]). The file is loaded on first use (or by [ensureLoaded]), so configuring it at
 * startup costs nothing; a missing native library or an unloadable file makes every request fail
 * with that reason.
 *
 * @property file the GGUF file in the app's model directory.
 * @property contextSize context window in tokens.
 * @property threads CPU threads for generation.
 */
class OnDeviceModel(
    val file: File,
    val contextSize: Int = DEFAULT_CONTEXT,
    val threads: Int = LlamaCppModel.defaultThreads()
) : LanguageModel, Closeable {

    override val modelId: String get() = file.name

    private val mutex = Mutex()

    @Volatile
    private var loaded: LlamaCppModel? = null

    @Volatile
    private var closed = false

    /** The loaded model, or null before the first request. */
    val model: LlamaCppModel? get() = loaded

    /** Loads the GGUF file if it isn't loaded yet. */
    suspend fun ensureLoaded(): Result<LlamaCppModel> = mutex.withLock {
        if (closed) return@withLock Result.failure(IllegalStateException("On-device model ${file.name} was unloaded"))
        loaded?.let { return@withLock Result.success(it) }
        LlamaCppModel.load(file, contextSize, threads).mapCatching {
            if (closed) {
                it.close()
                throw IllegalStateException("On-device model ${file.name} was unloaded")
            }
            loaded = it
            it
        }
    }

    override suspend fun chat(
        messages: List<ChatMessage>,
        options: GenerationOptions,
        onToken: ((String) -> Unit)?
    ): Result<String> = ensureLoaded().fold(
        onSuccess = { it.chat(messages, options, onToken) },
        onFailure = { Result.failure(it) }
    )

    /** Frees the native model; later requests fail. */
    override fun close() {
        closed = true
        loaded?.close()
        loaded = null
    }

    /** Default context window. */
    companion object {
        /** Tokens of context used unless the settings say otherwise. */
        const val DEFAULT_CONTEXT = 4096
    }
}
