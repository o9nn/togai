package org.ninelym.togai.ui.settings

import android.content.Context
import android.net.Uri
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
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import org.ninelym.llm.ChatMessage
import org.ninelym.llm.GenerationOptions
import org.ninelym.llm.ModelEndpointConfig
import org.ninelym.llm.OnDeviceModel
import java.io.File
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

/** An imported GGUF model as listed on the settings screen. */
data class OnDeviceModelFile(
    /** File name in the models directory. */
    val name: String,
    /** File size in bytes. */
    val sizeBytes: Long
)

/** The on-device model part of the settings screen. */
data class OnDeviceState(
    /** Imported GGUF models. */
    val models: List<OnDeviceModelFile> = emptyList(),
    /** Name of the selected model (null: none imported/selected). */
    val selected: String? = null,
    /** Whether chat runs on the selected on-device model instead of the chat endpoint. */
    val active: Boolean = false,
    /** Context window in tokens for the on-device model. */
    val contextSize: Int = OnDeviceModel.DEFAULT_CONTEXT,
    /** Import progress as (bytes copied, total bytes or -1), null when no import is running. */
    val importing: Pair<Long, Long>? = null,
    /** Result of the last on-device action (import, selection, deletion) or why it failed. */
    val message: String? = null
)

/** A real generation run with an on-device model. */
sealed class OnDeviceTest {
    /** Loading the model and generating. */
    object Running : OnDeviceTest()

    /**
     * The test finished.
     *
     * @property model file name of the tested model.
     * @property reply what the model generated (null on failure).
     * @property description llama.cpp's description of the model (architecture, size, type).
     * @property loadMs time to load the model (0 when it was already loaded).
     * @property tokensPerSecond generation speed.
     * @property error why the test failed, null when it worked.
     */
    data class Done(
        val model: String,
        val reply: String?,
        val description: String?,
        val loadMs: Long,
        val tokensPerSecond: Double?,
        val error: String?
    ) : OnDeviceTest()
}

/**
 * State and actions of the model settings screen: edits the stored endpoints ([ModelSettings]),
 * saves and applies them to the running app, and tests them with real requests. It also imports
 * GGUF models picked with the system file picker, selects one as the on-device chat model and
 * tests it with a real generation.
 *
 * @param applyLive makes the stored settings (the given endpoints plus the stored on-device
 *   choice) the ones the app uses right away.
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
        val onDevice = ModelSettings.loadOnDevice(context)
        _message.value = if (onDevice == null) {
            "Saved. New requests use ${endpoints.chat.model} at ${endpoints.chat.baseUrl}."
        } else {
            "Saved. Chat runs on ${onDevice.file.name} on this device; ${endpoints.chat.baseUrl} serves embeddings, speech and images."
        }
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

    private val _onDevice = MutableStateFlow(readOnDevice())

    /** Imported models and the on-device selection. */
    val onDevice: StateFlow<OnDeviceState> = _onDevice.asStateFlow()

    private val _onDeviceTest = MutableStateFlow<OnDeviceTest?>(null)

    /** The last on-device generation test. */
    val onDeviceTest: StateFlow<OnDeviceTest?> = _onDeviceTest.asStateFlow()

    private fun readOnDevice(message: String? = null, importing: Pair<Long, Long>? = null) = OnDeviceState(
        models = ModelSettings.importedModels(context).map { OnDeviceModelFile(it.name, it.length()) },
        selected = ModelSettings.selectedModelName(context)?.takeIf { File(ModelSettings.modelsDir(context), it).isFile },
        active = ModelSettings.loadOnDevice(context) != null,
        contextSize = ModelSettings.onDeviceContextSize(context),
        importing = importing,
        message = message
    )

    private fun applyStored() {
        applyLive(ModelSettings.loadAll(context))
    }

    /**
     * Copies the GGUF document at [uri] into the app's model directory and selects it as the chat
     * model. Rejects files that aren't GGUF.
     */
    fun importModel(uri: Uri) {
        if (_onDevice.value.importing != null) return
        _onDevice.update { it.copy(importing = 0L to -1L, message = null) }
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    ModelSettings.importModel(context, uri) { done, total ->
                        _onDevice.update { it.copy(importing = done to total) }
                    }
                }
            }
            result.onSuccess { file ->
                ModelSettings.selectOnDevice(context, file)
                applyStored()
                _onDevice.value = readOnDevice("Imported ${file.name} (${formatBytes(file.length())}); chat now runs on it.")
            }.onFailure {
                _onDevice.value = readOnDevice("Import failed: ${it.message}")
            }
        }
    }

    /** Makes the imported model [name] the chat model with a [contextSize]-token context. */
    fun selectOnDevice(name: String, contextSize: Int = _onDevice.value.contextSize) {
        val outcome = runCatching {
            ModelSettings.selectOnDevice(context, File(ModelSettings.modelsDir(context), name), contextSize)
            applyStored()
        }
        _onDevice.value = readOnDevice(outcome.fold({ "Chat now runs on $name on this device." }, { it.message }))
    }

    /** Switches chat back to the HTTP chat endpoint. */
    fun useEndpoint() {
        ModelSettings.selectEndpoint(context)
        applyStored()
        _onDevice.value = readOnDevice("Chat uses the chat endpoint again.")
    }

    /** Deletes the imported model [name]. */
    fun deleteModel(name: String) {
        ModelSettings.deleteModel(context, File(ModelSettings.modelsDir(context), name))
        applyStored()
        _onDevice.value = readOnDevice("Deleted $name.")
    }

    /**
     * Loads the imported model [name] (the running instance when it is the active chat model) and
     * generates a short reply to [EndpointProbe.TEST_PROMPT] on the device.
     */
    fun testOnDevice(name: String) {
        if (_onDeviceTest.value == OnDeviceTest.Running) return
        _onDeviceTest.value = OnDeviceTest.Running
        viewModelScope.launch {
            val file = File(ModelSettings.modelsDir(context), name)
            val choice = ModelSettings.loadOnDevice(context)
            val shared = choice?.file == file
            val model = if (shared) ModelSettings.onDeviceModel(choice!!) else OnDeviceModel(file, _onDevice.value.contextSize)
            try {
                val wasLoaded = model.model != null
                val loadStart = System.nanoTime()
                val loaded = model.ensureLoaded()
                val loadMs = if (wasLoaded) 0L else (System.nanoTime() - loadStart) / 1_000_000
                val llama = loaded.getOrElse {
                    _onDeviceTest.value = OnDeviceTest.Done(name, null, null, loadMs, null, it.message ?: it.toString())
                    return@launch
                }
                val genStart = System.nanoTime()
                val reply = model.chat(
                    listOf(ChatMessage.user(EndpointProbe.TEST_PROMPT)),
                    GenerationOptions(temperature = 0f, maxTokens = 32)
                )
                val seconds = (System.nanoTime() - genStart) / 1e9
                val tokens = llama.lastStats?.generatedTokens ?: 0
                _onDeviceTest.value = OnDeviceTest.Done(
                    model = name,
                    reply = reply.getOrNull(),
                    description = llama.info.description,
                    loadMs = loadMs,
                    tokensPerSecond = if (tokens > 0 && seconds > 0) tokens / seconds else null,
                    error = reply.exceptionOrNull()?.let { it.message ?: it.toString() }
                )
            } finally {
                if (!shared) model.close()
            }
        }
    }

    companion object {
        /** Human-readable size, e.g. "1.2 GB". */
        fun formatBytes(bytes: Long): String = when {
            bytes >= 1L shl 30 -> String.format(java.util.Locale.US, "%.1f GB", bytes / (1L shl 30).toDouble())
            bytes >= 1L shl 20 -> String.format(java.util.Locale.US, "%.1f MB", bytes / (1L shl 20).toDouble())
            bytes >= 1L shl 10 -> String.format(java.util.Locale.US, "%.1f KB", bytes / (1L shl 10).toDouble())
            else -> "$bytes B"
        }

        /** Creates the view model for the app: saving applies the endpoints to the running app. */
        val Factory: ViewModelProvider.Factory = viewModelFactory {
            initializer {
                val app = this[APPLICATION_KEY] as TogaiApplication
                ModelSettingsViewModel(app) { endpoints ->
                    ModelSettings.apply(app, endpoints)
                    // The chat service connects again with the new model on its next request
                    app.layla.inferenceService.reconfigure()
                }
            }
        }
    }
}
