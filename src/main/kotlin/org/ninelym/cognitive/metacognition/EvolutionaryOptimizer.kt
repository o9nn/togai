package org.ninelym.cognitive.metacognition

import org.ninelym.cognitive.hypergraph.Hypergraph
import org.ninelym.cognitive.hypergraph.Atom
import org.ninelym.cognitive.hypergraph.AtomType
import org.ninelym.cognitive.CognitiveTensor
import org.ninelym.cognitive.ecan.ECANKernel
import kotlin.random.Random

/**
 * Evolutionary Optimizer for Phase 5.2: Adaptive Optimization
 * 
 * Runs a genetic algorithm over candidate parameter sets for two things the optimizer can really
 * change: how short-term importance (STI) is redistributed across the hypergraph's atoms, and the
 * confidence threshold below which the [MetaCognitivePathwaySystem] rule base is pruned.
 *
 * Fitness is computed by simulating each candidate on a snapshot of the measured state (atom
 * attention values, links and the stored rule base) and scoring the change in attention coherence
 * and rule-base quality. The best candidate of each generation is then applied to the live system;
 * each area's metric is measured before and after, and a change that did not improve its metric is
 * undone. Link repairs (dangling and self-referential links) are applied whenever any are found.
 */
class EvolutionaryOptimizer(
    private val hypergraph: Hypergraph,
    // Kept for API compatibility; attention is read and written through the hypergraph directly.
    @Suppress("unused") private val ecanKernel: ECANKernel,
    private val metaCognitiveSystem: MetaCognitivePathwaySystem
) {
    
    private val populationSize = 50
    private val mutationRate = 0.1f
    private val crossoverRate = 0.7f
    private val elitismRate = 0.2f
    
    private var generation = 0
    private val evolutionHistory = mutableListOf<EvolutionGeneration>()
    
    /**
     * Run one complete evolutionary optimization cycle: refresh the rule base with an introspection,
     * snapshot the state, evolve and score the population, and apply the best individual.
     */
    fun evolveSystem(): EvolutionResult {
        generation++
        val startTime = System.currentTimeMillis()
        
        // One introspection per generation keeps the rule base current
        metaCognitiveSystem.performIntrospection()
        val snapshot = takeSnapshot()
        
        // Initialize population if first generation
        val population = evolutionHistory.lastOrNull()?.let { evolvePopulation(it.population, snapshot) }
            ?: initializePopulation()
        
        // Evaluate fitness for all individuals
        val fitnessScores = population.associateWith { evaluateFitness(it, snapshot) }
        
        // Select best individuals
        val elite = selectElite(fitnessScores)
        
        // Apply the best individual's optimizations and measure their effect
        val appliedOptimizations = applyOptimizations(elite.first(), snapshot)
        
        val executionTime = System.currentTimeMillis() - startTime
        
        val result = EvolutionResult(
            generation = generation,
            populationSize = population.size,
            bestFitness = fitnessScores.values.maxOrNull() ?: 0.0f,
            averageFitness = fitnessScores.values.average().toFloat(),
            appliedOptimizations = appliedOptimizations,
            executionTime = executionTime
        )
        
        // Record generation
        evolutionHistory.add(
            EvolutionGeneration(
                generation = generation,
                population = population,
                fitnessScores = fitnessScores,
                bestIndividual = elite.first(),
                result = result
            )
        )
        
        return result
    }
    
    /**
     * Initialize the first population of cognitive optimization candidates
     */
    private fun initializePopulation(): List<OptimizationIndividual> {
        return List(populationSize) {
            OptimizationIndividual(
                id = "gen${generation}_ind${it}",
                attentionOptimization = generateRandomAttentionOptimization(),
                ruleOptimization = generateRandomRuleOptimization()
            )
        }
    }
    
    /**
     * Evolve the population through selection, crossover, and mutation
     */
    private fun evolvePopulation(
        currentPopulation: List<OptimizationIndividual>,
        snapshot: StateSnapshot
    ): List<OptimizationIndividual> {
        val newPopulation = mutableListOf<OptimizationIndividual>()
        
        // Evaluate current population fitness against the current state
        val fitnessScores = currentPopulation.associateWith { evaluateFitness(it, snapshot) }
        
        // Select elite individuals (best performers)
        newPopulation.addAll(selectElite(fitnessScores))
        
        // Generate offspring through crossover and mutation
        while (newPopulation.size < populationSize) {
            val parent1 = tournamentSelection(fitnessScores)
            val parent2 = tournamentSelection(fitnessScores)
            
            val offspring = if (Random.nextFloat() < crossoverRate) {
                crossover(parent1, parent2)
            } else {
                listOf(parent1.copy(id = "gen${generation}_offspring${newPopulation.size}"))
            }
            
            offspring.forEach { child ->
                val mutatedChild = if (Random.nextFloat() < mutationRate) {
                    mutate(child)
                } else {
                    child
                }
                newPopulation.add(mutatedChild)
            }
        }
        
        return newPopulation.take(populationSize)
    }
    
    /**
     * Fitness of an individual: the simulated change in the system metrics if its parameters were
     * applied to [snapshot], combined by [calculateFitnessScore]. Nothing is changed here.
     */
    private fun evaluateFitness(individual: OptimizationIndividual, snapshot: StateSnapshot): Float {
        val baseline = snapshot.metrics
        val redistributed = redistributeAttention(snapshot.atoms, snapshot.neighbours, individual.attentionOptimization)
        val estimated = SystemMetrics(
            attentionCoherence = redistributed?.let { MetaCognitivePathwaySystem.attentionCoherence(it.values.toList()) }
                ?: baseline.attentionCoherence,
            ruleQuality = ruleQuality(snapshot.rules, individual.ruleOptimization.pruningThreshold, snapshot.totalRuleUsage)
        )
        return calculateFitnessScore(baseline, estimated)
    }
    
    /**
     * Equal-weight sum of the absolute changes in attention coherence (0..1) and rule quality (-1..1),
     * clamped at zero: 0 means the candidate does no better than leaving the system unchanged.
     */
    private fun calculateFitnessScore(baseline: SystemMetrics, optimized: SystemMetrics): Float {
        val attentionImprovement = optimized.attentionCoherence - baseline.attentionCoherence
        val ruleImprovement = optimized.ruleQuality - baseline.ruleQuality
        return Math.max(0.0f, attentionImprovement * 0.5f + ruleImprovement * 0.5f)
    }
    
    /**
     * Tournament selection for parent selection
     */
    private fun tournamentSelection(fitnessScores: Map<OptimizationIndividual, Float>): OptimizationIndividual {
        val tournamentSize = 3
        val tournament = fitnessScores.keys.shuffled().take(tournamentSize)
        return tournament.maxByOrNull { fitnessScores[it] ?: 0.0f } ?: tournament.first()
    }
    
    /**
     * Crossover operation to create offspring
     */
    private fun crossover(parent1: OptimizationIndividual, parent2: OptimizationIndividual): List<OptimizationIndividual> {
        val child1 = OptimizationIndividual(
            id = "gen${generation}_cross${Random.nextInt(1000)}",
            attentionOptimization = crossoverAttentionOptimization(parent1.attentionOptimization, parent2.attentionOptimization),
            ruleOptimization = if (Random.nextBoolean()) parent1.ruleOptimization else parent2.ruleOptimization
        )
        
        val child2 = OptimizationIndividual(
            id = "gen${generation}_cross${Random.nextInt(1000)}",
            attentionOptimization = crossoverAttentionOptimization(parent2.attentionOptimization, parent1.attentionOptimization),
            ruleOptimization = if (Random.nextBoolean()) parent2.ruleOptimization else parent1.ruleOptimization
        )
        
        return listOf(child1, child2)
    }
    
    /**
     * Mutation operation to introduce variation
     */
    private fun mutate(individual: OptimizationIndividual): OptimizationIndividual {
        return individual.copy(
            id = "gen${generation}_mut${Random.nextInt(1000)}",
            attentionOptimization = mutateAttentionOptimization(individual.attentionOptimization),
            ruleOptimization = mutateRuleOptimization(individual.ruleOptimization)
        )
    }
    
    /**
     * Apply [best]'s optimizations to the live system, measuring each area's metric before and after.
     * Only changes that improved their metric are kept and reported; the rest are undone.
     */
    private fun applyOptimizations(best: OptimizationIndividual, snapshot: StateSnapshot): List<AppliedOptimization> {
        val results = listOf(
            OptimizationType.ATTENTION to applyAttentionOptimization(best.attentionOptimization, snapshot),
            OptimizationType.RULES to applyRuleOptimization(best.ruleOptimization),
            OptimizationType.STRUCTURE to applyStructureRepair()
        )
        return results.filter { it.second.successful }.map { (type, result) ->
            AppliedOptimization(type = type, description = result.description, improvement = result.improvement)
        }
    }
    
    // Generation methods for random optimizations
    private fun generateRandomAttentionOptimization(): AttentionOptimization {
        return AttentionOptimization(
            focusThreshold = Random.nextFloat() * 0.5f + 0.25f,
            spreadingDecay = Random.nextFloat() * 0.3f + 0.1f,
            allocationStrategy = AttentionAllocationStrategy.values().random(),
            consolidationFactor = Random.nextFloat() * 0.4f + 0.1f
        )
    }
    
    private fun generateRandomRuleOptimization(): RuleOptimization {
        return RuleOptimization(pruningThreshold = Random.nextFloat() * MAX_PRUNING_THRESHOLD)
    }
    
    // Crossover methods
    private fun crossoverAttentionOptimization(parent1: AttentionOptimization, parent2: AttentionOptimization): AttentionOptimization {
        return AttentionOptimization(
            focusThreshold = (parent1.focusThreshold + parent2.focusThreshold) / 2.0f,
            spreadingDecay = if (Random.nextBoolean()) parent1.spreadingDecay else parent2.spreadingDecay,
            allocationStrategy = if (Random.nextBoolean()) parent1.allocationStrategy else parent2.allocationStrategy,
            consolidationFactor = (parent1.consolidationFactor + parent2.consolidationFactor) / 2.0f
        )
    }
    
    // Mutation methods (results are kept inside each parameter's valid range)
    private fun mutateAttentionOptimization(optimization: AttentionOptimization): AttentionOptimization {
        return optimization.copy(
            focusThreshold = (optimization.focusThreshold + (Random.nextFloat() - 0.5f) * 0.1f).coerceIn(0f, 1f),
            spreadingDecay = (optimization.spreadingDecay + (Random.nextFloat() - 0.5f) * 0.05f).coerceIn(0f, 1f),
            consolidationFactor = (optimization.consolidationFactor + (Random.nextFloat() - 0.5f) * 0.1f).coerceIn(0f, 1f)
        )
    }
    
    private fun mutateRuleOptimization(optimization: RuleOptimization): RuleOptimization {
        return optimization.copy(
            pruningThreshold = (optimization.pruningThreshold + (Random.nextFloat() - 0.5f) * 0.05f)
                .coerceIn(0f, MAX_PRUNING_THRESHOLD)
        )
    }
    
    // Helper methods
    private fun selectElite(fitnessScores: Map<OptimizationIndividual, Float>): List<OptimizationIndividual> {
        val eliteCount = (populationSize * elitismRate).toInt()
        return fitnessScores.toList().sortedByDescending { it.second }.take(eliteCount).map { it.first }
    }
    
    /** The measured state every candidate in a generation is scored against. */
    private class StateSnapshot(
        val atoms: List<Atom>,
        val neighbours: Map<String, List<String>>,
        val rules: List<CognitiveRule>,
        val totalRuleUsage: Int,
        val metrics: SystemMetrics
    )
    
    private fun takeSnapshot(): StateSnapshot {
        val atoms = hypergraph.getAllAtoms()
        val neighbours = atoms.associate { atom -> atom.id to hypergraph.getConnectedAtoms(atom.id).map { it.id } }
        val rules = metaCognitiveSystem.getCognitiveRules()
        val totalUsage = rules.sumOf { it.usage }
        return StateSnapshot(
            atoms = atoms,
            neighbours = neighbours,
            rules = rules,
            totalRuleUsage = totalUsage,
            metrics = SystemMetrics(
                attentionCoherence = MetaCognitivePathwaySystem.attentionCoherence(atoms.map { it.attentionValue.sti }),
                ruleQuality = ruleQuality(rules, 0.0f, totalUsage)
            )
        )
    }
    
    /**
     * New STI per atom id after applying [optimization] to [atoms], or null when the STI values are not
     * all finite (nothing sensible can be redistributed). The total STI is conserved: the step only
     * moves importance between atoms.
     *
     * 1. Each atom's STI moves [AttentionOptimization.consolidationFactor] of the way toward a target set
     *    by the [AttentionAllocationStrategy]: the mean STI (UNIFORM), the atom's own LTI (PRIORITY_BASED),
     *    the mean STI of the atom and its linked neighbours (CLUSTER_FOCUSED), or, for atoms outside the
     *    focus, the mean STI while focus atoms keep theirs (ADAPTIVE).
     * 2. Atoms outside the focus (STI below [AttentionOptimization.focusThreshold] times the largest STI)
     *    give up [AttentionOptimization.spreadingDecay] of their STI, which is shared among focus atoms in
     *    proportion to their STI.
     * 3. All values are rescaled so their sum equals the original total.
     */
    private fun redistributeAttention(
        atoms: List<Atom>,
        neighbours: Map<String, List<String>>,
        optimization: AttentionOptimization
    ): Map<String, Float>? {
        if (atoms.isEmpty()) return emptyMap()
        if (atoms.any { !it.attentionValue.sti.isFinite() || !it.attentionValue.lti.isFinite() }) return null
        
        val sti = atoms.associate { it.id to it.attentionValue.sti.coerceAtLeast(0f) }
        val total = sti.values.sum()
        val mean = total / sti.size
        val focusCut = optimization.focusThreshold.coerceIn(0f, 1f) * (sti.values.maxOrNull() ?: 0f)
        val consolidation = optimization.consolidationFactor.coerceIn(0f, 1f)
        val decay = optimization.spreadingDecay.coerceIn(0f, 1f)
        fun inFocus(id: String) = (sti[id] ?: 0f) >= focusCut
        
        val consolidated = atoms.associate { atom ->
            val current = sti.getValue(atom.id)
            val target = when (optimization.allocationStrategy) {
                AttentionAllocationStrategy.UNIFORM -> mean
                AttentionAllocationStrategy.PRIORITY_BASED -> atom.attentionValue.lti.coerceAtLeast(0f)
                AttentionAllocationStrategy.CLUSTER_FOCUSED -> {
                    val group = listOf(atom.id) + neighbours[atom.id].orEmpty()
                    group.map { sti[it] ?: 0f }.average().toFloat()
                }
                AttentionAllocationStrategy.ADAPTIVE -> if (inFocus(atom.id)) current else mean
            }
            atom.id to current + consolidation * (target - current)
        }.toMutableMap()
        
        val focusIds = consolidated.keys.filter { inFocus(it) }
        val outsideIds = consolidated.keys.filterNot { inFocus(it) }
        if (focusIds.isNotEmpty() && outsideIds.isNotEmpty() && decay > 0f) {
            var pool = 0f
            outsideIds.forEach { id ->
                val released = consolidated.getValue(id) * decay
                consolidated[id] = consolidated.getValue(id) - released
                pool += released
            }
            val focusTotal = focusIds.sumOf { consolidated.getValue(it).toDouble() }.toFloat()
            focusIds.forEach { id ->
                val share = if (focusTotal > 0f) consolidated.getValue(id) / focusTotal else 1f / focusIds.size
                consolidated[id] = consolidated.getValue(id) + pool * share
            }
        }
        
        val newTotal = consolidated.values.sum()
        if (newTotal > 0f && total > 0f) {
            val scale = total / newTotal
            consolidated.keys.forEach { id -> consolidated[id] = consolidated.getValue(id) * scale }
        }
        return consolidated
    }
    
    /**
     * Quality of a rule base if rules below [threshold] were pruned: the usage-weighted net reliability
     * sum((2 * confidence - 1) * usage) over the retained rules, divided by [totalUsage] (the usage of the
     * whole rule base before pruning). A rule with confidence c is treated as right with probability c,
     * so rules under 0.5 confidence lower the score and pruning them raises it; pruning a rule above 0.5
     * always lowers it. Ranges from -1 to 1; 0 for an empty rule base.
     */
    private fun ruleQuality(rules: List<CognitiveRule>, threshold: Float, totalUsage: Int): Float {
        if (totalUsage <= 0) return 0.0f
        val net = rules.filter { it.confidence >= threshold }
            .sumOf { ((2f * it.confidence.coerceIn(0f, 1f) - 1f) * it.usage).toDouble() }
        return (net / totalUsage).toFloat()
    }
    
    /** Redistributes STI on the live hypergraph and keeps the change only if measured coherence rose. */
    private fun applyAttentionOptimization(optimization: AttentionOptimization, snapshot: StateSnapshot): OptimizationResult {
        val atoms = hypergraph.getAllAtoms()
        val before = MetaCognitivePathwaySystem.attentionCoherence(atoms.map { it.attentionValue.sti })
        val newSti = redistributeAttention(atoms, snapshot.neighbours, optimization)
            ?: return OptimizationResult(false, "Attention not redistributed: non-finite attention values", 0.0f)
        
        atoms.forEach { atom ->
            newSti[atom.id]?.let { hypergraph.updateAtomAttention(atom.id, atom.attentionValue.copy(sti = it)) }
        }
        val after = MetaCognitivePathwaySystem.attentionCoherence(hypergraph.getAllAtoms().map { it.attentionValue.sti })
        val improvement = after - before
        val settings = "${optimization.allocationStrategy}, focus ${fmt(optimization.focusThreshold)}, " +
            "consolidation ${fmt(optimization.consolidationFactor)}, decay ${fmt(optimization.spreadingDecay)}"
        
        if (improvement <= 0f) {
            atoms.forEach { hypergraph.updateAtomAttention(it.id, it.attentionValue) }
            return OptimizationResult(false, "Attention redistribution ($settings) undone: coherence ${fmt(before)} -> ${fmt(after)}", improvement)
        }
        return OptimizationResult(
            successful = true,
            description = "Redistributed STI across ${atoms.size} atoms ($settings): coherence ${fmt(before)} -> ${fmt(after)}",
            improvement = improvement
        )
    }
    
    /** Prunes the rule base at the candidate threshold and keeps the change only if measured rule quality rose. */
    private fun applyRuleOptimization(optimization: RuleOptimization): OptimizationResult {
        val rules = metaCognitiveSystem.getCognitiveRules()
        val totalUsage = rules.sumOf { it.usage }
        val before = ruleQuality(rules, 0.0f, totalUsage)
        val previousThreshold = metaCognitiveSystem.ruleRetentionThreshold
        
        val removed = metaCognitiveSystem.applyRuleRetentionThreshold(optimization.pruningThreshold)
        val after = ruleQuality(metaCognitiveSystem.getCognitiveRules(), 0.0f, totalUsage)
        val improvement = after - before
        
        if (improvement <= 0f) {
            metaCognitiveSystem.restoreRuleRetention(previousThreshold, removed)
            return OptimizationResult(false, "Rule pruning at ${fmt(optimization.pruningThreshold)} undone: quality ${fmt(before)} -> ${fmt(after)}", improvement)
        }
        return OptimizationResult(
            successful = true,
            description = "Pruned ${removed.size} of ${rules.size} rules below confidence ${fmt(optimization.pruningThreshold)}: " +
                "quality ${fmt(before)} -> ${fmt(after)}",
            improvement = improvement
        )
    }
    
    /**
     * Removes dangling links and de-duplicates self-referential ones. The metric is link integrity,
     * 1 - broken links / links, measured before and after; reports failure when nothing was broken.
     */
    private fun applyStructureRepair(): OptimizationResult {
        fun integrity(): Float {
            val links = hypergraph.getStats().linkCount
            if (links == 0) return 1.0f
            val broken = (hypergraph.findDanglingLinks() + hypergraph.findSelfReferentialLinks()).toSet().size
            return 1.0f - broken.toFloat() / links
        }
        val before = integrity()
        if (before >= 1.0f) return OptimizationResult(false, "No broken links to repair", 0.0f)
        
        val dangling = hypergraph.removeDanglingLinks()
        val selfReferential = hypergraph.repairSelfReferentialLinks()
        val after = integrity()
        return OptimizationResult(
            successful = after > before,
            description = "Removed $dangling dangling links and repaired $selfReferential self-referential links: " +
                "link integrity ${fmt(before)} -> ${fmt(after)}",
            improvement = after - before
        )
    }
    
    private fun fmt(value: Float) = String.format(java.util.Locale.ROOT, "%.3f", value)
    
    /**
     * Get evolution statistics and insights
     */
    fun getEvolutionStats(): EvolutionStats {
        val bestFitnessHistory = evolutionHistory.map { it.result.bestFitness }
        val averageFitnessHistory = evolutionHistory.map { it.result.averageFitness }
        
        return EvolutionStats(
            totalGenerations = generation,
            bestOverallFitness = bestFitnessHistory.maxOrNull() ?: 0.0f,
            fitnessImprovement = if (bestFitnessHistory.size > 1) {
                bestFitnessHistory.last() - bestFitnessHistory.first()
            } else 0.0f,
            convergenceRate = calculateConvergenceRate(bestFitnessHistory),
            totalOptimizationsApplied = evolutionHistory.sumOf { it.result.appliedOptimizations.size }
        )
    }
    
    private fun calculateConvergenceRate(fitnessHistory: List<Float>): Float {
        if (fitnessHistory.size < 3) return 0.0f
        
        val recentImprovement = fitnessHistory.takeLast(3).let { recent ->
            recent.last() - recent.first()
        }
        
        return Math.max(0.0f, recentImprovement)
    }
    
    private companion object {
        /** Rules at or above 0.5 confidence never lower rule quality, so a higher threshold cannot help. */
        const val MAX_PRUNING_THRESHOLD = 0.5f
    }
}

// Data classes for evolutionary optimization
/** One candidate in the [EvolutionaryOptimizer] population: a parameter set for each optimizable area. */
data class OptimizationIndividual(
    val id: String,
    val attentionOptimization: AttentionOptimization,
    val ruleOptimization: RuleOptimization
)

/**
 * How to redistribute short-term importance across atoms (see the optimizer's attention step): every
 * field changes the simulated and applied result. [focusThreshold] is a fraction of the largest STI;
 * [consolidationFactor] and [spreadingDecay] are fractions in 0..1.
 */
data class AttentionOptimization(
    val focusThreshold: Float,
    val spreadingDecay: Float,
    val allocationStrategy: AttentionAllocationStrategy,
    val consolidationFactor: Float
)

/** Rule-base pruning for an [OptimizationIndividual]: stored rules with confidence below [pruningThreshold] (0..0.5) are removed and no longer extracted. */
data class RuleOptimization(
    val pruningThreshold: Float
)

/** Metrics a candidate is scored on: [attentionCoherence] (0..1, see [MetaCognitivePathwaySystem.attentionCoherence]) and [ruleQuality] (-1..1, usage-weighted net reliability of the rule base). */
data class SystemMetrics(
    val attentionCoherence: Float,
    val ruleQuality: Float
)

/** Summary of one [EvolutionaryOptimizer.evolveSystem] run: generation number, population size, best and mean fitness, applied optimizations and elapsed time in milliseconds. */
data class EvolutionResult(
    val generation: Int,
    val populationSize: Int,
    val bestFitness: Float,
    val averageFitness: Float,
    val appliedOptimizations: List<AppliedOptimization>,
    val executionTime: Long
)

/** Record of one generation kept in the optimizer's history: its population, fitness scores, top-ranked individual and [EvolutionResult]. */
data class EvolutionGeneration(
    val generation: Int,
    val population: List<OptimizationIndividual>,
    val fitnessScores: Map<OptimizationIndividual, Float>,
    val bestIndividual: OptimizationIndividual,
    val result: EvolutionResult
)

/** A change the optimizer made and kept; [improvement] is the measured after-minus-before change in the metric of its [type] (attention coherence, rule quality or link integrity), always positive. */
data class AppliedOptimization(
    val type: OptimizationType,
    val description: String,
    val improvement: Float
)

/** Result of one apply step: [successful] is true when the change improved its measured metric and was kept; [improvement] is the measured after-minus-before change (zero or negative when undone or not attempted). */
data class OptimizationResult(
    val successful: Boolean,
    val description: String,
    val improvement: Float
)

/** Aggregate statistics over the optimizer's history; [convergenceRate] is the non-negative change in best fitness over the last three generations. */
data class EvolutionStats(
    val totalGenerations: Int,
    val bestOverallFitness: Float,
    val fitnessImprovement: Float,
    val convergenceRate: Float,
    val totalOptimizationsApplied: Int
)

/** Target each atom's STI is consolidated toward: the mean STI (UNIFORM), the atom's LTI (PRIORITY_BASED), the mean of the atom and its linked neighbours (CLUSTER_FOCUSED), or the mean for atoms outside the focus only (ADAPTIVE). */
enum class AttentionAllocationStrategy {
    UNIFORM, PRIORITY_BASED, CLUSTER_FOCUSED, ADAPTIVE
}

/** Area an [AppliedOptimization] belongs to: STI redistribution, rule-base pruning, or link repair. */
enum class OptimizationType {
    ATTENTION, RULES, STRUCTURE
}
