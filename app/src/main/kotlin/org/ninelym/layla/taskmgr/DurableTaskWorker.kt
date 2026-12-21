package org.ninelym.layla.taskmgr

import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.work.Data
import androidx.work.ForegroundInfo
import androidx.work.Worker
import androidx.work.WorkerParameters
import kotlinx.coroutines.runBlocking
import java.util.concurrent.ConcurrentHashMap

/**
 * Handlers for durable tasks, by type. Durable tasks are persisted by WorkManager as a handler type
 * plus string parameters, so the code they run must be registered here under that type, at app
 * startup (e.g. from the service container), before WorkManager runs the task in a fresh process.
 */
object DurableTaskRegistry {
    private val handlers = ConcurrentHashMap<String, suspend (Map<String, String>) -> TaskResult>()

    /**
     * Called by [DurableTaskWorker] when a handler is missing, to let the app create the services
     * that register handlers (by default it touches `TogaiApplication.layla`).
     */
    @Volatile
    var bootstrap: (Context) -> Unit = { context ->
        (context.applicationContext as? org.ninelym.togai.TogaiApplication)?.layla
    }

    /** Register (or replace) the handler for [type]. */
    fun register(type: String, handler: suspend (Map<String, String>) -> TaskResult) {
        handlers[type] = handler
    }

    /** Remove the handler for [type]. */
    fun unregister(type: String) {
        handlers.remove(type)
    }

    /** The handler for [type], if registered. */
    fun handler(type: String): (suspend (Map<String, String>) -> TaskResult)? = handlers[type]
}

/**
 * Runs one durable task: looks up its handler in [DurableTaskRegistry] and runs it with the task's
 * parameters. A handler that throws is retried with backoff; a handler that returns an unsuccessful
 * [TaskResult], or a missing handler, fails the work with the reason in the output data.
 */
class DurableTaskWorker(context: Context, params: WorkerParameters) : Worker(context, params) {

    /** Runs the handler synchronously on WorkManager's executor. */
    override fun doWork(): Result {
        val type = inputData.getString(KEY_TYPE)
            ?: return Result.failure(message("Durable task has no handler type"))
        val handler = DurableTaskRegistry.handler(type) ?: run {
            runCatching { DurableTaskRegistry.bootstrap(applicationContext) }
            DurableTaskRegistry.handler(type)
        } ?: return Result.failure(message("No durable task handler registered for '$type'"))
        val params = inputData.keyValueMap
            .filterKeys { it.startsWith(PARAM_PREFIX) }
            .mapKeys { it.key.removePrefix(PARAM_PREFIX) }
            .mapValues { it.value.toString() }
        return try {
            val result = runBlocking { handler(params) }
            if (result.success) Result.success(message(result.message)) else Result.failure(message(result.message))
        } catch (e: Exception) {
            Log.w(TAG, "Durable task '$type' failed, will retry", e)
            if (runAttemptCount >= MAX_ATTEMPTS) Result.failure(message("Error: ${e.message}")) else Result.retry()
        }
    }

    /**
     * Expedited work runs as a foreground service before Android 12, which needs a notification.
     */
    override fun getForegroundInfo(): ForegroundInfo {
        val manager = NotificationManagerCompat.from(applicationContext)
        manager.createNotificationChannel(
            NotificationChannelCompat.Builder(CHANNEL_ID, NotificationManagerCompat.IMPORTANCE_LOW)
                .setName("Background tasks").build()
        )
        val notification = NotificationCompat.Builder(applicationContext, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle("Layla is working")
            .setContentText(inputData.getString(KEY_TYPE) ?: "Background task")
            .setOngoing(true)
            .build()
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(id.hashCode(), notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(id.hashCode(), notification)
        }
    }

    private fun message(text: String) = Data.Builder().putString(KEY_MESSAGE, text).build()

    /** Input/output keys. */
    companion object {
        private const val TAG = "DurableTaskWorker"
        private const val CHANNEL_ID = "background"
        private const val MAX_ATTEMPTS = 5
        /** Input: handler type. */
        const val KEY_TYPE = "type"
        /** Input: priority name. */
        const val KEY_PRIORITY = "priority"
        /** Input: prefix of each handler parameter key. */
        const val PARAM_PREFIX = "param."
        /** Output: handler result message or failure reason. */
        const val KEY_MESSAGE = "message"
    }
}
