package org.ninelym.togai.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import org.ninelym.layla.chat.ChatService
import org.ninelym.togai.MainActivity
import org.ninelym.togai.TogaiApplication

/**
 * Foreground service that keeps the app alive while chat replies are being generated.
 *
 * Replies run in [ChatService]'s own scope, so they continue when the chat screen goes away; this
 * service makes sure Android doesn't kill the process meanwhile (a reply from a local model can
 * take minutes). The chat screen starts it with [start] right after submitting a message; it shows
 * an ongoing notification naming the conversations being answered and stops itself as soon as
 * [ChatService.generating] is empty.
 */
class AIInferenceService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var watcher: Job? = null

    /** Where the generating conversations come from; the app's chat service unless a test sets it. */
    internal var chatServiceOverride: ChatService? = null

    private val chatService: ChatService
        get() = chatServiceOverride ?: (application as TogaiApplication).layla.chatService

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val chat = chatService
        // startForeground must follow startForegroundService promptly, even if there is nothing to do
        goForeground(notificationFor(chat, chat.generating.value))
        if (watcher == null) {
            watcher = serviceScope.launch { watch(chat.generating, chat) }
        }
        return START_NOT_STICKY
    }

    private suspend fun watch(generating: StateFlow<Set<String>>, chat: ChatService) {
        generating.collect { ids ->
            if (ids.isEmpty()) {
                Log.i(TAG, "No reply is being generated; stopping")
                stopForegroundCompat()
                stopSelf()
            } else {
                getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notificationFor(chat, ids))
            }
        }
    }

    private fun goForeground(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    @Suppress("DEPRECATION")
    private fun stopForegroundCompat() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) stopForeground(STOP_FOREGROUND_REMOVE) else stopForeground(true)
    }

    /** The ongoing notification for the conversations in [ids]. */
    internal fun notificationFor(chat: ChatService, ids: Set<String>): Notification {
        val titles = ids.mapNotNull { chat.getConversation(it)?.title }
        val text = when {
            titles.isEmpty() -> "Finishing replies"
            titles.size == 1 -> "Replying in \u201c${titles.first()}\u201d"
            else -> "Replying in ${titles.size} conversations"
        }
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Togai is generating a reply")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(open)
            .setProgress(0, 0, true)
            .build()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        serviceScope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "AIInferenceService"

        /** Id of the ongoing notification. */
        const val NOTIFICATION_ID = 1001

        /** Notification channel for reply generation. */
        const val CHANNEL_ID = "ai_inference_channel"

        /**
         * Keeps the app in the foreground while replies are generated. Call while the app is
         * visible (right after the user sends a message). Failure to start (for example a
         * background-start restriction) is logged; the reply itself continues regardless.
         */
        fun start(context: Context) {
            try {
                ContextCompat.startForegroundService(context, Intent(context, AIInferenceService::class.java))
            } catch (e: Exception) {
                Log.w(TAG, "Could not start the generation foreground service: ${e.message}")
            }
        }

        internal fun createNotificationChannel(context: Context) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
            val channel = NotificationChannel(CHANNEL_ID, "Reply generation", NotificationManager.IMPORTANCE_LOW).apply {
                description = "Shown while the AI model is writing a reply"
            }
            context.getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }
}
