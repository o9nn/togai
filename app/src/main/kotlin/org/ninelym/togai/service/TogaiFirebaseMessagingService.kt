package org.ninelym.togai.service

import android.util.Log
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.ninelym.layla.notification.NotificationService
import org.ninelym.layla.notification.PushMessageRouter
import org.ninelym.layla.notification.PushRoute
import org.ninelym.layla.tasker.WorkflowScheduler
import org.ninelym.togai.TogaiApplication

/**
 * Firebase Cloud Messaging service
 *
 * Registers the FCM token with the configured push server and routes incoming messages (both the
 * notification and the data payload, see [PushMessageRouter]) to the app's [NotificationService] or
 * to a background workflow run.
 */
class TogaiFirebaseMessagingService : FirebaseMessagingService() {

    private val TAG = "TogaiFCM"

    /** Stores the new token and sends it to the push server, if one is configured. */
    override fun onNewToken(token: String) {
        super.onNewToken(token)
        Log.i(TAG, "New FCM token received")
        sendTokenToServer(token)
    }

    private fun sendTokenToServer(token: String) {
        val prefs = getSharedPreferences("togai_prefs", MODE_PRIVATE)
        prefs.edit().putString("fcm_token", token).apply()

        // Registered with the push server configured under "push_server_url", if any
        val server = prefs.getString("push_server_url", null)
        if (server == null) {
            Log.i(TAG, "No push server configured; token kept on device only")
            return
        }
        Thread {
            try {
                val body = """{"token":"$token"}""".toRequestBody("application/json".toMediaType())
                okhttp3.OkHttpClient().newCall(
                    okhttp3.Request.Builder().url("${server.trimEnd('/')}/fcm-token").post(body).build()
                ).execute().use { response ->
                    if (response.isSuccessful) Log.i(TAG, "Token registered with push server")
                    else Log.e(TAG, "Push server rejected token: HTTP ${response.code}")
                }
            } catch (e: java.io.IOException) {
                Log.e(TAG, "Failed to send token to push server", e)
            }
        }.start()
    }

    /** Routes the message (runs on a background thread). */
    override fun onMessageReceived(message: RemoteMessage) {
        super.onMessageReceived(message)
        Log.i(TAG, "Message received from: ${message.from}")
        val route = PushMessageRouter.route(
            data = message.data,
            notificationTitle = message.notification?.title,
            notificationBody = message.notification?.body,
            messageId = message.messageId
        )
        handle(route)
    }

    /** Carries out [route] with the app's services. */
    internal fun handle(route: PushRoute) {
        val layla = (application as? TogaiApplication)?.layla
        when (route) {
            is PushRoute.ShowNotification -> {
                val notifications = layla?.notificationService ?: NotificationService(applicationContext)
                val result = runBlocking {
                    if (route.sendAt != null) notifications.scheduleNotification(route.notification, route.sendAt)
                    else notifications.showNotification(route.notification)
                }
                result.onFailure { Log.e(TAG, "Push notification not shown: ${it.message}") }
                if (layla == null) notifications.shutdown()
            }
            is PushRoute.RunWorkflow -> runCatching {
                WorkflowScheduler(applicationContext).enqueueRun(route.workflowId, route.variables)
            }.onFailure { Log.e(TAG, "Could not queue workflow ${route.workflowId}", it) }
            is PushRoute.Rejected -> Log.w(TAG, "Push message ignored: ${route.reason}")
        }
    }
}
