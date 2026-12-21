package org.ninecog.cognitive.causal

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.sqrt

/**
 * Numerical helpers for the causal engine: sample statistics, Fisher-z conditional-independence
 * tests and small dense linear algebra. All functions are deterministic.
 */
internal object CausalStatistics {

    /** Relative diagonal ridge used to invert numerically singular matrices (e.g. perfectly collinear data). */
    const val RIDGE = 1e-10

    /** Largest |r| used in the Fisher transform, so perfectly correlated data gives a finite z. */
    private const val MAX_ABS_CORRELATION = 1.0 - 1e-12

    /** Pearson correlation matrix of the columns of [data] (n rows by p columns); 0 for a constant column. */
    fun correlationMatrix(data: Array<DoubleArray>): Array<DoubleArray> {
        val n = data.size
        val p = if (n == 0) 0 else data[0].size
        val means = DoubleArray(p) { j -> data.sumOf { it[j] } / n }
        val cov = Array(p) { DoubleArray(p) }
        for (row in data) {
            for (a in 0 until p) {
                val da = row[a] - means[a]
                for (b in a until p) cov[a][b] += da * (row[b] - means[b])
            }
        }
        val corr = Array(p) { DoubleArray(p) }
        for (a in 0 until p) {
            for (b in a until p) {
                val denom = sqrt(cov[a][a] * cov[b][b])
                val r = when {
                    a == b -> 1.0
                    denom <= 1e-300 -> 0.0
                    else -> (cov[a][b] / denom).coerceIn(-1.0, 1.0)
                }
                corr[a][b] = r
                corr[b][a] = r
            }
        }
        return corr
    }

    /**
     * Partial correlation of variables [i] and [j] given [conditioning], from the correlation
     * matrix [corr]: −P_ij / sqrt(P_ii P_jj) where P is the inverse of the correlation submatrix
     * over {i, j} ∪ conditioning.
     */
    fun partialCorrelation(corr: Array<DoubleArray>, i: Int, j: Int, conditioning: List<Int>): Double {
        if (conditioning.isEmpty()) return corr[i][j]
        val index = listOf(i, j) + conditioning
        val sub = Array(index.size) { a -> DoubleArray(index.size) { b -> corr[index[a]][index[b]] } }
        val precision = invert(sub)
        val denom = sqrt(precision[0][0] * precision[1][1])
        if (!(denom > 0.0) || !denom.isFinite()) return 0.0
        return (-precision[0][1] / denom).coerceIn(-1.0, 1.0)
    }

    /**
     * Two-sided p-value of the Fisher-z test of zero partial correlation [r] with [n] samples and
     * [conditioningSize] conditioning variables, or null when n − |S| − 3 ≤ 0 (too few samples to test).
     */
    fun fisherZPValue(r: Double, n: Int, conditioningSize: Int): Double? {
        val dof = n - conditioningSize - 3
        if (dof <= 0) return null
        val clipped = r.coerceIn(-MAX_ABS_CORRELATION, MAX_ABS_CORRELATION)
        val z = 0.5 * ln((1 + clipped) / (1 - clipped)) * sqrt(dof.toDouble())
        return erfc(abs(z) / sqrt(2.0)).coerceIn(0.0, 1.0)
    }

    /** Complementary error function (Numerical Recipes erfcc; fractional error below 1.2e-7). */
    fun erfc(x: Double): Double {
        val z = abs(x)
        val t = 1.0 / (1.0 + 0.5 * z)
        val ans = t * exp(
            -z * z - 1.26551223 + t * (1.00002368 + t * (0.37409196 + t * (0.09678418 +
                t * (-0.18628806 + t * (0.27886807 + t * (-1.13520398 + t * (1.48851587 +
                t * (-0.82215223 + t * 0.17087277))))))))
        )
        return if (x >= 0) ans else 2.0 - ans
    }

    /**
     * Inverse of the square matrix [m] by Gauss-Jordan elimination with partial pivoting. A
     * (numerically) singular matrix, e.g. from perfectly collinear data, is inverted after adding
     * [RIDGE] times its mean diagonal magnitude to the diagonal.
     */
    fun invert(m: Array<DoubleArray>): Array<DoubleArray> {
        gaussJordan(m, 0.0)?.let { return it }
        val scale = maxOf(1e-300, m.indices.sumOf { abs(m[it][it]) } / maxOf(1, m.size))
        return gaussJordan(m, RIDGE * scale) ?: throw IllegalArgumentException("matrix is singular")
    }

    private fun gaussJordan(m: Array<DoubleArray>, ridge: Double): Array<DoubleArray>? {
        val size = m.size
        val maxAbs = m.maxOfOrNull { row -> row.maxOfOrNull { abs(it) } ?: 0.0 } ?: 0.0
        val a = Array(size) { r -> DoubleArray(2 * size) { c -> if (c < size) m[r][c] + (if (r == c) ridge else 0.0) else if (c - size == r) 1.0 else 0.0 } }
        for (col in 0 until size) {
            var pivot = col
            for (r in col + 1 until size) if (abs(a[r][col]) > abs(a[pivot][col])) pivot = r
            if (pivot != col) {
                val tmp = a[pivot]; a[pivot] = a[col]; a[col] = tmp
            }
            val pv = a[col][col]
            if (abs(pv) <= 1e-12 * maxOf(maxAbs, 1e-300)) return null
            for (c in 0 until 2 * size) a[col][c] /= pv
            for (r in 0 until size) {
                if (r == col) continue
                val f = a[r][col]
                if (f == 0.0) continue
                for (c in 0 until 2 * size) a[r][c] -= f * a[col][c]
            }
        }
        return Array(size) { r -> DoubleArray(size) { c -> a[r][c + size] } }
    }

    /** Solution x of [m] x = [b] (via [invert]). */
    fun solve(m: Array<DoubleArray>, b: DoubleArray): DoubleArray {
        val inv = invert(m)
        return DoubleArray(b.size) { r -> inv[r].indices.sumOf { c -> inv[r][c] * b[c] } }
    }

    /** All size-[k] subsets of [items], in lexicographic order of positions. */
    fun <T> combinations(items: List<T>, k: Int): List<List<T>> {
        if (k == 0) return listOf(emptyList())
        if (k > items.size) return emptyList()
        val result = mutableListOf<List<T>>()
        fun build(start: Int, current: MutableList<T>) {
            if (current.size == k) {
                result += current.toList()
                return
            }
            for (idx in start until items.size) {
                current += items[idx]
                build(idx + 1, current)
                current.removeAt(current.size - 1)
            }
        }
        build(0, mutableListOf())
        return result
    }
}
