package org.ninelym.togai.ui.memory

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelProvider.AndroidViewModelFactory.Companion.APPLICATION_KEY
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.ninelym.layla.memory.MemoryStore
import org.ninelym.layla.memory.Ranking
import org.ninelym.layla.memory.ScoredMemory
import org.ninelym.togai.TogaiApplication

/** What the Memories screen shows. */
data class MemoriesUiState(
    /** The search text. */
    val query: String = "",
    /** Memories matching [query] (all memories, newest first, when it is blank). */
    val items: List<ScoredMemory> = emptyList(),
    /** How [items] were ranked. */
    val ranking: Ranking = Ranking.RECENT,
    /** Why the ranking fell back to keywords, when it did. */
    val fallbackReason: String? = null,
    /** True until the first result arrives. */
    val loading: Boolean = true,
    /** The last failed operation's message, or null. */
    val error: String? = null
)

/**
 * Backs the Memories screen: lists, searches (semantic, see [MemoryStore.search]), edits and
 * deletes the user's memories. The list follows the database live, so it updates when memories
 * are added from "Remember this" while the screen is open.
 */
class MemoriesViewModel(private val store: MemoryStore) : ViewModel() {

    private val query = MutableStateFlow("")
    private val _state = MutableStateFlow(MemoriesUiState())

    /** Current screen state. */
    val state: StateFlow<MemoriesUiState> = _state.asStateFlow()

    init {
        combine(query.debounce { if (it.isBlank()) 0L else SEARCH_DEBOUNCE_MS }, store.observeAll()) { q, _ -> q }
            .mapLatest { q -> q to store.search(q, limit = if (q.isBlank()) Int.MAX_VALUE else SEARCH_LIMIT) }
            .onEach { (q, result) ->
                _state.update {
                    it.copy(items = result.hits, ranking = result.ranking, fallbackReason = result.fallbackReason,
                        loading = false).takeIf { q == query.value } ?: it.copy(loading = false)
                }
            }
            .catch { e -> _state.update { it.copy(loading = false, error = e.message ?: e.toString()) } }
            .launchIn(viewModelScope)
    }

    /** Change the search text. */
    fun onQueryChange(text: String) {
        query.value = text
        _state.update { it.copy(query = text) }
    }

    /** Delete memory [id]. */
    fun delete(id: String) {
        viewModelScope.launch {
            runCatching { store.delete(id) }.onFailure { e -> _state.update { it.copy(error = e.message ?: e.toString()) } }
        }
    }

    /** Replace the text and tags of memory [id]. */
    fun edit(id: String, content: String, tags: List<String>) {
        viewModelScope.launch {
            store.update(id, content, tags).onFailure { e -> _state.update { it.copy(error = e.message ?: e.toString()) } }
        }
    }

    /** Hide the error message. */
    fun dismissError() = _state.update { it.copy(error = null) }

    companion object {
        private const val SEARCH_DEBOUNCE_MS = 300L
        private const val SEARCH_LIMIT = 50

        /** Creates the ViewModel with the app's memory store ([TogaiApplication.layla]). */
        val Factory: ViewModelProvider.Factory = viewModelFactory {
            initializer { MemoriesViewModel((this[APPLICATION_KEY] as TogaiApplication).layla.memoryStore) }
        }
    }
}
