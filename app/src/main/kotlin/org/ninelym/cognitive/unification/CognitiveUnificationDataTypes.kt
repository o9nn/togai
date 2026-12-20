package org.ninelym.cognitive.unification

import org.ninelym.cognitive.CognitiveTensor
import org.ninelym.cognitive.ecan.ECANKernel
import org.ninelym.cognitive.hypergraph.Hypergraph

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
    
    /** An alert raised by [updateMetrics] when a state value falls below a fixed threshold; [recommendedAction] is fixed advisory text. */
    data class HealthAlert(
        val timestamp: Long,
        val severity: AlertSeverity,
        val component: String,
        val message: String,
        val recommendedAction: String
    )
    
    /** Severity of a [HealthAlert]; [LOW] is defined but not raised by the current threshold checks. */
    enum class AlertSeverity {
        LOW, MEDIUM, HIGH, CRITICAL
    }
    
    /** Records a [HealthSnapshot] of [state] (keeping the last 200), sets the current health and trend (change since the previous update), and adds alerts for any values below their thresholds. */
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
    
    private fun checkForHealthAlerts(state: UnifiedCognitiveState) {
        // Critical health threshold
        if (state.overallHealth < 0.3f) {
            criticalAlerts.add(HealthAlert(
                timestamp = state.timestamp,
                severity = AlertSeverity.CRITICAL,
                component = "system",
                message = "Overall system health critically low: ${state.overallHealth}",
                recommendedAction = "Immediate system diagnostic and recovery procedures"
            ))
        }
        
        // Unification issues
        if (state.unificationIndex < 0.4f) {
            criticalAlerts.add(HealthAlert(
                timestamp = state.timestamp,
                severity = AlertSeverity.HIGH,
                component = "unification",
                message = "System unification severely degraded: ${state.unificationIndex}",
                recommendedAction = "Review inter-phase integration and communication protocols"
            ))
        }
        
        // Consistency problems
        if (state.consistencyScore < 0.5f) {
            criticalAlerts.add(HealthAlert(
                timestamp = state.timestamp,
                severity = AlertSeverity.HIGH,
                component = "consistency",
                message = "System consistency issues detected: ${state.consistencyScore}",
                recommendedAction = "Verify tensor signatures and cross-component data integrity"
            ))
        }
        
        // Meta-cognitive degradation
        if (state.phase5MetaCognition.selfAwareness < 0.3f) {
            criticalAlerts.add(HealthAlert(
                timestamp = state.timestamp,
                severity = AlertSeverity.MEDIUM,
                component = "metacognition",
                message = "Self-awareness critically low: ${state.phase5MetaCognition.selfAwareness}",
                recommendedAction = "Increase introspection frequency and meta-cognitive processing"
            ))
        }
        
        // Keep only recent alerts
        if (criticalAlerts.size > 50) {
            criticalAlerts.removeFirst()
        }
    }
    
    /** Overall health from the most recent [updateMetrics] call, or 0.5 before the first update. */
    fun getCurrentHealth(): Float = currentHealth
    /** Difference between the latest overall health and the one before it. */
    fun getHealthTrend(): Float = healthTrend
    /** Copy of the recorded health snapshots, oldest first, capped at 200. */
    fun getHealthHistory(): List<HealthSnapshot> = healthHistory.toList()
    /** Copy of the alerts raised so far, oldest first; once there are more than 50, only one is dropped per update. */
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
        
        val recentCriticalAlerts = criticalAlerts.filter { 
            System.currentTimeMillis() - it.timestamp < 60000 // Last minute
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
 * Distinct from org.ninelym.cognitive.ecan.ECANStats, which reports combined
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