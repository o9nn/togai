/**
 * LaylaLegacyRoutes.kt - The route table behind the legacy proxy endpoints
 *
 * Each legacy Layla service is a fibre over its name: a finite map
 *
 *     service  ->  { action -> (parameters -> Result<Any>) }
 *
 * The proxy endpoints registered by LaylaAIDIntegration are thin sections of
 * this table: they look up (service, action), coerce the request parameters,
 * call the real Layla service and fold its Result into an AIDResult.
 *
 * Failures are reported, never papered over: a missing or malformed parameter
 * is INVALID_REQUEST, an unknown action is INVALID_REQUEST naming the actions
 * the service does have, and a failing service call is ENDPOINT_NOT_AVAILABLE
 * carrying the service's own error.
 */
package org.ninelym.aid.integration

import org.ninelym.ai.ImageStyle
import org.ninelym.aid.core.AIDErrorCode
import org.ninelym.aid.core.AIDResult
import org.ninelym.layla.LaylaAssistant
import org.ninelym.layla.analytics.HealthDashboard
import org.ninelym.layla.analytics.UsageReport
import org.ninelym.layla.calendar.CalendarEvent
import org.ninelym.layla.chat.Conversation
import org.ninelym.layla.chat.Message
import org.ninelym.layla.cloud.SyncDataType
import org.ninelym.layla.document.Document
import org.ninelym.layla.file.FileInfo
import org.ninelym.layla.inference.InferenceParameters
import org.ninelym.layla.memory.MemoryEntry
import org.ninelym.layla.memory.MemorySearchResult
import org.ninelym.layla.sd.GeneratedImage
import org.ninelym.layla.text.TextProcessingService
import java.io.File

/** One legacy action: request parameters in, the service's result out. */
typealias LegacyRoute = suspend (LegacyParams) -> Result<Any>

/** Pins a lambda to the LegacyRoute shape so its parameter type is known. */
fun route(block: suspend (LegacyParams) -> Result<Any>): LegacyRoute = block

/** Raised for a missing or malformed request parameter; maps to INVALID_REQUEST. */
class LegacyParameterException(message: String) : IllegalArgumentException(message)

/**
 * Typed, lenient view over an endpoint request's parameter map.
 * Numbers arrive as whatever the caller had (Int, Long, Double, String), so every
 * accessor coerces through Number or String before giving up.
 */
class LegacyParams(
    /** The request's parameters as received. */
    val raw: Map<String, Any>
) {

    private fun missing(key: String): Nothing = throw LegacyParameterException("Missing parameter '$key'")
    private fun bad(key: String, want: String): Nothing =
        throw LegacyParameterException("Parameter '$key' must be $want, got ${raw[key]?.let { it::class.simpleName }}")

    /** The non-blank string at [key]; INVALID_REQUEST when missing. */
    fun string(key: String): String = optString(key) ?: missing(key)
    /** The non-blank string at [key], or null. */
    fun optString(key: String): String? = raw[key]?.toString()?.takeIf { it.isNotBlank() }

    /** The integer at [key] (Number or numeric String), or null; malformed values are rejected. */
    fun optLong(key: String): Long? = when (val v = raw[key]) {
        null -> null
        is Number -> v.toLong()
        is String -> v.trim().toLongOrNull() ?: bad(key, "an integer")
        else -> bad(key, "an integer")
    }
    /** The integer at [key]; INVALID_REQUEST when missing. */
    fun long(key: String): Long = optLong(key) ?: missing(key)
    /** [optLong] narrowed to Int. */
    fun optInt(key: String): Int? = optLong(key)?.toInt()

    /** The number at [key] (Number or numeric String), or null; malformed values are rejected. */
    fun optFloat(key: String): Float? = when (val v = raw[key]) {
        null -> null
        is Number -> v.toFloat()
        is String -> v.trim().toFloatOrNull() ?: bad(key, "a number")
        else -> bad(key, "a number")
    }

    /** The boolean at [key] (Boolean or "true"/"false"), or null; malformed values are rejected. */
    fun optBoolean(key: String): Boolean? = when (val v = raw[key]) {
        null -> null
        is Boolean -> v
        is String -> v.trim().lowercase().toBooleanStrictOrNull() ?: bad(key, "a boolean")
        else -> bad(key, "a boolean")
    }

    /** The strings at [key] (an Iterable or a comma-separated String); empty when absent. */
    fun stringList(key: String): List<String> = when (val v = raw[key]) {
        null -> emptyList()
        is Iterable<*> -> v.mapNotNull { it?.toString() }
        is String -> v.split(',').map { it.trim() }.filter { it.isNotEmpty() }
        else -> bad(key, "a list of strings")
    }

    /** The map at [key] with keys and values as strings; empty when absent. */
    fun stringMap(key: String): Map<String, String> = when (val v = raw[key]) {
        null -> emptyMap()
        is Map<*, *> -> v.entries.filter { it.key != null && it.value != null }
            .associate { it.key.toString() to it.value.toString() }
        else -> bad(key, "a map")
    }

    /** The enum constant named at [key] (case-insensitive), or null; unknown names are rejected. */
    inline fun <reified E : Enum<E>> optEnum(key: String): E? {
        val name = optString(key) ?: return null
        return enumValues<E>().firstOrNull { it.name.equals(name, ignoreCase = true) }
            ?: throw LegacyParameterException(
                "Parameter '$key' must be one of ${enumValues<E>().joinToString { it.name.lowercase() }}, got '$name'"
            )
    }
}

/** A map without null values, so results stay Map<String, Any>. */
private fun fields(vararg pairs: Pair<String, Any?>): Map<String, Any> =
    pairs.mapNotNull { (k, v) -> v?.let { k to it } }.toMap()

private fun <T> Result<T>.mapAny(f: (T) -> Any): Result<Any> = map(f)
private fun ok(value: Any): Result<Any> = Result.success(value)

// ============= Projections of Layla's data classes =============

internal fun Message.toFields() = fields(
    "messageId" to id, "conversationId" to conversationId, "role" to role.name.lowercase(),
    "content" to content, "timestamp" to timestamp, "state" to state.name.lowercase(),
    "error" to error, "inferenceTimeMs" to inferenceTimeMs
)

internal fun Conversation.toFields() = fields(
    "conversationId" to id, "title" to title, "createdAt" to createdAt,
    "updatedAt" to updatedAt, "messageCount" to messages.size, "characterId" to characterId
)

internal fun MemoryEntry.toFields() = fields(
    "memoryId" to id, "content" to content, "source" to sourceDisplay, "sourcePackage" to sourcePackage,
    "sourceLabel" to sourceLabel, "tags" to tags, "createdAt" to createdAt, "updatedAt" to updatedAt,
    "accessCount" to accessCount, "embeddingModel" to embeddingModel
)

internal fun MemorySearchResult.toFields() = fields(
    "ranking" to ranking.name.lowercase(), "fallbackReason" to fallbackReason,
    "hits" to hits.map { it.entry.toFields() + ("score" to it.score) }
)

internal fun FileInfo.toFields() = fields(
    "path" to path, "name" to name, "size" to size, "isDirectory" to isDirectory,
    "lastModified" to lastModified, "mimeType" to mimeType
)

internal fun GeneratedImage.toFields() = fields(
    "imageId" to id, "prompt" to prompt, "imagePath" to imagePath, "timestamp" to timestamp,
    "style" to style.name.lowercase(), "model" to model
)

internal fun CalendarEvent.toFields() = fields(
    "eventId" to id, "calendarId" to calendarId, "title" to title, "description" to description,
    "startTime" to startTime, "endTime" to endTime, "location" to location, "reminder" to reminder
)

internal fun Document.toFields() = fields(
    "documentId" to id, "filePath" to filePath, "fileName" to fileName, "fileSize" to fileSize,
    "mimeType" to mimeType, "pageCount" to pageCount, "hasText" to (extractedText != null)
)

internal fun HealthDashboard.toFields() = fields(
    "status" to systemStatus.name.lowercase(), "uptime" to uptime, "totalEvents" to totalEvents,
    "totalErrors" to totalErrors, "errorRate" to errorRate, "avgResponseTime" to avgResponseTime,
    "memoryHealthy" to memoryHealthy, "performanceHealthy" to performanceHealthy
)

internal fun UsageReport.toFields() = fields(
    "periodMs" to periodMs, "totalEvents" to totalEvents, "totalUserActions" to totalUserActions,
    "totalSessions" to totalSessions, "topFeatures" to topFeatures, "avgSessionDuration" to avgSessionDuration
)

/**
 * The route table for one LaylaAssistant. Service names match the keys used by
 * LaylaAIDIntegration's legacy bridge (endpoint "layla_<service>"); each route calls
 * the assistant's live service of that name.
 */
class LaylaLegacyRoutes(private val assistant: LaylaAssistant) {

    private fun inferenceParameters(p: LegacyParams): InferenceParameters {
        val d = InferenceParameters.default()
        return InferenceParameters(
            temperature = p.optFloat("temperature") ?: d.temperature,
            topP = p.optFloat("topP") ?: d.topP,
            topK = p.optInt("topK") ?: d.topK,
            maxTokens = p.optInt("maxTokens") ?: d.maxTokens,
            contextSize = p.optInt("contextSize") ?: d.contextSize,
            repeatPenalty = p.optFloat("repeatPenalty") ?: d.repeatPenalty,
            seed = p.optInt("seed") ?: d.seed,
            systemPrompt = p.optString("systemPrompt") ?: d.systemPrompt
        )
    }

    private val inference: Map<String, LegacyRoute> = mapOf(
        "infer" to route { p ->
            assistant.inferenceService.infer(p.string("prompt"), inferenceParameters(p)).mapAny {
                fields("text" to it.text, "tokensGenerated" to it.tokensGenerated,
                    "inferenceTimeMs" to it.inferenceTimeMs, "model" to it.modelName)
            }
        },
        "history" to route { _ ->
            ok(assistant.inferenceService.getHistory().map {
                fields("role" to it.role, "content" to it.content, "timestamp" to it.timestamp)
            })
        },
        "clear_history" to route { _ -> assistant.inferenceService.clearHistory(); ok(fields("cleared" to true)) }
    )

    private val chat: Map<String, LegacyRoute> = mapOf(
        "create_conversation" to route { p ->
            val service = assistant.chatService
            val title = p.optString("title") ?: "New Chat"
            val id = p.optString("characterId")?.let { service.createConversation(title, it) }
                ?: service.createConversation(title)
            ok(fields("conversationId" to id))
        },
        "send" to route { p ->
            val service = assistant.chatService
            val text = p.string("message")
            val conversationId = p.optString("conversationId")
            val result = if (conversationId != null) service.sendMessage(conversationId, text, inferenceParameters(p))
                         else service.sendMessage(text, inferenceParameters(p))
            result.mapAny { it.toFields() }
        },
        "get_conversation" to route { p ->
            val id = p.string("conversationId")
            assistant.chatService.getConversation(id)
                ?.let { c -> ok(c.toFields() + ("messages" to c.messages.map { it.toFields() })) }
                ?: Result.failure(NoSuchElementException("No conversation '$id'"))
        },
        "list_conversations" to route { _ -> ok(assistant.chatService.getAllConversations().map { it.toFields() }) },
        "delete_conversation" to route { p ->
            ok(fields("deleted" to assistant.chatService.deleteConversation(p.string("conversationId"))))
        }
    )

    private val textProcessing: Map<String, LegacyRoute> = mapOf(
        "remember" to route { p ->
            val text = p.string("text")
            val tags = if (p.raw.containsKey("tags")) p.stringList("tags") else TextProcessingService.autoTags(text)
            assistant.textProcessingService
                .rememberText(text, p.optString("sourcePackage"), p.optString("sourceLabel") ?: p.optString("source"), tags)
                .mapAny { it.entry.toFields() + fields("embeddingError" to it.embeddingError) }
        },
        "chat_with_text" to route { p ->
            assistant.textProcessingService
                .askAboutText(p.string("text"), p.optString("question"), p.optString("sourceLabel") ?: p.optString("source"))
                .mapAny { fields("answer" to it) }
        },
        "search" to route { p ->
            ok(assistant.textProcessingService.searchMemories(p.string("query"), p.optInt("limit") ?: 10).toFields())
        },
        "get" to route { p ->
            val id = p.string("memoryId")
            assistant.memoryStore.get(id)?.let { ok(it.toFields()) }
                ?: Result.failure(NoSuchElementException("No memory '$id'"))
        },
        "forget" to route { p -> ok(fields("deleted" to assistant.memoryStore.delete(p.string("memoryId")))) }
    )

    private val fileAccess: Map<String, LegacyRoute> = mapOf(
        "read" to route { p -> assistant.fileAccessService.readTextFile(p.string("path")).mapAny { fields("content" to it) } },
        "write" to route { p ->
            val path = p.string("path")
            assistant.fileAccessService.writeTextFile(path, p.string("content")).mapAny { fields("path" to path) }
        },
        "delete" to route { p -> assistant.fileAccessService.deleteFile(p.string("path")).mapAny { fields("deleted" to it) } },
        "info" to route { p -> assistant.fileAccessService.getFileInfo(p.string("path")).mapAny { it.toFields() } },
        "list" to route { p ->
            assistant.fileAccessService.listFiles(p.string("path")).mapAny { files -> files.map { it.toFields() } }
        }
    )

    private val notification: Map<String, LegacyRoute> = mapOf(
        "show" to route { p ->
            assistant.notificationService
                .showSimpleNotification(p.string("title"), p.string("body"), p.optString("channelId") ?: "default")
                .mapAny { fields("notificationId" to it) }
        },
        "cancel" to route { p ->
            val id = p.string("notificationId")
            assistant.notificationService.cancelNotification(id).mapAny { fields("cancelled" to id) }
        },
        "cancel_all" to route { _ -> assistant.notificationService.cancelAllNotifications().mapAny { fields("cancelled" to "all") } }
    )

    private val voiceInput: Map<String, LegacyRoute> = mapOf(
        "transcribe" to route { p ->
            val file = File(p.string("audioPath"))
            if (!file.isFile) Result.failure(LegacyParameterException("No audio file at '${file.path}'"))
            else assistant.voiceInputService.transcribe(file, p.optString("language")).mapAny { fields("text" to it) }
        },
        "languages" to route { _ -> assistant.voiceInputService.getSupportedLanguages().mapAny { it } }
    )

    private val voiceOutput: Map<String, LegacyRoute> = mapOf(
        "speak" to route { p ->
            assistant.voiceOutputService.speak(
                p.string("text"), p.optString("characterId"),
                pitch = p.optFloat("pitch") ?: 1.0f, rate = p.optFloat("rate") ?: 1.0f, volume = p.optFloat("volume") ?: 1.0f
            ).mapAny { fields("spoken" to true) }
        },
        "synthesize" to route { p ->
            assistant.voiceOutputService.synthesize(p.string("text"), p.optString("characterId"), p.optFloat("rate") ?: 1.0f)
                .mapAny { fields("audioPath" to it.absolutePath) }
        },
        "stop" to route { _ -> assistant.voiceOutputService.stop().mapAny { fields("stopped" to true) } }
    )

    private val stableDiffusion: Map<String, LegacyRoute> = mapOf(
        "generate" to route { p ->
            assistant.sdService.generateImage(
                prompt = p.string("prompt"),
                style = p.optEnum<ImageStyle>("style") ?: ImageStyle.DEFAULT,
                negativePrompt = p.optString("negativePrompt"),
                steps = p.optInt("steps") ?: 20,
                guidanceScale = p.optFloat("guidanceScale") ?: 7.5f,
                seed = p.optLong("seed")
            ).mapAny { it.toFields() }
        },
        "history" to route { _ -> ok(assistant.sdService.getHistory().map { it.image.toFields() }) },
        "cancel" to route { p ->
            val id = p.string("taskId")
            assistant.sdService.cancelTask(id).mapAny { fields("cancelled" to id) }
        }
    )

    private val calendar: Map<String, LegacyRoute> = mapOf(
        "create_from_text" to route { p ->
            assistant.calendarService.createEventFromNaturalLanguage(p.string("description")).mapAny { it.toFields() }
        },
        "upcoming" to route { p ->
            assistant.calendarService.getUpcomingEvents(p.optInt("count") ?: 10).mapAny { events -> events.map { it.toFields() } }
        },
        "events" to route { p ->
            assistant.calendarService
                .getEvents(p.long("startTime"), p.long("endTime"), p.optString("calendarId"))
                .mapAny { events -> events.map { it.toFields() } }
        },
        "delete" to route { p ->
            val id = p.string("eventId")
            assistant.calendarService.deleteEvent(id).mapAny { fields("deleted" to id) }
        }
    )

    private val document: Map<String, LegacyRoute> = mapOf(
        "load" to route { p -> assistant.documentService.loadDocument(p.string("path")).mapAny { it.toFields() } },
        "extract_text" to route { p ->
            assistant.documentService.extractText(p.string("documentId")).mapAny { fields("text" to it) }
        },
        "summarize" to route { p ->
            assistant.documentService.summarizeDocument(
                p.string("documentId"), maxLength = p.optInt("maxLength") ?: 500, useAI = p.optBoolean("useAI") ?: true
            ).mapAny {
                fields("documentId" to it.documentId, "summary" to it.summary,
                    "keyPoints" to it.keyPoints, "wordCount" to it.wordCount)
            }
        },
        "ask" to route { p ->
            assistant.documentService.askQuestion(p.string("documentId"), p.string("question")).mapAny {
                fields("documentId" to it.documentId, "question" to it.question, "answer" to it.answer,
                    "confidence" to it.confidence, "passages" to it.relevantPassages)
            }
        },
        "categorize" to route { p ->
            assistant.documentService.categorizeDocument(p.string("documentId")).mapAny {
                fields("documentId" to it.documentId, "category" to it.primaryCategory,
                    "subcategories" to it.subcategories, "tags" to it.tags, "confidence" to it.confidence)
            }
        },
        "delete" to route { p ->
            val id = p.string("documentId")
            assistant.documentService.deleteDocument(id).mapAny { fields("deleted" to id) }
        }
    )

    private val cloudSync: Map<String, LegacyRoute> = mapOf(
        "push" to route { p ->
            val type = p.optEnum<SyncDataType>("dataType") ?: throw LegacyParameterException("Missing parameter 'dataType'")
            @Suppress("UNCHECKED_CAST")
            val data = (p.raw["data"] as? Map<String, Any>) ?: throw LegacyParameterException("Missing parameter 'data'")
            assistant.cloudSyncService.syncToCloud(type, data).mapAny {
                fields("success" to it.success, "timestamp" to it.timestamp, "bytes" to it.bytesTransferred)
            }
        },
        "pull" to route { p ->
            val type = p.optEnum<SyncDataType>("dataType") ?: throw LegacyParameterException("Missing parameter 'dataType'")
            assistant.cloudSyncService.syncFromCloud(type).mapAny { it }
        },
        "full_sync" to route { _ ->
            assistant.cloudSyncService.performFullSync().mapAny {
                fields("success" to it.success, "syncedTypes" to it.syncedTypes.map { t -> t.name.lowercase() },
                    "timestamp" to it.timestamp)
            }
        },
        "stats" to route { _ ->
            val s = assistant.cloudSyncService.getSyncStatistics()
            ok(fields("enabled" to s.enabled, "lastSyncTime" to s.lastSyncTime, "deviceCount" to s.deviceCount,
                "pendingOperations" to s.pendingOperations, "totalDataSynced" to s.totalDataSynced))
        }
    )

    private val analytics: Map<String, LegacyRoute> = mapOf(
        "track" to route { p ->
            val name = p.string("event")
            assistant.analyticsService.trackEvent(name, p.stringMap("properties"))
            ok(fields("tracked" to name))
        },
        "health" to route { _ -> ok(assistant.analyticsService.getHealthDashboard().toFields()) },
        "usage" to route { p -> ok(assistant.analyticsService.getUsageReport(p.optLong("periodMs") ?: 86_400_000L).toFields()) }
    )

    /** service name -> action -> route */
    val table: Map<String, Map<String, LegacyRoute>> = mapOf(
        "inference" to inference,
        "chat" to chat,
        "text_processing" to textProcessing,
        "file_access" to fileAccess,
        "notification" to notification,
        "voice_input" to voiceInput,
        "voice_output" to voiceOutput,
        "stable_diffusion" to stableDiffusion,
        "calendar" to calendar,
        "document" to document,
        "cloud_sync" to cloudSync,
        "analytics" to analytics
    )

    /** The actions [service] accepts, or an empty set for an unknown service. */
    fun actions(service: String): Set<String> = table[service]?.keys ?: emptySet()

    /**
     * Run (service, action) against the live Layla service and fold the outcome
     * into an AIDResult. Every failure path is explicit.
     */
    suspend fun dispatch(service: String, action: String, parameters: Map<String, Any>): AIDResult<Any> {
        val routes = table[service] ?: return AIDResult.Error(
            AIDErrorCode.ENDPOINT_NOT_AVAILABLE, "No legacy Layla service '$service'"
        )
        val route = routes[action] ?: return AIDResult.Error(
            AIDErrorCode.INVALID_REQUEST,
            "Unknown action '$action' for layla_$service; available: ${routes.keys.sorted().joinToString()}"
        )
        val outcome = try {
            route(LegacyParams(parameters))
        } catch (e: LegacyParameterException) {
            return AIDResult.Error(AIDErrorCode.INVALID_REQUEST, "layla_$service.$action: ${e.message}", e)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
        return outcome.fold(
            onSuccess = { AIDResult.Success(it) },
            onFailure = { e ->
                if (e is LegacyParameterException) AIDResult.Error(AIDErrorCode.INVALID_REQUEST, "layla_$service.$action: ${e.message}", e)
                else AIDResult.Error(AIDErrorCode.ENDPOINT_NOT_AVAILABLE, "layla_$service.$action failed: ${e.message}", e)
            }
        )
    }
}
