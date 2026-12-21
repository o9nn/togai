package org.ninelym.layla.notification

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
class NotificationServiceTest {

    private lateinit var app: Application
    private lateinit var service: NotificationService
    private lateinit var manager: NotificationManager

    @Before
    fun setup() {
        app = ApplicationProvider.getApplicationContext()
        WorkManagerTestInitHelper.initializeTestWorkManager(
            app, Configuration.Builder().setMinimumLoggingLevel(Log.DEBUG).setExecutor(SynchronousExecutor()).build()
        )
        manager = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        service = NotificationService(app)
    }

    @After
    fun teardown() = service.shutdown()

    private fun posted() = shadowOf(manager).allNotifications

    @Test
    fun `channels are created with their importance`() {
        assertEquals(NotificationManager.IMPORTANCE_HIGH, manager.getNotificationChannel("ai_responses").importance)
        assertEquals(NotificationManager.IMPORTANCE_LOW, manager.getNotificationChannel("background").importance)
        assertEquals(NotificationManager.IMPORTANCE_DEFAULT, manager.getNotificationChannel("default").importance)
    }

    @Test
    fun `notification is posted with one pending intent per action`() = runBlocking {
        service.showActionNotification(
            "Title", "Body text",
            listOf(
                NotificationAction("copy", "Copy", ActionType.COPY),
                NotificationAction("del", "Dismiss", ActionType.DELETE),
                NotificationAction("share", "Share", ActionType.SHARE)
            )
        ).getOrThrow()
        val notification = posted().single()
        assertEquals("default", notification.channelId)
        assertEquals(3, notification.actions.size)
        val copy = shadowOf(notification.actions[0].actionIntent)
        assertTrue(copy.isBroadcast)
        assertEquals(NotificationActionReceiver::class.java.name, copy.savedIntent.component!!.className)
        assertEquals("copy", copy.savedIntent.getStringExtra(NotificationActionReceiver.EXTRA_ACTION_ID))
        assertTrue(shadowOf(notification.actions[2].actionIntent).isActivity)
        // Distinct PendingIntents per action
        assertFalse(notification.actions[0].actionIntent == notification.actions[1].actionIntent)
        assertEquals(1, service.notifications.value.size)
    }

    @Test
    fun `posting fails clearly without the notification permission`() = runBlocking {
        shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val error = service.showSimpleNotification("t", "b").exceptionOrNull()
        assertTrue(error is SecurityException && error.message!!.contains("POST_NOTIFICATIONS"))
        assertTrue(posted().isEmpty())
        assertFalse(service.canPostNotifications())
    }

    @Test
    fun `copy action puts the text on the clipboard, dismisses and publishes the event`() = runBlocking {
        val id = service.showAIResponseNotification("q", "The answer").getOrThrow()
        val copyIntent = shadowOf(posted().single().actions[1].actionIntent).savedIntent
        val event = async(start = CoroutineStart.UNDISPATCHED) { withTimeout(5_000) { service.actionEvents.first() } }
        NotificationActionReceiver().onReceive(app, copyIntent)
        val received = event.await()
        assertEquals(id, received.notificationId)
        assertEquals(ActionType.COPY, received.actionType)
        assertEquals("q", received.data["query"])
        val clipboard = app.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        assertEquals("The answer", clipboard.primaryClip!!.getItemAt(0).text.toString())
        assertTrue(posted().isEmpty())
    }

    @Test
    fun `scheduled notification is WorkManager work that posts when due`() = runBlocking {
        val notification = Notification("sched-1", "task_completion", "Later", "Reminder", System.currentTimeMillis())
        service.scheduleNotification(notification, System.currentTimeMillis() + 60_000).getOrThrow()
        assertTrue(posted().isEmpty())
        val work = WorkManager.getInstance(app).getWorkInfosForUniqueWork(NotificationService.scheduleName("sched-1")).get().single()
        assertEquals(WorkInfo.State.ENQUEUED, work.state)
        WorkManagerTestInitHelper.getTestDriver(app)!!.setInitialDelayMet(work.id)
        assertEquals("Later", posted().single().extras.getString(android.app.Notification.EXTRA_TITLE))
    }

    @Test
    fun `cancelling a scheduled notification cancels its work`() = runBlocking {
        val notification = Notification("sched-2", "default", "Later", "x", System.currentTimeMillis())
        service.scheduleNotification(notification, System.currentTimeMillis() + 60_000).getOrThrow()
        service.cancelNotification("sched-2").getOrThrow()
        val work = WorkManager.getInstance(app).getWorkInfosForUniqueWork(NotificationService.scheduleName("sched-2")).get().single()
        assertEquals(WorkInfo.State.CANCELLED, work.state)
    }

    @Test
    fun `notifications round-trip through their stored form`() {
        val n = Notification("i", "messages", "t", "b", 5, listOf(NotificationAction("r", "Reply", ActionType.REPLY)), mapOf("k" to "v"))
        assertEquals(n, NotificationService.decode(NotificationService.encode(n)))
    }

    @Test
    fun `permission requester reports a granted permission without prompting`() {
        var result: Boolean? = null
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).create()
        val requester = NotificationPermissionRequester(controller.get()) { result = it }
        controller.start().resume()
        requester.request()
        assertEquals(true, result)
        assertNull(shadowOf(controller.get()).lastRequestedPermission)
    }

    @Test
    fun `permission requester prompts and reports the user's answer`() {
        shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        var result: Boolean? = null
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).create()
        val activity = controller.get()
        val requester = NotificationPermissionRequester(activity) { result = it }
        controller.start().resume()
        requester.request()
        val request = shadowOf(activity).lastRequestedPermission
        assertTrue(request.requestedPermissions.contains(Manifest.permission.POST_NOTIFICATIONS))
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        @Suppress("DEPRECATION")
        activity.onRequestPermissionsResult(request.requestCode, request.requestedPermissions, intArrayOf(PackageManager.PERMISSION_GRANTED))
        assertEquals(true, result)
    }
}
