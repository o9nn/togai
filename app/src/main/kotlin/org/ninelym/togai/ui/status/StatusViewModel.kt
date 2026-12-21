package org.ninelym.togai.ui.status

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelProvider.AndroidViewModelFactory.Companion.APPLICATION_KEY
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.ninelym.llm.LanguageModels
import org.ninelym.llm.ModelEndpointConfig
import org.ninelym.native.NativeLibraryLoader
import org.ninelym.optimization.MemoryStatistics
import org.ninelym.togai.TogaiApplication
import org.ninelym.togai.ai.EndpointProbe
import org.ninelym.togai.ai.ProbeResult

/** One model endpoint as the app currently uses it, and how it answered. */
data class EndpointStatus(
    /** What the endpoint is used for. */
    val role: String,
    /** The endpoint in use, or null if none is configured. */
    val config: ModelEndpointConfig?,
    /** Why there is no endpoint, when [config] is null. */
    val configError: String?,
    /** True when this role has no endpoint of its own and uses the chat endpoint. */
    val sameAsChat: Boolean,
    /** The measured reachability, or null while measuring. */
    val probe: ProbeResult?
)

/** Native libraries: which loaded, and why the others did not. */
data class LibraryStatus(
    /** Names of the loaded libraries. */
    val loaded: List<String>,
    /** Libraries that failed to load, with the loader's error. */
    val failed: Map<String, String>
)

/** Everything the status screen shows; all of it is measured, none assumed. */
data class StatusState(
    /** Chat, media and vision endpoints. */
    val endpoints: List<EndpointStatus> = emptyList(),
    /** Native libraries. */
    val libraries: LibraryStatus = LibraryStatus(emptyList(), emptyMap()),
    /** When the endpoints were last measured (epoch ms), or null while the first measurement runs. */
    val measuredAt: Long? = null
)

/**
 * State of the status screen: the endpoints the app is using right now ([LanguageModels]), their
 * reachability measured by `GET /models` requests, and the native libraries [NativeLibraryLoader]
 * loaded or failed to load.
 */
class StatusViewModel(
    /** Live memory readings, when available. */
    val memory: StateFlow<MemoryStatistics>?
) : ViewModel() {

    private val _state = MutableStateFlow(StatusState())

    /** The latest readings. */
    val state: StateFlow<StatusState> = _state.asStateFlow()

    private var job: Job? = null

    init {
        refresh()
    }

    /** Reads the configuration and native libraries again and re-measures every endpoint. */
    fun refresh() {
        job?.cancel()
        val chat = LanguageModels.currentEndpoint()
        val media = LanguageModels.currentMediaEndpoint()
        val vision = LanguageModels.currentVisionEndpoint()
        val chatConfig = chat.getOrNull()?.config
        val configs = listOf(
            Triple("Chat", chat.map { it.config }, false),
            Triple("Media (speech, images)", media.map { it.config }, media.getOrNull()?.config == chatConfig),
            Triple("Vision", vision.map { it.config }, vision.getOrNull()?.config == chatConfig)
        )
        val libraries = LibraryStatus(
            NativeLibraryLoader.getLoadedLibraries().sorted(),
            NativeLibraryLoader.getFailedLibraries().toSortedMap()
        )
        _state.value = StatusState(
            endpoints = configs.map { (role, config, same) ->
                EndpointStatus(role, config.getOrNull(), config.exceptionOrNull()?.message, same && chatConfig != null, null)
            },
            libraries = libraries,
            measuredAt = null
        )
        job = viewModelScope.launch {
            // One request per distinct endpoint
            val distinct = configs.mapNotNull { it.second.getOrNull() }.distinct()
                .associateWith { config -> async { EndpointProbe.reachability(config) } }
            val results = distinct.mapValues { it.value.await() }
            _state.value = _state.value.copy(
                endpoints = _state.value.endpoints.map { it.copy(probe = it.config?.let(results::get)) },
                measuredAt = System.currentTimeMillis()
            )
        }
    }

    companion object {
        /** Creates the view model for the app. */
        val Factory: ViewModelProvider.Factory = viewModelFactory {
            initializer {
                val app = this[APPLICATION_KEY] as TogaiApplication
                StatusViewModel(app.memoryOptimizer.memoryStats)
            }
        }
    }
}
