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
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.ninelym.layla.billing.BillingState
import org.ninelym.layla.cloud.SyncState
import org.ninelym.layla.cognition.CognitionService
import org.ninelym.layla.cognition.CognitionStatus
import org.ninelym.layla.notification.NotificationService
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

/** Where the status screen reads the app's own state from; every source is optional. */
class AppStatusSources(
    /** Saved memories, live. */
    val memories: Flow<List<*>>? = null,
    /** Cloud sync state. */
    val syncState: StateFlow<SyncState>? = null,
    /** When cloud sync last completed. */
    val lastSyncTime: StateFlow<Long?>? = null,
    /** Google Play Billing connection. */
    val billingState: StateFlow<BillingState>? = null,
    /** The cognitive engine. */
    val cognition: CognitionService? = null,
    /** Whether the app may post notifications right now. */
    val notificationsAllowed: (() -> Boolean)? = null
)

/** The app's own state, as read from [AppStatusSources]; null means "not available". */
data class AppStatus(
    /** Number of saved memories. */
    val memories: Int? = null,
    /** Why the memories could not be counted. */
    val memoriesError: String? = null,
    /** Cloud sync state. */
    val syncState: SyncState? = null,
    /** When cloud sync last completed. */
    val lastSyncTime: Long? = null,
    /** Google Play Billing connection. */
    val billingState: BillingState? = null,
    /** Atoms in the cognitive engine. */
    val engineAtoms: Int? = null,
    /** Links in the cognitive engine. */
    val engineLinks: Int? = null,
    /** Engine persistence/attention status. */
    val engine: CognitionStatus? = null,
    /** Whether notifications may be posted. */
    val notificationsAllowed: Boolean? = null
)

/**
 * State of the status screen: the endpoints the app is using right now ([LanguageModels]), their
 * reachability measured by `GET /models` requests, and the native libraries [NativeLibraryLoader]
 * loaded or failed to load.
 */
class StatusViewModel(
    /** Live memory readings, when available. */
    val memory: StateFlow<MemoryStatistics>?,
    /** The app's own state to report (memories, sync, billing, engine, notifications). */
    private val sources: AppStatusSources = AppStatusSources()
) : ViewModel() {

    private val _state = MutableStateFlow(StatusState())

    /** The latest readings. */
    val state: StateFlow<StatusState> = _state.asStateFlow()

    private val _app = MutableStateFlow(AppStatus())

    /** The app's own state, live. */
    val app: StateFlow<AppStatus> = _app.asStateFlow()

    private var job: Job? = null

    init {
        sources.memories
            ?.onEach { list -> _app.update { it.copy(memories = list.size, memoriesError = null) } }
            ?.catch { e -> _app.update { it.copy(memoriesError = e.message ?: e.toString()) } }
            ?.launchIn(viewModelScope)
        sources.syncState?.onEach { s -> _app.update { it.copy(syncState = s) } }?.launchIn(viewModelScope)
        sources.lastSyncTime?.onEach { t -> _app.update { it.copy(lastSyncTime = t) } }?.launchIn(viewModelScope)
        sources.billingState?.onEach { b -> _app.update { it.copy(billingState = b) } }?.launchIn(viewModelScope)
        sources.cognition?.status?.onEach { c ->
            _app.update { it.copy(engine = c) }
            measureEngine()
        }?.launchIn(viewModelScope)
        refresh()
    }

    private fun measureEngine() {
        val cognition = sources.cognition ?: return
        viewModelScope.launch {
            runCatching { cognition.statistics(topCount = 0) }
                .onSuccess { st -> _app.update { it.copy(engineAtoms = st.atoms, engineLinks = st.links) } }
        }
    }

    /** Re-check whether notifications may be posted (e.g. after the permission dialog). */
    fun refreshNotifications() {
        _app.update { it.copy(notificationsAllowed = sources.notificationsAllowed?.invoke()) }
    }

    /** Reads the configuration and native libraries again and re-measures every endpoint. */
    fun refresh() {
        refreshNotifications()
        measureEngine()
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
                val layla = app.layla
                StatusViewModel(
                    app.memoryOptimizer.memoryStats,
                    AppStatusSources(
                        memories = runCatching { layla.memoryStore.observeAll() }.getOrNull(),
                        syncState = layla.cloudSyncService.syncState,
                        lastSyncTime = layla.cloudSyncService.lastSyncTime,
                        billingState = layla.billingService.billingState,
                        cognition = layla.cognition,
                        notificationsAllowed = { NotificationService.hasPostPermission(app) }
                    )
                )
            }
        }
    }
}
