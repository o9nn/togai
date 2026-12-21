package org.ninelym.layla.taskmgr

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.Data
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.PeriodicWorkRequest
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.PriorityQueue
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Background task manager with two kinds of task:
 *
 * - **In-process tasks** ([scheduleTask]): Kotlin lambdas kept in memory. They are dispatched
 *   highest [TaskPriority] first (URGENT before HIGH before NORMAL before LOW; ties by due time,
 *   then submission order), with up to [setMaxConcurrentTasks] running at the same time. A recurring
 *   task runs again [BackgroundTask.interval] ms after each run finishes and is never duplicated in
 *   the queue. These die with the process.
 * - **Durable tasks** ([scheduleDurableTask]): run by WorkManager, so they survive process death and
 *   reboots. Their work is a named handler registered with [DurableTaskRegistry] (a lambda can't be
 *   persisted), receiving string parameters. HIGH/URGENT tasks without a delay are expedited;
 *   recurring ones are periodic work (WorkManager's minimum interval is 15 minutes).
 */
class EnhancedTaskManagerService(
    /** Android context; required only for durable (WorkManager) tasks. */
    private val context: Context? = null,
    private val dispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val clock: () -> Long = { System.currentTimeMillis() }
) {

    private val tasks = ConcurrentHashMap<String, BackgroundTask>()
    private val lock = Any()
    private val sequence = AtomicLong()
    private val taskQueue = PriorityQueue<QueuedTask>(QUEUE_ORDER)
    private val runningJobs = HashMap<String, Job>()
    private val taskHistory = ArrayList<TaskExecution>()
    private val wakeUp = Channel<Unit>(Channel.CONFLATED)

    @Volatile private var isInitialized = false
    @Volatile private var maxConcurrentTasks = 3
    private var scope: CoroutineScope? = null

    private class QueuedTask(val task: BackgroundTask, val seq: Long)

    /**
     * Start the dispatcher. Must be called before [scheduleTask].
     */
    suspend fun initialize(): Result<Unit> = runCatching {
        synchronized(lock) {
            if (isInitialized) return@runCatching
            val newScope = CoroutineScope(dispatcher + SupervisorJob())
            scope = newScope
            isInitialized = true
            newScope.launch { dispatchLoop() }
        }
    }

    /**
     * Queue an in-process task. [executeAfter] is a delay in ms from now; a [recurring] task re-runs
     * [interval] ms after each completion. Returns the task id.
     */
    fun scheduleTask(
        name: String,
        priority: TaskPriority = TaskPriority.NORMAL,
        executeAfter: Long = 0L,
        recurring: Boolean = false,
        interval: Long = 0L,
        action: suspend () -> TaskResult
    ): Result<String> {
        if (!isInitialized) return Result.failure(IllegalStateException("Service not initialized"))
        if (recurring && interval <= 0) return Result.failure(IllegalArgumentException("A recurring task needs a positive interval"))
        val now = clock()
        val task = BackgroundTask(
            id = "task_${UUID.randomUUID()}",
            name = name,
            priority = priority,
            createdAt = now,
            executeAfter = now + executeAfter.coerceAtLeast(0),
            recurring = recurring,
            interval = interval,
            status = TaskExecutionStatus.QUEUED,
            action = action
        )
        tasks[task.id] = task
        synchronized(lock) { taskQueue.offer(QueuedTask(task, sequence.incrementAndGet())) }
        wakeUp.trySend(Unit)
        return Result.success(task.id)
    }

    /**
     * Cancel a queued or running in-process task (it stays listed as CANCELLED).
     */
    fun cancelTask(taskId: String): Result<Unit> {
        val task = tasks[taskId] ?: return Result.failure(NoSuchElementException("Task not found: $taskId"))
        val job = synchronized(lock) {
            taskQueue.removeIf { it.task.id == taskId }
            task.status = TaskExecutionStatus.CANCELLED
            runningJobs.remove(taskId)
        }
        job?.cancel()
        wakeUp.trySend(Unit)
        return Result.success(Unit)
    }

    /** Status of an in-process task, or null if unknown. */
    fun getTaskStatus(taskId: String): TaskExecutionStatus? = tasks[taskId]?.status

    /** All in-process tasks. */
    fun getAllTasks(): List<BackgroundTask> = tasks.values.toList()

    /** In-process tasks with [status]. */
    fun getTasksByStatus(status: TaskExecutionStatus): List<BackgroundTask> = tasks.values.filter { it.status == status }

    /** The most recent [limit] executions, oldest first. */
    fun getTaskHistory(limit: Int = 50): List<TaskExecution> = synchronized(lock) { taskHistory.takeLast(limit) }

    /** Forget completed, failed and cancelled in-process tasks. */
    fun clearCompletedTasks(): Result<Unit> {
        tasks.values.filter {
            it.status == TaskExecutionStatus.COMPLETED || it.status == TaskExecutionStatus.FAILED ||
                it.status == TaskExecutionStatus.CANCELLED
        }.forEach { tasks.remove(it.id) }
        return Result.success(Unit)
    }

    /**
     * Allow up to [max] (coerced to 1..10) in-process tasks to run at once.
     */
    fun setMaxConcurrentTasks(max: Int): Result<Unit> {
        maxConcurrentTasks = max.coerceIn(1, 10)
        wakeUp.trySend(Unit)
        return Result.success(Unit)
    }

    /** Current concurrency limit. */
    fun getMaxConcurrentTasks(): Int = maxConcurrentTasks

    /** Counts of in-process tasks by status and the mean execution time. */
    fun getQueueStatistics(): QueueStatistics {
        val all = tasks.values.toList()
        return QueueStatistics(
            totalTasks = all.size,
            queuedTasks = all.count { it.status == TaskExecutionStatus.QUEUED },
            runningTasks = all.count { it.status == TaskExecutionStatus.RUNNING },
            completedTasks = all.count { it.status == TaskExecutionStatus.COMPLETED },
            failedTasks = all.count { it.status == TaskExecutionStatus.FAILED },
            avgExecutionTime = synchronized(lock) {
                if (taskHistory.isEmpty()) 0L else taskHistory.sumOf { it.executionTime } / taskHistory.size
            }
        )
    }

    /**
     * Stop dispatching and cancel running in-process tasks.
     */
    fun shutdown() {
        synchronized(lock) {
            isInitialized = false
            scope?.cancel()
            scope = null
        }
    }

    // ---- dispatcher ----

    private suspend fun dispatchLoop() {
        val loopScope = scope ?: return
        while (loopScope.isActive) {
            val nextDue = startReadyTasks(loopScope)
            val wait = nextDue?.let { (it - clock()).coerceAtLeast(1) }
            if (wait == null) wakeUp.receive() else withTimeoutOrNull(wait) { wakeUp.receive() }
        }
    }

    /** Starts the highest-priority due tasks up to capacity; returns the next due time of a waiting task. */
    private fun startReadyTasks(loopScope: CoroutineScope): Long? {
        val toStart = mutableListOf<BackgroundTask>()
        var nextDue: Long? = null
        synchronized(lock) {
            val now = clock()
            val notDue = mutableListOf<QueuedTask>()
            while (runningJobs.size + toStart.size < maxConcurrentTasks) {
                val next = taskQueue.poll() ?: break
                if (next.task.executeAfter <= now) toStart += next.task else notDue += next
            }
            taskQueue.addAll(notDue)
            nextDue = taskQueue.minOfOrNull { it.task.executeAfter }?.takeIf { it > now }
            toStart.forEach { task ->
                task.status = TaskExecutionStatus.RUNNING
                runningJobs[task.id] = loopScope.launch { run(task) }
            }
        }
        return nextDue
    }

    private suspend fun run(task: BackgroundTask) {
        val start = clock()
        var status: TaskExecutionStatus
        val result = try {
            task.action().also { status = if (it.success) TaskExecutionStatus.COMPLETED else TaskExecutionStatus.FAILED }
        } catch (e: CancellationException) {
            status = TaskExecutionStatus.CANCELLED
            TaskResult(false, "Cancelled")
        } catch (e: Exception) {
            status = TaskExecutionStatus.FAILED
            TaskResult(false, "Error: ${e.message}")
        }
        val end = clock()
        synchronized(lock) {
            runningJobs.remove(task.id)
            taskHistory += TaskExecution(task.id, task.name, start, end, end - start, status, result)
            if (taskHistory.size > MAX_HISTORY) taskHistory.subList(0, taskHistory.size - MAX_HISTORY).clear()
            when {
                task.status == TaskExecutionStatus.CANCELLED -> Unit
                task.recurring && status != TaskExecutionStatus.CANCELLED -> {
                    // Re-queue the same task once; it was removed from the queue when it started
                    task.executeAfter = end + task.interval
                    task.status = TaskExecutionStatus.QUEUED
                    taskQueue.offer(QueuedTask(task, sequence.incrementAndGet()))
                }
                else -> task.status = status
            }
        }
        wakeUp.trySend(Unit)
    }

    // ---- durable (WorkManager) tasks ----

    private fun workManager(): WorkManager = WorkManager.getInstance(
        context ?: throw IllegalStateException("Durable tasks need an Android context; this task manager has none")
    )

    /**
     * Schedule [handlerType] (registered with [DurableTaskRegistry]) with WorkManager so it runs even
     * if the app process dies. HIGH/URGENT tasks with no delay are expedited (falling back to
     * normal work when the expedited quota is used up). A [recurringIntervalMs] makes it periodic
     * (at least 15 minutes, WorkManager's minimum). Returns the WorkManager request id.
     */
    fun scheduleDurableTask(
        handlerType: String,
        parameters: Map<String, String> = emptyMap(),
        priority: TaskPriority = TaskPriority.NORMAL,
        delayMs: Long = 0L,
        recurringIntervalMs: Long? = null,
        constraints: DurableTaskConstraints = DurableTaskConstraints(),
        uniqueName: String? = null
    ): Result<UUID> = runCatching {
        require(handlerType.isNotBlank()) { "handlerType is required" }
        val input = Data.Builder()
            .putString(DurableTaskWorker.KEY_TYPE, handlerType)
            .putString(DurableTaskWorker.KEY_PRIORITY, priority.name)
            .apply { parameters.forEach { (k, v) -> putString(DurableTaskWorker.PARAM_PREFIX + k, v) } }
            .build()
        val workConstraints = Constraints.Builder()
            .setRequiredNetworkType(if (constraints.requiresNetwork) NetworkType.CONNECTED else NetworkType.NOT_REQUIRED)
            .setRequiresCharging(constraints.requiresCharging)
            .setRequiresBatteryNotLow(constraints.requiresBatteryNotLow)
            .setRequiresStorageNotLow(constraints.requiresStorageNotLow)
            .build()
        val wm = workManager()
        if (recurringIntervalMs != null) {
            val interval = recurringIntervalMs.coerceAtLeast(PeriodicWorkRequest.MIN_PERIODIC_INTERVAL_MILLIS)
            val request = PeriodicWorkRequestBuilder<DurableTaskWorker>(interval, TimeUnit.MILLISECONDS)
                .setInputData(input)
                .setConstraints(workConstraints)
                .setInitialDelay(delayMs.coerceAtLeast(0), TimeUnit.MILLISECONDS)
                .addTag(TAG_DURABLE).addTag("$TAG_TYPE_PREFIX$handlerType")
                .build()
            if (uniqueName != null) wm.enqueueUniquePeriodicWork(uniqueName, ExistingPeriodicWorkPolicy.UPDATE, request)
            else wm.enqueue(request)
            request.id
        } else {
            val builder = OneTimeWorkRequestBuilder<DurableTaskWorker>()
                .setInputData(input)
                .setConstraints(workConstraints)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .addTag(TAG_DURABLE).addTag("$TAG_TYPE_PREFIX$handlerType")
            // Expedited work can't be delayed, so only immediate high-priority tasks are expedited
            if (delayMs > 0) builder.setInitialDelay(delayMs, TimeUnit.MILLISECONDS)
            else if (priority >= TaskPriority.HIGH) builder.setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            val request = builder.build()
            if (uniqueName != null) wm.enqueueUniqueWork(uniqueName, ExistingWorkPolicy.REPLACE, request)
            else wm.enqueue(request)
            request.id
        }
    }

    /**
     * Cancel a durable task by its request id.
     */
    fun cancelDurableTask(id: UUID): Result<Unit> = runCatching { workManager().cancelWorkById(id).result.get() }

    /**
     * State of a durable task, or null if WorkManager doesn't know it.
     */
    fun getDurableTaskInfo(id: UUID): Result<DurableTaskInfo?> = runCatching {
        workManager().getWorkInfoById(id).get()?.let(::durableInfo)
    }

    /**
     * Every durable task WorkManager knows (scheduled, running and recently finished), updated live.
     * Fails (when collected) without an Android context.
     */
    fun observeDurableTasks(): Flow<List<DurableTaskInfo>> =
        workManager().getWorkInfosByTagFlow(TAG_DURABLE).map { infos -> infos.map(::durableInfo) }

    private fun durableInfo(info: WorkInfo) = DurableTaskInfo(
        id = info.id,
        status = when (info.state) {
            WorkInfo.State.ENQUEUED, WorkInfo.State.BLOCKED -> TaskExecutionStatus.QUEUED
            WorkInfo.State.RUNNING -> TaskExecutionStatus.RUNNING
            WorkInfo.State.SUCCEEDED -> TaskExecutionStatus.COMPLETED
            WorkInfo.State.FAILED -> TaskExecutionStatus.FAILED
            WorkInfo.State.CANCELLED -> TaskExecutionStatus.CANCELLED
        },
        message = info.outputData.getString(DurableTaskWorker.KEY_MESSAGE),
        runAttempts = info.runAttemptCount,
        type = info.tags.firstOrNull { it.startsWith(TAG_TYPE_PREFIX) }?.removePrefix(TAG_TYPE_PREFIX),
        periodicIntervalMs = info.periodicityInfo?.repeatIntervalMillis,
        nextRunAt = info.nextScheduleTimeMillis.takeIf { info.state == WorkInfo.State.ENQUEUED && it != Long.MAX_VALUE }
    )

    /** Ordering and limits. */
    companion object {
        /** Highest priority first, then earliest due, then first submitted. */
        private val QUEUE_ORDER: Comparator<QueuedTask> =
            compareByDescending<QueuedTask> { it.task.priority.ordinal }
                .thenBy { it.task.executeAfter }
                .thenBy { it.seq }
        private const val MAX_HISTORY = 500

        /** Tag on every durable task's WorkManager request. */
        const val TAG_DURABLE = "layla-durable-task"
        /** Prefix of the per-handler tag. */
        const val TAG_TYPE_PREFIX = "layla-durable-type:"
    }
}

/**
 * WorkManager constraints for a durable task.
 */
data class DurableTaskConstraints(
    val requiresNetwork: Boolean = false,
    val requiresCharging: Boolean = false,
    val requiresBatteryNotLow: Boolean = false,
    val requiresStorageNotLow: Boolean = false
)

/**
 * State of a durable task.
 */
data class DurableTaskInfo(
    /** WorkManager request id. */
    val id: UUID,
    /** Current state. */
    val status: TaskExecutionStatus,
    /** The handler's result message once finished. */
    val message: String?,
    /** How many times WorkManager has started it. */
    val runAttempts: Int,
    /** The handler type ([DurableTaskRegistry]) the task runs. */
    val type: String? = null,
    /** Repeat interval of a periodic task, or null for a one-off task. */
    val periodicIntervalMs: Long? = null,
    /** When WorkManager plans to run it next (epoch ms), for an enqueued task. */
    val nextRunAt: Long? = null
)

/**
 * In-process background task.
 */
data class BackgroundTask(
    val id: String,
    val name: String,
    val priority: TaskPriority,
    val createdAt: Long,
    @Volatile var executeAfter: Long,
    val recurring: Boolean,
    val interval: Long,
    @Volatile var status: TaskExecutionStatus,
    val action: suspend () -> TaskResult
)

/**
 * Task priority, lowest to highest.
 */
enum class TaskPriority {
    LOW,
    NORMAL,
    HIGH,
    URGENT
}

/**
 * Task execution status
 */
enum class TaskExecutionStatus {
    QUEUED,
    RUNNING,
    COMPLETED,
    FAILED,
    CANCELLED
}

/**
 * Task result
 */
data class TaskResult(
    val success: Boolean,
    val message: String,
    val data: Map<String, Any> = emptyMap()
)

/**
 * Task execution record
 */
data class TaskExecution(
    val taskId: String,
    val taskName: String,
    val startTime: Long,
    val endTime: Long,
    val executionTime: Long,
    val status: TaskExecutionStatus,
    val result: TaskResult
)

/**
 * Queue statistics
 */
data class QueueStatistics(
    val totalTasks: Int,
    val queuedTasks: Int,
    val runningTasks: Int,
    val completedTasks: Int,
    val failedTasks: Int,
    val avgExecutionTime: Long
)
