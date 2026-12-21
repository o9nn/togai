package org.ninecog.cognitive.hypergraph

/**
 * Memoising read layer over a [Hypergraph].
 *
 * Results of the type index, per-atom connectivity and mesh-connectivity queries are cached and
 * returned unchanged until the graph is mutated. Every entry records the graph's
 * [Hypergraph.version] at the time it was computed; when a read sees a different version (any
 * add, remove, update or repair happened since, whether through this class or directly on the
 * graph) all caches are dropped and the result is recomputed. A cached result is therefore always
 * identical to what the uncached call would return now.
 *
 * Each cache holds at most [maxCacheSize] entries; beyond that the least recently inserted entry is
 * evicted. Hits and misses are counted, so [getCacheStats] reports a measured hit rate.
 * [maxHistorySize] is accepted for API compatibility and is not used. Not thread-safe, like
 * [Hypergraph] itself.
 */
class HypergraphOptimizations(
    private val hypergraph: Hypergraph,
    private val maxCacheSize: Int = 1000,
    @Suppress("unused") private val maxHistorySize: Int = 5000
) {

    private val atomListCache = boundedCache<AtomType, List<Atom>>()
    private val connectivityCache = boundedCache<String, List<Atom>>()
    private val meshCache = boundedCache<Float, MeshConnectivityResult>()

    /** Graph version the cached entries were computed against. */
    private var cachedVersion = hypergraph.version
    private var hits = 0L
    private var misses = 0L

    private fun <K, V> boundedCache(): LinkedHashMap<K, V> =
        object : LinkedHashMap<K, V>() {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<K, V>?): Boolean =
                size > maxCacheSize
        }

    /** Drops every cache when the graph changed since the entries were computed. */
    private fun validate() {
        val current = hypergraph.version
        if (current != cachedVersion) {
            atomListCache.clear()
            connectivityCache.clear()
            meshCache.clear()
            cachedVersion = current
        }
    }

    private inline fun <K, V> cached(cache: MutableMap<K, V>, key: K, compute: () -> V): V {
        validate()
        cache[key]?.let { hits++; return it }
        misses++
        return compute().also { cache[key] = it }
    }

    /**
     * Atoms of [type], as [Hypergraph.getAtomsByType] returns them, cached until the graph changes.
     */
    fun getAtomsByTypeCached(type: AtomType): List<Atom> =
        cached(atomListCache, type) { hypergraph.getAtomsByType(type) }

    /**
     * Atoms linked to [atomId], as [Hypergraph.getConnectedAtoms] returns them, cached until the
     * graph changes.
     */
    fun getConnectedAtomsCached(atomId: String): List<Atom> =
        cached(connectivityCache, atomId) { hypergraph.getConnectedAtoms(atomId) }

    /**
     * Apply several attention updates. Each one bumps the graph version, so the caches are
     * invalidated on the next read.
     */
    fun batchUpdateAttention(updates: Map<String, AttentionValue>) {
        updates.forEach { (atomId, attentionValue) ->
            hypergraph.updateAtomAttention(atomId, attentionValue)
        }
    }

    /**
     * Activation spreading, delegated to [Hypergraph.performActivationSpreading] (no caching:
     * the result depends on the start atoms and parameters and is cheap relative to its inputs).
     */
    fun optimizedActivationSpreading(
        initialAtoms: List<String>,
        spreadingStrength: Float = 0.8f,
        maxDepth: Int = 3,
        minActivation: Float = 0.1f
    ): ActivationSpreadingResult {
        return hypergraph.performActivationSpreading(
            initialAtoms,
            spreadingStrength,
            maxDepth,
            minActivation
        )
    }

    /**
     * [Hypergraph.getMeshConnectivity] for [minAttention], cached per threshold until the graph
     * changes (attention updates change the result, and they bump the version too).
     */
    fun optimizedMeshConnectivity(minAttention: Float = 0.3f): MeshConnectivityResult =
        cached(meshCache, minAttention) { hypergraph.getMeshConnectivity(minAttention) }

    /**
     * Drop all cached results now (they are also dropped automatically when the graph changes).
     */
    fun invalidateCaches() {
        atomListCache.clear()
        connectivityCache.clear()
        meshCache.clear()
        cachedVersion = hypergraph.version
    }

    /**
     * Current cache sizes and the measured hit rate (hits / lookups since construction; 0 before
     * the first lookup).
     */
    fun getCacheStats(): CacheStats {
        validate()
        val lookups = hits + misses
        return CacheStats(
            atomListCacheSize = atomListCache.size,
            connectivityCacheSize = connectivityCache.size,
            maxCacheSize = maxCacheSize,
            cacheHitRate = if (lookups == 0L) 0f else hits.toFloat() / lookups,
            meshCacheSize = meshCache.size,
            hits = hits,
            misses = misses
        )
    }
}

/**
 * Cache statistics of a [HypergraphOptimizations]: entry counts per cache, the configured bound,
 * and the measured hit rate over [hits] + [misses] lookups.
 */
data class CacheStats(
    val atomListCacheSize: Int,
    val connectivityCacheSize: Int,
    val maxCacheSize: Int,
    val cacheHitRate: Float,
    val meshCacheSize: Int = 0,
    val hits: Long = 0,
    val misses: Long = 0
)
