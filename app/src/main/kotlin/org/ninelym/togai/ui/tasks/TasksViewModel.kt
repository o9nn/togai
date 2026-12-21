package org.ninelym.togai.ui.tasks

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelProvider.AndroidViewModelFactory.Companion.APPLICATION_KEY
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.ninelym.layla.taskmgr.AppTaskKind
import org.ninelym.layla.taskmgr.AppTaskKinds
import org.ninelym.layla.taskmgr.DurableTaskConstraints
import org.ninelym.layla.taskmgr.DurableTaskInfo
import org.ninelym.layla.taskmgr.EnhancedTaskManagerService
import org.ninelym.layla.taskmgr.TaskExecution
import org.ninelym.layla.taskmgr.TaskExecutionStatus
import org.ninelym.layla.taskmgr.TaskPriority
import org.ninelym.togai.TogaiApplication
import java.util.UUID

/** Where a new task runs. */
enum class TaskMode {
    /** In this app process: starts right away (after the delay), lost if the app is closed. */
    IN_PROCESS,
    /** With WorkManager: survives the app being closed and the device restarting. */
    DURABLE
}

/** A task the user asks for on the Tasks screen. */
data class NewTask(
    /** [AppTaskKind.type]. */
    val type: String,
    /** Prompt, for kinds that need one. */
    val prompt: String = "",
    /** Where it runs. */
    val mode: TaskMode = TaskMode.DURABLE,
    /** Minutes to wait before the (first) run. */
    val delayMinutes: Long = 0,
    /** Repeat interval in minutes (durable tasks only, at least 15), or null for once. */
    val repeatMinutes: Long? = null,
    /** Run only with a network connection (durable tasks only). */
    val requiresNetwork: Boolean = false,
    /** Run only while charging (durable tasks only). */
    val requiresCharging: Boolean = false
)

/** An in-process task as listed. */
data class InProcessTaskRow(
    /** Task id. */
    val id: String,
    /** Task name. */
    val name: String,
    /** Current status. */
    val status: TaskExecutionStatus,
    /** When it is due (epoch ms). */
    val dueAt: Long
)

/** What the Tasks screen shows. */
data class TasksUiState(
    /** Task kinds the user can create. */
    val kinds: List<AppTaskKind> = emptyList(),
    /** Durable (WorkManager) tasks, newest state first. */
    val durable: List<DurableTaskInfo> = emptyList(),
    /** In-process tasks of this session. */
    val inProcess: List<InProcessTaskRow> = emptyList(),
    /** Finished in-process runs, newest first. */
    val history: List<TaskExecution> = emptyList(),
    /** A short confirmation of the last action. */
    val message: String? = null,
    /** The last failure. */
    val error: String? = null
)

/**
 * Backs the Tasks screen: create, list and cancel background tasks of the kinds in [AppTaskKinds],
 * either in-process ([EnhancedTaskManagerService.scheduleTask]) or durable with WorkManager
 * ([EnhancedTaskManagerService.scheduleDurableTask]).
 */
class TasksViewModel(
    private val manager: EnhancedTaskManagerService,
    private val kinds: AppTaskKinds,
    /** Live durable tasks (WorkManager); null when unavailable. */
    durableTasks: Flow<List<DurableTaskInfo>>?,
    /** How often the in-process list is re-read. */
    private val pollMs: Long = 1000
) : ViewModel() {

    private val _state = MutableStateFlow(TasksUiState(kinds = kinds.kinds))

    /** Current screen state. */
    val state: StateFlow<TasksUiState> = _state.asStateFlow()

    init {
        durableTasks
            ?.onEach { list -> _state.update { it.copy(durable = list.sortedBy { t -> t.status.ordinal }) } }
            ?.catch { e -> _state.update { it.copy(error = "Durable tasks unavailable: ${e.message}") } }
            ?.launchIn(viewModelScope)
        viewModelScope.launch {
            manager.initialize()
            while (isActive) {
                refreshInProcess()
                delay(pollMs)
            }
        }
    }

    /** Re-read the in-process tasks and their history. */
    fun refreshInProcess() {
        val rows = manager.getAllTasks().sortedByDescending { it.createdAt }
            .map { InProcessTaskRow(it.id, it.name, it.status, it.executeAfter) }
        _state.update { it.copy(inProcess = rows, history = manager.getTaskHistory(50).reversed()) }
    }

    /** Label of task kind [type]. */
    fun label(type: String?): String = kinds.kinds.firstOrNull { it.type == type }?.label ?: (type ?: "Task")

    /** Create [task]; validation problems are reported in [TasksUiState.error]. */
    fun create(task: NewTask) {
        val kind = kinds.kinds.firstOrNull { it.type == task.type }
        val error = when {
            kind == null -> "Unknown task kind"
            kind.needsPrompt && task.prompt.isBlank() -> "Enter a prompt"
            task.delayMinutes < 0 -> "The delay can't be negative"
            task.repeatMinutes != null && task.mode == TaskMode.IN_PROCESS -> "Only durable tasks can repeat"
            task.repeatMinutes != null && task.repeatMinutes < MIN_REPEAT_MINUTES ->
                "Android runs repeating background work at most every $MIN_REPEAT_MINUTES minutes"
            else -> null
        }
        if (error != null || kind == null) {
            _state.update { it.copy(error = error) }
            return
        }
        val params = if (kind.needsPrompt) mapOf(AppTaskKinds.PARAM_PROMPT to task.prompt.trim()) else emptyMap()
        val delayMs = task.delayMinutes * 60_000L
        val result = when (task.mode) {
            TaskMode.IN_PROCESS -> manager.scheduleTask(kind.label, TaskPriority.NORMAL, executeAfter = delayMs) {
                kinds.run(kind.type, params)
            }.map { "Queued \"${kind.label}\" in this session" }
            TaskMode.DURABLE -> manager.scheduleDurableTask(
                handlerType = kind.type,
                parameters = params,
                delayMs = delayMs,
                recurringIntervalMs = task.repeatMinutes?.let { it * 60_000L },
                constraints = DurableTaskConstraints(requiresNetwork = task.requiresNetwork, requiresCharging = task.requiresCharging)
            ).map { "Scheduled \"${kind.label}\"" + if (task.repeatMinutes != null) " every ${task.repeatMinutes} min" else "" }
        }
        result.onSuccess { msg -> _state.update { it.copy(message = msg, error = null) }; refreshInProcess() }
            .onFailure { e -> _state.update { it.copy(error = e.message ?: e.toString()) } }
    }

    /** Cancel in-process task [id]. */
    fun cancelInProcess(id: String) {
        manager.cancelTask(id).onFailure { e -> _state.update { it.copy(error = e.message) } }
        refreshInProcess()
    }

    /** Cancel durable task [id]. */
    fun cancelDurable(id: UUID) {
        viewModelScope.launch {
            manager.cancelDurableTask(id).onFailure { e -> _state.update { it.copy(error = e.message) } }
        }
    }

    /** Remove finished in-process tasks from the list. */
    fun clearFinished() {
        manager.clearCompletedTasks()
        refreshInProcess()
    }

    /** Hide the message and error. */
    fun dismissMessages() = _state.update { it.copy(message = null, error = null) }

    /** Limits and factory. */
    companion object {
        /** WorkManager's minimum repeat interval in minutes. */
        const val MIN_REPEAT_MINUTES = 15L

        /** Creates the ViewModel with the app's task manager and task kinds. */
        val Factory: ViewModelProvider.Factory = viewModelFactory {
            initializer {
                val layla = (this[APPLICATION_KEY] as TogaiApplication).layla
                TasksViewModel(
                    layla.taskManagerService,
                    layla.appTasks,
                    runCatching { layla.taskManagerService.observeDurableTasks() }.getOrNull()
                )
            }
        }
    }
}
