package org.ninelym.togai.integration

import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.media.MediaMetadata
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Build
import android.provider.Settings
import android.service.notification.NotificationListenerService
import androidx.core.app.NotificationManagerCompat
import java.util.Calendar
import kotlin.math.exp

/**
 * Togai's notification listener. Android only lets an app read other apps' media sessions
 * ([MediaSessionManager.getActiveSessions]) when the user has granted it notification access,
 * which is granted to a declared [NotificationListenerService]; this is that service. It does
 * not read or store notifications.
 */
class TogaiNotificationListener : NotificationListenerService() {
    companion object {
        /** This listener's component, as passed to [MediaSessionManager.getActiveSessions]. */
        fun componentName(context: Context) = ComponentName(context, TogaiNotificationListener::class.java)

        /** Whether the user granted notification access to Togai. */
        fun isEnabled(context: Context): Boolean =
            NotificationManagerCompat.getEnabledListenerPackages(context).contains(context.packageName)

        /** Intent opening the system screen where notification access is granted. */
        fun settingsIntent(context: Context): Intent =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS)
                    .putExtra(Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME, componentName(context).flattenToString())
            } else {
                Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
            }
    }
}

/** Reads "Now Playing" from the system's media sessions. */
object MediaSessionReader {
    /**
     * The playing media session (or, when none is playing, the first active one). Fails with
     * [SecurityException] when notification access is not granted; null when no session exists.
     */
    fun currentMedia(context: Context): Result<SystemIntelligenceService.MediaInfo?> = runCatching {
        if (!TogaiNotificationListener.isEnabled(context)) {
            throw SecurityException("Notification access is not granted to Togai: enable it in Device integrations to read Now Playing")
        }
        val manager = context.getSystemService(Context.MEDIA_SESSION_SERVICE) as MediaSessionManager
        val controllers = manager.getActiveSessions(TogaiNotificationListener.componentName(context))
        val controller = controllers.firstOrNull { it.playbackState?.state == PlaybackState.STATE_PLAYING }
            ?: controllers.firstOrNull { it.metadata != null }
            ?: return@runCatching null
        val metadata = controller.metadata
        val state = controller.playbackState
        SystemIntelligenceService.MediaInfo(
            title = metadata?.getString(MediaMetadata.METADATA_KEY_TITLE),
            artist = metadata?.getString(MediaMetadata.METADATA_KEY_ARTIST),
            album = metadata?.getString(MediaMetadata.METADATA_KEY_ALBUM),
            packageName = controller.packageName,
            isPlaying = state?.state == PlaybackState.STATE_PLAYING,
            duration = metadata?.getLong(MediaMetadata.METADATA_KEY_DURATION)?.takeIf { it > 0 },
            position = state?.position
        )
    }
}

/**
 * Ranks the apps the user is likely to open next from the last seven days of usage statistics.
 */
object UsagePredictor {
    private const val WEEK_MS = 7L * 24 * 60 * 60 * 1000

    /** One app's usage over the window. */
    data class AppUsage(
        val packageName: String,
        /** Total foreground time, milliseconds. */
        val foregroundMs: Long,
        /** Last time used, epoch milliseconds. */
        val lastUsed: Long,
        /** Times the app came to the foreground within an hour of the current time of day. */
        val launchesAtThisHour: Int
    )

    /**
     * Read usage statistics and events and rank launchable apps (excluding Togai). Fails when
     * usage access is not granted.
     */
    fun predict(context: Context, limit: Int = 5, now: Long = System.currentTimeMillis()): Result<List<SystemIntelligenceService.AppPrediction>> = runCatching {
        if (!SystemIntelligenceService.hasUsageStatsPermission(context)) {
            throw SecurityException("Usage access is not granted to Togai: enable it in Device integrations")
        }
        val manager = context.getSystemService(Context.USAGE_STATS_SERVICE) as UsageStatsManager
        val start = now - WEEK_MS
        val totals = manager.queryAndAggregateUsageStats(start, now)
        val currentHour = Calendar.getInstance().apply { timeInMillis = now }.get(Calendar.HOUR_OF_DAY)
        val hourly = mutableMapOf<String, Int>()
        val events = manager.queryEvents(start, now)
        val event = UsageEvents.Event()
        val cal = Calendar.getInstance()
        while (events.hasNextEvent()) {
            events.getNextEvent(event)
            @Suppress("DEPRECATION")
            if (event.eventType != UsageEvents.Event.MOVE_TO_FOREGROUND) continue
            cal.timeInMillis = event.timeStamp
            val diff = Math.floorMod(cal.get(Calendar.HOUR_OF_DAY) - currentHour, 24)
            if (diff <= 1 || diff >= 23) hourly.merge(event.packageName, 1, Int::plus)
        }
        val pm = context.packageManager
        val usage = totals.values
            .filter { it.packageName != context.packageName && pm.getLaunchIntentForPackage(it.packageName) != null }
            .map { AppUsage(it.packageName, it.totalTimeInForeground, it.lastTimeUsed, hourly[it.packageName] ?: 0) }
        rank(usage, now, limit).map { (app, score, reason) ->
            val label = runCatching { pm.getApplicationLabel(pm.getApplicationInfo(app.packageName, 0)).toString() }
                .getOrDefault(app.packageName)
            SystemIntelligenceService.AppPrediction(app.packageName, label, score, reason, app.lastUsed)
        }
    }

    /**
     * Score each app as 0.4 × foreground time (relative to the most used app) + 0.3 × recency
     * (e^(−hours since use / 12)) + 0.3 × launches around this hour (relative to the maximum),
     * and return the [limit] best with their score (0..1, a ranking score, not a probability)
     * and the component that contributed most.
     */
    fun rank(usage: List<AppUsage>, now: Long, limit: Int): List<Triple<AppUsage, Float, SystemIntelligenceService.PredictionReason>> {
        val used = usage.filter { it.foregroundMs > 0 || it.launchesAtThisHour > 0 }
        if (used.isEmpty()) return emptyList()
        val maxForeground = used.maxOf { it.foregroundMs }.coerceAtLeast(1)
        val maxHourly = used.maxOf { it.launchesAtThisHour }.coerceAtLeast(1)
        return used.map { app ->
            val frequency = 0.4 * app.foregroundMs / maxForeground
            val hours = ((now - app.lastUsed).coerceAtLeast(0)) / 3_600_000.0
            val recency = 0.3 * exp(-hours / 12)
            val timePattern = 0.3 * app.launchesAtThisHour / maxHourly
            val reason = when (maxOf(frequency, recency, timePattern)) {
                timePattern -> SystemIntelligenceService.PredictionReason.TIME_PATTERN
                recency -> SystemIntelligenceService.PredictionReason.RECENT_USE
                else -> SystemIntelligenceService.PredictionReason.FREQUENT_USE
            }
            Triple(app, (frequency + recency + timePattern).toFloat(), reason)
        }.sortedByDescending { it.second }.take(limit)
    }
}
