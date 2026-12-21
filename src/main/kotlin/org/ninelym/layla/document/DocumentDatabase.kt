package org.ninelym.layla.document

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
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Room database of the document feature: the document library (with extracted text and category)
 * and each document's annotations. Owned by the document feature only.
 */
@Database(entities = [DocumentEntity::class, AnnotationEntity::class], version = 1, exportSchema = false)
abstract class DocumentDatabase : RoomDatabase() {

    /** Access to stored documents and annotations. */
    abstract fun documentDao(): DocumentDao

    companion object {
        /** File name of the on-device database. */
        const val NAME = "documents.db"

        /** Opens (creating on first use) the app's document database in its private storage. */
        fun create(context: Context): DocumentDatabase =
            Room.databaseBuilder(context.applicationContext, DocumentDatabase::class.java, NAME).build()

        /** A database that lives only in memory, for tests. */
        fun inMemory(context: Context): DocumentDatabase =
            Room.inMemoryDatabaseBuilder(context.applicationContext, DocumentDatabase::class.java)
                .allowMainThreadQueries().build()
    }
}

/** A stored document (its annotations are [AnnotationEntity] rows). */
@Entity(tableName = "documents")
data class DocumentEntity(
    /** Document id. */
    @PrimaryKey val id: String,
    /** Path of the app's copy of the file. */
    val filePath: String,
    /** File name shown to the user. */
    val fileName: String,
    /** Size in bytes. */
    val fileSize: Long,
    /** MIME type. */
    val mimeType: String,
    /** Number of pages (PDF), or null for formats without pages. */
    val pageCount: Int?,
    /** When the document was added, epoch milliseconds. */
    val createdAt: Long,
    /** Last modification time of the file, epoch milliseconds. */
    val lastModified: Long,
    /** Extracted text, once extracted. */
    val extractedText: String?,
    /** Pages whose text was read by the vision model (no text layer), comma separated, 1-based. */
    val visionPages: String?,
    /** The model's categorization as JSON ([DocumentCategory]), once categorized. */
    val categoryJson: String?
)

/** A stored annotation. Rows are deleted with their document. */
@Entity(
    tableName = "annotations",
    foreignKeys = [ForeignKey(
        entity = DocumentEntity::class,
        parentColumns = ["id"],
        childColumns = ["documentId"],
        onDelete = ForeignKey.CASCADE
    )],
    indices = [Index("documentId")]
)
data class AnnotationEntity(
    /** Annotation id. */
    @PrimaryKey val id: String,
    /** Document the annotation belongs to. */
    val documentId: String,
    /** Page number (1-based; 1 for formats without pages). */
    val page: Int,
    /** Annotation text. */
    val text: String,
    /** [AnnotationType] name. */
    val type: String,
    /** Position on the page (fractions of the page size). */
    val x: Float,
    /** See [x]. */
    val y: Float,
    /** See [x]. */
    val width: Float,
    /** See [x]. */
    val height: Float,
    /** Creation time, epoch milliseconds. */
    val createdAt: Long
)

/** Queries and writes for [DocumentDatabase]. */
@Dao
abstract class DocumentDao {
    /** Every stored document, oldest first. */
    @Query("SELECT * FROM documents ORDER BY createdAt ASC")
    abstract suspend fun documents(): List<DocumentEntity>

    /** Every stored annotation, oldest first. */
    @Query("SELECT * FROM annotations ORDER BY createdAt ASC, rowid ASC")
    abstract suspend fun annotations(): List<AnnotationEntity>

    /** Inserts or updates a document. */
    @Upsert
    abstract suspend fun upsertDocument(document: DocumentEntity)

    /** Inserts or updates an annotation. */
    @Upsert
    abstract suspend fun upsertAnnotation(annotation: AnnotationEntity)

    /** Deletes one annotation. */
    @Query("DELETE FROM annotations WHERE id = :annotationId")
    abstract suspend fun deleteAnnotation(annotationId: String)

    /** Deletes the annotations of a document. */
    @Query("DELETE FROM annotations WHERE documentId = :documentId")
    abstract suspend fun deleteAnnotations(documentId: String)

    /** Deletes the document row. */
    @Query("DELETE FROM documents WHERE id = :documentId")
    abstract suspend fun deleteDocumentRow(documentId: String)

    /** Deletes a document and its annotations. */
    @Transaction
    open suspend fun deleteDocument(documentId: String) {
        deleteAnnotations(documentId)
        deleteDocumentRow(documentId)
    }
}

private val storeJson = Json { ignoreUnknownKeys = true }

internal fun Document.toEntity() = DocumentEntity(
    id = id,
    filePath = filePath,
    fileName = fileName,
    fileSize = fileSize,
    mimeType = mimeType,
    pageCount = pageCount,
    createdAt = createdAt,
    lastModified = lastModified,
    extractedText = extractedText,
    visionPages = visionPages.takeIf { it.isNotEmpty() }?.joinToString(","),
    categoryJson = category?.let { storeJson.encodeToString(it) }
)

internal fun DocumentEntity.toDocument(annotations: List<Annotation>) = Document(
    id = id,
    filePath = filePath,
    fileName = fileName,
    fileSize = fileSize,
    mimeType = mimeType,
    pageCount = pageCount,
    createdAt = createdAt,
    lastModified = lastModified,
    extractedText = extractedText,
    visionPages = visionPages?.split(",")?.mapNotNull { it.trim().toIntOrNull() }.orEmpty(),
    annotations = annotations,
    category = categoryJson?.let { runCatching { storeJson.decodeFromString<DocumentCategory>(it) }.getOrNull() }
)

internal fun Annotation.toEntity(documentId: String) = AnnotationEntity(
    id = id,
    documentId = documentId,
    page = page,
    text = text,
    type = type.name,
    x = position.x,
    y = position.y,
    width = position.width,
    height = position.height,
    createdAt = createdAt
)

internal fun AnnotationEntity.toAnnotation() = Annotation(
    id = id,
    page = page,
    text = text,
    type = runCatching { AnnotationType.valueOf(type) }.getOrDefault(AnnotationType.NOTE),
    position = AnnotationPosition(x, y, width, height),
    createdAt = createdAt
)
