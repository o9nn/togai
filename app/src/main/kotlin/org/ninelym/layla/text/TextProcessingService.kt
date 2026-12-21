package org.ninelym.layla.text

import org.ninelym.layla.memory.MemorySearchResult
import org.ninelym.layla.memory.MemoryStore
import org.ninelym.layla.memory.SaveOutcome
import org.ninelym.llm.ChatMessage
import org.ninelym.llm.GenerationOptions
import org.ninelym.llm.LanguageModel
import org.ninelym.llm.LanguageModels

/**
 * Text Processing Service: the logic behind the system-wide "Remember this" and "Chat with text"
 * actions (text selection toolbar and share sheet, see `org.ninelym.togai.text`).
 *
 * - [rememberText] stores the selected text in the persistent [MemoryStore] with its source app.
 * - [askAboutText] asks the configured language model about the selected text; it fails when no
 *   model is configured or reachable, never substituting a canned answer.
 *
 * @param memories supplies the memory store (resolved lazily because it needs an Android Context).
 * @param modelProvider the language model that answers questions about text.
 */
class TextProcessingService(
    private val memories: () -> MemoryStore,
    private val modelProvider: () -> Result<LanguageModel> = { LanguageModels.current() }
) {

    /**
     * "Layla, remember this!": save [text] as a memory. [sourcePackage]/[sourceLabel] identify the
     * app the text came from; [tags] default to [autoTags].
     */
    suspend fun rememberText(
        text: String,
        sourcePackage: String? = null,
        sourceLabel: String? = null,
        tags: List<String> = autoTags(text)
    ): Result<SaveOutcome> = runCatching { memories() }.fold(
        onSuccess = { it.remember(text, sourcePackage, sourceLabel, tags) },
        onFailure = { Result.failure(it) }
    )

    /**
     * "Chat with text": ask the model [question] about [text] (by default, to explain it), with
     * the user's relevant memories as context. [onToken] receives the reply as it streams.
     */
    suspend fun askAboutText(
        text: String,
        question: String? = null,
        sourceLabel: String? = null,
        onToken: ((String) -> Unit)? = null
    ): Result<String> = runCatching {
        val selected = text.trim()
        require(selected.isNotEmpty()) { "No text was selected" }
        val model = modelProvider().getOrThrow()
        val ask = question?.trim()?.takeIf { it.isNotEmpty() } ?: DEFAULT_QUESTION
        val memoryContext = memories().memoryContextFor("$ask\n${selected.take(MAX_TEXT_CHARS)}")
        val messages = buildList {
            add(ChatMessage.system(SYSTEM_PROMPT))
            if (memoryContext.isNotEmpty()) add(ChatMessage.system(memoryContext))
            add(ChatMessage.user(buildUserMessage(selected, ask, sourceLabel)))
        }
        model.chat(messages, GenerationOptions(maxTokens = 768), onToken).getOrThrow()
    }

    /** Search over the saved memories (see [MemoryStore.search]). */
    suspend fun searchMemories(query: String, limit: Int = 10): MemorySearchResult = memories().search(query, limit)

    /** Releases resources; the service holds none of its own. */
    fun shutdown() = Unit

    companion object {
        /** Question asked when the user doesn't type one. */
        const val DEFAULT_QUESTION = "What does this text say, and is there anything notable about it?"

        /** Longest selection sent to the model; longer text is cut and the model is told so. */
        const val MAX_TEXT_CHARS = 12_000

        private const val SYSTEM_PROMPT =
            "You are Layla, the user's personal assistant. The user selected some text in another app " +
                "and wants to talk about it. Answer the user's question about the text helpfully and concisely."

        /** Tags derived from the text's shape: links, email addresses, and long passages. */
        fun autoTags(text: String): List<String> = buildList {
            if (Regex("https?://\\S+").containsMatchIn(text)) add("url")
            if (Regex("[\\w.+-]+@[\\w-]+\\.[\\w.]+").containsMatchIn(text)) add("email")
            if (text.trim().split(Regex("\\s+")).size > 50) add("long-form")
        }

        /** The user turn sent to the model: the quoted selection, its source, and the question. */
        fun buildUserMessage(text: String, question: String, sourceLabel: String?): String = buildString {
            append("Selected text")
            sourceLabel?.let { append(" (from ").append(it).append(")") }
            append(":\n\"\"\"\n")
            append(text.take(MAX_TEXT_CHARS))
            append("\n\"\"\"\n")
            if (text.length > MAX_TEXT_CHARS) append("(The selection was cut to its first $MAX_TEXT_CHARS characters.)\n")
            append("\n").append(question)
        }
    }
}
