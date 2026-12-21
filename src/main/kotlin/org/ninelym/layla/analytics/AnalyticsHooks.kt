package org.ninelym.layla.analytics

import android.app.Activity
import android.app.Application
import android.os.Bundle
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.ninelym.layla.chat.ChatService
import org.ninelym.layla.chat.MessageRole
import org.ninelym.layla.chat.MessageState

/**
 * Measures foreground sessions from the activity lifecycle: a session starts when the first
 * activity becomes visible and ends when the last one stops (configuration changes don't end it).
 * Register it with `Application.registerActivityLifecycleCallbacks`.
 */
class SessionTracker private constructor(
    private val analytics: AnalyticsMonitoringService?,
    private val events: kotlinx.coroutines.channels.Channel<(AnalyticsMonitoringService) -> Unit>?
) : Application.ActivityLifecycleCallbacks {

    /** Records sessions in [analytics] directly. */
    constructor(analytics: AnalyticsMonitoringService) : this(analytics, null)

    /**
     * Records sessions in the analytics service [analytics] returns once it is available, so the
     * tracker can be registered at startup without building the service on the main thread.
     * Events keep their own timestamps and order.
     */
    constructor(scope: CoroutineScope, analytics: suspend () -> AnalyticsMonitoringService) :
        this(null, kotlinx.coroutines.channels.Channel(kotlinx.coroutines.channels.Channel.UNLIMITED)) {
        val queue = events!!
        scope.launch {
            val service = analytics()
            for (event in queue) event(service)
        }
    }

    private var started = 0

    private fun record(event: (AnalyticsMonitoringService) -> Unit) {
        analytics?.let(event) ?: events?.trySend(event)
    }

    override fun onActivityStarted(activity: Activity) {
        if (started++ == 0) {
            val at = System.currentTimeMillis()
            record { if (analytics != null) it.sessionStarted() else it.sessionStarted(at) }
        }
    }

    override fun onActivityStopped(activity: Activity) {
        started = maxOf(0, started - 1)
        if (started == 0 && !activity.isChangingConfigurations) {
            val at = System.currentTimeMillis()
            record { if (analytics != null) it.sessionEnded() else it.sessionEnded(at) }
        }
    }

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
    override fun onActivityResumed(activity: Activity) = Unit
    override fun onActivityPaused(activity: Activity) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
    override fun onActivityDestroyed(activity: Activity) = Unit
}

/**
 * Records chat outcomes from [ChatService.conversations] without touching chat logic: every
 * assistant reply that finishes is a `chat_reply` feature use plus a performance metric (its
 * inference time); every reply that fails is a tracked error. Messages that existed when
 * observation began are not counted.
 */
class ChatAnalyticsObserver(
    private val chat: ChatService,
    private val analytics: AnalyticsMonitoringService
) {
    private val seen = HashSet<String>()

    /** Starts observing in [scope]; cancel the returned job to stop. */
    fun start(scope: CoroutineScope): Job = scope.launch {
        chat.awaitLoaded()
        chat.conversations.value.values.flatMap { it.messages }.forEach { seen += it.id }
        chat.conversations.collect { conversations ->
            for (message in conversations.values.flatMap { it.messages }) {
                if (message.role != MessageRole.ASSISTANT || message.id in seen) continue
                when (message.state) {
                    MessageState.SENT -> {
                        seen += message.id
                        analytics.trackFeatureUsage("chat_reply", message.inferenceTimeMs)
                        message.inferenceTimeMs?.let { analytics.recordPerformance("chat_reply", it, success = true) }
                    }
                    MessageState.ERROR -> {
                        seen += message.id
                        analytics.trackError("chat_reply_failed", message.error ?: "Reply failed", severity = ErrorSeverity.MEDIUM)
                    }
                    else -> Unit // still generating
                }
            }
        }
    }
}
