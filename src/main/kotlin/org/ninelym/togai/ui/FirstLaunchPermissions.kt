package org.ninelym.togai.ui

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.platform.LocalContext
import org.ninelym.layla.notification.NotificationService
import org.ninelym.layla.notification.rememberNotificationPermissionRequest

/**
 * Remembers which permissions the app has already asked for on first launch, so the system dialog
 * is shown once and not on every start (later the user can allow them from the Status screen).
 */
object FirstLaunchPermissions {
    private const val PREFS = "togai_first_launch"
    private const val KEY_NOTIFICATIONS_ASKED = "notifications_asked"

    /** Whether the notification permission should be requested now: not asked before and not granted. */
    fun shouldAskNotifications(context: Context): Boolean =
        !context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_NOTIFICATIONS_ASKED, false) &&
            !NotificationService.hasPostPermission(context)

    /** Record that the notification permission was requested. */
    fun markNotificationsAsked(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_NOTIFICATIONS_ASKED, true).apply()
    }
}

/**
 * On the app's first launch, asks for POST_NOTIFICATIONS (Android 13+), which chat replies,
 * reminders, workflows and background tasks need to show notifications. Asked once; afterwards the
 * Status screen shows whether notifications are allowed and offers to ask again.
 */
@Composable
fun RequestNotificationsOnFirstLaunch() {
    val context = LocalContext.current
    val request = rememberNotificationPermissionRequest { FirstLaunchPermissions.markNotificationsAsked(context) }
    LaunchedEffect(Unit) {
        if (FirstLaunchPermissions.shouldAskNotifications(context)) {
            FirstLaunchPermissions.markNotificationsAsked(context)
            request()
        }
    }
}
