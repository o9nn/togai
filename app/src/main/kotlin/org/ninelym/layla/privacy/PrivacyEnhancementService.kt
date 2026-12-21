package org.ninelym.layla.privacy

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.ninelym.togai.security.KeyStoreCrypto
import java.io.File
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.URI
import java.security.SecureRandom
import java.util.UUID

/** An external service the app currently talks to, and why. */
data class ThirdPartyService(val name: String, val purpose: String)

/**
 * How the app is configured right now, as far as privacy is concerned. The app builds it from its
 * real settings each time the status is computed.
 */
data class PrivacyConfig(
    /** Model endpoints in use, by role (chat, media, vision) -> base URL. */
    val modelEndpoints: Map<String, String> = emptyMap(),
    /** External services in use other than model endpoints (Firebase, Play Billing, sync server...). */
    val externalServices: List<ThirdPartyService> = emptyList(),
    /** Whether cloud sync is enabled. */
    val syncEnabled: Boolean = false,
    /** Whether on-device analytics are recorded. */
    val localAnalyticsEnabled: Boolean = false
)

/**
 * Privacy Enhancement Service: a privacy dashboard computed from the app's real configuration
 * ([configProvider]) and its registered [PersonalDataStore]s, export and deletion that act on
 * those stores, differential privacy, and an audit log (persisted encrypted in [auditFile]).
 */
class PrivacyEnhancementService(
    private val configProvider: () -> PrivacyConfig = { PrivacyConfig() },
    private val auditFile: File? = null,
    private val crypto: KeyStoreCrypto? = null,
    private val random: SecureRandom = SecureRandom()
) {

    private val _privacyStatus = MutableStateFlow(PrivacyStatus())

    /** The status as last computed by [refreshStatus]. */
    val privacyStatus: StateFlow<PrivacyStatus> = _privacyStatus.asStateFlow()

    private val json = Json { ignoreUnknownKeys = true }
    private val _auditLog = mutableListOf<PrivacyAuditEntry>().apply { addAll(loadAudit()) }
    private val stores = mutableListOf<PersonalDataStore>()
    private val dataRegistry = mutableMapOf<DataCategory, MutableList<DataEntry>>()

    /** Registers a store of the user's data so the dashboard, export and deletion include it. */
    fun registerStore(store: PersonalDataStore) {
        synchronized(stores) {
            if (stores.any { it.name == store.name }) return
            stores += store
        }
        recordAudit(PrivacyAction.DATA_COLLECTED, store.category, "Data store registered: ${store.name} (${store.purpose})")
    }

    /** The registered stores. */
    fun registeredStores(): List<PersonalDataStore> = synchronized(stores) { stores.toList() }

    /** Initialize: computes the status and records the start in the audit log. */
    suspend fun initialize() {
        refreshStatus()
        recordAudit(PrivacyAction.SYSTEM_INIT, DataCategory.SYSTEM, "Privacy Enhancement Service initialized")
    }

    /**
     * Recomputes [privacyStatus] from the configuration and the stores: processing is local only
     * when every model endpoint is on this device or the local network and no other external
     * service is in use; data is encrypted only when every non-empty store encrypts at rest.
     */
    suspend fun refreshStatus(): PrivacyStatus {
        val config = configProvider()
        val remote = config.modelEndpoints.filterValues { !isLocalEndpoint(it) }
        val thirdParty = remote.entries.groupBy { hostOf(it.value) ?: it.value }.map { (host, roles) ->
            ThirdPartyService("Model endpoint $host", "Serves ${roles.joinToString { it.key }}; your messages are sent there")
        } + config.externalServices
        val inventories = registeredStores().map { it to runCatching { it.inventory() }.getOrNull() }
        val unencrypted = inventories.filter { (store, inv) -> !store.encryptedAtRest && (inv?.itemCount ?: 0) > 0 }.map { it.first.name }
        val status = PrivacyStatus(
            localProcessingOnly = thirdParty.isEmpty(),
            dataEncryptionEnabled = unencrypted.isEmpty(),
            analyticsDisabled = !config.localAnalyticsEnabled,
            thirdPartyServicesCount = thirdParty.size,
            totalDataPoints = inventories.sumOf { it.second?.itemCount ?: 0 },
            lastAuditTimestamp = synchronized(_auditLog) { _auditLog.lastOrNull()?.timestamp } ?: 0,
            remoteEndpoints = remote,
            thirdPartyServices = thirdParty,
            unencryptedStores = unencrypted,
            syncEnabled = config.syncEnabled
        )
        _privacyStatus.value = status
        return status
    }

    /** Dashboard: real inventories of every store, recent audit activity and a privacy score. */
    suspend fun getPrivacyDashboard(): PrivacyDashboard {
        val status = refreshStatus()
        val inventories = registeredStores().map { store ->
            StoreReport(store.name, store.category, store.purpose, store.encryptedAtRest,
                runCatching { store.inventory() }.getOrElse { StoreInventory(0, 0, "Unavailable: ${it.message}") })
        }
        return PrivacyDashboard(
            totalDataPoints = inventories.sumOf { it.inventory.itemCount },
            dataByCategory = inventories.groupBy { it.category }.mapValues { (_, v) -> v.sumOf { it.inventory.itemCount } },
            lastDataAccess = getAuditLog(action = PrivacyAction.DATA_ACCESS, limit = 1).lastOrNull()?.timestamp,
            lastDataDeletion = getAuditLog(action = PrivacyAction.DATA_DELETED, limit = 1).lastOrNull()?.timestamp,
            recentActivity = getAuditLog(limit = 10),
            privacyScore = calculatePrivacyScore(status),
            stores = inventories,
            status = status
        )
    }

    private fun calculatePrivacyScore(status: PrivacyStatus): Int {
        var score = 100
        if (!status.localProcessingOnly) score -= 20
        if (!status.dataEncryptionEnabled) score -= 10 * status.unencryptedStores.size.coerceAtMost(3)
        if (!status.analyticsDisabled) score -= 5
        score -= status.thirdPartyServicesCount * 5
        return score.coerceIn(0, 100)
    }

    /**
     * Records an individual data collection in the audit log and the registry (for data that
     * has no [PersonalDataStore], e.g. a one-off upload).
     */
    fun registerDataCollection(category: DataCategory, dataId: String, description: String, purpose: String) {
        val entry = DataEntry(dataId, category, description, purpose, System.currentTimeMillis(),
            category in listOf(DataCategory.BIOMETRIC, DataCategory.LOCATION, DataCategory.HEALTH))
        synchronized(dataRegistry) { dataRegistry.getOrPut(category) { mutableListOf() }.add(entry) }
        recordAudit(PrivacyAction.DATA_COLLECTED, category, "Data collected: $description for $purpose")
    }

    /** A registry entry, with the access audited. */
    fun accessData(category: DataCategory, dataId: String, reason: String): DataEntry? {
        val entry = synchronized(dataRegistry) { dataRegistry[category]?.find { it.id == dataId } }
        if (entry != null) recordAudit(PrivacyAction.DATA_ACCESS, category, "Data accessed: ${entry.description}. Reason: $reason")
        return entry
    }

    /** Removes a registry entry. */
    fun deleteData(category: DataCategory, dataId: String): Boolean {
        val removed = synchronized(dataRegistry) { dataRegistry[category]?.removeIf { it.id == dataId } ?: false }
        if (removed) recordAudit(PrivacyAction.DATA_DELETED, category, "Data deleted: $dataId")
        return removed
    }

    /** Deletes everything in the stores of [category]; returns the number of items deleted. */
    suspend fun deleteCategory(category: DataCategory): Int {
        var count = synchronized(dataRegistry) { dataRegistry.remove(category)?.size ?: 0 }
        for (store in registeredStores().filter { it.category == category }) count += store.deleteAll()
        recordAudit(PrivacyAction.DATA_DELETED, category, "All data deleted from category $category ($count items)")
        refreshStatus()
        return count
    }

    /**
     * Deletes all of the user's data on this device: every registered store (chat through
     * ChatService, accounts, analytics, sync copies, other app files). Stores that fail are
     * reported in [DataDeletionResult.failures] and the result is not a success.
     */
    suspend fun deleteAllData(): DataDeletionResult {
        var deleted = synchronized(dataRegistry) { dataRegistry.values.sumOf { it.size }.also { dataRegistry.clear() } }
        val affected = mutableListOf<DataCategory>()
        val failures = mutableMapOf<String, String>()
        // The catch-all store goes last so it only sees files the specific stores didn't remove
        for (store in registeredStores().sortedBy { it.category == DataCategory.OTHER }) {
            try {
                val n = store.deleteAll()
                deleted += n
                if (n > 0) affected += store.category
            } catch (e: Exception) {
                failures[store.name] = e.message ?: e.javaClass.simpleName
            }
        }
        recordAudit(PrivacyAction.DATA_DELETED, DataCategory.SYSTEM,
            "All user data deleted: $deleted items" + if (failures.isEmpty()) "" else "; failed: ${failures.keys.joinToString()}")
        refreshStatus()
        return DataDeletionResult(deletedCount = deleted, categoriesAffected = affected.distinct(), success = failures.isEmpty(), failures = failures)
    }

    /** Exports the contents of every store (JSON), or the inventory as CSV/XML. */
    suspend fun exportData(format: ExportFormat = ExportFormat.JSON): DataExport {
        val reports = registeredStores().map { store ->
            Triple(store, runCatching { store.inventory() }.getOrNull(), runCatching { store.export() })
        }
        val content = when (format) {
            ExportFormat.JSON -> json.encodeToString(kotlinx.serialization.json.JsonElement.serializer(), buildJsonObject {
                put("exportedAt", System.currentTimeMillis())
                put("stores", JsonArray(reports.map { (store, inv, data) ->
                    buildJsonObject {
                        put("name", store.name); put("category", store.category.name); put("purpose", store.purpose)
                        put("encryptedAtRest", store.encryptedAtRest)
                        inv?.let { put("items", it.itemCount); put("bytes", it.bytes) }
                        data.fold(onSuccess = { put("data", it) }, onFailure = { put("error", it.message ?: "export failed") })
                    }
                }))
            })
            ExportFormat.CSV -> buildString {
                append("store,category,items,bytes,encrypted,purpose\n")
                reports.forEach { (store, inv, _) ->
                    append(listOf(store.name, store.category.name, "${inv?.itemCount ?: ""}", "${inv?.bytes ?: ""}", "${store.encryptedAtRest}", store.purpose)
                        .joinToString(",") { csv(it) }).append("\n")
                }
            }
            ExportFormat.XML -> buildString {
                append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<data>\n")
                reports.forEach { (store, inv, data) ->
                    append("  <store name=\"${xml(store.name)}\" category=\"${store.category}\" items=\"${inv?.itemCount ?: 0}\" encrypted=\"${store.encryptedAtRest}\">\n")
                    append("    <purpose>${xml(store.purpose)}</purpose>\n")
                    data.onSuccess { append("    <json>${xml(it.toString())}</json>\n") }
                    append("  </store>\n")
                }
                append("</data>\n")
            }
        }
        recordAudit(PrivacyAction.DATA_EXPORTED, DataCategory.SYSTEM, "Data exported in $format format")
        return DataExport(format, content, System.currentTimeMillis(), reports.sumOf { it.second?.itemCount ?: 0 })
    }

    /**
     * Laplace mechanism: adds noise with scale `sensitivity / epsilon` (from [SecureRandom]).
     * [sensitivity] is how much one person can change the true value (1 for a count).
     */
    fun applyDifferentialPrivacy(value: Double, epsilon: Double = 1.0, sensitivity: Double = 1.0): Double {
        require(epsilon > 0) { "epsilon must be positive" }
        require(sensitivity > 0) { "sensitivity must be positive" }
        return value + generateLaplaceNoise(sensitivity / epsilon)
    }

    /** Differentially private count (sensitivity 1), rounded and clamped at 0. */
    fun applyDifferentialPrivacyToCount(count: Int, epsilon: Double = 1.0): Int =
        maxOf(0, Math.round(applyDifferentialPrivacy(count.toDouble(), epsilon, 1.0)).toInt())

    private fun generateLaplaceNoise(scale: Double): Double {
        // u uniform in (-0.5, 0.5), excluding the endpoint that would make log(0)
        var u: Double
        do { u = random.nextDouble() - 0.5 } while (u == -0.5)
        return -scale * Math.signum(u) * Math.log(1 - 2 * Math.abs(u))
    }

    /** The audit log, filtered, newest last. */
    fun getAuditLog(category: DataCategory? = null, action: PrivacyAction? = null, limit: Int = 100): List<PrivacyAuditEntry> =
        synchronized(_auditLog) {
            _auditLog.asSequence()
                .filter { category == null || it.category == category }
                .filter { action == null || it.action == action }
                .toList().takeLast(limit)
        }

    /** Compliance findings from the computed status. */
    suspend fun analyzePrivacyCompliance(): PrivacyComplianceReport {
        val status = refreshStatus()
        val issues = mutableListOf<ComplianceIssue>()
        val recommendations = mutableListOf<String>()
        if (!status.dataEncryptionEnabled) {
            issues += ComplianceIssue(Severity.MEDIUM, "Encryption",
                "Stored without app-level encryption: ${status.unencryptedStores.joinToString()}",
                "These rely on Android's file-based encryption; delete them if the device is shared")
        }
        if (status.remoteEndpoints.isNotEmpty()) {
            issues += ComplianceIssue(Severity.MEDIUM, "Data transfer",
                "Messages are sent to remote model endpoints: ${status.remoteEndpoints.values.joinToString { hostOf(it) ?: it }}",
                "Use a model server on this device or your local network for local-only processing")
        }
        status.thirdPartyServices.filterNot { it.name.startsWith("Model endpoint") }.forEach {
            recommendations += "${it.name} is in use (${it.purpose})"
        }
        if (!status.analyticsDisabled) recommendations += "Turn off usage analytics for maximum privacy"
        val penalty: Int = issues.sumOf { issue: ComplianceIssue -> severityPenalty(issue.severity) }
        return PrivacyComplianceReport(maxOf(0, 100 - penalty), issues, recommendations, System.currentTimeMillis())
    }

    private fun severityPenalty(severity: Severity): Int = when (severity) {
        Severity.HIGH -> 30
        Severity.MEDIUM -> 15
        Severity.LOW -> 5
    }

    @Serializable
    private data class StoredAudit(val id: String, val timestamp: Long, val action: String, val category: String, val description: String)

    private fun recordAudit(action: PrivacyAction, category: DataCategory, description: String) {
        synchronized(_auditLog) {
            _auditLog.add(PrivacyAuditEntry("audit_${UUID.randomUUID()}", System.currentTimeMillis(), action, category, description))
            while (_auditLog.size > 1000) _auditLog.removeAt(0)
            saveAudit()
        }
    }

    private fun loadAudit(): List<PrivacyAuditEntry> {
        val file = auditFile ?: return emptyList()
        val c = crypto ?: return emptyList()
        return runCatching {
            c.readEncryptedFile(file, AUDIT_ALIAS)?.let { bytes ->
                json.decodeFromString<List<StoredAudit>>(String(bytes)).map {
                    PrivacyAuditEntry(it.id, it.timestamp, PrivacyAction.valueOf(it.action), DataCategory.valueOf(it.category), it.description)
                }
            }
        }.getOrNull().orEmpty()
    }

    private fun saveAudit() {
        val file = auditFile ?: return
        val c = crypto ?: return
        runCatching {
            c.writeEncryptedFile(file, AUDIT_ALIAS, json.encodeToString(_auditLog.map {
                StoredAudit(it.id, it.timestamp, it.action.name, it.category.name, it.description)
            }).toByteArray())
        }
    }

    private fun csv(s: String) = if (s.any { it == ',' || it == '"' || it == '\n' }) "\"" + s.replace("\"", "\"\"") + "\"" else s
    private fun xml(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

    companion object {
        private const val AUDIT_ALIAS = "togai_privacy_audit"

        /** Host of [url], or null if it can't be parsed. */
        fun hostOf(url: String): String? = runCatching { URI(url.trim()).host }.getOrNull()

        /**
         * True when [url] points at this device or the local network: localhost, loopback,
         * private (RFC 1918 / unique-local), link-local addresses and `.local` mDNS names.
         * Names are not resolved: any other host name counts as remote.
         */
        fun isLocalEndpoint(url: String): Boolean {
            val host = hostOf(url)?.trim('[', ']')?.lowercase() ?: return false
            if (host == "localhost" || host.endsWith(".localhost") || host.endsWith(".local")) return true
            val literal = host.all { it.isDigit() || it == '.' } || host.contains(':')
            if (!literal) return false
            val address = runCatching { InetAddress.getByName(host) }.getOrNull() ?: return false
            return address.isLoopbackAddress || address.isSiteLocalAddress || address.isLinkLocalAddress ||
                (address is Inet6Address && (address.address[0].toInt() and 0xfe) == 0xfc) ||
                (address is Inet4Address && address.isAnyLocalAddress)
        }
    }
}

/**
 * Privacy status information
 */
data class PrivacyStatus(
    /** No message or data leaves the device / local network (no remote endpoint or external service). */
    val localProcessingOnly: Boolean = false,
    /** Every store holding data encrypts it at rest with an app key. */
    val dataEncryptionEnabled: Boolean = false,
    /** On-device analytics are off. */
    val analyticsDisabled: Boolean = false,
    /** External services in use (remote model endpoints included). */
    val thirdPartyServicesCount: Int = 0,
    /** Items across all stores. */
    val totalDataPoints: Int = 0,
    val lastAuditTimestamp: Long = 0,
    /** Remote model endpoints by role. */
    val remoteEndpoints: Map<String, String> = emptyMap(),
    /** The external services counted in [thirdPartyServicesCount]. */
    val thirdPartyServices: List<ThirdPartyService> = emptyList(),
    /** Stores with data that is not encrypted by the app. */
    val unencryptedStores: List<String> = emptyList(),
    /** Whether cloud sync is on. */
    val syncEnabled: Boolean = false
)

/** One store on the dashboard. */
data class StoreReport(
    val name: String,
    val category: DataCategory,
    val purpose: String,
    val encryptedAtRest: Boolean,
    val inventory: StoreInventory
)

/**
 * Privacy dashboard data
 */
data class PrivacyDashboard(
    val totalDataPoints: Int,
    val dataByCategory: Map<DataCategory, Int>,
    val lastDataAccess: Long?,
    val lastDataDeletion: Long?,
    val recentActivity: List<PrivacyAuditEntry>,
    val privacyScore: Int,
    /** Every registered store and what it holds. */
    val stores: List<StoreReport> = emptyList(),
    /** The status the dashboard was computed from. */
    val status: PrivacyStatus = PrivacyStatus()
)

/**
 * Data entry
 */
data class DataEntry(
    val id: String,
    val category: DataCategory,
    val description: String,
    val purpose: String,
    val timestamp: Long,
    val sensitive: Boolean
)

/**
 * Privacy audit entry
 */
data class PrivacyAuditEntry(
    val id: String,
    val timestamp: Long,
    val action: PrivacyAction,
    val category: DataCategory,
    val description: String
)

/**
 * Data deletion result
 */
data class DataDeletionResult(
    val deletedCount: Int,
    val categoriesAffected: List<DataCategory>,
    val success: Boolean,
    /** Stores that could not be deleted, with the reason. */
    val failures: Map<String, String> = emptyMap()
)

/**
 * Data export
 */
data class DataExport(
    val format: ExportFormat,
    val content: String,
    val timestamp: Long,
    val entryCount: Int
)

/**
 * Privacy compliance report
 */
data class PrivacyComplianceReport(
    val complianceScore: Int,
    val issues: List<ComplianceIssue>,
    val recommendations: List<String>,
    val auditDate: Long
)

/**
 * Compliance issue
 */
data class ComplianceIssue(
    val severity: Severity,
    val category: String,
    val description: String,
    val recommendation: String
)

/**
 * Data category
 */
enum class DataCategory {
    CHAT_HISTORY,
    USER_PREFERENCES,
    AI_INTERACTIONS,
    DOCUMENTS,
    IMAGES,
    VOICE_RECORDINGS,
    LOCATION,
    BIOMETRIC,
    HEALTH,
    /** Accounts and sign-in sessions. */
    ACCOUNT,
    /** On-device usage analytics. */
    USAGE_ANALYTICS,
    /** Cloud-sync copies and queues. */
    SYNC,
    /** Other app files. */
    OTHER,
    SYSTEM
}

/**
 * Privacy action
 */
enum class PrivacyAction {
    SYSTEM_INIT,
    DATA_COLLECTED,
    DATA_ACCESS,
    DATA_MODIFIED,
    DATA_DELETED,
    DATA_EXPORTED,
    SETTINGS_CHANGED
}

/**
 * Export format
 */
enum class ExportFormat {
    JSON,
    CSV,
    XML
}

/**
 * Severity level
 */
enum class Severity {
    LOW,
    MEDIUM,
    HIGH
}
