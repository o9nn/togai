package org.ninecog.cognitive.swarm

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Seeded swarm engines reproduce their runs exactly. */
class SwarmReproducibilityTest {

    private val sphere: (FloatArray) -> Float = { x -> x.sumOf { (it * it).toDouble() }.toFloat() }

    private fun engine(seed: Long?) = SwarmIntelligenceEngine(
        SwarmIntelligenceEngine.SwarmConfig(defaultPopulationSize = 15, maxIterations = 30, randomSeed = seed)
    )

    @Test
    fun `same seed gives identical results for PSO, ABC and firefly`() {
        val runs = listOf(7L, 7L).map { seed ->
            val e = engine(seed)
            listOf(
                e.particleSwarmOptimization(sphere, 3, -5f to 5f),
                e.artificialBeeColony(sphere, 3, -5f to 5f),
                e.fireflyOptimization(sphere, 3, -5f to 5f)
            )
        }
        runs[0].zip(runs[1]).forEach { (a, b) ->
            assertEquals(a.convergenceHistory, b.convergenceHistory)
            assertTrue(a.bestSolution.position.contentEquals(b.bestSolution.position))
            assertEquals(a.bestSolution.fitness, b.bestSolution.fitness)
        }
    }

    @Test
    fun `different seeds explore differently`() {
        val a = engine(1).particleSwarmOptimization(sphere, 3, -5f to 5f)
        val b = engine(2).particleSwarmOptimization(sphere, 3, -5f to 5f)
        assertTrue(!a.bestSolution.position.contentEquals(b.bestSolution.position))
    }
}
