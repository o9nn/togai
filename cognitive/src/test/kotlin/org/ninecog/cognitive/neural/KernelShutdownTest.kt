package org.ninecog.cognitive.neural

import org.junit.Test
import kotlin.test.assertTrue

/** shutdown() is safe without the native library (the JVM test path). */
class KernelShutdownTest {
    @Test
    fun `shutdown without native library succeeds and is idempotent`() {
        val kernel = GgmlNeuralSymbolicKernel()
        if (!GgmlNeuralSymbolicKernel.isNativeLibraryLoaded) {
            assertTrue(!kernel.initialize())
        }
        assertTrue(kernel.shutdown())
        assertTrue(kernel.shutdown())
    }
}
