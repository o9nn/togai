package org.ninelym.togai.ui.engine

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.ninelym.layla.cognition.CognitionService
import org.ninelym.layla.memory.MemoryEntry

/** The Engine screen shows measured engine data and controls the Mesh API. */
class EngineViewModelTest {

    @get:Rule
    val folder = TemporaryFolder()

    private lateinit var cognition: CognitionService

    @Before
    fun setUp() {
        Dispatchers.setMain(Dispatchers.Unconfined)
        cognition = CognitionService(folder.root.resolve("engine.json"))
        runBlocking {
            cognition.syncMemories(listOf(
                MemoryEntry("m1", "Grandma's lemon cake recipe uses three lemons", null, null, listOf("baking"), 1, 1, null, 0, null),
                MemoryEntry("m2", "The bakery on Elm street sells lemon tarts", null, null, emptyList(), 1, 1, null, 0, null)
            ))
        }
    }

    @After
    fun tearDown() {
        cognition.stopMesh()
        Dispatchers.resetMain()
    }

    private fun <T> await(vm: EngineViewModel, select: (EngineUiState) -> T?): T = runBlocking {
        withTimeout(20_000) {
            var value: T? = null
            vm.state.first { value = select(it); value != null }
            value!!
        }
    }

    @Test
    fun `statistics, search and atom links come from the engine`() {
        val vm = EngineViewModel(cognition)
        val stats = await(vm) { it.statistics }
        assertTrue(stats.atoms >= 4)
        assertEquals(stats.atoms, stats.stiHistogram.sumOf { it.second })

        vm.search("lemon")
        val lemon = await(vm) { s -> s.results.firstOrNull { it.id == "concept:lemon" } }
        vm.select(lemon)
        val links = await(vm) { s -> s.selectedLinks.takeIf { s.selected == lemon && it.isNotEmpty() } }
        // Both memories mention lemons
        assertEquals(2, links.count { it.label == "mentions" && !it.outgoing })

        vm.introspect()
        await(vm) { it.introspection }
        vm.measurePhase6()
        val p6 = await(vm) { it.phase6 }
        assertTrue(p6.docs > 0f)
    }

    @Test
    fun `attention cycle and save are reflected in the status`() {
        val vm = EngineViewModel(cognition)
        vm.runAttentionCycle()
        await(vm) { s -> s.status.lastCycleAt }
        vm.save()
        await(vm) { s -> s.status.savedAt }
        assertTrue(cognition.stateFile.isFile)
    }

    @Test
    fun `time crystal state comes from the engine's neuron and keeps moving`() {
        val vm = EngineViewModel(cognition)
        val first = await(vm) { it.timeCrystal }
        assertEquals("deep tree echo agent", first.context)
        assertEquals(listOf(3, 4, 3, 3), first.structure)
        assertEquals(1716.0, first.cycleLengthSeconds, 0.0)
        assertEquals(9, first.scales.size)
        assertTrue(first.attentionModulation)
        assertEquals(0.5 + first.universalRhythm, first.attentionGain, 1e-9)

        // While the screen follows it, the neuron is read again and again, later each time
        val follower = kotlinx.coroutines.CoroutineScope(Dispatchers.Default).launch { vm.followTimeCrystal(intervalMs = 20) }
        try {
            await(vm) { s -> s.timeCrystal?.takeIf { it.timeSeconds > first.timeSeconds } }
        } finally {
            follower.cancel()
        }
    }

    @Test
    fun `mesh api toggles and reports its url`() {
        val vm = EngineViewModel(cognition)
        vm.startMesh(port = 0, lan = false)
        val urls = await(vm) { s -> s.status.meshUrls.takeIf { it.isNotEmpty() } }
        assertTrue(urls.single().startsWith("http://127.0.0.1:"))
        vm.stopMesh()
        await(vm) { s -> true.takeIf { s.status.meshUrls.isEmpty() } }
    }
}
