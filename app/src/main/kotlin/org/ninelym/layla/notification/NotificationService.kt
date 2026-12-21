package org.ninelym.layla.notification

import android.Manifest
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.RemoteInput
import androidx.core.content.ContextCompat
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Notifications for the Layla assistant.
 *
 * With an Android [context], notifications are posted to the system tray on channels whose
 * importance matches [NotificationChannel.importance]; each [NotificationAction] becomes a button
 * with its own PendingIntent (VIEW opens the app, SHARE opens the share sheet, REPLY takes inline
 * text, COPY/DELETE/CUSTOM go to [NotificationActionReceiver]); button presses are published on
 * [actionEvents]. Scheduled notifications are WorkManager jobs, so they fire even if the process
 * has died. Posting needs the POST_NOTIFICATIONS permission on Android 13+; request it with
 * [NotificationPermissionRequester] / [rememberNotificationPermissionRequest].
 *
 * Every notification also goes to the in-app feed, [notifications]. Without a context only the
 * feed is used, and scheduling fails.
 */
class NotificationService(
    /** When set, notifications are posted to the system tray; otherwise they live in the in-app feed. */
    private val context: Context? = null
) {

    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())

    private val _notifications = MutableStateFlow<List<Notification>>(emptyList())

    /** The in-app notification feed. */
    val notifications: StateFlow<List<Notification>> = _notifications

    /** Notification button presses (from any notification this app posted). */
    val actionEvents: SharedFlow<NotificationActionEvent> = NotificationActionBus.events

    private val channels = java.util.concurrent.ConcurrentHashMap<String, NotificationChannel>()

    init {
        createDefaultChannels()
        scope.launch {
            NotificationActionBus.events.collect { event ->
                if (event.actionType == ActionType.DELETE || event.actionType == ActionType.COPY || event.actionType == ActionType.REPLY) {
                    _notifications.value = _notifications.value.filter { it.id != event.notificationId }
                }
            }
        }
    }

    /**
     * Whether this app may post notifications (runtime permission on Android 13+ and not blocked in
     * settings). Always false without a context.
     */
    fun canPostNotifications(): Boolean = context?.let { hasPostPermission(it) } ?: false

    /**
     * Post [notification] to the system tray (with a context) and add it to the in-app feed.
     * Fails with [SecurityException] when notifications aren't permitted.
     */
    suspend fun showNotification(notification: Notification): Result<String> = withContext(Dispatchers.Default) {
        runCatching {
            context?.let { post(it, notification) }
            _notifications.value = _notifications.value.filter { it.id != notification.id } + notification
            notification.id
        }
    }

    private fun post(context: Context, notification: Notification) {
        val channel = channels[notification.channelId]
            ?: throw IllegalArgumentException("Unknown notification channel: ${notification.channelId}")
        ensureSystemChannel(context, channel)
        NotificationPoster.post(context, notification, channel.importance)
    }

    /**
     * Show a simple text notification
     */
    suspend fun showSimpleNotification(
        title: String,
        body: String,
        channelId: String = "default"
    ): Result<String> = showNotification(
        Notification(
            id = UUID.randomUUID().toString(),
            channelId = channelId,
            title = title,
            body = body,
            timestamp = System.currentTimeMillis()
        )
    )

    /**
     * Show a notification with action buttons (at most three are shown by Android).
     */
    suspend fun showActionNotification(
        title: String,
        body: String,
        actions: List<NotificationAction>,
        channelId: String = "default"
    ): Result<String> = showNotification(
        Notification(
            id = UUID.randomUUID().toString(),
            channelId = channelId,
            title = title,
            body = body,
            actions = actions,
            timestamp = System.currentTimeMillis()
        )
    )

    /**
     * Show the model's answer to [query] with "View" (opens the app) and "Copy" buttons.
     */
    suspend fun showAIResponseNotification(
        query: String,
        response: String
    ): Result<String> {
        val notification = Notification(
            id = UUID.randomUUID().toString(),
            channelId = "ai_responses",
            title = "Layla AI Response",
            body = response,
            timestamp = System.currentTimeMillis(),
            actions = listOf(
                NotificationAction(id = "view", title = "View Full Response", actionType = ActionType.VIEW),
                NotificationAction(id = "copy", title = "Copy", actionType = ActionType.COPY)
            ),
            data = mapOf("query" to query)
        )
        return showNotification(notification)
    }

    /**
     * Show task completion notification
     */
    suspend fun showTaskCompletionNotification(
        taskName: String,
        result: String
    ): Result<String> = showSimpleNotification(
        title = "Task Completed: $taskName",
        body = result,
        channelId = "task_completion"
    )

    /**
     * Post [notification] at [triggerAt] (epoch millis) using WorkManager, so it is delivered even if
     * the app process is killed in the meantime. Rescheduling the same notification id replaces the
     * earlier schedule. Needs a context.
     */
    suspend fun scheduleNotification(
        notification: Notification,
        triggerAt: Long
    ): Result<String> = withContext(Dispatchers.IO) { runCatching {
        val ctx = context ?: throw IllegalStateException("Scheduling notifications needs an Android context")
        require(channels.containsKey(notification.channelId)) { "Unknown notification channel: ${notification.channelId}" }
        val delay = (triggerAt - System.currentTimeMillis()).coerceAtLeast(0)
        val request = OneTimeWorkRequestBuilder<ScheduledNotificationWorker>()
            .setInitialDelay(delay, TimeUnit.MILLISECONDS)
            .setInputData(Data.Builder().putString(ScheduledNotificationWorker.KEY_NOTIFICATION, encode(notification)).build())
            .addTag(ScheduledNotificationWorker.TAG)
            .build()
        WorkManager.getInstance(ctx)
            .enqueueUniqueWork(scheduleName(notification.id), ExistingWorkPolicy.REPLACE, request)
            .result.get()
        notification.id
    } }

    /**
     * Remove a notification from the tray and the feed, and cancel it if it is scheduled.
     */
    suspend fun cancelNotification(notificationId: String): Result<Unit> = withContext(Dispatchers.Default) {
        runCatching {
            context?.let {
                NotificationManagerCompat.from(it).cancel(NotificationPoster.systemId(notificationId))
                WorkManager.getInstance(it).cancelUniqueWork(scheduleName(notificationId))
            }
            _notifications.value = _notifications.value.filter { it.id != notificationId }
        }
    }

    /**
     * Remove every notification from the tray and the feed, and cancel all scheduled ones.
     */
    suspend fun cancelAllNotifications(): Result<Unit> = withContext(Dispatchers.Default) {
        runCatching {
            context?.let {
                NotificationManagerCompat.from(it).cancelAll()
                WorkManager.getInstance(it).cancelAllWorkByTag(ScheduledNotificationWorker.TAG)
            }
            _notifications.value = emptyList()
        }
    }

    /**
     * Register [channel] (and create the matching system channel, whose importance Android fixes at
     * creation time).
     */
    fun createChannel(channel: NotificationChannel) {
        channels[channel.id] = channel
        context?.let { ensureSystemChannel(it, channel) }
    }

    private fun ensureSystemChannel(context: Context, channel: NotificationChannel) {
        NotificationManagerCompat.from(context).createNotificationChannel(
            NotificationChannelCompat.Builder(channel.id, channel.importance.toAndroid())
                .setName(channel.name)
                .setDescription(channel.description)
                .setVibrationEnabled(channel.vibration)
                .setShowBadge(channel.badge)
                .apply { if (channel.sound == null && channel.importance <= Importance.LOW) setSound(null, null) }
                .build()
        )
    }

    /** A registered channel, or null. */
    fun getChannel(channelId: String): NotificationChannel? = channels[channelId]

    /** All registered channels. */
    fun getAllChannels(): List<NotificationChannel> = channels.values.toList()

    /**
     * Unregister a channel and delete its system channel.
     */
    fun deleteChannel(channelId: String): Boolean {
        context?.let { NotificationManagerCompat.from(it).deleteNotificationChannel(channelId) }
        return channels.remove(channelId) != null
    }

    /**
     * Stop listening for action events.
     */
    fun shutdown() {
        scope.cancel()
    }

    private fun createDefaultChannels() {
        listOf(
            NotificationChannel("default", "General", "General notifications", Importance.DEFAULT),
            NotificationChannel("ai_responses", "AI Responses", "Notifications for AI responses", Importance.HIGH),
            NotificationChannel("task_completion", "Task Completion", "Notifications for completed tasks", Importance.DEFAULT),
            NotificationChannel("messages", "Messages", "Chat messages and conversations", Importance.HIGH),
            NotificationChannel("background", "Background Processing", "Background AI processing notifications", Importance.LOW)
        ).forEach { createChannel(it) }
    }

    /** Permission check and serialization helpers. */
    companion object {
        private val json = Json { ignoreUnknownKeys = true }

        /** Whether [context]'s app may post notifications right now. */
        fun hasPostPermission(context: Context): Boolean {
            val runtime = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
            return runtime && NotificationManagerCompat.from(context).areNotificationsEnabled()
        }

        /** JSON form of a notification (used for scheduled work). */
        fun encode(notification: Notification): String = json.encodeToString(notification)

        /** Inverse of [encode]. */
        fun decode(text: String): Notification = json.decodeFromString(Notification.serializer(), text)

        internal fun scheduleName(notificationId: String) = "layla-notification:$notificationId"
    }
}

/**
 * Builds and posts system notifications, including one PendingIntent per action.
 */
internal object NotificationPoster {

    /** Android's int id for a notification id. */
    fun systemId(notificationId: String): Int = notificationId.hashCode()

    fun post(context: Context, notification: Notification, importance: Importance) {
        if (!NotificationService.hasPostPermission(context)) {
            throw SecurityException(
                "Notifications are not permitted: grant POST_NOTIFICATIONS (NotificationPermissionRequester) " +
                    "or enable notifications for the app in system settings"
            )
        }
        val builder = NotificationCompat.Builder(context, notification.channelId)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle(notification.title)
            .setContentText(notification.body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(notification.body))
            .setWhen(notification.timestamp)
            .setShowWhen(true)
            .setPriority(importance.toPriority())
            .setAutoCancel(true)
        if (!notification.vibration) builder.setVibrate(longArrayOf(0))
        openAppIntent(context, notification, null)?.let { builder.setContentIntent(it) }
        notification.actions.take(3).forEachIndexed { index, action ->
            builder.addAction(buildAction(context, notification, action, index))
        }
        NotificationManagerCompat.from(context).notify(systemId(notification.id), builder.build())
    }

    private fun requestCode(notification: Notification, index: Int) = systemId(notification.id) * 31 + index + 1

    private fun buildAction(context: Context, notification: Notification, action: NotificationAction, index: Int): NotificationCompat.Action {
        val code = requestCode(notification, index)
        return when (action.actionType) {
            ActionType.VIEW -> NotificationCompat.Action.Builder(
                0, action.title,
                openAppIntent(context, notification, action) ?: broadcast(context, notification, action, code, mutable = false)
            ).build()
            ActionType.SHARE -> {
                val send = Intent(Intent.ACTION_SEND).setType("text/plain")
                    .putExtra(Intent.EXTRA_SUBJECT, notification.title)
                    .putExtra(Intent.EXTRA_TEXT, notification.body)
                val chooser = Intent.createChooser(send, action.title).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                NotificationCompat.Action.Builder(
                    0, action.title,
                    PendingIntent.getActivity(context, code, chooser, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
                ).build()
            }
            ActionType.REPLY -> NotificationCompat.Action.Builder(0, action.title, broadcast(context, notification, action, code, mutable = true))
                .addRemoteInput(RemoteInput.Builder(NotificationActionReceiver.KEY_REPLY_TEXT).setLabel(action.title).build())
                .setAllowGeneratedReplies(true)
                .build()
            ActionType.COPY, ActionType.DELETE, ActionType.CUSTOM ->
                NotificationCompat.Action.Builder(0, action.title, broadcast(context, notification, action, code, mutable = false)).build()
        }
    }

    private fun actionExtras(notification: Notification, action: NotificationAction?) = Bundle().apply {
        putString(NotificationActionReceiver.EXTRA_NOTIFICATION_ID, notification.id)
        putString(NotificationActionReceiver.EXTRA_TITLE, notification.title)
        putString(NotificationActionReceiver.EXTRA_BODY, notification.body)
        putBundle(NotificationActionReceiver.EXTRA_DATA, Bundle().apply { notification.data.forEach { (k, v) -> putString(k, v) } })
        if (action != null) {
            putString(NotificationActionReceiver.EXTRA_ACTION_ID, action.id)
            putString(NotificationActionReceiver.EXTRA_ACTION_TYPE, action.actionType.name)
        }
    }

    private fun broadcast(context: Context, notification: Notification, action: NotificationAction, code: Int, mutable: Boolean): PendingIntent {
        val intent = Intent(context, NotificationActionReceiver::class.java)
            .setAction(NotificationActionReceiver.ACTION_NOTIFICATION_ACTION)
            // Distinct data so each action gets its own PendingIntent
            .setData(Uri.parse("layla-notification://${Uri.encode(notification.id)}/${Uri.encode(action.id)}"))
            .putExtras(actionExtras(notification, action))
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or
            if (mutable && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else PendingIntent.FLAG_IMMUTABLE
        return PendingIntent.getBroadcast(context, code, intent, flags)
    }

    /** Opens the app's launcher activity with the notification (and action) in the extras. */
    private fun openAppIntent(context: Context, notification: Notification, action: NotificationAction?): PendingIntent? {
        val launch = context.packageManager.getLaunchIntentForPackage(context.packageName) ?: return null
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .putExtras(actionExtras(notification, action))
        val code = if (action == null) systemId(notification.id) * 31 else requestCode(notification, notification.actions.indexOf(action))
        return PendingIntent.getActivity(context, code, launch, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }
}

/** Android channel importance for this level. */
internal fun Importance.toAndroid(): Int = when (this) {
    Importance.NONE -> NotificationManager.IMPORTANCE_NONE
    Importance.MIN -> NotificationManager.IMPORTANCE_MIN
    Importance.LOW -> NotificationManager.IMPORTANCE_LOW
    Importance.DEFAULT -> NotificationManager.IMPORTANCE_DEFAULT
    Importance.HIGH -> NotificationManager.IMPORTANCE_HIGH
    Importance.MAX -> NotificationManager.IMPORTANCE_MAX
}

/** Pre-Android-8 priority for this level. */
internal fun Importance.toPriority(): Int = when (this) {
    Importance.NONE, Importance.MIN -> NotificationCompat.PRIORITY_MIN
    Importance.LOW -> NotificationCompat.PRIORITY_LOW
    Importance.DEFAULT -> NotificationCompat.PRIORITY_DEFAULT
    Importance.HIGH -> NotificationCompat.PRIORITY_HIGH
    Importance.MAX -> NotificationCompat.PRIORITY_MAX
}

/**
 * Notification model
 */
@Serializable
data class Notification(
    val id: String,
    val channelId: String,
    val title: String,
    val body: String,
    val timestamp: Long,
    val actions: List<NotificationAction> = emptyList(),
    val data: Map<String, String> = emptyMap(),
    val largeIcon: String? = null,
    val sound: String? = null,
    val vibration: Boolean = true
)

/**
 * A notification button.
 */
@Serializable
data class NotificationAction(
    val id: String,
    val title: String,
    val actionType: ActionType,
    val icon: String? = null
)

/**
 * What a notification button does: VIEW opens the app, SHARE opens the share sheet with the body,
 * COPY copies the body to the clipboard, DELETE dismisses it, REPLY takes inline text, CUSTOM only
 * publishes an [NotificationActionEvent].
 */
@Serializable
enum class ActionType {
    VIEW,
    COPY,
    SHARE,
    DELETE,
    REPLY,
    CUSTOM
}

/**
 * Notification channel
 */
data class NotificationChannel(
    val id: String,
    val name: String,
    val description: String,
    val importance: Importance,
    val sound: String? = null,
    val vibration: Boolean = true,
    val badge: Boolean = true
)

/**
 * Notification importance levels
 */
enum class Importance {
    NONE,
    MIN,
    LOW,
    DEFAULT,
    HIGH,
    MAX
}
