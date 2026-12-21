package org.ninecog.cognitive.hypergraph

import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.ninecog.cognitive.CognitiveEngine
import org.ninecog.cognitive.CognitiveTensor
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** Hypergraph snapshots, engine save/restore, and the version-checked caches. */
class HypergraphPersistenceTest {

    @get:Rule
    val folder = TemporaryFolder()

    private fun sampleGraph(): Hypergraph = Hypergraph().apply {
        addAtom(Atom("dog", AtomType.CONCEPT, "dog", TruthValue(0.9f, 0.8f), AttentionValue(0.7f, 0.2f)))
        addAtom(Atom("animal", AtomType.CONCEPT, "animal", TruthValue(1f, 0.95f), AttentionValue(0.1f, 0.9f)))
        addAtom(Atom("cat", AtomType.CONCEPT, "cat", TruthValue(0.123456789f, 0.3333333f), AttentionValue(2.5f, 0f)))
        addAtom(Atom("odd", AtomType.EVALUATION, "odd", TruthValue(Float.NaN, 0.5f)))
        addLink(HyperLink("l1", LinkType.INHERITANCE, listOf("dog", "animal"), 0.9f))
        addLink(HyperLink("l2", LinkType.SIMILARITY, listOf("dog", "cat", "animal"), 0.25f))
    }

    private fun assertSameContent(expected: Hypergraph, actual: Hypergraph) {
        // Atom is a data class; NaN fields compare equal via Float.equals
        assertEquals(expected.getAllAtoms(), actual.getAllAtoms())
        assertEquals(expected.getAllLinks(), actual.getAllLinks())
        assertEquals(
            expected.getAllAtoms().map { it.toCognitiveTensor() },
            actual.getAllAtoms().map { it.toCognitiveTensor() }
        )
    }

    @Test
    fun `hypergraph round-trips through a stream`() {
        val original = sampleGraph()
        val out = ByteArrayOutputStream()
        HypergraphPersistence.save(original, out)

        val restored = Hypergraph().apply { addAtom(Atom("stale", AtomType.NODE, "stale")) }
        HypergraphPersistence.load(restored, ByteArrayInputStream(out.toByteArray()))
        assertSameContent(original, restored)
        assertEquals(null, restored.getAtom("stale"))
    }

    @Test
    fun `hypergraph round-trips through a file`() {
        val original = sampleGraph()
        val file = folder.newFile("graph.json")
        HypergraphPersistence.save(original, file)
        val restored = Hypergraph()
        HypergraphPersistence.load(restored, file)
        assertSameContent(original, restored)
    }

    @Test
    fun `inconsistent snapshots are rejected and leave the graph empty`() {
        val snapshot = HypergraphPersistence.snapshot(sampleGraph())
        val broken = snapshot.copy(atoms = snapshot.atoms.filter { it.id != "cat" })
        val target = sampleGraph()
        assertFailsWith<IllegalArgumentException> { HypergraphPersistence.restore(target, broken) }
        assertTrue(target.getAllAtoms().isEmpty())
        assertFailsWith<IllegalArgumentException> {
            HypergraphPersistence.restore(Hypergraph(), snapshot.copy(formatVersion = 99))
        }
    }

    @Test
    fun `cognitive engine saves and restores its state`() {
        val engine = CognitiveEngine()
        engine.processSchemeExpression("(inherit dog animal (stv 0.9 0.8))")
        engine.processSchemeExpression("(similar cat dog)")
        engine.addCognitivePrimitive("vision", AtomType.NODE, CognitiveTensor(0.1f, 0.2f, 0.3f, 0.4f, 0.5f, 0.6f, 0.7f, 0.8f, 0.9f))
        val file = folder.newFile("engine.json")
        engine.saveState(file)

        val restored = CognitiveEngine()
        restored.processSchemeExpression("(concept unrelated)")
        restored.restoreState(file)
        assertEquals(engine.snapshotState(), restored.snapshotState())
        assertEquals(engine.getStatistics().totalAtoms, restored.getStatistics().totalAtoms)
        assertEquals(engine.getStatistics().totalLinks, restored.getStatistics().totalLinks)
        assertTrue(restored.findAtoms { it.id == "concept:unrelated" }.isEmpty())
        assertTrue(restored.findAtoms { it.name == "vision" }.isNotEmpty())
    }

    @Test
    fun `mesh connectivity cache returns the cached result until the graph changes`() {
        val graph = sampleGraph()
        val cache = HypergraphOptimizations(graph)
        val first = cache.optimizedMeshConnectivity(0.3f)
        val second = cache.optimizedMeshConnectivity(0.3f)
        assertSame(first, second, "second call must be served from the cache")
        assertEquals(1, cache.getCacheStats().hits)
        assertEquals(1, cache.getCacheStats().misses)

        // A mutation made directly on the graph invalidates the cache
        graph.addAtom(Atom("wolf", AtomType.CONCEPT, "wolf", attentionValue = AttentionValue(1f, 1f)))
        graph.addLink(HyperLink("l3", LinkType.SIMILARITY, listOf("wolf", "dog")))
        val third = cache.optimizedMeshConnectivity(0.3f)
        assertNotSame(first, third)
        assertEquals(graph.getMeshConnectivity(0.3f), third)
        assertEquals(first.totalNodes + 1, third.totalNodes)

        // Attention updates change the mesh too
        cache.batchUpdateAttention(mapOf("wolf" to AttentionValue(0f, 0f)))
        assertEquals(graph.getMeshConnectivity(0.3f), cache.optimizedMeshConnectivity(0.3f))
        assertEquals(first.totalNodes, cache.optimizedMeshConnectivity(0.3f).totalNodes)
    }

    @Test
    fun `type and connectivity caches are invalidated by mutation`() {
        val graph = sampleGraph()
        val cache = HypergraphOptimizations(graph)
        assertEquals(3, cache.getAtomsByTypeCached(AtomType.CONCEPT).size)
        assertEquals(setOf("animal", "cat"), cache.getConnectedAtomsCached("dog").map { it.id }.toSet())
        graph.removeLink("l2")
        assertEquals(setOf("animal"), cache.getConnectedAtomsCached("dog").map { it.id }.toSet())
        graph.removeAtom("cat")
        assertEquals(2, cache.getAtomsByTypeCached(AtomType.CONCEPT).size)
        val version = graph.version
        cache.getAtomsByTypeCached(AtomType.CONCEPT)
        assertEquals(version, graph.version, "reads do not change the version")
    }
}
