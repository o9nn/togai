package org.ninelym.nativehost

import org.junit.AfterClass
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test
import org.ninecog.cognitive.CognitiveTensor
import org.ninecog.cognitive.neural.BatchOperation
import org.ninecog.cognitive.neural.GgmlBackend
import org.ninecog.cognitive.neural.GgmlNeuralSymbolicKernel
import org.ninecog.cognitive.neural.TensorOperation
import kotlin.math.exp
import kotlin.math.sqrt
import kotlin.math.tanh

/**
 * Checks the neural-symbolic kernel's ggml compute graphs (host build of
 * libggml-neural-symbolic.so, the same sources as the APK, on the ggml CPU backend) against the
 * reference math computed here in Kotlin. Skipped when the host library was not built
 * (`gradle :app:buildHostNative`).
 */
class GgmlKernelHostTest {

    companion object {
        private val kernel = GgmlNeuralSymbolicKernel()

        @JvmStatic
        @BeforeClass
        fun load() {
            val lib = HostNative.requireLibrary(GgmlNeuralSymbolicKernel.NATIVE_LIBRARY)
            System.load(lib.absolutePath)
            // The kernel class looks for the library on java.library.path (the APK's lib dir); here
            // it was loaded from the host build directory instead, so tell the class it is present.
            GgmlNeuralSymbolicKernel::class.java.getDeclaredField("isNativeLibraryLoaded")
                .apply { isAccessible = true }.setBoolean(null, true)
            assertTrue(kernel.initialize(GgmlBackend.CPU))
        }

        @JvmStatic
        @AfterClass
        fun unload() {
            assertTrue(kernel.shutdown())
        }

        private const val D = 5
        private const val TOLERANCE = 1e-5f
    }

    private val x = floatArrayOf(0.3f, -0.7f, 0.5f, 0.9f, 0.1f, 0.25f, 0.6f, 0.8f, 0.4f)
    private val input = CognitiveTensor.fromArray(x)
    private val w = FloatArray(D * D) { i -> ((i * 7) % 11 - 5) / 10f }  // W[r][c] = w[r*5+c]

    private fun wx(v: FloatArray) = FloatArray(D) { r -> (0 until D).sumOf { c -> (w[r * D + c] * v[c]).toDouble() }.toFloat() }

    private fun run(op: TensorOperation, weights: FloatArray = w) = kernel.tensorInference(input, weights, op).toArray()

    @Test
    fun `forward pass is tanh of W x`() {
        val z = wx(x)
        val expected = FloatArray(9) { i -> if (i < D) tanh(z[i]) else x[i] }
        assertArrayEquals(expected, run(TensorOperation.FORWARD), TOLERANCE)
    }

    @Test
    fun `backward pass is the gradient of sum tanh W x`() {
        val t = wx(x).map { tanh(it) }
        val expected = FloatArray(9) { j ->
            if (j < D) (0 until D).sumOf { r -> (w[r * D + j] * (1 - t[r] * t[r])).toDouble() }.toFloat() else 0f
        }
        assertArrayEquals(expected, run(TensorOperation.BACKWARD), TOLERANCE)
        // and it matches a numerical gradient of the forward pass
        val h = 1e-3f
        for (j in 0 until D) {
            val plus = x.copyOf().also { it[j] += h }
            val minus = x.copyOf().also { it[j] -= h }
            val numeric = (wx(plus).sumOf { tanh(it).toDouble() } - wx(minus).sumOf { tanh(it).toDouble() }) / (2 * h)
            assertEquals(numeric.toFloat(), expected[j], 1e-3f)
        }
    }

    @Test
    fun `attention scales x by softmax of W x over sqrt d`() {
        val s = wx(x).map { it / sqrt(D.toFloat()) }
        val m = s.maxOrNull()!!
        val e = s.map { exp(it - m) }
        val a = e.map { it / e.sum() }
        val expected = FloatArray(9) { i -> if (i < D) x[i] * a[i] else x[i] }
        assertArrayEquals(expected, run(TensorOperation.ATTENTION), TOLERANCE)
    }

    @Test
    fun `symbolic reasoning is the clamped truth confidence rule product`() {
        val rules = floatArrayOf(1.5f, 2f, -1f, 0.5f)  // shorter than 5: the missing rule weight is 1
        val expected = FloatArray(9) { i ->
            if (i < D) {
                val c = if (i + 1 < x.size) x[i + 1] else 0.5f
                val r = if (i < rules.size) rules[i] else 1f
                (x[i] * c * r).coerceIn(0f, 1f)
            } else x[i]
        }
        assertArrayEquals(expected, run(TensorOperation.SYMBOLIC_REASONING, rules), TOLERANCE)
    }

    private val batch = listOf(
        CognitiveTensor.fromArray(floatArrayOf(0.1f, 0.2f, 0.3f, 0.9f, 0.5f, -0.5f, 1.5f, 0.0f, 2.0f)),
        CognitiveTensor.fromArray(floatArrayOf(-0.4f, 0.8f, 0.1f, 0.2f, 0.7f, 0.3f, 0.3f, 0.3f, 0.3f)),
        CognitiveTensor.fromArray(floatArrayOf(1.2f, -1.1f, 0.6f, -0.3f, 0.0f, 0.9f, 0.1f, 0.2f, 0.4f))
    )

    @Test
    fun `parallel inference applies tanh to every tensor`() {
        val out = kernel.batchProcess(batch, BatchOperation.PARALLEL_INFERENCE)
        assertEquals(3, out.size)
        batch.zip(out).forEach { (i, o) ->
            assertArrayEquals(i.toArray().map { tanh(it) }.toFloatArray(), o.toArray(), TOLERANCE)
        }
    }

    @Test
    fun `sequential processing carries state from tensor to tensor`() {
        val out = kernel.batchProcess(batch, BatchOperation.SEQUENTIAL_PROCESSING)
        var state = FloatArray(D)
        batch.zip(out).forEach { (i, o) ->
            val v = i.toArray()
            val head = FloatArray(D) { j -> tanh(v[j] + 0.5f * state[j]) }
            val expected = FloatArray(9) { j -> if (j < D) head[j] else tanh(v[j]) }
            assertArrayEquals(expected, o.toArray(), TOLERANCE)
            state = head
        }
    }

    @Test
    fun `attention pooling weights tensors by softmax of salience`() {
        val out = kernel.batchProcess(batch, BatchOperation.ATTENTION_POOLING)
        val sal = batch.map { it.salience }
        val m = sal.maxOrNull()!!
        val e = sal.map { exp(it - m) }
        val a = e.map { it / e.sum() }
        batch.zip(out).forEachIndexed { k, (i, o) ->
            assertArrayEquals(i.toArray().map { it * a[k] }.toFloatArray(), o.toArray(), TOLERANCE)
        }
    }

    @Test
    fun `backends that are not in the build are rejected`() {
        val other = GgmlNeuralSymbolicKernel()
        assertFalse(other.initialize(GgmlBackend.VULKAN))
        assertFalse(other.initialize(GgmlBackend.OPENCL))
        assertFalse(other.initialize(GgmlBackend.HEXAGON))
        // the CPU context created in load() is untouched by the failed attempts
        assertArrayEquals(run(TensorOperation.FORWARD), run(TensorOperation.FORWARD), 0f)
    }
}
