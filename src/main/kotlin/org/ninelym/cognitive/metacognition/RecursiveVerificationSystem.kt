package org.ninelym.cognitive.metacognition

import org.ninelym.cognitive.hypergraph.Hypergraph
import org.ninelym.cognitive.hypergraph.Atom
import org.ninelym.cognitive.hypergraph.AttentionValue
import org.ninelym.cognitive.hypergraph.TruthValue
import org.ninelym.cognitive.CognitiveTensor
import org.ninelym.cognitive.verification.CognitiveVerificationSystem
import org.ninelym.cognitive.ecan.ECANKernel

/**
 * Recursive Verification System for Phase 5.3
 * 
 * Implements recursive self-verification loops that continuously validate
 * and improve the system's cognitive processes and meta-cognitive insights.
 *
 * Each pass runs four verification layers, combines them by confidence (each layer's confidence
 * grows with the amount of data it saw), runs the meta-verification rules that fire, and applies
 * feedback actions that act on the real subsystems (hypergraph repair, ECAN cycles, evolution,
 * introspection). Every action's impact is the measured change in [measureSystemHealth].
 */
class RecursiveVerificationSystem(
    private val hypergraph: Hypergraph,
    private val ecanKernel: ECANKernel,
    private val verificationSystem: CognitiveVerificationSystem,
    private val metaCognitiveSystem: MetaCognitivePathwaySystem,
    private val evolutionaryOptimizer: EvolutionaryOptimizer
) {
    
    private var verificationLevel = 0
    private val maxRecursionDepth = 5
    private val verificationHistory = mutableListOf<RecursiveVerificationResult>()
    private val feedbackLoops = mutableListOf<FeedbackLoop>()
    private val metaVerificationRules = mutableListOf<MetaVerificationRule>()
    /** Test hook called with each layer's name just before it runs; an exception it throws is handled like one from the layer. */
    internal var beforeLayer: ((String) -> Unit)? = null
    /** Remedy for each recommendation text produced by this system's layers. */
    private val recommendationRemedies = mutableMapOf<String, FeedbackRemedy>()
    
    init {
        initializeMetaVerificationRules()
    }
    
    /**
     * Perform recursive verification starting from level 0
     */
    fun performRecursiveVerification(): RecursiveVerificationResult {
        verificationLevel = 0
        return recursiveVerify(0)
    }
    
    /**
     * Recursive verification implementation
     */
    private fun recursiveVerify(depth: Int): RecursiveVerificationResult {
        val startTime = System.currentTimeMillis()
        
        if (depth >= maxRecursionDepth) {
            return RecursiveVerificationResult(
                depth = depth,
                verificationStatus = VerificationStatus.MAX_DEPTH_REACHED,
                systemHealth = 0.5f,
                insights = listOf("Maximum recursion depth reached"),
                feedbackActions = emptyList(),
                executionTime = System.currentTimeMillis() - startTime
            )
        }
        
        // A layer that throws is recorded as failed (health 0, confidence 0) and the pass ends in ERROR
        val failedLayers = mutableListOf<String>()
        fun runLayer(name: String, verify: () -> VerificationLayer): VerificationLayer = try {
            beforeLayer?.invoke(name)
            verify()
        } catch (e: Exception) {
            failedLayers.add(name)
            VerificationLayer(
                layerName = name,
                health = 0.0f,
                issues = listOf("$name threw ${e::class.java.simpleName}: ${e.message}"),
                recommendations = emptyList(),
                confidence = 0.0f
            )
        }
        
        // Level 0: Basic system verification
        val basicVerification = runLayer(BASIC_LAYER) { performBasicVerification() }
        
        // Level 1: Meta-cognitive verification
        val metaVerification = runLayer(META_LAYER) { performMetaCognitiveVerification() }
        
        // Level 2: Evolutionary verification
        val evolutionaryVerification = runLayer(EVOLUTIONARY_LAYER) { performEvolutionaryVerification() }
        
        // Level 3: Meta-meta verification (verify the verification process itself)
        val metaMetaVerification = runLayer(META_META_LAYER) { performMetaMetaVerification(depth) }
        
        // Analyze verification results
        val verificationAnalysis = analyzeVerificationResults(
            basicVerification,
            metaVerification,
            evolutionaryVerification,
            metaMetaVerification
        )
        
        // This pass observes the outcome of earlier feedback, closing those loops
        observeFeedbackLoops(verificationAnalysis.overallHealth)
        
        // Run the action of every meta-verification rule whose condition holds
        val ruleFindings = metaVerificationRules
            .filter { rule -> rule.condition(verificationAnalysis) }
            .map { rule -> "Rule ${rule.id}: ${rule.action(verificationAnalysis)}" }
        
        // Generate feedback actions
        val feedbackActions = generateFeedbackActions(verificationAnalysis)
        
        // Apply feedback if necessary
        val appliedFeedback = applyFeedback(feedbackActions)
        
        // Check if further recursion is needed (never after a layer error: it would fail again)
        val needsRecursion = failedLayers.isEmpty() && shouldRecurse(verificationAnalysis, appliedFeedback)
        
        val result = RecursiveVerificationResult(
            depth = depth,
            verificationStatus = when {
                failedLayers.isNotEmpty() -> VerificationStatus.ERROR
                needsRecursion -> VerificationStatus.NEEDS_RECURSION
                else -> VerificationStatus.COMPLETE
            },
            systemHealth = calculateOverallSystemHealth(verificationAnalysis),
            insights = extractVerificationInsights(verificationAnalysis) + ruleFindings,
            feedbackActions = appliedFeedback,
            executionTime = System.currentTimeMillis() - startTime,
            subVerifications = listOf(basicVerification, metaVerification, evolutionaryVerification, metaMetaVerification)
        )
        
        // Store result
        verificationHistory.add(result)
        
        // Recurse if needed
        if (needsRecursion && depth < maxRecursionDepth - 1) {
            val recursiveResult = recursiveVerify(depth + 1)
            return result.copy(
                nextLevel = recursiveResult,
                verificationStatus = recursiveResult.verificationStatus
            )
        }
        
        return result
    }
    
    /**
     * Perform basic system verification
     */
    private fun performBasicVerification(): VerificationLayer {
        val systemReport = verificationSystem.runSystemVerification(hypergraph, emptyList())
        val ecanReport = verificationSystem.verifyECANSystem(hypergraph, ecanKernel)
        
        val issues = systemReport.issues + ecanReport.issues
        val health = (systemReport.healthPercentage + (if (ecanReport.isHealthy) 1.0f else 0.5f)) / 2.0f
        
        return VerificationLayer(
            layerName = BASIC_LAYER,
            health = health,
            issues = issues,
            recommendations = generateBasicRecommendations(systemReport, ecanReport),
            // More atoms checked, more confidence in the verdict
            confidence = sampleConfidence(hypergraph.getStats().atomCount, halfAt = 10)
        )
    }
    
    /**
     * Perform meta-cognitive verification
     */
    private fun performMetaCognitiveVerification(): VerificationLayer {
        val introspectionResult = metaCognitiveSystem.performIntrospection()
        val metaInsights = metaCognitiveSystem.getMetaCognitiveInsights()
        
        val issues = mutableListOf<String>()
        
        // Verify introspection quality
        if (introspectionResult.insights.size < 3) {
            issues.add("Limited introspective insights - may indicate reduced self-awareness")
        }
        
        if (introspectionResult.processingEfficiency < 0.5f) {
            issues.add("Low processing efficiency detected through introspection")
        }
        
        if (metaInsights.systemSelfAwareness < 0.4f) {
            issues.add("Low system self-awareness level")
        }
        
        val health = (introspectionResult.hypergraphComplexity +
                     introspectionResult.attentionCoherence +
                     introspectionResult.processingEfficiency +
                     metaInsights.systemSelfAwareness) / 4.0f
        
        return VerificationLayer(
            layerName = META_LAYER,
            health = health,
            issues = issues,
            recommendations = generateMetaCognitiveRecommendations(introspectionResult, metaInsights),
            // Self-awareness and trends are judged from the introspection history
            confidence = sampleConfidence(metaInsights.totalIntrospections, halfAt = 3)
        )
    }
    
    /**
     * Perform evolutionary verification
     */
    private fun performEvolutionaryVerification(): VerificationLayer {
        val evolutionStats = evolutionaryOptimizer.getEvolutionStats()
        
        val issues = mutableListOf<String>()
        
        // Check evolutionary progress
        if (evolutionStats.fitnessImprovement < 0.01f && evolutionStats.totalGenerations > 5) {
            issues.add("Evolutionary optimization showing minimal improvement")
        }
        
        if (evolutionStats.convergenceRate < 0.05f) {
            issues.add("Low evolutionary convergence rate")
        }
        
        if (evolutionStats.totalOptimizationsApplied == 0) {
            issues.add("No evolutionary optimizations have been applied")
        }
        
        val health = Math.min(1.0f, evolutionStats.bestOverallFitness + evolutionStats.convergenceRate)
        
        return VerificationLayer(
            layerName = EVOLUTIONARY_LAYER,
            health = health,
            issues = issues,
            recommendations = generateEvolutionaryRecommendations(evolutionStats),
            // No generations means nothing to judge: confidence 0 keeps this layer out of overall health
            confidence = sampleConfidence(evolutionStats.totalGenerations, halfAt = 3)
        )
    }
    
    /**
     * Perform meta-meta verification (verify the verification process itself)
     */
    private fun performMetaMetaVerification(currentDepth: Int): VerificationLayer {
        val issues = mutableListOf<String>()
        
        // Verify verification history
        val recentVerifications = verificationHistory.takeLast(5)
        
        // Check for verification consistency
        val healthVariance = if (recentVerifications.size > 2) {
            calculateHealthVariance(recentVerifications.map { it.systemHealth })
        } else {
            0.0f
        }
        
        if (healthVariance > 0.2f) {
            issues.add("High variance in verification results - may indicate unstable verification")
        }
        
        // Check verification rule effectiveness
        val ruleEffectiveness = assessVerificationRuleEffectiveness()
        if (ruleEffectiveness < 0.6f) {
            issues.add("Low meta-verification rule effectiveness")
        }
        
        // Check for verification bias
        val verificationBias = detectVerificationBias()
        if (verificationBias > 0.3f) {
            issues.add("Potential verification bias detected")
        }
        
        // Check recursion depth appropriateness
        if (currentDepth == 0 && recentVerifications.any { it.depth > 2 }) {
            issues.add("Previous verifications required deep recursion - may indicate systematic issues")
        }
        
        val health = (ruleEffectiveness + (1.0f - verificationBias) + 
                     (if (healthVariance < 0.1f) 1.0f else 0.5f)) / 3.0f
        
        return VerificationLayer(
            layerName = META_META_LAYER,
            health = health,
            issues = issues,
            recommendations = generateMetaMetaRecommendations(ruleEffectiveness, verificationBias),
            // Judged from the recent verification history; none on the first pass
            confidence = sampleConfidence(recentVerifications.size, halfAt = 3)
        )
    }
    
    /**
     * Analyze all verification results
     */
    private fun analyzeVerificationResults(vararg layers: VerificationLayer): VerificationAnalysis {
        val totalConfidence = layers.sumOf { it.confidence.toDouble() }.toFloat()
        val overallHealth = if (totalConfidence > 0f) {
            layers.map { it.health * it.confidence }.sum() / totalConfidence
        } else {
            layers.map { it.health }.average().toFloat()
        }
        val allIssues = layers.flatMap { it.issues }
        val allRecommendations = layers.flatMap { it.recommendations }
        
        val criticalIssues = allIssues.filter { issue ->
            issue.contains("critical", ignoreCase = true) ||
            issue.contains("severe", ignoreCase = true) ||
            issue.contains("failure", ignoreCase = true)
        }
        
        val severity = when {
            criticalIssues.isNotEmpty() -> VerificationSeverity.CRITICAL
            allIssues.size > 10 -> VerificationSeverity.HIGH
            allIssues.size > 5 -> VerificationSeverity.MEDIUM
            allIssues.isNotEmpty() -> VerificationSeverity.LOW
            else -> VerificationSeverity.NONE
        }
        
        return VerificationAnalysis(
            overallHealth = overallHealth,
            severity = severity,
            layers = layers.toList(),
            allIssues = allIssues,
            allRecommendations = allRecommendations,
            confidence = layers.map { it.confidence }.average().toFloat()
        )
    }
    
    /**
     * Generate feedback actions based on verification analysis
     */
    private fun generateFeedbackActions(analysis: VerificationAnalysis): List<FeedbackAction> {
        val actions = mutableListOf<FeedbackAction>()
        
        // Generate actions based on severity
        when (analysis.severity) {
            VerificationSeverity.CRITICAL -> {
                actions.add(FeedbackAction(
                    type = FeedbackActionType.EMERGENCY_OPTIMIZATION,
                    description = "Critical issues detected - repairing the hypergraph and running an evolutionary generation",
                    priority = 1.0f
                ))
            }
            VerificationSeverity.HIGH -> {
                actions.add(FeedbackAction(
                    type = FeedbackActionType.IMMEDIATE_CORRECTION,
                    description = "High severity issues - repairing non-finite values and broken links",
                    priority = 0.8f
                ))
            }
            VerificationSeverity.MEDIUM -> {
                actions.add(FeedbackAction(
                    type = FeedbackActionType.GRADUAL_ADJUSTMENT,
                    description = "Medium severity issues - running an ECAN attention cycle",
                    priority = 0.6f
                ))
            }
            VerificationSeverity.LOW -> {
                actions.add(FeedbackAction(
                    type = FeedbackActionType.MONITORING,
                    description = "Low severity issues - running an extra introspection",
                    priority = 0.4f
                ))
            }
            VerificationSeverity.NONE -> {
                actions.add(FeedbackAction(
                    type = FeedbackActionType.MAINTENANCE,
                    description = "No issues detected - removing dangling links and compacting storage",
                    priority = 0.2f
                ))
            }
        }
        
        // Generate specific actions based on recommendations
        analysis.allRecommendations.forEach { recommendation ->
            actions.add(FeedbackAction(
                type = FeedbackActionType.SPECIFIC_IMPROVEMENT,
                description = recommendation,
                priority = 0.5f,
                remedy = recommendationRemedies[recommendation] ?: FeedbackRemedy.NONE
            ))
        }
        
        return actions.sortedByDescending { it.priority }
    }
    
    /**
     * Apply feedback actions to the system
     */
    private fun applyFeedback(actions: List<FeedbackAction>): List<AppliedFeedback> {
        val appliedFeedback = mutableListOf<AppliedFeedback>()
        
        actions.forEach { action ->
            val result = when (action.type) {
                FeedbackActionType.EMERGENCY_OPTIMIZATION -> runMeasured("Emergency optimization") {
                    "${repairHypergraph()}; ${runEvolution()}"
                }
                FeedbackActionType.IMMEDIATE_CORRECTION -> runMeasured(action.description) { repairHypergraph() }
                FeedbackActionType.GRADUAL_ADJUSTMENT -> runMeasured(action.description) { runAttentionCycle() }
                FeedbackActionType.MONITORING -> runMeasured(action.description) { runIntrospection() }
                FeedbackActionType.MAINTENANCE -> runMeasured("Routine maintenance") { performMaintenance() }
                FeedbackActionType.SPECIFIC_IMPROVEMENT -> applySpecificImprovement(action)
            }
            
            appliedFeedback.add(result)
            
            // Create feedback loop for continuous improvement
            createFeedbackLoop(action, result)
        }
        
        return appliedFeedback
    }
    
    /**
     * Determine if further recursion is needed
     */
    private fun shouldRecurse(analysis: VerificationAnalysis, appliedFeedback: List<AppliedFeedback>): Boolean {
        // Recurse if critical issues remain
        if (analysis.severity == VerificationSeverity.CRITICAL) {
            return true
        }
        
        // Recurse if significant changes were made
        val significantChanges = appliedFeedback.any { it.impact > 0.3f }
        if (significantChanges) {
            return true
        }
        
        // Recurse if system health is still low
        if (analysis.overallHealth < 0.6f) {
            return true
        }
        
        return false
    }
    
    /**
     * Initialize meta-verification rules
     */
    private fun initializeMetaVerificationRules() {
        metaVerificationRules.addAll(listOf(
            MetaVerificationRule(
                id = "consistency_check",
                description = "Report the most and least healthy layers when their health differs by more than 0.3",
                condition = { analysis -> analysis.layers.map { it.health }.let { healths ->
                    healths.isNotEmpty() && healths.maxOrNull()!! - healths.minOrNull()!! > 0.3f
                }},
                action = { analysis ->
                    val highest = analysis.layers.maxByOrNull { it.health }!!
                    val lowest = analysis.layers.minByOrNull { it.health }!!
                    "layers disagree: ${highest.layerName} at ${pct(highest.health)} vs ${lowest.layerName} at ${pct(lowest.health)}"
                }
            ),
            MetaVerificationRule(
                id = "confidence_validation",
                description = "Report which layers had too little data for a confident verdict",
                condition = { analysis -> analysis.confidence < 0.5f },
                action = { analysis ->
                    val weak = analysis.layers.filter { it.confidence < 0.5f }
                        .joinToString { "${it.layerName} (${pct(it.confidence)})" }
                    "mean confidence ${pct(analysis.confidence)}; low-confidence layers: $weak"
                }
            ),
            MetaVerificationRule(
                id = "bias_detection",
                description = "Report signs of verification bias in the recent history",
                condition = { _ -> detectVerificationBias() > 0.4f },
                action = { _ ->
                    val recent = verificationHistory.takeLast(10)
                    "bias score ${"%.2f".format(java.util.Locale.ROOT, detectVerificationBias())} over ${recent.size} passes " +
                        "(mean health ${pct(recent.map { it.systemHealth }.average().toFloat())}, " +
                        "mean ${"%.1f".format(java.util.Locale.ROOT, recent.map { it.feedbackActions.size }.average())} feedback actions)"
                }
            )
        ))
    }
    
    // Helper methods
    private fun generateBasicRecommendations(
        systemReport: org.ninelym.cognitive.verification.SystemVerificationReport,
        ecanReport: org.ninelym.cognitive.verification.ECANVerificationReport
    ): List<String> {
        val recommendations = mutableListOf<String>()
        
        if (systemReport.issues.isNotEmpty()) {
            recommendations.add(recommend("Address ${systemReport.issues.size} system-level issues", FeedbackRemedy.REPAIR_HYPERGRAPH))
        }
        
        if (!ecanReport.isHealthy) {
            recommendations.add(recommend("Optimize ECAN attention allocation system", FeedbackRemedy.RUN_ATTENTION_CYCLE))
        }
        
        return recommendations
    }
    
    private fun generateMetaCognitiveRecommendations(
        introspection: IntrospectionResult,
        insights: MetaCognitiveInsights
    ): List<String> {
        val recommendations = mutableListOf<String>()
        
        if (introspection.processingEfficiency < 0.6f) {
            recommendations.add(recommend("Improve processing efficiency through optimization", FeedbackRemedy.RUN_EVOLUTION))
        }
        
        if (insights.systemSelfAwareness < 0.5f) {
            recommendations.add(recommend("Enhance meta-cognitive capabilities", FeedbackRemedy.RUN_INTROSPECTION))
        }
        
        return recommendations
    }
    
    private fun generateEvolutionaryRecommendations(stats: EvolutionStats): List<String> {
        val recommendations = mutableListOf<String>()
        
        if (stats.convergenceRate < 0.1f) {
            recommendations.add(recommend("Run further evolutionary generations to improve convergence", FeedbackRemedy.RUN_EVOLUTION))
        }
        
        if (stats.totalOptimizationsApplied == 0) {
            recommendations.add(recommend("Increase evolutionary optimization frequency", FeedbackRemedy.RUN_EVOLUTION))
        }
        
        return recommendations
    }
    
    private fun generateMetaMetaRecommendations(
        ruleEffectiveness: Float,
        verificationBias: Float
    ): List<String> {
        val recommendations = mutableListOf<String>()
        
        if (ruleEffectiveness < 0.7f) {
            recommendations.add(recommend("Update meta-verification rules for better effectiveness", FeedbackRemedy.NONE))
        }
        
        if (verificationBias > 0.2f) {
            recommendations.add(recommend("Implement bias correction mechanisms", FeedbackRemedy.NONE))
        }
        
        return recommendations
    }
    
    private fun calculateHealthVariance(healths: List<Float>): Float {
        if (healths.size < 2) return 0.0f
        
        val mean = healths.average().toFloat()
        return healths.map { (it - mean) * (it - mean) }.average().toFloat()
    }
    
    private fun assessVerificationRuleEffectiveness(): Float {
        val totalRules = metaVerificationRules.size
        if (totalRules == 0) return 0.0f
        
        // Evaluate how well verification rules are performing
        val recentVerifications = verificationHistory.takeLast(5)
        var effectiveRules = 0
        
        metaVerificationRules.forEach { rule ->
            val applicableVerifications = recentVerifications.filter { verification ->
                // Check if rule condition would have been met
                val analysis = VerificationAnalysis(
                    overallHealth = verification.systemHealth,
                    severity = if (verification.systemHealth < 0.5f) VerificationSeverity.HIGH else VerificationSeverity.LOW,
                    layers = verification.subVerifications,
                    allIssues = verification.subVerifications.flatMap { it.issues },
                    allRecommendations = verification.subVerifications.flatMap { it.recommendations },
                    confidence = verification.subVerifications.map { it.confidence }.average().toFloat()
                )
                rule.condition(analysis)
            }
            
            if (applicableVerifications.isNotEmpty()) {
                // Rule was applicable - check if it led to improvements
                val improvementRate = applicableVerifications.count { it.systemHealth > 0.7f }.toFloat() / applicableVerifications.size
                if (improvementRate > 0.5f) effectiveRules++
            }
        }
        
        return effectiveRules.toFloat() / totalRules
    }
    
    private fun detectVerificationBias(): Float {
        if (verificationHistory.size < 3) return 0.0f
        
        val recentVerifications = verificationHistory.takeLast(10)
        var biasIndicators = 0f
        var totalChecks = 0f
        
        // Check for consistently optimistic bias
        val healthScores = recentVerifications.map { it.systemHealth }
        val avgHealth = healthScores.average().toFloat()
        val actualIssueCount = recentVerifications.map { it.feedbackActions.size }.average()
        
        totalChecks++
        if (avgHealth > 0.8f && actualIssueCount > 3) {
            biasIndicators++ // Optimistic bias - high health despite many issues
        }
        
        // Check for consistently pessimistic bias
        totalChecks++
        if (avgHealth < 0.5f && actualIssueCount < 2) {
            biasIndicators++ // Pessimistic bias - low health despite few issues
        }
        
        // Check for verification consistency across layers
        val layerHealthVariances = recentVerifications.map { verification ->
            val layerHealths = verification.subVerifications.map { it.health }
            if (layerHealths.isNotEmpty()) {
                val mean = layerHealths.average().toFloat()
                layerHealths.map { (it - mean) * (it - mean) }.average().toFloat()
            } else 0.0f
        }
        
        val avgVariance = layerHealthVariances.average().toFloat()
        totalChecks++
        if (avgVariance > 0.3f) {
            biasIndicators++ // High variance indicates inconsistent verification
        }
        
        // Check for temporal bias (getting consistently better/worse)
        if (recentVerifications.size >= 5) {
            val first2 = recentVerifications.take(2).map { it.systemHealth }.average()
            val last2 = recentVerifications.takeLast(2).map { it.systemHealth }.average()
            val trend = (last2 - first2) / first2
            
            totalChecks++
            if (Math.abs(trend) > 0.5) {
                biasIndicators++ // Strong trend indicates potential bias
            }
        }
        
        return if (totalChecks > 0) biasIndicators / totalChecks else 0.0f
    }
    
    private fun calculateOverallSystemHealth(analysis: VerificationAnalysis): Float {
        return analysis.overallHealth
    }
    
    private fun extractVerificationInsights(analysis: VerificationAnalysis): List<String> {
        val insights = mutableListOf<String>()
        
        insights.add("System health: ${(analysis.overallHealth * 100).toInt()}%")
        insights.add("Verification confidence: ${(analysis.confidence * 100).toInt()}%")
        insights.add("Issue severity: ${analysis.severity}")
        
        if (analysis.allIssues.isNotEmpty()) {
            insights.add("${analysis.allIssues.size} issues identified across verification layers")
        }
        
        return insights
    }
    
    private fun recommend(text: String, remedy: FeedbackRemedy): String {
        recommendationRemedies[text] = remedy
        return text
    }
    
    /** n / (n + halfAt): 0 with no data, 0.5 at [halfAt] samples, approaching 1 as data accumulates. */
    private fun sampleConfidence(samples: Int, halfAt: Int): Float =
        if (samples <= 0) 0.0f else samples.toFloat() / (samples + halfAt)
    
    private fun pct(value: Float) = "${(value * 100).toInt()}%"
    
    /**
     * Side-effect-free health probe used to measure feedback impact: the mean of link integrity
     * (1 - broken links / links), tensor validity (share of atoms whose tensor is valid; 0 for an
     * empty hypergraph) and attention coherence ([MetaCognitivePathwaySystem.attentionCoherence]).
     */
    internal fun measureSystemHealth(): Float {
        val atoms = hypergraph.getAllAtoms()
        val links = hypergraph.getStats().linkCount
        val broken = (hypergraph.findDanglingLinks() + hypergraph.findSelfReferentialLinks()).toSet().size
        val linkIntegrity = if (links == 0) 1.0f else 1.0f - broken.toFloat() / links
        val tensorValidity = if (atoms.isEmpty()) 0.0f else atoms.count { it.tensor.isValid() }.toFloat() / atoms.size
        val coherence = MetaCognitivePathwaySystem.attentionCoherence(atoms.map { it.attentionValue.sti })
        return (linkIntegrity + tensorValidity + coherence) / 3.0f
    }
    
    /**
     * Runs [work] between two [measureSystemHealth] readings. Impact is the change in health;
     * the action is successful when it ran without throwing and health did not fall.
     */
    private fun runMeasured(action: String, work: () -> String): AppliedFeedback {
        val before = measureSystemHealth()
        val outcome = runCatching(work)
        val after = measureSystemHealth()
        val impact = after - before
        return outcome.fold(
            onSuccess = { detail ->
                AppliedFeedback(
                    action = action,
                    successful = impact >= 0f,
                    impact = impact,
                    description = "$detail; health ${pct(before)} -> ${pct(after)}"
                )
            },
            onFailure = { e ->
                AppliedFeedback(
                    action = action,
                    successful = false,
                    impact = impact,
                    description = "Failed with ${e::class.java.simpleName}: ${e.message}"
                )
            }
        )
    }
    
    /** Replaces non-finite attention and truth values with the defaults, then repairs broken links. */
    private fun repairHypergraph(): String {
        var repairedAtoms = 0
        hypergraph.getAllAtoms().forEach { atom ->
            val av = atom.attentionValue
            val tv = atom.truthValue
            val fixedAv = AttentionValue(
                sti = if (av.sti.isFinite()) av.sti else AttentionValue.DEFAULT.sti,
                lti = if (av.lti.isFinite()) av.lti else AttentionValue.DEFAULT.lti
            )
            val fixedTv = TruthValue(
                strength = if (tv.strength.isFinite()) tv.strength else TruthValue.DEFAULT.strength,
                confidence = if (tv.confidence.isFinite()) tv.confidence else TruthValue.DEFAULT.confidence
            )
            if (fixedAv != av || fixedTv != tv) {
                hypergraph.updateAtom(atom.copy(attentionValue = fixedAv, truthValue = fixedTv))
                repairedAtoms++
            }
        }
        val dangling = hypergraph.removeDanglingLinks()
        val selfReferential = hypergraph.repairSelfReferentialLinks()
        return "Repaired $repairedAtoms atoms with non-finite values, removed $dangling dangling links, " +
            "repaired $selfReferential self-referential links"
    }
    
    private fun runAttentionCycle(): String {
        val cycle = ecanKernel.runAttentionCycle()
        return "Ran an ECAN attention cycle: ${cycle.focusAtoms.size} focus atoms, " +
            "${cycle.spreadingOperations} spreading operations"
    }
    
    private fun runEvolution(): String {
        val evolution = evolutionaryOptimizer.evolveSystem()
        return "Ran evolutionary generation ${evolution.generation}: kept ${evolution.appliedOptimizations.size} optimizations" +
            evolution.appliedOptimizations.joinToString(prefix = if (evolution.appliedOptimizations.isEmpty()) "" else " (", postfix = if (evolution.appliedOptimizations.isEmpty()) "" else ")") { it.type.name }
    }
    
    private fun runIntrospection(): String {
        val introspection = metaCognitiveSystem.performIntrospection()
        return "Ran an introspection: ${introspection.ruleCount} rules, attention coherence ${pct(introspection.attentionCoherence)}"
    }
    
    private fun performMaintenance(): String {
        val dangling = hypergraph.removeDanglingLinks()
        hypergraph.compactStorage()
        return "Removed $dangling dangling links and compacted hypergraph storage"
    }
    
    private fun applySpecificImprovement(action: FeedbackAction): AppliedFeedback {
        val work: (() -> String)? = when (action.remedy) {
            FeedbackRemedy.REPAIR_HYPERGRAPH -> ::repairHypergraph
            FeedbackRemedy.RUN_ATTENTION_CYCLE -> ::runAttentionCycle
            FeedbackRemedy.RUN_EVOLUTION -> ::runEvolution
            FeedbackRemedy.RUN_INTROSPECTION -> ::runIntrospection
            FeedbackRemedy.NONE -> null
        }
        return work?.let { runMeasured(action.description, it) } ?: AppliedFeedback(
            action = action.description,
            successful = false,
            impact = 0.0f,
            description = "No automated remedy for this recommendation; nothing was changed"
        )
    }
    
    private fun createFeedbackLoop(action: FeedbackAction, result: AppliedFeedback) {
        feedbackLoops.add(FeedbackLoop(
            action = action,
            result = result,
            timestamp = System.currentTimeMillis(),
            monitored = true
        ))
    }
    
    /** Records [health] as the follow-up reading of every loop still awaiting one and stops monitoring it. */
    private fun observeFeedbackLoops(health: Float) {
        feedbackLoops.filter { it.monitored }.forEach { loop ->
            loop.followUpHealth = health
            loop.monitored = false
        }
    }
    
    /** Copy of all feedback loops created so far, oldest first. */
    fun getFeedbackLoops(): List<FeedbackLoop> = feedbackLoops.toList()
    
    /**
     * Get recursive verification statistics
     */
    fun getRecursiveVerificationStats(): RecursiveVerificationStats {
        val totalVerifications = verificationHistory.size
        val averageDepth = if (verificationHistory.isEmpty()) 0f else verificationHistory.map { it.depth }.average().toFloat()
        val successRate = if (totalVerifications == 0) 0f else verificationHistory.count { 
            it.verificationStatus == VerificationStatus.COMPLETE 
        }.toFloat() / totalVerifications
        
        return RecursiveVerificationStats(
            totalVerifications = totalVerifications,
            averageRecursionDepth = averageDepth,
            verificationSuccessRate = successRate,
            activeFeedbackLoops = feedbackLoops.count { it.monitored },
            totalFeedbackActions = feedbackLoops.size,
            averageSystemHealth = if (verificationHistory.isEmpty()) 0f
                else verificationHistory.map { it.systemHealth }.average().toFloat()
        )
    }
    
    private companion object {
        const val BASIC_LAYER = "Basic System Verification"
        const val META_LAYER = "Meta-Cognitive Verification"
        const val EVOLUTIONARY_LAYER = "Evolutionary Verification"
        const val META_META_LAYER = "Meta-Meta Verification"
    }
}

// Data classes for recursive verification
/** Result of one verification pass at [depth], with its four layer results and applied feedback; [nextLevel] holds the deeper pass when recursion ran, whose status then replaces this one's. */
data class RecursiveVerificationResult(
    val depth: Int,
    val verificationStatus: VerificationStatus,
    val systemHealth: Float,
    val insights: List<String>,
    val feedbackActions: List<AppliedFeedback>,
    val executionTime: Long,
    val subVerifications: List<VerificationLayer> = emptyList(),
    val nextLevel: RecursiveVerificationResult? = null
)

/** Outcome of one verification layer (basic, meta-cognitive, evolutionary or meta-meta): a health score, issues, recommendations and a confidence n / (n + k) in the amount of data the layer saw (atoms checked, introspections, generations or earlier passes); 0 when it saw none or threw. */
data class VerificationLayer(
    val layerName: String,
    val health: Float,
    val issues: List<String>,
    val recommendations: List<String>,
    val confidence: Float
)

/** Combined view of all layers in a pass: confidence-weighted mean health, a severity derived from issue keywords and counts, and the merged issues and recommendations. */
data class VerificationAnalysis(
    val overallHealth: Float,
    val severity: VerificationSeverity,
    val layers: List<VerificationLayer>,
    val allIssues: List<String>,
    val allRecommendations: List<String>,
    val confidence: Float
)

/** A feedback step generated from a [VerificationAnalysis], either one per severity level or one per recommendation; [remedy] is what a [FeedbackActionType.SPECIFIC_IMPROVEMENT] runs. */
data class FeedbackAction(
    val type: FeedbackActionType,
    val description: String,
    val priority: Float,
    val remedy: FeedbackRemedy = FeedbackRemedy.NONE
)

/** Recorded outcome of a [FeedbackAction]: [impact] is the measured change in system health (link integrity, tensor validity and attention coherence) across the action, and [successful] means it ran without throwing and health did not fall. Recommendations with no automated remedy report false with zero impact. */
data class AppliedFeedback(
    val action: String,
    val successful: Boolean,
    val impact: Float,
    val description: String
)

/** Pairs an applied [FeedbackAction] with its result and timestamp; [monitored] stays true until a later verification pass observes the system health after the action, which it stores in [followUpHealth]. */
data class FeedbackLoop(
    val action: FeedbackAction,
    val result: AppliedFeedback,
    val timestamp: Long,
    var monitored: Boolean,
    var followUpHealth: Float? = null
)

/** A named predicate over a [VerificationAnalysis]; whenever [condition] holds during a pass, [action] runs and its finding is added to that pass's insights. Conditions are also replayed over history to score rule effectiveness. */
data class MetaVerificationRule(
    val id: String,
    val description: String,
    val condition: (VerificationAnalysis) -> Boolean,
    val action: (VerificationAnalysis) -> String
)

/** Aggregate statistics over the verification history; [verificationSuccessRate] is the share of passes with status [VerificationStatus.COMPLETE]. */
data class RecursiveVerificationStats(
    val totalVerifications: Int,
    val averageRecursionDepth: Float,
    val verificationSuccessRate: Float,
    val activeFeedbackLoops: Int,
    val totalFeedbackActions: Int,
    val averageSystemHealth: Float
)

/** Status of a verification pass; [ERROR] is set when a verification layer throws (that pass does not recurse). */
enum class VerificationStatus {
    COMPLETE, NEEDS_RECURSION, MAX_DEPTH_REACHED, ERROR
}

/** Severity of a [VerificationAnalysis]: CRITICAL if any issue mentions critical, severe or failure, otherwise by issue count (more than 10, more than 5, any, none). */
enum class VerificationSeverity {
    NONE, LOW, MEDIUM, HIGH, CRITICAL
}

/**
 * Kind of [FeedbackAction]; the first five map to severity levels and [SPECIFIC_IMPROVEMENT] is created for each recommendation.
 * What each runs: EMERGENCY_OPTIMIZATION repairs the hypergraph and runs one [EvolutionaryOptimizer.evolveSystem] generation;
 * IMMEDIATE_CORRECTION repairs non-finite atom values and broken links; GRADUAL_ADJUSTMENT runs one ECAN attention cycle;
 * MONITORING runs an extra introspection; MAINTENANCE removes dangling links and compacts storage; SPECIFIC_IMPROVEMENT runs its [FeedbackRemedy].
 */
enum class FeedbackActionType {
    EMERGENCY_OPTIMIZATION,
    IMMEDIATE_CORRECTION,
    GRADUAL_ADJUSTMENT,
    MONITORING,
    MAINTENANCE,
    SPECIFIC_IMPROVEMENT
}

/** The real operation a [FeedbackActionType.SPECIFIC_IMPROVEMENT] runs for its recommendation; [NONE] when no automated remedy exists. */
enum class FeedbackRemedy {
    REPAIR_HYPERGRAPH,
    RUN_ATTENTION_CYCLE,
    RUN_EVOLUTION,
    RUN_INTROSPECTION,
    NONE
}