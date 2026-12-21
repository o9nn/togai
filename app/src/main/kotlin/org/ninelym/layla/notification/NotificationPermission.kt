package org.ninelym.layla.notification

import android.Manifest
import android.os.Build
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.LocalContext

/**
 * Asks for the POST_NOTIFICATIONS runtime permission (Android 13+) through the Activity Result API.
 *
 * Create it while the activity is being created (e.g. as a property or in `onCreate`), because
 * Activity Result launchers must be registered before the activity is STARTED. [request] reports
 * whether the app can post notifications: immediately when no prompt is needed (already granted,
 * or Android 12 and below, where only the system settings switch matters), otherwise after the user
 * answers the system dialog.
 */
class NotificationPermissionRequester(
    private val activity: ComponentActivity,
    private val onResult: (granted: Boolean) -> Unit
) {
    private val launcher: ActivityResultLauncher<String> =
        activity.registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            onResult(granted && NotificationService.hasPostPermission(activity))
        }

    /** Prompt for the permission if needed; [onResult] receives the outcome. */
    fun request() {
        if (NotificationService.hasPostPermission(activity) || Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            onResult(NotificationService.hasPostPermission(activity))
        } else {
            launcher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    /** Whether the app should explain why it needs notifications before asking again. */
    fun shouldShowRationale(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            activity.shouldShowRequestPermissionRationale(Manifest.permission.POST_NOTIFICATIONS)
}

/**
 * Compose counterpart of [NotificationPermissionRequester]: returns a function that asks for the
 * notification permission when called and passes whether notifications may be posted to [onResult].
 */
@Composable
fun rememberNotificationPermissionRequest(onResult: (granted: Boolean) -> Unit): () -> Unit {
    val context = LocalContext.current
    val currentOnResult = rememberUpdatedState(onResult)
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        currentOnResult.value(granted && NotificationService.hasPostPermission(context))
    }
    return remember(context, launcher) {
        {
            if (NotificationService.hasPostPermission(context) || Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                currentOnResult.value(NotificationService.hasPostPermission(context))
            } else {
                launcher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }
}
