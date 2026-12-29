package org.ninecog.cognitive.timecrystal

import kotlinx.serialization.Serializable
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/**
 * Parameters of the [TimeCrystalNeuron] dynamics.
 */
data class TimeCrystalConfig(
    /**
     * Kuramoto coupling strength K (1/s) between the oscillators of one temporal scale. 0 leaves
     * every oscillator at its natural frequency, so the neuron is exactly periodic with the model's
     * cycle length (a pure time crystal).
     */
    val coupling: Double = 1.0,
    /**
     * Depth κ (0..1) of the phase–amplitude coupling across scales: the amplitude of a scale is
     * `1 − κ·(1 − Re Z)/2`, where Z is the mean field of the next slower scale, so it swings between
     * `1 − κ` (slow trough) and 1 (slow peak). 0 keeps every amplitude at 1.
     */
    val pacDepth: Double = 0.5,
    /** Largest internal integration step in seconds; [TimeCrystalNeuron.advance] splits longer intervals. */
    val maxStepSeconds: Double = 0.005,
    /**
     * Spread (0..1 of a full turn) of the deterministic initial phases: oscillator `j` starts at
     * `2π · spread · frac((j + 1) / φ)` (φ the golden ratio), so phases are spread out but
     * reproducible. 0 starts every oscillator at phase 0. The default, half a turn, keeps every
     * scale's phases inside an open half-circle, from where any K > 0 pulls them fully into phase;
     * wider spreads can start near the unstable anti-phase states of the Kuramoto model.
     */
    val initialPhaseSpread: Double = 0.5
) {
    init {
        require(coupling >= 0.0 && coupling.isFinite()) { "coupling must be a finite value >= 0" }
        require(pacDepth in 0.0..1.0) { "pacDepth must be in 0..1" }
        require(maxStepSeconds > 0.0 && maxStepSeconds.isFinite()) { "maxStepSeconds must be > 0" }
        require(initialPhaseSpread in 0.0..1.0) { "initialPhaseSpread must be in 0..1" }
    }
}

/**
 * The sys-n state of the neuron at one moment: which universal (slow, global) and particular
 * (fast, local) components are active, i.e. in the positive half of their cycle (`cos θ > 0`).
 */
data class SysNState(
    /** Neuron time in seconds. */
    val timeSeconds: Double,
    /** Position in the model's cycle, `(t mod cycle) / cycle`, 0..1. */
    val cyclePosition: Double,
    /** Active universal components. */
    val activeUniversal: List<ComponentKey>,
    /** Active particular components. */
    val activeParticular: List<ComponentKey>
)

/** Collective state of the oscillators of one temporal scale. */
@Serializable
data class ScaleState(
    /** Scale key, e.g. `very_slow`. */
    val scale: String,
    /** Display name of the scale. */
    val label: String,
    /** Period in seconds. */
    val periodSeconds: Double,
    /** Mean-field phase Ψ of the scale in radians, 0..2π. */
    val phase: Double,
    /** Amplitude set by the next slower scale's phase (phase–amplitude coupling), 1 − κ..1. */
    val amplitude: Double,
    /** Kuramoto order parameter r = |mean of e^{iθ}|, 0 (incoherent) .. 1 (in phase). */
    val orderParameter: Double,
    /** Oscillators at this scale. */
    val oscillators: Int
)

/** Phase of one component oscillator. */
@Serializable
data class OscillatorState(
    /** Abbreviation, e.g. `Fi-lo`. */
    val abbreviation: String,
    /** Full name. */
    val name: String,
    /** Scale key. */
    val scale: String,
    /** Period in seconds. */
    val periodSeconds: Double,
    /** Phase θ in radians, 0..2π. */
    val phase: Double,
    /** In the positive half-cycle (`cos θ > 0`). */
    val active: Boolean
)

/**
 * Model summary and current state of a [TimeCrystalNeuron], as served by the mesh API
 * (`GET /api/v1/timecrystal`) and shown on the app's Engine screen.
 */
@Serializable
data class TimeCrystalSnapshot(
    /** Model context. */
    val context: String,
    /** `[a, b, c, d]`. */
    val structure: List<Int>,
    /** Components (distinct abbreviation and scale). */
    val componentCount: Int,
    /** Exact cycle length (LCM of the periods) in milliseconds. */
    val cycleLengthMs: Long,
    /** Cycle length in seconds. */
    val cycleLengthSeconds: Double,
    /** Neuron time in seconds. */
    val timeSeconds: Double,
    /** Position in the cycle, 0..1. */
    val cyclePosition: Double,
    /** Kuramoto coupling K. */
    val coupling: Double,
    /** Phase–amplitude coupling depth κ. */
    val pacDepth: Double,
    /** Universal rhythm, 0..1 (see [TimeCrystalNeuron.universalRhythm]). */
    val universalRhythm: Double,
    /** Per-scale state, fastest first. */
    val scales: List<ScaleState>,
    /** The universal (slow) oscillators. */
    val universal: List<OscillatorState>,
    /** The particular (fast) oscillators. */
    val particular: List<OscillatorState>,
    /** Labels (`abbreviation@scale`) of the active universal components. */
    val activeUniversal: List<String>,
    /** Labels of the active particular components. */
    val activeParticular: List<String>,
    /** Whether the cognitive engine modulates attention with this neuron (set by the engine). */
    val attentionModulation: Boolean = false,
    /** Gain the engine applies to attention spreading now; 1 when not modulating (set by the engine). */
    val attentionGain: Double = 1.0
)

/**
 * A running time crystal neuron: the oscillator dynamics of a [TimeCrystalNeuronModel]
 * (Nanobrain Fig 6.14, via the `time-crystal-neuron` skill).
 *
 * **Oscillators.** Each distinct component ([ComponentKey]: abbreviation and temporal scale) is a
 * phase oscillator θᵢ with natural frequency ωᵢ = 2π / periodᵢ.
 *
 * **Nested coupling.**
 * - Within a scale, Kuramoto coupling: dθᵢ/dt = ωᵢ + (K/Nₛ) Σⱼ sin(θⱼ − θᵢ) over the Nₛ oscillators
 *   of the same scale. All of them share ωᵢ, so any K > 0 pulls them into phase; the order
 *   parameter r = |⟨e^{iθ}⟩| rises toward 1.
 * - Across scales, phase–amplitude coupling: the amplitude of scale s is
 *   Aₛ = 1 − κ·(1 − Re Zₛ₊₁)/2, Zₛ₊₁ the mean field ⟨e^{iθ}⟩ of the next slower scale in the model.
 *   A slow peak opens the faster scale fully; a slow trough damps it to 1 − κ. The slowest scale
 *   has amplitude 1. This is the nesting of fast rhythms inside slow ones that the figure shows.
 *
 * **Integration.** [advance] integrates with classical Runge–Kutta (RK4) in equal sub-steps of at
 * most [TimeCrystalConfig.maxStepSeconds], so the result does not depend (beyond the integrator's
 * tolerance) on how a time span is split into calls. With K = 0 the solution is exact
 * (θᵢ(t) = θᵢ(0) + ωᵢt), and the state repeats after the model's cycle length (state(t) ==
 * state(t + cycle)): a time crystal.
 *
 * **Outputs.** Per-scale phase, amplitude and order parameter ([scaleStates]); the universal
 * rhythm, 0..1, from the slow universal oscillators ([universalRhythm]); and the sys-n state, the
 * active universal and particular components ([sysNState]).
 *
 * Thread-safe: every method is synchronized.
 */
class TimeCrystalNeuron(
    /** The model whose components oscillate. */
    val model: TimeCrystalNeuronModel,
    /** Coupling and integration parameters. */
    val config: TimeCrystalConfig = TimeCrystalConfig()
) {
    private val components = model.components
    private val n = components.size
    private val omega = DoubleArray(n) { 2 * PI / components[it].periodSeconds }
    private val scales = model.scales
    private val scaleOf = IntArray(n) { scales.indexOf(components[it].scale) }
    private val groups: List<IntArray> = scales.indices.map { s -> (0 until n).filter { scaleOf[it] == s }.toIntArray() }
    private val initial = DoubleArray(n) { j -> 2 * PI * config.initialPhaseSpread * frac((j + 1) * INVERSE_GOLDEN_RATIO) }
    private val indexOf: Map<ComponentKey, Int> = components.withIndex().associate { it.value.key to it.index }

    // Unwrapped phases, so long runs keep their full precision
    private val theta = initial.copyOf()
    private var time = 0.0

    // RK4 work arrays
    private val k1 = DoubleArray(n)
    private val k2 = DoubleArray(n)
    private val k3 = DoubleArray(n)
    private val k4 = DoubleArray(n)
    private val tmp = DoubleArray(n)

    /** Neuron time in seconds since construction or [reset]. */
    val timeSeconds: Double @Synchronized get() = time

    /** Back to time 0 and the initial phases. */
    @Synchronized
    fun reset() {
        initial.copyInto(theta)
        time = 0.0
    }

    /**
     * Advance the neuron by [dtSeconds] (>= 0). Coupled dynamics are integrated with RK4 in
     * ceil(dt / maxStep) equal sub-steps; uncoupled ones exactly.
     */
    @Synchronized
    fun advance(dtSeconds: Double) {
        require(dtSeconds >= 0.0 && dtSeconds.isFinite()) { "dtSeconds must be a finite value >= 0, got $dtSeconds" }
        if (dtSeconds == 0.0 || n == 0) return
        if (config.coupling == 0.0) {
            for (i in 0 until n) theta[i] += omega[i] * dtSeconds
        } else {
            val steps = ceil(dtSeconds / config.maxStepSeconds).toInt().coerceAtLeast(1)
            val h = dtSeconds / steps
            repeat(steps) { rk4Step(h) }
        }
        time += dtSeconds
    }

    private fun rk4Step(h: Double) {
        derivative(theta, k1)
        for (i in 0 until n) tmp[i] = theta[i] + h / 2 * k1[i]
        derivative(tmp, k2)
        for (i in 0 until n) tmp[i] = theta[i] + h / 2 * k2[i]
        derivative(tmp, k3)
        for (i in 0 until n) tmp[i] = theta[i] + h * k3[i]
        derivative(tmp, k4)
        for (i in 0 until n) theta[i] += h / 6 * (k1[i] + 2 * k2[i] + 2 * k3[i] + k4[i])
    }

    // dθᵢ/dt = ωᵢ + (K/Nₛ) Σ_{j in scale s} sin(θⱼ − θᵢ)
    private fun derivative(phases: DoubleArray, out: DoubleArray) {
        val k = config.coupling
        for (group in groups) {
            val scaled = k / group.size
            for (i in group) {
                var sum = 0.0
                for (j in group) if (j != i) sum += sin(phases[j] - phases[i])
                out[i] = omega[i] + scaled * sum
            }
        }
    }

    /** Phase θ of [key], wrapped to 0..2π. @throws IllegalArgumentException for a component not in the model. */
    @Synchronized
    fun phaseOf(key: ComponentKey): Double = wrap(theta[index(key)])

    /** Total phase θ(t) of [key] in radians, not wrapped (θ(0) plus all the turns since). */
    @Synchronized
    fun unwrappedPhaseOf(key: ComponentKey): Double = theta[index(key)]

    /** Initial phase θ(0) of [key]. */
    fun initialPhaseOf(key: ComponentKey): Double = initial[index(key)]

    /** Whether [key] is in the positive half of its cycle (cos θ > 0). */
    @Synchronized
    fun isActive(key: ComponentKey): Boolean = cos(theta[index(key)]) > 0.0

    private fun index(key: ComponentKey): Int =
        indexOf[key] ?: throw IllegalArgumentException("$key is not a component of this model")

    /** Phase, amplitude and order parameter of every scale in the model, fastest first. */
    @Synchronized
    fun scaleStates(): List<ScaleState> {
        val fields = scales.indices.map { meanField(it) }
        return scales.mapIndexed { s, scale ->
            val (re, im) = fields[s]
            ScaleState(
                scale = scale.key,
                label = scale.label,
                periodSeconds = scale.periodSeconds,
                phase = wrap(atan2(im, re)),
                amplitude = amplitude(s, fields),
                orderParameter = hypot(re, im).coerceAtMost(1.0),
                oscillators = groups[s].size
            )
        }
    }

    private fun meanField(s: Int): Pair<Double, Double> {
        val group = groups[s]
        var re = 0.0
        var im = 0.0
        for (i in group) {
            re += cos(theta[i])
            im += sin(theta[i])
        }
        return re / group.size to im / group.size
    }

    private fun amplitude(s: Int, fields: List<Pair<Double, Double>>): Double {
        if (s + 1 >= scales.size) return 1.0
        val parentRe = fields[s + 1].first
        return 1.0 - config.pacDepth * (1.0 - parentRe) / 2.0
    }

    /**
     * The universal rhythm, 0..1: the mean of (1 + cos θ)/2 over the universal (slow, period
     * >= 0.5 s) oscillators. 1 when they are all at their peak, 0 when all are at their trough;
     * 0.5 when the model has no universal components.
     */
    @Synchronized
    fun universalRhythm(): Double {
        val universal = model.universal
        if (universal.isEmpty()) return 0.5
        return universal.sumOf { (1.0 + cos(theta[index(it.key)])) / 2.0 } / universal.size
    }

    /** The sys-n state now: the active universal and particular components. */
    @Synchronized
    fun sysNState(): SysNState {
        val cycle = model.cycleLengthSeconds
        return SysNState(
            timeSeconds = time,
            cyclePosition = if (cycle > 0) (time % cycle) / cycle else 0.0,
            activeUniversal = model.universal.map { it.key }.filter { cos(theta[index(it)]) > 0.0 },
            activeParticular = model.particular.map { it.key }.filter { cos(theta[index(it)]) > 0.0 }
        )
    }

    /** Model summary and current state. */
    @Synchronized
    fun snapshot(): TimeCrystalSnapshot {
        val state = sysNState()
        fun oscillator(c: Component) = OscillatorState(
            abbreviation = c.abbreviation,
            name = c.name,
            scale = c.scale.key,
            periodSeconds = c.periodSeconds,
            phase = wrap(theta[index(c.key)]),
            active = cos(theta[index(c.key)]) > 0.0
        )
        return TimeCrystalSnapshot(
            context = model.context,
            structure = model.structure,
            componentCount = n,
            cycleLengthMs = model.cycleLengthMs,
            cycleLengthSeconds = model.cycleLengthSeconds,
            timeSeconds = time,
            cyclePosition = state.cyclePosition,
            coupling = config.coupling,
            pacDepth = config.pacDepth,
            universalRhythm = universalRhythm(),
            scales = scaleStates(),
            universal = model.universal.map(::oscillator),
            particular = model.particular.map(::oscillator),
            activeUniversal = state.activeUniversal.map { it.label },
            activeParticular = state.activeParticular.map { it.label }
        )
    }

    /** Defaults. */
    companion object {
        private const val INVERSE_GOLDEN_RATIO = 0.6180339887498949
        private const val TWO_PI = 2 * PI

        /** The app's neuron: `Neuron [3,4,3,3]` for the deep tree echo agent, with default dynamics. */
        fun default(config: TimeCrystalConfig = TimeCrystalConfig()): TimeCrystalNeuron =
            TimeCrystalNeuron(TimeCrystalNeuronModel.build(), config)

        private fun frac(x: Double): Double = x - kotlin.math.floor(x)

        private fun wrap(angle: Double): Double {
            val r = angle % TWO_PI
            return if (r < 0) r + TWO_PI else r
        }
    }
}
