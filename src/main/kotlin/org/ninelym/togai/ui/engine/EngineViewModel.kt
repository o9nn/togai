package org.ninelym.togai.ui.engine

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelProvider.AndroidViewModelFactory.Companion.APPLICATION_KEY
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.ninecog.cognitive.metacognition.IntrospectionResult
import org.ninecog.cognitive.timecrystal.TimeCrystalSnapshot
import org.ninelym.layla.cognition.AtomView
import org.ninelym.layla.cognition.CognitionService
import org.ninelym.layla.cognition.CognitionStatus
import org.ninelym.layla.cognition.EngineStatistics
import org.ninelym.layla.cognition.LinkView
import org.ninelym.layla.cognition.Phase6Values
import org.ninelym.togai.TogaiApplication

/** What the Engine screen shows; every number is measured from the running engine. */
data class EngineUiState(
    /** Background status (persistence, attention cycles, Mesh API). */
    val status: CognitionStatus = CognitionStatus(),
    /** Statistics, or null until measured. */
    val statistics: EngineStatistics? = null,
    /** Hypergraph search text. */
    val query: String = "",
    /** Atoms matching [query]. */
    val results: List<AtomView> = emptyList(),
    /** The atom being looked at. */
    val selected: AtomView? = null,
    /** Links of [selected]. */
    val selectedLinks: List<LinkView> = emptyList(),
    /** The last meta-cognitive introspection. */
    val introspection: IntrospectionResult? = null,
    /** The last measured Phase 6 signature. */
    val phase6: Phase6Values? = null,
    /** The engine's time crystal neuron, or null until read. */
    val timeCrystal: TimeCrystalSnapshot? = null,
    /** True while something is being computed. */
    val busy: Boolean = false,
    /** The last failure. */
    val error: String? = null
)

/** Backs the Engine screen over the app's [CognitionService]. */
class EngineViewModel(private val cognition: CognitionService) : ViewModel() {

    private val _state = MutableStateFlow(EngineUiState())

    /** Current screen state. */
    val state: StateFlow<EngineUiState> = _state.asStateFlow()

    init {
        cognition.status.onEach { s -> _state.update { it.copy(status = s) } }.launchIn(viewModelScope)
        refresh()
    }

    /** Measure the statistics again and re-run the search. */
    fun refresh() = work {
        val stats = cognition.statistics()
        val results = cognition.searchAtoms(_state.value.query)
        val tc = cognition.timeCrystal()
        _state.update { it.copy(statistics = stats, results = results, timeCrystal = tc) }
    }

    /** Read the time crystal neuron's state (advanced to now). */
    fun refreshTimeCrystal() {
        viewModelScope.launch { readTimeCrystal() }
    }

    /**
     * Keep [EngineUiState.timeCrystal] current, reading it every [intervalMs] until the calling
     * coroutine is cancelled: the Engine screen runs this while it is shown.
     */
    suspend fun followTimeCrystal(intervalMs: Long = TIME_CRYSTAL_REFRESH_MS) {
        while (currentCoroutineContext().isActive) {
            readTimeCrystal()
            delay(intervalMs)
        }
    }

    private suspend fun readTimeCrystal() {
        runCatching { cognition.timeCrystal() }
            .onSuccess { tc -> _state.update { it.copy(timeCrystal = tc) } }
            .onFailure { e -> _state.update { it.copy(error = e.message ?: e.toString()) } }
    }

    /** Search the hypergraph for [query]. */
    fun search(query: String) {
        _state.update { it.copy(query = query) }
        viewModelScope.launch {
            val results = cognition.searchAtoms(query)
            _state.update { if (it.query == query) it.copy(results = results) else it }
        }
    }

    /** Show [atom] and its links. */
    fun select(atom: AtomView) = work {
        val links = cognition.linksOf(atom.id)
        _state.update { it.copy(selected = atom, selectedLinks = links) }
    }

    /** Close the atom view. */
    fun clearSelection() = _state.update { it.copy(selected = null, selectedLinks = emptyList()) }

    /** Run one attention cycle now, then re-measure. */
    fun runAttentionCycle() = work {
        cognition.runAttentionCycle()
        _state.update { it.copy(statistics = cognition.statistics(), results = cognition.searchAtoms(it.query)) }
    }

    /** Run meta-cognitive introspection. */
    fun introspect() = work { _state.update { it.copy(introspection = cognition.introspect()) } }

    /** Measure the Phase 6 tensor signature. */
    fun measurePhase6() = work { _state.update { it.copy(phase6 = cognition.phase6Signature()) } }

    /** Save the engine state now. */
    fun save() = work { cognition.save().getOrThrow() }

    /** Start the Mesh API on [port]; [lan] binds all interfaces (no authentication). */
    fun startMesh(port: Int, lan: Boolean) = work { cognition.startMesh(port, lan).getOrThrow() }

    /** Stop the Mesh API. */
    fun stopMesh() = cognition.stopMesh()

    /** Hide the error. */
    fun dismissError() = _state.update { it.copy(error = null) }

    private fun work(block: suspend () -> Unit) {
        _state.update { it.copy(busy = true) }
        viewModelScope.launch {
            runCatching { block() }
                .onSuccess { _state.update { it.copy(busy = false) } }
                .onFailure { e -> _state.update { it.copy(busy = false, error = e.message ?: e.toString()) } }
        }
    }

    /** Factory. */
    companion object {
        /** How often the shown time crystal state is re-read. */
        const val TIME_CRYSTAL_REFRESH_MS = 250L

        /** Creates the ViewModel with the app's cognitive engine. */
        val Factory: ViewModelProvider.Factory = viewModelFactory {
            initializer { EngineViewModel((this[APPLICATION_KEY] as TogaiApplication).layla.cognition) }
        }
    }
}
