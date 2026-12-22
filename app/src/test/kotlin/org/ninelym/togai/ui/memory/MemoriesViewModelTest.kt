package org.ninelym.togai.ui.memory

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.ninelym.layla.memory.ConceptEmbedder
import org.ninelym.layla.memory.MemoryDatabase
import org.ninelym.layla.memory.MemoryStore
import org.ninelym.layla.memory.Ranking
import org.ninelym.layla.memory.inMemoryMemoryDatabase
import org.robolectric.RobolectricTestRunner
import java.util.concurrent.Executors

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class MemoriesViewModelTest {

    private val main = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    private lateinit var db: MemoryDatabase
    private lateinit var embedder: ConceptEmbedder
    private lateinit var store: MemoryStore
    private val viewModels = ViewModelStore()
    private var created = 0

    /** A view model owned by [viewModels], so tearDown can cancel its coroutines. */
    private fun newViewModel(): MemoriesViewModel {
        val factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T = MemoriesViewModel(store) as T
        }
        return ViewModelProvider(viewModels, factory)["vm${created++}", MemoriesViewModel::class.java]
    }

    @Before
    fun setUp() {
        Dispatchers.setMain(main)
        db = inMemoryMemoryDatabase()
        embedder = ConceptEmbedder()
        store = MemoryStore(db.memoryDao(), embedder)
    }

    @After
    fun tearDown() {
        // Stop the view models' collectors and close the database first: a collector still
        // resuming on Main from a Room thread while Main is reset fails with
        // "Dispatchers.Main is used concurrently with setting it"
        viewModels.clear()
        db.close()
        runBlocking { kotlinx.coroutines.withContext(main) { } } // let already-dispatched Main work drain
        Dispatchers.resetMain()
        main.close()
    }

    private fun MemoriesViewModel.awaitState(what: (MemoriesUiState) -> Boolean): MemoriesUiState =
        runBlocking { withTimeout(10_000) { state.first(what) } }

    @Test
    fun `lists memories live, searches semantically, edits and deletes`() {
        runBlocking {
            store.remember("The car is in bay 12")
            store.remember("Feed the puppy at 6")
        }
        val vm = newViewModel()
        assertEquals(2, vm.awaitState { !it.loading && it.items.size == 2 }.items.size)

        // Added elsewhere (e.g. "Remember this") while the screen is open
        runBlocking { store.remember("Lasagna needs 45 minutes") }
        vm.awaitState { it.items.size == 3 }

        vm.onQueryChange("automobile")
        val searched = vm.awaitState { it.query == "automobile" && it.ranking == Ranking.SEMANTIC && it.items.isNotEmpty() }
        assertEquals("The car is in bay 12", searched.items.first().entry.content)

        val id = searched.items.first().entry.id
        vm.edit(id, "The sedan is in bay 14", listOf("parking"))
        vm.awaitState { s -> s.items.any { it.entry.content == "The sedan is in bay 14" } }

        vm.delete(id)
        vm.awaitState { s -> s.items.none { it.entry.id == id } }
        runBlocking { assertEquals(2, store.all().size) }
    }

    @Test
    fun `reports keyword fallback when embeddings are unavailable`() {
        embedder.failing = IllegalStateException("endpoint has no embeddings")
        runBlocking { store.remember("Bike lock code 0912") }
        val vm = newViewModel()
        vm.onQueryChange("lock code")
        val state = vm.awaitState { it.query == "lock code" && it.ranking == Ranking.LEXICAL }
        assertEquals("Bike lock code 0912", state.items.single().entry.content)
        assertTrue(state.fallbackReason!!.contains("endpoint has no embeddings"))
    }

    @Test
    fun `failed edit is shown as an error`() {
        val vm = newViewModel()
        vm.edit("missing", "text", emptyList())
        assertTrue(vm.awaitState { it.error != null }.error!!.contains("missing"))
    }
}
