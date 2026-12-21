package org.ninecog.cognitive.planetary

/**
 * Economic Backpropagation: learning and credit assignment from measured outcomes.
 *
 * [backwardPass] takes the measured value an executed cross-city solution created and does two
 * things:
 * 1. **Learning.** The query city's attention head takes one gradient step on the squared error
 *    between its predicted value and the measured value divided by [valueScale]
 *    ([CityAttentionHead.learn] with rate [parameterLearningRate]); these are the real gradients
 *    of the attention parameters.
 * 2. **Credit assignment.** Each contributing city receives budget credit
 *    [learningRate] × value × α_c, where α_c is the query head's attention weight on it (computed
 *    before the learning step), and reputation [reputationRate] × that credit. Cities that neither
 *    asked nor contributed decay by [decayRate] (budget and reputation). The budget "gradients"
 *    are this documented update rule, not derivatives.
 *
 * [applyEvolutionaryPressure] replaces cities whose budget falls below [survivalThreshold] with
 * variants; the variants' random choices come from a generator seeded with [seed], so runs are
 * reproducible.
 */
class EconomicBackpropagation(
    val learningRate: Double = 0.1,
    val reputationRate: Double = 0.05,
    val decayRate: Double = 0.95,
    val survivalThreshold: Double = 100.0,
    val parameterLearningRate: Double = 0.05,
    val valueScale: Double = 100.0,
    val seed: Long = 0L
) {
    
    private val evolutionHistory = mutableListOf<EvolutionaryEvent>()
    private val random = java.util.Random(seed)
    private var variantCounter = 0
    
    /**
     * Backward pass for [solution] whose measured outcome was [valueCreated]: train the query
     * head, credit contributors by attention weight, decay bystanders (see the class description).
     */
    fun backwardPass(
        solution: CrossCitySolution,
        valueCreated: Double,
        allCities: MutableList<CityAttentionHead>
    ): BackpropagationResult {
        val contributingCities = solution.contributingCities.mapNotNull { name -> allCities.find { it.cityName == name } }
        val nonContributingCities = allCities.filter {
            it.cityName !in solution.contributingCities && it.cityName != solution.queryCity
        }
        val queryHead = allCities.find { it.cityName == solution.queryCity }

        val weights: Map<String, Double> = when {
            contributingCities.isEmpty() -> emptyMap()
            queryHead != null -> queryHead.attend(solution.query, contributingCities).weights
            else -> contributingCities.associate { it.cityName to 1.0 / contributingCities.size }
        }
        val step = if (queryHead != null && contributingCities.isNotEmpty()) {
            queryHead.learn(solution.query, contributingCities, valueCreated / valueScale, parameterLearningRate)
        } else null
        
        val credits = mutableMapOf<String, Double>()
        contributingCities.forEach { city ->
            val credit = learningRate * valueCreated * weights.getValue(city.cityName)
            city.budget += credit
            city.reputation += credit * reputationRate
            credits[city.cityName] = credit
        }
        
        nonContributingCities.forEach { city ->
            city.budget *= decayRate
            city.reputation *= decayRate
        }
        
        evolutionHistory.add(
            EvolutionaryEvent(
                timestamp = System.currentTimeMillis(),
                valueCreated = valueCreated,
                contributingCities = contributingCities.map { it.cityName },
                gradients = credits,
                decayedCities = nonContributingCities.map { it.cityName }
            )
        )
        
        return BackpropagationResult(
            valueDistributed = credits.values.sum(),
            cityGradients = credits,
            citiesRewarded = contributingCities.size,
            citiesDecayed = nonContributingCities.size,
            predictionLossBefore = step?.lossBefore ?: 0.0,
            predictionLossAfter = step?.lossAfter ?: 0.0
        )
    }
    
    /**
     * Cities below [survivalThreshold] budget are replaced, in place, by a variant: a new head
     * (fresh parameters) with a specialization drawn from a fixed list, budget 1.5 × threshold,
     * reputation 0.8 and prices scaled by a factor in 0.8..1.2.
     */
    fun applyEvolutionaryPressure(cities: MutableList<CityAttentionHead>): EvolutionaryPressureResult {
        val dying = cities.filter { it.budget < survivalThreshold }
        val born = mutableListOf<CityAttentionHead>()
        dying.forEach { dead ->
            val variant = spawnVariant(dead)
            cities[cities.indexOf(dead)] = variant
            born += variant
        }
        
        return EvolutionaryPressureResult(
            citiesDied = dying.size,
            citiesBorn = born.size,
            dyingCityNames = dying.map { it.cityName },
            newCityNames = born.map { it.cityName }
        )
    }
    
    private fun spawnVariant(deadCity: CityAttentionHead): CityAttentionHead {
        val variantName = "${deadCity.cityName}_v${++variantCounter}"
        val specializations = listOf(
            "traffic", "housing", "environment", "economy",
            "healthcare", "education", "transportation", "energy"
        )
        return CityAttentionHead(
            cityName = variantName,
            specialization = specializations[random.nextInt(specializations.size)],
            budget = survivalThreshold * 1.5,
            reputation = 0.8,
            seed = random.nextLong(),
            featureDim = deadCity.featureDim,
            headDim = deadCity.headDim
        ).also {
            it.basePricePerQuery = deadCity.basePricePerQuery * (0.8 + random.nextDouble() * 0.4)
            it.premiumMultiplier = deadCity.premiumMultiplier * (0.8 + random.nextDouble() * 0.4)
        }
    }
    
    /**
     * Get evolution statistics
     */
    fun getEvolutionStatistics(): EvolutionStatistics {
        val totalEvents = evolutionHistory.size
        val totalValueCreated = evolutionHistory.sumOf { it.valueCreated }
        val averageContributors = if (totalEvents > 0) {
            evolutionHistory.sumOf { it.contributingCities.size }.toDouble() / totalEvents
        } else 0.0
        
        return EvolutionStatistics(
            totalEvolutionaryEvents = totalEvents,
            totalValueCreated = totalValueCreated,
            averageContributorsPerEvent = averageContributors,
            evolutionHistory = evolutionHistory.takeLast(10) // Last 10 events
        )
    }
    
    /**
     * Analyze gradient flow patterns
     */
    fun analyzeGradientFlow(): GradientFlowAnalysis {
        val recentEvents = evolutionHistory.takeLast(20)
        
        val cityGradientSums = mutableMapOf<String, Double>()
        recentEvents.forEach { event ->
            event.gradients.forEach { (city, gradient) ->
                cityGradientSums[city] = (cityGradientSums[city] ?: 0.0) + gradient
            }
        }
        
        val topPerformers = cityGradientSums.entries
            .sortedByDescending { it.value }
            .take(5)
            .associate { it.toPair() }
        
        val bottomPerformers = cityGradientSums.entries
            .sortedBy { it.value }
            .take(5)
            .associate { it.toPair() }
        
        return GradientFlowAnalysis(
            totalGradientFlow = cityGradientSums.values.sum(),
            topPerformingCities = topPerformers,
            bottomPerformingCities = bottomPerformers,
            averageGradientPerCity = if (cityGradientSums.isNotEmpty()) {
                cityGradientSums.values.average()
            } else 0.0
        )
    }
}

/**
 * Result of a backpropagation pass: budget credit given per contributing city ([cityGradients],
 * summing to [valueDistributed]) and the query head's squared-error loss (in units of the
 * value scale) before and after its learning step.
 */
data class BackpropagationResult(
    val valueDistributed: Double,
    val cityGradients: Map<String, Double>,
    val citiesRewarded: Int,
    val citiesDecayed: Int,
    val predictionLossBefore: Double = 0.0,
    val predictionLossAfter: Double = 0.0
)

/**
 * Result of evolutionary pressure application
 */
data class EvolutionaryPressureResult(
    val citiesDied: Int,
    val citiesBorn: Int,
    val dyingCityNames: List<String>,
    val newCityNames: List<String>
)

/**
 * Record of an evolutionary event
 */
data class EvolutionaryEvent(
    val timestamp: Long,
    val valueCreated: Double,
    val contributingCities: List<String>,
    val gradients: Map<String, Double>,
    val decayedCities: List<String>
)

/**
 * Evolution statistics
 */
data class EvolutionStatistics(
    val totalEvolutionaryEvents: Int,
    val totalValueCreated: Double,
    val averageContributorsPerEvent: Double,
    val evolutionHistory: List<EvolutionaryEvent>
)

/**
 * Gradient flow analysis
 */
data class GradientFlowAnalysis(
    val totalGradientFlow: Double,
    val topPerformingCities: Map<String, Double>,
    val bottomPerformingCities: Map<String, Double>,
    val averageGradientPerCity: Double
)
