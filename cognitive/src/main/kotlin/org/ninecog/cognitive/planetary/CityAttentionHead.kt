package org.ninecog.cognitive.planetary

import kotlin.math.exp
import kotlin.math.sqrt

/** Default length of problem and capability feature vectors. */
const val PLANETARY_FEATURE_DIM: Int = 16

/**
 * Learnable parameters of one attention head: query, key and value projections
 * ([headDim] × [featureDim] matrices, row-major) and the linear readout [wo] that maps the
 * attention output to a predicted outcome value.
 */
class AttentionHeadParameters(
    val featureDim: Int,
    val headDim: Int,
    val wq: Array<DoubleArray>,
    val wk: Array<DoubleArray>,
    val wv: Array<DoubleArray>,
    val wo: DoubleArray
) {
    /** Deep copy (for snapshots and finite-difference checks). */
    fun copy(): AttentionHeadParameters = AttentionHeadParameters(
        featureDim, headDim,
        wq.map { it.copyOf() }.toTypedArray(),
        wk.map { it.copyOf() }.toTypedArray(),
        wv.map { it.copyOf() }.toTypedArray(),
        wo.copyOf()
    )

    /** All parameters flattened in the order wq, wk, wv, wo. */
    fun flatten(): DoubleArray =
        (wq.flatMap { it.asList() } + wk.flatMap { it.asList() } + wv.flatMap { it.asList() } + wo.asList()).toDoubleArray()

    /** Initialisation used by [CityAttentionHead]. */
    companion object {
        /**
         * Deterministic initialisation from [seed]: W_q = 4·I, W_k = W_v = I (identity on the
         * leading min(headDim, featureDim) coordinates) plus N(0, 0.01²) perturbations, and
         * w_o ~ N(0, 0.1²). Starting near the identity makes the untrained head attend by
         * feature similarity (scaled cosine for unit-length features), which training then adapts.
         */
        fun initial(featureDim: Int, headDim: Int, seed: Long): AttentionHeadParameters {
            val rng = java.util.Random(seed)
            fun projection(scale: Double) = Array(headDim) { r ->
                DoubleArray(featureDim) { c -> (if (r == c) scale else 0.0) + 0.01 * rng.nextGaussian() }
            }
            val wq = projection(4.0)
            val wk = projection(1.0)
            val wv = projection(1.0)
            val wo = DoubleArray(headDim) { 0.1 * rng.nextGaussian() }
            return AttentionHeadParameters(featureDim, headDim, wq, wk, wv, wo)
        }
    }
}

/**
 * Output of one head's scaled dot-product attention over candidate cities (or districts):
 * softmax [weights] (summing to 1, keyed by candidate name), the raw [scores]
 * q·k / sqrt(headDim), the attention [output] Σ α_c v_c, and the readout
 * [predictedValue] = w_o · output.
 */
data class AttentionOutput(
    val weights: Map<String, Double>,
    val scores: Map<String, Double>,
    val output: List<Double>,
    val predictedValue: Double
)

/**
 * Result of one [CityAttentionHead.learn] step: squared-error loss ½(ŷ − y)² before and after the
 * update, and the L2 norm of the gradient that was applied.
 */
data class LearningStep(
    val lossBefore: Double,
    val lossAfter: Double,
    val gradientNorm: Double
)

/**
 * A city acting as one attention head of the planetary transformer.
 *
 * The head attends from a problem to candidate cities with standard scaled dot-product attention
 * over numeric features: q = W_q · p for the problem features p ([UrbanQuery.featureVector]),
 * k_c = W_k · x_c and v_c = W_v · x_c for each candidate's capability features x_c
 * ([capabilityVector]), weights α = softmax(q·k_c / sqrt(d)), output o = Σ α_c v_c, and a
 * predicted outcome value ŷ = w_o · o. [learn] trains all of W_q, W_k, W_v and w_o by one
 * gradient-descent step on ½(ŷ − y)² for a measured outcome y (exact analytic backpropagation
 * through the softmax). Everything is deterministic given [seed].
 *
 * Capability features default to a hashed bag-of-words embedding ([textVector]) of the
 * specialization and the topics in the city's knowledge bank; pass [capabilityFeatures] to use
 * measured numeric capabilities instead. The budget, reputation and pricing fields model a
 * simple knowledge market around the attention (cities pay each other for queries); they are
 * bookkeeping, not part of the attention computation.
 */
class CityAttentionHead(
    val cityName: String,
    val specialization: String,
    var budget: Double = 1000.0,
    var reputation: Double = 1.0,
    capabilityFeatures: List<Double>? = null,
    seed: Long = cityName.hashCode().toLong(),
    val featureDim: Int = PLANETARY_FEATURE_DIM,
    val headDim: Int = featureDim
) {
    // Districts/neighborhoods as local attention candidates
    private val localNeurons = mutableListOf<DistrictNeuron>()
    
    // Stored knowledge (retrieved by topic-word overlap, see provideKnowledge)
    private val memoryBank = mutableMapOf<String, CityKnowledge>()

    private val explicitCapabilities: DoubleArray? = capabilityFeatures?.let { features ->
        require(features.size == featureDim) { "capability features must have $featureDim values" }
        features.toDoubleArray()
    }

    /** The head's current learnable parameters (mutated in place by [learn]). */
    val parameters: AttentionHeadParameters = AttentionHeadParameters.initial(featureDim, headDim, seed)
    
    // Economic parameters
    /** Base price of one query; [calculateAccessCost] multiplies it by [reputation]. */
    var basePricePerQuery: Double = 10.0
    /** Extra multiplier [calculateAccessCost] applies to URGENT queries. */
    var premiumMultiplier: Double = 5.0

    /** This city's capability feature vector (explicit, or derived from specialization and knowledge topics). */
    fun capabilityVector(): List<Double> =
        explicitCapabilities?.toList() ?: textVector(
            (listOf(specialization) + memoryBank.keys.sorted()).joinToString(" "), featureDim
        )

    /** Intermediate values of a forward pass, kept for backpropagation. */
    private class Forward(
        val names: List<String>,
        val p: DoubleArray,
        val xs: List<DoubleArray>,
        val q: DoubleArray,
        val ks: List<DoubleArray>,
        val vs: List<DoubleArray>,
        val scores: DoubleArray,
        val alpha: DoubleArray,
        val output: DoubleArray,
        val prediction: Double
    )

    private fun matVec(m: Array<DoubleArray>, x: DoubleArray) = DoubleArray(m.size) { r -> m[r].indices.sumOf { c -> m[r][c] * x[c] } }

    private fun forward(problem: DoubleArray, names: List<String>, features: List<DoubleArray>): Forward {
        require(problem.size == featureDim) { "problem features must have $featureDim values" }
        features.forEach { require(it.size == featureDim) { "candidate features must have $featureDim values" } }
        val w = parameters
        val q = matVec(w.wq, problem)
        val ks = features.map { matVec(w.wk, it) }
        val vs = features.map { matVec(w.wv, it) }
        val scale = sqrt(headDim.toDouble())
        val scores = DoubleArray(ks.size) { c -> q.indices.sumOf { q[it] * ks[c][it] } / scale }
        val alpha = softmax(scores)
        val output = DoubleArray(headDim) { d -> vs.indices.sumOf { c -> alpha[c] * vs[c][d] } }
        val prediction = output.indices.sumOf { w.wo[it] * output[it] }
        return Forward(names, problem, features, q, ks, vs, scores, alpha, output, prediction)
    }

    private fun toOutput(f: Forward) = AttentionOutput(
        weights = f.names.zip(f.alpha.asList()).toMap(),
        scores = f.names.zip(f.scores.asList()).toMap(),
        output = f.output.asList(),
        predictedValue = f.prediction
    )

    private fun candidateForward(query: UrbanQuery, candidates: List<CityAttentionHead>): Forward =
        forward(query.featureVector(featureDim).toDoubleArray(), candidates.map { it.cityName },
            candidates.map { it.capabilityVector().toDoubleArray() })

    /**
     * Scaled dot-product attention of this head from [query] over [candidates] (which may
     * include this city). Returns empty weights and a zero prediction for no candidates.
     */
    fun attend(query: UrbanQuery, candidates: List<CityAttentionHead>): AttentionOutput {
        if (candidates.isEmpty()) return AttentionOutput(emptyMap(), emptyMap(), List(headDim) { 0.0 }, 0.0)
        return toOutput(candidateForward(query, candidates))
    }

    /**
     * One gradient-descent step of size [learningRate] on ½(ŷ − [observedValue])², where ŷ is
     * this head's predicted value for [query] attending over [candidates]. Gradients flow through
     * the readout, the attention-weighted values, the softmax and the query/key projections.
     */
    fun learn(
        query: UrbanQuery,
        candidates: List<CityAttentionHead>,
        observedValue: Double,
        learningRate: Double = 0.05
    ): LearningStep {
        require(candidates.isNotEmpty()) { "learning needs at least one candidate" }
        val f = candidateForward(query, candidates)
        val w = parameters
        val err = f.prediction - observedValue
        val lossBefore = 0.5 * err * err
        val scale = sqrt(headDim.toDouble())

        val gWo = DoubleArray(headDim) { err * f.output[it] }
        val gOut = DoubleArray(headDim) { err * w.wo[it] }
        val gWv = Array(headDim) { DoubleArray(featureDim) }
        val gWk = Array(headDim) { DoubleArray(featureDim) }
        val gWq = Array(headDim) { DoubleArray(featureDim) }
        val n = f.alpha.size
        // dL/dα_c = gOut · v_c ; dL/ds_c = α_c (dL/dα_c − Σ_j α_j dL/dα_j)
        val gAlpha = DoubleArray(n) { c -> gOut.indices.sumOf { gOut[it] * f.vs[c][it] } }
        val mean = (0 until n).sumOf { f.alpha[it] * gAlpha[it] }
        val gScore = DoubleArray(n) { c -> f.alpha[c] * (gAlpha[c] - mean) }
        val gQ = DoubleArray(headDim)
        for (c in 0 until n) {
            for (d in 0 until headDim) {
                val gv = f.alpha[c] * gOut[d]
                val gk = gScore[c] * f.q[d] / scale
                gQ[d] += gScore[c] * f.ks[c][d] / scale
                for (j in 0 until featureDim) {
                    gWv[d][j] += gv * f.xs[c][j]
                    gWk[d][j] += gk * f.xs[c][j]
                }
            }
        }
        for (d in 0 until headDim) for (j in 0 until featureDim) gWq[d][j] = gQ[d] * f.p[j]

        var normSq = 0.0
        for (d in 0 until headDim) {
            normSq += gWo[d] * gWo[d]
            w.wo[d] -= learningRate * gWo[d]
            for (j in 0 until featureDim) {
                normSq += gWq[d][j] * gWq[d][j] + gWk[d][j] * gWk[d][j] + gWv[d][j] * gWv[d][j]
                w.wq[d][j] -= learningRate * gWq[d][j]
                w.wk[d][j] -= learningRate * gWk[d][j]
                w.wv[d][j] -= learningRate * gWv[d][j]
            }
        }
        val after = candidateForward(query, candidates).prediction - observedValue
        return LearningStep(lossBefore, 0.5 * after * after, sqrt(normSq))
    }

    /** Squared-error loss ½(ŷ − [observedValue])² of the current parameters (no update). */
    fun loss(query: UrbanQuery, candidates: List<CityAttentionHead>, observedValue: Double): Double {
        val err = attend(query, candidates).predictedValue - observedValue
        return 0.5 * err * err
    }
    
    /**
     * Self-attention over this city's districts: the head attends from [urbanQuery] to each
     * district's features (a [textVector] of its name and function) with the same projections.
     * The solution lists the districts with their attention weights; the cost is
     * 0.1 × [basePricePerQuery] per district consulted.
     */
    fun selfAttention(urbanQuery: UrbanQuery): LocalSolution {
        val names = localNeurons.map { it.name }
        val weights = if (localNeurons.isEmpty()) emptyList() else forward(
            urbanQuery.featureVector(featureDim).toDoubleArray(), names,
            localNeurons.map { it.getKnowledgeVector(featureDim).toDoubleArray() }
        ).alpha.asList()
        val localOutput = names.zip(weights).joinToString("; ") { (district, wgt) -> "$district: ${(wgt * 100).toInt()}%" }
        
        return LocalSolution(
            cityName = cityName,
            query = urbanQuery,
            solution = localOutput,
            cost = 0.1 * basePricePerQuery * localNeurons.size,
            timestamp = System.currentTimeMillis(),
            districtWeights = names.zip(weights).toMap()
        )
    }
    
    /**
     * Cross-attention: this city queries the [otherCities] it can afford (paying each its
     * access cost, in list order) and weights their knowledge by this head's attention over them.
     * The solution text lists the cities that returned knowledge with their attention weight
     * renormalised over those cities.
     */
    fun crossAttention(
        query: UrbanQuery,
        otherCities: List<CityAttentionHead>
    ): CrossCitySolution {
        val myQuery = generateQuery(query)
        val affordable = mutableListOf<CityAttentionHead>()
        var totalCost = 0.0
        val costs = mutableMapOf<String, Double>()
        for (city in otherCities) {
            val accessCost = city.calculateAccessCost(myQuery)
            if (canAfford(accessCost)) {
                pay(city, accessCost)
                totalCost += accessCost
                costs[city.cityName] = accessCost
                affordable += city
            }
        }

        val attention = attend(query, affordable)
        val responses = affordable.map { city ->
            WeightedKnowledgeResponse(
                city = city.cityName,
                knowledge = city.provideKnowledge(myQuery),
                weight = attention.weights.getValue(city.cityName),
                cost = costs.getValue(city.cityName)
            )
        }
        
        return CrossCitySolution(
            queryCity = cityName,
            query = query,
            contributingCities = responses.map { it.city },
            solution = synthesize(responses),
            totalCost = totalCost,
            timestamp = System.currentTimeMillis(),
            attentionWeights = attention.weights,
            predictedValue = attention.predictedValue
        )
    }
    
    /**
     * Knowledge this city returns for [query]: the stored entries whose topic shares a word with
     * the query's topic or description (plain retrieval of stored text), with confidence 0.9 when
     * any entry matched and 0.5 otherwise.
     */
    fun provideKnowledge(query: UrbanQuery): KnowledgeResponse {
        val relevant = searchMemoryBank(query)
        return KnowledgeResponse(
            provider = cityName,
            query = query,
            knowledge = relevant.joinToString("; ") { it.content },
            confidence = if (relevant.isNotEmpty()) 0.9 else 0.5,
            specialization = specialization
        )
    }
    
    /**
     * Price of a query: [basePricePerQuery] × [reputation], times [premiumMultiplier] for URGENT
     * queries.
     */
    fun calculateAccessCost(query: UrbanQuery): Double {
        val baseCost = basePricePerQuery * reputation
        return if (query.priority == QueryPriority.URGENT) baseCost * premiumMultiplier else baseCost
    }
    
    /**
     * Add a district/neighborhood to this city
     */
    fun addDistrict(name: String, function: String) {
        localNeurons.add(DistrictNeuron(name, function))
    }
    
    /**
     * Store knowledge in memory bank (its topic also becomes part of the derived capability features)
     */
    fun storeKnowledge(topic: String, knowledge: CityKnowledge) {
        memoryBank[topic] = knowledge
    }
    
    /**
     * Receive payment from another city
     */
    fun receivePayment(amount: Double) {
        budget += amount
    }
    
    private fun pay(city: CityAttentionHead, amount: Double) {
        if (budget >= amount) {
            budget -= amount
            city.receivePayment(amount)
        }
    }
    
    private fun canAfford(cost: Double): Boolean = budget >= cost
    
    private fun generateQuery(urbanQuery: UrbanQuery): UrbanQuery {
        return urbanQuery.copy(
            sourceCity = cityName,
            budget = budget
        )
    }
    
    private fun words(text: String): Set<String> =
        text.lowercase().split(Regex("[^\\p{L}\\p{N}]+")).filter { it.isNotEmpty() }.toSet()

    private fun searchMemoryBank(query: UrbanQuery): List<CityKnowledge> {
        val queryWords = words("${query.topic} ${query.description}")
        return memoryBank.entries.sortedBy { it.key }
            .filter { (topic, _) -> words(topic).any { it in queryWords } }
            .map { it.value }
    }
    
    private fun synthesize(responses: List<WeightedKnowledgeResponse>): String {
        val informed = responses.filter { it.knowledge.knowledge.isNotBlank() }
        if (informed.isEmpty()) return ""

        val totalWeight = informed.sumOf { it.weight }
        val weightedSolutions = informed.map { response ->
            val weight = response.weight / totalWeight
            "- ${response.city} (${(weight * 100).toInt()}%): ${response.knowledge.knowledge}"
        }
        
        return "Synthesized solution from ${informed.size} cities:\n" + weightedSolutions.joinToString("\n")
    }
    
    override fun toString(): String {
        return "CityAttentionHead(name=$cityName, spec=$specialization, budget=${budget.toInt()}, reputation=${"%.2f".format(reputation)})"
    }
}

/** Numerically stable softmax. */
internal fun softmax(scores: DoubleArray): DoubleArray {
    if (scores.isEmpty()) return scores
    val max = scores.max()
    val e = DoubleArray(scores.size) { exp(scores[it] - max) }
    val sum = e.sum()
    return DoubleArray(e.size) { e[it] / sum }
}

/**
 * Represents a district/neighborhood within a city
 */
data class DistrictNeuron(
    val name: String,
    val function: String
) {
    /** Feature vector of what this district knows: its name and function. */
    fun getKnowledgeVector(dimensions: Int = PLANETARY_FEATURE_DIM): List<Double> = textVector("$name $function", dimensions)

    /** Feature vector of what this district contributes to a solution: its function. */
    fun getSolutionVector(dimensions: Int = PLANETARY_FEATURE_DIM): List<Double> = textVector(function, dimensions)
}

/**
 * Urban query/challenge that needs solving. [features] are the problem's numeric features; when
 * null they are derived from the text ([textVector] of topic and description).
 */
data class UrbanQuery(
    val topic: String,
    val description: String,
    val priority: QueryPriority = QueryPriority.NORMAL,
    val sourceCity: String = "",
    val budget: Double = 100.0,
    val timestamp: Long = System.currentTimeMillis(),
    val features: List<Double>? = null
) {
    /** Embedding of the query's own text. */
    fun toVector(dimensions: Int = PLANETARY_FEATURE_DIM): List<Double> = textVector("$topic $description", dimensions)

    /** The problem feature vector of length [dimensions]: [features] if given, else [toVector]. */
    fun featureVector(dimensions: Int = PLANETARY_FEATURE_DIM): List<Double> {
        val explicit = features ?: return toVector(dimensions)
        require(explicit.size == dimensions) { "query features must have $dimensions values" }
        return explicit
    }
}

/** Priority of an [UrbanQuery]; [value] becomes the district query priority, and URGENT also triggers premium pricing. */
enum class QueryPriority(val value: Double) {
    LOW(0.3),
    NORMAL(0.6),
    HIGH(0.8),
    URGENT(1.0)
}

/**
 * Query vector for attention mechanism
 */
data class QueryVector(
    val district: String,
    val embedding: List<Double>,
    val priority: Double
)

/**
 * Key vector for attention mechanism
 */
data class KeyVector(
    val district: String,
    val knowledgeEmbedding: List<Double>
)

/**
 * Value vector for attention mechanism
 */
data class ValueVector(
    val district: String,
    val solutionEmbedding: List<Double>
)

/**
 * Local solution from self-attention
 */
data class LocalSolution(
    val cityName: String,
    val query: UrbanQuery,
    val solution: String,
    val cost: Double,
    val timestamp: Long,
    val districtWeights: Map<String, Double> = emptyMap()
)

/**
 * Cross-city solution from cross-attention: the query city's attention weights over the
 * contributing cities and its predicted outcome value for the query.
 */
data class CrossCitySolution(
    val queryCity: String,
    val query: UrbanQuery,
    val contributingCities: List<String>,
    val solution: String,
    val totalCost: Double,
    val timestamp: Long,
    val attentionWeights: Map<String, Double> = emptyMap(),
    val predictedValue: Double = 0.0
)

/**
 * Knowledge response from a city
 */
data class KnowledgeResponse(
    val provider: String,
    val query: UrbanQuery,
    val knowledge: String,
    val confidence: Double,
    val specialization: String
)

/**
 * Weighted knowledge response
 */
data class WeightedKnowledgeResponse(
    val city: String,
    val knowledge: KnowledgeResponse,
    val weight: Double,
    val cost: Double
)

/**
 * City knowledge stored in memory bank
 */
data class CityKnowledge(
    val topic: String,
    val content: String,
    val successRate: Double = 0.8,
    val timesUsed: Int = 0
)

/**
 * Deterministic embedding of [text]: hashed bag-of-words counts, L2-normalised. Equal texts map to
 * equal vectors and texts sharing words point in similar directions, so attention reflects content.
 */
internal fun textVector(text: String, dimensions: Int = 8): List<Double> {
    val counts = DoubleArray(dimensions)
    text.lowercase().split(Regex("[^\\p{L}\\p{N}]+")).filter { it.isNotEmpty() }.forEach { word ->
        counts[Math.floorMod(word.hashCode(), dimensions)] += 1.0
    }
    val norm = sqrt(counts.sumOf { it * it })
    return if (norm == 0.0) counts.toList() else counts.map { it / norm }
}
