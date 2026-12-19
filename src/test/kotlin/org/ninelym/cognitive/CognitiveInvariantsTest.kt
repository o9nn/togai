package org.ninelym.cognitive

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.ninelym.cognitive.ecan.ECANKernel
import org.ninelym.cognitive.hypergraph.Atom
import org.ninelym.cognitive.hypergraph.AtomType
import org.ninelym.cognitive.hypergraph.AttentionValue
import org.ninelym.cognitive.hypergraph.HyperLink
import org.ninelym.cognitive.hypergraph.Hypergraph
import org.ninelym.cognitive.hypergraph.LinkType
import org.ninelym.cognitive.hypergraph.TruthValue
import org.ninelym.cognitive.metacognition.EvolutionaryOptimizer
import org.ninelym.cognitive.metacognition.MetaCognitivePathwaySystem
import org.ninelym.cognitive.metacognition.RecursiveVerificationSystem
import org.ninelym.cognitive.unification.CognitiveConsistencyVerifier
import org.ninelym.cognitive.unification.UnifiedCognitiveStateMonitor
import org.ninelym.cognitive.verification.CognitiveVerificationSystem
import kotlin.random.Random

/**
 * Phase 6.1 property-based invariants.
 *
 * Each property is checked against many systems generated from fixed seeds, including values far
 * outside the normal ranges (negative or very large truth and attention values, empty graphs). A
 * failure names the seed, so it can be reproduced exactly.
 */
class CognitiveInvariantsTest {

    private val seeds = (1L..40L).toList()

    /** Any float, including out-of-range and extreme values a caller could pass in. */
    private fun Random.wildFloat(): Float = when (nextInt(6)) {
        0 -> 0f
        1 -> 1f
        2 -> -nextFloat() * 1000f
        3 -> nextFloat() * 1000f
        else -> nextFloat()
    }

    private fun Random.atom(id: String) = Atom(
        id = id,
        type = AtomType.values()[nextInt(AtomType.values().size)],
        name = "atom_$id",
        truthValue = TruthValue(wildFloat(), wildFloat()),
        attentionValue = AttentionValue(wildFloat(), wildFloat())
    )

    private class TestSystem(seed: Long, atoms: Int) {
        val random = Random(seed)
        val hypergraph = Hypergraph()
        val ecan = ECANKernel(hypergraph)
        val meta = MetaCognitivePathwaySystem(hypergraph, ecan)
        val optimizer = EvolutionaryOptimizer(hypergraph, ecan, meta)
        val verification = RecursiveVerificationSystem(hypergraph, ecan, CognitiveVerificationSystem(), meta, optimizer)
        val monitor = UnifiedCognitiveStateMonitor(hypergraph, ecan, meta, optimizer, verification)
        val consistency = CognitiveConsistencyVerifier(hypergraph, ecan, meta, optimizer, verification, monitor)
        val atomIds = (0 until atoms).map { "a$it" }
    }

    private fun system(seed: Long, atoms: Int = Random(seed).nextInt(0, 30)): TestSystem {
        val s = TestSystem(seed, atoms)
        with(s.random) {
            s.atomIds.forEach { s.hypergraph.addAtom(atom(it)) }
            repeat(if (s.atomIds.size < 2) 0 else nextInt(s.atomIds.size * 2)) { i ->
                val a = s.atomIds.random(this)
                val b = s.atomIds.random(this)
                if (a != b) s.hypergraph.addLink(HyperLink("l$i", LinkType.SIMILARITY, listOf(a, b), nextFloat()))
            }
        }
        return s
    }

    private fun inUnit(value: Float) = value in 0f..1f

    @Test
    fun `atom tensors stay within their declared ranges for any truth and attention values`() {
        for (seed in seeds) {
            val random = Random(seed)
            repeat(50) { i ->
                val tensor = random.atom("x$i").toCognitiveTensor()
                assertTrue("seed $seed: invalid tensor $tensor", tensor.isValid())
            }
        }
    }

    @Test
    fun `hypergraph atom count tracks additions and removals`() {
        for (seed in seeds) {
            val random = Random(seed)
            val graph = Hypergraph()
            val present = mutableSetOf<String>()
            repeat(200) {
                val id = "a${random.nextInt(25)}"
                if (random.nextBoolean()) {
                    assertEquals("seed $seed: add($id)", id !in present, graph.addAtom(random.atom(id)))
                    present += id
                } else {
                    assertEquals("seed $seed: remove($id)", id in present, graph.removeAtom(id))
                    present -= id
                }
                assertEquals("seed $seed", present.size, graph.getStats().atomCount)
            }
        }
    }

    @Test
    fun `a link is accepted only when all of its targets exist`() {
        for (seed in seeds) {
            val s = system(seed, atoms = 5)
            val missing = HyperLink("dangling", LinkType.SIMILARITY, listOf(s.atomIds.first(), "no-such-atom"))
            assertFalse("seed $seed: dangling link accepted", s.hypergraph.addLink(missing))
        }
    }

    @Test
    fun `unified state metrics and every phase tensor are bounded for any system`() {
        for (seed in seeds) {
            val s = system(seed)
            repeat(s.random.nextInt(4)) { s.ecan.runAttentionCycle() }
            if (s.random.nextBoolean()) s.meta.performIntrospection()

            val state = s.monitor.captureUnifiedState()
            assertTrue("seed $seed: overallHealth ${state.overallHealth}", inUnit(state.overallHealth))
            assertTrue("seed $seed: unificationIndex ${state.unificationIndex}", inUnit(state.unificationIndex))
            assertTrue("seed $seed: consistencyScore ${state.consistencyScore}", inUnit(state.consistencyScore))
            state.tensorSignatures.forEach { (name, tensor) ->
                assertTrue("seed $seed: $name invalid: $tensor", tensor.isValid())
            }
        }
    }

    @Test
    fun `consistency report scores are bounded for any system`() {
        for (seed in seeds) {
            val s = system(seed)
            s.ecan.runAttentionCycle()
            val report = s.consistency.verifySystemConsistency()
            listOf(
                "overall" to report.overallConsistency,
                "tensorSignature" to report.tensorSignatureConsistency,
                "interPhase" to report.interPhaseConsistency,
                "dataIntegrity" to report.dataIntegrity,
                "behavioral" to report.behavioralConsistency
            ).forEach { (name, value) -> assertTrue("seed $seed: $name = $value", inUnit(value)) }
        }
    }

    @Test
    fun `phase 6 signature reports measurements, not constants`() {
        for (seed in seeds.take(10)) {
            val s = system(seed, atoms = 12)

            // Before anything runs: no functions exercised beyond the graph, and nothing unified yet
            val before = s.monitor.measurePhase6Signature()
            assertEquals("seed $seed: synthesis before any capture", 0f, before.synthesis)
            assertEquals("seed $seed: docs is the build's KDoc coverage", DocumentationMetrics.COVERAGE, before.docs)

            s.ecan.runAttentionCycle()
            s.meta.performIntrospection()
            s.optimizer.evolveSystem()
            s.verification.performRecursiveVerification()
            val state = s.monitor.captureUnifiedState()
            val after = s.monitor.measurePhase6Signature()

            assertTrue("seed $seed: running the functions must raise 'functions'", after.functions > before.functions)
            assertEquals("seed $seed: every core function has now run", 1f, after.functions)
            assertEquals("seed $seed: synthesis is the latest unification index", state.unificationIndex, after.synthesis)
            assertTrue("seed $seed: $after", after.isValid())
        }
    }

    @Test
    fun `documentation metrics are internally consistent`() {
        assertTrue(DocumentationMetrics.DECLARATIONS > 0)
        assertTrue(DocumentationMetrics.DOCUMENTED in 0..DocumentationMetrics.DECLARATIONS)
        assertEquals(
            DocumentationMetrics.DOCUMENTED.toFloat() / DocumentationMetrics.DECLARATIONS,
            DocumentationMetrics.COVERAGE,
            1e-6f
        )
    }
}
