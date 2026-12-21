package org.ninelym.layla.character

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
 * Room database of the character feature: each character's traits, emotional state and relationship
 * with the user. Owned by the character feature only.
 */
@Database(entities = [CharacterStateEntity::class], version = 1, exportSchema = false)
abstract class CharacterDatabase : RoomDatabase() {

    /** Access to stored character states. */
    abstract fun stateDao(): CharacterStateDao

    companion object {
        /** File name of the on-device database. */
        const val NAME = "characters.db"

        /** Opens (creating on first use) the app's character database in its private storage. */
        fun create(context: Context): CharacterDatabase =
            Room.databaseBuilder(context.applicationContext, CharacterDatabase::class.java, NAME).build()

        /** A database that lives only in memory, for tests. */
        fun inMemory(context: Context): CharacterDatabase =
            Room.inMemoryDatabaseBuilder(context.applicationContext, CharacterDatabase::class.java)
                .allowMainThreadQueries().build()
    }
}

/** The stored state of one character. */
@Entity(tableName = "character_state")
data class CharacterStateEntity(
    /** Character id. */
    @PrimaryKey val characterId: String,
    /** [org.ninelym.togai.character.PersonalityEngine.Snapshot] as JSON. */
    val snapshotJson: String,
    /** Last change, epoch milliseconds. */
    val updatedAt: Long
)

/** Queries and writes for [CharacterDatabase]. */
@Dao
interface CharacterStateDao {
    /** Every stored character state. */
    @Query("SELECT * FROM character_state")
    suspend fun all(): List<CharacterStateEntity>

    /** Inserts or replaces a character's state. */
    @Upsert
    suspend fun upsert(state: CharacterStateEntity)
}
