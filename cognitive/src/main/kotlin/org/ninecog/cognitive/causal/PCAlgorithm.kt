package org.ninecog.cognitive.causal

/**
 * The PC algorithm (Spirtes, Glymour & Scheines) for Gaussian data, in its order-independent
 * "PC-stable" form (Colombo & Maathuis 2014).
 *
 * 1. **Skeleton.** Start from the complete undirected graph. For conditioning-set sizes
 *    l = 0, 1, 2, …: for every adjacent pair (i, j), test X_i ⫫ X_j | S for each size-l subset S of
 *    i's neighbours (snapshotted at the start of the level) without j, using the Fisher-z test of
 *    the partial correlation. If the p-value exceeds [alpha] the edge is removed and S recorded as
 *    the separating set. Stops when no pair has enough neighbours, or after [maxConditioningSize].
 *    A pair that cannot be tested (n − |S| − 3 ≤ 0) keeps its edge.
 * 2. **V-structures.** For every unshielded triple i − k − j (i, j non-adjacent) with k not in
 *    sepset(i, j), orient i → k ← j.
 * 3. **Meek rules R1–R3**, applied to a fixpoint (sufficient for a CPDAG without background
 *    knowledge): R1 a → b − c, a ≁ c ⇒ b → c; R2 a → c → b, a − b ⇒ a → b;
 *    R3 a − c → b, a − d → b, a − b, c ≁ d ⇒ a → b.
 *
 * An orientation is applied only to an edge that is still undirected and only if it does not
 * close a directed cycle, so the result is always a partially directed acyclic graph with no
 * 2-cycles; with consistent tests on faithful data it is the CPDAG of the true DAG. Conflicting
 * v-structures (possible with finite-sample test errors) are resolved first-come in variable order.
 */
internal class PCAlgorithm(
    private val data: Array<DoubleArray>,
    private val alpha: Double,
    private val maxConditioningSize: Int = Int.MAX_VALUE
) {
    private val n = data.size
    private val p = if (n == 0) 0 else data[0].size
    private val corr = CausalStatistics.correlationMatrix(data)

    /** Undirected adjacency of the skeleton (symmetric). */
    val adjacent = Array(p) { i -> BooleanArray(p) { j -> i != j } }

    /** directed[a][b] is true when the edge between a and b is oriented a → b. */
    val directed = Array(p) { BooleanArray(p) }

    /** Separating sets of removed edges, keyed by (min index, max index). */
    val sepsets = mutableMapOf<Pair<Int, Int>, List<Int>>()

    /** Number of conditional-independence tests performed. */
    var testsRun = 0
        private set

    /** Tests whose p-value was at least a factor 10 away from alpha on either side. */
    var decisiveTests = 0
        private set

    /** Run all three phases; returns this for chaining. */
    fun run(): PCAlgorithm {
        learnSkeleton()
        orientVStructures()
        applyMeekRules()
        return this
    }

    /** Partial correlation of [i] and [j] given [s], from the data's correlation matrix. */
    fun partialCorrelation(i: Int, j: Int, s: List<Int>): Double =
        CausalStatistics.partialCorrelation(corr, i, j, s)

    private fun key(i: Int, j: Int) = if (i < j) i to j else j to i

    private fun learnSkeleton() {
        var level = 0
        while (level <= maxConditioningSize) {
            val neighbours = Array(p) { i -> (0 until p).filter { adjacent[i][it] } }
            var anyTestable = false
            for (i in 0 until p) {
                for (j in 0 until p) {
                    if (i == j || !adjacent[i][j]) continue
                    val candidates = neighbours[i].filter { it != j }
                    if (candidates.size < level) continue
                    anyTestable = true
                    for (s in CausalStatistics.combinations(candidates, level)) {
                        if (!adjacent[i][j]) break
                        val r = partialCorrelation(i, j, s)
                        val pValue = CausalStatistics.fisherZPValue(r, n, s.size) ?: continue
                        testsRun++
                        if (pValue < alpha / 10 || pValue > minOf(1.0, alpha * 10)) decisiveTests++
                        if (pValue > alpha) {
                            adjacent[i][j] = false
                            adjacent[j][i] = false
                            sepsets[key(i, j)] = s
                            break
                        }
                    }
                }
            }
            if (!anyTestable) break
            level++
        }
    }

    private fun isUndirected(a: Int, b: Int) = adjacent[a][b] && !directed[a][b] && !directed[b][a]

    /** True when a directed path from [from] to [to] exists. */
    private fun reachable(from: Int, to: Int): Boolean {
        val seen = BooleanArray(p)
        val stack = ArrayDeque<Int>()
        stack.addLast(from)
        while (stack.isNotEmpty()) {
            val x = stack.removeLast()
            if (x == to) return true
            if (seen[x]) continue
            seen[x] = true
            for (y in 0 until p) if (directed[x][y] && !seen[y]) stack.addLast(y)
        }
        return false
    }

    private fun orient(a: Int, b: Int): Boolean {
        if (!isUndirected(a, b) || reachable(b, a)) return false
        directed[a][b] = true
        return true
    }

    private fun orientVStructures() {
        for (k in 0 until p) {
            val nb = (0 until p).filter { adjacent[k][it] }
            for (x in nb.indices) {
                for (y in x + 1 until nb.size) {
                    val i = nb[x]
                    val j = nb[y]
                    if (adjacent[i][j]) continue
                    val sep = sepsets[key(i, j)] ?: continue
                    if (k in sep) continue
                    // Orient both arms only if neither is already pointing away from k
                    if (directed[k][i] || directed[k][j]) continue
                    if (!directed[i][k]) orient(i, k)
                    if (!directed[j][k]) orient(j, k)
                }
            }
        }
    }

    private fun applyMeekRules() {
        var changed = true
        while (changed) {
            changed = false
            for (a in 0 until p) for (b in 0 until p) {
                if (a == b || !isUndirected(a, b)) continue
                val rule1 = (0 until p).any { c -> c != b && directed[c][a] && !adjacent[c][b] }
                val rule2 = (0 until p).any { c -> directed[a][c] && directed[c][b] }
                val rule3 = run {
                    val cs = (0 until p).filter { c -> c != b && isUndirected(a, c) && directed[c][b] }
                    cs.indices.any { x -> (x + 1 until cs.size).any { y -> !adjacent[cs[x]][cs[y]] } }
                }
                if ((rule1 || rule2 || rule3) && orient(a, b)) changed = true
            }
        }
    }

    /**
     * A DAG in the equivalence class of the result, by Dor & Tarsi's extension: repeatedly remove a
     * node x with no outgoing directed edge whose undirected neighbours are adjacent to all of x's
     * other neighbours, orienting its undirected edges into x. Returns parents per node index.
     * Falls back to orienting along a topological order of the directed part when no such node
     * exists (only possible when finite-sample errors left an inconsistent pattern).
     */
    fun consistentExtension(): List<List<Int>> = extendToDag(p, adjacent, directed)

    /** Static helpers shared with graph-based model construction. */
    companion object {
        /** See [consistentExtension]; works on any acyclic partially directed graph. */
        fun extendToDag(p: Int, adjacent: Array<BooleanArray>, directed: Array<BooleanArray>): List<List<Int>> {
            val dir = Array(p) { a -> BooleanArray(p) { b -> directed[a][b] } }
            val remaining = (0 until p).toMutableSet()
            fun undirected(a: Int, b: Int) = adjacent[a][b] && !dir[a][b] && !dir[b][a]
            while (remaining.isNotEmpty()) {
                val sinks = remaining.sorted().filter { x -> remaining.none { y -> dir[x][y] } }
                require(sinks.isNotEmpty()) { "the directed edges contain a cycle" }
                val x = sinks.firstOrNull { x ->
                    val neighbours = remaining.filter { y -> y != x && adjacent[x][y] }
                    neighbours.filter { undirected(x, it) }.all { y ->
                        neighbours.all { z -> z == y || adjacent[y][z] }
                    }
                } ?: sinks.first()
                remaining.filter { y -> undirected(x, y) }.forEach { y -> dir[y][x] = true }
                remaining.remove(x)
            }
            return (0 until p).map { child -> (0 until p).filter { parent -> dir[parent][child] } }
        }
    }
}
