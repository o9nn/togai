package org.ninelym.layla.tasker

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.ninelym.llm.GenerationOptions
import org.ninelym.llm.LanguageModel
import org.ninelym.llm.LanguageModels
import org.ninelym.llm.ask
import java.util.UUID

/**
 * Advanced Tasker Workflows Service
 *
 * Multi-step workflows with AI steps (the configured model answers), AI yes/no decisions, variable
 * conditions, branching ([WorkflowStep.nextStep] / [WorkflowStep.elseBranch]) and notifications.
 *
 * With a [store] (Room, [WorkflowDatabase]) workflows and their run history survive restarts; call
 * [initialize] once to load them. With a [scheduler] (WorkManager) SCHEDULED triggers really run, in
 * the background, per [WorkflowSchedule]. Workflows containing custom lambdas
 * ([WorkflowAction.Custom], [WorkflowCondition.Custom]) can't be stored: they are kept in memory only
 * ([Workflow.persisted] is false) and can't have a SCHEDULED trigger. A run that executes more than
 * [maxSteps] steps fails, which stops branching loops.
 *
 * Phase 3: Integration
 */
class AdvancedTaskerWorkflowService(
    private val modelProvider: () -> Result<LanguageModel> = { LanguageModels.current() },
    /** Delivers SendNotification steps; returns the notification id. */
    private val notifier: (suspend (message: String) -> Result<String>)? = null,
    /** Persistent storage; null keeps workflows in memory only. */
    private val store: WorkflowStore? = null,
    /** Background scheduling of SCHEDULED triggers; null means such triggers are rejected. */
    private val scheduler: WorkflowScheduler? = null,
    /** Most steps one run may execute before it is failed as a probable loop. */
    private val maxSteps: Int = DEFAULT_MAX_STEPS
) {

    // State flows for reactive updates
    private val _workflows = MutableStateFlow<List<Workflow>>(emptyList())

    /** All workflows. */
    val workflows: StateFlow<List<Workflow>> = _workflows.asStateFlow()

    private val _activeWorkflows = MutableStateFlow<List<WorkflowExecution>>(emptyList())

    /** Runs in progress. */
    val activeWorkflows: StateFlow<List<WorkflowExecution>> = _activeWorkflows.asStateFlow()

    private val _workflowHistory = MutableStateFlow<List<WorkflowExecution>>(emptyList())

    /** Finished runs, newest first. */
    val workflowHistory: StateFlow<List<WorkflowExecution>> = _workflowHistory.asStateFlow()

    private val loadLock = Mutex()
    @Volatile private var loaded = store == null

    /**
     * Load stored workflows and history, and (re)schedule enabled SCHEDULED workflows. Safe to call
     * more than once.
     */
    suspend fun initialize(): Result<Unit> = runCatching { ensureLoaded() }

    private suspend fun ensureLoaded() {
        if (loaded) return
        val store = store ?: return
        loadLock.withLock {
            if (loaded) return
            val stored = withContext(Dispatchers.IO) { store.loadWorkflows() }
            val history = withContext(Dispatchers.IO) { store.loadExecutions(HISTORY_LIMIT) }
            val storedIds = stored.map { it.id }.toSet()
            _workflows.value = stored + _workflows.value.filter { it.id !in storedIds }
            _workflowHistory.value = (_workflowHistory.value + history).distinctBy { it.id }.sortedByDescending { it.startTime }
            loaded = true
            stored.filter { it.enabled && it.trigger?.type == TriggerType.SCHEDULED }.forEach { workflow ->
                scheduler?.let { s -> withContext(Dispatchers.IO) { s.schedule(workflow) } }
            }
        }
    }

    /**
     * Create (and, with a store, save) a workflow. A SCHEDULED [trigger] is scheduled right away.
     * Throws [IllegalArgumentException] for invalid step references or schedules, and
     * [IllegalStateException] for a SCHEDULED trigger without a scheduler.
     */
    suspend fun createWorkflow(
        name: String,
        description: String,
        steps: List<WorkflowStep>,
        trigger: WorkflowTrigger? = null
    ): Workflow {
        ensureLoaded()
        val workflow = Workflow(
            id = "workflow_${UUID.randomUUID()}",
            name = name,
            description = description,
            steps = steps,
            trigger = trigger,
            createdAt = System.currentTimeMillis()
        )
        return save(workflow)
    }

    /** Validates, stores, (re)schedules and publishes [workflow]. */
    private suspend fun save(workflow: Workflow): Workflow {
        validate(workflow)
        val persistable = WorkflowCodec.isPersistable(workflow.steps)
        val scheduled = workflow.trigger?.type == TriggerType.SCHEDULED
        if (scheduled) {
            WorkflowSchedule.parse(workflow.trigger?.schedule)
            check(scheduler != null) { "Scheduled workflows need WorkManager; this service has no scheduler (no Android context)" }
            if (!persistable) {
                throw WorkflowNotPersistableException("A scheduled workflow can't contain custom code steps, because it must be stored to run later")
            }
        }
        val saved = workflow.copy(persisted = store != null && persistable)
        if (saved.persisted) withContext(Dispatchers.IO) { store!!.saveWorkflow(saved) }
        scheduler?.let { s ->
            withContext(Dispatchers.IO) {
                if (scheduled && saved.enabled) s.schedule(saved) else s.cancel(saved.id)
            }
        }
        _workflows.value = _workflows.value.filter { it.id != saved.id } + saved
        return saved
    }

    private fun validate(workflow: Workflow) {
        when (workflow.trigger?.type) {
            TriggerType.CONDITION_BASED -> throw IllegalArgumentException(
                "CONDITION_BASED triggers aren't supported; use a SCHEDULED trigger with a condition step"
            )
            TriggerType.EVENT_BASED -> require(!workflow.trigger.event.isNullOrBlank()) { "An EVENT_BASED trigger needs an event name" }
            else -> Unit
        }
        val ids = workflow.steps.map { it.id }
        require(ids.size == ids.toSet().size) { "Workflow step ids must be unique" }
        workflow.steps.forEach { step ->
            listOfNotNull(step.nextStep, step.elseBranch).forEach { target ->
                require(target in 0..workflow.steps.size) {
                    "Step '${step.id}' jumps to $target, outside 0..${workflow.steps.size} (${workflow.steps.size} ends the workflow)"
                }
            }
        }
    }

    /**
     * Enable or disable a workflow; a disabled SCHEDULED workflow stops being scheduled.
     */
    suspend fun setWorkflowEnabled(workflowId: String, enabled: Boolean): Result<Workflow> = runCatching {
        ensureLoaded()
        val workflow = getWorkflow(workflowId) ?: throw NoSuchElementException("Workflow not found: $workflowId")
        save(workflow.copy(enabled = enabled))
    }

    /**
     * Run workflow [workflowId] now with [context] as its initial variables. The run is recorded in
     * [workflowHistory] (and the store).
     */
    suspend fun executeWorkflow(
        workflowId: String,
        context: Map<String, Any> = emptyMap()
    ): Result<WorkflowExecution> {
        return try {
            ensureLoaded()
            val workflow = _workflows.value.find { it.id == workflowId }
                ?: return Result.failure(NoSuchElementException("Workflow not found: $workflowId"))

            val execution = WorkflowExecution(
                id = "exec_${UUID.randomUUID()}",
                workflowId = workflowId,
                startTime = System.currentTimeMillis(),
                status = WorkflowStatus.RUNNING,
                context = context.toMutableMap()
            )

            _activeWorkflows.value = _activeWorkflows.value + execution

            val result = try {
                executeWorkflowSteps(workflow, execution)
            } finally {
                _activeWorkflows.value = _activeWorkflows.value.filter { it.id != execution.id }
            }

            val completedExecution = execution.copy(
                endTime = System.currentTimeMillis(),
                status = if (result.isSuccess) WorkflowStatus.COMPLETED else WorkflowStatus.FAILED,
                result = result.getOrNull(),
                error = result.exceptionOrNull()?.let { it.message ?: it.toString() }
            )

            _workflowHistory.value = (listOf(completedExecution) + _workflowHistory.value).take(HISTORY_LIMIT)
            if (workflow.persisted) store?.let { withContext(Dispatchers.IO) { it.saveExecution(completedExecution) } }

            Result.success(completedExecution)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * Execute workflow steps with decision tree logic
     */
    private suspend fun executeWorkflowSteps(
        workflow: Workflow,
        execution: WorkflowExecution
    ): Result<Any?> {
        return try {
            var currentStepIndex = 0
            var executed = 0
            val results = mutableMapOf<String, Any?>()

            while (currentStepIndex < workflow.steps.size) {
                if (++executed > maxSteps) {
                    throw IllegalStateException(
                        "Workflow '${workflow.name}' exceeded $maxSteps steps; its nextStep/elseBranch jumps probably loop"
                    )
                }
                val step = workflow.steps[currentStepIndex]

                // Check condition if exists
                if (step.condition != null) {
                    val conditionMet = evaluateCondition(step.condition, execution.context, results)
                    if (!conditionMet) {
                        // Skip to else branch or next step
                        currentStepIndex = step.elseBranch ?: (currentStepIndex + 1)
                        continue
                    }
                }

                // Execute step
                val stepResult = executeStep(step, execution.context)
                results[step.id] = stepResult

                // Store result in context for future steps
                execution.context[step.id] = stepResult ?: Unit
                (step.action as? WorkflowAction.SetVariable)?.let { execution.context[it.name] = it.value }

                // Determine next step
                currentStepIndex = step.nextStep ?: (currentStepIndex + 1)
            }

            Result.success(results)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * Execute a single workflow step
     */
    private suspend fun executeStep(step: WorkflowStep, context: Map<String, Any>): Any? {
        return when (step.action) {
            is WorkflowAction.AIInference -> {
                val prompt = substituteVariables(step.action.prompt, context)
                modelProvider().getOrThrow().ask(
                    "You are a step in an automation workflow. Reply with just the result.",
                    prompt
                ).getOrThrow()
            }
            is WorkflowAction.SendNotification -> {
                val message = substituteVariables(step.action.message, context)
                val send = notifier ?: throw IllegalStateException("No notifier configured for SendNotification steps")
                send(message).getOrThrow()
            }
            is WorkflowAction.Custom -> {
                step.action.execute(context)
            }
            is WorkflowAction.Delay -> {
                kotlinx.coroutines.delay(step.action.milliseconds)
                Unit
            }
            is WorkflowAction.SetVariable -> {
                step.action.value
            }
        }
    }
    
    /**
     * Evaluate a condition
     */
    private suspend fun evaluateCondition(
        condition: WorkflowCondition,
        context: Map<String, Any>,
        results: Map<String, Any?>
    ): Boolean {
        return when (condition) {
            is WorkflowCondition.VariableEquals -> {
                val value = context[condition.variable] ?: results[condition.variable]
                value == condition.expectedValue
            }
            is WorkflowCondition.VariableContains -> {
                val value = context[condition.variable]?.toString() ?: ""
                value.contains(condition.substring)
            }
            is WorkflowCondition.AIDecision -> {
                // Use AI to make decision
                makeAIDecision(condition.prompt, context)
            }
            is WorkflowCondition.TimeBasedCondition -> {
                val currentHour = java.time.LocalTime.now().hour
                currentHour in condition.startHour..condition.endHour
            }
            is WorkflowCondition.Custom -> {
                condition.evaluate(context, results)
            }
        }
    }
    
    /**
     * Make an AI-powered decision: the model answers the yes/no question given the context
     */
    private suspend fun makeAIDecision(prompt: String, context: Map<String, Any>): Boolean {
        val question = substituteVariables(prompt, context)
        val facts = context.entries.joinToString("\n") { "${it.key}: ${it.value}" }
        val answer = modelProvider().getOrThrow().ask(
            "Decide a workflow condition. Answer with exactly YES or NO.",
            (if (facts.isNotBlank()) "Context:\n$facts\n\n" else "") + "Question: $question",
            GenerationOptions(temperature = 0f, maxTokens = 3)
        ).getOrThrow().trim().uppercase()
        return when {
            answer.startsWith("YES") -> true
            answer.startsWith("NO") -> false
            else -> throw IllegalStateException("Model gave no yes/no decision: $answer")
        }
    }
    
    /**
     * Substitute variables in a string
     */
    private fun substituteVariables(text: String, context: Map<String, Any>): String {
        var result = text
        context.forEach { (key, value) ->
            result = result.replace("{{$key}}", value.toString())
        }
        return result
    }
    
    /**
     * Create a workflow template
     */
    fun createWorkflowTemplate(
        name: String,
        description: String,
        steps: List<WorkflowStep>
    ): WorkflowTemplate {
        return WorkflowTemplate(
            id = "template_${System.currentTimeMillis()}",
            name = name,
            description = description,
            steps = steps,
            createdAt = System.currentTimeMillis()
        )
    }
    
    /**
     * Apply workflow template to create a new workflow
     */
    suspend fun applyTemplate(
        template: WorkflowTemplate,
        customizations: Map<String, Any> = emptyMap()
    ): Workflow {
        return createWorkflow(
            name = customizations["name"] as? String ?: template.name,
            description = customizations["description"] as? String ?: template.description,
            steps = template.steps
        )
    }
    
    /**
     * Analyze workflow performance
     */
    fun analyzeWorkflow(workflowId: String): WorkflowAnalytics {
        val executions = _workflowHistory.value.filter { it.workflowId == workflowId }
        
        if (executions.isEmpty()) {
            return WorkflowAnalytics(
                workflowId = workflowId,
                totalExecutions = 0,
                successRate = 0.0,
                averageExecutionTime = 0L,
                failureReasons = emptyMap()
            )
        }
        
        val successful = executions.count { it.status == WorkflowStatus.COMPLETED }
        val executionTimes = executions.mapNotNull { execution ->
            execution.endTime?.let { it - execution.startTime }
        }
        
        return WorkflowAnalytics(
            workflowId = workflowId,
            totalExecutions = executions.size,
            successRate = successful.toDouble() / executions.size,
            averageExecutionTime = executionTimes.average().toLong(),
            failureReasons = executions.filter { it.status == WorkflowStatus.FAILED }
                .groupingBy { it.error ?: "unknown" }.eachCount()
        )
    }
    
    /**
     * Optimize workflow based on execution history
     */
    suspend fun optimizeWorkflow(workflowId: String): Result<Workflow> {
        return try {
            ensureLoaded()
            val workflow = _workflows.value.find { it.id == workflowId }
                ?: return Result.failure(Exception("Workflow not found: $workflowId"))
            
            val analytics = analyzeWorkflow(workflowId)
            val model = modelProvider().getOrThrow()
            
            // The model rewrites each AI step's prompt in light of how the workflow has performed;
            // step structure (and therefore branching) is left intact
            val history = "Runs: ${analytics.totalExecutions}, success rate ${"%.0f".format(analytics.successRate * 100)}%" +
                if (analytics.failureReasons.isNotEmpty()) ", failures: ${analytics.failureReasons}" else ""
            val steps = workflow.steps.map { step ->
                val action = step.action as? WorkflowAction.AIInference ?: return@map step
                val improved = model.ask(
                    "You improve prompts used inside an automation workflow named \"${workflow.name}\" " +
                        "(${workflow.description}). $history. Rewrite the prompt to be clearer and more reliable. " +
                        "Keep every {{variable}} placeholder exactly. Output only the new prompt.",
                    action.prompt,
                    GenerationOptions(temperature = 0.2f, maxTokens = 300)
                ).getOrThrow().trim()
                val keepsVariables = Regex("\\{\\{\\w+}}").findAll(action.prompt).all { it.value in improved }
                if (keepsVariables && improved.isNotBlank()) step.copy(action = WorkflowAction.AIInference(improved)) else step
            }
            Result.success(save(workflow.copy(steps = steps)))
        } catch (e: Exception) {
            Result.failure(e)
        }
    }
    
    /**
     * Get workflow by ID
     */
    fun getWorkflow(workflowId: String): Workflow? {
        return _workflows.value.find { it.id == workflowId }
    }
    
    /**
     * Delete a workflow, its stored history and its schedule.
     */
    suspend fun deleteWorkflow(workflowId: String): Result<Unit> = runCatching {
        ensureLoaded()
        withContext(Dispatchers.IO) {
            store?.deleteWorkflow(workflowId)
            scheduler?.cancel(workflowId)
        }
        _workflows.value = _workflows.value.filter { it.id != workflowId }
        _workflowHistory.value = _workflowHistory.value.filter { it.workflowId != workflowId }
    }

    /**
     * Run every enabled EVENT_BASED workflow whose [WorkflowTrigger.event] is [event], with
     * [variables] as context. Returns one result per workflow run.
     */
    suspend fun fireEvent(event: String, variables: Map<String, Any> = emptyMap()): List<Result<WorkflowExecution>> {
        ensureLoaded()
        return _workflows.value
            .filter { it.enabled && it.trigger?.type == TriggerType.EVENT_BASED && it.trigger.event == event }
            .map { executeWorkflow(it.id, variables) }
    }

    /**
     * Get workflow execution history
     */
    fun getWorkflowHistory(workflowId: String): List<WorkflowExecution> {
        return _workflowHistory.value.filter { it.workflowId == workflowId }
    }

    /** Limits and the background-worker hook. */
    companion object {
        /** Default [maxSteps]. */
        const val DEFAULT_MAX_STEPS = 100
        private const val HISTORY_LIMIT = 500

        /**
         * How [WorkflowTriggerWorker] finds the service in a (possibly freshly started) process.
         * Defaults to the app container's service; tests may replace it.
         */
        @Volatile
        var workerServiceProvider: (Context) -> AdvancedTaskerWorkflowService? = { context ->
            (context.applicationContext as? org.ninelym.togai.TogaiApplication)?.layla?.advancedWorkflowService
        }
    }
}

// Data classes

/**
 * A workflow: ordered steps plus an optional trigger.
 */
data class Workflow(
    val id: String,
    val name: String,
    val description: String,
    val steps: List<WorkflowStep>,
    val trigger: WorkflowTrigger?,
    val createdAt: Long,
    val enabled: Boolean = true,
    /** Whether the workflow is stored (survives restarts); false for in-memory-only workflows. */
    val persisted: Boolean = false
)

data class WorkflowStep(
    val id: String,
    val name: String,
    val action: WorkflowAction,
    val condition: WorkflowCondition? = null,
    val nextStep: Int? = null,
    val elseBranch: Int? = null
)

sealed class WorkflowAction {
    data class AIInference(val prompt: String) : WorkflowAction()
    data class SendNotification(val message: String) : WorkflowAction()
    data class Delay(val milliseconds: Long) : WorkflowAction()
    data class SetVariable(val name: String, val value: Any) : WorkflowAction()
    data class Custom(val execute: suspend (Map<String, Any>) -> Any?) : WorkflowAction()
}

sealed class WorkflowCondition {
    data class VariableEquals(val variable: String, val expectedValue: Any) : WorkflowCondition()
    data class VariableContains(val variable: String, val substring: String) : WorkflowCondition()
    data class AIDecision(val prompt: String) : WorkflowCondition()
    data class TimeBasedCondition(val startHour: Int, val endHour: Int) : WorkflowCondition()
    data class Custom(val evaluate: (Map<String, Any>, Map<String, Any?>) -> Boolean) : WorkflowCondition()
}

/**
 * What starts a workflow: MANUAL (only [AdvancedTaskerWorkflowService.executeWorkflow]), SCHEDULED
 * ([schedule] in [WorkflowSchedule] syntax), EVENT_BASED ([event], fired with
 * [AdvancedTaskerWorkflowService.fireEvent]). CONDITION_BASED is rejected (no condition monitor exists).
 */
data class WorkflowTrigger(
    val type: TriggerType,
    val schedule: String? = null,
    val event: String? = null
)

enum class TriggerType {
    MANUAL,
    SCHEDULED,
    EVENT_BASED,
    CONDITION_BASED
}

data class WorkflowExecution(
    val id: String,
    val workflowId: String,
    val startTime: Long,
    val endTime: Long? = null,
    val status: WorkflowStatus,
    val context: MutableMap<String, Any>,
    val result: Any? = null,
    val error: String? = null
)

enum class WorkflowStatus {
    PENDING,
    RUNNING,
    COMPLETED,
    FAILED,
    CANCELLED
}

data class WorkflowTemplate(
    val id: String,
    val name: String,
    val description: String,
    val steps: List<WorkflowStep>,
    val createdAt: Long
)

data class WorkflowAnalytics(
    val workflowId: String,
    val totalExecutions: Int,
    val successRate: Double,
    val averageExecutionTime: Long,
    val failureReasons: Map<String, Int>
)
