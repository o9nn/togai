package org.ninelym.layla.tasker.plugin

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Bundle
import android.util.Log
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.work.Data
import androidx.work.ForegroundInfo
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import kotlinx.coroutines.runBlocking
import org.ninelym.layla.tasker.TaskerPluginService
import java.util.UUID

/**
 * Receives Tasker's FIRE_SETTING for a configured Layla action and hands it to
 * [TaskerActionWorker] (model calls can outlast a broadcast). An invalid bundle is reported back to
 * Tasker straight away.
 */
class TaskerFireReceiver : BroadcastReceiver() {

    /** Validates the bundle and queues the action. */
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != TaskerPluginContract.ACTION_FIRE_SETTING) return
        val completion = runCatching { intent.getStringExtra(TaskerPluginContract.EXTRA_PLUGIN_COMPLETION_INTENT) }.getOrNull()
        val config = TaskerPluginContract.readAction(runCatching { intent.getBundleExtra(TaskerPluginContract.EXTRA_BUNDLE) }.getOrNull())
        if (config == null) {
            Log.w(TAG, "FIRE_SETTING without a valid Layla action bundle")
            completion?.let {
                TaskerPluginContract.signalFinish(context, it, TaskerPluginContract.RESULT_CODE_FAILED,
                    Bundle().apply { putString(TaskerPluginContract.VAR_ERRMSG, "Layla: the action configuration is invalid; edit it again") })
            }
            return
        }
        TaskerActionWorker.enqueue(context, config, completion)
    }

    private companion object {
        const val TAG = "TaskerFireReceiver"
    }
}

/**
 * Answers Tasker's QUERY_CONDITION for Layla event profiles (see [TaskerPluginContract.evaluateQuery]),
 * returning the event's `%layla_*` variables when it matches.
 */
class TaskerQueryReceiver : BroadcastReceiver() {

    /** Sets the ordered-broadcast result for Tasker. */
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != TaskerPluginContract.ACTION_QUERY_CONDITION) return
        val outcome = TaskerPluginContract.evaluateQuery(intent)
        resultCode = outcome.resultCode
        outcome.variables?.let { getResultExtras(true).putBundle(TaskerPluginContract.EXTRA_VARIABLES_BUNDLE, it) }
    }
}

/**
 * Runs a fired Tasker action through [TaskerPluginService.executeAction] and, when Tasker is waiting,
 * returns `%layla_result` or `%errmsg` with [TaskerPluginContract.signalFinish].
 */
class TaskerActionWorker(context: Context, params: WorkerParameters) : Worker(context, params) {

    /** Executes the action. */
    override fun doWork(): Result {
        val actionId = inputData.getString(KEY_ACTION_ID) ?: return Result.failure()
        val completion = inputData.getString(KEY_COMPLETION)
        val params = inputData.keyValueMap.filterKeys { it.startsWith(PARAM_PREFIX) }
            .map { (k, v) -> k.removePrefix(PARAM_PREFIX) to v.toString() }.toMap()
        val service = TaskerPluginService.workerServiceProvider(applicationContext)
            ?: TaskerPluginService(context = applicationContext)
        val outcome = runBlocking {
            service.initialize().mapCatching { service.executeAction(actionId, params).getOrThrow() }
        }
        completion?.let { uri ->
            val vars = Bundle()
            outcome.onSuccess { vars.putString(TaskerPluginContract.VAR_RESULT, it) }
                .onFailure { vars.putString(TaskerPluginContract.VAR_ERRMSG, "Layla: ${it.message ?: it}") }
            runCatching {
                TaskerPluginContract.signalFinish(
                    applicationContext, uri,
                    if (outcome.isSuccess) TaskerPluginContract.RESULT_CODE_OK else TaskerPluginContract.RESULT_CODE_FAILED,
                    vars
                )
            }.onFailure { Log.e(TAG, "Could not report the result to Tasker", it) }
        }
        return if (outcome.isSuccess) Result.success(Data.Builder().putString(KEY_RESULT, outcome.getOrThrow().take(8000)).build())
        else Result.failure(Data.Builder().putString(KEY_ERROR, outcome.exceptionOrNull()?.message).build())
    }

    /** Needed for expedited work before Android 12. */
    override fun getForegroundInfo(): ForegroundInfo {
        NotificationManagerCompat.from(applicationContext).createNotificationChannel(
            NotificationChannelCompat.Builder(CHANNEL_ID, NotificationManagerCompat.IMPORTANCE_LOW).setName("Background tasks").build()
        )
        val notification = NotificationCompat.Builder(applicationContext, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle("Layla is running a Tasker action")
            .setOngoing(true)
            .build()
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(id.hashCode(), notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else ForegroundInfo(id.hashCode(), notification)
    }

    /** Keys and enqueueing. */
    companion object {
        private const val TAG = "TaskerActionWorker"
        private const val CHANNEL_ID = "background"
        /** Input: action id. */
        const val KEY_ACTION_ID = "actionId"
        /** Input: Tasker completion intent URI. */
        const val KEY_COMPLETION = "completion"
        /** Input: prefix of action parameters. */
        const val PARAM_PREFIX = "param."
        /** Output: action result. */
        const val KEY_RESULT = "result"
        /** Output: failure reason. */
        const val KEY_ERROR = "error"

        /** Queue [config] to run now (expedited when quota allows); returns the request id. */
        fun enqueue(context: Context, config: TaskerPluginContract.ActionConfig, completionIntentUri: String?): UUID {
            val input = Data.Builder()
                .putString(KEY_ACTION_ID, config.actionId)
                .putString(KEY_COMPLETION, completionIntentUri)
                .apply { config.parameters.forEach { (k, v) -> putString(PARAM_PREFIX + k, v) } }
                .build()
            val request = OneTimeWorkRequestBuilder<TaskerActionWorker>()
                .setInputData(input)
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .addTag("layla-tasker-action")
                .build()
            WorkManager.getInstance(context).enqueue(request)
            return request.id
        }
    }
}
