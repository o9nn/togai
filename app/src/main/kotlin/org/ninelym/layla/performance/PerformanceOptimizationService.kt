package org.ninelym.layla.performance

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import okhttp3.Cache
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Response
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.system.measureTimeMillis

/**
 * Performance Optimization Service: memory and cache metrics of this process, the device's
 * battery / power-saver / thermal state (BatteryManager, PowerManager), and network settings
 * derived from the current connection that are applied to the app's shared OkHttp client
 * ([configureHttpClient]).
 */
class PerformanceOptimizationService(
    /** Android context for battery, power and connectivity readings; null on a plain JVM. */
    private val context: Context? = null
) {
    
    private val _performanceMetrics = MutableStateFlow(PerformanceMetrics())
    val performanceMetrics: StateFlow<PerformanceMetrics> = _performanceMetrics.asStateFlow()
    
    private val _optimizationSuggestions = MutableStateFlow<List<OptimizationSuggestion>>(emptyList())
    val optimizationSuggestions: StateFlow<List<OptimizationSuggestion>> = _optimizationSuggestions.asStateFlow()
    
    private val memoryCache = mutableMapOf<String, CacheEntry<Any>>()
    private val performanceHistory = mutableListOf<PerformanceSnapshot>()
    private var startTime = System.currentTimeMillis()
    
    /**
     * Initialize the performance optimization service
     */
    fun initialize() {
        startTime = System.currentTimeMillis()
        updateMetrics()
    }
    
    /**
     * Update current performance metrics
     */
    fun updateMetrics() {
        val runtime = Runtime.getRuntime()
        val usedMemory = runtime.totalMemory() - runtime.freeMemory()
        val maxMemory = runtime.maxMemory()
        val memoryUsagePercent = (usedMemory.toDouble() / maxMemory * 100).toFloat()
        
        _performanceMetrics.value = PerformanceMetrics(
            memoryUsageMB = usedMemory / (1024 * 1024),
            memoryUsagePercent = memoryUsagePercent,
            maxMemoryMB = maxMemory / (1024 * 1024),
            cacheSize = memoryCache.size,
            uptimeMs = System.currentTimeMillis() - startTime,
            battery = readBatteryStatus()
        )
        
        // Generate optimization suggestions if needed
        generateOptimizationSuggestions()
    }
    
    /**
     * Measure execution time of a code block
     */
    inline fun <T> measurePerformance(
        operationName: String,
        block: () -> T
    ): PerformanceResult<T> {
        val initialMemory = Runtime.getRuntime().let { it.totalMemory() - it.freeMemory() }
        
        val result: T
        val executionTime = measureTimeMillis {
            result = block()
        }
        
        val finalMemory = Runtime.getRuntime().let { it.totalMemory() - it.freeMemory() }
        val memoryDelta = finalMemory - initialMemory
        
        // Record performance snapshot
        recordSnapshot(operationName, executionTime, memoryDelta)
        
        return PerformanceResult(
            result = result,
            executionTimeMs = executionTime,
            memoryDeltaBytes = memoryDelta,
            operationName = operationName
        )
    }
    
    /**
     * Cache management with TTL support
     */
    fun <T : Any> cache(key: String, value: T, ttlMs: Long = 300000) { // 5 min default
        memoryCache[key] = CacheEntry(
            value = value,
            timestamp = System.currentTimeMillis(),
            ttlMs = ttlMs
        )
        
        // Clean expired entries
        cleanExpiredCache()
    }
    
    /**
     * Retrieve cached value if valid
     */
    @Suppress("UNCHECKED_CAST")
    fun <T> getCached(key: String): T? {
        val entry = memoryCache[key] as? CacheEntry<T> ?: return null
        
        if (System.currentTimeMillis() - entry.timestamp > entry.ttlMs) {
            memoryCache.remove(key)
            return null
        }
        
        return entry.value
    }
    
    /**
     * Clear cache
     */
    fun clearCache() {
        memoryCache.clear()
        updateMetrics()
    }
    
    /**
     * Clean expired cache entries
     */
    private fun cleanExpiredCache(): Int {
        val now = System.currentTimeMillis()
        val keysToRemove = memoryCache.entries
            .filter { now - it.value.timestamp > it.value.ttlMs }
            .map { it.key }
        
        keysToRemove.forEach { memoryCache.remove(it) }
        return keysToRemove.size
    }
    
    /**
     * Removes expired cache entries and asks the runtime for a garbage collection, then measures
     * the heap again (after a short non-blocking pause). [MemoryOptimizationResult.expiredCacheCleared]
     * is the number of entries removed.
     */
    suspend fun optimizeMemory(): MemoryOptimizationResult = withContext(Dispatchers.Default) {
        val beforeMemory = Runtime.getRuntime().let { it.totalMemory() - it.freeMemory() }
        val removed = cleanExpiredCache()
        System.gc() // a hint only
        delay(100)
        val afterMemory = Runtime.getRuntime().let { it.totalMemory() - it.freeMemory() }
        val freedMemory = beforeMemory - afterMemory
        updateMetrics()
        MemoryOptimizationResult(
            freedMemoryMB = freedMemory / (1024 * 1024),
            expiredCacheCleared = removed,
            success = freedMemory > 0 || removed > 0
        )
    }

    /**
     * The device's battery and power state, or null without an Android context: charge level
     * and charging (BatteryManager), power saver and thermal status (PowerManager).
     */
    fun readBatteryStatus(): BatteryStatus? {
        val ctx = context ?: return null
        val battery = ctx.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager ?: return null
        val power = ctx.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val level = battery.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY).takeIf { it in 0..100 }
        return BatteryStatus(
            levelPercent = level,
            charging = battery.isCharging,
            powerSaveMode = power?.isPowerSaveMode ?: false,
            thermalStatus = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) power?.currentThermalStatus else null,
            ignoringBatteryOptimizations = power?.isIgnoringBatteryOptimizations(ctx.packageName) ?: false
        )
    }

    /**
     * Battery recommendations from the measured battery/power state (empty without an Android
     * context or when nothing calls for one).
     */
    fun getBatteryOptimizations(): List<BatteryOptimization> {
        val status = readBatteryStatus() ?: return emptyList()
        val optimizations = mutableListOf<BatteryOptimization>()
        val level = status.levelPercent
        if (level != null && level <= 15 && !status.charging) {
            optimizations += BatteryOptimization(
                OptimizationCategory.BATTERY, Impact.HIGH,
                "Battery is at $level% and not charging",
                "Use a smaller model or a remote endpoint, and pause cloud sync until charging"
            )
        } else if (level != null && level <= 30 && !status.charging) {
            optimizations += BatteryOptimization(
                OptimizationCategory.BATTERY, Impact.MEDIUM,
                "Battery is at $level%",
                "Long generations and image generation drain the battery quickly; prefer short replies"
            )
        }
        if (status.powerSaveMode) {
            optimizations += BatteryOptimization(
                OptimizationCategory.BATTERY, Impact.MEDIUM,
                "Battery saver is on",
                "Background sync is deferred by the system; network requests use longer timeouts"
            )
        }
        val thermal = status.thermalStatus
        if (thermal != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && thermal >= PowerManager.THERMAL_STATUS_SEVERE) {
            optimizations += BatteryOptimization(
                OptimizationCategory.PERFORMANCE, Impact.HIGH,
                "The device is overheating (thermal status $thermal)",
                "Pause on-device generation until it cools down"
            )
        }
        return optimizations
    }

    /**
     * Record performance snapshot
     */
    @PublishedApi
    internal fun recordSnapshot(operationName: String, executionTimeMs: Long, memoryDeltaBytes: Long) {
        performanceHistory.add(PerformanceSnapshot(
            timestamp = System.currentTimeMillis(),
            operationName = operationName,
            executionTimeMs = executionTimeMs,
            memoryDeltaBytes = memoryDeltaBytes
        ))
        
        // Keep only last 100 snapshots
        if (performanceHistory.size > 100) {
            performanceHistory.removeAt(0)
        }
    }
    
    /**
     * Get performance history for analysis
     */
    fun getPerformanceHistory(): List<PerformanceSnapshot> {
        return performanceHistory.toList()
    }
    
    /**
     * Analyze performance trends
     */
    fun analyzePerformance(): PerformanceAnalysis {
        if (performanceHistory.isEmpty()) {
            return PerformanceAnalysis(
                averageExecutionTimeMs = 0,
                maxExecutionTimeMs = 0,
                totalOperations = 0,
                slowOperations = emptyList()
            )
        }
        
        val avgTime = performanceHistory.map { it.executionTimeMs }.average()
        val maxTime = performanceHistory.maxOf { it.executionTimeMs }
        val slowOps = performanceHistory
            .filter { it.executionTimeMs > 1000 } // > 1 second
            .sortedByDescending { it.executionTimeMs }
            .take(5)
        
        return PerformanceAnalysis(
            averageExecutionTimeMs = avgTime.toLong(),
            maxExecutionTimeMs = maxTime,
            totalOperations = performanceHistory.size,
            slowOperations = slowOps
        )
    }
    
    /**
     * Generate optimization suggestions
     */
    private fun generateOptimizationSuggestions() {
        val suggestions = mutableListOf<OptimizationSuggestion>()
        val metrics = _performanceMetrics.value
        
        // Memory optimization suggestions
        if (metrics.memoryUsagePercent > 85) {
            suggestions.add(OptimizationSuggestion(
                priority = Priority.HIGH,
                category = OptimizationCategory.MEMORY,
                title = "Critical Memory Usage",
                description = "Memory usage is at ${metrics.memoryUsagePercent.toInt()}%. Consider clearing cache or restarting services.",
                action = "Clear Cache",
                estimatedImpact = "Free up to ${metrics.memoryUsageMB / 4}MB"
            ))
        } else if (metrics.memoryUsagePercent > 70) {
            suggestions.add(OptimizationSuggestion(
                priority = Priority.MEDIUM,
                category = OptimizationCategory.MEMORY,
                title = "High Memory Usage",
                description = "Memory usage is at ${metrics.memoryUsagePercent.toInt()}%.",
                action = "Optimize Memory",
                estimatedImpact = "Improve system responsiveness"
            ))
        }
        
        // Cache optimization
        if (metrics.cacheSize > 150) {
            suggestions.add(OptimizationSuggestion(
                priority = Priority.MEDIUM,
                category = OptimizationCategory.CACHE,
                title = "Large Cache",
                description = "Cache has ${metrics.cacheSize} entries.",
                action = "Clear Expired Cache",
                estimatedImpact = "Reduce memory usage by ~${metrics.cacheSize / 10}MB"
            ))
        }
        
        // Performance analysis
        val analysis = analyzePerformance()
        if (analysis.slowOperations.isNotEmpty()) {
            suggestions.add(OptimizationSuggestion(
                priority = Priority.LOW,
                category = OptimizationCategory.PERFORMANCE,
                title = "Slow Operations Detected",
                description = "${analysis.slowOperations.size} operations took >1 second.",
                action = "Review Performance",
                estimatedImpact = "Identify bottlenecks"
            ))
        }
        
        _optimizationSuggestions.value = suggestions
    }
    
    /**
     * Network settings for the current connection: longer timeouts and fewer retries on metered
     * connections or in battery saver, response caching always. Apply them with [configureHttpClient].
     */
    fun getNetworkOptimizations(): NetworkOptimizationStrategy {
        val metered = context?.let { ctx ->
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            cm?.isActiveNetworkMetered
        } ?: false
        val constrained = metered || readBatteryStatus()?.powerSaveMode == true
        return NetworkOptimizationStrategy(
            useCompression = true,
            cacheResponses = true,
            timeoutMs = if (constrained) 60_000 else 30_000,
            retryPolicy = RetryPolicy(
                maxRetries = if (constrained) 1 else 3,
                backoffMs = 1000,
                exponentialBackoff = true
            ),
            meteredConnection = metered
        )
    }

    /**
     * Applies [getNetworkOptimizations] to [builder]: call timeout, retries of idempotent
     * requests with backoff, and (with [cacheDir]) an HTTP response cache. Response compression
     * is OkHttp's transparent gzip, which is on by default.
     */
    fun configureHttpClient(builder: OkHttpClient.Builder, cacheDir: File? = null): OkHttpClient.Builder {
        val strategy = getNetworkOptimizations()
        builder.callTimeout(strategy.timeoutMs, TimeUnit.MILLISECONDS)
            .retryOnConnectionFailure(true)
            .addInterceptor(RetryInterceptor(strategy.retryPolicy))
        if (strategy.cacheResponses && cacheDir != null) builder.cache(Cache(File(cacheDir, "http"), 10L * 1024 * 1024))
        return builder
    }
}

/**
 * Retries idempotent requests (GET, HEAD, PUT, DELETE) that fail with an I/O error or a 5xx
 * response, waiting [RetryPolicy.backoffMs] (doubling when exponential) on OkHttp's thread.
 */
class RetryInterceptor(private val policy: RetryPolicy) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        if (request.method !in setOf("GET", "HEAD", "PUT", "DELETE")) return chain.proceed(request)
        var attempt = 0
        while (true) {
            val outcome = try {
                chain.proceed(request)
            } catch (e: IOException) {
                if (attempt >= policy.maxRetries) throw e
                null
            }
            if (outcome != null && (outcome.code < 500 || attempt >= policy.maxRetries)) return outcome
            outcome?.close()
            val wait = if (policy.exponentialBackoff) policy.backoffMs shl attempt else policy.backoffMs
            Thread.sleep(wait)
            attempt++
        }
    }
}

/** Battery and power state of the device. */
data class BatteryStatus(
    /** Charge level 0-100, or null if the device doesn't report it. */
    val levelPercent: Int?,
    val charging: Boolean,
    val powerSaveMode: Boolean,
    /** PowerManager thermal status (API 29+), null if unknown. */
    val thermalStatus: Int?,
    /** Whether the app is exempt from battery optimisations (Doze). */
    val ignoringBatteryOptimizations: Boolean
)

/**
 * Current performance metrics
 */
data class PerformanceMetrics(
    val memoryUsageMB: Long = 0,
    val memoryUsagePercent: Float = 0f,
    val maxMemoryMB: Long = 0,
    val cacheSize: Int = 0,
    val uptimeMs: Long = 0,
    /** Battery/power state, null without an Android context. */
    val battery: BatteryStatus? = null
)

/**
 * Performance measurement result
 */
data class PerformanceResult<T>(
    val result: T,
    val executionTimeMs: Long,
    val memoryDeltaBytes: Long,
    val operationName: String
)

/**
 * Cache entry with TTL
 */
data class CacheEntry<T>(
    val value: T,
    val timestamp: Long,
    val ttlMs: Long
)

/**
 * Performance snapshot for history
 */
data class PerformanceSnapshot(
    val timestamp: Long,
    val operationName: String,
    val executionTimeMs: Long,
    val memoryDeltaBytes: Long
)

/**
 * Performance analysis result
 */
data class PerformanceAnalysis(
    val averageExecutionTimeMs: Long,
    val maxExecutionTimeMs: Long,
    val totalOperations: Int,
    val slowOperations: List<PerformanceSnapshot>
)

/**
 * Memory optimization result
 */
data class MemoryOptimizationResult(
    val freedMemoryMB: Long,
    val expiredCacheCleared: Int,
    val success: Boolean
)

/**
 * Battery optimization suggestion
 */
data class BatteryOptimization(
    val category: OptimizationCategory,
    val impact: Impact,
    val description: String,
    val recommendation: String
)

/**
 * Optimization suggestion
 */
data class OptimizationSuggestion(
    val priority: Priority,
    val category: OptimizationCategory,
    val title: String,
    val description: String,
    val action: String,
    val estimatedImpact: String
)

/**
 * Network optimization strategy
 */
data class NetworkOptimizationStrategy(
    /** Responses are gzip-compressed in transit (OkHttp's transparent gzip). */
    val useCompression: Boolean,
    /** An HTTP response cache is installed. */
    val cacheResponses: Boolean,
    /** Whole-call timeout. */
    val timeoutMs: Long,
    val retryPolicy: RetryPolicy,
    /** The active network is metered. */
    val meteredConnection: Boolean = false
)

/**
 * Retry policy configuration
 */
data class RetryPolicy(
    val maxRetries: Int,
    val backoffMs: Long,
    val exponentialBackoff: Boolean
)

/**
 * Optimization category
 */
enum class OptimizationCategory {
    MEMORY,
    CACHE,
    BATTERY,
    NETWORK,
    PERFORMANCE
}

/**
 * Impact level
 */
enum class Impact {
    LOW,
    MEDIUM,
    HIGH,
    CRITICAL
}

/**
 * Priority level
 */
enum class Priority {
    LOW,
    MEDIUM,
    HIGH,
    CRITICAL
}
