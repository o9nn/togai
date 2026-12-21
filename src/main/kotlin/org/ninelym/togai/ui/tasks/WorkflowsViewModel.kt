package org.ninelym.togai.ui.tasks

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelProvider.AndroidViewModelFactory.Companion.APPLICATION_KEY
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.ninelym.layla.tasker.AdvancedTaskerWorkflowService
import org.ninelym.layla.tasker.TriggerType
import org.ninelym.layla.tasker.Workflow
import org.ninelym.layla.tasker.WorkflowAction
import org.ninelym.layla.tasker.WorkflowCondition
import org.ninelym.layla.tasker.WorkflowExecution
import org.ninelym.layla.tasker.WorkflowSchedule
import org.ninelym.layla.tasker.WorkflowStep
import org.ninelym.layla.tasker.WorkflowTrigger
import org.ninelym.togai.TogaiApplication

/** A ready-made workflow the user can add with one tap. */
data class WorkflowPreset(
    /** Name. */
    val name: String,
    /** What it does. */
    val description: String,
    /** Its steps. */
    val steps: List<WorkflowStep>,
    /** Schedule suggested for it ([WorkflowSchedule] syntax). */
    val schedule: String
)

/** How a workflow the user creates is started. */
enum class TriggerChoice {
    /** Only with "Run now". */
    MANUAL,
    /** On a schedule (`every:`, `daily:`, `once:`). */
    SCHEDULED,
    /** When the named event is fired (e.g. by Tasker). */
    EVENT
}

/** A workflow the user writes on the Workflows screen: one model step, optionally notified. */
data class NewWorkflow(
    /** Name. */
    val name: String,
    /** Description. */
    val description: String = "",
    /** The prompt of the model step. */
    val prompt: String,
    /** Show the model's answer as a notification. */
    val notify: Boolean = true,
    /** How it starts. */
    val trigger: TriggerChoice = TriggerChoice.MANUAL,
    /** Schedule text for [TriggerChoice.SCHEDULED]. */
    val schedule: String = "",
    /** Event name for [TriggerChoice.EVENT]. */
    val event: String = ""
)

/** One workflow as listed, with its recent runs. */
data class WorkflowRow(
    /** The workflow. */
    val workflow: Workflow,
    /** Its most recent runs, newest first. */
    val runs: List<WorkflowExecution>,
    /** Whether a run is in progress. */
    val running: Boolean
)

/** What the Workflows screen shows. */
data class WorkflowsUiState(
    /** Workflows with their history. */
    val rows: List<WorkflowRow> = emptyList(),
    /** Ready-made workflows. */
    val presets: List<WorkflowPreset> = WorkflowsViewModel.PRESETS,
    /** A short confirmation of the last action. */
    val message: String? = null,
    /** The last failure. */
    val error: String? = null
)

/**
 * Backs the Workflows screen over [AdvancedTaskerWorkflowService]: list workflows with their run
 * history, add presets or a custom model workflow, enable/disable (which (un)schedules them), run
 * now, delete.
 */
class WorkflowsViewModel(private val service: AdvancedTaskerWorkflowService) : ViewModel() {

    private val _state = MutableStateFlow(WorkflowsUiState())

    /** Current screen state. */
    val state: StateFlow<WorkflowsUiState> = _state.asStateFlow()

    init {
        viewModelScope.launch {
            service.initialize().onFailure { e -> _state.update { it.copy(error = "Workflows could not be loaded: ${e.message}") } }
        }
        combine(service.workflows, service.workflowHistory, service.activeWorkflows) { workflows, history, active ->
            val byWorkflow = history.groupBy { it.workflowId }
            val runningIds = active.map { it.workflowId }.toSet()
            workflows.sortedBy { it.createdAt }.map { WorkflowRow(it, byWorkflow[it.id].orEmpty().take(RUNS_SHOWN), it.id in runningIds) }
        }.onEach { rows -> _state.update { it.copy(rows = rows) } }.launchIn(viewModelScope)
    }

    /** Add [preset] with [schedule] (blank = manual only). */
    fun addPreset(preset: WorkflowPreset, schedule: String = preset.schedule) = launchCatching("Added \"${preset.name}\"") {
        service.createWorkflow(preset.name, preset.description, preset.steps, scheduledTrigger(schedule))
    }

    /** Create the user's [workflow]; problems (empty prompt, bad schedule) are reported in the state. */
    fun create(workflow: NewWorkflow) {
        val problem = when {
            workflow.name.isBlank() -> "Give the workflow a name"
            workflow.prompt.isBlank() -> "Enter what the model should do"
            workflow.trigger == TriggerChoice.EVENT && workflow.event.isBlank() -> "Enter the event name"
            workflow.trigger == TriggerChoice.SCHEDULED -> runCatching { WorkflowSchedule.parse(workflow.schedule) }.exceptionOrNull()?.message
            else -> null
        }
        if (problem != null) {
            _state.update { it.copy(error = problem) }
            return
        }
        val steps = buildList {
            add(WorkflowStep(ANSWER_STEP, "Ask the model", WorkflowAction.AIInference(workflow.prompt.trim())))
            if (workflow.notify) add(WorkflowStep("notify", "Notify", WorkflowAction.SendNotification("{{$ANSWER_STEP}}")))
        }
        val trigger = when (workflow.trigger) {
            TriggerChoice.MANUAL -> WorkflowTrigger(TriggerType.MANUAL)
            TriggerChoice.SCHEDULED -> WorkflowTrigger(TriggerType.SCHEDULED, schedule = workflow.schedule.trim())
            TriggerChoice.EVENT -> WorkflowTrigger(TriggerType.EVENT_BASED, event = workflow.event.trim())
        }
        launchCatching("Created \"${workflow.name.trim()}\"") {
            service.createWorkflow(workflow.name.trim(), workflow.description.trim(), steps, trigger)
        }
    }

    /** Enable or disable workflow [id]. */
    fun setEnabled(id: String, enabled: Boolean) = launchCatching(null) { service.setWorkflowEnabled(id, enabled).getOrThrow() }

    /** Run workflow [id] now (the result appears in its history). */
    fun runNow(id: String) = launchCatching(null) {
        val run = service.executeWorkflow(id).getOrThrow()
        run.error?.let { throw IllegalStateException("Run failed: $it") }
    }

    /** Delete workflow [id], its schedule and history. */
    fun delete(id: String) = launchCatching("Deleted") { service.deleteWorkflow(id).getOrThrow() }

    /** Hide the message and error. */
    fun dismissMessages() = _state.update { it.copy(message = null, error = null) }

    private fun launchCatching(success: String?, block: suspend () -> Unit) {
        viewModelScope.launch {
            runCatching { block() }
                .onSuccess { _state.update { it.copy(message = success, error = null) } }
                .onFailure { e -> _state.update { it.copy(error = e.message ?: e.toString()) } }
        }
    }

    private fun scheduledTrigger(schedule: String): WorkflowTrigger =
        if (schedule.isBlank()) WorkflowTrigger(TriggerType.MANUAL) else WorkflowTrigger(TriggerType.SCHEDULED, schedule = schedule.trim())

    /** Presets and factory. */
    companion object {
        /** Id of the model step of user-created workflows. */
        const val ANSWER_STEP = "answer"
        private const val RUNS_SHOWN = 5

        /** Ready-made workflows: each model step is answered by the configured model when it runs. */
        val PRESETS: List<WorkflowPreset> = listOf(
            WorkflowPreset(
                "Morning briefing",
                "Every morning the model writes a short focus thought and one practical tip; you get it as a notification.",
                listOf(
                    WorkflowStep("brief", "Write the briefing", WorkflowAction.AIInference(
                        "Write a two-sentence morning note: one focus thought and one practical productivity tip for today."
                    )),
                    WorkflowStep("notify", "Notify", WorkflowAction.SendNotification("{{brief}}"))
                ),
                schedule = "daily:08:00"
            ),
            WorkflowPreset(
                "Evening reflection",
                "In the evening the model asks you one question to reflect on your day.",
                listOf(
                    WorkflowStep("question", "Ask a question", WorkflowAction.AIInference(
                        "Ask me one short, thoughtful question to reflect on my day. Output only the question."
                    )),
                    WorkflowStep("notify", "Notify", WorkflowAction.SendNotification("{{question}}"))
                ),
                schedule = "daily:21:00"
            ),
            WorkflowPreset(
                "Hydration reminder",
                "Every hour between 8:00 and 21:00, a reminder to drink water (no model involved).",
                listOf(
                    WorkflowStep(
                        "remind", "Remind", WorkflowAction.SendNotification("Time for a glass of water."),
                        condition = WorkflowCondition.TimeBasedCondition(8, 20)
                    )
                ),
                schedule = "every:60"
            )
        )

        /** Creates the ViewModel with the app's workflow service. */
        val Factory: ViewModelProvider.Factory = viewModelFactory {
            initializer { WorkflowsViewModel((this[APPLICATION_KEY] as TogaiApplication).layla.advancedWorkflowService) }
        }
    }
}
