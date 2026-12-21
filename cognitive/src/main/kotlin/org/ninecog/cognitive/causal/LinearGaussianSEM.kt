package org.ninecog.cognitive.causal

import kotlin.math.sqrt

/**
 * A linear-Gaussian structural equation model over a DAG:
 *
 *     X_i = intercept_i + Σ_{p ∈ parents(i)} coefficient(p, i) · X_p + U_i,   U_i ~ N(0, noiseVariance_i)
 *
 * with mutually independent exogenous noise terms U_i. [variables] lists the variables in a
 * topological order (every parent before its children).
 *
 * The model answers all three rungs of Pearl's hierarchy exactly and deterministically through
 * [predict], which returns posterior means and standard deviations:
 * - observation: E[X | evidence] (no interventions);
 * - intervention: E[X | do(interventions)] (no evidence);
 * - counterfactual: evidence describes the factual unit and interventions the hypothetical. The
 *   three steps are **abduction** (the posterior of the noise U given the evidence, which is
 *   Gaussian with closed-form mean and covariance; with every variable observed it is the exact
 *   residual vector), **action** (the equations of intervened variables are replaced by
 *   constants), and **prediction** (the modified equations are evaluated in topological order
 *   with the abducted noise).
 */
data class LinearGaussianSEM(
    val variables: List<String>,
    val parents: Map<String, List<String>>,
    val coefficients: Map<Pair<String, String>, Double>,
    val intercepts: Map<String, Double>,
    val noiseVariances: Map<String, Double>
) {
    init {
        val position = variables.withIndex().associate { it.value to it.index }
        require(position.size == variables.size) { "duplicate variable names" }
        parents.forEach { (child, ps) ->
            val c = position[child] ?: throw IllegalArgumentException("unknown variable $child")
            ps.forEach { parent ->
                val pp = position[parent] ?: throw IllegalArgumentException("unknown parent $parent")
                require(pp < c) { "variables are not in topological order: $parent must precede $child" }
            }
        }
    }

    private val index: Map<String, Int> = variables.withIndex().associate { it.value to it.index }

    /** Structural coefficient of [parent] in [child]'s equation (0 when it is not a parent). */
    fun coefficient(parent: String, child: String): Double = coefficients[parent to child] ?: 0.0

    /**
     * Evaluate the structural equations in topological order with the given exogenous [noise]
     * (missing terms are 0) and with intervened variables fixed to [interventions].
     */
    fun evaluate(noise: Map<String, Double>, interventions: Map<String, Double> = emptyMap()): Map<String, Double> {
        val values = LinkedHashMap<String, Double>()
        for (v in variables) {
            values[v] = interventions[v] ?: ((intercepts[v] ?: 0.0) +
                (parents[v] ?: emptyList()).sumOf { p -> coefficient(p, v) * values.getValue(p) } +
                (noise[v] ?: 0.0))
        }
        return values
    }

    /**
     * Abduction: posterior mean of each exogenous noise term given the observed [evidence]
     * (unobserved terms are pulled toward 0 according to their prior variances).
     */
    fun abduceNoise(evidence: Map<String, Double>): Map<String, Double> {
        val (mean, _) = noisePosterior(evidence)
        return variables.withIndex().associate { (i, v) -> v to mean[i] }
    }

    /**
     * Posterior mean and standard deviation of every variable in the world where [interventions]
     * are applied to a unit about which [evidence] was observed (see the class description). Both
     * maps may be empty. Intervened variables are returned with their set value and zero
     * deviation.
     */
    fun predict(
        evidence: Map<String, Double> = emptyMap(),
        interventions: Map<String, Double> = emptyMap()
    ): Prediction {
        evidence.keys.forEach { require(it in index) { "unknown evidence variable $it" } }
        interventions.keys.forEach { require(it in index) { "unknown intervention variable $it" } }
        val (noiseMean, noiseCov) = noisePosterior(evidence)
        val (offset, loading) = affineForm(interventions)
        val p = variables.size
        val means = LinkedHashMap<String, Double>()
        val deviations = LinkedHashMap<String, Double>()
        for ((i, v) in variables.withIndex()) {
            var mean = offset[i]
            for (k in 0 until p) mean += loading[i][k] * noiseMean[k]
            var variance = 0.0
            for (a in 0 until p) {
                if (loading[i][a] == 0.0) continue
                for (b in 0 until p) variance += loading[i][a] * noiseCov[a][b] * loading[i][b]
            }
            means[v] = mean
            deviations[v] = sqrt(variance.coerceAtLeast(0.0))
        }
        return Prediction(means, deviations)
    }

    /**
     * Each variable as an affine function of the noise vector under [interventions]:
     * X = offset + loading · U.
     */
    private fun affineForm(interventions: Map<String, Double>): Pair<DoubleArray, Array<DoubleArray>> {
        val p = variables.size
        val offset = DoubleArray(p)
        val loading = Array(p) { DoubleArray(p) }
        for ((i, v) in variables.withIndex()) {
            val fixed = interventions[v]
            if (fixed != null) {
                offset[i] = fixed
                continue
            }
            offset[i] = intercepts[v] ?: 0.0
            loading[i][i] = 1.0
            for (parent in parents[v] ?: emptyList()) {
                val j = index.getValue(parent)
                val b = coefficient(parent, v)
                offset[i] += b * offset[j]
                for (k in 0 until p) loading[i][k] += b * loading[j][k]
            }
        }
        return offset to loading
    }

    /** Gaussian posterior (mean, covariance) of the noise vector given [evidence]. */
    private fun noisePosterior(evidence: Map<String, Double>): Pair<DoubleArray, Array<DoubleArray>> {
        val p = variables.size
        val prior = DoubleArray(p) { i -> (noiseVariances[variables[i]] ?: 0.0).coerceAtLeast(0.0) }
        val priorCov = Array(p) { a -> DoubleArray(p) { b -> if (a == b) prior[a] else 0.0 } }
        if (evidence.isEmpty()) return DoubleArray(p) to priorCov

        val (offset, loading) = affineForm(emptyMap())
        val observed = variables.withIndex().filter { it.value in evidence }.map { it.index }
        val m = observed.size
        // S = L_O D L_O^T, residual r = x_O − offset_O
        val s = Array(m) { a -> DoubleArray(m) { b -> (0 until p).sumOf { k -> loading[observed[a]][k] * prior[k] * loading[observed[b]][k] } } }
        val residual = DoubleArray(m) { a -> evidence.getValue(variables[observed[a]]) - offset[observed[a]] }
        val sInv = CausalStatistics.invert(s)
        // Gain K = D L_O^T S^-1 (p by m)
        val gain = Array(p) { k -> DoubleArray(m) { b -> (0 until m).sumOf { a -> prior[k] * loading[observed[a]][k] * sInv[a][b] } } }
        val mean = DoubleArray(p) { k -> (0 until m).sumOf { b -> gain[k][b] * residual[b] } }
        val cov = Array(p) { a ->
            DoubleArray(p) { b ->
                priorCov[a][b] - (0 until m).sumOf { c -> gain[a][c] * loading[observed[c]][b] * prior[b] }
            }
        }
        return mean to cov
    }

    /** Posterior means and standard deviations returned by [predict], keyed by variable. */
    data class Prediction(
        val means: Map<String, Double>,
        val standardDeviations: Map<String, Double>
    )

    /** Model construction. */
    companion object {
        /**
         * Fit intercepts, coefficients and noise variances by ordinary least squares of each
         * variable on its parents in [dagParents] (child → parents, which must form a DAG over
         * [variables]), using the rows of [data] (one column per entry of [variables]). The
         * noise variance is the residual mean square with n − (parents + 1) degrees of freedom.
         */
        fun fit(
            variables: List<String>,
            dagParents: Map<String, List<String>>,
            data: Array<DoubleArray>
        ): LinearGaussianSEM {
            val col = variables.withIndex().associate { it.value to it.index }
            val order = topologicalOrder(variables, dagParents)
            val n = data.size
            require(n > 0) { "no data to fit" }
            val coefficients = mutableMapOf<Pair<String, String>, Double>()
            val intercepts = mutableMapOf<String, Double>()
            val noise = mutableMapOf<String, Double>()
            for (v in order) {
                val ps = dagParents[v] ?: emptyList()
                val y = DoubleArray(n) { r -> data[r][col.getValue(v)] }
                val k = ps.size + 1
                val design = Array(n) { r -> DoubleArray(k) { c -> if (c == 0) 1.0 else data[r][col.getValue(ps[c - 1])] } }
                val xtx = Array(k) { a -> DoubleArray(k) { b -> (0 until n).sumOf { r -> design[r][a] * design[r][b] } } }
                val xty = DoubleArray(k) { a -> (0 until n).sumOf { r -> design[r][a] * y[r] } }
                val beta = CausalStatistics.solve(xtx, xty)
                intercepts[v] = beta[0]
                ps.forEachIndexed { idx, parent -> coefficients[parent to v] = beta[idx + 1] }
                val rss = (0 until n).sumOf { r ->
                    val fitted = (0 until k).sumOf { c -> design[r][c] * beta[c] }
                    (y[r] - fitted) * (y[r] - fitted)
                }
                noise[v] = rss / maxOf(1, n - k)
            }
            return LinearGaussianSEM(order, order.associateWith { dagParents[it] ?: emptyList() }, coefficients, intercepts, noise)
        }

        /** [variables] ordered so that every parent precedes its children (ties in the given order). */
        fun topologicalOrder(variables: List<String>, parents: Map<String, List<String>>): List<String> {
            val remaining = variables.toMutableList()
            val placed = LinkedHashSet<String>()
            while (remaining.isNotEmpty()) {
                val next = remaining.firstOrNull { v -> (parents[v] ?: emptyList()).all { it in placed } }
                    ?: throw IllegalArgumentException("the causal graph has a directed cycle")
                placed += next
                remaining -= next
            }
            return placed.toList()
        }
    }
}
