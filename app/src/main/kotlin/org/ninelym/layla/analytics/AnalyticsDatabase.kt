package org.ninelym.layla.analytics

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase

/** The analytics feature's on-device database (`analytics.db`). Nothing in it leaves the device. */
@Database(
    entities = [EventEntity::class, ErrorEntity::class, MetricEntity::class, SessionEntity::class],
    version = 1,
    exportSchema = false
)
abstract class AnalyticsDatabase : RoomDatabase() {

    /** Access to the stored analytics. */
    abstract fun analyticsDao(): AnalyticsDao

    companion object {
        /** File name of the on-device database. */
        const val NAME = "analytics.db"

        /** Opens (creating on first use) the analytics database in the app's private storage. */
        fun create(context: Context): AnalyticsDatabase =
            Room.databaseBuilder(context.applicationContext, AnalyticsDatabase::class.java, NAME).build()

        /** A database that lives only in memory, for tests. */
        fun inMemory(context: Context): AnalyticsDatabase =
            Room.inMemoryDatabaseBuilder(context.applicationContext, AnalyticsDatabase::class.java).allowMainThreadQueries().build()
    }
}

/** A stored [AnalyticsEvent]; [properties] is a JSON object. */
@Entity(tableName = "events")
data class EventEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val timestamp: Long,
    val type: String,
    val name: String,
    val properties: String
)

/** A stored [ErrorEvent]. */
@Entity(tableName = "errors")
data class ErrorEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val timestamp: Long,
    val errorType: String,
    val message: String,
    val stackTrace: String?,
    val severity: String
)

/** A stored [PerformanceMetric]. */
@Entity(tableName = "metrics")
data class MetricEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val timestamp: Long,
    val operation: String,
    val durationMs: Long,
    val memoryUsageMB: Long?,
    val success: Boolean
)

/** A foreground session: from the first visible activity to the last one stopping. */
@Entity(tableName = "sessions")
data class SessionEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val startTime: Long,
    /** Null while the session is open (or if the process died before it ended). */
    val endTime: Long? = null
)

/** Reads and writes [AnalyticsDatabase]. */
@Dao
interface AnalyticsDao {
    /** Stores an event. */
    @Insert
    suspend fun insertEvent(event: EventEntity): Long

    /** Stores an error. */
    @Insert
    suspend fun insertError(error: ErrorEntity): Long

    /** Stores a metric. */
    @Insert
    suspend fun insertMetric(metric: MetricEntity): Long

    /** Starts a session; returns its id. */
    @Insert
    suspend fun insertSession(session: SessionEntity): Long

    /** Ends session [id] at [endTime]. */
    @Query("UPDATE sessions SET endTime = :endTime WHERE id = :id")
    suspend fun endSession(id: Long, endTime: Long)

    /** Events since [since], oldest first, at most [limit] (the newest ones). */
    @Query("SELECT * FROM (SELECT * FROM events WHERE timestamp >= :since ORDER BY timestamp DESC LIMIT :limit) ORDER BY timestamp ASC")
    suspend fun eventsSince(since: Long, limit: Int): List<EventEntity>

    /** Errors since [since], oldest first, at most [limit]. */
    @Query("SELECT * FROM (SELECT * FROM errors WHERE timestamp >= :since ORDER BY timestamp DESC LIMIT :limit) ORDER BY timestamp ASC")
    suspend fun errorsSince(since: Long, limit: Int): List<ErrorEntity>

    /** Metrics since [since], oldest first, at most [limit]. */
    @Query("SELECT * FROM (SELECT * FROM metrics WHERE timestamp >= :since ORDER BY timestamp DESC LIMIT :limit) ORDER BY timestamp ASC")
    suspend fun metricsSince(since: Long, limit: Int): List<MetricEntity>

    /** Sessions started since [since], oldest first. */
    @Query("SELECT * FROM sessions WHERE startTime >= :since ORDER BY startTime ASC")
    suspend fun sessionsSince(since: Long): List<SessionEntity>

    /** Timestamp of the newest event at or after [from], or null. */
    @Query("SELECT MAX(timestamp) FROM events WHERE timestamp >= :from")
    suspend fun lastEventAfter(from: Long): Long?

    /** Number of stored rows across all tables. */
    @Query("SELECT (SELECT COUNT(*) FROM events) + (SELECT COUNT(*) FROM errors) + (SELECT COUNT(*) FROM metrics) + (SELECT COUNT(*) FROM sessions)")
    suspend fun rowCount(): Int

    /** Deletes rows older than [before]. */
    @Query("DELETE FROM events WHERE timestamp < :before")
    suspend fun pruneEvents(before: Long)

    /** Deletes errors older than [before]. */
    @Query("DELETE FROM errors WHERE timestamp < :before")
    suspend fun pruneErrors(before: Long)

    /** Deletes metrics older than [before]. */
    @Query("DELETE FROM metrics WHERE timestamp < :before")
    suspend fun pruneMetrics(before: Long)

    /** Deletes sessions started before [before]. */
    @Query("DELETE FROM sessions WHERE startTime < :before")
    suspend fun pruneSessions(before: Long)

    /** Deletes every event. */
    @Query("DELETE FROM events")
    suspend fun clearEvents()

    /** Deletes every error. */
    @Query("DELETE FROM errors")
    suspend fun clearErrors()

    /** Deletes every metric. */
    @Query("DELETE FROM metrics")
    suspend fun clearMetrics()

    /** Deletes every session. */
    @Query("DELETE FROM sessions")
    suspend fun clearSessions()
}
