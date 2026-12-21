package org.ninelym.jni

import org.ninelym.native.NativeLibraryLoader
import java.io.File

/**
 * JNI bindings to llama.cpp (`libllama-jni.so`, built from app/src/main/cpp/llama_jni.cpp against
 * the llama.cpp release pinned in app/src/main/cpp/CMakeLists.txt).
 *
 * A loaded GGUF model is addressed by an opaque native handle from [loadModel]; free it with
 * [freeModel]. Every call first makes sure the native library is loaded: on Android through
 * [NativeLibraryLoader.requireLibrary], so a build without the library fails with an
 * [IllegalStateException] naming it instead of an [UnsatisfiedLinkError]. Host JVM tests load a
 * host build of the same library with [loadFrom].
 *
 * Native failures (unreadable model, unsupported chat template, prompt longer than the context...)
 * are thrown as [IllegalArgumentException] / [IllegalStateException] with llama.cpp's reason.
 */
object LlamaCppJni {

    /** Name of the JNI library (`libllama-jni.so`). */
    const val LIBRARY = "llama-jni"

    @Volatile
    private var loaded = false

    /** Receives generated text while [generate] runs. */
    fun interface TokenCallback {
        /**
         * Called with each decoded piece of text (complete UTF-8 characters) as soon as it is
         * generated, on the generating thread. Return false to stop generating.
         */
        fun onToken(piece: String): Boolean
    }

    /** Why a generation ended. */
    enum class FinishReason {
        /** The model produced an end-of-generation token. */
        END_OF_GENERATION,
        /** [SamplingParams.maxTokens] tokens were generated. */
        MAX_TOKENS,
        /** [cancel] was called. */
        CANCELLED,
        /** The context window is full. */
        CONTEXT_FULL,
        /** The [TokenCallback] returned false. */
        STOPPED_BY_CALLBACK
    }

    /**
     * Sampling settings for [generate].
     *
     * @property temperature 0 or less samples greedily (deterministic without a seed).
     * @property topP nucleus sampling threshold (1 disables it).
     * @property topK keeps the k most likely tokens (0 disables it).
     * @property minP drops tokens below minP times the top probability (0 disables it).
     * @property repeatPenalty penalty for tokens among the last [repeatLastN] (1 disables it).
     * @property repeatLastN how many recent tokens the repeat penalty looks at.
     * @property seed random seed; negative picks a random one.
     * @property maxTokens upper bound on generated tokens.
     */
    data class SamplingParams(
        val temperature: Float = 0.7f,
        val topP: Float = 0.9f,
        val topK: Int = 40,
        val minP: Float = 0.05f,
        val repeatPenalty: Float = 1.1f,
        val repeatLastN: Int = 64,
        val seed: Long = -1,
        val maxTokens: Int = 512
    )

    /**
     * Token counts of one [generate] call.
     *
     * @property promptTokens tokens in the prompt.
     * @property reusedTokens prompt tokens whose state was still cached from the previous call.
     * @property generatedTokens tokens generated.
     * @property finishReason why generation stopped.
     */
    data class GenerationStats(
        val promptTokens: Int,
        val reusedTokens: Int,
        val generatedTokens: Int,
        val finishReason: FinishReason
    )

    /**
     * Facts about a loaded model.
     *
     * @property description llama.cpp's summary (architecture, size, quantization type).
     * @property sizeBytes bytes of tensor data.
     * @property parameterCount number of parameters.
     * @property trainedContext context length the model was trained with.
     * @property contextSize context length of the loaded session.
     * @property vocabularySize number of tokens in the vocabulary.
     * @property chatTemplate the GGUF's chat template, or null when it has none.
     * @property metadata every GGUF metadata key/value (prefixed `gguf.`), values as strings.
     */
    data class ModelInfo(
        val description: String,
        val sizeBytes: Long,
        val parameterCount: Long,
        val trainedContext: Int,
        val contextSize: Int,
        val vocabularySize: Int,
        val chatTemplate: String?,
        val metadata: Map<String, String>
    )

    /** Whether the native library is loaded in this process. */
    fun isLoaded(): Boolean = loaded

    /**
     * Loads `libllama-jni.so` (and through it libllama/libggml) from the APK. Throws
     * [IllegalStateException] naming the library when it is not packaged.
     */
    fun ensureLoaded() {
        if (loaded) return
        synchronized(this) {
            if (loaded) return
            NativeLibraryLoader.requireLibrary(LIBRARY)
            check(nativeInit()) { "llama.cpp found no ggml CPU backend (libggml-cpu-*.so not packaged next to lib$LIBRARY.so)" }
            loaded = true
        }
    }

    /**
     * Loads the JNI library from an explicit file, e.g. the host build used by JVM tests
     * (`app/build/host-native/lib/libllama-jni.so`). Its dependencies must be next to it.
     */
    fun loadFrom(library: File) {
        synchronized(this) {
            if (loaded) return
            require(library.isFile) { "No such native library: $library" }
            System.load(library.absolutePath)
            check(nativeInit()) { "llama.cpp found no ggml CPU backend" }
            loaded = true
        }
    }

    /** llama.cpp release this library was built from, e.g. `llama.cpp b13368 (7b923e6…)`. */
    fun version(): String {
        ensureLoaded()
        return nativeVersion()
    }

    /** CPU features and backends llama.cpp uses on this device. */
    fun systemInfo(): String {
        ensureLoaded()
        return nativeSystemInfo()
    }

    /**
     * Loads a GGUF model with a context of [contextSize] tokens (0: the model's training context,
     * at most 4096) and [threads] CPU threads. Returns the session handle.
     */
    fun loadModel(path: String, contextSize: Int, threads: Int): Long {
        ensureLoaded()
        return nativeLoadModel(path, contextSize, threads)
    }

    /** Frees a model session; a running [generate] on it is cancelled first. */
    fun freeModel(handle: Long) {
        if (handle != 0L && loaded) nativeFreeModel(handle)
    }

    /**
     * Formats a conversation with `llama_chat_apply_template`. [messages] are (role, content)
     * pairs with roles `system`, `user`, `assistant`. [template] null uses the model's own template
     * (failing when the GGUF has none); otherwise it is a built-in template name such as `chatml`
     * or a template string llama.cpp recognises.
     */
    fun applyChatTemplate(
        handle: Long,
        messages: List<Pair<String, String>>,
        addAssistantPrompt: Boolean = true,
        template: String? = null
    ): String {
        ensureLoaded()
        return nativeApplyChatTemplate(
            handle,
            messages.map { it.first }.toTypedArray(),
            messages.map { it.second }.toTypedArray(),
            addAssistantPrompt,
            template
        )
    }

    /** Tokenizes [text]; [addSpecial] adds BOS etc., [parseSpecial] turns `<|...|>` markup into special tokens. */
    fun tokenize(handle: Long, text: String, addSpecial: Boolean = true, parseSpecial: Boolean = true): IntArray {
        ensureLoaded()
        return nativeTokenize(handle, text, addSpecial, parseSpecial)
    }

    /** Text of [tokens] (special tokens are not rendered). */
    fun detokenize(handle: Long, tokens: IntArray): String {
        ensureLoaded()
        return nativeDetokenize(handle, tokens)
    }

    /**
     * Generates a continuation of the already formatted [prompt], streaming text to [callback].
     * Blocks until generation ends; [cancel] from another thread stops it. Tokens shared with the
     * previous prompt of this session are taken from the KV cache instead of being evaluated.
     */
    fun generate(handle: Long, prompt: String, params: SamplingParams, callback: TokenCallback): GenerationStats {
        ensureLoaded()
        val r = nativeGenerate(
            handle, prompt, params.temperature, params.topP, params.topK, params.minP,
            params.repeatPenalty, params.repeatLastN, params.seed, params.maxTokens, callback
        )
        return GenerationStats(r[0], r[1], r[2], FinishReason.values()[r[3]])
    }

    /** Asks a running [generate] on [handle] to stop (also interrupts prompt evaluation). */
    fun cancel(handle: Long) {
        if (handle != 0L && loaded) nativeCancel(handle)
    }

    /** Drops the cached conversation state, so the next prompt is evaluated from scratch. */
    fun clearCache(handle: Long) {
        ensureLoaded()
        nativeClearCache(handle)
    }

    /** Metadata of a loaded model. */
    fun modelInfo(handle: Long): ModelInfo {
        ensureLoaded()
        val kv = nativeModelInfo(handle)
        val map = LinkedHashMap<String, String>()
        for (i in 0 until kv.size - 1 step 2) map[kv[i]] = kv[i + 1]
        return ModelInfo(
            description = map["description"].orEmpty(),
            sizeBytes = map["size_bytes"]?.toLongOrNull() ?: 0L,
            parameterCount = map["n_params"]?.toLongOrNull() ?: 0L,
            trainedContext = map["n_ctx_train"]?.toIntOrNull() ?: 0,
            contextSize = map["n_ctx"]?.toIntOrNull() ?: 0,
            vocabularySize = map["n_vocab"]?.toIntOrNull() ?: 0,
            chatTemplate = map["chat_template"]?.takeIf { it.isNotEmpty() },
            metadata = map.filterKeys { it.startsWith("gguf.") }
        )
    }

    @JvmStatic private external fun nativeInit(): Boolean
    @JvmStatic private external fun nativeVersion(): String
    @JvmStatic private external fun nativeSystemInfo(): String
    @JvmStatic private external fun nativeLoadModel(path: String, nCtx: Int, nThreads: Int): Long
    @JvmStatic private external fun nativeFreeModel(handle: Long)
    @JvmStatic private external fun nativeCancel(handle: Long)
    @JvmStatic private external fun nativeClearCache(handle: Long)
    @JvmStatic private external fun nativeApplyChatTemplate(
        handle: Long, roles: Array<String>, contents: Array<String>, addAssistant: Boolean, template: String?
    ): String
    @JvmStatic private external fun nativeTokenize(handle: Long, text: String, addSpecial: Boolean, parseSpecial: Boolean): IntArray
    @JvmStatic private external fun nativeDetokenize(handle: Long, tokens: IntArray): String
    @JvmStatic private external fun nativeGenerate(
        handle: Long, prompt: String, temperature: Float, topP: Float, topK: Int, minP: Float,
        repeatPenalty: Float, repeatLastN: Int, seed: Long, maxTokens: Int, callback: TokenCallback
    ): IntArray
    @JvmStatic private external fun nativeModelInfo(handle: Long): Array<String>
}
