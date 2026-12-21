package org.ninecog.cognitive.planetary

import kotlin.math.ln

/**
 * Multi-head attention of several city heads over the same candidate cities: each head's
 * attention distribution ([perHead], keyed by head city), their mean ([aggregate]) and the
 * heads' agreement ([consensus] = 1 − mean pairwise Jensen-Shannon divergence / ln 2, in 0..1;
 * 1 when all heads attend identically or there is a single head).
 */
data class MultiHeadAttention(
    val perHead: Map<String, Map<String, Double>>,
    val aggregate: Map<String, Double>,
    val consensus: Double
)

/**
 * Planetary Transformer Network: city attention heads ([CityAttentionHead]) organised in four
 * scopes, each answering a query with real attention computations:
 * - Layer 1, local: one city's self-attention over its districts;
 * - Layer 2, metropolitan: every city of a region attends over the region's cities
 *   ([multiHeadAttention]); consensus is the heads' attention agreement;
 * - Layer 3, continental: the metropolitan computation per region of a continent;
 * - Layer 4, planetary: every city attends over all cities.
 *
 * [executeCrossCityAttention] runs one city's cross-attention and, when the caller supplies the
 * measured outcome of the resulting solution, trains that head and redistributes budget via
 * [EconomicBackpropagation]. The "consciousness level" reported by layer 4 and the statistics is,
 * concretely, the planetary attention consensus; the timescales in the layer names describe the
 * intended use, nothing here waits.
 */
class PlanetaryTransformer(
    private val economicSystem: EconomicBackpropagation = EconomicBackpropagation()
) {
    
    // Hierarchical layers
    private val neighborhoodLayer = mutableListOf<CityAttentionHead>()
    private val metropolitanClusters = mutableMapOf<String, MutableList<CityAttentionHead>>()
    private val continentalRegions = mutableMapOf<String, MutableList<String>>()
    private val regionContinent = mutableMapOf<String, String>()
    
    // Global state
    private var planetaryConsciousnessLevel = 0.0
    private val globalMemory = mutableMapOf<String, PlanetaryKnowledge>()
    
    /**
     * Add a city to the planetary network
     */
    fun addCity(city: CityAttentionHead, region: String, continent: String) {
        neighborhoodLayer.add(city)
        metropolitanClusters.getOrPut(region) { mutableListOf() }.add(city)
        continentalRegions.getOrPut(continent) { mutableListOf() }.add(city.cityName)
        regionContinent[region] = continent
    }

    /** The cities currently in the network, in insertion order. */
    fun cities(): List<CityAttentionHead> = neighborhoodLayer.toList()

    /**
     * Every head in [heads] attends from [query] over [candidates]; see [MultiHeadAttention].
     */
    fun multiHeadAttention(
        query: UrbanQuery,
        heads: List<CityAttentionHead>,
        candidates: List<CityAttentionHead>
    ): MultiHeadAttention {
        if (heads.isEmpty() || candidates.isEmpty()) return MultiHeadAttention(emptyMap(), emptyMap(), 0.0)
        val perHead = heads.associate { it.cityName to it.attend(query, candidates).weights }
        val names = candidates.map { it.cityName }
        val aggregate = names.associateWith { name -> perHead.values.sumOf { it.getValue(name) } / perHead.size }
        val distributions = perHead.values.map { w -> names.map { w.getValue(it) } }
        val consensus = if (distributions.size < 2) 1.0 else {
            var total = 0.0
            var pairs = 0
            for (a in distributions.indices) for (b in a + 1 until distributions.size) {
                total += jensenShannon(distributions[a], distributions[b])
                pairs++
            }
            (1.0 - total / pairs / ln(2.0)).coerceIn(0.0, 1.0)
        }
        return MultiHeadAttention(perHead, aggregate, consensus)
    }
    
    /**
     * Layer 1: one city's self-attention over its districts
     */
    fun processLocalLayer(query: UrbanQuery, cityName: String): LocalSolution? {
        val city = neighborhoodLayer.find { it.cityName == cityName }
        return city?.selfAttention(query)
    }
    
    /**
     * Layer 2: every city of [region] attends over the region's cities; the solution ranks the
     * cities by mean attention and lists each city's local (district) solution.
     */
    fun processMetropolitanLayer(query: UrbanQuery, region: String): MetropolitanSolution {
        val citiesInRegion = metropolitanClusters[region] ?: emptyList()
        
        if (citiesInRegion.isEmpty()) {
            return MetropolitanSolution(
                region = region,
                query = query,
                solution = "No cities available in region",
                participatingCities = emptyList(),
                consensusLevel = 0.0,
                timestamp = System.currentTimeMillis()
            )
        }
        
        val localSolutions = citiesInRegion.map { it.selfAttention(query) }
        val attention = multiHeadAttention(query, citiesInRegion, citiesInRegion)
        val solution = buildString {
            append("Regional attention for '${query.topic}': ")
            append(formatRanking(attention.aggregate))
            localSolutions.filter { it.solution.isNotEmpty() }.forEach { append("\n• ${it.cityName}: ${it.solution}") }
        }
        
        return MetropolitanSolution(
            region = region,
            query = query,
            solution = solution,
            participatingCities = localSolutions.map { it.cityName },
            consensusLevel = attention.consensus,
            timestamp = System.currentTimeMillis(),
            attentionWeights = attention.aggregate
        )
    }
    
    /**
     * Layer 3: the metropolitan computation for every region of [continent]. Regions whose
     * heads agree strongly (consensus ≥ 0.8 with at least two cities) are reported in
     * [ContinentalSolution.emergentPatterns] together with their top-attended city.
     */
    fun processContinentalLayer(query: UrbanQuery, continent: String): ContinentalSolution {
        val cityNames = continentalRegions[continent] ?: emptyList()
        
        if (cityNames.isEmpty()) {
            return ContinentalSolution(
                continent = continent,
                query = query,
                solution = "No cities available in continent",
                regionalInputs = emptyMap(),
                emergentPatterns = emptyList(),
                timestamp = System.currentTimeMillis()
            )
        }
        
        val regionalInputs = mutableMapOf<String, String>()
        val patterns = mutableListOf<String>()
        metropolitanClusters.forEach { (region, regionCities) ->
            if (regionContinent[region] != continent || regionCities.isEmpty()) return@forEach
            val attention = multiHeadAttention(query, regionCities, regionCities)
            regionalInputs[region] = formatRanking(attention.aggregate)
            if (regionCities.size >= 2 && attention.consensus >= 0.8) {
                val top = attention.aggregate.maxByOrNull { it.value }!!
                patterns += "Strong agreement in $region (consensus ${"%.2f".format(attention.consensus)}): ${top.key} leads"
            }
        }

        val continentalSolution = buildString {
            appendLine("Continental attention for '${query.topic}' in $continent:")
            regionalInputs.forEach { (region, input) -> appendLine("• $region: $input") }
        }.trimEnd()
        
        return ContinentalSolution(
            continent = continent,
            query = query,
            solution = continentalSolution,
            regionalInputs = regionalInputs,
            emergentPatterns = patterns,
            timestamp = System.currentTimeMillis()
        )
    }
    
    /**
     * Layer 4: every city attends over all cities. The solution ranks the cities by mean
     * attention; [PlanetarySolution.consciousnessLevel] is the heads' consensus and
     * [PlanetarySolution.emergentCapabilities] the specializations of the cities that receive
     * more than a uniform share of attention, highest first.
     */
    fun processPlanetaryLayer(query: UrbanQuery): PlanetarySolution {
        val allCities = neighborhoodLayer.toList()
        val continentalInsights = continentalRegions.keys.associateWith { processContinentalLayer(query, it).solution }
        val attention = multiHeadAttention(query, allCities, allCities)
        planetaryConsciousnessLevel = attention.consensus

        val uniform = if (allCities.isEmpty()) 0.0 else 1.0 / allCities.size
        val capabilities = attention.aggregate.entries
            .filter { it.value > uniform + 1e-12 }
            .sortedByDescending { it.value }
            .mapNotNull { e -> allCities.find { it.cityName == e.key }?.specialization }
            .distinct()

        val globalSolution = buildString {
            appendLine("Planetary attention for '${query.topic}': ${formatRanking(attention.aggregate)}")
            append("Head consensus: ${"%.2f".format(attention.consensus)} across ${allCities.size} cities in ${continentalInsights.size} continents")
        }
        storeGlobalKnowledge(query, globalSolution)
        
        return PlanetarySolution(
            query = query,
            solution = globalSolution,
            continentalInsights = continentalInsights,
            consciousnessLevel = planetaryConsciousnessLevel,
            totalCitiesParticipating = allCities.size,
            emergentCapabilities = capabilities,
            timestamp = System.currentTimeMillis(),
            attentionWeights = attention.aggregate
        )
    }
    
    /**
     * Cross-attention from [queryCity] to [targetCities] for [query]. When [observedValue] (the
     * measured outcome of acting on the solution) is given, the query head learns from it and
     * value is redistributed by [EconomicBackpropagation.backwardPass]; without it nothing is
     * learned or redistributed and [CrossCityAttentionResult.valueCreated] is 0.
     */
    fun executeCrossCityAttention(
        queryCity: String,
        query: UrbanQuery,
        targetCities: List<String>,
        observedValue: Double? = null
    ): CrossCityAttentionResult {
        val sourceCity = neighborhoodLayer.find { it.cityName == queryCity }
            ?: return CrossCityAttentionResult.error("Query city not found: $queryCity")
        
        val targets = neighborhoodLayer.filter { it.cityName in targetCities }
        val solution = sourceCity.crossAttention(query, targets)
        
        val backpropResult = if (observedValue != null) {
            economicSystem.backwardPass(solution, observedValue, neighborhoodLayer)
        } else {
            BackpropagationResult(0.0, emptyMap(), 0, 0)
        }
        
        return CrossCityAttentionResult(
            solution = solution,
            valueCreated = observedValue ?: 0.0,
            backpropagation = backpropResult,
            success = true,
            predictedValue = solution.predictedValue
        )
    }
    
    /**
     * Apply evolutionary pressure to the network (see [EconomicBackpropagation.applyEvolutionaryPressure]);
     * replaced cities take over their predecessor's region and continent.
     */
    fun evolveNetwork(): EvolutionaryPressureResult {
        val before = neighborhoodLayer.toList()
        val result = economicSystem.applyEvolutionaryPressure(neighborhoodLayer)
        result.dyingCityNames.zip(result.newCityNames).forEach { (dead, born) ->
            val newCity = neighborhoodLayer.first { it.cityName == born }
            metropolitanClusters.values.forEach { list ->
                val idx = list.indexOfFirst { it.cityName == dead }
                if (idx >= 0) list[idx] = newCity
            }
            continentalRegions.values.forEach { list ->
                val idx = list.indexOf(dead)
                if (idx >= 0) list[idx] = born
            }
        }
        check(neighborhoodLayer.size == before.size)
        return result
    }
    
    /**
     * Get planetary statistics
     */
    fun getPlanetaryStatistics(): PlanetaryStatistics {
        val totalBudget = neighborhoodLayer.sumOf { it.budget }
        val averageReputation = if (neighborhoodLayer.isEmpty()) 0.0 else neighborhoodLayer.map { it.reputation }.average()
        
        return PlanetaryStatistics(
            totalCities = neighborhoodLayer.size,
            metropolitanClusters = metropolitanClusters.size,
            continentalRegions = continentalRegions.size,
            totalBudget = totalBudget,
            averageReputation = averageReputation,
            consciousnessLevel = planetaryConsciousnessLevel,
            evolutionStats = economicSystem.getEvolutionStatistics(),
            gradientFlow = economicSystem.analyzeGradientFlow()
        )
    }
    
    private fun formatRanking(weights: Map<String, Double>): String =
        weights.entries.sortedByDescending { it.value }.joinToString(", ") { "${it.key} ${(it.value * 100).toInt()}%" }

    private fun jensenShannon(p: List<Double>, q: List<Double>): Double {
        var js = 0.0
        for (i in p.indices) {
            val m = (p[i] + q[i]) / 2
            if (p[i] > 0) js += 0.5 * p[i] * ln(p[i] / m)
            if (q[i] > 0) js += 0.5 * q[i] * ln(q[i] / m)
        }
        return js.coerceAtLeast(0.0)
    }
    
    private fun storeGlobalKnowledge(query: UrbanQuery, solution: String) {
        globalMemory[query.topic] = PlanetaryKnowledge(
            topic = query.topic,
            solution = solution,
            timestamp = System.currentTimeMillis(),
            accessCount = 0
        )
    }
}

/**
 * Metropolitan (regional) solution
 */
data class MetropolitanSolution(
    val region: String,
    val query: UrbanQuery,
    val solution: String,
    val participatingCities: List<String>,
    val consensusLevel: Double,
    val timestamp: Long,
    val attentionWeights: Map<String, Double> = emptyMap()
)

/**
 * Continental (macro-regional) solution
 */
data class ContinentalSolution(
    val continent: String,
    val query: UrbanQuery,
    val solution: String,
    val regionalInputs: Map<String, String>,
    val emergentPatterns: List<String>,
    val timestamp: Long
)

/**
 * Planetary (global) solution
 */
data class PlanetarySolution(
    val query: UrbanQuery,
    val solution: String,
    val continentalInsights: Map<String, String>,
    val consciousnessLevel: Double,
    val totalCitiesParticipating: Int,
    val emergentCapabilities: List<String>,
    val timestamp: Long,
    val attentionWeights: Map<String, Double> = emptyMap()
)

/**
 * Cross-city attention result: [valueCreated] is the measured outcome the caller supplied (0 when
 * none was), [predictedValue] the query head's prediction before learning from it.
 */
data class CrossCityAttentionResult(
    val solution: CrossCitySolution,
    val valueCreated: Double,
    val backpropagation: BackpropagationResult,
    val success: Boolean,
    val error: String? = null,
    val predictedValue: Double = 0.0
) {
    /** Holds the [error] factory for failed results. */
    companion object {
        fun error(message: String) = CrossCityAttentionResult(
            solution = CrossCitySolution("", UrbanQuery("", ""), emptyList(), "", 0.0, 0L),
            valueCreated = 0.0,
            backpropagation = BackpropagationResult(0.0, emptyMap(), 0, 0),
            success = false,
            error = message
        )
    }
}

/**
 * Planetary knowledge stored in global memory
 */
data class PlanetaryKnowledge(
    val topic: String,
    val solution: String,
    val timestamp: Long,
    var accessCount: Int
)

/**
 * Planetary statistics
 */
data class PlanetaryStatistics(
    val totalCities: Int,
    val metropolitanClusters: Int,
    val continentalRegions: Int,
    val totalBudget: Double,
    val averageReputation: Double,
    val consciousnessLevel: Double,
    val evolutionStats: EvolutionStatistics,
    val gradientFlow: GradientFlowAnalysis
)
