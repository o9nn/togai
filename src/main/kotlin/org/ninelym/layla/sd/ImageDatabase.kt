package org.ninelym.layla.sd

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
 * Room database of the image-generation feature: the history of generated images and the settings
 * each was rendered with. Owned by the image feature only.
 */
@Database(entities = [GenerationRecordEntity::class], version = 1, exportSchema = false)
abstract class ImageDatabase : RoomDatabase() {

    /** Access to the generation history. */
    abstract fun historyDao(): ImageHistoryDao

    companion object {
        /** File name of the on-device database. */
        const val NAME = "images.db"

        /** Opens (creating on first use) the app's image database in its private storage. */
        fun create(context: Context): ImageDatabase =
            Room.databaseBuilder(context.applicationContext, ImageDatabase::class.java, NAME).build()

        /** A database that lives only in memory, for tests. */
        fun inMemory(context: Context): ImageDatabase =
            Room.inMemoryDatabaseBuilder(context.applicationContext, ImageDatabase::class.java)
                .allowMainThreadQueries().build()
    }
}

/** One generated image and the parameters it was requested with. */
@Entity(tableName = "generations")
data class GenerationRecordEntity(
    /** Generation id (also the image file's base name). */
    @PrimaryKey val id: String,
    /** The prompt the user entered. */
    val prompt: String,
    /** Absolute path of the PNG. */
    val imagePath: String,
    /** When the image was generated, epoch milliseconds. */
    val timestamp: Long,
    /** [org.ninelym.ai.ImageStyle] name. */
    val style: String,
    /** Served model id that rendered the image. */
    val model: String,
    /** Negative prompt sent, if any. */
    val negativePrompt: String?,
    /** Sampling steps sent. */
    val steps: Int,
    /** Guidance scale sent. */
    val guidanceScale: Float,
    /** Seed sent, or null if the server chose one. */
    val seed: Long?
)

/** Queries and writes for [ImageDatabase]. */
@Dao
interface ImageHistoryDao {
    /** The whole history, oldest first. */
    @Query("SELECT * FROM generations ORDER BY timestamp ASC")
    suspend fun all(): List<GenerationRecordEntity>

    /** Inserts or replaces one record. */
    @Upsert
    suspend fun upsert(record: GenerationRecordEntity)

    /** Deletes one record. */
    @Query("DELETE FROM generations WHERE id = :id")
    suspend fun delete(id: String)

    /** Deletes every record. */
    @Query("DELETE FROM generations")
    suspend fun clear()
}
