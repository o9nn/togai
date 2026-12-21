package org.ninelym.layla.tasker

import android.content.Context
import android.util.Log
import org.ninelym.layla.inference.LaylaInferenceService
import org.ninelym.layla.tasker.plugin.TaskerPluginContract
import org.ninelym.llm.LanguageModel
import org.ninelym.llm.LanguageModels
import org.ninelym.llm.ask
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * Tasker Plugin Service
 *
 * The actions and events Layla offers to Tasker (and other Locale-plugin hosts). Tasker configures an
 * action in `TaskerActionEditActivity` and fires it through `TaskerFireReceiver`, which runs it here
 * (via [executeAction]) and returns `%layla_result` to Tasker. Events ([triggerEvent]) are delivered
 * to Tasker with the Locale `REQUEST_QUERY` broadcast and answered by `TaskerQueryReceiver`; this
 * needs an Android [context].
 */
class TaskerPluginService(
    private val inferenceService: LaylaInferenceService = LaylaInferenceService(),
    private val modelProvider: () -> Result<LanguageModel> = { LanguageModels.current() },
    private val outputDir: File = File(System.getProperty("java.io.tmpdir")),
    /** Android context used to broadcast events to Tasker; null disables event delivery. */
    private val context: Context? = null
) {

    private val actions = ConcurrentHashMap<String, TaskerAction>()
    private val events = ConcurrentHashMap<String, TaskerEvent>()
    private val activeInferences = ConcurrentHashMap<String, InferenceTask>()

    @Volatile
    private var isInitialized = false

    init {
        registerDefaultActions()
        registerDefaultEvents()
    }

    /**
     * Enable action execution. When the language model is available this fires the
     * `inference_ready` event. Safe to call more than once (the event fires once).
     */
    suspend fun initialize(): Result<Unit> = runCatching {
        if (isInitialized) return@runCatching
        isInitialized = true
        if (modelProvider().isSuccess) {
            triggerEvent(EVENT_INFERENCE_READY, emptyMap()).onFailure {
                Log.i(TAG, "inference_ready not delivered: ${it.message}")
            }
        }
    }
    
    /**
     * Execute Tasker action
     */
    suspend fun executeAction(
        actionId: String,
        parameters: Map<String, String>
    ): Result<String> {
        if (!isInitialized) {
            return Result.failure(Exception("Service not initialized"))
        }
        
        val action = actions[actionId]
            ?: return Result.failure(Exception("Action not found: $actionId"))
        
        return try {
            val result = action.execute(parameters)
            Result.success(result)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }
    
    /**
     * Perform AI inference in background
     */
    suspend fun inferInBackground(
        prompt: String,
        contextId: String? = null,
        priority: InferencePriority = InferencePriority.NORMAL
    ): Result<String> {
        val taskId = generateTaskId()
        val task = InferenceTask(
            id = taskId,
            prompt = prompt,
            contextId = contextId,
            priority = priority,
            startTime = System.currentTimeMillis(),
            status = TaskStatus.RUNNING
        )
        
        activeInferences[taskId] = task
        
        return try {
            val fullPrompt = if (contextId != null) "Context: $contextId\n$prompt" else prompt
            val response = inferenceService.infer(fullPrompt).map { it.text }
            
            activeInferences.remove(taskId)
            
            // Tell Tasker the background task completed
            response.onSuccess { text ->
                triggerEvent(EVENT_TASK_COMPLETE, mapOf("taskId" to taskId, "result" to text)).onFailure {
                    Log.i(TAG, "task_complete not delivered: ${it.message}")
                }
            }
            
            response
        } catch (e: Exception) {
            activeInferences.remove(taskId)
            Result.failure(e)
        }
    }
    
    /**
     * Get active inference tasks
     */
    fun getActiveTasks(): List<InferenceTask> {
        return activeInferences.values.toList()
    }
    
    /**
     * Cancel inference task
     */
    fun cancelTask(taskId: String): Result<Unit> {
        return try {
            activeInferences.remove(taskId)
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }
    
    /**
     * Register custom action
     */
    fun registerAction(action: TaskerAction): Result<Unit> {
        return try {
            actions[action.id] = action
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }
    
    /**
     * Register event listener
     */
    fun registerEvent(event: TaskerEvent): Result<Unit> {
        return try {
            events[event.id] = event
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }
    
    /**
     * Fire event [eventId] with [data]: calls the event's in-process [TaskerEvent.trigger] listener
     * and asks Tasker (via the Locale `REQUEST_QUERY` broadcast) to evaluate its Layla event
     * profiles; matching profiles receive [data] as `%layla_<key>` variables. Fails for an unknown
     * event, or when there is no Android context to broadcast with.
     */
    fun triggerEvent(eventId: String, data: Map<String, String>): Result<Unit> = runCatching {
        val event = events[eventId] ?: throw NoSuchElementException("Unknown Tasker event: $eventId")
        event.trigger(data)
        val ctx = context ?: throw IllegalStateException("Tasker events need an Android context to broadcast")
        ctx.sendBroadcast(TaskerPluginContract.requestQueryIntent(eventId, data))
    }
    
    /**
     * Get available actions
     */
    fun getAvailableActions(): List<TaskerActionInfo> {
        return actions.values.map { action ->
            TaskerActionInfo(
                id = action.id,
                name = action.name,
                description = action.description,
                parameters = action.parameters
            )
        }
    }
    
    /**
     * Get available events
     */
    fun getAvailableEvents(): List<TaskerEventInfo> {
        return events.values.map { event ->
            TaskerEventInfo(
                id = event.id,
                name = event.name,
                description = event.description
            )
        }
    }
    
    private fun registerDefaultActions() {
        // AI Inference Action: the configured model answers the prompt
        actions["ai_inference"] = TaskerAction(
            id = "ai_inference",
            name = "AI Inference",
            description = "Perform AI inference with given prompt",
            parameters = listOf("prompt", "context"),
            execute = { params ->
                val prompt = params["prompt"]?.takeIf { it.isNotBlank() }
                    ?: throw IllegalArgumentException("prompt is required")
                val context = params["context"].orEmpty()
                val model = modelProvider().getOrThrow()
                model.ask(
                    "You are an automation assistant invoked from Tasker. Reply concisely with just the result." +
                        if (context.isNotBlank()) "\nContext: $context" else "",
                    prompt
                ).getOrThrow()
            }
        )
        
        // Text Processing Action: the model applies the requested operation
        actions["process_text"] = TaskerAction(
            id = "process_text",
            name = "Process Text",
            description = "Process text with AI",
            parameters = listOf("text", "operation"),
            execute = { params ->
                val text = params["text"]?.takeIf { it.isNotBlank() }
                    ?: throw IllegalArgumentException("text is required")
                val operation = params["operation"] ?: "summarize"
                modelProvider().getOrThrow().ask(
                    "Apply this operation to the user's text: $operation. Output only the result.",
                    text
                ).getOrThrow()
            }
        )
        
        // Generate Image Action: the served image model renders it; returns the file path
        actions["generate_image"] = TaskerAction(
            id = "generate_image",
            name = "Generate Image",
            description = "Generate image from text prompt",
            parameters = listOf("prompt", "style"),
            execute = { params ->
                val prompt = params["prompt"]?.takeIf { it.isNotBlank() }
                    ?: throw IllegalArgumentException("prompt is required")
                val style = params["style"]?.takeIf { it.isNotBlank() }
                val bytes = LanguageModels.currentMediaEndpoint().getOrThrow()
                    .generateImage(if (style != null) "$prompt, in $style style" else prompt).getOrThrow()
                File(outputDir, "tasker_image_${System.currentTimeMillis()}.png").apply { writeBytes(bytes) }.absolutePath
            }
        )
    }
    
    private fun registerDefaultEvents() {
        // Task Completed Event
        events[EVENT_TASK_COMPLETE] = TaskerEvent(
            id = EVENT_TASK_COMPLETE,
            name = "Task Completed",
            description = "Triggered when background task completes"
        )
        
        // Inference Ready Event
        events[EVENT_INFERENCE_READY] = TaskerEvent(
            id = EVENT_INFERENCE_READY,
            name = "Inference Ready",
            description = "Triggered when inference service is ready"
        )
    }
    
    private fun generateTaskId(): String {
        return "task_${java.util.UUID.randomUUID()}"
    }

    /** Event ids and the background-worker hook. */
    companion object {
        private const val TAG = "TaskerPluginService"
        /** Fired when a background inference completes. */
        const val EVENT_TASK_COMPLETE = "task_complete"
        /** Fired once the language model is available. */
        const val EVENT_INFERENCE_READY = "inference_ready"

        /**
         * How the plugin receiver's worker finds the service in a (possibly freshly started)
         * process. Defaults to the app container's service; tests may replace it.
         */
        @Volatile
        var workerServiceProvider: (Context) -> TaskerPluginService? = { ctx ->
            (ctx.applicationContext as? org.ninelym.togai.TogaiApplication)?.layla?.taskerService
        }
    }
}

/**
 * Tasker action
 */
data class TaskerAction(
    val id: String,
    val name: String,
    val description: String,
    val parameters: List<String>,
    val execute: suspend (Map<String, String>) -> String
)

/**
 * An event Layla can report to Tasker. [trigger] is an optional in-process listener called whenever
 * the event fires (in addition to the Tasker broadcast).
 */
data class TaskerEvent(
    val id: String,
    val name: String,
    val description: String,
    val trigger: (Map<String, String>) -> Unit = {}
)

/**
 * Inference task
 */
data class InferenceTask(
    val id: String,
    val prompt: String,
    val contextId: String?,
    val priority: InferencePriority,
    val startTime: Long,
    val status: TaskStatus
)

/**
 * Task status
 */
enum class TaskStatus {
    QUEUED,
    RUNNING,
    COMPLETED,
    FAILED,
    CANCELLED
}

/**
 * Inference priority
 */
enum class InferencePriority {
    LOW,
    NORMAL,
    HIGH,
    URGENT
}

/**
 * Action info
 */
data class TaskerActionInfo(
    val id: String,
    val name: String,
    val description: String,
    val parameters: List<String>
)

/**
 * Event info
 */
data class TaskerEventInfo(
    val id: String,
    val name: String,
    val description: String
)
