package org.ninelym.layla.sharing

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.Upsert

/**
 * Room database of the sharing feature: the share history and the user's share templates. Owned by
 * the sharing feature only.
 */
@Database(entities = [ShareRecordEntity::class, ShareTemplateEntity::class], version = 1, exportSchema = false)
abstract class SharingDatabase : RoomDatabase() {

    /** Access to the share history and templates. */
    abstract fun sharingDao(): SharingDao

    companion object {
        /** File name of the on-device database. */
        const val NAME = "sharing.db"

        /** Opens (creating on first use) the app's sharing database in its private storage. */
        fun create(context: Context): SharingDatabase =
            Room.databaseBuilder(context.applicationContext, SharingDatabase::class.java, NAME).build()

        /** A database that lives only in memory, for tests. */
        fun inMemory(context: Context): SharingDatabase =
            Room.inMemoryDatabaseBuilder(context.applicationContext, SharingDatabase::class.java)
                .allowMainThreadQueries().build()
    }
}

/** One entry of the share history. */
@Entity(tableName = "share_history")
data class ShareRecordEntity(
    /** Record id. */
    @PrimaryKey val id: String,
    /** [ShareType] name. */
    val type: String,
    /** [ShareFormat] name. */
    val format: String,
    /** [SocialPlatform] name, or null for the system share sheet / cloud. */
    val platform: String?,
    /** Where it went (share sheet, an app, a cloud URL). */
    val sharedTo: String,
    /** Whether the share was handed off successfully. */
    val success: Boolean,
    /** When, epoch milliseconds. */
    val timestamp: Long
)

/** A stored share template. */
@Entity(tableName = "share_templates")
data class ShareTemplateEntity(
    /** Template id. */
    @PrimaryKey val id: String,
    /** Name shown to the user. */
    val name: String,
    /** Template text with `{{variable}}` placeholders. */
    val template: String,
    /** Variable names, newline separated. */
    val variables: String,
    /** Creation time, epoch milliseconds. */
    val createdAt: Long
)

/** Queries and writes for [SharingDatabase]. */
@Dao
interface SharingDao {
    /** The share history, newest first. */
    @Query("SELECT * FROM share_history ORDER BY timestamp DESC, rowid DESC")
    suspend fun history(): List<ShareRecordEntity>

    /** Adds a history entry. */
    @Upsert
    suspend fun insertRecord(record: ShareRecordEntity)

    /** Deletes the whole history. */
    @Query("DELETE FROM share_history")
    suspend fun clearHistory()

    /** Every template, oldest first. */
    @Query("SELECT * FROM share_templates ORDER BY createdAt ASC")
    suspend fun templates(): List<ShareTemplateEntity>

    /** Inserts or updates a template. */
    @Upsert
    suspend fun upsertTemplate(template: ShareTemplateEntity)

    /** Deletes a template. */
    @Query("DELETE FROM share_templates WHERE id = :id")
    suspend fun deleteTemplate(id: String)
}
