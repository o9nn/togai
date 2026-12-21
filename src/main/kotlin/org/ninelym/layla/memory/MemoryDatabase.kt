package org.ninelym.layla.memory

import android.content.Context
import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.TypeConverter
import androidx.room.TypeConverters
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * One saved memory as stored in [MemoryDatabase].
 *
 * [embedding] holds the vector computed by [embeddingModel] (little-endian float32, see
 * [EmbeddingCodec]); both are null while the memory has not been embedded (no embedding endpoint
 * was reachable when it was saved or last edited).
 */
@Entity(tableName = "memories")
data class MemoryEntity(
    /** Stable unique id (UUID). */
    @PrimaryKey val id: String,
    /** The remembered text. */
    val content: String,
    /** Package name of the app the text came from, when known. */
    @ColumnInfo(name = "source_package") val sourcePackage: String?,
    /** User-visible name of the source (the app's label, or a caller-supplied description). */
    @ColumnInfo(name = "source_label") val sourceLabel: String?,
    /** Free-form tags. */
    val tags: List<String>,
    /** Creation time, epoch milliseconds. */
    @ColumnInfo(name = "created_at") val createdAt: Long,
    /** Time of the last edit (equal to [createdAt] until edited), epoch milliseconds. */
    @ColumnInfo(name = "updated_at") val updatedAt: Long,
    /** Last time the memory was retrieved into a chat prompt, epoch milliseconds. */
    @ColumnInfo(name = "last_accessed_at") val lastAccessedAt: Long?,
    /** How many times the memory was retrieved into a chat prompt. */
    @ColumnInfo(name = "access_count") val accessCount: Int,
    /** Encoded embedding vector, or null when not embedded. */
    val embedding: ByteArray?,
    /** Id of the model that produced [embedding], or null when not embedded. */
    @ColumnInfo(name = "embedding_model") val embeddingModel: String?
) {
    override fun equals(other: Any?): Boolean =
        other is MemoryEntity && other.id == id && other.content == content && other.sourcePackage == sourcePackage &&
            other.sourceLabel == sourceLabel && other.tags == tags && other.createdAt == createdAt &&
            other.updatedAt == updatedAt && other.lastAccessedAt == lastAccessedAt && other.accessCount == accessCount &&
            other.embeddingModel == embeddingModel && (other.embedding contentEquals embedding)

    override fun hashCode(): Int = id.hashCode() * 31 + updatedAt.hashCode()
}

/** Room access to the `memories` table. */
@Dao
interface MemoryDao {
    /** All memories, newest first, re-emitted whenever the table changes. */
    @Query("SELECT * FROM memories ORDER BY created_at DESC")
    fun observeAll(): Flow<List<MemoryEntity>>

    /** All memories, newest first. */
    @Query("SELECT * FROM memories ORDER BY created_at DESC")
    suspend fun getAll(): List<MemoryEntity>

    /** The memory with [id], or null. */
    @Query("SELECT * FROM memories WHERE id = :id")
    suspend fun get(id: String): MemoryEntity?

    /** Insert or replace a memory. */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(memory: MemoryEntity)

    /** Delete the memory with [id]; returns the number of rows removed. */
    @Query("DELETE FROM memories WHERE id = :id")
    suspend fun delete(id: String): Int

    /** Delete every memory. */
    @Query("DELETE FROM memories")
    suspend fun deleteAll()

    /** Store (or clear, with nulls) the embedding of memory [id]. */
    @Query("UPDATE memories SET embedding = :embedding, embedding_model = :model WHERE id = :id")
    suspend fun setEmbedding(id: String, embedding: ByteArray?, model: String?)

    /** Record that the memories [ids] were retrieved at [now]. */
    @Query("UPDATE memories SET access_count = access_count + 1, last_accessed_at = :now WHERE id IN (:ids)")
    suspend fun markAccessed(ids: List<String>, now: Long)
}

/** Room type converters for [MemoryEntity]. */
class MemoryConverters {
    private val tagsSerializer = ListSerializer(String.serializer())

    /** Tags to their JSON array form. */
    @TypeConverter
    fun tagsToJson(tags: List<String>): String = Json.encodeToString(tagsSerializer, tags)

    /** JSON array back to tags. */
    @TypeConverter
    fun jsonToTags(json: String): List<String> = Json.decodeFromString(tagsSerializer, json)
}

/** Encodes embedding vectors as little-endian float32 blobs for storage. */
object EmbeddingCodec {
    /** [vector] as a byte blob. */
    fun encode(vector: FloatArray): ByteArray {
        val buffer = ByteBuffer.allocate(vector.size * 4).order(ByteOrder.LITTLE_ENDIAN)
        vector.forEach { buffer.putFloat(it) }
        return buffer.array()
    }

    /** The vector stored in [bytes]. */
    fun decode(bytes: ByteArray): FloatArray {
        require(bytes.size % 4 == 0) { "Embedding blob length ${bytes.size} is not a multiple of 4" }
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        return FloatArray(bytes.size / 4) { buffer.getFloat() }
    }
}

/** The memory feature's own Room database (file [NAME] in the app's database directory). */
@Database(entities = [MemoryEntity::class], version = 1, exportSchema = false)
@TypeConverters(MemoryConverters::class)
abstract class MemoryDatabase : RoomDatabase() {
    /** DAO for the memories table. */
    abstract fun memoryDao(): MemoryDao

    companion object {
        /** Database file name. */
        const val NAME = "layla_memories.db"

        /** Opens (creating if needed) the on-disk memory database. */
        fun create(context: Context): MemoryDatabase =
            Room.databaseBuilder(context.applicationContext, MemoryDatabase::class.java, NAME).build()
    }
}
