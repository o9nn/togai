package org.ninecog.cognitive.healing

import org.ninecog.cognitive.CognitiveEngine
import org.ninecog.cognitive.hypergraph.Hypergraph

/**
 * Measures the health of a cognitive engine's hypergraph and reports it to a [SelfHealingSystem]
 * (the canonical self-healing implementation; this probe replaces the former
 * `selfhealing.SelfHealingCognitiveSystem`).
 *
 * Each [probe] computes, from the current graph:
 * - component [HYPERGRAPH_COMPONENT]: health = 1 − (dangling + self-referential links) / links;
 *   metrics `danglingLinks` and `selfReferentialLinks`;
 * - component [TENSOR_COMPONENT]: health = fraction of atoms whose truth value lies in 0..1 and
 *   whose attention value is finite and non-negative; metric `invalidAtoms`;
 * - component [ATTENTION_COMPONENT]: health 1 (attention has no right or wrong value); metrics
 *   `meanSti` and `stiStdDev`, which the healing system's own statistics turn into anomalies when
 *   they jump.
 *
 * With [autoRepair], defects found are repaired in place: dangling links removed, self-referential
 * links de-duplicated and invalid values clamped via [CognitiveEngine.clampAllTensors]; the repairs
 * are counted in the returned [ProbeReport].
 */
class CognitiveHealthProbe(
    private val engine: CognitiveEngine,
    private val hypergraph: Hypergraph,
    private val healingSystem: SelfHealingSystem,
    private val autoRepair: Boolean = true
) {

    /** Component ids this probe reports under. */
    companion object {
        /** Link integrity of the hypergraph. */
        const val HYPERGRAPH_COMPONENT = "hypergraph"
        /** Validity of atoms' truth and attention values. */
        const val TENSOR_COMPONENT = "tensors"
        /** Short-term-importance statistics. */
        const val ATTENTION_COMPONENT = "attention"
    }

    private var registered = false

    /** Register the three components with the healing system (done automatically by [probe]). */
    suspend fun register() {
        if (registered) return
        healingSystem.registerComponent(HYPERGRAPH_COMPONENT, "Hypergraph link integrity")
        healingSystem.registerComponent(TENSOR_COMPONENT, "Atom truth/attention validity")
        healingSystem.registerComponent(ATTENTION_COMPONENT, "Attention statistics")
        registered = true
    }

    /** Measure the graph now, report the results and, with [autoRepair], fix what was found. */
    suspend fun probe(): ProbeReport {
        register()
        val start = System.nanoTime()

        val linkCount = hypergraph.getAllLinks().size
        val dangling = hypergraph.findDanglingLinks().size
        val selfReferential = hypergraph.findSelfReferentialLinks().size
        val linkHealth = if (linkCount == 0) 1f else 1f - (dangling + selfReferential).toFloat() / linkCount

        val atoms = hypergraph.getAllAtoms()
        val invalid = atoms.count { atom ->
            val tv = atom.truthValue
            val av = atom.attentionValue
            !tv.isValid() || !av.sti.isFinite() || !av.lti.isFinite() || !av.isValid()
        }
        val tensorHealth = if (atoms.isEmpty()) 1f else 1f - invalid.toFloat() / atoms.size

        val stis = atoms.map { it.attentionValue.sti }.filter { it.isFinite() }
        val meanSti = if (stis.isEmpty()) 0f else stis.average().toFloat()
        val stdSti = if (stis.isEmpty()) 0f else
            kotlin.math.sqrt(stis.map { (it - meanSti) * (it - meanSti) }.average()).toFloat()

        val latencyMs = (System.nanoTime() - start) / 1_000_000
        healingSystem.reportMetric(HYPERGRAPH_COMPONENT, "danglingLinks", dangling.toFloat())
        healingSystem.reportMetric(HYPERGRAPH_COMPONENT, "selfReferentialLinks", selfReferential.toFloat())
        healingSystem.reportHealthCheck(HYPERGRAPH_COMPONENT, linkHealth, latencyMs)
        healingSystem.reportMetric(TENSOR_COMPONENT, "invalidAtoms", invalid.toFloat())
        healingSystem.reportHealthCheck(TENSOR_COMPONENT, tensorHealth, latencyMs)
        healingSystem.reportMetric(ATTENTION_COMPONENT, "meanSti", meanSti)
        healingSystem.reportMetric(ATTENTION_COMPONENT, "stiStdDev", stdSti)
        healingSystem.reportHealthCheck(ATTENTION_COMPONENT, 1f, latencyMs)

        var repairs = 0
        if (autoRepair) {
            repairs += hypergraph.removeDanglingLinks()
            repairs += hypergraph.repairSelfReferentialLinks()
            if (invalid > 0) repairs += engine.clampAllTensors()
        }

        return ProbeReport(
            atomCount = atoms.size,
            linkCount = linkCount,
            danglingLinks = dangling,
            selfReferentialLinks = selfReferential,
            invalidAtoms = invalid,
            meanSti = meanSti,
            stiStdDev = stdSti,
            linkHealth = linkHealth,
            tensorHealth = tensorHealth,
            repairsApplied = repairs
        )
    }
}

/**
 * What one [CognitiveHealthProbe.probe] measured (before any repair) and how many repairs it
 * applied (links removed or de-duplicated plus atoms clamped).
 */
data class ProbeReport(
    val atomCount: Int,
    val linkCount: Int,
    val danglingLinks: Int,
    val selfReferentialLinks: Int,
    val invalidAtoms: Int,
    val meanSti: Float,
    val stiStdDev: Float,
    val linkHealth: Float,
    val tensorHealth: Float,
    val repairsApplied: Int
)
