package org.ninelym.togai.ai

import org.ninelym.llm.ChatMessage
import org.ninelym.llm.GenerationOptions
import org.ninelym.llm.ModelEndpointConfig
import org.ninelym.llm.OpenAICompatibleModel

/**
 * The outcome of real requests to a model endpoint, as shown on the settings and status screens.
 */
data class ProbeResult(
    /** Endpoint that was contacted. */
    val baseUrl: String,
    /** Model the endpoint is configured with. */
    val model: String,
    /** Model ids the server listed (`GET /models`), or null if that request failed. */
    val servedModels: List<String>?,
    /** The model's reply to the test prompt, when a generation test was made and succeeded. */
    val reply: String?,
    /** Why the endpoint failed, or null if every request made succeeded. */
    val error: String?,
    /** Time taken by the requests, in milliseconds. */
    val elapsedMs: Long
) {
    /** The server answered `GET /models`. */
    val reachable: Boolean get() = servedModels != null

    /**
     * Whether the server lists [model]; null when unknown (unreachable, or the server lists no
     * models, as some servers do).
     */
    val modelListed: Boolean? get() = servedModels?.takeIf { it.isNotEmpty() }?.let { model in it }

    /** Every request succeeded. */
    val ok: Boolean get() = error == null
}

/** Makes real requests to a model endpoint to see whether it works. */
object EndpointProbe {

    /** Prompt sent by [generation]; any reply proves the model generates. */
    const val TEST_PROMPT = "Reply with the single word OK."

    /** `GET /models` on [config]'s server: is it reachable, and does it list the model? */
    suspend fun reachability(config: ModelEndpointConfig): ProbeResult {
        val started = System.currentTimeMillis()
        val served = OpenAICompatibleModel(config.copy(timeoutSeconds = 15)).listModels()
        val elapsed = System.currentTimeMillis() - started
        return served.fold(
            onSuccess = { models ->
                val missing = models.isNotEmpty() && config.model !in models
                ProbeResult(
                    config.baseUrl, config.model, models, null,
                    if (missing) "The server does not list model \u201c${config.model}\u201d (it lists: ${models.joinToString()})" else null,
                    elapsed
                )
            },
            onFailure = { ProbeResult(config.baseUrl, config.model, null, null, describe(it), elapsed) }
        )
    }

    /**
     * [reachability], then a short chat request with [TEST_PROMPT]: the reply (or the error) is
     * exactly what the model server returned.
     */
    suspend fun generation(config: ModelEndpointConfig): ProbeResult {
        val listed = reachability(config)
        if (!listed.ok) return listed
        val started = System.currentTimeMillis()
        val reply = OpenAICompatibleModel(config).chat(
            listOf(ChatMessage.user(TEST_PROMPT)),
            GenerationOptions(temperature = 0f, maxTokens = 16)
        )
        val elapsed = listed.elapsedMs + (System.currentTimeMillis() - started)
        return reply.fold(
            onSuccess = { listed.copy(reply = it, elapsedMs = elapsed) },
            onFailure = { listed.copy(error = "Generation failed: ${describe(it)}", elapsedMs = elapsed) }
        )
    }

    private fun describe(error: Throwable): String =
        error.message?.takeIf { it.isNotBlank() }?.let { "${error.javaClass.simpleName}: $it" } ?: error.javaClass.simpleName
}
