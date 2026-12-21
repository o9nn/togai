package org.ninecog.cognitive.causal

import org.ninecog.cognitive.hypergraph.Hypergraph
import org.ninecog.cognitive.hypergraph.Atom
import org.ninecog.cognitive.hypergraph.AtomType
import org.ninecog.cognitive.hypergraph.HyperLink
import org.ninecog.cognitive.hypergraph.LinkType
import org.ninecog.cognitive.hypergraph.TruthValue
import kotlin.math.abs

/**
 * Causal discovery, intervention and counterfactual reasoning over continuous variables, following
 * Pearl's causal hierarchy:
 * - Level 1, association: E[Y | X = x], from [LinearGaussianSEM.predict] with evidence only;
 * - Level 2, intervention: E[Y | do(X = x)], [simulateIntervention];
 * - Level 3, counterfactuals: E[Y_{X=x} | observed unit], [counterfactualReasoning].
 *
 * Structure is learned with the PC algorithm (Fisher-z partial-correlation tests, see
 * [PCAlgorithm]) and quantified with a linear-Gaussian structural equation model fitted by least
 * squares ([LinearGaussianSEM]). Everything is deterministic. The modelling assumptions are the
 * usual ones for these methods: linear relations, Gaussian independent noise, no hidden
 * confounders (causal sufficiency) and faithfulness. Observational data identifies the DAG only
 * up to its Markov equivalence class, so edges PC cannot orient are reported as undirected.
 */
class CausalReasoningEngine(
    private val hypergraph: Hypergraph
) {
    
    /**
     * A causal graph: [edges] are directed (cause → effects), [undirectedEdges] are adjacencies
     * whose direction the data could not determine (each pair stored once, names in sorted order),
     * so a discovered graph is a CPDAG. [strengths] holds the linear structural coefficient of
     * each edge keyed (parent, child); for an undirected edge it is keyed in the orientation the
     * fitted model chose. [confidence] is a reliability score in 0..1.
     */
    data class CausalGraph(
        val nodes: Set<String>,
        val edges: Map<String, Set<String>>, // cause -> effects
        val strengths: Map<Pair<String, String>, Float>,
        val confidence: Float = 1.0f,
        val undirectedEdges: Set<Pair<String, String>> = emptySet()
    )
    
    /**
     * Result of counterfactual reasoning: [predictedOutcome] is the counterfactual mean of
     * [query] and [predictedStdDev] its posterior standard deviation (0 when the observed unit
     * determines it exactly). [factualValues] are the abducted factual-world means.
     * [alternativeWorlds] holds the single counterfactual world (all variables' counterfactual
     * means, probability 1). [confidence] is the graph's confidence / (1 + predictedStdDev).
     */
    data class CounterfactualResult(
        val query: String,
        val intervention: Map<String, Float>,
        val predictedOutcome: Float,
        val confidence: Float,
        val alternativeWorlds: List<AlternativeWorld>,
        val predictedStdDev: Float = 0f,
        val factualValues: Map<String, Float> = emptyMap()
    )
    
    /**
     * A possible world: every variable's value and the world's probability.
     */
    data class AlternativeWorld(
        val worldId: String,
        val values: Map<String, Float>,
        val probability: Float
    )
    
    /**
     * Result of causal discovery: the CPDAG ([graph]), the linear-Gaussian model fitted on a DAG
     * of its equivalence class ([model], null when there were too few complete rows to fit), and
     * counts. [discoveredCauses] / [discoveredEffects] count distinct sources / targets of
     * directed edges. [reliability] is the fraction of independence tests whose p-value was at
     * least a factor 10 away from the significance level (decisive decisions), 0 when no test
     * could be run; it is a heuristic, not a probability.
     */
    data class CausalDiscoveryResult(
        val graph: CausalGraph,
        val discoveredCauses: Int,
        val discoveredEffects: Int,
        val reliability: Float,
        val executionTime: Long,
        val model: LinearGaussianSEM? = null,
        val sampleSize: Int = 0,
        val independenceTests: Int = 0
    )
    
    /**
     * Result of an intervention do([targetVariable] = [interventionValue]): [predictedValues] are
     * the interventional means of every variable; [predictedEffects] the change of each
     * descendant's mean relative to the model without intervention (E[Y | do(x)] − E[Y]);
     * [totalCausalEffect] the sum of those changes; [causalPathways] the directed paths from the
     * target with the product of their coefficients.
     */
    data class InterventionResult(
        val targetVariable: String,
        val interventionValue: Float,
        val predictedEffects: Map<String, Float>,
        val causalPathways: List<CausalPathway>,
        val totalCausalEffect: Float,
        val predictedValues: Map<String, Float> = emptyMap()
    )
    
    /**
     * A directed path from cause to effect; [strength] is the product of the path's structural
     * coefficients (its contribution to the total effect) and [directness] 1 / path length.
     */
    data class CausalPathway(
        val path: List<String>,
        val strength: Float,
        val directness: Float
    )
    
    /**
     * Discover causal structure from [observations] with the PC algorithm.
     *
     * Variables are the keys of the first observation; rows missing any of them are dropped.
     * Each conditional-independence test is a Fisher-z test of the partial correlation, and an
     * edge is removed when its p-value exceeds [significanceLevel]. [maxConditioningSize] bounds
     * the size of conditioning sets. The resulting CPDAG has no directed cycles and no 2-cycles;
     * a linear-Gaussian SEM is then fitted on a DAG extension of it.
     */
    fun discoverCausalStructure(
        observations: List<Map<String, Float>>,
        significanceLevel: Float = 0.05f,
        maxConditioningSize: Int = Int.MAX_VALUE
    ): CausalDiscoveryResult {
        val startTime = System.currentTimeMillis()
        
        if (observations.isEmpty()) {
            return CausalDiscoveryResult(
                graph = CausalGraph(emptySet(), emptyMap(), emptyMap(), 0.0f),
                discoveredCauses = 0,
                discoveredEffects = 0,
                reliability = 0.0f,
                executionTime = System.currentTimeMillis() - startTime
            )
        }
        
        val variables = observations.first().keys.sorted()
        val rows = observations.filter { row -> variables.all { it in row } }
        val data = Array(rows.size) { r -> DoubleArray(variables.size) { c -> rows[r].getValue(variables[c]).toDouble() } }

        val pc = PCAlgorithm(data, significanceLevel.toDouble(), maxConditioningSize).run()
        val reliability = if (pc.testsRun == 0) 0f else pc.decisiveTests.toFloat() / pc.testsRun

        val parentsIdx = pc.consistentExtension()
        val dagParents = variables.indices.associate { c -> variables[c] to parentsIdx[c].map { variables[it] } }
        val model = if (rows.isNotEmpty()) LinearGaussianSEM.fit(variables, dagParents, data) else null

        val edges = mutableMapOf<String, MutableSet<String>>()
        val undirected = mutableSetOf<Pair<String, String>>()
        val strengths = mutableMapOf<Pair<String, String>, Float>()
        for (a in variables.indices) for (b in variables.indices) {
            if (!pc.adjacent[a][b]) continue
            when {
                pc.directed[a][b] -> edges.getOrPut(variables[a]) { mutableSetOf() }.add(variables[b])
                !pc.directed[b][a] && a < b -> undirected += variables[a] to variables[b]
            }
        }
        dagParents.forEach { (child, ps) ->
            ps.forEach { parent -> strengths[parent to child] = (model?.coefficient(parent, child) ?: 0.0).toFloat() }
        }

        val graph = CausalGraph(
            nodes = variables.toSet(),
            edges = edges.mapValues { it.value.toSet() },
            strengths = strengths,
            confidence = reliability,
            undirectedEdges = undirected
        )
        
        return CausalDiscoveryResult(
            graph = graph,
            discoveredCauses = edges.keys.size,
            discoveredEffects = edges.values.flatten().toSet().size,
            reliability = reliability,
            executionTime = System.currentTimeMillis() - startTime,
            model = model,
            sampleSize = rows.size,
            independenceTests = pc.testsRun
        )
    }

    /**
     * Fit a linear-Gaussian SEM with the structure of [causalGraph] (undirected edges oriented by
     * a consistent DAG extension) to [observations] by least squares.
     */
    fun fitStructuralModel(causalGraph: CausalGraph, observations: List<Map<String, Float>>): LinearGaussianSEM {
        val variables = causalGraph.nodes.sorted()
        val rows = observations.filter { row -> variables.all { it in row } }
        val data = Array(rows.size) { r -> DoubleArray(variables.size) { c -> rows[r].getValue(variables[c]).toDouble() } }
        return LinearGaussianSEM.fit(variables, dagParentsOf(causalGraph), data)
    }

    /**
     * The SEM a graph defines on its own: [CausalGraph.strengths] as structural coefficients,
     * zero intercepts and [noiseVariance] for every noise term. Use [fitStructuralModel] when data
     * is available. Throws IllegalArgumentException when an edge has no strength or the directed
     * edges contain a cycle.
     */
    fun structuralModelOf(causalGraph: CausalGraph, noiseVariance: Double = 1.0): LinearGaussianSEM {
        val variables = causalGraph.nodes.sorted()
        val dagParents = dagParentsOf(causalGraph)
        val coefficients = mutableMapOf<Pair<String, String>, Double>()
        dagParents.forEach { (child, ps) ->
            ps.forEach { parent ->
                val strength = causalGraph.strengths[parent to child] ?: causalGraph.strengths[child to parent]
                    ?: throw IllegalArgumentException("no strength for edge $parent -> $child")
                coefficients[parent to child] = strength.toDouble()
            }
        }
        val order = LinearGaussianSEM.topologicalOrder(variables, dagParents)
        return LinearGaussianSEM(
            variables = order,
            parents = order.associateWith { dagParents[it] ?: emptyList() },
            coefficients = coefficients,
            intercepts = order.associateWith { 0.0 },
            noiseVariances = order.associateWith { noiseVariance }
        )
    }

    /** Parents of each node in a DAG extension of [graph] (directed edges kept, undirected ones oriented consistently). */
    private fun dagParentsOf(graph: CausalGraph): Map<String, List<String>> {
        val variables = (graph.nodes + graph.edges.keys + graph.edges.values.flatten() +
            graph.undirectedEdges.flatMap { listOf(it.first, it.second) }).sorted()
        val idx = variables.withIndex().associate { it.value to it.index }
        val p = variables.size
        val adjacent = Array(p) { BooleanArray(p) }
        val directed = Array(p) { BooleanArray(p) }
        graph.edges.forEach { (cause, effects) ->
            effects.forEach { effect ->
                val a = idx.getValue(cause)
                val b = idx.getValue(effect)
                require(!directed[b][a]) { "edges $cause -> $effect and $effect -> $cause form a 2-cycle" }
                adjacent[a][b] = true; adjacent[b][a] = true; directed[a][b] = true
            }
        }
        graph.undirectedEdges.forEach { (x, y) ->
            val a = idx.getValue(x)
            val b = idx.getValue(y)
            adjacent[a][b] = true; adjacent[b][a] = true
        }
        val parents = PCAlgorithm.extendToDag(p, adjacent, directed)
        return variables.indices.associate { c -> variables[c] to parents[c].map { variables[it] } }
    }
    
    /**
     * Counterfactual "what would [query] have been under [intervention]?" for a unit in which
     * [observed] values were seen, using the SEM [structuralModelOf] builds from [causalGraph]
     * (coefficients from its strengths). With an empty [observed] there is no unit to abduct
     * from and the answer is the interventional mean E[query | do(intervention)].
     */
    fun counterfactualReasoning(
        causalGraph: CausalGraph,
        intervention: Map<String, Float>,
        query: String,
        observed: Map<String, Float> = emptyMap()
    ): CounterfactualResult {
        val result = counterfactualReasoning(structuralModelOf(causalGraph), observed, intervention, query)
        return result.copy(confidence = (causalGraph.confidence / (1f + result.predictedStdDev)).coerceIn(0f, 1f))
    }

    /**
     * Counterfactual with an explicit (typically fitted) [model]: abduction of the exogenous noise
     * from [observed], action do([intervention]), prediction of [query] in topological order. The
     * result is exact for the model and deterministic; [CounterfactualResult.confidence] is
     * 1 / (1 + posterior standard deviation of the query).
     */
    fun counterfactualReasoning(
        model: LinearGaussianSEM,
        observed: Map<String, Float>,
        intervention: Map<String, Float>,
        query: String
    ): CounterfactualResult {
        require(query in model.variables) { "unknown query variable $query" }
        val evidence = observed.mapValues { it.value.toDouble() }
        val factual = model.predict(evidence = evidence)
        val counterfactual = model.predict(evidence = evidence, interventions = intervention.mapValues { it.value.toDouble() })
        val sd = counterfactual.standardDeviations.getValue(query).toFloat()
        return CounterfactualResult(
            query = query,
            intervention = intervention,
            predictedOutcome = counterfactual.means.getValue(query).toFloat(),
            confidence = 1f / (1f + sd),
            alternativeWorlds = listOf(
                AlternativeWorld(
                    worldId = "world_counterfactual",
                    values = counterfactual.means.mapValues { it.value.toFloat() },
                    probability = 1.0f
                )
            ),
            predictedStdDev = sd,
            factualValues = factual.means.mapValues { it.value.toFloat() }
        )
    }
    
    /**
     * Intervention do([targetVariable] = [interventionValue]) on the SEM [structuralModelOf]
     * builds from [causalGraph].
     */
    fun simulateIntervention(
        causalGraph: CausalGraph,
        targetVariable: String,
        interventionValue: Float
    ): InterventionResult = simulateIntervention(structuralModelOf(causalGraph), targetVariable, interventionValue)

    /**
     * Intervention do([targetVariable] = [interventionValue]) on [model]: the target's equation
     * is replaced by the constant and the others are evaluated in topological order (see
     * [InterventionResult] for the fields).
     */
    fun simulateIntervention(
        model: LinearGaussianSEM,
        targetVariable: String,
        interventionValue: Float
    ): InterventionResult {
        require(targetVariable in model.variables) { "unknown variable $targetVariable" }
        val baseline = model.predict().means
        val intervened = model.predict(interventions = mapOf(targetVariable to interventionValue.toDouble())).means
        val pathways = findCausalPathways(model, targetVariable)
        val descendants = pathways.map { it.path.last() }.toSet()
        val predictedEffects = descendants.associateWith { (intervened.getValue(it) - baseline.getValue(it)).toFloat() }
        return InterventionResult(
            targetVariable = targetVariable,
            interventionValue = interventionValue,
            predictedEffects = predictedEffects,
            causalPathways = pathways,
            totalCausalEffect = predictedEffects.values.sum(),
            predictedValues = intervened.mapValues { it.value.toFloat() }
        )
    }
    
    /**
     * All directed paths of length ≥ 1 from [source] in [model], with coefficient products.
     */
    private fun findCausalPathways(
        model: LinearGaussianSEM,
        source: String,
        maxDepth: Int = 8
    ): List<CausalPathway> {
        val children = model.variables.associateWith { v -> model.variables.filter { c -> v in (model.parents[c] ?: emptyList()) } }
        val pathways = mutableListOf<CausalPathway>()
        
        fun dfs(current: String, path: List<String>, strength: Double, depth: Int) {
            if (depth >= maxDepth) return
            children[current]?.forEach { next ->
                val newPath = path + next
                val newStrength = strength * model.coefficient(current, next)
                pathways.add(
                    CausalPathway(
                        path = newPath,
                        strength = newStrength.toFloat(),
                        directness = 1.0f / newPath.size
                    )
                )
                dfs(next, newPath, newStrength, depth + 1)
            }
        }
        
        dfs(source, listOf(source), 1.0, 0)
        return pathways
    }
    
    /**
     * Add [causalGraph] to the hypergraph: a CONCEPT atom per node, and per directed edge an
     * EVALUATION atom "causes" plus an EVALUATION link from cause to effect concept, both with
     * strength |coefficient| clipped to 0..1. Returns the number of atoms added.
     */
    fun integrateCausalKnowledge(
        causalGraph: CausalGraph,
        namespace: String = "causal"
    ): Int {
        var addedAtoms = 0
        
        // Add nodes as concept atoms
        causalGraph.nodes.forEach { node ->
            val atom = Atom(
                id = "$namespace:concept:$node",
                type = AtomType.CONCEPT,
                name = node,
                truthValue = TruthValue(strength = 1.0f, confidence = causalGraph.confidence.coerceIn(0f, 1f))
            )
            if (hypergraph.addAtom(atom)) {
                addedAtoms++
            }
        }
        
        // Add causal relationships as evaluation links
        causalGraph.edges.forEach { (cause, effects) ->
            effects.forEach { effect ->
                // Truth strength is the coefficient's magnitude, clipped to 0..1
                val strength = abs(causalGraph.strengths[Pair(cause, effect)] ?: 0f).coerceIn(0f, 1f)
                val atom = Atom(
                    id = "$namespace:causes:$cause:$effect",
                    type = AtomType.EVALUATION,
                    name = "causes",
                    truthValue = TruthValue(strength = strength, confidence = causalGraph.confidence.coerceIn(0f, 1f))
                )
                if (hypergraph.addAtom(atom)) {
                    addedAtoms++
                }
                hypergraph.addLink(
                    HyperLink(
                        id = "$namespace:causes-link:$cause:$effect",
                        type = LinkType.EVALUATION,
                        targets = listOf("$namespace:concept:$cause", "$namespace:concept:$effect"),
                        strength = strength
                    )
                )
            }
        }
        
        return addedAtoms
    }
}
