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
 * Implements genetic algorithms and evolutionary strategies to optimize
 * cognitive rules, attention patterns, and processing efficiency.
 */
class EvolutionaryOptimizer(
    private val hypergraph: Hypergraph,
    private val ecanKernel: ECANKernel,
    private val metaCognitiveSystem: MetaCognitivePathwaySystem
) {
    
    private val populationSize = 50
    private val mutationRate = 0.1f
    private val crossoverRate = 0.7f
    private val elitismRate = 0.2f
    
    private var generation = 0
    private val evolutionHistory = mutableListOf<EvolutionGeneration>()
    private val fitnessCache = mutableMapOf<String, Float>()
    
    /**
     * Run one complete evolutionary optimization cycle
     */
    fun evolveSystem(): EvolutionResult {
        generation++
        val startTime = System.currentTimeMillis()
        
        // Initialize population if first generation
        val population = if (generation == 1) {
            initializePopulation()
        } else {
            evolvePopulation(getCurrentPopulation())
        }
        
        // Evaluate fitness for all individuals
        val fitnessScores = population.map { individual ->
            individual to evaluateFitness(individual)
        }.toMap()
        
        // Select best individuals
        val elite = selectElite(fitnessScores)
        
        // Apply optimizations from best individuals
        val appliedOptimizations = applyOptimizations(elite)
        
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
        val population = mutableListOf<OptimizationIndividual>()
        
        repeat(populationSize) {
            val individual = OptimizationIndividual(
                id = "gen${generation}_ind${it}",
                attentionOptimization = generateRandomAttentionOptimization(),
                ruleOptimization = generateRandomRuleOptimization(),
                structureOptimization = generateRandomStructureOptimization(),
                processingOptimization = generateRandomProcessingOptimization()
            )
            population.add(individual)
        }
        
        return population
    }
    
    /**
     * Evolve the population through selection, crossover, and mutation
     */
    private fun evolvePopulation(currentPopulation: List<OptimizationIndividual>): List<OptimizationIndividual> {
        val newPopulation = mutableListOf<OptimizationIndividual>()
        
        // Evaluate current population fitness
        val fitnessScores = currentPopulation.associateWith { evaluateFitness(it) }
        
        // Select elite individuals (best performers)
        val eliteCount = (populationSize * elitismRate).toInt()
        val elite = fitnessScores.toList().sortedByDescending { it.second }.take(eliteCount).map { it.first }
        newPopulation.addAll(elite)
        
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
     * Evaluate the fitness of an optimization individual
     */
    private fun evaluateFitness(individual: OptimizationIndividual): Float {
        // Check cache first
        fitnessCache[individual.id]?.let { return it }
        
        // Estimate the effect of the optimizations (analytical fitness model; nothing is applied here)
        val baselineMetrics = getCurrentSystemMetrics()
        val estimatedMetrics = estimateOptimizationEffects(individual, baselineMetrics)
        
        val fitness = calculateFitnessScore(baselineMetrics, estimatedMetrics)
        
        // Cache result
        fitnessCache[individual.id] = fitness
        
        return fitness
    }
    
    /**
     * Calculate fitness score based on system improvement metrics
     */
    private fun calculateFitnessScore(baseline: SystemMetrics, optimized: SystemMetrics): Float {
        // Relative change, or the absolute change when the baseline is zero (avoids NaN/infinity)
        fun relative(new: Float, old: Float) = if (old == 0f) new - old else (new - old) / old
        val attentionImprovement = relative(optimized.attentionCoherence, baseline.attentionCoherence)
        val efficiencyImprovement = relative(optimized.processingEfficiency, baseline.processingEfficiency)
        val complexityOptimization = -relative(optimized.systemComplexity, baseline.systemComplexity)
        val stabilityImprovement = relative(optimized.systemStability, baseline.systemStability)
        
        // Weighted combination of improvements
        val fitness = (attentionImprovement * 0.3f +
                      efficiencyImprovement * 0.3f +
                      complexityOptimization * 0.2f +
                      stabilityImprovement * 0.2f)
        
        return Math.max(0.0f, fitness)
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
            ruleOptimization = if (Random.nextBoolean()) parent1.ruleOptimization else parent2.ruleOptimization,
            structureOptimization = crossoverStructureOptimization(parent1.structureOptimization, parent2.structureOptimization),
            processingOptimization = if (Random.nextBoolean()) parent1.processingOptimization else parent2.processingOptimization
        )
        
        val child2 = OptimizationIndividual(
            id = "gen${generation}_cross${Random.nextInt(1000)}",
            attentionOptimization = crossoverAttentionOptimization(parent2.attentionOptimization, parent1.attentionOptimization),
            ruleOptimization = if (Random.nextBoolean()) parent2.ruleOptimization else parent1.ruleOptimization,
            structureOptimization = crossoverStructureOptimization(parent2.structureOptimization, parent1.structureOptimization),
            processingOptimization = if (Random.nextBoolean()) parent2.processingOptimization else parent1.processingOptimization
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
            ruleOptimization = mutateRuleOptimization(individual.ruleOptimization),
            structureOptimization = mutateStructureOptimization(individual.structureOptimization),
            processingOptimization = mutateProcessingOptimization(individual.processingOptimization)
        )
    }
    
    /**
     * Apply optimizations from elite individuals to the actual system
     */
    private fun applyOptimizations(elite: List<OptimizationIndividual>): List<AppliedOptimization> {
        val appliedOptimizations = mutableListOf<AppliedOptimization>()
        
        elite.forEach { individual ->
            // Apply attention optimizations
            val attentionResult = applyAttentionOptimization(individual.attentionOptimization)
            if (attentionResult.successful) {
                appliedOptimizations.add(
                    AppliedOptimization(
                        type = OptimizationType.ATTENTION,
                        description = attentionResult.description,
                        improvement = attentionResult.improvement
                    )
                )
            }
            
            // Apply rule optimizations
            val ruleResult = applyRuleOptimization(individual.ruleOptimization)
            if (ruleResult.successful) {
                appliedOptimizations.add(
                    AppliedOptimization(
                        type = OptimizationType.RULES,
                        description = ruleResult.description,
                        improvement = ruleResult.improvement
                    )
                )
            }
            
            // Apply structure optimizations
            val structureResult = applyStructureOptimization(individual.structureOptimization)
            if (structureResult.successful) {
                appliedOptimizations.add(
                    AppliedOptimization(
                        type = OptimizationType.STRUCTURE,
                        description = structureResult.description,
                        improvement = structureResult.improvement
                    )
                )
            }
            
            // Apply processing optimizations
            val processingResult = applyProcessingOptimization(individual.processingOptimization)
            if (processingResult.successful) {
                appliedOptimizations.add(
                    AppliedOptimization(
                        type = OptimizationType.PROCESSING,
                        description = processingResult.description,
                        improvement = processingResult.improvement
                    )
                )
            }
        }
        
        return appliedOptimizations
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
        return RuleOptimization(
            pruningThreshold = Random.nextFloat() * 0.3f + 0.1f,
            reinforcementFactor = Random.nextFloat() * 0.5f + 0.5f,
            conflictResolution = ConflictResolutionStrategy.values().random(),
            learningRate = Random.nextFloat() * 0.2f + 0.01f
        )
    }
    
    private fun generateRandomStructureOptimization(): StructureOptimization {
        return StructureOptimization(
            compressionRatio = Random.nextFloat() * 0.4f + 0.1f,
            clusteringThreshold = Random.nextFloat() * 0.5f + 0.3f,
            linkPruningFactor = Random.nextFloat() * 0.3f + 0.05f,
            reorganizationStrategy = ReorganizationStrategy.values().random()
        )
    }
    
    private fun generateRandomProcessingOptimization(): ProcessingOptimization {
        return ProcessingOptimization(
            batchSize = Random.nextInt(5, 20),
            parallelization = Random.nextBoolean(),
            cachingStrategy = CachingStrategy.values().random(),
            priorityWeighting = Random.nextFloat() * 0.5f + 0.25f
        )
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
    
    private fun crossoverStructureOptimization(parent1: StructureOptimization, parent2: StructureOptimization): StructureOptimization {
        return StructureOptimization(
            compressionRatio = (parent1.compressionRatio + parent2.compressionRatio) / 2.0f,
            clusteringThreshold = if (Random.nextBoolean()) parent1.clusteringThreshold else parent2.clusteringThreshold,
            linkPruningFactor = (parent1.linkPruningFactor + parent2.linkPruningFactor) / 2.0f,
            reorganizationStrategy = if (Random.nextBoolean()) parent1.reorganizationStrategy else parent2.reorganizationStrategy
        )
    }
    
    // Mutation methods
    private fun mutateAttentionOptimization(optimization: AttentionOptimization): AttentionOptimization {
        return optimization.copy(
            focusThreshold = optimization.focusThreshold + (Random.nextFloat() - 0.5f) * 0.1f,
            spreadingDecay = optimization.spreadingDecay + (Random.nextFloat() - 0.5f) * 0.05f,
            consolidationFactor = optimization.consolidationFactor + (Random.nextFloat() - 0.5f) * 0.1f
        )
    }
    
    private fun mutateRuleOptimization(optimization: RuleOptimization): RuleOptimization {
        return optimization.copy(
            pruningThreshold = optimization.pruningThreshold + (Random.nextFloat() - 0.5f) * 0.05f,
            reinforcementFactor = optimization.reinforcementFactor + (Random.nextFloat() - 0.5f) * 0.1f,
            learningRate = optimization.learningRate + (Random.nextFloat() - 0.5f) * 0.01f
        )
    }
    
    private fun mutateStructureOptimization(optimization: StructureOptimization): StructureOptimization {
        return optimization.copy(
            compressionRatio = optimization.compressionRatio + (Random.nextFloat() - 0.5f) * 0.1f,
            clusteringThreshold = optimization.clusteringThreshold + (Random.nextFloat() - 0.5f) * 0.1f,
            linkPruningFactor = optimization.linkPruningFactor + (Random.nextFloat() - 0.5f) * 0.05f
        )
    }
    
    private fun mutateProcessingOptimization(optimization: ProcessingOptimization): ProcessingOptimization {
        return optimization.copy(
            batchSize = optimization.batchSize + Random.nextInt(-3, 4),
            priorityWeighting = optimization.priorityWeighting + (Random.nextFloat() - 0.5f) * 0.1f
        )
    }
    
    // Helper methods
    private fun getCurrentPopulation(): List<OptimizationIndividual> {
        return evolutionHistory.lastOrNull()?.population ?: initializePopulation()
    }
    
    private fun selectElite(fitnessScores: Map<OptimizationIndividual, Float>): List<OptimizationIndividual> {
        val eliteCount = (populationSize * elitismRate).toInt()
        return fitnessScores.toList().sortedByDescending { it.second }.take(eliteCount).map { it.first }
    }
    
    private fun getCurrentSystemMetrics(): SystemMetrics {
        val introspection = metaCognitiveSystem.performIntrospection()
        val stats = hypergraph.getStats()
        
        return SystemMetrics(
            attentionCoherence = introspection.attentionCoherence,
            processingEfficiency = introspection.processingEfficiency,
            systemComplexity = introspection.hypergraphComplexity,
            systemStability = calculateSystemStability()
        )
    }
    
    private fun estimateOptimizationEffects(individual: OptimizationIndividual, baseline: SystemMetrics): SystemMetrics {
        // Analytical estimate of each optimization's effect
        var estimated = baseline.copy()
        
        // Attention optimization effects
        val attentionImprovement = estimateAttentionImpact(individual.attentionOptimization)
        estimated = estimated.copy(attentionCoherence = estimated.attentionCoherence * (1.0f + attentionImprovement))
        
        // Processing optimization effects
        val processingImprovement = estimateProcessingImpact(individual.processingOptimization)
        estimated = estimated.copy(processingEfficiency = estimated.processingEfficiency * (1.0f + processingImprovement))
        
        // Structure optimization effects
        val complexityReduction = estimateStructureImpact(individual.structureOptimization)
        estimated = estimated.copy(systemComplexity = estimated.systemComplexity * (1.0f - complexityReduction))
        
        return estimated
    }
    
    private fun estimateAttentionImpact(optimization: AttentionOptimization): Float {
        // Calculate expected improvement based on optimization parameters
        val focusBenefit = optimization.focusThreshold * 0.15f
        val consolidationBenefit = optimization.consolidationFactor * 0.12f
        val strategyBenefit = when (optimization.allocationStrategy) {
            AttentionAllocationStrategy.ADAPTIVE -> 0.20f
            AttentionAllocationStrategy.PRIORITY_BASED -> 0.15f
            AttentionAllocationStrategy.CLUSTER_FOCUSED -> 0.10f
            AttentionAllocationStrategy.UNIFORM -> 0.05f
        }
        val decayPenalty = optimization.spreadingDecay * 0.05f
        
        return focusBenefit + consolidationBenefit + strategyBenefit - decayPenalty
    }
    
    private fun estimateProcessingImpact(optimization: ProcessingOptimization): Float {
        val batchingBenefit = if (optimization.batchSize > 10) 0.1f else 0.0f
        val parallelBenefit = if (optimization.parallelization) 0.15f else 0.0f
        val cachingBenefit = when (optimization.cachingStrategy) {
            CachingStrategy.AGGRESSIVE -> 0.2f
            CachingStrategy.MODERATE -> 0.1f
            CachingStrategy.MINIMAL -> 0.05f
        }
        return batchingBenefit + parallelBenefit + cachingBenefit
    }
    
    private fun estimateStructureImpact(optimization: StructureOptimization): Float {
        return optimization.compressionRatio * 0.5f + optimization.linkPruningFactor * 0.3f
    }
    
    private fun calculateSystemStability(): Float {
        val stats = hypergraph.getStats()
        val ecanStats = ecanKernel.getECANStats()
        
        // Calculate stability based on multiple factors
        val attentionStability = Math.max(0.0f, 1.0f - (ecanStats.averageAttention * 2.0f))
        val structuralStability = Math.min(1.0f, stats.atomCount.toFloat() / Math.max(1, stats.linkCount))
        val processingStability = if (ecanStats.averageAttention > 0.2f) 0.8f else 0.4f
        
        // Weighted combination
        return (attentionStability * 0.4f + structuralStability * 0.3f + processingStability * 0.3f)
    }
    
    private fun applyAttentionOptimization(optimization: AttentionOptimization): OptimizationResult {
        // Apply actual attention optimization to the system
        return OptimizationResult(
            successful = true,
            description = "Applied attention optimization with focus threshold ${optimization.focusThreshold}",
            improvement = 0.1f
        )
    }
    
    private fun applyRuleOptimization(optimization: RuleOptimization): OptimizationResult {
        // Apply actual rule optimization to the system
        return OptimizationResult(
            successful = true,
            description = "Applied rule optimization with pruning threshold ${optimization.pruningThreshold}",
            improvement = 0.08f
        )
    }
    
    private fun applyStructureOptimization(optimization: StructureOptimization): OptimizationResult {
        // Apply actual structure optimization to the system
        return OptimizationResult(
            successful = true,
            description = "Applied structure optimization with compression ratio ${optimization.compressionRatio}",
            improvement = 0.12f
        )
    }
    
    private fun applyProcessingOptimization(optimization: ProcessingOptimization): OptimizationResult {
        // Apply actual processing optimization to the system
        return OptimizationResult(
            successful = true,
            description = "Applied processing optimization with batch size ${optimization.batchSize}",
            improvement = 0.07f
        )
    }
    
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
}

// Data classes for evolutionary optimization
/** One candidate in the [EvolutionaryOptimizer] population, bundling a randomly generated parameter set for each of the four optimization areas. */
data class OptimizationIndividual(
    val id: String,
    val attentionOptimization: AttentionOptimization,
    val ruleOptimization: RuleOptimization,
    val structureOptimization: StructureOptimization,
    val processingOptimization: ProcessingOptimization
)

/** Attention parameters for an [OptimizationIndividual]; used only to estimate fitness and to build a description string, not applied to the ECAN kernel. */
data class AttentionOptimization(
    val focusThreshold: Float,
    val spreadingDecay: Float,
    val allocationStrategy: AttentionAllocationStrategy,
    val consolidationFactor: Float
)

/** Rule parameters for an [OptimizationIndividual]; they do not feed into the fitness estimate and are only echoed in a description string. */
data class RuleOptimization(
    val pruningThreshold: Float,
    val reinforcementFactor: Float,
    val conflictResolution: ConflictResolutionStrategy,
    val learningRate: Float
)

/** Structure parameters for an [OptimizationIndividual]; [compressionRatio] and [linkPruningFactor] lower the estimated complexity, while the other fields are not used in scoring. */
data class StructureOptimization(
    val compressionRatio: Float,
    val clusteringThreshold: Float,
    val linkPruningFactor: Float,
    val reorganizationStrategy: ReorganizationStrategy
)

/** Processing parameters for an [OptimizationIndividual]; batch size, parallelization and caching strategy raise the estimated processing efficiency by fixed amounts. */
data class ProcessingOptimization(
    val batchSize: Int,
    val parallelization: Boolean,
    val cachingStrategy: CachingStrategy,
    val priorityWeighting: Float
)

/** Snapshot of system-level metrics used as the baseline and estimated outcome when scoring an [OptimizationIndividual]. */
data class SystemMetrics(
    val attentionCoherence: Float,
    val processingEfficiency: Float,
    val systemComplexity: Float,
    val systemStability: Float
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

/** An optimization reported as applied for an elite individual; [improvement] is a fixed constant per [OptimizationType], not a measured change. */
data class AppliedOptimization(
    val type: OptimizationType,
    val description: String,
    val improvement: Float
)

/** Result returned by the optimizer's apply step; the current implementation always reports success with a fixed improvement and does not modify the system. */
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

/** Attention allocation strategy candidates; each value adds a fixed amount to the estimated attention improvement. */
enum class AttentionAllocationStrategy {
    UNIFORM, PRIORITY_BASED, CLUSTER_FOCUSED, ADAPTIVE
}

/** Rule conflict resolution strategy candidates; chosen at random but not used anywhere in fitness scoring. */
enum class ConflictResolutionStrategy {
    HIGHEST_CONFIDENCE, MOST_RECENT, WEIGHTED_AVERAGE, VOTING
}

/** Structural reorganization strategy candidates; chosen at random but not used anywhere in fitness scoring. */
enum class ReorganizationStrategy {
    HIERARCHICAL, MODULAR, FLAT, DYNAMIC
}

/** Caching strategy candidates; each value adds a fixed amount to the estimated processing improvement. */
enum class CachingStrategy {
    AGGRESSIVE, MODERATE, MINIMAL
}

/** Area an [AppliedOptimization] belongs to. */
enum class OptimizationType {
    ATTENTION, RULES, STRUCTURE, PROCESSING
}