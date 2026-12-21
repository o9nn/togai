package org.ninelym.layla.tasker

import android.content.Context
import android.util.Log
import androidx.work.Data
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequest
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import kotlinx.coroutines.runBlocking
import java.time.Duration
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * When a SCHEDULED workflow runs. Written in [WorkflowTrigger.schedule] as:
 * - `every:<minutes>` repeats (at least 15 minutes, WorkManager's minimum interval);
 * - `daily:<HH:mm>` once a day at that local time (WorkManager may run it somewhat later, e.g. in Doze);
 * - `once:<epochMillis>` a single run at that time.
 */
sealed class WorkflowSchedule {
    /** Repeat every [minutes]. */
    data class Every(val minutes: Long) : WorkflowSchedule()
    /** Every day at [time] (local). */
    data class DailyAt(val time: LocalTime) : WorkflowSchedule()
    /** Once, at [epochMillis]. */
    data class Once(val epochMillis: Long) : WorkflowSchedule()

    /** Parser. */
    companion object {
        private val MIN_MINUTES = TimeUnit.MILLISECONDS.toMinutes(PeriodicWorkRequest.MIN_PERIODIC_INTERVAL_MILLIS)

        /** Parse a schedule string; throws [IllegalArgumentException] with the accepted forms when invalid. */
        fun parse(text: String?): WorkflowSchedule {
            val value = text?.trim().orEmpty()
            val (kind, arg) = value.split(':', limit = 2).let { (it.getOrNull(0) ?: "") to (it.getOrNull(1) ?: "") }
            return when (kind.lowercase()) {
                "every" -> {
                    val minutes = arg.toLongOrNull() ?: throw invalid(value)
                    require(minutes >= MIN_MINUTES) { "Workflows can repeat at most every $MIN_MINUTES minutes (got $minutes)" }
                    Every(minutes)
                }
                "daily" -> DailyAt(runCatching { LocalTime.parse(arg) }.getOrElse { throw invalid(value) })
                "once" -> Once(arg.toLongOrNull() ?: throw invalid(value))
                else -> throw invalid(value)
            }
        }

        private fun invalid(value: String) = IllegalArgumentException(
            "Invalid workflow schedule '$value'; use every:<minutes>, daily:<HH:mm> or once:<epochMillis>"
        )
    }
}

/**
 * Schedules workflow runs with WorkManager, so SCHEDULED triggers fire even when the app isn't
 * running, and queues one-off runs (e.g. from a push message).
 */
class WorkflowScheduler(
    private val context: Context,
    private val zone: ZoneId = ZoneId.systemDefault(),
    private val clock: () -> Long = { System.currentTimeMillis() }
) {
    private fun workManager() = WorkManager.getInstance(context)

    /**
     * Schedule [workflow]'s SCHEDULED trigger, replacing any earlier schedule for it.
     */
    fun schedule(workflow: Workflow) {
        val trigger = workflow.trigger
        require(trigger?.type == TriggerType.SCHEDULED) { "Workflow ${workflow.id} has no SCHEDULED trigger" }
        val input = inputFor(workflow.id, emptyMap())
        val name = uniqueName(workflow.id)
        when (val schedule = WorkflowSchedule.parse(trigger!!.schedule)) {
            is WorkflowSchedule.Every -> workManager().enqueueUniquePeriodicWork(
                name, ExistingPeriodicWorkPolicy.UPDATE,
                PeriodicWorkRequestBuilder<WorkflowTriggerWorker>(schedule.minutes, TimeUnit.MINUTES)
                    .setInputData(input).addTag(TAG).build()
            ).result.get()
            is WorkflowSchedule.DailyAt -> workManager().enqueueUniquePeriodicWork(
                name, ExistingPeriodicWorkPolicy.UPDATE,
                PeriodicWorkRequestBuilder<WorkflowTriggerWorker>(1, TimeUnit.DAYS)
                    .setInitialDelay(delayUntil(schedule.time), TimeUnit.MILLISECONDS)
                    .setInputData(input).addTag(TAG).build()
            ).result.get()
            is WorkflowSchedule.Once -> workManager().enqueueUniqueWork(
                name, ExistingWorkPolicy.REPLACE,
                OneTimeWorkRequestBuilder<WorkflowTriggerWorker>()
                    .setInitialDelay((schedule.epochMillis - clock()).coerceAtLeast(0), TimeUnit.MILLISECONDS)
                    .setInputData(input).addTag(TAG).build()
            ).result.get()
        }
    }

    /** Cancel [workflowId]'s scheduled runs. */
    fun cancel(workflowId: String) {
        workManager().cancelUniqueWork(uniqueName(workflowId)).result.get()
    }

    /**
     * Run [workflowId] in the background as soon as possible with [variables] as its context;
     * returns the WorkManager request id.
     */
    fun enqueueRun(workflowId: String, variables: Map<String, String> = emptyMap()): UUID {
        val request = OneTimeWorkRequestBuilder<WorkflowTriggerWorker>()
            .setInputData(inputFor(workflowId, variables)).addTag(TAG).build()
        workManager().enqueue(request).result.get()
        return request.id
    }

    private fun delayUntil(time: LocalTime): Long {
        val now = ZonedDateTime.ofInstant(Instant.ofEpochMilli(clock()), zone)
        var next = now.with(time).withSecond(0).withNano(0)
        if (!next.isAfter(now)) next = next.plusDays(1)
        return Duration.between(now, next).toMillis()
    }

    /** Names and keys. */
    companion object {
        /** Tag on all workflow work. */
        const val TAG = "layla-workflow"

        /** Unique work name of a workflow's schedule. */
        fun uniqueName(workflowId: String) = "layla-workflow:$workflowId"

        internal fun inputFor(workflowId: String, variables: Map<String, String>): Data = Data.Builder()
            .putString(WorkflowTriggerWorker.KEY_WORKFLOW_ID, workflowId)
            .apply { variables.forEach { (k, v) -> putString(WorkflowTriggerWorker.VAR_PREFIX + k, v) } }
            .build()
    }
}

/**
 * Runs a workflow for a WorkManager trigger, through the app's [AdvancedTaskerWorkflowService]
 * (resolved by [AdvancedTaskerWorkflowService.workerServiceProvider]).
 */
class WorkflowTriggerWorker(context: Context, params: WorkerParameters) : Worker(context, params) {

    /** Loads the workflow service and executes the workflow. */
    override fun doWork(): Result {
        val workflowId = inputData.getString(KEY_WORKFLOW_ID) ?: return Result.failure()
        val service = AdvancedTaskerWorkflowService.workerServiceProvider(applicationContext)
            ?: return Result.failure(output("No workflow service is available in this process"))
        val variables: Map<String, Any> = inputData.keyValueMap
            .filterKeys { it.startsWith(VAR_PREFIX) }
            .map { (k, v) -> k.removePrefix(VAR_PREFIX) to v.toString() }
            .toMap()
        val execution = runBlocking {
            service.initialize().getOrElse { return@runBlocking kotlin.Result.failure(it) }
            service.executeWorkflow(workflowId, variables)
        }.getOrElse {
            Log.e(TAG, "Workflow $workflowId could not run: ${it.message}")
            return Result.failure(output(it.message ?: it.toString()))
        }
        return if (execution.status == WorkflowStatus.COMPLETED) Result.success(output("completed"))
        else Result.failure(output(execution.error ?: execution.status.name))
    }

    private fun output(message: String) = Data.Builder().putString(KEY_MESSAGE, message).build()

    /** Input/output keys. */
    companion object {
        private const val TAG = "WorkflowTrigger"
        /** Input: workflow id. */
        const val KEY_WORKFLOW_ID = "workflowId"
        /** Input: prefix of context variables. */
        const val VAR_PREFIX = "var."
        /** Output: outcome. */
        const val KEY_MESSAGE = "message"
    }
}
