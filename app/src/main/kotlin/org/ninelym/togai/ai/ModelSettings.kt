package org.ninelym.togai.ai

import android.content.Context
import org.ninelym.llm.LanguageModels
import org.ninelym.llm.ModelEndpointConfig

/**
 * Persisted language-model endpoints. Defaults to a locally served Ollama model; if nothing is
 * serving there, model calls fail and the failure is shown to the user.
 *
 * The chat endpoint is always set; the media endpoint (speech and image models) and the vision
 * endpoint are optional, and when absent the chat endpoint serves those roles.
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

    /** Makes [endpoints] the process-wide models in [LanguageModels]. */
    fun apply(endpoints: Endpoints) {
        LanguageModels.configure(endpoints.chat)
        LanguageModels.configureOptional(endpoints.media, endpoints.vision)
    }
}
