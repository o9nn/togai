package org.ninelym.togai.integration

import org.ninelym.llm.ChatMessage
import org.ninelym.llm.GenerationOptions
import org.ninelym.llm.LanguageModel
import org.ninelym.llm.LanguageModels

/** Supplies the language model for the Togai+ integrations; defaults to [LanguageModels.current]. */
typealias ModelProvider = () -> Result<LanguageModel>

/** Raised when the configured model is missing or its request fails; the message says why. */
class IntegrationModelException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

/**
 * Ask the configured model ([provider]) one question and return its reply text. Throws
 * [IntegrationModelException] when no model is configured or the request fails; there is no
 * fallback answer.
 */
suspend fun askModel(
    prompt: String,
    systemPrompt: String? = null,
    provider: ModelProvider = LanguageModels::current,
    options: GenerationOptions = GenerationOptions()
): String {
    val model = provider().getOrElse { throw IntegrationModelException(it.message ?: "No language model configured", it) }
    val messages = buildList {
        if (systemPrompt != null) add(ChatMessage.system(systemPrompt))
        add(ChatMessage.user(prompt))
    }
    return model.chat(messages, options).getOrElse {
        throw IntegrationModelException("Model request failed: ${it.message}", it)
    }
}
