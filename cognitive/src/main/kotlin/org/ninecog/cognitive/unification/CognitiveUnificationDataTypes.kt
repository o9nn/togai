package org.ninecog.cognitive.unification

import org.ninecog.cognitive.CognitiveTensor
import org.ninecog.cognitive.ecan.ECANKernel
import org.ninecog.cognitive.hypergraph.Hypergraph

/**
 * Data types for Phase 6 Cognitive Unification
 * 
 * Comprehensive data structures for unified cognitive state monitoring,
 * health tracking, and system-wide consistency verification.
 */

/**
 * Unified cognitive state across all system phases
 */
data class UnifiedCognitiveState(
    val timestamp: Long,
    val phase1Primitives: CognitivePrimitivesState,
    val phase2Attention: ECANAttentionState,
    val phase4Mesh: CognitiveMeshState,
    val phase5MetaCognition: MetaCognitiveState,
    val phase6Testing: TestingValidationState,
    val overallHealth: Float,
    val unificationIndex: Float,
    val consistencyScore: Float,
    val tensorSignatures: Map<String, CognitiveTensor>
)

/**
 * Phase 1: Cognitive Primitives State
 */
data class CognitivePrimitivesState(
    val atomCount: Int,
    val linkCount: Int,
    val activeTensorCount: Int,
    val averageTruthValue: Float,
    val averageAttentionValue: Float,
    val hypergraphComplexity: Float,
    val primitiveHealth: Float
)

/**
 * Phase 2: ECAN Attention State
 */
data class ECANAttentionState(
    val totalSTI: Float,
    val totalLTI: Float,
    val averageSTI: Float,
    val averageLTI: Float,
    val attentionFocus: Float,
    val cyclesRun: Int,
    val attentionEfficiency: Float,
    val attentionHealth: Float
)

/**
 * Phase 4: Cognitive Mesh State
 */
data class CognitiveMeshState(
    val agentCount: Int,
    val sensorCount: Int,
    val effectorCount: Int,
    val meshConnectivity: Float,
    val distributedHealth: Float,
    /** False when no mesh is connected; the other fields are then zero, not measurements. */
    val connected: Boolean = false
)

/**
 * Phase 5: Meta-Cognitive State
 */
data class MetaCognitiveState(
    val selfAwareness: Float,
    val cognitiveRuleCount: Int,
    val processingEfficiency: Float,
    val attentionCoherence: Float,
    val evolutionFitness: Float,
    val convergenceRate: Float,
    val verificationDepth: Float,
    val systemHealth: Float,
    val metaCognitiveHealth: Float
)

/**
 * Phase 6: Testing and Validation State
 */
data class TestingValidationState(
    /** Share of the core cognitive functions that have actually run. */
    val testCoverage: Float,
    /** Share of active tensors passing validation right now. */
    val testsPassed: Float,
    val performanceBenchmarks: Map<String, Float>,
    val validationHealth: Float
)

/**
 * System-wide health metrics tracker
 */
class SystemHealthMetrics {
    private val healthHistory = mutableListOf<HealthSnapshot>()
    private var currentHealth = 0.5f
    private var healthTrend = 0.0f
    private var criticalAlerts = mutableListOf<HealthAlert>()
    
    /** One entry in the health history, copied from a [UnifiedCognitiveState]; [phaseHealthBreakdown] holds the health of five phases keyed by name. */
    data class HealthSnapshot(
        val timestamp: Long,
        val overallHealth: Float,
        val unificationIndex: Float,
        val consistencyScore: Float,
        val phaseHealthBreakdown: Map<String, Float>
    )
    
    /** An alert raised by [updateMetrics] when a state value falls below its alert threshold (or, with severity LOW, below its degraded threshold); [recommendedAction] names the metric, how far it fell and a remedy chosen from that metric and the current state. */
    data class HealthAlert(
        val timestamp: Long,
        val severity: AlertSeverity,
        val component: String,
        val message: String,
        val recommendedAction: String
    )
    
    /** Severity of a [HealthAlert]; [LOW] is raised when a value is degraded but still at or above its alert threshold. */
    enum class AlertSeverity {
        LOW, MEDIUM, HIGH, CRITICAL
    }
    
    /** Records a [HealthSnapshot] of [state] (keeping the last 200), sets the current health and trend (change since the previous update), and adds alerts for any values below their alert or degraded thresholds. */
    fun updateMetrics(state: UnifiedCognitiveState) {
        val snapshot = HealthSnapshot(
            timestamp = state.timestamp,
            overallHealth = state.overallHealth,
            unificationIndex = state.unificationIndex,
            consistencyScore = state.consistencyScore,
            phaseHealthBreakdown = mapOf(
                "primitives" to state.phase1Primitives.primitiveHealth,
                "attention" to state.phase2Attention.attentionHealth,
                "mesh" to state.phase4Mesh.distributedHealth,
                "metaCognition" to state.phase5MetaCognition.metaCognitiveHealth,
                "testing" to state.phase6Testing.validationHealth
            )
        )
        
        healthHistory.add(snapshot)
        if (healthHistory.size > 200) {
            healthHistory.removeFirst()
        }
        
        // Update current health and trend
        val previousHealth = currentHealth
        currentHealth = state.overallHealth
        healthTrend = currentHealth - previousHealth
        
        // Check for critical conditions
        checkForHealthAlerts(state)
    }
    
    /**
     * One monitored value: an alert of [severity] is raised below [alertBelow], and a LOW alert when the
     * value is below [degradedBelow] but at or above [alertBelow].
     */
    private class AlertRule(
        val component: String,
        val metric: String,
        val alertBelow: Float,
        val degradedBelow: Float,
        val severity: AlertSeverity,
        val read: (UnifiedCognitiveState) -> Float,
        val remedy: (UnifiedCognitiveState) -> String
    )
    
    private val alertRules = listOf(
        AlertRule("system", "Overall system health", 0.3f, 0.5f, AlertSeverity.CRITICAL, { it.overallHealth }) { state ->
            val (phase, health) = weakestPhase(state)
            "run diagnostics and recovery starting with the $phase phase, the weakest at ${fmt(health)}"
        },
        AlertRule("unification", "Unification index", 0.4f, 0.6f, AlertSeverity.HIGH, { it.unificationIndex }) { state ->
            val (phase, health) = weakestPhase(state)
            "review integration with the $phase phase (health ${fmt(health)}), which pulls unification down most"
        },
        AlertRule("consistency", "Consistency score", 0.5f, 0.7f, AlertSeverity.HIGH, { it.consistencyScore }) { state ->
            "verify the ${state.tensorSignatures.size} tensor signatures and cross-component data integrity"
        },
        AlertRule("metacognition", "Self-awareness", 0.3f, 0.5f, AlertSeverity.MEDIUM, { it.phase5MetaCognition.selfAwareness }) { state ->
            "run introspection more often (${state.phase5MetaCognition.cognitiveRuleCount} rules so far) to build history, rules and observation patterns"
        }
    )
    
    private fun checkForHealthAlerts(state: UnifiedCognitiveState) {
        alertRules.forEach { rule ->
            val value = rule.read(state)
            // A non-finite reading is treated as below every threshold
            val (severity, threshold) = when {
                !value.isFinite() || value < rule.alertBelow -> rule.severity to rule.alertBelow
                value < rule.degradedBelow -> AlertSeverity.LOW to rule.degradedBelow
                else -> return@forEach
            }
            val shortfall = if (value.isFinite()) threshold - value else threshold
            criticalAlerts.add(HealthAlert(
                timestamp = state.timestamp,
                severity = severity,
                component = rule.component,
                message = "${rule.metric} ${if (severity == AlertSeverity.LOW) "degraded" else "below alert threshold"}: " +
                    "${fmt(value)} (threshold ${fmt(threshold)})",
                recommendedAction = recommendAction(rule, severity, shortfall, threshold, value, state)
            ))
        }
        
        // Keep only the most recent alerts
        while (criticalAlerts.size > MAX_ALERTS) {
            criticalAlerts.removeFirst()
        }
    }
    
    /**
     * Urgency from how far the value fell (LOW: monitor; below the alert threshold by more than half of
     * it: immediately; otherwise: soon), the metric and its shortfall, and the metric-specific remedy.
     */
    private fun recommendAction(
        rule: AlertRule,
        severity: AlertSeverity,
        shortfall: Float,
        threshold: Float,
        value: Float,
        state: UnifiedCognitiveState
    ): String {
        val urgency = when {
            severity == AlertSeverity.LOW -> "Monitor"
            shortfall > threshold * 0.5f -> "Immediately"
            else -> "Soon"
        }
        return "$urgency: ${rule.metric.lowercase()} is ${fmt(value)}, ${fmt(shortfall)} below ${fmt(threshold)}; ${rule.remedy(state)}"
    }
    
    /** Name and health of the lowest-health phase (the mesh counts only when connected). */
    private fun weakestPhase(state: UnifiedCognitiveState): Pair<String, Float> {
        val phases = buildList {
            add("primitives" to state.phase1Primitives.primitiveHealth)
            add("attention" to state.phase2Attention.attentionHealth)
            if (state.phase4Mesh.connected) add("mesh" to state.phase4Mesh.distributedHealth)
            add("metaCognition" to state.phase5MetaCognition.metaCognitiveHealth)
            add("testing" to state.phase6Testing.validationHealth)
        }
        return phases.minByOrNull { it.second }!!
    }
    
    private fun fmt(value: Float) = String.format(java.util.Locale.ROOT, "%.2f", value)
    
    /** Overall health from the most recent [updateMetrics] call, or 0.5 before the first update. */
    fun getCurrentHealth(): Float = currentHealth
    /** Difference between the latest overall health and the one before it. */
    fun getHealthTrend(): Float = healthTrend
    /** Copy of the recorded health snapshots, oldest first, capped at 200. */
    fun getHealthHistory(): List<HealthSnapshot> = healthHistory.toList()
    /** Copy of the most recent alerts, oldest first, capped at [MAX_ALERTS]. */
    fun getCriticalAlerts(): List<HealthAlert> = criticalAlerts.toList()
    
    /** Builds a [HealthSummary] with the current health and trend, the last 10 alerts, the 24-hour average, a variance-based stability score and threshold-based recommendations. */
    fun generateHealthSummary(): HealthSummary {
        return HealthSummary(
            currentHealth = currentHealth,
            healthTrend = healthTrend,
            recentAlerts = criticalAlerts.takeLast(10),
            averageHealthLast24h = calculateAverageHealth(24),
            systemStability = calculateSystemStability(),
            recommendedActions = generateRecommendedActions()
        )
    }
    
    /** Limits for the alert list. */
    companion object {
        /** Maximum number of alerts kept; older ones are dropped first. */
        const val MAX_ALERTS = 50
    }
    
    private fun calculateAverageHealth(hours: Int): Float {
        val cutoffTime = System.currentTimeMillis() - (hours * 60 * 60 * 1000)
        val recentSnapshots = healthHistory.filter { it.timestamp >= cutoffTime }
        
        return if (recentSnapshots.isNotEmpty()) {
            recentSnapshots.map { it.overallHealth }.average().toFloat()
        } else currentHealth
    }
    
    private fun calculateSystemStability(): Float {
        if (healthHistory.size < 10) return 0.5f
        
        val recentHealth = healthHistory.takeLast(10).map { it.overallHealth }
        val variance = recentHealth.map { (it - recentHealth.average()) * (it - recentHealth.average()) }.average()
        
        // Lower variance indicates higher stability
        return Math.max(0.0f, Math.min(1.0f, 1.0f - variance.toFloat()))
    }
    
    private fun generateRecommendedActions(): List<String> {
        val actions = mutableListOf<String>()
        
        if (currentHealth < 0.7f) {
            actions.add("System health below optimal - consider comprehensive diagnostic")
        }
        
        if (healthTrend < -0.1f) {
            actions.add("Negative health trend detected - investigate recent changes")
        }
        
        // Alerts from the last minute that crossed an alert threshold (LOW alerts only warn of degradation)
        val recentCriticalAlerts = criticalAlerts.filter { 
            it.severity != AlertSeverity.LOW && System.currentTimeMillis() - it.timestamp < 60000
        }
        
        if (recentCriticalAlerts.isNotEmpty()) {
            actions.add("Address ${recentCriticalAlerts.size} recent critical alerts")
        }
        
        return actions
    }
}

/**
 * Health summary for reporting
 */
data class HealthSummary(
    val currentHealth: Float,
    val healthTrend: Float,
    val recentAlerts: List<SystemHealthMetrics.HealthAlert>,
    val averageHealthLast24h: Float,
    val systemStability: Float,
    val recommendedActions: List<String>
)

/**
 * Comprehensive cognitive health report
 */
data class CognitiveHealthReport(
    val timestamp: Long,
    val overallHealth: Float,
    val unificationIndex: Float,
    val consistencyScore: Float,
    val phaseHealthBreakdown: Map<String, Float>,
    val recommendations: List<String>,
    val tensorSignatureHealth: Map<String, Float>
)

/**
 * Cognitive consistency verification result
 */
data class ConsistencyReport(
    val timestamp: Long,
    val overallConsistency: Float,
    val tensorSignatureConsistency: Float,
    val interPhaseConsistency: Float,
    val dataIntegrity: Float,
    val behavioralConsistency: Float,
    val inconsistencies: List<ConsistencyIssue>,
    val recommendations: List<String>
)

/**
 * Individual consistency issue
 */
data class ConsistencyIssue(
    val component: String,
    val severity: IssueSeverity,
    val description: String,
    val affectedTensors: List<String>,
    val recommendedFix: String
)

/** Severity of a [ConsistencyIssue]. */
enum class IssueSeverity {
    LOW, MEDIUM, HIGH, CRITICAL
}

/**
 * Phase 6 tensor signature: [functions, tests, docs, synthesis].
 * Produced by [UnifiedCognitiveStateMonitor.measurePhase6Signature]; see there for how each
 * component is measured.
 */
data class Phase6TensorSignature(
    val functions: Float,  // Share of core cognitive functions that have run
    val tests: Float,      // Share of active tensors passing validation
    val docs: Float,       // KDoc coverage of the cognitive engine's public API
    val synthesis: Float   // Unification index of the latest unified state
) {
    /** As a cognitive tensor; [autonomy] fills the fifth (autonomy index) component. */
    fun toCognitiveTensor(autonomy: Float): CognitiveTensor {
        return CognitiveTensor(functions, tests, docs, synthesis, autonomy.coerceIn(0f, 1f))
    }
    
    /** True when all four components are within 0..1. */
    fun isValid(): Boolean {
        return functions >= 0.0f && functions <= 1.0f &&
               tests >= 0.0f && tests <= 1.0f &&
               docs >= 0.0f && docs <= 1.0f &&
               synthesis >= 0.0f && synthesis <= 1.0f
    }
}

/**
 * STI/LTI attention aggregates used by the unification layer.
 * Distinct from org.ninecog.cognitive.ecan.ECANStats, which reports combined
 * importance rather than separate STI/LTI totals.
 */
data class ECANStats(
    val totalSTI: Float,
    val totalLTI: Float,
    val averageSTI: Float,
    val averageLTI: Float,
    val attentionFocus: Float,
    val cyclesRun: Int
)

internal fun computeECANStats(hypergraph: Hypergraph, ecanKernel: ECANKernel): ECANStats {
    val atoms = hypergraph.getAllAtoms()
    val kernelStats = ecanKernel.getECANStats()
    val totalSTI = atoms.sumOf { it.attentionValue.sti.toDouble() }.toFloat()
    val totalLTI = atoms.sumOf { it.attentionValue.lti.toDouble() }.toFloat()
    return ECANStats(
        totalSTI = totalSTI,
        totalLTI = totalLTI,
        averageSTI = if (atoms.isEmpty()) 0.0f else totalSTI / atoms.size,
        averageLTI = if (atoms.isEmpty()) 0.0f else totalLTI / atoms.size,
        attentionFocus = kernelStats.highAttentionAtoms.toFloat(),
        cyclesRun = kernelStats.spreadingOperations
    )
}