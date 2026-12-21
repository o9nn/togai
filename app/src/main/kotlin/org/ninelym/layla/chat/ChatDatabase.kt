package org.ninelym.layla.chat

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.Transaction
import androidx.room.Upsert

/**
 * Room database holding the chat feature's conversations and messages. Owned by the chat feature
 * only; other features keep their own databases.
 */
@Database(entities = [ConversationEntity::class, MessageEntity::class], version = 1, exportSchema = false)
abstract class ChatDatabase : RoomDatabase() {

    /** Access to stored conversations and messages. */
    abstract fun chatDao(): ChatDao

    companion object {
        /** File name of the on-device database. */
        const val NAME = "chat.db"

        /** Opens (creating on first use) the app's chat database in its private storage. */
        fun create(context: Context): ChatDatabase =
            Room.databaseBuilder(context.applicationContext, ChatDatabase::class.java, NAME).build()

        /** A database that lives only in memory, for tests. */
        fun inMemory(context: Context): ChatDatabase =
            Room.inMemoryDatabaseBuilder(context.applicationContext, ChatDatabase::class.java).build()
    }
}

/** A stored conversation (its messages are stored as [MessageEntity] rows). */
@Entity(tableName = "conversations")
data class ConversationEntity(
    /** Conversation id. */
    @PrimaryKey val id: String,
    /** Title shown in the conversation list. */
    val title: String,
    /** Id of the character the conversation is held with (see [ChatCharacter]). */
    val characterId: String,
    /** Creation time, epoch milliseconds. */
    val createdAt: Long,
    /** Time of the last change, epoch milliseconds, or null if never changed. */
    val updatedAt: Long?
)

/** A stored message. Rows are deleted with their conversation. */
@Entity(
    tableName = "messages",
    foreignKeys = [ForeignKey(
        entity = ConversationEntity::class,
        parentColumns = ["id"],
        childColumns = ["conversationId"],
        onDelete = ForeignKey.CASCADE
    )],
    indices = [Index("conversationId")]
)
data class MessageEntity(
    /** Message id. */
    @PrimaryKey val id: String,
    /** Conversation the message belongs to. */
    val conversationId: String,
    /** [MessageRole] name. */
    val role: String,
    /** Message text. */
    val content: String,
    /** Creation time, epoch milliseconds. */
    val timestamp: Long,
    /** [MessageState] name. */
    val state: String,
    /** Why generation failed, for a message in the ERROR state. */
    val error: String?,
    /** How long the model took to produce the message. */
    val inferenceTimeMs: Long?
)

/** Queries and writes for [ChatDatabase]. */
@Dao
abstract class ChatDao {
    /** Every stored conversation. */
    @Query("SELECT * FROM conversations")
    abstract suspend fun conversations(): List<ConversationEntity>

    /** Every stored message, in the order they were added (rowid is kept by upserts). */
    @Query("SELECT * FROM messages ORDER BY timestamp ASC, rowid ASC")
    abstract suspend fun messages(): List<MessageEntity>

    /** Messages of one conversation, in order. */
    @Query("SELECT * FROM messages WHERE conversationId = :conversationId ORDER BY timestamp ASC, rowid ASC")
    abstract suspend fun messages(conversationId: String): List<MessageEntity>

    /** Inserts or updates a conversation without touching its messages. */
    @Upsert
    abstract suspend fun upsertConversation(conversation: ConversationEntity)

    /** Inserts or updates a message. */
    @Upsert
    abstract suspend fun upsertMessage(message: MessageEntity)

    /** Deletes one message. */
    @Query("DELETE FROM messages WHERE id = :messageId")
    abstract suspend fun deleteMessage(messageId: String)

    /** Deletes every message of a conversation. */
    @Query("DELETE FROM messages WHERE conversationId = :conversationId")
    abstract suspend fun deleteMessages(conversationId: String)

    /** Deletes the conversation row. */
    @Query("DELETE FROM conversations WHERE id = :conversationId")
    abstract suspend fun deleteConversationRow(conversationId: String)

    /** Deletes a conversation and all its messages. */
    @Transaction
    open suspend fun deleteConversation(conversationId: String) {
        deleteMessages(conversationId)
        deleteConversationRow(conversationId)
    }
}

internal fun Conversation.toEntity() = ConversationEntity(id, title, characterId, createdAt, updatedAt)

internal fun Message.toEntity() = MessageEntity(
    id = id,
    conversationId = conversationId,
    role = role.name,
    content = content,
    timestamp = timestamp,
    state = state.name,
    error = error,
    inferenceTimeMs = inferenceTimeMs
)

internal fun MessageEntity.toMessage() = Message(
    id = id,
    conversationId = conversationId,
    role = runCatching { MessageRole.valueOf(role) }.getOrDefault(MessageRole.USER),
    content = content,
    timestamp = timestamp,
    state = runCatching { MessageState.valueOf(state) }.getOrDefault(MessageState.ERROR),
    error = error,
    inferenceTimeMs = inferenceTimeMs
)
