package org.ninelym.layla.document

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.text.PDFTextStripper
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import org.ninelym.llm.GenerationOptions
import org.ninelym.llm.LanguageModel
import org.ninelym.llm.LanguageModels
import org.ninelym.llm.OpenAICompatibleModel
import org.ninelym.llm.ask
import org.ninelym.llm.askJson
import java.io.File
import java.util.UUID
import java.util.zip.ZipFile

/**
 * Document Processing Service
 *
 * Reads PDF, plain-text and DOCX documents and lets the configured model summarize, answer
 * questions about, compare and categorize them.
 *
 * - PDF text comes from the document's text layer (PDFBox). Only pages without a text layer
 *   (scanned pages) are rendered and transcribed by the vision model; if such a page exists and no
 *   vision model is available, extraction fails and says which pages.
 * - The library (documents, extracted text, categories) and annotations are stored in [dao] when
 *   there is one and loaded at startup; without a DAO they live in memory only.
 * - [importDocument] copies a document the user picked (a `content://` URI) into [storageDir].
 */
class DocumentProcessingService(
    /** Android context: needed for PDFBox's font resources, PDF page rendering and [importDocument]. */
    private val context: Context? = null,
    /** Persistent library; null keeps documents in memory only. */
    private val dao: DocumentDao? = null,
    /** Where imported documents are copied. */
    private val storageDir: File = File(System.getProperty("java.io.tmpdir"), "togai-documents"),
    private val modelProvider: () -> Result<LanguageModel> = { LanguageModels.current() },
    /** Vision-capable endpoint used to read scanned PDF pages (pages without a text layer). */
    private val visionProvider: () -> Result<OpenAICompatibleModel> = { LanguageModels.currentVisionEndpoint() }
) {

    // State flows for reactive updates
    private val _documents = MutableStateFlow<List<Document>>(emptyList())

    /** The library, oldest first. */
    val documents: StateFlow<List<Document>> = _documents.asStateFlow()

    private val _activeDocument = MutableStateFlow<Document?>(null)

    /** The document opened last. */
    val activeDocument: StateFlow<Document?> = _activeDocument.asStateFlow()

    private val _processingStatus = MutableStateFlow<ProcessingStatus>(ProcessingStatus.IDLE)

    /** What the service is doing. */
    val processingStatus: StateFlow<ProcessingStatus> = _processingStatus.asStateFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val loaded = CompletableDeferred<Unit>()

    /** Why the stored library could not be loaded, or null. */
    @Volatile
    var loadError: Throwable? = null
        private set

    init {
        if (dao == null) loaded.complete(Unit) else scope.launch {
            try {
                val annotations = dao.annotations().groupBy({ it.documentId }, { it.toAnnotation() })
                val stored = dao.documents().map { it.toDocument(annotations[it.id].orEmpty()) }
                // Documents added before loading finished are kept
                _documents.value = stored + _documents.value.filter { d -> stored.none { it.id == d.id } }
            } catch (e: Exception) {
                loadError = e
            } finally {
                loaded.complete(Unit)
            }
        }
    }

    /** Suspends until the stored library has been loaded. */
    suspend fun awaitLoaded() = loaded.await()

    /**
     * Imports a document the user picked with the system file picker: copies it from [uri] (read
     * through the ContentResolver) into the app's storage and adds it to the library.
     */
    suspend fun importDocument(uri: Uri): Result<Document> = runCatching {
        val ctx = context ?: throw IllegalStateException("Importing a document needs an Android Context")
        val resolver = ctx.contentResolver
        val displayName = withContext(Dispatchers.IO) {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
        } ?: uri.lastPathSegment?.substringAfterLast('/') ?: "document"
        val mimeType = resolver.getType(uri)?.takeIf { it != "application/octet-stream" } ?: mimeTypeOf(displayName)
        val id = generateDocumentId()
        val extension = displayName.substringAfterLast('.', "").takeIf { it.isNotEmpty() } ?: extensionOf(mimeType)
        val target = File(storageDir, "$id.$extension")
        withContext(Dispatchers.IO) {
            storageDir.mkdirs()
            val input = resolver.openInputStream(uri) ?: throw IllegalArgumentException("Cannot open $uri")
            input.use { src -> target.outputStream().use { src.copyTo(it) } }
        }
        addDocument(id, target, displayName, mimeType).getOrThrow()
    }

    /**
     * Adds the document at [filePath] to the library (the file is used in place).
     */
    suspend fun loadDocument(filePath: String): Result<Document> {
        val file = File(filePath)
        if (!file.exists()) return Result.failure(Exception("File not found: $filePath"))
        return addDocument(generateDocumentId(), file, file.name, mimeTypeOf(file.name))
    }

    private suspend fun addDocument(id: String, file: File, displayName: String, mimeType: String): Result<Document> {
        return try {
            _processingStatus.value = ProcessingStatus.LOADING
            val document = Document(
                id = id,
                filePath = file.absolutePath,
                fileName = displayName,
                fileSize = file.length(),
                mimeType = mimeType,
                pageCount = if (mimeType == PDF) withContext(Dispatchers.IO) { openPdf(file).use { it.numberOfPages } } else null,
                createdAt = System.currentTimeMillis(),
                lastModified = file.lastModified()
            )
            _documents.value = _documents.value + document
            _activeDocument.value = document
            dao?.upsertDocument(document.toEntity())
            _processingStatus.value = ProcessingStatus.IDLE
            Result.success(document)
        } catch (e: Exception) {
            _processingStatus.value = ProcessingStatus.ERROR
            Result.failure(e)
        }
    }

    /** Makes [documentId] the [activeDocument]. */
    fun openDocument(documentId: String): Document? =
        getDocument(documentId)?.also { _activeDocument.value = it }

    /**
     * Extracts the text of a document (PDF text layer, vision model for scanned pages; plain
     * text; DOCX) and stores it with the document.
     */
    suspend fun extractText(documentId: String): Result<String> {
        return try {
            _processingStatus.value = ProcessingStatus.EXTRACTING

            val document = _documents.value.find { it.id == documentId }
                ?: return Result.failure(Exception("Document not found: $documentId"))

            var visionPages = emptyList<Int>()
            val extractedText = when (document.mimeType) {
                PDF -> extractTextFromPdf(File(document.filePath)).also { visionPages = it.visionPages }.text
                "text/plain", "text/markdown" -> withContext(Dispatchers.IO) { File(document.filePath).readText() }
                "application/msword",
                DOCX -> withContext(Dispatchers.IO) { extractTextFromWord(document.filePath) }
                else -> {
                    _processingStatus.value = ProcessingStatus.ERROR
                    return Result.failure(Exception("Unsupported document type: ${document.mimeType}"))
                }
            }

            updateDocument(documentId) { it.copy(extractedText = extractedText, visionPages = visionPages) }

            _processingStatus.value = ProcessingStatus.IDLE
            Result.success(extractedText)
        } catch (e: Exception) {
            _processingStatus.value = ProcessingStatus.ERROR
            Result.failure(e)
        }
    }

    /**
     * Summarize a document using AI
     */
    suspend fun summarizeDocument(
        documentId: String,
        maxLength: Int = 500,
        useAI: Boolean = true
    ): Result<DocumentSummary> {
        return try {
            _processingStatus.value = ProcessingStatus.SUMMARIZING

            val document = _documents.value.find { it.id == documentId }
                ?: return Result.failure(Exception("Document not found: $documentId"))

            // Extract text if not already extracted
            val text = document.extractedText ?: extractText(documentId).getOrThrow()

            val summary = if (useAI) {
                generateAISummary(text, maxLength)
            } else {
                generateExtractiveSummary(text, maxLength)
            }

            val documentSummary = DocumentSummary(
                documentId = documentId,
                summary = summary,
                keyPoints = if (useAI) extractKeyPoints(text) else extractiveKeyPoints(text),
                wordCount = text.split("\\s+".toRegex()).size,
                generatedAt = System.currentTimeMillis()
            )

            _processingStatus.value = ProcessingStatus.IDLE
            Result.success(documentSummary)
        } catch (e: Exception) {
            _processingStatus.value = ProcessingStatus.ERROR
            Result.failure(e)
        }
    }

    /**
     * Ask questions about a document using AI
     */
    suspend fun askQuestion(
        documentId: String,
        question: String,
        contextWindow: Int = 2000
    ): Result<DocumentAnswer> {
        return try {
            _processingStatus.value = ProcessingStatus.QUERYING

            val document = _documents.value.find { it.id == documentId }
                ?: return Result.failure(Exception("Document not found: $documentId"))

            // Extract text if not already extracted
            val text = document.extractedText ?: extractText(documentId).getOrThrow()

            // Passages sharing the most terms with the question
            val relevantContext = findRelevantContext(text, question, contextWindow)

            // Generate answer using AI
            val answer = generateAnswer(question, relevantContext)

            val documentAnswer = DocumentAnswer(
                documentId = documentId,
                question = question,
                answer = answer,
                confidence = null,
                relevantPassages = listOf(relevantContext),
                timestamp = System.currentTimeMillis()
            )

            _processingStatus.value = ProcessingStatus.IDLE
            Result.success(documentAnswer)
        } catch (e: Exception) {
            _processingStatus.value = ProcessingStatus.ERROR
            Result.failure(e)
        }
    }

    /**
     * Analyze multiple documents together
     */
    suspend fun analyzeMultipleDocuments(
        documentIds: List<String>,
        analysisType: AnalysisType = AnalysisType.COMPARISON
    ): Result<MultiDocumentAnalysis> {
        return try {
            _processingStatus.value = ProcessingStatus.ANALYZING

            val documents = documentIds.mapNotNull { id ->
                _documents.value.find { it.id == id }
            }

            if (documents.size != documentIds.size) {
                return Result.failure(Exception("Some documents not found"))
            }

            // Extract text from all documents
            val documentTexts = documents.map { doc ->
                doc.extractedText ?: extractText(doc.id).getOrThrow()
            }

            val analysis = when (analysisType) {
                AnalysisType.COMPARISON -> compareDocuments(documents, documentTexts)
                AnalysisType.SYNTHESIS -> synthesizeDocuments(documents, documentTexts)
                AnalysisType.COMMONALITY -> findCommonalities(documents, documentTexts)
            }

            _processingStatus.value = ProcessingStatus.IDLE
            Result.success(analysis)
        } catch (e: Exception) {
            _processingStatus.value = ProcessingStatus.ERROR
            Result.failure(e)
        }
    }

    /**
     * Automatically categorize a document
     */
    suspend fun categorizeDocument(documentId: String): Result<DocumentCategory> {
        return try {
            _processingStatus.value = ProcessingStatus.CATEGORIZING

            val document = _documents.value.find { it.id == documentId }
                ?: return Result.failure(Exception("Document not found: $documentId"))

            // Extract text if not already extracted
            val text = document.extractedText ?: extractText(documentId).getOrThrow()

            // The model reads the content and categorizes it
            val documentCategory = classifyDocument(documentId, text, document.fileName)

            // Update document with category
            updateDocument(documentId) { it.copy(category = documentCategory) }

            _processingStatus.value = ProcessingStatus.IDLE
            Result.success(documentCategory)
        } catch (e: Exception) {
            _processingStatus.value = ProcessingStatus.ERROR
            Result.failure(e)
        }
    }

    /**
     * Adds an annotation to a document (stored with it).
     */
    suspend fun addAnnotation(
        documentId: String,
        annotation: Annotation
    ): Result<Unit> {
        return try {
            val document = _documents.value.find { it.id == documentId }
                ?: return Result.failure(Exception("Document not found: $documentId"))
            dao?.upsertAnnotation(annotation.toEntity(documentId))
            updateDocument(documentId, persist = false) { it.copy(annotations = document.annotations + annotation) }
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /** Removes an annotation. */
    suspend fun removeAnnotation(documentId: String, annotationId: String): Result<Unit> = runCatching {
        dao?.deleteAnnotation(annotationId)
        updateDocument(documentId, persist = false) { doc -> doc.copy(annotations = doc.annotations.filterNot { it.id == annotationId }) }
    }

    /**
     * Get all annotations for a document
     */
    fun getAnnotations(documentId: String): List<Annotation> {
        return _documents.value.find { it.id == documentId }?.annotations ?: emptyList()
    }

    /**
     * Removes a document and its annotations from the library; a copy made by [importDocument] is
     * deleted too.
     */
    suspend fun deleteDocument(documentId: String): Result<Unit> {
        return try {
            val document = getDocument(documentId)
            dao?.deleteDocument(documentId)
            _documents.value = _documents.value.filter { it.id != documentId }
            if (_activeDocument.value?.id == documentId) {
                _activeDocument.value = null
            }
            document?.let { File(it.filePath) }?.takeIf { it.parentFile?.canonicalPath == storageDir.canonicalPath }?.delete()
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * Get document by ID
     */
    fun getDocument(documentId: String): Document? {
        return _documents.value.find { it.id == documentId }
    }

    // Private helper methods

    private fun generateDocumentId(): String = "doc_${UUID.randomUUID()}"

    private fun openPdf(file: File): PDDocument {
        context?.let { PDFBoxResourceLoader.init(it.applicationContext) }
        return PDDocument.load(file)
    }

    /** Text of a PDF, and the pages (1-based) whose text was read by the vision model. */
    internal class PdfText(val text: String, val visionPages: List<Int>)

    /**
     * Reads each page's text layer with PDFBox. Pages without any text (scanned pages) are rendered
     * and transcribed by the vision model.
     */
    internal suspend fun extractTextFromPdf(file: File): PdfText {
        val pages: List<String> = withContext(Dispatchers.IO) {
            openPdf(file).use { pdf ->
                val stripper = PDFTextStripper()
                (1..pdf.numberOfPages).map { page ->
                    stripper.startPage = page
                    stripper.endPage = page
                    stripper.getText(pdf).trim()
                }
            }
        }
        val scanned = pages.withIndex().filter { it.value.isBlank() }.map { it.index }
        val transcribed = if (scanned.isEmpty()) emptyMap() else {
            val vision = visionProvider().getOrElse {
                throw IllegalStateException(
                    "Page(s) ${scanned.joinToString { (it + 1).toString() }} of ${file.name} have no text layer and " +
                        "need a vision model to be read: ${it.message}", it
                )
            }
            transcribeScannedPages(file, scanned, vision)
        }
        val text = pages.mapIndexed { index, pageText -> transcribed[index] ?: pageText }
            .filter { it.isNotBlank() }
            .joinToString("\n\n")
        return PdfText(text, scanned.map { it + 1 })
    }

    /** Renders the pages at [indices] (0-based) and has the vision model transcribe them. */
    private suspend fun transcribeScannedPages(file: File, indices: List<Int>, vision: OpenAICompatibleModel): Map<Int, String> {
        val images = withContext(Dispatchers.IO) {
            val descriptor = android.os.ParcelFileDescriptor.open(file, android.os.ParcelFileDescriptor.MODE_READ_ONLY)
            android.graphics.pdf.PdfRenderer(descriptor).use { renderer ->
                indices.associateWith { index ->
                    renderer.openPage(index).use { page ->
                        val bitmap = android.graphics.Bitmap.createBitmap(page.width * 2, page.height * 2, android.graphics.Bitmap.Config.ARGB_8888)
                        bitmap.eraseColor(android.graphics.Color.WHITE)
                        page.render(bitmap, null, null, android.graphics.pdf.PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                        java.io.ByteArrayOutputStream().also { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
                            .also { bitmap.recycle() }
                    }
                }
            }
        }
        return images.mapValues { (_, png) ->
            vision.describeImage(png, "Transcribe all text on this page exactly, preserving reading order. Output only the text.",
                options = GenerationOptions(temperature = 0f, maxTokens = 2048)).getOrThrow()
        }
    }

    /**
     * DOCX is a zip of WordprocessingML; paragraphs are `<w:p>` and text runs are `<w:t>`.
     */
    private fun extractTextFromWord(filePath: String): String {
        if (filePath.endsWith(".doc", ignoreCase = true)) {
            throw UnsupportedOperationException("Legacy binary .doc files aren't supported; save the document as .docx")
        }
        ZipFile(filePath).use { zip ->
            val entry = zip.getEntry("word/document.xml") ?: throw IllegalArgumentException("Not a DOCX file: $filePath")
            val xml = zip.getInputStream(entry).bufferedReader().readText()
            return xml.split("</w:p>").map { paragraph ->
                Regex("<w:t[^>]*>([^<]*)</w:t>").findAll(paragraph).joinToString("") { it.groupValues[1] }
            }.filter { it.isNotBlank() }.joinToString("\n")
                .replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&apos;", "'")
        }
    }

    /** Keeps prompts within a small model's context window. */
    private fun excerpt(text: String, limit: Int = 12_000) = if (text.length <= limit) text else text.take(limit) + "\n[...truncated]"
    
    private suspend fun generateAISummary(text: String, maxLength: Int): String =
        modelProvider().getOrThrow().ask(
            "Summarize the document in at most $maxLength characters. Output only the summary.",
            excerpt(text)
        ).getOrThrow()
    
    private fun generateExtractiveSummary(text: String, maxLength: Int): String {
        // Simple extractive summary: take first sentences up to maxLength
        val sentences = text.split(". ")
        var summary = ""
        for (sentence in sentences) {
            if (summary.length + sentence.length > maxLength) break
            summary += "$sentence. "
        }
        return summary.trim()
    }
    
    private suspend fun extractKeyPoints(text: String): List<String> =
        modelProvider().getOrThrow().ask(
            "List the 3-7 key points of the document, one per line, without numbering or bullets.",
            excerpt(text)
        ).getOrThrow().lines().map { it.trim().trimStart('-', '*', '•', ' ') }.filter { it.isNotBlank() }
    
    private fun extractiveKeyPoints(text: String): List<String> = text.split(". ").take(5).map { it.trim() }
    
    /**
     * Picks the passages that share the most terms with the question, up to [contextWindow] chars.
     */
    private fun findRelevantContext(text: String, question: String, contextWindow: Int): String {
        val terms = question.lowercase().split(Regex("\\W+")).filter { it.length > 2 }.toSet()
        val passages = text.split(Regex("\\n\\s*\\n|(?<=[.!?])\\s+")).filter { it.isNotBlank() }
        val ranked = passages.withIndex().sortedByDescending { (_, p) ->
            val words = p.lowercase().split(Regex("\\W+")).toSet()
            terms.count { it in words }
        }
        val chosen = mutableListOf<IndexedValue<String>>()
        var size = 0
        for (p in ranked) {
            if (size + p.value.length > contextWindow) break
            chosen += p
            size += p.value.length + 1
        }
        return chosen.sortedBy { it.index }.joinToString("\n") { it.value }.ifBlank { text.take(contextWindow) }
    }
    
    private suspend fun generateAnswer(question: String, context: String): String =
        modelProvider().getOrThrow().ask(
            "Answer the question using only the document excerpts. If they don't contain the answer, say so.",
            "Document excerpts:\n$context\n\nQuestion: $question"
        ).getOrThrow()
    
    private suspend fun analyzeWithModel(
        documents: List<Document>,
        texts: List<String>,
        type: AnalysisType,
        instruction: String
    ): MultiDocumentAnalysis {
        val perDocument = 12_000 / documents.size.coerceAtLeast(1)
        val corpus = documents.zip(texts).joinToString("\n\n") { (doc, text) ->
            "=== ${doc.fileName} ===\n${excerpt(text, perDocument)}"
        }
        val json = modelProvider().getOrThrow().askJson(
            "$instruction Respond as JSON: {\"findings\": string, \"insights\": [string]}.",
            corpus
        ).getOrThrow().jsonObject
        // Small models put the requested fields in varying shapes (a string, a list, a nested object);
        // read the model's own text out of whichever shape it used.
        val findings = json["findings"]?.textLines().orEmpty().joinToString("\n")
        val insights = json["insights"]?.textLines()
            ?: (json["findings"] as? JsonObject)?.get("insights")?.textLines()
            ?: emptyList()
        return MultiDocumentAnalysis(
            documentIds = documents.map { it.id },
            analysisType = type,
            findings = findings.ifBlank { throw IllegalStateException("Model analysis had no findings") },
            insights = insights,
            timestamp = System.currentTimeMillis()
        )
    }
    
    private suspend fun compareDocuments(documents: List<Document>, texts: List<String>) =
        analyzeWithModel(documents, texts, AnalysisType.COMPARISON, "Compare these documents: key differences and similarities.")
    
    private suspend fun synthesizeDocuments(documents: List<Document>, texts: List<String>) =
        analyzeWithModel(documents, texts, AnalysisType.SYNTHESIS, "Synthesize these documents into one unified perspective.")
    
    private suspend fun findCommonalities(documents: List<Document>, texts: List<String>) =
        analyzeWithModel(documents, texts, AnalysisType.COMMONALITY, "Identify the themes, patterns and concepts these documents share.")
    
    private suspend fun classifyDocument(documentId: String, text: String, fileName: String): DocumentCategory {
        val json = modelProvider().getOrThrow().askJson(
            "Categorize the document. Respond as JSON: {\"category\": string, \"subcategories\": [string], \"tags\": [string]}. " +
                "Use a broad category such as Technical, Business, Legal, Academic, Personal or General.",
            "File name: $fileName\n\n${excerpt(text, 6000)}"
        ).getOrThrow().jsonObject
        return DocumentCategory(
            documentId = documentId,
            primaryCategory = json["category"]?.textLines()?.firstOrNull()
                ?: throw IllegalStateException("Model did not return a category"),
            subcategories = json.stringList("subcategories"),
            tags = json.stringList("tags"),
            confidence = null
        )
    }
    
    private fun Map<String, JsonElement>.stringList(key: String): List<String> =
        this[key]?.textLines() ?: emptyList()

    /** The text the model wrote inside [this], flattened to lines whatever JSON shape it chose. */
    private fun JsonElement.textLines(): List<String> = when (this) {
        is JsonNull -> emptyList()
        is JsonPrimitive -> listOfNotNull(contentOrNull?.trim()?.takeIf { it.isNotEmpty() })
        is JsonArray -> flatMap { it.textLines() }
        is JsonObject ->
            if (values.all { it is JsonPrimitive }) {
                listOfNotNull(values.flatMap { it.textLines() }.joinToString(": ").takeIf { it.isNotEmpty() })
            } else {
                values.flatMap { it.textLines() }
            }
    }
    
    private suspend fun updateDocument(documentId: String, persist: Boolean = true, transform: (Document) -> Document) {
        _documents.value = _documents.value.map { doc ->
            if (doc.id == documentId) transform(doc) else doc
        }
        val updated = _documents.value.find { it.id == documentId }
        if (_activeDocument.value?.id == documentId) {
            _activeDocument.value = updated
        }
        if (persist && updated != null) dao?.upsertDocument(updated.toEntity())
    }

    /** Stops the background loading of the library. */
    fun shutdown() {
        scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
    }

    companion object {
        /** MIME type of PDF documents. */
        const val PDF = "application/pdf"

        /** MIME type of Word (DOCX) documents. */
        const val DOCX = "application/vnd.openxmlformats-officedocument.wordprocessingml.document"

        /** MIME types the document picker offers. */
        val SUPPORTED_MIME_TYPES = arrayOf(PDF, "text/plain", "text/markdown", DOCX)

        /** MIME type for a file name, by extension. */
        fun mimeTypeOf(fileName: String): String = when (fileName.substringAfterLast('.', "").lowercase()) {
            "pdf" -> PDF
            "txt", "text", "log", "csv" -> "text/plain"
            "md", "markdown" -> "text/markdown"
            "doc" -> "application/msword"
            "docx" -> DOCX
            else -> "application/octet-stream"
        }

        private fun extensionOf(mimeType: String): String = when (mimeType) {
            PDF -> "pdf"
            "text/markdown" -> "md"
            DOCX -> "docx"
            "application/msword" -> "doc"
            else -> "txt"
        }
    }
}

// Data classes

/** A document in the library. */
data class Document(
    /** Document id. */
    val id: String,
    /** Path of the file the text is read from. */
    val filePath: String,
    /** Name shown to the user. */
    val fileName: String,
    /** Size in bytes. */
    val fileSize: Long,
    /** MIME type. */
    val mimeType: String,
    /** Number of pages of a PDF; null for formats without pages (text, DOCX). */
    val pageCount: Int?,
    /** When it was added, epoch milliseconds. */
    val createdAt: Long,
    /** Last modification time of the file, epoch milliseconds. */
    val lastModified: Long,
    /** Extracted text, once extracted. */
    val extractedText: String? = null,
    /** PDF pages (1-based) without a text layer, whose text the vision model transcribed. */
    val visionPages: List<Int> = emptyList(),
    /** Annotations, oldest first. */
    val annotations: List<Annotation> = emptyList(),
    /** The model's categorization, once categorized. */
    val category: DocumentCategory? = null
)

/** A note, highlight or bookmark on a document page. */
data class Annotation(
    val id: String = "ann_${UUID.randomUUID()}",
    val page: Int,
    val text: String,
    val type: AnnotationType,
    val position: AnnotationPosition,
    val createdAt: Long = System.currentTimeMillis()
)

data class AnnotationPosition(
    val x: Float,
    val y: Float,
    val width: Float,
    val height: Float
)

enum class AnnotationType {
    HIGHLIGHT,
    NOTE,
    BOOKMARK,
    UNDERLINE,
    STRIKETHROUGH
}

data class DocumentSummary(
    val documentId: String,
    val summary: String,
    val keyPoints: List<String>,
    val wordCount: Int,
    val generatedAt: Long
)

data class DocumentAnswer(
    val documentId: String,
    val question: String,
    val answer: String,
    /** Null: the model doesn't report a calibrated confidence. */
    val confidence: Float?,
    val relevantPassages: List<String>,
    val timestamp: Long
)

data class MultiDocumentAnalysis(
    val documentIds: List<String>,
    val analysisType: AnalysisType,
    val findings: String,
    val insights: List<String>,
    val timestamp: Long
)

/** The model's categorization of a document. */
@Serializable
data class DocumentCategory(
    val documentId: String,
    val primaryCategory: String,
    val subcategories: List<String>,
    val tags: List<String>,
    val confidence: Float?
)

enum class AnalysisType {
    COMPARISON,
    SYNTHESIS,
    COMMONALITY
}

enum class ProcessingStatus {
    IDLE,
    LOADING,
    EXTRACTING,
    SUMMARIZING,
    QUERYING,
    ANALYZING,
    CATEGORIZING,
    ERROR
}
