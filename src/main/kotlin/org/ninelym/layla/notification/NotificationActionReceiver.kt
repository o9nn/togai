package org.ninelym.layla.notification

import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.RemoteInput
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow

/**
 * A notification button press.
 */
data class NotificationActionEvent(
    /** [Notification.id] of the notification. */
    val notificationId: String,
    /** [NotificationAction.id] of the button. */
    val actionId: String,
    /** The button's type. */
    val actionType: ActionType,
    /** The notification's [Notification.data]. */
    val data: Map<String, String>,
    /** Text typed into a REPLY button, otherwise null. */
    val replyText: String? = null
)

/**
 * Process-wide stream of notification button presses. Events published while nothing collects are
 * dropped (the built-in COPY/DELETE/REPLY handling happens in the receiver regardless).
 */
object NotificationActionBus {
    private val _events = MutableSharedFlow<NotificationActionEvent>(extraBufferCapacity = 64)

    /** Button presses, as they happen. */
    val events: SharedFlow<NotificationActionEvent> = _events.asSharedFlow()

    /** Publish [event]; returns false if the buffer was full. */
    fun publish(event: NotificationActionEvent): Boolean = _events.tryEmit(event)
}

/**
 * Receives the PendingIntents of notification buttons. COPY puts the notification text on the
 * clipboard, DELETE and REPLY dismiss the notification; every press is published on
 * [NotificationActionBus].
 */
class NotificationActionReceiver : BroadcastReceiver() {

    /** Handles one button press. */
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_NOTIFICATION_ACTION) return
        val event = parse(intent) ?: run {
            Log.w(TAG, "Ignoring malformed notification action intent")
            return
        }
        val manager = NotificationManagerCompat.from(context)
        when (event.actionType) {
            ActionType.COPY -> {
                val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText(intent.getStringExtra(EXTRA_TITLE) ?: "Layla", intent.getStringExtra(EXTRA_BODY).orEmpty()))
                manager.cancel(NotificationPoster.systemId(event.notificationId))
            }
            ActionType.DELETE, ActionType.REPLY -> manager.cancel(NotificationPoster.systemId(event.notificationId))
            else -> Unit
        }
        NotificationActionBus.publish(event)
    }

    /** Intent action and extras. */
    companion object {
        private const val TAG = "NotificationAction"
        /** Broadcast action of notification buttons. */
        const val ACTION_NOTIFICATION_ACTION = "org.ninelym.layla.notification.ACTION"
        /** Extra: notification id. */
        const val EXTRA_NOTIFICATION_ID = "org.ninelym.layla.notification.extra.ID"
        /** Extra: notification title. */
        const val EXTRA_TITLE = "org.ninelym.layla.notification.extra.TITLE"
        /** Extra: notification body. */
        const val EXTRA_BODY = "org.ninelym.layla.notification.extra.BODY"
        /** Extra: notification data (Bundle of strings). */
        const val EXTRA_DATA = "org.ninelym.layla.notification.extra.DATA"
        /** Extra: action id. */
        const val EXTRA_ACTION_ID = "org.ninelym.layla.notification.extra.ACTION_ID"
        /** Extra: action type name. */
        const val EXTRA_ACTION_TYPE = "org.ninelym.layla.notification.extra.ACTION_TYPE"
        /** RemoteInput key of REPLY text. */
        const val KEY_REPLY_TEXT = "org.ninelym.layla.notification.REPLY_TEXT"

        /** Reads a button press from its intent, or null if the intent lacks the extras. */
        fun parse(intent: Intent): NotificationActionEvent? {
            val id = intent.getStringExtra(EXTRA_NOTIFICATION_ID) ?: return null
            val actionId = intent.getStringExtra(EXTRA_ACTION_ID) ?: return null
            val type = intent.getStringExtra(EXTRA_ACTION_TYPE)?.let { runCatching { ActionType.valueOf(it) }.getOrNull() } ?: return null
            val dataBundle = intent.getBundleExtra(EXTRA_DATA)
            val data = dataBundle?.keySet()?.associateWith { dataBundle.getString(it).orEmpty() } ?: emptyMap()
            val reply = RemoteInput.getResultsFromIntent(intent)?.getCharSequence(KEY_REPLY_TEXT)?.toString()
            return NotificationActionEvent(id, actionId, type, data, reply)
        }
    }
}
