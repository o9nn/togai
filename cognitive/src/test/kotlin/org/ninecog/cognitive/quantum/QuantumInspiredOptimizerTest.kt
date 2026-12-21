package org.ninecog.cognitive.quantum

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The quantum-inspired optimizer is a seeded classical metaheuristic. */
class QuantumInspiredOptimizerTest {

    /** Maximised at x = (0.3, 0.7). */
    private val objective: (FloatArray) -> Float = { x -> -((x[0] - 0.3f) * (x[0] - 0.3f) + (x[1] - 0.7f) * (x[1] - 0.7f)) }

    @Test
    fun `same seed reproduces the run exactly`() {
        val a = QuantumInspiredOptimizer(populationSize = 20, maxGenerations = 40, seed = 123).optimize(objective, 2)
        val b = QuantumInspiredOptimizer(populationSize = 20, maxGenerations = 40, seed = 123).optimize(objective, 2)
        assertTrue(a.solution.contentEquals(b.solution))
        assertEquals(a.convergenceHistory, b.convergenceHistory)
        assertEquals(a.generations, b.generations)
    }

    @Test
    fun `seeded search finds a good solution`() {
        val result = QuantumInspiredOptimizer(populationSize = 30, maxGenerations = 100, seed = 5).optimize(objective, 2)
        assertTrue(result.fitness > -0.01f, "fitness ${result.fitness}")
        // The best-so-far history never gets worse
        result.convergenceHistory.zipWithNext().forEach { (prev, next) -> assertTrue(next >= prev) }
    }
}
