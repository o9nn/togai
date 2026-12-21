package org.ninelym.layla.sharing

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.util.UUID
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Sharing Service
 *
 * Shares text, images and files through Android's share sheet or a specific app, exports
 * conversations and data (JSON, CSV, text, Markdown, HTML and PDF), and uploads files to the
 * signed-in user's Firebase Storage.
 *
 * - JSON is written with kotlinx.serialization; HTML and CSV output is escaped.
 * - PDF is written with PDFBox in the device's system fonts ([PdfWriter]).
 * - Cloud upload needs a real Firebase project (`app/google-services.json`) and a signed-in
 *   Firebase user; until both exist it fails and says which is missing.
 * - The share history and templates are stored in [dao] when there is one.
 */
class SharingService(
    /** Needed to launch Android share intents; without it, sharing fails rather than pretending. */
    private val context: android.content.Context? = null,
    /** Looks up real conversations for export. */
    private val conversations: ((String) -> org.ninelym.layla.chat.Conversation?)? = null,
    private val exportDir: File = File(System.getProperty("java.io.tmpdir"), "exports"),
    /** Persistent history and templates; null keeps them in memory only. */
    private val dao: SharingDao? = null,
    /** Uploads a file for [shareToCloud]; defaults to Firebase Storage under the signed-in user. */
    private val cloudUploader: CloudUploader = FirebaseStorageUploader(context)
) {

    // State flows for reactive updates
    private val _sharingState = MutableStateFlow<SharingState>(SharingState.IDLE)

    /** What the service is doing. */
    val sharingState: StateFlow<SharingState> = _sharingState.asStateFlow()

    private val _shareHistory = MutableStateFlow<List<ShareRecord>>(emptyList())

    /** Shares made, newest first. */
    val shareHistory: StateFlow<List<ShareRecord>> = _shareHistory.asStateFlow()

    private val _templates = MutableStateFlow<List<ShareTemplate>>(emptyList())

    /** The user's share templates, oldest first. */
    val templates: StateFlow<List<ShareTemplate>> = _templates.asStateFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val loaded = CompletableDeferred<Unit>()
    private val json = Json { prettyPrint = true; encodeDefaults = true }

    /** Database writes, applied in submission order by one consumer (drained on [shutdown]). */
    private val writes = Channel<suspend SharingDao.() -> Unit>(Channel.UNLIMITED)

    init {
        if (dao == null) loaded.complete(Unit) else scope.launch {
            try {
                val history = dao.history().map { it.toRecord() }
                val templates = dao.templates().map { it.toTemplate() }
                _shareHistory.update { current -> current + history.filter { h -> current.none { it.id == h.id } } }
                _templates.update { current -> templates.filter { t -> current.none { it.id == t.id } } + current }
            } catch (e: Exception) {
                android.util.Log.e("SharingService", "Stored share history could not be loaded", e)
            } finally {
                loaded.complete(Unit)
            }
            for (write in writes) {
                try { dao.write() } catch (e: Exception) {
                    android.util.Log.e("SharingService", "Failed to store a sharing change", e)
                }
            }
        }
    }

    /** Suspends until the stored history and templates have been loaded. */
    suspend fun awaitLoaded() = loaded.await()

    /** Suspends until every change made so far has been written to the database. */
    suspend fun flush() {
        if (dao == null) return
        val done = CompletableDeferred<Unit>()
        if (writes.trySend { done.complete(Unit) }.isSuccess) done.await()
    }

    private fun persist(write: suspend SharingDao.() -> Unit) {
        if (dao != null) writes.trySend(write)
    }

    /**
     * Share text content
     */
    suspend fun shareText(
        text: String,
        title: String? = null,
        format: ShareFormat = ShareFormat.PLAIN_TEXT
    ): Result<ShareResult> = share(ShareData(content = formatContent(text, format), type = ShareType.TEXT, format = format, title = title))

    /**
     * Share an image file
     */
    suspend fun shareImage(
        imagePath: String,
        caption: String? = null,
        format: ShareFormat = ShareFormat.IMAGE
    ): Result<ShareResult> {
        if (!File(imagePath).exists()) return Result.failure(Exception("Image file not found: $imagePath"))
        return share(ShareData(content = imagePath, type = ShareType.IMAGE, format = format, title = caption, mimeType = "image/png"))
    }

    /**
     * Shares a file (for example an export) through the share sheet, as [mimeType].
     */
    suspend fun shareFile(file: File, mimeType: String, title: String? = null): Result<ShareResult> {
        if (!file.exists()) return Result.failure(Exception("File not found: ${file.path}"))
        return share(ShareData(content = file.absolutePath, type = ShareType.FILE, format = ShareFormat.MIXED, title = title, mimeType = mimeType))
    }

    /**
     * Exports a conversation in [format] and opens the share sheet with the exported file. This is
     * the chat screen's "share conversation" action.
     */
    suspend fun shareConversation(conversationId: String, format: ExportFormat = ExportFormat.PDF): Result<ShareResult> {
        val file = exportConversation(conversationId, format).getOrElse { return Result.failure(it) }
        val title = conversations?.invoke(conversationId)?.title
        return if (format == ExportFormat.TXT || format == ExportFormat.MARKDOWN) {
            // Plain text goes in the message itself, so any app can receive it
            share(ShareData(content = file.readText(), type = ShareType.TEXT, format = ShareFormat.PLAIN_TEXT, title = title))
        } else {
            shareFile(file, format.mimeType, title)
        }
    }

    /**
     * Share multiple items (text and/or images)
     */
    suspend fun shareMultiple(
        items: List<ShareItem>,
        title: String? = null
    ): Result<ShareResult> = share(
        ShareData(content = items.joinToString("\n") { it.content }, type = ShareType.MULTIPLE, format = ShareFormat.MIXED, title = title),
        items = items
    )

    private suspend fun share(shareData: ShareData, items: List<ShareItem> = emptyList()): Result<ShareResult> {
        return try {
            _sharingState.value = SharingState.PREPARING
            val result = executeShare(shareData, items)
            recordShare(shareData, result)
            _sharingState.value = SharingState.IDLE
            Result.success(result)
        } catch (e: Exception) {
            _sharingState.value = SharingState.ERROR
            Result.failure(e)
        }
    }

    /**
     * Export conversation to file
     */
    suspend fun exportConversation(
        conversationId: String,
        format: ExportFormat = ExportFormat.JSON,
        includeMetadata: Boolean = true
    ): Result<File> {
        return try {
            _sharingState.value = SharingState.EXPORTING

            val lookup = conversations ?: throw IllegalStateException("No conversation source configured")
            val conversation = lookup(conversationId) ?: throw IllegalArgumentException("Conversation not found: $conversationId")
            val exportFile = newExportFile(safeName(conversation.title.ifBlank { conversationId }), format)
            withContext(Dispatchers.IO) {
                if (format == ExportFormat.PDF) {
                    PdfWriter.write(
                        exportFile,
                        conversation.title,
                        conversation.messages.map { it.role.name.lowercase().replaceFirstChar { c -> c.uppercase() } to it.content },
                        context
                    )
                } else {
                    exportFile.writeText(formatConversation(conversation, format, includeMetadata))
                }
            }

            _sharingState.value = SharingState.IDLE
            Result.success(exportFile)
        } catch (e: Exception) {
            _sharingState.value = SharingState.ERROR
            Result.failure(e)
        }
    }

    /**
     * Exports [data] to a file. Values may be strings, numbers, booleans, null, maps, lists and
     * arrays (nested); anything else is written as its `toString()`.
     */
    suspend fun exportData(
        data: Map<String, Any?>,
        fileName: String,
        format: ExportFormat = ExportFormat.JSON
    ): Result<File> {
        return try {
            _sharingState.value = SharingState.EXPORTING
            val exportFile = newExportFile(safeName(fileName), format)
            withContext(Dispatchers.IO) {
                if (format == ExportFormat.PDF) {
                    PdfWriter.write(exportFile, fileName, data.map { (key, value) -> key to displayValue(value) }, context)
                } else {
                    exportFile.writeText(formatDataForExport(data, format))
                }
            }
            _sharingState.value = SharingState.IDLE
            Result.success(exportFile)
        } catch (e: Exception) {
            _sharingState.value = SharingState.ERROR
            Result.failure(e)
        }
    }

    /**
     * Share to specific platform
     */
    suspend fun shareToplatform(
        content: String,
        platform: SocialPlatform,
        options: ShareOptions = ShareOptions()
    ): Result<ShareResult> {
        return try {
            _sharingState.value = SharingState.SHARING

            val text = buildString {
                append(content)
                if (options.hashtags.isNotEmpty()) append("\n").append(options.hashtags.joinToString(" ") { "#" + it.removePrefix("#") })
                if (options.mentions.isNotEmpty()) append("\n").append(options.mentions.joinToString(" ") { "@" + it.removePrefix("@") })
            }
            val shareData = ShareData(
                content = text,
                type = ShareType.TEXT,
                format = ShareFormat.PLAIN_TEXT,
                platform = platform,
                title = options.title
            )

            val result = shareToPlatform(shareData, platform)
            recordShare(shareData, result)

            _sharingState.value = SharingState.IDLE
            Result.success(result)
        } catch (e: Exception) {
            _sharingState.value = SharingState.ERROR
            Result.failure(e)
        }
    }

    /**
     * Uploads a file to the cloud and returns its download URL in [ShareResult.url]. With the
     * default uploader the file goes to Firebase Storage at `users/<uid>/shared/<name>`, which
     * needs a configured Firebase project and a signed-in user.
     */
    suspend fun shareToCloud(
        filePath: String,
        cloudProvider: CloudProvider = CloudProvider.FIREBASE_STORAGE,
        destinationPath: String? = null
    ): Result<ShareResult> {
        return try {
            _sharingState.value = SharingState.UPLOADING

            val file = File(filePath)
            if (!file.exists()) {
                _sharingState.value = SharingState.ERROR
                return Result.failure(Exception("File not found: $filePath"))
            }

            val url = cloudUploader.upload(file, destinationPath ?: file.name)
            val result = ShareResult(
                success = true,
                sharedTo = cloudProvider.name,
                timestamp = System.currentTimeMillis(),
                message = "Uploaded ${file.name}",
                url = url
            )
            recordShare(ShareData(content = filePath, type = ShareType.FILE, format = ShareFormat.MIXED), result)

            _sharingState.value = SharingState.IDLE
            Result.success(result)
        } catch (e: Exception) {
            _sharingState.value = SharingState.ERROR
            Result.failure(e)
        }
    }

    /**
     * Creates a share template and stores it.
     */
    fun createTemplate(
        name: String,
        template: String,
        variables: List<String> = emptyList()
    ): ShareTemplate {
        val created = ShareTemplate(
            id = "template_${UUID.randomUUID()}",
            name = name,
            template = template,
            variables = variables,
            createdAt = System.currentTimeMillis()
        )
        _templates.update { it + created }
        persist { upsertTemplate(created.toEntity()) }
        return created
    }

    /** Deletes a template. */
    fun deleteTemplate(templateId: String) {
        _templates.update { list -> list.filterNot { it.id == templateId } }
        persist { deleteTemplate(templateId) }
    }

    /**
     * Apply template to content
     */
    fun applyTemplate(template: ShareTemplate, values: Map<String, String>): String {
        var result = template.template
        values.forEach { (key, value) ->
            result = result.replace("{{$key}}", value)
        }
        return result
    }

    /**
     * Get share history
     */
    fun getShareHistory(limit: Int = 50): List<ShareRecord> {
        return _shareHistory.value.take(limit)
    }

    /**
     * Clear share history
     */
    fun clearShareHistory(): Result<Unit> {
        _shareHistory.value = emptyList()
        persist { clearHistory() }
        return Result.success(Unit)
    }

    /** Finishes the pending database writes and stops. */
    fun shutdown() {
        writes.close()
    }

    // Private helper methods

    private fun formatContent(content: String, format: ShareFormat): String {
        return when (format) {
            ShareFormat.HTML -> "<html><body><p>${escapeHtml(content).replace("\n", "</p><p>")}</p></body></html>"
            ShareFormat.JSON -> json.encodeToString(buildJsonObject { put("content", content) })
            else -> content
        }
    }

    /** Conversation export document (JSON). */
    @Serializable
    private data class ConversationExport(
        val conversationId: String,
        val title: String,
        val characterId: String,
        val messages: List<MessageExport>,
        val metadata: ExportMetadata? = null
    )

    @Serializable
    private data class MessageExport(val role: String, val content: String, val timestamp: Long)

    @Serializable
    private data class ExportMetadata(val exportedAt: Long, val messageCount: Int)

    private fun formatConversation(
        conversation: org.ninelym.layla.chat.Conversation,
        format: ExportFormat,
        includeMetadata: Boolean
    ): String {
        val messages = conversation.messages
        fun role(m: org.ninelym.layla.chat.Message) = m.role.name.lowercase()
        return when (format) {
            ExportFormat.JSON -> json.encodeToString(ConversationExport(
                conversationId = conversation.id,
                title = conversation.title,
                characterId = conversation.characterId,
                messages = messages.map { MessageExport(role(it), it.content, it.timestamp) },
                metadata = if (includeMetadata) ExportMetadata(System.currentTimeMillis(), messages.size) else null
            ))
            ExportFormat.MARKDOWN -> "# ${conversation.title}\n\n" +
                messages.joinToString("\n\n") { "**${role(it)}:** ${it.content}" }
            ExportFormat.CSV -> "role,timestamp,content\n" +
                messages.joinToString("\n") { "${role(it)},${it.timestamp},${csv(it.content)}" }
            ExportFormat.HTML -> "<html><head><meta charset=\"utf-8\"><title>${escapeHtml(conversation.title)}</title></head><body>" +
                "<h1>${escapeHtml(conversation.title)}</h1>" +
                messages.joinToString("") { "<p><b>${role(it)}:</b> ${escapeHtml(it.content).replace("\n", "<br>")}</p>" } +
                "</body></html>"
            ExportFormat.TXT -> messages.joinToString("\n\n") { "${role(it)}: ${it.content}" }
            ExportFormat.PDF -> throw IllegalArgumentException("PDF is written by PdfWriter")
        }
    }

    private fun contentUri(ctx: android.content.Context, file: File): android.net.Uri =
        androidx.core.content.FileProvider.getUriForFile(ctx, "${ctx.packageName}.fileprovider", file)

    private fun shareIntent(shareData: ShareData, items: List<ShareItem>, targetPackage: String? = null): android.content.Intent {
        val ctx = context ?: throw IllegalStateException("Sharing needs an Android Context")
        val streams = items.filter { it.type == ShareType.IMAGE || it.type == ShareType.FILE }
        val intent = when {
            shareData.type == ShareType.IMAGE || shareData.type == ShareType.FILE ->
                android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                    type = shareData.mimeType ?: "application/octet-stream"
                    putExtra(android.content.Intent.EXTRA_STREAM, contentUri(ctx, File(shareData.content)))
                    shareData.title?.let { putExtra(android.content.Intent.EXTRA_SUBJECT, it); putExtra(android.content.Intent.EXTRA_TEXT, it) }
                }
            shareData.type == ShareType.MULTIPLE && streams.isNotEmpty() ->
                android.content.Intent(android.content.Intent.ACTION_SEND_MULTIPLE).apply {
                    type = if (streams.all { it.type == ShareType.IMAGE }) "image/*" else "*/*"
                    putParcelableArrayListExtra(android.content.Intent.EXTRA_STREAM, ArrayList(streams.map { contentUri(ctx, File(it.content)) }))
                    val texts = items.filter { it.type == ShareType.TEXT }.joinToString("\n") { it.content }
                    if (texts.isNotEmpty()) putExtra(android.content.Intent.EXTRA_TEXT, texts)
                }
            else -> android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(android.content.Intent.EXTRA_TEXT, shareData.content)
                shareData.title?.let { putExtra(android.content.Intent.EXTRA_SUBJECT, it) }
            }
        }
        intent.addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
        targetPackage?.let { intent.setPackage(it) }
        return intent
    }

    /**
     * Opens Android's share sheet. The result records that the sheet was shown; whether the
     * user completed the share is up to them.
     */
    private fun executeShare(shareData: ShareData, items: List<ShareItem>): ShareResult {
        val ctx = context ?: throw IllegalStateException("Sharing needs an Android Context")
        val chooser = android.content.Intent.createChooser(shareIntent(shareData, items), shareData.title)
            .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
        ctx.startActivity(chooser)
        return ShareResult(
            success = true,
            sharedTo = "system share sheet",
            timestamp = System.currentTimeMillis(),
            message = "Share sheet opened"
        )
    }

    private fun shareToPlatform(
        shareData: ShareData,
        platform: SocialPlatform
    ): ShareResult {
        val ctx = context ?: throw IllegalStateException("Sharing needs an Android Context")
        val intent = if (platform == SocialPlatform.EMAIL) {
            android.content.Intent(android.content.Intent.ACTION_SENDTO, android.net.Uri.parse("mailto:"))
                .putExtra(android.content.Intent.EXTRA_TEXT, shareData.content)
                .putExtra(android.content.Intent.EXTRA_SUBJECT, shareData.title)
        } else shareIntent(shareData, emptyList(), platform.packageName)
        intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
        if (intent.resolveActivity(ctx.packageManager) == null) {
            throw IllegalStateException("${platform.name} is not installed")
        }
        ctx.startActivity(intent)
        return ShareResult(
            success = true,
            sharedTo = platform.name,
            timestamp = System.currentTimeMillis(),
            message = "Opened ${platform.name} to share"
        )
    }

    private fun newExportFile(name: String, format: ExportFormat): File {
        exportDir.mkdirs()
        return File(exportDir, "${name}_${System.currentTimeMillis()}.${format.extension}")
    }

    private fun safeName(name: String): String =
        name.replace(Regex("[^A-Za-z0-9._-]+"), "_").trim('_').take(60).ifEmpty { "export" }

    private fun formatDataForExport(data: Map<String, Any?>, format: ExportFormat): String {
        return when (format) {
            ExportFormat.JSON -> json.encodeToString(JsonElement.serializer(), toJson(data))
            ExportFormat.CSV -> data.keys.joinToString(",") { csv(it) } + "\n" + data.values.joinToString(",") { csv(displayValue(it)) }
            ExportFormat.TXT -> data.entries.joinToString("\n") { (key, value) -> "$key: ${displayValue(value)}" }
            ExportFormat.MARKDOWN -> data.entries.joinToString("\n") { (key, value) -> "**$key**: ${displayValue(value)}" }
            ExportFormat.HTML -> "<html><head><meta charset=\"utf-8\"></head><body><table>" +
                data.entries.joinToString("\n") { (key, value) -> "<tr><td>${escapeHtml(key)}</td><td>${escapeHtml(displayValue(value))}</td></tr>" } +
                "</table></body></html>"
            ExportFormat.PDF -> throw IllegalArgumentException("PDF is written by PdfWriter")
        }
    }

    /** [value] as JSON: maps, lists and arrays nest; numbers and booleans stay typed. */
    private fun toJson(value: Any?): JsonElement = when (value) {
        null -> JsonNull
        is JsonElement -> value
        is String -> JsonPrimitive(value)
        is Number -> JsonPrimitive(value)
        is Boolean -> JsonPrimitive(value)
        is Map<*, *> -> JsonObject(value.entries.associate { (k, v) -> k.toString() to toJson(v) })
        is Iterable<*> -> JsonArray(value.map { toJson(it) })
        is Array<*> -> JsonArray(value.map { toJson(it) })
        else -> JsonPrimitive(value.toString())
    }

    /** [value] as text for the text-based formats (nested values as JSON). */
    private fun displayValue(value: Any?): String = when (value) {
        null -> ""
        is String -> value
        is Number, is Boolean -> value.toString()
        is Map<*, *>, is Iterable<*>, is Array<*> -> Json.encodeToString(JsonElement.serializer(), toJson(value))
        else -> value.toString()
    }

    private fun csv(value: String): String =
        if (value.any { it == ',' || it == '"' || it == '\n' || it == '\r' }) "\"" + value.replace("\"", "\"\"") + "\"" else value

    private fun escapeHtml(text: String): String = buildString(text.length) {
        text.forEach { c ->
            when (c) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '"' -> append("&quot;")
                '\'' -> append("&#39;")
                else -> append(c)
            }
        }
    }

    private fun recordShare(shareData: ShareData, result: ShareResult) {
        val record = ShareRecord(
            id = "share_${UUID.randomUUID()}",
            type = shareData.type,
            format = shareData.format,
            platform = shareData.platform,
            success = result.success,
            timestamp = result.timestamp,
            sharedTo = result.url ?: result.sharedTo
        )
        _shareHistory.update { listOf(record) + it }
        persist { insertRecord(record.toEntity()) }
    }
}

/** Uploads a file to cloud storage and returns its download URL. */
fun interface CloudUploader {
    /** Uploads [file] as [name] and returns a URL the file can be downloaded from. */
    suspend fun upload(file: File, name: String): String
}

/**
 * Uploads to Firebase Storage at `users/<uid>/shared/<name>` for the signed-in Firebase user.
 *
 * Needs a real Firebase project: the repository's `app/google-services.json` is a template with a
 * placeholder API key, and while it is in place every upload fails saying so. Replace it with the
 * project's own file (Firebase console, project settings), enable Storage, and sign the user in
 * with Firebase Authentication.
 */
class FirebaseStorageUploader(private val context: android.content.Context?) : CloudUploader {

    override suspend fun upload(file: File, name: String): String {
        val ctx = context ?: throw IllegalStateException("Cloud upload needs an Android Context")
        val app = com.google.firebase.FirebaseApp.getApps(ctx).firstOrNull()
            ?: com.google.firebase.FirebaseApp.initializeApp(ctx)
            ?: throw IllegalStateException("Firebase is not configured: add the project's google-services.json to app/")
        val options = app.options
        if (isPlaceholder(options.apiKey, options.projectId)) {
            throw IllegalStateException(
                "Firebase is not configured: app/google-services.json is the template (placeholder API key). " +
                    "Replace it with your Firebase project's file to enable cloud upload."
            )
        }
        if (options.storageBucket.isNullOrBlank()) throw IllegalStateException("The Firebase project has no Storage bucket")
        val user = com.google.firebase.auth.FirebaseAuth.getInstance(app).currentUser
            ?: throw IllegalStateException("Sign in to upload to the cloud: no Firebase user is signed in")
        val ref = com.google.firebase.storage.FirebaseStorage.getInstance(app).reference
            .child("users/${user.uid}/shared/${name.trimStart('/')}")
        ref.putFile(android.net.Uri.fromFile(file)).awaitTask()
        return ref.downloadUrl.awaitTask().toString()
    }

    companion object {
        /** True for the template google-services.json shipped in the repository. */
        fun isPlaceholder(apiKey: String?, projectId: String?): Boolean =
            apiKey.isNullOrBlank() || apiKey.contains("Dummy", ignoreCase = true) ||
                apiKey.contains("ReplaceMe", ignoreCase = true) || projectId == "togai-project"
    }
}

/** Awaits a Play services [com.google.android.gms.tasks.Task]. */
private suspend fun <T> com.google.android.gms.tasks.Task<T>.awaitTask(): T = suspendCancellableCoroutine { cont ->
    addOnCompleteListener { task ->
        val error = task.exception
        when {
            error != null -> cont.resumeWithException(error)
            task.isCanceled -> cont.cancel()
            else -> cont.resume(task.result)
        }
    }
}

/**
 * Writes paginated A4 PDFs with PDFBox: a title, then one block per (heading, text) pair, wrapped
 * to the page width. Text is set in the device's system fonts (embedded as subsets), each character
 * in the first font that has it, so any script the device can display is kept; a character no
 * available font has is written as "?". Without system fonts (a host JVM) Helvetica is used.
 */
internal object PdfWriter {
    private const val PAGE_WIDTH = 595f // A4 in points
    private const val PAGE_HEIGHT = 842f
    private const val MARGIN = 48f
    private const val BODY_SIZE = 11f
    private const val HEADING_SIZE = 12f
    private const val TITLE_SIZE = 18f

    /** System fonts tried in order (Latin/Greek/Cyrillic, symbols, then CJK and other fallbacks). */
    private val SYSTEM_FONTS = listOf(
        "/system/fonts/Roboto-Regular.ttf",
        "/system/fonts/NotoSansSymbols-Regular-Subsetted.ttf",
        "/system/fonts/NotoSansSymbols-Regular-Subsetted2.ttf",
        "/system/fonts/DroidSansFallback.ttf",
        "/system/fonts/NotoSansCJK-Regular.ttc",
        "/system/fonts/DroidSansFallbackFull.ttf"
    )

    private class Run(val font: com.tom_roush.pdfbox.pdmodel.font.PDFont, val text: String)

    /** Writes [title] and [blocks] to [file]. */
    fun write(file: File, title: String, blocks: List<Pair<String, String>>, context: android.content.Context? = null) {
        context?.let { com.tom_roush.pdfbox.android.PDFBoxResourceLoader.init(it.applicationContext) }
        val collections = mutableListOf<java.io.Closeable>()
        com.tom_roush.pdfbox.pdmodel.PDDocument().use { doc ->
            try {
                val fonts = loadFonts(doc, collections) + com.tom_roush.pdfbox.pdmodel.font.PDType1Font.HELVETICA
                val width = PAGE_WIDTH - 2 * MARGIN
                var stream: com.tom_roush.pdfbox.pdmodel.PDPageContentStream? = null
                var y = 0f

                fun newPage() {
                    stream?.close()
                    val page = com.tom_roush.pdfbox.pdmodel.PDPage(com.tom_roush.pdfbox.pdmodel.common.PDRectangle.A4)
                    doc.addPage(page)
                    stream = com.tom_roush.pdfbox.pdmodel.PDPageContentStream(doc, page)
                    y = PAGE_HEIGHT - MARGIN
                }

                fun draw(text: String, size: Float, spacingAfter: Float) {
                    val leading = size * 1.35f
                    text.replace("\t", "    ").split("\n").forEach { paragraph ->
                        wrap(runsOf(paragraph, fonts), size, width).forEach { line ->
                            if (stream == null || y - leading < MARGIN) newPage()
                            y -= leading
                            val cs = stream!!
                            cs.beginText()
                            cs.newLineAtOffset(MARGIN, y)
                            line.forEach { run -> cs.setFont(run.font, size); cs.showText(run.text) }
                            cs.endText()
                        }
                    }
                    y -= spacingAfter
                }

                newPage()
                draw(title, TITLE_SIZE, 10f)
                blocks.forEach { (label, text) ->
                    draw(label, HEADING_SIZE, 2f)
                    draw(text, BODY_SIZE, 10f)
                }
                stream?.close()
                doc.save(file)
            } finally {
                collections.forEach { runCatching { it.close() } }
            }
        }
    }

    private fun loadFonts(
        doc: com.tom_roush.pdfbox.pdmodel.PDDocument,
        open: MutableList<java.io.Closeable>
    ): List<com.tom_roush.pdfbox.pdmodel.font.PDFont> = SYSTEM_FONTS.map(::File).filter { it.isFile }.mapNotNull { file ->
        runCatching {
            if (file.name.endsWith(".ttc")) {
                val collection = com.tom_roush.fontbox.ttf.TrueTypeCollection(file).also { open += it }
                var first: com.tom_roush.fontbox.ttf.TrueTypeFont? = null
                collection.processAllFonts { if (first == null) first = it }
                com.tom_roush.pdfbox.pdmodel.font.PDType0Font.load(doc, first!!, true)
            } else {
                com.tom_roush.pdfbox.pdmodel.font.PDType0Font.load(doc, file)
            }
        }.getOrNull()
    }

    private fun canEncode(font: com.tom_roush.pdfbox.pdmodel.font.PDFont, text: String): Boolean =
        runCatching { font.encode(text); true }.getOrDefault(false)

    /** Splits [text] into runs, each character in the first of [fonts] that can encode it. */
    private fun runsOf(text: String, fonts: List<com.tom_roush.pdfbox.pdmodel.font.PDFont>): List<Run> {
        val runs = mutableListOf<Run>()
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            val ch = String(Character.toChars(cp))
            i += Character.charCount(cp)
            if (Character.isISOControl(cp)) continue
            val font = fonts.firstOrNull { canEncode(it, ch) }
            val (f, s) = if (font != null) font to ch else fonts.last() to "?"
            if (runs.isNotEmpty() && runs.last().font === f) runs[runs.lastIndex] = Run(f, runs.last().text + s) else runs += Run(f, s)
        }
        return runs
    }

    /** Greedy word wrap of [runs] to [maxWidth]; words longer than a line are broken. */
    private fun wrap(runs: List<Run>, size: Float, maxWidth: Float): List<List<Run>> {
        // Characters with their font, so lines can be cut anywhere
        val chars = runs.flatMap { run ->
            val out = mutableListOf<Run>(); var j = 0
            while (j < run.text.length) { val n = Character.charCount(run.text.codePointAt(j)); out += Run(run.font, run.text.substring(j, j + n)); j += n }
            out
        }
        if (chars.isEmpty()) return listOf(emptyList())
        val lines = mutableListOf<List<Run>>()
        var start = 0
        while (start < chars.size) {
            var end = start
            var lastSpace = -1
            var width = 0f
            while (end < chars.size) {
                val w = chars[end].font.getStringWidth(chars[end].text) / 1000f * size
                if (width + w > maxWidth && end > start) break
                if (chars[end].text == " ") lastSpace = end
                width += w
                end++
            }
            if (end < chars.size && lastSpace > start) end = lastSpace + 1
            lines += merge(chars.subList(start, end)).let { line ->
                // Trailing spaces don't need drawing
                if (line.isNotEmpty() && line.last().text.isBlank()) line.dropLast(1) else line
            }
            start = end
        }
        return lines
    }

    private fun merge(chars: List<Run>): List<Run> {
        val out = mutableListOf<Run>()
        chars.forEach { c -> if (out.isNotEmpty() && out.last().font === c.font) out[out.lastIndex] = Run(c.font, out.last().text + c.text) else out += c }
        return out
    }
}

// Data classes

/** Content handed to a share target. */
data class ShareData(
    /** Text, or the path of the file to share. */
    val content: String,
    /** What is shared. */
    val type: ShareType,
    /** How text content is formatted. */
    val format: ShareFormat,
    /** Subject / title. */
    val title: String? = null,
    /** MIME type of a shared file. */
    val mimeType: String? = null,
    /** Target app, if any. */
    val platform: SocialPlatform? = null
)

/** One item of [SharingService.shareMultiple]: text, or the path of an image or file. */
data class ShareItem(
    /** Text, or a file path for IMAGE / FILE items. */
    val content: String,
    /** Item kind. */
    val type: ShareType,
    /** MIME type of a file item. */
    val mimeType: String? = null
)

/** Outcome of a share. */
data class ShareResult(
    /** Whether the content was handed off. */
    val success: Boolean,
    /** Where it went. */
    val sharedTo: String,
    /** When, epoch milliseconds. */
    val timestamp: Long,
    /** Human-readable outcome. */
    val message: String,
    /** Download URL of a cloud upload. */
    val url: String? = null
)

/** An entry of the share history. */
data class ShareRecord(
    /** Record id. */
    val id: String,
    /** What was shared. */
    val type: ShareType,
    /** Format of shared text. */
    val format: ShareFormat,
    /** Target app, if any. */
    val platform: SocialPlatform?,
    /** Whether it was handed off. */
    val success: Boolean,
    /** When, epoch milliseconds. */
    val timestamp: Long,
    /** Where it went (share sheet, app, cloud URL). */
    val sharedTo: String = ""
)

/** A reusable share text with `{{variable}}` placeholders. */
data class ShareTemplate(
    /** Template id. */
    val id: String,
    /** Name shown to the user. */
    val name: String,
    /** Template text. */
    val template: String,
    /** Variable names used in [template]. */
    val variables: List<String>,
    /** Creation time, epoch milliseconds. */
    val createdAt: Long
)

/** Options for [SharingService.shareToplatform]. */
data class ShareOptions(
    /** Subject / title. */
    val title: String? = null,
    /** Hashtags appended to the text. */
    val hashtags: List<String> = emptyList(),
    /** Mentions appended to the text. */
    val mentions: List<String> = emptyList()
)

/** Kind of shared content. */
enum class ShareType {
    /** Text. */
    TEXT,
    /** An image file. */
    IMAGE,
    /** Any other file. */
    FILE,
    /** Several items. */
    MULTIPLE
}

/** Format of shared text. */
enum class ShareFormat {
    /** Plain text. */
    PLAIN_TEXT,
    /** Markdown. */
    MARKDOWN,
    /** HTML (text is escaped). */
    HTML,
    /** JSON object with a `content` field. */
    JSON,
    /** An image. */
    IMAGE,
    /** Files or mixed items. */
    MIXED
}

/** File formats for exports. */
enum class ExportFormat(
    /** File extension. */
    val extension: String,
    /** MIME type of the exported file. */
    val mimeType: String
) {
    /** JSON (kotlinx.serialization). */
    JSON("json", "application/json"),
    /** CSV with quoted fields. */
    CSV("csv", "text/csv"),
    /** Plain text. */
    TXT("txt", "text/plain"),
    /** Markdown. */
    MARKDOWN("md", "text/markdown"),
    /** HTML (escaped). */
    HTML("html", "text/html"),
    /** Paginated A4 PDF. */
    PDF("pdf", "application/pdf")
}

/** Apps [SharingService.shareToplatform] can target. */
enum class SocialPlatform(
    /** Package of the app, or null for email (any mail app). */
    val packageName: String?
) {
    /** X / Twitter. */
    TWITTER("com.twitter.android"),
    /** Facebook. */
    FACEBOOK("com.facebook.katana"),
    /** LinkedIn. */
    LINKEDIN("com.linkedin.android"),
    /** WhatsApp. */
    WHATSAPP("com.whatsapp"),
    /** Telegram. */
    TELEGRAM("org.telegram.messenger"),
    /** Any email app. */
    EMAIL(null)
}

/** Cloud storage [SharingService.shareToCloud] uploads to. */
enum class CloudProvider {
    /** Firebase Storage of the app's Firebase project, under the signed-in user. */
    FIREBASE_STORAGE
}

/** What [SharingService] is doing. */
enum class SharingState {
    /** Nothing. */
    IDLE,
    /** Preparing a share. */
    PREPARING,
    /** Handing off to an app. */
    SHARING,
    /** Uploading. */
    UPLOADING,
    /** Writing an export. */
    EXPORTING,
    /** The last operation failed. */
    ERROR
}

private fun ShareRecord.toEntity() = ShareRecordEntity(id, type.name, format.name, platform?.name, sharedTo, success, timestamp)

private fun ShareRecordEntity.toRecord() = ShareRecord(
    id = id,
    type = runCatching { ShareType.valueOf(type) }.getOrDefault(ShareType.TEXT),
    format = runCatching { ShareFormat.valueOf(format) }.getOrDefault(ShareFormat.PLAIN_TEXT),
    platform = platform?.let { p -> runCatching { SocialPlatform.valueOf(p) }.getOrNull() },
    success = success,
    timestamp = timestamp,
    sharedTo = sharedTo
)

private fun ShareTemplate.toEntity() = ShareTemplateEntity(id, name, template, variables.joinToString("\n"), createdAt)

private fun ShareTemplateEntity.toTemplate() = ShareTemplate(id, name, template, variables.split("\n").filter { it.isNotEmpty() }, createdAt)
