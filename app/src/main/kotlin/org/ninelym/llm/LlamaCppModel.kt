package org.ninelym.llm

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.ninelym.jni.LlamaCppJni
import java.io.Closeable
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * A GGUF language model run on the device by llama.cpp (through [LlamaCppJni]).
 *
 * Conversations are formatted with the model's own chat template (`llama_chat_apply_template`);
 * a GGUF without a template uses [fallbackTemplate]. Requests run one at a time per model; the KV
 * cache keeps the previous conversation, so a growing chat only evaluates its new messages.
 * Cancelling the calling coroutine stops generation within one token.
 *
 * Create with [load]; [close] frees the native memory.
 */
class LlamaCppModel private constructor(
    /** The GGUF file. */
    val file: File,
    /** Native session handle for [LlamaCppJni] calls (0 never occurs for a loaded model). */
    internal val handle: Long,
    /** Metadata of the loaded model. */
    val info: LlamaCppJni.ModelInfo,
    /** Chat template used when the GGUF has none (a llama.cpp built-in template name). */
    val fallbackTemplate: String
) : LanguageModel, Closeable {

    override val modelId: String = file.name

    private val mutex = Mutex()
    private val closed = AtomicBoolean(false)

    /** Statistics of the last finished generation, or null before the first one. */
    @Volatile
    var lastStats: LlamaCppJni.GenerationStats? = null
        private set

    /** The template [chat] formats conversations with: the model's own, else [fallbackTemplate]. */
    val chatTemplate: String get() = info.chatTemplate ?: fallbackTemplate

    /**
     * Formats [messages] as the prompt the model sees, ending with the assistant turn's header
     * when [addAssistantPrompt] is true.
     */
    fun formatPrompt(messages: List<ChatMessage>, addAssistantPrompt: Boolean = true): String {
        checkOpen()
        return LlamaCppJni.applyChatTemplate(
            handle,
            messages.map { it.role.wire to it.content },
            addAssistantPrompt,
            if (info.chatTemplate == null) fallbackTemplate else null
        )
    }

    /** Token ids of [text] in this model's vocabulary. */
    fun tokenize(text: String, addSpecial: Boolean = true): IntArray {
        checkOpen()
        return LlamaCppJni.tokenize(handle, text, addSpecial, parseSpecial = true)
    }

    /**
     * Generates a completion of the raw, already formatted [prompt] (no chat template applied).
     * [onToken] receives the text as it is generated; generation stops at an end-of-generation
     * token, [LlamaCppJni.SamplingParams.maxTokens] or the first of [stop] (which is not
     * included in the result).
     */
    suspend fun complete(
        prompt: String,
        params: LlamaCppJni.SamplingParams = LlamaCppJni.SamplingParams(),
        stop: List<String> = emptyList(),
        onToken: ((String) -> Unit)? = null
    ): Result<String> = runCatching {
        checkOpen()
        mutex.withLock { generateLocked(prompt, params, stop, onToken) }
    }

    override suspend fun chat(
        messages: List<ChatMessage>,
        options: GenerationOptions,
        onToken: ((String) -> Unit)?
    ): Result<String> = runCatching {
        checkOpen()
        // Grammar-constrained JSON isn't used; askJson() validates whatever the model returns
        val params = LlamaCppJni.SamplingParams(
            temperature = options.temperature,
            topP = options.topP,
            topK = options.topK,
            repeatPenalty = options.repeatPenalty,
            seed = options.seed ?: -1,
            maxTokens = options.maxTokens
        )
        mutex.withLock {
            val prompt = formatPrompt(messages)
            val text = generateLocked(prompt, params, options.stop, onToken)
            if (text.isBlank()) throw ModelResponseException("Model returned an empty response")
            text
        }
    }

    /** Stops a generation in progress (the call returns the text generated so far). */
    fun cancel() {
        if (!closed.get()) LlamaCppJni.cancel(handle)
    }

    /** Forgets the cached conversation state; the next request is evaluated from scratch. */
    suspend fun clearCache() {
        checkOpen()
        mutex.withLock { LlamaCppJni.clearCache(handle) }
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) LlamaCppJni.freeModel(handle)
    }

    private fun checkOpen() = check(!closed.get()) { "Model $modelId has been closed" }

    private suspend fun generateLocked(
        prompt: String,
        params: LlamaCppJni.SamplingParams,
        stop: List<String>,
        onToken: ((String) -> Unit)?
    ): String = coroutineScope {
        val filter = StopFilter(stop.filter { it.isNotEmpty() }, onToken)
        val finished = AtomicBoolean(false)
        // Cancelling this coroutine cancels the native generation
        val watcher = launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                awaitCancellation()
            } finally {
                if (!finished.get()) LlamaCppJni.cancel(handle)
            }
        }
        try {
            val stats = withContext(Dispatchers.Default) {
                LlamaCppJni.generate(handle, prompt, params) { piece -> filter.accept(piece) }
            }
            lastStats = stats
            filter.finish()
        } finally {
            finished.set(true)
            watcher.cancel()
        }
    }

    /**
     * Streams text through while holding back any tail that could be the start of a stop
     * sequence, and cuts the text at the first complete stop sequence.
     */
    private class StopFilter(private val stops: List<String>, private val sink: ((String) -> Unit)?) {
        private val text = StringBuilder()
        private var emitted = 0
        private var stoppedAt = -1

        /** Adds a generated piece; returns false once a stop sequence was produced. */
        fun accept(piece: String): Boolean {
            text.append(piece)
            for (s in stops) {
                val idx = text.indexOf(s, maxOf(0, emitted - s.length))
                if (idx >= 0 && (stoppedAt < 0 || idx < stoppedAt)) stoppedAt = idx
            }
            if (stoppedAt >= 0) {
                emitUpTo(stoppedAt)
                return false
            }
            val holdBack = stops.maxOfOrNull { longestPrefixSuffix(it) } ?: 0
            emitUpTo(text.length - holdBack)
            return true
        }

        /** The final text; emits what was held back when no stop sequence completed. */
        fun finish(): String {
            val end = if (stoppedAt >= 0) stoppedAt else text.length
            emitUpTo(end)
            return text.substring(0, end)
        }

        private fun emitUpTo(end: Int) {
            if (end > emitted) {
                sink?.invoke(text.substring(emitted, end))
                emitted = end
            }
        }

        /** Length of the longest suffix of the text that is a proper prefix of [stop]. */
        private fun longestPrefixSuffix(stop: String): Int {
            for (len in minOf(stop.length - 1, text.length) downTo 1) {
                if (text.regionMatches(text.length - len, stop, 0, len)) return len
            }
            return 0
        }
    }

    companion object {
        /** Template for GGUFs without one: ChatML, which llama.cpp's server also falls back to. */
        const val DEFAULT_FALLBACK_TEMPLATE = "chatml"

        /** Threads for generation: the performance cores of typical phones, at most 4. */
        fun defaultThreads(): Int = Runtime.getRuntime().availableProcessors().coerceIn(1, 4)

        /**
         * Loads [file] with a context of [contextSize] tokens (0: the model's training context,
         * at most 4096). Fails when the native library is missing or llama.cpp cannot load the file.
         */
        suspend fun load(
            file: File,
            contextSize: Int = 4096,
            threads: Int = defaultThreads(),
            fallbackTemplate: String = DEFAULT_FALLBACK_TEMPLATE
        ): Result<LlamaCppModel> = withContext(Dispatchers.IO) {
            runCatching {
                require(file.isFile) { "Model file not found: $file" }
                val handle = LlamaCppJni.loadModel(file.absolutePath, contextSize, threads)
                try {
                    LlamaCppModel(file, handle, LlamaCppJni.modelInfo(handle), fallbackTemplate)
                } catch (t: Throwable) {
                    LlamaCppJni.freeModel(handle)
                    throw t
                }
            }
        }
    }
}
