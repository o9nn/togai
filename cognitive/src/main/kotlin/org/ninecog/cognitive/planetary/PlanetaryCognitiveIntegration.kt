package org.ninecog.cognitive.planetary

import org.ninecog.cognitive.CognitiveEngine

/**
 * Configuration of one city: its attention head's name, specialization, budget and reputation,
 * where it sits (region, continent), and the knowledge it starts with (topic → content).
 * [capabilityFeatures], when given, are the head's numeric capability features.
 */
data class CitySpec(
    val name: String,
    val specialization: String,
    val budget: Double,
    val reputation: Double,
    val region: String,
    val continent: String,
    val knowledge: Map<String, String> = emptyMap(),
    val capabilityFeatures: List<Double>? = null
)

/**
 * Five illustrative cities used by [PlanetaryCognitiveIntegration.initializeSampleNetwork]. They
 * are sample data for demos and tests (budgets, reputations and knowledge are made up), not a
 * model of the real cities.
 */
val SAMPLE_CITIES: List<CitySpec> = listOf(
    CitySpec("San Francisco", "technology", 2000.0, 1.5, "California", "North America", mapOf("innovation" to "Silicon Valley tech ecosystem")),
    CitySpec("New York", "finance", 2500.0, 1.8, "New York Metro", "North America", mapOf("economy" to "Global financial markets")),
    CitySpec("Tokyo", "transportation", 3000.0, 2.0, "Kanto", "Asia", mapOf("traffic" to "Multi-modal transit systems")),
    CitySpec("Singapore", "smart city", 2800.0, 1.9, "Singapore Metro", "Asia", mapOf("infrastructure" to "Smart city technologies")),
    CitySpec("Copenhagen", "sustainability", 1800.0, 1.6, "Copenhagen Metro", "Europe", mapOf("environment" to "Green urban planning"))
)

/**
 * Integration layer between the Planetary Neural Network and the existing Cognitive Engine.
 *
 * Builds a [PlanetaryTransformer] from city configurations and exposes its layers.
 */
class PlanetaryCognitiveIntegration(
    private val cognitiveEngine: CognitiveEngine,
    private val planetaryNetwork: PlanetaryTransformer = PlanetaryTransformer()
) {

    /** Add one attention head per entry of [cities] to the network. */
    fun initializeNetwork(cities: List<CitySpec>) {
        cities.forEach { spec ->
            val city = CityAttentionHead(
                spec.name, spec.specialization, budget = spec.budget, reputation = spec.reputation,
                capabilityFeatures = spec.capabilityFeatures
            )
            spec.knowledge.forEach { (topic, content) -> city.storeKnowledge(topic, CityKnowledge(topic, content)) }
            planetaryNetwork.addCity(city, spec.region, spec.continent)
        }
    }
    
    /**
     * Initialize the network with the illustrative [SAMPLE_CITIES]
     */
    fun initializeSampleNetwork() = initializeNetwork(SAMPLE_CITIES)
    
    /**
     * Process a query through the planetary network
     */
    fun processPlanetaryQuery(topic: String, description: String, priority: QueryPriority = QueryPriority.NORMAL): PlanetarySolution {
        val query = UrbanQuery(topic, description, priority)
        return planetaryNetwork.processPlanetaryLayer(query)
    }
    
    /**
     * Query a specific city for local knowledge
     */
    fun queryCityKnowledge(cityName: String, topic: String, description: String): LocalSolution? {
        val query = UrbanQuery(topic, description)
        return planetaryNetwork.processLocalLayer(query, cityName)
    }
    
    /**
     * Cross-city attention from [queryCity] to [expertCities]; pass the measured outcome as
     * [observedValue] to let the network learn from it.
     */
    fun facilitateCrossCityCollaboration(
        queryCity: String,
        topic: String,
        description: String,
        expertCities: List<String>,
        observedValue: Double? = null
    ): CrossCityAttentionResult {
        val query = UrbanQuery(topic, description, QueryPriority.HIGH)
        return planetaryNetwork.executeCrossCityAttention(queryCity, query, expertCities, observedValue)
    }
    
    /**
     * Get planetary network statistics
     */
    fun getNetworkHealth(): PlanetaryStatistics {
        return planetaryNetwork.getPlanetaryStatistics()
    }
    
    /**
     * Evolve the network based on performance
     */
    fun evolveNetwork(): EvolutionaryPressureResult {
        return planetaryNetwork.evolveNetwork()
    }
}

/**
 * Example usage demonstrating integration
 */
fun demonstratePlanetaryIntegration() {
    println("🌍 Planetary Cognitive Integration Demo")
    println("=" .repeat(60))
    
    // Create cognitive engine (would normally be injected)
    val cognitiveEngine = CognitiveEngine()
    
    // Create integration layer
    val integration = PlanetaryCognitiveIntegration(cognitiveEngine)
    
    // Initialize network
    println("\n📍 Initializing planetary network...")
    integration.initializeSampleNetwork()
    
    // Query planetary network
    println("\n🌍 Querying planetary consciousness...")
    val planetarySolution = integration.processPlanetaryQuery(
        topic = "climate change",
        description = "How can cities adapt to climate change while maintaining economic growth?",
        priority = QueryPriority.URGENT
    )
    
    println("Attention consensus: ${planetarySolution.consciousnessLevel}")
    println("Continents Participating: ${planetarySolution.continentalInsights.size}")
    println("Cities Participating: ${planetarySolution.totalCitiesParticipating}")
    
    // Cross-city collaboration
    println("\n🤝 Facilitating cross-city collaboration...")
    val collaboration = integration.facilitateCrossCityCollaboration(
        queryCity = "San Francisco",
        topic = "transportation",
        description = "Future of urban mobility",
        expertCities = listOf("Tokyo", "Singapore", "Copenhagen")
    )
    
    if (collaboration.success) {
        println("Collaboration successful!")
        println("Predicted value: ${collaboration.predictedValue} (no outcome measured, so nothing learned)")
        println("Contributing cities: ${collaboration.solution.contributingCities.joinToString(", ")}")
    }
    
    // Network health
    println("\n📊 Network Health Metrics:")
    val health = integration.getNetworkHealth()
    println("Total Cities: ${health.totalCities}")
    println("Total Budget: ${health.totalBudget}")
    println("Average Reputation: ${"%.2f".format(health.averageReputation)}")
    println("Attention consensus: ${"%.1f".format(health.consciousnessLevel * 100)}%")
    
    println("\n✅ Integration demonstration complete!")
}
