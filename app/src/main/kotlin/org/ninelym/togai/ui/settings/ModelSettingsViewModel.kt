package org.ninelym.togai.ui.settings

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelProvider.AndroidViewModelFactory.Companion.APPLICATION_KEY
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.ninelym.llm.ModelEndpointConfig
import org.ninelym.togai.TogaiApplication
import org.ninelym.togai.ai.EndpointProbe
import org.ninelym.togai.ai.ModelSettings
import org.ninelym.togai.ai.ProbeResult

/** The editable fields of the model settings form. */
data class ModelSettingsForm(
    /** Chat endpoint base URL, e.g. `http://127.0.0.1:11434/v1`. */
    val baseUrl: String = "",
    /** Chat model id. */
    val model: String = "",
    /** Chat API key (blank: none). */
    val apiKey: String = "",
    /** Optional media endpoint base URL (blank: the chat endpoint serves speech and images). */
    val mediaBaseUrl: String = "",
    /** Image model on the media endpoint. */
    val mediaModel: String = "",
    /** API key of the media endpoint (blank: none). */
    val mediaApiKey: String = "",
    /** Optional vision endpoint base URL (blank: the chat model is used for images). */
    val visionBaseUrl: String = "",
    /** Vision model id. */
    val visionModel: String = "",
    /** API key of the vision endpoint (blank: none). */
    val visionApiKey: String = ""
) {
    companion object {
        /** The form showing stored [endpoints]. */
        fun of(endpoints: ModelSettings.Endpoints) = ModelSettingsForm(
            baseUrl = endpoints.chat.baseUrl,
            model = endpoints.chat.model,
            apiKey = endpoints.chat.apiKey.orEmpty(),
            mediaBaseUrl = endpoints.media?.baseUrl.orEmpty(),
            mediaModel = endpoints.media?.model.orEmpty(),
            mediaApiKey = endpoints.media?.apiKey.orEmpty(),
            visionBaseUrl = endpoints.vision?.baseUrl.orEmpty(),
            visionModel = endpoints.vision?.model.orEmpty(),
            visionApiKey = endpoints.vision?.apiKey.orEmpty()
        )
    }

    /**
     * The endpoints this form describes, or a failure naming the first invalid field. URLs must be
     * http(s); an optional endpoint is absent when its URL is blank.
     */
    fun toEndpoints(): Result<ModelSettings.Endpoints> = runCatching {
        fun url(value: String, field: String): String {
            return value.trim().trimEnd('/').takeIfHttpUrl()
                ?: throw IllegalArgumentException("$field must be an http:// or https:// URL")
        }
        fun optional(base: String, model: String, key: String, defaultModel: String, field: String): ModelEndpointConfig? =
            base.takeIf { it.isNotBlank() }?.let {
                ModelEndpointConfig(url(it, field), model.trim().ifBlank { defaultModel }, key.trim().ifBlank { null })
            }
        require(model.isNotBlank()) { "Chat model must not be empty" }
        ModelSettings.Endpoints(
            chat = ModelEndpointConfig(url(baseUrl, "Chat base URL"), model.trim(), apiKey.trim().ifBlank { null }),
            media = optional(mediaBaseUrl, mediaModel, mediaApiKey, ModelSettings.DEFAULT_MEDIA_MODEL, "Media base URL"),
            vision = optional(visionBaseUrl, visionModel, visionApiKey, ModelSettings.DEFAULT_VISION_MODEL, "Vision base URL")
        )
    }

    private fun String.takeIfHttpUrl(): String? {
        val uri = runCatching { java.net.URI(this) }.getOrNull() ?: return null
        if (uri.scheme?.lowercase() !in setOf("http", "https") || uri.host.isNullOrBlank()) return null
        return this
    }
}

/** Which endpoint a connection test was for. */
enum class EndpointRole { CHAT, MEDIA, VISION }

/** A connection test in progress or finished. */
sealed class ConnectionTest {
    /** Requests are being made. */
    object Running : ConnectionTest()

    /** The endpoint answered (or failed) as recorded in [result]. */
    data class Done(val result: ProbeResult) : ConnectionTest()

    /** The form was invalid, so no request was made. */
    data class Invalid(val message: String) : ConnectionTest()
}

/**
 * State and actions of the model settings screen: edits the stored endpoints ([ModelSettings]),
 * saves and applies them to the running app, and tests them with real requests.
 *
 * @param applyLive makes saved endpoints the ones the app uses right away.
 */
class ModelSettingsViewModel(
    private val context: Context,
    private val applyLive: (ModelSettings.Endpoints) -> Unit
) : ViewModel() {

    private val _form = MutableStateFlow(ModelSettingsForm.of(ModelSettings.loadAll(context)))

    /** The form as currently edited. */
    val form: StateFlow<ModelSettingsForm> = _form.asStateFlow()

    private val _message = MutableStateFlow<String?>(null)

    /** Result of the last save (or why it failed). */
    val message: StateFlow<String?> = _message.asStateFlow()

    private val _tests = MutableStateFlow<Map<EndpointRole, ConnectionTest>>(emptyMap())

    /** Connection tests per endpoint. */
    val tests: StateFlow<Map<EndpointRole, ConnectionTest>> = _tests.asStateFlow()

    private val testJobs = mutableMapOf<EndpointRole, Job>()

    /** Changes the form. */
    fun edit(change: (ModelSettingsForm) -> ModelSettingsForm) {
        _form.update(change)
        _message.value = null
    }

    /** Validates, stores and applies the form; returns whether it was saved. */
    fun save(): Boolean {
        val endpoints = _form.value.toEndpoints().getOrElse {
            _message.value = it.message
            return false
        }
        ModelSettings.saveAll(context, endpoints)
        applyLive(endpoints)
        _form.value = ModelSettingsForm.of(endpoints)
        _message.value = "Saved. New requests use ${endpoints.chat.model} at ${endpoints.chat.baseUrl}."
        return true
    }

    /**
     * Tests one endpoint as currently entered (saved or not): the chat endpoint lists its models
     * and generates a short reply; the media and vision endpoints list their models.
     */
    fun test(role: EndpointRole) {
        val endpoints = _form.value.toEndpoints().getOrElse {
            _tests.update { tests -> tests + (role to ConnectionTest.Invalid(it.message ?: "Invalid settings")) }
            return
        }
        val config = when (role) {
            EndpointRole.CHAT -> endpoints.chat
            EndpointRole.MEDIA -> endpoints.media
            EndpointRole.VISION -> endpoints.vision
        } ?: run {
            _tests.update { it + (role to ConnectionTest.Invalid("No separate endpoint is set; the chat endpoint is used.")) }
            return
        }
        testJobs[role]?.cancel()
        _tests.update { it + (role to ConnectionTest.Running) }
        testJobs[role] = viewModelScope.launch {
            val result = if (role == EndpointRole.CHAT) EndpointProbe.generation(config) else EndpointProbe.reachability(config)
            _tests.update { it + (role to ConnectionTest.Done(result)) }
        }
    }

    companion object {
        /** Creates the view model for the app: saving applies the endpoints to the running app. */
        val Factory: ViewModelProvider.Factory = viewModelFactory {
            initializer {
                val app = this[APPLICATION_KEY] as TogaiApplication
                ModelSettingsViewModel(app) { endpoints ->
                    ModelSettings.apply(endpoints)
                    // The chat service connects again with the new model on its next request
                    app.layla.inferenceService.reconfigure()
                }
            }
        }
    }
}
