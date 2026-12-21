package org.ninelym.quantum

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class QuantumNeuralProcessorTest {

    private fun processor(qubits: Int) = QuantumNeuralProcessor().apply { initialize(qubits) }

    @Test
    fun `register size is capped`() {
        val p = QuantumNeuralProcessor()
        runCatching { p.initialize(QuantumNeuralProcessor.MAX_QUBITS + 1) }.let { assertTrue(it.isFailure) }
        runCatching { p.initialize(0) }.let { assertTrue(it.isFailure) }
        p.initialize(QuantumNeuralProcessor.MAX_QUBITS)
        assertTrue(p.isInitialized)
    }

    @Test
    fun `zero input leaves a product state measured as all zeros`(): Unit = runBlocking {
        val r = processor(4).processVector(FloatArray(8))
        assertTrue(r.success)
        r.measurement!!.forEach { assertEquals(0f, it, 1e-6f) }
        assertEquals(0f, r.entanglement, 1e-6f)
        assertEquals(0f, r.coherence, 1e-6f)
        assertEquals(1f, r.quantumState!!.probabilities()[0], 1e-6f)
    }

    @Test
    fun `half-turn on the control qubit makes a Bell state with one bit of entanglement`(): Unit = runBlocking {
        // RY(pi/2) on qubit 0, CNOT(0->1); later layers are 0 -> (|00> + |11>)/sqrt2
        val r = processor(2).processVector(floatArrayOf(0.5f, 0f, 0f, 0f))
        val p = r.quantumState!!.probabilities()
        assertEquals(0.5f, p[0], 1e-5f)
        assertEquals(0.5f, p[3], 1e-5f)
        assertEquals(1f, r.entanglement, 1e-4f)
        assertEquals(0.5f, r.measurement!![0], 1e-5f)
        assertEquals(0.5f, r.measurement!![1], 1e-5f)
        assertTrue(r.quantumState!!.isEntangled)
    }

    @Test
    fun `the output depends on the input`(): Unit = runBlocking {
        val p = processor(3)
        val a = p.processVector(floatArrayOf(0.1f, 0.7f, 0.3f))
        val b = p.processVector(floatArrayOf(0.9f, 0.2f, 0.6f))
        assertFalse(a.measurement!!.contentEquals(b.measurement!!))
        assertNotEquals(a.coherence, b.coherence)
        // Probabilities always sum to one
        assertEquals(1f, a.quantumState!!.probabilities().sum(), 1e-5f)
        assertEquals(1f, b.quantumState!!.probabilities().sum(), 1e-5f)
    }

    @Test
    fun `interference is measured against the phase-free distribution`(): Unit = runBlocking {
        // One qubit: RY(pi/3), RZ(pi/3), RY(pi/2). Exact P(1) = 0.71651; with the last rotation applied
        // to probabilities instead of amplitudes it would be 0.5, so the distance is 0.21651
        val r = processor(1).processVector(floatArrayOf(1f / 3, 0.5f))
        assertEquals(0.716506f, r.measurement!![0], 1e-4f)
        assertEquals(0.216506f, r.interference, 1e-4f)
        // A basis state before the last layer cannot interfere
        assertEquals(0f, processor(1).processVector(floatArrayOf(1f, 0.5f)).interference, 1e-5f)
    }

    @Test
    fun `uninitialized processor and empty input fail`(): Unit = runBlocking {
        assertFalse(QuantumNeuralProcessor().processVector(floatArrayOf(1f)).success)
        assertFalse(processor(2).processVector(FloatArray(0)).success)
    }
}
