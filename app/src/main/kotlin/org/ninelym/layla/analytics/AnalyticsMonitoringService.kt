package org.ninelym.layla.analytics

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.util.Collections

/**
 * Analytics and Monitoring Service: usage events, errors, performance metrics and foreground
 * sessions, measured on the device and stored in [AnalyticsDatabase] (when a [dao] is given).
 *
 * Everything stays local. Firebase Analytics is bundled but its collection is disabled in the
 * manifest; it only receives events if the user opts in with [setCloudAnalyticsEnabled], which
 * calls [cloudCollection] (the app wires it to `FirebaseAnalytics.setAnalyticsCollectionEnabled`)
 * and forwards events to [cloudLogger].
 */
class AnalyticsMonitoringService(
    private val dao: AnalyticsDao? = null,
    /** Persists the user's analytics choices; null = memory only. */
    private val settingsFile: File? = null,
    /** Turns third-party (Firebase) analytics collection on or off; null = not available. */
    private val cloudCollection: ((Boolean) -> Unit)? = null,
    /** Sends an event to the third-party service while opted in. */
    private val cloudLogger: ((String, Map<String, String>) -> Unit)? = null,
    private val clock: () -> Long = System::currentTimeMillis,
    /** How long stored analytics are kept. */
    private val retentionMs: Long = 30L * 24 * 60 * 60 * 1000
) {

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val json = Json { ignoreUnknownKeys = true }

    private val _systemHealth = MutableStateFlow(SystemHealth())

    /** Current health summary. */
    val systemHealth: StateFlow<SystemHealth> = _systemHealth.asStateFlow()

    private val _usageMetrics = MutableStateFlow(UsageMetrics())

    /** Current usage summary. */
    val usageMetrics: StateFlow<UsageMetrics> = _usageMetrics.asStateFlow()

    private val eventLog: MutableList<AnalyticsEvent> = Collections.synchronizedList(mutableListOf())
    private val errorLog: MutableList<ErrorEvent> = Collections.synchronizedList(mutableListOf())
    private val performanceLog: MutableList<PerformanceMetric> = Collections.synchronizedList(mutableListOf())
    private val sessionLog: MutableList<SessionRecord> = Collections.synchronizedList(mutableListOf())

    @Serializable
    private data class Settings(val localEnabled: Boolean = true, val cloudOptIn: Boolean = false)

    private var settings: Settings = settingsFile?.takeIf { it.isFile }
        ?.let { runCatching { json.decodeFromString<Settings>(it.readText()) }.getOrNull() } ?: Settings()

    private var privacyMode = true  // Privacy-first by default
    private var startTime = clock()
    private var openSession: SessionRecord? = null
    private val sessionIdDeferred = Collections.synchronizedMap(mutableMapOf<SessionRecord, CompletableDeferred<Long>>())

    /** Database writes, applied in order by one consumer. */
    private val writes = Channel<suspend AnalyticsDao.() -> Unit>(Channel.UNLIMITED)
    private val loaded = CompletableDeferred<Unit>()

    /** Why loading stored analytics failed, or null. */
    @Volatile
    var loadError: Throwable? = null
        private set

    init {
        if (dao == null) loaded.complete(Unit) else scope.launch {
            try {
                loadStored(dao)
            } catch (e: Exception) {
                loadError = e
            } finally {
                loaded.complete(Unit)
            }
            for (write in writes) {
                try { dao.write() } catch (e: CancellationException) { throw e } catch (e: Exception) {
                    android.util.Log.e("Analytics", "Failed to store analytics", e)
                }
            }
        }
        if (settings.cloudOptIn) runCatching { cloudCollection?.invoke(true) }
    }

    /** Suspends until stored analytics have been loaded. */
    suspend fun awaitLoaded() = loaded.await()

    /** Suspends until every change so far has been written. */
    suspend fun flush() {
        if (dao == null) return
        val done = CompletableDeferred<Unit>()
        writes.send { done.complete(Unit) }
        done.await()
    }

    private suspend fun loadStored(dao: AnalyticsDao) {
        val since = clock() - retentionMs
        dao.pruneEvents(since); dao.pruneErrors(since); dao.pruneMetrics(since); dao.pruneSessions(since)
        val events = dao.eventsSince(since, MAX_EVENTS).map {
            AnalyticsEvent(it.timestamp, EventType.valueOf(it.type), it.name, json.decodeFromString(it.properties))
        }
        val errors = dao.errorsSince(since, MAX_ERRORS).map {
            ErrorEvent(it.timestamp, it.errorType, it.message, it.stackTrace, ErrorSeverity.valueOf(it.severity))
        }
        val metrics = dao.metricsSince(since, MAX_METRICS).map {
            PerformanceMetric(it.timestamp, it.operation, it.durationMs, it.memoryUsageMB, it.success)
        }
        // A session left open by a killed process ends at its last recorded event
        val sessions = dao.sessionsSince(since).map { s ->
            val end = s.endTime ?: (dao.lastEventAfter(s.startTime) ?: s.startTime).also { dao.endSession(s.id, it) }
            SessionRecord(s.startTime, end)
        }
        synchronized(eventLog) { eventLog.addAll(0, events) }
        synchronized(errorLog) { errorLog.addAll(0, errors) }
        synchronized(performanceLog) { performanceLog.addAll(0, metrics) }
        synchronized(sessionLog) { sessionLog.addAll(0, sessions) }
        updateUsageMetrics()
        updateSystemHealth()
    }

    /** Whether local analytics collection is on (default on; it never leaves the device). */
    val localAnalyticsEnabled: Boolean get() = settings.localEnabled

    /** Whether the user opted in to third-party (Firebase) analytics. */
    val cloudAnalyticsEnabled: Boolean get() = settings.cloudOptIn

    /** Turns local analytics collection on or off (persisted). Turning it off stops recording. */
    fun setLocalAnalyticsEnabled(enabled: Boolean) {
        settings = settings.copy(localEnabled = enabled)
        saveSettings()
    }

    /**
     * Opts in to (or out of) third-party analytics: enables Firebase Analytics collection through
     * [cloudCollection] and forwards subsequent events. Fails if no third-party service is wired.
     */
    fun setCloudAnalyticsEnabled(enabled: Boolean): Result<Unit> = runCatching {
        val toggle = cloudCollection ?: throw IllegalStateException("No third-party analytics service is available")
        toggle(enabled)
        settings = settings.copy(cloudOptIn = enabled)
        saveSettings()
    }

    private fun saveSettings() {
        settingsFile?.let { it.parentFile?.mkdirs(); it.writeText(json.encodeToString(settings)) }
    }

    /**
     * Initialize analytics and monitoring service
     */
    fun initialize(privacyRespecting: Boolean = true) {
        privacyMode = privacyRespecting
        startTime = clock()
        recordEvent(AnalyticsEvent(
            eventType = EventType.SYSTEM,
            eventName = "service_initialized",
            properties = mapOf("privacy_mode" to privacyMode.toString())
        ))
        updateSystemHealth()
    }

    /** A foreground session started (the first activity became visible). */
    fun sessionStarted(at: Long = clock()) {
        if (!settings.localEnabled || openSession != null) return
        val session = SessionRecord(at, null)
        openSession = session
        sessionLog.add(session)
        val id = CompletableDeferred<Long>()
        sessionIdDeferred[session] = id
        writes.trySend { id.complete(insertSession(SessionEntity(startTime = session.startTime))) }
        recordEvent(AnalyticsEvent(eventType = EventType.SYSTEM, eventName = "session_start"))
        updateUsageMetrics()
    }

    /** The foreground session ended (the last visible activity stopped). */
    fun sessionEnded(at: Long = clock()) {
        val session = openSession ?: return
        openSession = null
        val ended = session.copy(endTime = at)
        synchronized(sessionLog) {
            val index = sessionLog.indexOfFirst { it === session }
            if (index >= 0) sessionLog[index] = ended
        }
        sessionIdDeferred.remove(session)?.let { id -> writes.trySend { endSession(id.await(), ended.endTime!!) } }
        recordEvent(AnalyticsEvent(eventType = EventType.SYSTEM, eventName = "session_end",
            properties = mapOf("duration_ms" to (ended.endTime!! - ended.startTime).toString())))
        updateUsageMetrics()
    }

    /**
     * Track user event (privacy-respecting)
     */
    fun trackEvent(eventName: String, properties: Map<String, String> = emptyMap()) {
        recordEvent(AnalyticsEvent(
            eventType = EventType.USER_ACTION,
            eventName = eventName,
            properties = if (privacyMode) sanitizeProperties(properties) else properties
        ))
        updateUsageMetrics()
    }

    /**
     * Track feature usage
     */
    fun trackFeatureUsage(featureName: String, durationMs: Long? = null) {
        recordEvent(AnalyticsEvent(
            eventType = EventType.FEATURE_USAGE,
            eventName = featureName,
            properties = durationMs?.let { mapOf("duration_ms" to it.toString()) } ?: emptyMap()
        ))
        updateUsageMetrics()
    }

    /**
     * Track error
     */
    fun trackError(
        errorType: String,
        errorMessage: String,
        stackTrace: String? = null,
        severity: ErrorSeverity = ErrorSeverity.MEDIUM
    ) {
        if (!settings.localEnabled) return
        val errorEvent = ErrorEvent(
            timestamp = clock(),
            errorType = errorType,
            errorMessage = if (privacyMode) sanitizeErrorMessage(errorMessage) else errorMessage,
            stackTrace = if (privacyMode) null else stackTrace,
            severity = severity
        )
        errorLog.add(errorEvent)
        trim(errorLog, MAX_ERRORS)
        writes.trySend { insertError(ErrorEntity(timestamp = errorEvent.timestamp, errorType = errorEvent.errorType,
            message = errorEvent.errorMessage, stackTrace = errorEvent.stackTrace, severity = errorEvent.severity.name)) }
        updateSystemHealth()
    }

    /**
     * Record performance metric
     */
    fun recordPerformance(
        operationName: String,
        durationMs: Long,
        memoryUsageMB: Long? = null,
        success: Boolean = true
    ) {
        if (!settings.localEnabled) return
        val metric = PerformanceMetric(clock(), operationName, durationMs, memoryUsageMB, success)
        performanceLog.add(metric)
        trim(performanceLog, MAX_METRICS)
        writes.trySend { insertMetric(MetricEntity(timestamp = metric.timestamp, operation = operationName,
            durationMs = durationMs, memoryUsageMB = memoryUsageMB, success = success)) }
        updateSystemHealth()
    }

    /** Number of stored analytics records (events, errors, metrics, sessions). */
    suspend fun storedRecordCount(): Int = dao?.rowCount() ?: (eventLog.size + errorLog.size + performanceLog.size + sessionLog.size)

    /** Every recorded event, error and metric as JSON (privacy export). */
    fun exportJson(): String = buildString {
        append("{\"events\":")
        append(json.encodeToString(snapshot(eventLog).map { mapOf("timestamp" to it.timestamp.toString(), "type" to it.eventType.name, "name" to it.eventName) + it.properties }))
        append(",\"errors\":")
        append(json.encodeToString(snapshot(errorLog).map { mapOf("timestamp" to it.timestamp.toString(), "type" to it.errorType, "message" to it.errorMessage, "severity" to it.severity.name) }))
        append(",\"sessions\":")
        append(json.encodeToString(snapshot(sessionLog).map { mapOf("start" to it.startTime.toString(), "end" to (it.endTime?.toString() ?: "")) }))
        append("}")
    }

    /** Deletes every stored analytics record; returns how many there were. */
    suspend fun clearAll(): Int {
        val count = storedRecordCount()
        eventLog.clear(); errorLog.clear(); performanceLog.clear(); sessionLog.clear()
        openSession = null
        dao?.let { it.clearEvents(); it.clearErrors(); it.clearMetrics(); it.clearSessions() }
        updateUsageMetrics()
        updateSystemHealth()
        return count
    }

    /** Stops background work. */
    fun shutdown() {
        writes.close()
        scope.cancel()
    }

    /**
     * Get health monitoring dashboard
     */
    fun getHealthDashboard(): HealthDashboard {
        val uptime = clock() - startTime
        val recentErrors = snapshot(errorLog).takeLast(10)
        val errorRate = calculateErrorRate()
        val avgResponseTime = calculateAverageResponseTime()
        
        return HealthDashboard(
            systemStatus = determineSystemStatus(),
            uptime = uptime,
            totalEvents = eventLog.size,
            totalErrors = errorLog.size,
            errorRate = errorRate,
            avgResponseTime = avgResponseTime,
            recentErrors = recentErrors,
            memoryHealthy = isMemoryHealthy(),
            performanceHealthy = isPerformanceHealthy()
        )
    }
    
    /**
     * Get usage analytics report
     */
    fun getUsageReport(periodMs: Long = 86400000): UsageReport {  // 24 hours default
        val cutoff = clock() - periodMs
        val recentEvents = snapshot(eventLog).filter { it.timestamp >= cutoff }
        
        val featureUsage = recentEvents
            .filter { it.eventType == EventType.FEATURE_USAGE }
            .groupBy { it.eventName }
            .mapValues { it.value.size }
            .toList()
            .sortedByDescending { it.second }
            .take(10)
        
        val userActions = recentEvents
            .filter { it.eventType == EventType.USER_ACTION }
            .size
        
        val totalSessions = snapshot(sessionLog).count { it.startTime >= cutoff }
        
        return UsageReport(
            periodMs = periodMs,
            totalEvents = recentEvents.size,
            totalUserActions = userActions,
            totalSessions = totalSessions,
            topFeatures = featureUsage.associate { it.first to it.second },
            avgSessionDuration = calculateAvgSessionDuration(cutoff)
        )
    }
    
    /**
     * Get error report
     */
    fun getErrorReport(periodMs: Long = 86400000): ErrorReport {  // 24 hours default
        val cutoff = clock() - periodMs
        val recentErrors = snapshot(errorLog).filter { it.timestamp >= cutoff }
        
        val errorsByType = recentErrors
            .groupBy { it.errorType }
            .mapValues { it.value.size }
            .toList()
            .sortedByDescending { it.second }
        
        val errorsBySeverity = recentErrors
            .groupBy { it.severity }
            .mapValues { it.value.size }
        
        val crashRate = recentErrors.count { it.severity == ErrorSeverity.CRITICAL }.toDouble() / maxOf(1, recentErrors.size)
        
        return ErrorReport(
            periodMs = periodMs,
            totalErrors = recentErrors.size,
            errorsByType = errorsByType.associate { it.first to it.second },
            errorsBySeverity = errorsBySeverity,
            crashRate = crashRate,
            mostCommonError = errorsByType.firstOrNull()?.first
        )
    }
    
    /**
     * Get performance report
     */
    fun getPerformanceReport(periodMs: Long = 86400000): PerformanceReport {  // 24 hours default
        val cutoff = clock() - periodMs
        val recentMetrics = snapshot(performanceLog).filter { it.timestamp >= cutoff }
        
        if (recentMetrics.isEmpty()) {
            return PerformanceReport(
                periodMs = periodMs,
                totalOperations = 0,
                avgResponseTime = 0,
                p50ResponseTime = 0,
                p95ResponseTime = 0,
                p99ResponseTime = 0,
                slowestOperations = emptyList()
            )
        }
        
        val durations = recentMetrics.map { it.durationMs }.sorted()
        val p50 = durations[durations.size / 2]
        val p95 = durations[(durations.size * 0.95).toInt()]
        val p99 = durations[(durations.size * 0.99).toInt()]
        
        val slowest = recentMetrics
            .sortedByDescending { it.durationMs }
            .take(5)
        
        return PerformanceReport(
            periodMs = periodMs,
            totalOperations = recentMetrics.size,
            avgResponseTime = durations.average().toLong(),
            p50ResponseTime = p50,
            p95ResponseTime = p95,
            p99ResponseTime = p99,
            slowestOperations = slowest
        )
    }
    
    /**
     * Get system health trends
     */
    fun getHealthTrends(periodsCount: Int = 24): HealthTrends {
        // Analyze trends over time periods (e.g., hourly for 24 hours)
        val periodDuration = 3600000L  // 1 hour
        val now = clock()
        
        val errorRates = mutableListOf<Double>()
        val responseTimeAvgs = mutableListOf<Long>()
        
        for (i in 0 until periodsCount) {
            val periodEnd = now - (i * periodDuration)
            val periodStart = periodEnd - periodDuration
            
            val periodErrors = snapshot(errorLog).count { it.timestamp in periodStart..periodEnd }
            val periodMetrics = snapshot(performanceLog).filter { it.timestamp in periodStart..periodEnd }
            
            errorRates.add(periodErrors.toDouble() / maxOf(1, periodMetrics.size))
            responseTimeAvgs.add(periodMetrics.map { it.durationMs }.average().toLong())
        }
        
        return HealthTrends(
            periodsAnalyzed = periodsCount,
            errorRateTrend = calculateTrend(errorRates),
            responseTimeTrend = calculateTrend(responseTimeAvgs.map { it.toDouble() }),
            healthImproving = isHealthImproving(errorRates)
        )
    }
    
    /**
     * Calculate trend direction
     */
    private fun calculateTrend(values: List<Double>): TrendDirection {
        if (values.size < 2) return TrendDirection.STABLE
        
        val recent = values.take(values.size / 2).average()
        val older = values.drop(values.size / 2).average()
        
        return when {
            recent > older * 1.1 -> TrendDirection.INCREASING
            recent < older * 0.9 -> TrendDirection.DECREASING
            else -> TrendDirection.STABLE
        }
    }
    
    /**
     * Check if health is improving
     */
    private fun isHealthImproving(errorRates: List<Double>): Boolean {
        if (errorRates.size < 2) return true
        
        val recent = errorRates.take(errorRates.size / 2).average()
        val older = errorRates.drop(errorRates.size / 2).average()
        
        return recent < older
    }
    
    /**
     * Update system health
     */
    private fun updateSystemHealth() {
        val errorRate = calculateErrorRate()
        val avgResponseTime = calculateAverageResponseTime()
        
        _systemHealth.value = SystemHealth(
            status = determineSystemStatus(),
            errorRate = errorRate,
            avgResponseTime = avgResponseTime,
            memoryHealthy = isMemoryHealthy(),
            performanceHealthy = isPerformanceHealthy(),
            lastUpdated = clock()
        )
    }
    
    /**
     * Update usage metrics
     */
    private fun updateUsageMetrics() {
        val recentEvents = snapshot(eventLog).takeLast(1000)
        
        _usageMetrics.value = UsageMetrics(
            totalEvents = eventLog.size,
            recentEventCount = recentEvents.size,
            mostUsedFeature = findMostUsedFeature(),
            activeUsers = 1  // Single user app
        )
    }
    
    /**
     * Record analytics event
     */
    private fun recordEvent(event: AnalyticsEvent) {
        if (!settings.localEnabled) return
        val stamped = event.copy(timestamp = clock())
        eventLog.add(stamped)
        trim(eventLog, MAX_EVENTS)
        writes.trySend { insertEvent(EventEntity(timestamp = stamped.timestamp, type = stamped.eventType.name,
            name = stamped.eventName, properties = json.encodeToString(stamped.properties))) }
        if (settings.cloudOptIn) runCatching { cloudLogger?.invoke(stamped.eventName, sanitizeProperties(stamped.properties)) }
    }

    private fun <T> trim(list: MutableList<T>, max: Int) = synchronized(list) { while (list.size > max) list.removeAt(0) }

    private fun <T> snapshot(list: MutableList<T>): List<T> = synchronized(list) { list.toList() }
    
    /**
     * Sanitize properties for privacy
     */
    private fun sanitizeProperties(properties: Map<String, String>): Map<String, String> {
        // Remove PII and sensitive data
        return properties.filterKeys { key ->
            !key.contains("email", ignoreCase = true) &&
            !key.contains("phone", ignoreCase = true) &&
            !key.contains("name", ignoreCase = true) &&
            !key.contains("address", ignoreCase = true)
        }
    }
    
    /**
     * Sanitize error message for privacy
     */
    private fun sanitizeErrorMessage(message: String): String {
        // Remove potential PII from error messages
        return message
            .replace(Regex("[a-zA-Z0-9._%+-]+@[a-zA-Z0-9.-]+\\.[a-zA-Z]{2,}"), "[EMAIL]")
            .replace(Regex("\\d{3}-\\d{3}-\\d{4}"), "[PHONE]")
            .replace(Regex("/users/[^/]+"), "/users/[USER]")
    }
    
    /**
     * Calculate error rate
     */
    private fun calculateErrorRate(): Double {
        val recentPeriod = clock() - 3600000  // Last hour
        val recentErrors = snapshot(errorLog).count { it.timestamp >= recentPeriod }
        val recentEvents = snapshot(eventLog).count { it.timestamp >= recentPeriod }
        
        return if (recentEvents > 0) {
            recentErrors.toDouble() / recentEvents
        } else {
            0.0
        }
    }
    
    /**
     * Calculate average response time
     */
    private fun calculateAverageResponseTime(): Long {
        val recentPeriod = clock() - 3600000  // Last hour
        val recentMetrics = snapshot(performanceLog).filter { it.timestamp >= recentPeriod }
        
        return if (recentMetrics.isNotEmpty()) {
            recentMetrics.map { it.durationMs }.average().toLong()
        } else {
            0
        }
    }
    
    /**
     * Calculate average session duration
     */
    private fun calculateAvgSessionDuration(since: Long): Long? {
        val finished = snapshot(sessionLog).filter { it.startTime >= since && it.endTime != null }
        return if (finished.isEmpty()) null else finished.map { it.endTime!! - it.startTime }.average().toLong()
    }
    
    /**
     * Find most used feature
     */
    private fun findMostUsedFeature(): String {
        val featureUsage = snapshot(eventLog)
            .filter { it.eventType == EventType.FEATURE_USAGE }
            .groupBy { it.eventName }
            .mapValues { it.value.size }
        
        return featureUsage.maxByOrNull { it.value }?.key ?: "none"
    }
    
    /**
     * Determine system status
     */
    private fun determineSystemStatus(): SystemStatus {
        val errorRate = calculateErrorRate()
        val avgResponseTime = calculateAverageResponseTime()
        
        return when {
            errorRate > 0.1 || avgResponseTime > 5000 -> SystemStatus.CRITICAL
            errorRate > 0.05 || avgResponseTime > 2000 -> SystemStatus.WARNING
            errorRate > 0.01 || avgResponseTime > 1000 -> SystemStatus.DEGRADED
            else -> SystemStatus.HEALTHY
        }
    }
    
    /**
     * Check memory health
     */
    private fun isMemoryHealthy(): Boolean {
        val runtime = Runtime.getRuntime()
        val usedMemory = runtime.totalMemory() - runtime.freeMemory()
        val maxMemory = runtime.maxMemory()
        val usagePercent = (usedMemory.toDouble() / maxMemory) * 100
        
        return usagePercent < 85
    }
    
    /**
     * Check performance health
     */
    private fun isPerformanceHealthy(): Boolean {
        val avgResponseTime = calculateAverageResponseTime()
        return avgResponseTime < 500  // < 500ms is healthy
    }
}

/** A foreground session; [endTime] is null while it is open. */
data class SessionRecord(val startTime: Long, val endTime: Long?)

private const val MAX_EVENTS = 10_000
private const val MAX_ERRORS = 500
private const val MAX_METRICS = 1_000

/**
 * System health information
 */
data class SystemHealth(
    val status: SystemStatus = SystemStatus.HEALTHY,
    val errorRate: Double = 0.0,
    val avgResponseTime: Long = 0,
    val memoryHealthy: Boolean = true,
    val performanceHealthy: Boolean = true,
    val lastUpdated: Long = 0
)

/**
 * Usage metrics
 */
data class UsageMetrics(
    val totalEvents: Int = 0,
    val recentEventCount: Int = 0,
    val mostUsedFeature: String = "",
    val activeUsers: Int = 0
)

/**
 * Analytics event
 */
data class AnalyticsEvent(
    val timestamp: Long = System.currentTimeMillis(),
    val eventType: EventType,
    val eventName: String,
    val properties: Map<String, String> = emptyMap()
)

/**
 * Error event
 */
data class ErrorEvent(
    val timestamp: Long,
    val errorType: String,
    val errorMessage: String,
    val stackTrace: String?,
    val severity: ErrorSeverity
)

/**
 * Performance metric
 */
data class PerformanceMetric(
    val timestamp: Long,
    val operationName: String,
    val durationMs: Long,
    val memoryUsageMB: Long?,
    val success: Boolean
)

/**
 * Health dashboard
 */
data class HealthDashboard(
    val systemStatus: SystemStatus,
    val uptime: Long,
    val totalEvents: Int,
    val totalErrors: Int,
    val errorRate: Double,
    val avgResponseTime: Long,
    val recentErrors: List<ErrorEvent>,
    val memoryHealthy: Boolean,
    val performanceHealthy: Boolean
)

/**
 * Usage report
 */
data class UsageReport(
    val periodMs: Long,
    val totalEvents: Int,
    val totalUserActions: Int,
    val totalSessions: Int,
    val topFeatures: Map<String, Int>,
    /** Mean length of the sessions that ended in the period (measured), null if none did. */
    val avgSessionDuration: Long?
)

/**
 * Error report
 */
data class ErrorReport(
    val periodMs: Long,
    val totalErrors: Int,
    val errorsByType: Map<String, Int>,
    val errorsBySeverity: Map<ErrorSeverity, Int>,
    val crashRate: Double,
    val mostCommonError: String?
)

/**
 * Performance report
 */
data class PerformanceReport(
    val periodMs: Long,
    val totalOperations: Int,
    val avgResponseTime: Long,
    val p50ResponseTime: Long,
    val p95ResponseTime: Long,
    val p99ResponseTime: Long,
    val slowestOperations: List<PerformanceMetric>
)

/**
 * Health trends
 */
data class HealthTrends(
    val periodsAnalyzed: Int,
    val errorRateTrend: TrendDirection,
    val responseTimeTrend: TrendDirection,
    val healthImproving: Boolean
)

/**
 * System status
 */
enum class SystemStatus {
    HEALTHY,
    DEGRADED,
    WARNING,
    CRITICAL
}

/**
 * Event type
 */
enum class EventType {
    SYSTEM,
    USER_ACTION,
    FEATURE_USAGE,
    ERROR,
    PERFORMANCE
}

/**
 * Error severity
 */
enum class ErrorSeverity {
    LOW,
    MEDIUM,
    HIGH,
    CRITICAL
}

/**
 * Trend direction
 */
enum class TrendDirection {
    INCREASING,
    STABLE,
    DECREASING
}
