package org.ninecog.cognitive.causal

import org.junit.Test
import org.ninecog.cognitive.hypergraph.Hypergraph
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Comprehensive tests for Causal Reasoning Engine
 * 
 * Tests causal inference, counterfactual reasoning, and intervention simulation
 */
class CausalReasoningEngineTest {
    
    @Test
    fun `test causal discovery from simple observations`() {
        val hypergraph = Hypergraph()
        val engine = CausalReasoningEngine(hypergraph)
        
        // Create observations where A causes B
        val observations = listOf(
            mapOf("A" to 0.1f, "B" to 0.15f, "C" to 0.5f),
            mapOf("A" to 0.2f, "B" to 0.25f, "C" to 0.5f),
            mapOf("A" to 0.3f, "B" to 0.35f, "C" to 0.5f),
            mapOf("A" to 0.4f, "B" to 0.45f, "C" to 0.5f),
            mapOf("A" to 0.5f, "B" to 0.55f, "C" to 0.5f),
            mapOf("A" to 0.6f, "B" to 0.65f, "C" to 0.5f),
            mapOf("A" to 0.7f, "B" to 0.75f, "C" to 0.5f),
            mapOf("A" to 0.8f, "B" to 0.85f, "C" to 0.5f)
        )
        
        val result = engine.discoverCausalStructure(observations)
        
        assertEquals(3, result.graph.nodes.size, "Should have 3 nodes")
        assertTrue(result.reliability > 0.5f, "Should have decent reliability with 8 observations")
        assertTrue(result.executionTime >= 0, "Execution time should be measured")
        
        // A and B are perfectly dependent; C is constant and independent of both. With only two
        // dependent variables the direction is not identifiable, so the edge stays undirected.
        assertEquals(setOf("A" to "B"), result.graph.undirectedEdges)
        assertTrue(result.graph.edges.isEmpty(), "No direction is identifiable from two variables")
        assertEquals(0, result.discoveredCauses)
    }
    
    @Test
    fun `test causal discovery with empty observations`() {
        val hypergraph = Hypergraph()
        val engine = CausalReasoningEngine(hypergraph)
        
        val result = engine.discoverCausalStructure(emptyList())
        
        assertEquals(0, result.discoveredCauses, "No causes with empty observations")
        assertEquals(0, result.discoveredEffects, "No effects with empty observations")
        assertEquals(0.0f, result.reliability, "Zero reliability with no data")
        assertEquals(0, result.graph.nodes.size, "No nodes")
    }
    
    @Test
    fun `test counterfactual reasoning`() {
        val hypergraph = Hypergraph()
        val engine = CausalReasoningEngine(hypergraph)
        
        // Create a simple causal graph: A -> B -> C
        val causalGraph = CausalReasoningEngine.CausalGraph(
            nodes = setOf("A", "B", "C"),
            edges = mapOf(
                "A" to setOf("B"),
                "B" to setOf("C")
            ),
            strengths = mapOf(
                Pair("A", "B") to 0.8f,
                Pair("B", "C") to 0.7f
            ),
            confidence = 0.9f
        )
        
        // Counterfactual: What if A was set to 1.0?
        val result = engine.counterfactualReasoning(
            causalGraph = causalGraph,
            intervention = mapOf("A" to 1.0f),
            query = "C"
        )
        
        assertEquals("C", result.query)
        assertTrue(result.confidence > 0.0f, "Should have some confidence")
        assertEquals(1, result.alternativeWorlds.size, "One counterfactual world")
        
        // No unit observed: E[C | do(A = 1)] = 0.8 * 0.7 * 1.0
        assertEquals(0.56f, result.predictedOutcome, 1e-5f)
        // Unobserved noise of B and C leaves uncertainty: Var = 0.7^2 * 1 + 1
        assertEquals(kotlin.math.sqrt(0.49f + 1f), result.predictedStdDev, 1e-5f)
    }
    
    @Test
    fun `test intervention simulation`() {
        val hypergraph = Hypergraph()
        val engine = CausalReasoningEngine(hypergraph)
        
        // Create a causal graph with branching: A -> B, A -> C
        val causalGraph = CausalReasoningEngine.CausalGraph(
            nodes = setOf("A", "B", "C"),
            edges = mapOf(
                "A" to setOf("B", "C")
            ),
            strengths = mapOf(
                Pair("A", "B") to 0.6f,
                Pair("A", "C") to 0.8f
            ),
            confidence = 0.85f
        )
        
        val result = engine.simulateIntervention(
            causalGraph = causalGraph,
            targetVariable = "A",
            interventionValue = 0.9f
        )
        
        assertEquals("A", result.targetVariable)
        assertEquals(0.9f, result.interventionValue, 0.01f)
        assertTrue(result.causalPathways.isNotEmpty(), "Should find causal pathways")
        assertTrue(result.predictedEffects.isNotEmpty(), "Should predict effects")
        assertTrue(result.totalCausalEffect > 0.0f, "Should have total causal effect")
        
        // Check that both B and C are in predicted effects
        assertTrue(result.predictedEffects.containsKey("B") || result.predictedEffects.containsKey("C"),
            "Should predict effects on downstream variables")
    }
    
    @Test
    fun `test causal pathway finding`() {
        val hypergraph = Hypergraph()
        val engine = CausalReasoningEngine(hypergraph)
        
        // Create a chain: A -> B -> C -> D
        val causalGraph = CausalReasoningEngine.CausalGraph(
            nodes = setOf("A", "B", "C", "D"),
            edges = mapOf(
                "A" to setOf("B"),
                "B" to setOf("C"),
                "C" to setOf("D")
            ),
            strengths = mapOf(
                Pair("A", "B") to 0.9f,
                Pair("B", "C") to 0.8f,
                Pair("C", "D") to 0.7f
            ),
            confidence = 0.95f
        )
        
        val result = engine.simulateIntervention(
            causalGraph = causalGraph,
            targetVariable = "A",
            interventionValue = 1.0f
        )
        
        assertTrue(result.causalPathways.isNotEmpty(), "Should find pathways")
        
        // Check that pathways have expected properties
        result.causalPathways.forEach { pathway ->
            assertTrue(pathway.strength > 0.0f, "Pathway strength should be positive")
            assertTrue(pathway.directness > 0.0f && pathway.directness <= 1.0f,
                "Directness should be in (0, 1]")
            assertTrue(pathway.path.isNotEmpty(), "Path should not be empty")
            assertEquals("A", pathway.path.first(), "Path should start with source")
        }
    }
    
    @Test
    fun `test integration with hypergraph`() {
        val hypergraph = Hypergraph()
        val engine = CausalReasoningEngine(hypergraph)
        
        // Create a simple causal graph
        val causalGraph = CausalReasoningEngine.CausalGraph(
            nodes = setOf("X", "Y"),
            edges = mapOf("X" to setOf("Y")),
            strengths = mapOf(Pair("X", "Y") to 0.75f),
            confidence = 0.9f
        )
        
        val atomsAdded = engine.integrateCausalKnowledge(causalGraph, "test")
        
        assertTrue(atomsAdded > 0, "Should add atoms to hypergraph")
        // Should add 2 concept nodes + 1 causal link = 3 atoms
        assertTrue(atomsAdded >= 3, "Should add at least concept nodes and causal link")
    }
    
    @Test
    fun `test reliability calculation with varying sample sizes`() {
        val hypergraph = Hypergraph()
        val engine = CausalReasoningEngine(hypergraph)
        
        // Small sample
        val smallObservations = List(3) { i ->
            mapOf("A" to i * 0.1f, "B" to i * 0.1f + 0.05f)
        }
        val smallResult = engine.discoverCausalStructure(smallObservations)
        
        // Large sample
        val largeObservations = List(50) { i ->
            mapOf("A" to i * 0.02f, "B" to i * 0.02f + 0.01f)
        }
        val largeResult = engine.discoverCausalStructure(largeObservations)
        
        // Larger sample should have better or equal reliability
        assertTrue(largeResult.reliability >= smallResult.reliability,
            "Larger sample should have better reliability")
    }
    
    @Test
    fun `test counterfactual confidence decreases for indirect effects`() {
        val hypergraph = Hypergraph()
        val engine = CausalReasoningEngine(hypergraph)
        
        // Direct effect: A -> B
        val directGraph = CausalReasoningEngine.CausalGraph(
            nodes = setOf("A", "B"),
            edges = mapOf("A" to setOf("B")),
            strengths = mapOf(Pair("A", "B") to 0.9f),
            confidence = 0.9f
        )
        
        val directResult = engine.counterfactualReasoning(
            causalGraph = directGraph,
            intervention = mapOf("A" to 1.0f),
            query = "B"
        )
        
        // Indirect effect: A -> B -> C (query C)
        val indirectGraph = CausalReasoningEngine.CausalGraph(
            nodes = setOf("A", "B", "C"),
            edges = mapOf(
                "A" to setOf("B"),
                "B" to setOf("C")
            ),
            strengths = mapOf(
                Pair("A", "B") to 0.9f,
                Pair("B", "C") to 0.9f
            ),
            confidence = 0.9f
        )
        
        val indirectResult = engine.counterfactualReasoning(
            causalGraph = indirectGraph,
            intervention = mapOf("A" to 1.0f),
            query = "C"
        )
        
        // The longer chain accumulates more unobserved noise, so the prediction is less certain
        assertTrue(directResult.confidence > 0.0f, "Direct effect should have confidence")
        assertTrue(indirectResult.confidence > 0.0f, "Indirect effect should have confidence")
        assertTrue(indirectResult.predictedStdDev > directResult.predictedStdDev)
        assertTrue(indirectResult.confidence < directResult.confidence)
    }
    
    @Test
    fun `test alternative world generation`() {
        val hypergraph = Hypergraph()
        val engine = CausalReasoningEngine(hypergraph)
        
        val causalGraph = CausalReasoningEngine.CausalGraph(
            nodes = setOf("A", "B"),
            edges = mapOf("A" to setOf("B")),
            strengths = mapOf(Pair("A", "B") to 0.8f),
            confidence = 0.9f
        )
        
        val result = engine.counterfactualReasoning(
            causalGraph = causalGraph,
            intervention = mapOf("A" to 0.7f),
            query = "B"
        )
        
        // Check alternative worlds
        assertEquals(1, result.alternativeWorlds.size, "One deterministic counterfactual world")
        
        result.alternativeWorlds.forEach { world ->
            assertTrue(world.worldId.startsWith("world_"), "World should have proper ID")
            assertEquals(0.56f, world.values["B"]!!, 1e-5f)
            assertTrue(world.probability > 0.0f, "World should have positive probability")
            assertTrue(world.values.containsKey("A"), "World should include intervention variable")
            assertEquals(0.7f, world.values["A"]!!, 0.01f, "Intervention value should be set")
        }
        
        // Probabilities should sum to ~1.0
        val totalProbability = result.alternativeWorlds.sumOf { it.probability.toDouble() }.toFloat()
        assertEquals(1.0f, totalProbability, 0.01f, "Probabilities should sum to 1.0")
    }
    
    @Test
    fun `test intervention removes incoming edges`() {
        val hypergraph = Hypergraph()
        val engine = CausalReasoningEngine(hypergraph)
        
        // Create graph where B depends on both A and C
        val causalGraph = CausalReasoningEngine.CausalGraph(
            nodes = setOf("A", "B", "C"),
            edges = mapOf(
                "A" to setOf("B"),
                "C" to setOf("B")
            ),
            strengths = mapOf(
                Pair("A", "B") to 0.7f,
                Pair("C", "B") to 0.6f
            ),
            confidence = 0.9f
        )
        
        // When we intervene on B, it should be independent of A and C
        val result = engine.counterfactualReasoning(
            causalGraph = causalGraph,
            intervention = mapOf("B" to 0.8f),
            query = "B"
        )
        
        // B is set directly, so its value is the intervention value with no uncertainty
        assertEquals(0.8f, result.predictedOutcome, 1e-6f)
        assertEquals(0f, result.predictedStdDev, 1e-6f)
        
        result.alternativeWorlds.forEach { world ->
            // In all worlds, B should be set to the intervention value
            assertEquals(0.8f, world.values["B"]!!, 0.01f,
                "B should be set to intervention value in all worlds")
        }
    }
    
    @Test
    fun `test causal discovery with uncorrelated variables`() {
        val hypergraph = Hypergraph()
        val engine = CausalReasoningEngine(hypergraph)
        
        // Create observations where variables are independent
        val observations = listOf(
            mapOf("A" to 0.1f, "B" to 0.9f),
            mapOf("A" to 0.2f, "B" to 0.1f),
            mapOf("A" to 0.3f, "B" to 0.8f),
            mapOf("A" to 0.4f, "B" to 0.2f),
            mapOf("A" to 0.5f, "B" to 0.7f),
            mapOf("A" to 0.6f, "B" to 0.3f),
            mapOf("A" to 0.7f, "B" to 0.6f),
            mapOf("A" to 0.8f, "B" to 0.4f)
        )
        
        val result = engine.discoverCausalStructure(observations, significanceLevel = 0.5f)
        
        // r = -0.20 with 8 samples has p ~ 0.65 > 0.5: independent, no edge
        assertEquals(2, result.graph.nodes.size, "Should still have nodes")
        assertTrue(result.graph.edges.isEmpty() && result.graph.undirectedEdges.isEmpty())
    }

    /** n samples from X1 -> X3 <- X2, X3 -> X4 with a seeded RNG. */
    private fun colliderData(n: Int, seed: Long): List<Map<String, Float>> {
        val rng = java.util.Random(seed)
        return List(n) {
            val x1 = rng.nextGaussian()
            val x2 = rng.nextGaussian()
            val x3 = 0.8 * x1 - 0.7 * x2 + 0.5 * rng.nextGaussian()
            val x4 = 0.9 * x3 + 0.5 * rng.nextGaussian()
            mapOf("X1" to x1.toFloat(), "X2" to x2.toFloat(), "X3" to x3.toFloat(), "X4" to x4.toFloat())
        }
    }

    @Test
    fun `PC recovers a known DAG from seeded synthetic data`() {
        val engine = CausalReasoningEngine(Hypergraph())
        val result = engine.discoverCausalStructure(colliderData(2000, seed = 42), significanceLevel = 0.01f)
        val graph = result.graph

        // The v-structure X1 -> X3 <- X2 is identified, and Meek rule 1 then orients X3 -> X4
        assertEquals(setOf("X3"), graph.edges["X1"])
        assertEquals(setOf("X3"), graph.edges["X2"])
        assertEquals(setOf("X4"), graph.edges["X3"])
        assertTrue(graph.undirectedEdges.isEmpty())
        assertEquals(setOf("X1", "X2", "X3"), graph.edges.keys)
        // No 2-cycles
        graph.edges.forEach { (a, bs) -> bs.forEach { b -> assertTrue(graph.edges[b]?.contains(a) != true) } }

        // The fitted SEM recovers the structural coefficients
        val model = result.model!!
        assertEquals(0.8, model.coefficient("X1", "X3"), 0.05)
        assertEquals(-0.7, model.coefficient("X2", "X3"), 0.05)
        assertEquals(0.9, model.coefficient("X3", "X4"), 0.05)
        assertEquals(0.25, model.noiseVariances.getValue("X4"), 0.03)
    }

    @Test
    fun `discovery is deterministic`() {
        val engine = CausalReasoningEngine(Hypergraph())
        val data = colliderData(500, seed = 7)
        val first = engine.discoverCausalStructure(data, 0.01f)
        val second = engine.discoverCausalStructure(data, 0.01f)
        assertEquals(first.graph, second.graph)
        assertEquals(first.model, second.model)
    }

    @Test
    fun `chain without v-structure stays undirected`() {
        val rng = java.util.Random(3)
        val data = List(1500) {
            val a = rng.nextGaussian()
            val b = 0.9 * a + 0.5 * rng.nextGaussian()
            val c = 0.9 * b + 0.5 * rng.nextGaussian()
            mapOf("A" to a.toFloat(), "B" to b.toFloat(), "C" to c.toFloat())
        }
        val graph = CausalReasoningEngine(Hypergraph()).discoverCausalStructure(data, 0.01f).graph
        // A ⫫ C | B removes A - C; A - B - C is Markov equivalent in every orientation without a collider
        assertEquals(setOf("A" to "B", "B" to "C"), graph.undirectedEdges)
        assertTrue(graph.edges.isEmpty())
    }

    /** X = U_x; Y = 2X + 1 + U_y; Z = -1.5Y + U_z */
    private val knownSem = LinearGaussianSEM(
        variables = listOf("X", "Y", "Z"),
        parents = mapOf("X" to emptyList(), "Y" to listOf("X"), "Z" to listOf("Y")),
        coefficients = mapOf(("X" to "Y") to 2.0, ("Y" to "Z") to -1.5),
        intercepts = mapOf("X" to 0.0, "Y" to 1.0, "Z" to 0.0),
        noiseVariances = mapOf("X" to 1.0, "Y" to 0.5, "Z" to 0.25)
    )

    @Test
    fun `counterfactual on a known linear SEM matches the analytic answer`() {
        val engine = CausalReasoningEngine(Hypergraph())
        // Observed unit X=1, Y=4, Z=-5 => abducted noise U_x=1, U_y=1, U_z=1
        val observed = mapOf("X" to 1f, "Y" to 4f, "Z" to -5f)
        assertEquals(1.0, knownSem.abduceNoise(observed.mapValues { it.value.toDouble() }).getValue("Z"), 1e-6)

        val result = engine.counterfactualReasoning(knownSem, observed, mapOf("X" to 3f), "Z")
        // do(X=3): Y = 2*3 + 1 + 1 = 8; Z = -1.5*8 + 1 = -11
        assertEquals(-11f, result.predictedOutcome, 1e-6f)
        assertEquals(0f, result.predictedStdDev, 1e-6f)
        assertEquals(8f, result.alternativeWorlds.single().values.getValue("Y"), 1e-6f)
        assertEquals(-5f, result.factualValues.getValue("Z"), 1e-6f)

        // Same answer twice: no randomness
        assertEquals(result, engine.counterfactualReasoning(knownSem, observed, mapOf("X" to 3f), "Z"))
    }

    @Test
    fun `counterfactual with partial evidence uses the Gaussian posterior of the noise`() {
        val engine = CausalReasoningEngine(Hypergraph())
        // Only Y=4 observed. Y = 2 U_x + 1 + U_y with Var(2U_x)=4, Var(U_y)=0.5, residual 3:
        // E[U_x|Y] = 2*3/4.5, E[U_y|Y] = 0.5*3/4.5. Under do(X=0): Y' = 1 + E[U_y|Y], Z' = -1.5 Y'
        val result = engine.counterfactualReasoning(knownSem, mapOf("Y" to 4f), mapOf("X" to 0f), "Z")
        val expectedY = 1.0 + 0.5 * 3 / 4.5
        assertEquals((-1.5 * expectedY).toFloat(), result.predictedOutcome, 1e-5f)
        // Posterior Var(U_y | Y) = 0.5 - 0.25/4.5; Z' sd = sqrt(1.5^2 * that + Var(U_z))
        val expectedSd = kotlin.math.sqrt(2.25 * (0.5 - 0.25 / 4.5) + 0.25)
        assertEquals(expectedSd.toFloat(), result.predictedStdDev, 1e-5f)
    }

    @Test
    fun `fitted SEM counterfactual matches the generating model`() {
        val rng = java.util.Random(11)
        val data = List(3000) {
            val x = rng.nextGaussian()
            val y = 2 * x + 1 + kotlin.math.sqrt(0.5) * rng.nextGaussian()
            val z = -1.5 * y + 0.5 * rng.nextGaussian()
            mapOf("X" to x.toFloat(), "Y" to y.toFloat(), "Z" to z.toFloat())
        }
        val engine = CausalReasoningEngine(Hypergraph())
        val graph = CausalReasoningEngine.CausalGraph(
            nodes = setOf("X", "Y", "Z"),
            edges = mapOf("X" to setOf("Y"), "Y" to setOf("Z")),
            strengths = emptyMap()
        )
        val model = engine.fitStructuralModel(graph, data)
        assertEquals(2.0, model.coefficient("X", "Y"), 0.05)
        assertEquals(1.0, model.intercepts.getValue("Y"), 0.05)
        assertEquals(-1.5, model.coefficient("Y", "Z"), 0.05)

        val result = engine.counterfactualReasoning(model, mapOf("X" to 1f, "Y" to 4f, "Z" to -5f), mapOf("X" to 3f), "Z")
        assertEquals(-11f, result.predictedOutcome, 0.3f)

        val intervention = engine.simulateIntervention(model, "X", 2f)
        // E[Z | do(X=2)] = -1.5 * (2*2 + 1) = -7.5; baseline E[Z] = -1.5
        assertEquals(-7.5f, intervention.predictedValues.getValue("Z"), 0.2f)
        assertEquals(-6f, intervention.predictedEffects.getValue("Z"), 0.2f)
    }

    @Test
    fun `do-operator cuts incoming edges of the intervened variable`() {
        val engine = CausalReasoningEngine(Hypergraph())
        // Intervening on Y leaves X at its own mean and makes Z depend only on the set value
        val result = engine.simulateIntervention(knownSem, "Y", 10f)
        assertEquals(0f, result.predictedValues.getValue("X"), 1e-9f)
        assertEquals(-15f, result.predictedValues.getValue("Z"), 1e-5f)
        assertEquals(setOf("Z"), result.predictedEffects.keys)
    }
}
