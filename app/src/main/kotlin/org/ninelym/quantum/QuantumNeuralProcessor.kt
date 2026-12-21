package org.ninelym.quantum

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.ninecog.cognitive.CognitiveTensor
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * A small, exact state-vector quantum circuit simulator used as a "quantum feature map".
 *
 * Nothing here is quantum hardware and there is no native library: the processor keeps the full
 * complex state vector of `n` qubits (2^n amplitudes) in Kotlin and applies real unitary gates to
 * it, so it is limited to [MAX_QUBITS] qubits (4096 amplitudes); larger registers are rejected.
 *
 * [processVector] encodes an input vector into the circuit
 *
 * ```
 * |0…0⟩ → RY(πx₀)…RY(πxₙ₋₁) → CNOT(0→1)…CNOT(n-2→n-1) → RZ(πx₀)… → RY(πxₙ)…RY(πx₂ₙ₋₁)
 * ```
 *
 * (input components are clamped to [0, 1] and reused cyclically when the vector is shorter than
 * the number of angles) and measures the resulting state exactly:
 * - [QuantumProcessingResult.measurement]: P(qubit i = 1) for every qubit;
 * - [QuantumProcessingResult.entanglement]: von Neumann entanglement entropy (bits) of the
 *   bipartition first ⌊n/2⌋ qubits | rest, between 0 (product state) and ⌊n/2⌋;
 * - [QuantumProcessingResult.coherence]: normalised l1-norm of coherence of the final state in
 *   the computational basis, (Σ|aᵢ|)² − 1 divided by its maximum 2ⁿ − 1, in [0, 1];
 * - [QuantumProcessingResult.interference]: total-variation distance between the real output
 *   distribution and the one obtained when the last RY layer acts on probabilities instead of
 *   amplitudes (i.e. with the phases discarded), in [0, 1] — how much the outcome depends on
 *   amplitudes interfering.
 */
class QuantumNeuralProcessor {

    companion object {
        /** Largest register this simulator accepts (2^12 = 4096 complex amplitudes). */
        const val MAX_QUBITS = 12
    }

    private val _quantumState = MutableStateFlow(QuantumSystemState())

    /** Summary of the register and of the last processed input. */
    val quantumState: StateFlow<QuantumSystemState> = _quantumState.asStateFlow()

    private var numQubits = 0
    private var re = DoubleArray(0)
    private var im = DoubleArray(0)

    /**
     * Allocate a register of [numQubits] qubits in |0…0⟩. Defaults to one qubit per
     * [CognitiveTensor] dimension.
     *
     * @throws IllegalArgumentException when [numQubits] is not in 1..[MAX_QUBITS].
     */
    fun initialize(numQubits: Int = CognitiveTensor.TENSOR_DIMENSIONS) {
        require(numQubits in 1..MAX_QUBITS) {
            "The state-vector simulator supports 1..$MAX_QUBITS qubits, not $numQubits"
        }
        this.numQubits = numQubits
        resetState()
        _quantumState.value = QuantumSystemState(numQubits = numQubits)
    }

    /** Whether [initialize] has allocated a register. */
    val isInitialized: Boolean get() = numQubits > 0

    /** Run the circuit on the values of [tensor] (see the class documentation). */
    suspend fun processQuantum(tensor: CognitiveTensor): QuantumProcessingResult = processVector(tensor.toArray())

    /**
     * Run the encoding circuit on [input] and measure the final state. Fails (success = false
     * with an error) when the register is not initialized or [input] is empty.
     */
    suspend fun processVector(input: FloatArray): QuantumProcessingResult = withContext(Dispatchers.Default) {
        val start = System.currentTimeMillis()
        try {
            check(isInitialized) { "The quantum processor is not initialized" }
            require(input.isNotEmpty()) { "Quantum processing needs a non-empty input vector" }
            val n = numQubits
            fun angle(k: Int) = PI * input[k % input.size].coerceIn(0f, 1f)

            resetState()
            for (q in 0 until n) applyRy(q, angle(q))
            for (q in 0 until n - 1) applyCnot(q, q + 1)
            for (q in 0 until n) applyRz(q, angle(q))

            // Phase-free reference for the interference measure: the last layer applied to probabilities
            var classical = probabilities()
            for (q in 0 until n) classical = stochasticRy(classical, q, angle(n + q))
            for (q in 0 until n) applyRy(q, angle(n + q))

            val probs = probabilities()
            val interference = 0.5 * probs.indices.sumOf { abs(probs[it] - classical[it]) }
            val entanglement = entanglementEntropy(n / 2)
            val coherence = l1Coherence()
            val state = QuantumState(
                real = FloatArray(re.size) { re[it].toFloat() },
                imag = FloatArray(im.size) { im[it].toFloat() },
                numQubits = n,
                isEntangled = entanglement > 1e-6
            )
            val result = QuantumProcessingResult(
                quantumState = state,
                interference = interference.toFloat(),
                measurement = FloatArray(n) { q -> marginalOne(probs, q).toFloat() },
                entanglement = entanglement.toFloat(),
                coherence = coherence.toFloat(),
                processingTimeMs = System.currentTimeMillis() - start,
                success = true
            )
            _quantumState.value = QuantumSystemState(
                numQubits = n,
                lastEntanglementBits = result.entanglement,
                lastCoherence = result.coherence,
                lastInterference = result.interference
            )
            result
        } catch (e: Exception) {
            QuantumProcessingResult(success = false, error = e.message, processingTimeMs = System.currentTimeMillis() - start)
        }
    }

    /** Return the register to |0…0⟩. */
    fun reset() {
        if (isInitialized) resetState()
    }

    /** Release the register. */
    fun shutdown() {
        numQubits = 0
        re = DoubleArray(0)
        im = DoubleArray(0)
        _quantumState.value = QuantumSystemState()
    }

    // ----- state vector -----

    private fun resetState() {
        re = DoubleArray(1 shl numQubits)
        im = DoubleArray(1 shl numQubits)
        re[0] = 1.0
    }

    /** RY(θ) = [[cos θ/2, −sin θ/2], [sin θ/2, cos θ/2]] on qubit [q] (bit q of the basis index). */
    private fun applyRy(q: Int, theta: Double) {
        val c = cos(theta / 2); val s = sin(theta / 2)
        val bit = 1 shl q
        for (i in re.indices) {
            if (i and bit != 0) continue
            val j = i or bit
            val r0 = re[i]; val i0 = im[i]; val r1 = re[j]; val i1 = im[j]
            re[i] = c * r0 - s * r1; im[i] = c * i0 - s * i1
            re[j] = s * r0 + c * r1; im[j] = s * i0 + c * i1
        }
    }

    /** RZ(θ) = diag(e^{−iθ/2}, e^{iθ/2}) on qubit [q]. */
    private fun applyRz(q: Int, theta: Double) {
        val bit = 1 shl q
        for (i in re.indices) {
            val phi = if (i and bit == 0) -theta / 2 else theta / 2
            val c = cos(phi); val s = sin(phi)
            val r = re[i]; val m = im[i]
            re[i] = r * c - m * s
            im[i] = r * s + m * c
        }
    }

    /** CNOT: flips [target] in every basis state whose [control] bit is 1. */
    private fun applyCnot(control: Int, target: Int) {
        val cb = 1 shl control; val tb = 1 shl target
        for (i in re.indices) {
            if (i and cb != 0 && i and tb == 0) {
                val j = i or tb
                val r = re[i]; re[i] = re[j]; re[j] = r
                val m = im[i]; im[i] = im[j]; im[j] = m
            }
        }
    }

    private fun probabilities(): DoubleArray = DoubleArray(re.size) { re[it] * re[it] + im[it] * im[it] }

    /** The RY layer acting on a probability vector: transition probabilities |U_ij|². */
    private fun stochasticRy(p: DoubleArray, q: Int, theta: Double): DoubleArray {
        val c2 = cos(theta / 2).let { it * it }; val s2 = 1 - c2
        val bit = 1 shl q
        val out = p.copyOf()
        for (i in p.indices) {
            if (i and bit != 0) continue
            val j = i or bit
            out[i] = c2 * p[i] + s2 * p[j]
            out[j] = s2 * p[i] + c2 * p[j]
        }
        return out
    }

    private fun marginalOne(p: DoubleArray, q: Int): Double {
        val bit = 1 shl q
        return p.indices.filter { it and bit != 0 }.sumOf { p[it] }
    }

    private fun l1Coherence(): Double {
        val dim = re.size
        if (dim < 2) return 0.0
        val sumAbs = re.indices.sumOf { hypot(re[it], im[it]) }
        return ((sumAbs * sumAbs - 1.0) / (dim - 1)).coerceIn(0.0, 1.0)
    }

    /**
     * Von Neumann entropy (bits) of the reduced state of the lowest [k] qubits. The reduced
     * density matrix ρ = A A† (A: 2^k × 2^(n−k) amplitude matrix) is Hermitian; its eigenvalues are
     * found with the Jacobi method on the real symmetric embedding [[Re ρ, −Im ρ], [Im ρ, Re ρ]],
     * whose spectrum is ρ's with every eigenvalue doubled.
     */
    internal fun entanglementEntropy(k: Int): Double {
        if (k <= 0 || k >= numQubits) return 0.0
        val dA = 1 shl k
        val dB = 1 shl (numQubits - k)
        // index = a + dA * b  (qubits 0..k-1 are subsystem A)
        val rhoRe = Array(dA) { DoubleArray(dA) }
        val rhoIm = Array(dA) { DoubleArray(dA) }
        for (a1 in 0 until dA) for (a2 in 0 until dA) {
            var sr = 0.0; var si = 0.0
            for (b in 0 until dB) {
                val i1 = a1 + dA * b; val i2 = a2 + dA * b
                // ψ(a1,b) · conj(ψ(a2,b))
                sr += re[i1] * re[i2] + im[i1] * im[i2]
                si += im[i1] * re[i2] - re[i1] * im[i2]
            }
            rhoRe[a1][a2] = sr; rhoIm[a1][a2] = si
        }
        val m = 2 * dA
        val sym = Array(m) { r -> DoubleArray(m) { c ->
            val rr = r % dA; val cc = c % dA
            when {
                r < dA && c < dA -> rhoRe[rr][cc]
                r < dA -> -rhoIm[rr][cc]
                c < dA -> rhoIm[rr][cc]
                else -> rhoRe[rr][cc]
            }
        } }
        val eigen = jacobiEigenvalues(sym)
        val ln2 = ln(2.0)
        return 0.5 * eigen.filter { it > 1e-12 }.sumOf { -it * ln(it) / ln2 }
    }

    private fun jacobiEigenvalues(input: Array<DoubleArray>): DoubleArray {
        val a = Array(input.size) { input[it].copyOf() }
        val n = a.size
        repeat(100) {
            var off = 0.0
            for (p in 0 until n) for (q in p + 1 until n) off += a[p][q] * a[p][q]
            if (off < 1e-22) return DoubleArray(n) { a[it][it] }
            for (p in 0 until n) for (q in p + 1 until n) {
                if (abs(a[p][q]) < 1e-300) continue
                val theta = (a[q][q] - a[p][p]) / (2 * a[p][q])
                val t = (if (theta >= 0) 1.0 else -1.0) / (abs(theta) + sqrt(theta * theta + 1))
                val c = 1 / sqrt(t * t + 1); val s = t * c
                for (k in 0 until n) {
                    val akp = a[k][p]; val akq = a[k][q]
                    a[k][p] = c * akp - s * akq
                    a[k][q] = s * akp + c * akq
                }
                for (k in 0 until n) {
                    val apk = a[p][k]; val aqk = a[q][k]
                    a[p][k] = c * apk - s * aqk
                    a[q][k] = s * apk + c * aqk
                }
            }
        }
        return DoubleArray(n) { a[it][it] }
    }
}

/**
 * Final state vector of a run: amplitude i is [real]`[i]` + i·[imag]`[i]`, where bit q of i is the
 * value of qubit q.
 */
data class QuantumState(
    val real: FloatArray,
    val imag: FloatArray,
    val numQubits: Int,
    /** True when the half/half bipartition has non-zero entanglement entropy. */
    val isEntangled: Boolean
) {
    /** Born-rule probability of every basis state. */
    fun probabilities(): FloatArray = FloatArray(real.size) { real[it] * real[it] + imag[it] * imag[it] }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is QuantumState) return false
        return real.contentEquals(other.real) && imag.contentEquals(other.imag) &&
            numQubits == other.numQubits && isEntangled == other.isEntangled
    }

    override fun hashCode(): Int {
        var result = real.contentHashCode()
        result = 31 * result + imag.contentHashCode()
        result = 31 * result + numQubits
        result = 31 * result + isEntangled.hashCode()
        return result
    }
}

/**
 * Measurements of one run of [QuantumNeuralProcessor.processVector]; see that class for the
 * definition of each quantity. On failure only [success] = false and [error] are meaningful.
 */
data class QuantumProcessingResult(
    val quantumState: QuantumState? = null,
    val interference: Float = 0f,
    val measurement: FloatArray? = null,
    /** Entanglement entropy in bits of the first ⌊n/2⌋ qubits against the rest. */
    val entanglement: Float = 0f,
    val coherence: Float = 0f,
    val processingTimeMs: Long = 0,
    val success: Boolean,
    val error: String? = null
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is QuantumProcessingResult) return false
        return quantumState == other.quantumState &&
            interference == other.interference &&
            (measurement?.contentEquals(other.measurement) ?: (other.measurement == null)) &&
            entanglement == other.entanglement &&
            coherence == other.coherence &&
            success == other.success &&
            error == other.error
    }

    override fun hashCode(): Int {
        var result = quantumState?.hashCode() ?: 0
        result = 31 * result + interference.hashCode()
        result = 31 * result + (measurement?.contentHashCode() ?: 0)
        result = 31 * result + entanglement.hashCode()
        result = 31 * result + coherence.hashCode()
        result = 31 * result + success.hashCode()
        return result
    }
}

/** Register size and the measurements of the most recent run (zeros before the first run). */
data class QuantumSystemState(
    val numQubits: Int = 0,
    val lastEntanglementBits: Float = 0f,
    val lastCoherence: Float = 0f,
    val lastInterference: Float = 0f
)
