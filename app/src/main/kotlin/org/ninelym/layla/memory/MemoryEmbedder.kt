package org.ninelym.layla.memory

import org.ninelym.llm.LanguageModels
import org.ninelym.llm.ModelResponseException
import org.ninelym.llm.OpenAICompatibleModel

/** Vectors produced by one embedding model. */
class EmbeddingBatch(
    /** Id of the model that produced [vectors]; vectors from different models are never compared. */
    val model: String,
    /** One vector per input text, in input order. */
    val vectors: List<FloatArray>
)

/** Computes embedding vectors for memory text. */
fun interface MemoryEmbedder {
    /**
     * Embed [texts]. Fails (rather than returning made-up vectors) when no embedding endpoint is
     * reachable or the server doesn't support embeddings.
     */
    suspend fun embed(texts: List<String>): Result<EmbeddingBatch>
}

/**
 * Embeds with the configured OpenAI-compatible server's `POST /embeddings`
 * ([OpenAICompatibleModel.embed]). The embedding model is [modelOverride] when it returns a value
 * (by default the `TOGAI_EMBEDDING_MODEL` environment variable), otherwise the chat model itself
 * (Ollama and llama.cpp `--embeddings` serve embeddings from the loaded model).
 */
class EndpointMemoryEmbedder(
    private val endpoint: () -> Result<OpenAICompatibleModel> = { LanguageModels.currentEndpoint() },
    private val modelOverride: () -> String? = { System.getenv("TOGAI_EMBEDDING_MODEL")?.takeIf { it.isNotBlank() } }
) : MemoryEmbedder {
    override suspend fun embed(texts: List<String>): Result<EmbeddingBatch> {
        if (texts.isEmpty()) return Result.success(EmbeddingBatch(modelOverride() ?: "", emptyList()))
        val server = endpoint().getOrElse { return Result.failure(it) }
        val model = modelOverride() ?: server.config.model
        return server.embed(texts, model).mapCatching { vectors ->
            if (vectors.size != texts.size) {
                throw ModelResponseException("Embedding server returned ${vectors.size} vectors for ${texts.size} inputs")
            }
            if (vectors.any { it.isEmpty() }) throw ModelResponseException("Embedding server returned an empty vector")
            EmbeddingBatch("${server.config.baseUrl.trimEnd('/')}#$model", vectors)
        }
    }
}
