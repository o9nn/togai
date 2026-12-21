package org.ninelym.layla.analytics

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.ninelym.layla.chat.ChatService
import org.ninelym.layla.inference.LaylaInferenceService
import org.ninelym.llm.ModelEndpointConfig
import org.ninelym.llm.OpenAICompatibleModel
import org.ninelym.testing.ChatCompletionsServer
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import java.nio.file.Files

/** Measured sessions, persistence in [AnalyticsDatabase], and chat outcome tracking. */
@RunWith(RobolectricTestRunner::class)
class AnalyticsMonitoringServiceTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val db = AnalyticsDatabase.inMemory(context)
    private var now = 10_000_000L
    private val services = mutableListOf<AnalyticsMonitoringService>()

    private fun service(cloud: ((Boolean) -> Unit)? = null, logger: ((String, Map<String, String>) -> Unit)? = null) =
        AnalyticsMonitoringService(db.analyticsDao(), settingsFile = Files.createTempFile("a", ".json").toFile().also { it.delete() },
            cloudCollection = cloud, cloudLogger = logger, clock = { now }).also { services += it }

    @After
    fun tearDown() {
        services.forEach { it.shutdown() }
        db.close()
    }

    @Test
    fun `session duration is measured and stored, not assumed`(): Unit = runBlocking {
        val analytics = service()
        analytics.awaitLoaded()
        assertNull(analytics.getUsageReport().avgSessionDuration)
        analytics.sessionStarted(); now += 60_000; analytics.sessionEnded()
        analytics.sessionStarted(); now += 120_000; analytics.sessionEnded()
        analytics.trackFeatureUsage("documents")
        val report = analytics.getUsageReport()
        assertEquals(2, report.totalSessions)
        assertEquals(90_000L, report.avgSessionDuration)
        analytics.flush()

        // A new process reads them back from the database
        val reloaded = service()
        reloaded.awaitLoaded()
        assertEquals(90_000L, reloaded.getUsageReport().avgSessionDuration)
        assertEquals(mapOf("documents" to 1), reloaded.getUsageReport().topFeatures)
    }

    @Test
    fun `a session cut off by process death ends at its last event`(): Unit = runBlocking {
        val killed = service()
        killed.awaitLoaded()
        killed.sessionStarted()
        now += 30_000
        killed.trackEvent("tap")
        killed.flush()
        now += 1_000_000 // process gone, no sessionEnded

        val next = service()
        next.awaitLoaded()
        assertEquals(30_000L, next.getUsageReport().avgSessionDuration)
    }

    @Test
    fun `activity lifecycle drives sessions`(): Unit = runBlocking {
        val analytics = service()
        val tracker = SessionTracker(analytics)
        val activity = Robolectric.buildActivity(android.app.Activity::class.java).get()
        tracker.onActivityStarted(activity)
        now += 5_000
        tracker.onActivityStopped(activity)
        assertEquals(5_000L, analytics.getUsageReport().avgSessionDuration)
    }

    @Test
    fun `sessions that start before the analytics service exists are recorded with their own times`(): Unit = runBlocking {
        val analytics = service()
        val ready = kotlinx.coroutines.CompletableDeferred<AnalyticsMonitoringService>()
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default)
        val tracker = SessionTracker(scope) { ready.await() }
        val activity = Robolectric.buildActivity(android.app.Activity::class.java).get()
        // A session starts and ends while the service is still being built
        tracker.onActivityStarted(activity)
        Thread.sleep(40)
        tracker.onActivityStopped(activity)
        ready.complete(analytics)
        kotlinx.coroutines.withTimeout(5_000) {
            while (analytics.getUsageReport().avgSessionDuration == null) kotlinx.coroutines.delay(10)
        }
        val duration = analytics.getUsageReport().avgSessionDuration!!
        assertTrue("duration $duration should be the real 40ms+, not 0", duration in 40L..5_000L)
        scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
    }

    @Test
    fun `local analytics can be turned off and cloud only receives events after opt-in`(): Unit = runBlocking {
        val sent = mutableListOf<String>()
        var collecting = false
        val analytics = service(cloud = { collecting = it }, logger = { name, _ -> sent += name })
        analytics.trackEvent("before_opt_in")
        assertTrue(sent.isEmpty())
        analytics.setCloudAnalyticsEnabled(true).getOrThrow()
        assertTrue(collecting)
        analytics.trackEvent("after_opt_in", mapOf("email" to "x@y.z", "screen" to "chat"))
        assertEquals(listOf("after_opt_in"), sent)

        analytics.setLocalAnalyticsEnabled(false)
        val before = analytics.getUsageReport().totalEvents
        analytics.trackEvent("ignored")
        assertEquals(before, analytics.getUsageReport().totalEvents)
        assertTrue(service().setCloudAnalyticsEnabled(true).isFailure) // nothing wired
    }

    @Test
    fun `chat replies and failures are recorded from the chat service`(): Unit = runBlocking {
        ChatCompletionsServer().use { server ->
            val chat = ChatService(LaylaInferenceService({ Result.success(OpenAICompatibleModel(ModelEndpointConfig(server.baseUrl, "test-model"))) }))
            val analytics = service()
            val scope = CoroutineScope(Dispatchers.Default)
            ChatAnalyticsObserver(chat, analytics).start(scope)
            delay(100)
            val id = chat.createConversation()
            chat.sendMessage(id, "hi").getOrThrow()
            server.failWith = 500
            assertTrue(chat.sendMessage(id, "again").isFailure)
            withTimeout(5_000) {
                while (analytics.getErrorReport().totalErrors == 0 || analytics.getUsageReport().topFeatures["chat_reply"] != 1) delay(20)
            }
            assertEquals(mapOf("chat_reply_failed" to 1), analytics.getErrorReport().errorsByType)
            scope.cancel()
            chat.shutdown()
        }
    }

    @Test
    fun `clearing deletes the stored rows`(): Unit = runBlocking {
        val analytics = service()
        analytics.awaitLoaded()
        analytics.trackEvent("a"); analytics.trackError("e", "boom")
        analytics.flush()
        assertTrue(analytics.storedRecordCount() >= 2)
        analytics.clearAll()
        assertEquals(0, analytics.storedRecordCount())
        assertFalse(analytics.exportJson().contains("boom"))
    }
}
