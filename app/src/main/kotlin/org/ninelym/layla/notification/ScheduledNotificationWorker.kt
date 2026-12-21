package org.ninelym.layla.notification

import android.content.Context
import android.util.Log
import androidx.work.Worker
import androidx.work.WorkerParameters
import kotlinx.coroutines.runBlocking

/**
 * Posts a notification scheduled with [NotificationService.scheduleNotification]. It uses the app's
 * own [NotificationService] when the app is a `TogaiApplication` (so the notification also lands in
 * the in-app feed), otherwise a service bound to the application context.
 */
class ScheduledNotificationWorker(context: Context, params: WorkerParameters) : Worker(context, params) {

    /** Decodes and posts the notification. */
    override fun doWork(): Result {
        val encoded = inputData.getString(KEY_NOTIFICATION) ?: return Result.failure()
        val notification = runCatching { NotificationService.decode(encoded) }.getOrElse {
            Log.e(LOG_TAG, "Scheduled notification is unreadable", it)
            return Result.failure()
        }
        val appService = (applicationContext as? org.ninelym.togai.TogaiApplication)?.layla?.notificationService
        val service = appService ?: NotificationService(applicationContext)
        return try {
            runBlocking { service.showNotification(notification) }.fold(
                onSuccess = { Result.success() },
                onFailure = {
                    // Missing permission won't fix itself by retrying; report it and stop
                    Log.e(LOG_TAG, "Could not post scheduled notification ${notification.id}: ${it.message}")
                    Result.failure()
                }
            )
        } finally {
            if (appService == null) service.shutdown()
        }
    }

    /** Input key and tag. */
    companion object {
        private const val LOG_TAG = "ScheduledNotification"
        /** Input: JSON-encoded [Notification]. */
        const val KEY_NOTIFICATION = "notification"
        /** WorkManager tag of all scheduled notifications. */
        const val TAG = "layla-scheduled-notification"
    }
}
