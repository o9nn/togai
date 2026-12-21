package org.ninelym.togai.integration

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Environment
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import androidx.documentfile.provider.DocumentFile
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import org.ninelym.togai.util.ErrorHandler
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * File management for Togai+, with Total Commander as the optional viewer/editor.
 *
 * - Hand-offs (view, edit, send) share files through the app's FileProvider
 *   (`${applicationId}.fileprovider`, see `res/xml/file_paths.xml`) with the standard
 *   `ACTION_VIEW` / `ACTION_EDIT` / `ACTION_SEND` intents, addressed to Total Commander when it is
 *   installed (`setPackage`) and to the system chooser otherwise. Total Commander documents no
 *   other intent API, so nothing else is delegated to it.
 * - Copy, move, delete, rename, mkdir, zip/unzip and folder sync run in-process (`java.io`,
 *   `java.util.zip`). On Android 13+ only app-visible storage (the app's own directories and
 *   media the user granted) is reachable through [File] paths.
 * - Anywhere else, the user picks a folder with the system picker (Storage Access Framework); the
 *   granted trees are remembered ([addTree], [trees]) and [documents] operates on them.
 */
class TotalCommanderService internal constructor(
    private val context: Context
) {

    companion object {
        private const val TAG = "TotalCommanderService"

        /** Total Commander's package name. */
        const val TC_PACKAGE = "com.ghisler.android.TotalCommander"

        private const val PREFS = "total_commander"
        private const val PREF_TREES = "saf_trees"

        @Volatile
        private var instance: TotalCommanderService? = null

        /** The app-wide instance (bound to the application context). */
        fun getInstance(context: Context): TotalCommanderService {
            return instance ?: synchronized(this) {
                instance ?: TotalCommanderService(context.applicationContext).also {
                    instance = it
                }
            }
        }

        /** MIME type for [file] from its extension, or `application/octet-stream`. */
        fun mimeTypeOf(file: File): String =
            MimeTypeMap.getSingleton().getMimeTypeFromExtension(file.extension.lowercase()) ?: "application/octet-stream"
    }

    // ========== Data Classes ==========

    /**
     * File operation types
     */
    enum class OperationType {
        COPY,
        MOVE,
        DELETE,
        RENAME,
        MKDIR,
        ARCHIVE,
        EXTRACT,
        VIEW,
        EDIT,
        SEND
    }

    /**
     * Sync modes
     */
    enum class SyncMode {
        /** Make destination identical to source (extra destination files are deleted). */
        MIRROR,
        /** Copy the newer version of each file in either direction. */
        TWO_WAY,
        /** Copy new/changed files to destination. */
        BACKUP,
        /** Update files that already exist in destination. */
        UPDATE
    }

    /**
     * Archive formats. Only [ZIP] (without password) is supported; the others fail with an
     * explanation.
     */
    enum class ArchiveFormat(val extension: String) {
        ZIP(".zip"),
        SEVEN_ZIP(".7z"),
        TAR_GZ(".tar.gz"),
        TAR(".tar"),
        RAR(".rar")
    }

    /**
     * File information
     */
    data class FileInfo(
        val path: String,
        val name: String,
        val isDirectory: Boolean,
        val size: Long,
        val lastModified: Long,
        val isHidden: Boolean = false,
        val extension: String = ""
    ) {
        /** Whether this is a regular file. */
        val isFile: Boolean get() = !isDirectory

        companion object {
            /** Information about [file]. */
            fun fromFile(file: File): FileInfo = FileInfo(
                path = file.absolutePath,
                name = file.name,
                isDirectory = file.isDirectory,
                size = if (file.isFile) file.length() else 0,
                lastModified = file.lastModified(),
                isHidden = file.isHidden,
                extension = file.extension
            )
        }
    }

    /**
     * File operation request
     */
    data class FileOperation(
        val type: OperationType,
        val sources: List<String>,
        val destination: String? = null,
        val options: FileOperationOptions = FileOperationOptions()
    )

    /**
     * File operation options
     */
    data class FileOperationOptions(
        val overwrite: Boolean = false,
        val recursive: Boolean = true,
        val preserveTimestamp: Boolean = true,
        val includeHidden: Boolean = false,
        val archiveFormat: ArchiveFormat = ArchiveFormat.ZIP,
        val compressionLevel: Int = 5, // 0-9
        /** Not supported (java.util.zip cannot encrypt); a non-null password fails the operation. */
        val password: String? = null
    )

    /**
     * File change event for watching
     */
    data class FileChangeEvent(
        val path: String,
        val type: ChangeType,
        val timestamp: Long = System.currentTimeMillis()
    )

    /** Kind of change reported by [watchDirectory]. */
    enum class ChangeType {
        CREATED,
        MODIFIED,
        DELETED
    }

    /**
     * Sync report
     */
    data class SyncReport(
        val success: Boolean,
        val filesScanned: Int,
        val filesCopied: Int,
        val filesDeleted: Int,
        val filesSkipped: Int,
        val errors: List<String>,
        val durationMs: Long
    )

    /**
     * TC availability status
     */
    data class TCStatus(
        val isInstalled: Boolean,
        val version: String? = null
    )

    // ========== Status & Availability ==========

    /**
     * Check Total Commander availability
     */
    fun checkStatus(): TCStatus {
        val info = try {
            context.packageManager.getPackageInfo(TC_PACKAGE, 0)
        } catch (e: PackageManager.NameNotFoundException) {
            null
        }
        return TCStatus(isInstalled = info != null, version = info?.versionName)
    }

    /**
     * Check if Total Commander is installed
     */
    fun isInstalled(): Boolean = checkStatus().isInstalled

    // ========== Hand-offs (FileProvider) ==========

    /**
     * content:// URI for [file] from the app's FileProvider. Fails with
     * [IllegalArgumentException] for files outside the roots in `res/xml/file_paths.xml`.
     */
    fun contentUriFor(file: File): Uri =
        FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)

    private fun startHandOff(intent: Intent, title: String): Result<Unit> = runCatching {
        val target = if (isInstalled()) {
            intent.setPackage(TC_PACKAGE)
        } else {
            Intent.createChooser(intent, title)
        }
        context.startActivity(target.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }.onFailure { ErrorHandler.logError(TAG, "$title failed", it) }

    /** Open [path] with `ACTION_VIEW` (in Total Commander when installed). */
    fun viewFile(path: String): Result<Unit> = runCatching {
        val file = File(path).also { require(it.isFile) { "No file at $path" } }
        Intent(Intent.ACTION_VIEW).setDataAndType(contentUriFor(file), mimeTypeOf(file))
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }.mapCatching { startHandOff(it, "Open file").getOrThrow() }

    /** Open [path] with `ACTION_EDIT`, granting write access (Total Commander's editor when installed). */
    fun editFile(path: String): Result<Unit> = runCatching {
        val file = File(path).also { require(it.isFile) { "No file at $path" } }
        Intent(Intent.ACTION_EDIT).setDataAndType(contentUriFor(file), mimeTypeOf(file))
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
    }.mapCatching { startHandOff(it, "Edit file").getOrThrow() }

    /**
     * Send [paths] with `ACTION_SEND` / `ACTION_SEND_MULTIPLE`: to Total Commander (which saves
     * them where the user chooses) when installed and [toTotalCommander], otherwise via the chooser.
     */
    fun sendFiles(paths: List<String>, toTotalCommander: Boolean = true): Result<Unit> = runCatching {
        require(paths.isNotEmpty()) { "No files to send" }
        val files = paths.map { File(it).also { f -> require(f.isFile) { "No file at $it" } } }
        val uris = files.map { contentUriFor(it) }
        val intent = if (uris.size == 1) {
            Intent(Intent.ACTION_SEND).setType(mimeTypeOf(files[0])).putExtra(Intent.EXTRA_STREAM, uris[0])
        } else {
            Intent(Intent.ACTION_SEND_MULTIPLE).setType("*/*").putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris))
        }
        intent.clipData = ClipData.newRawUri("", uris[0]).apply { uris.drop(1).forEach { addItem(ClipData.Item(it)) } }
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        if (toTotalCommander) {
            startHandOff(intent, "Send files").getOrThrow()
        } else {
            context.startActivity(Intent.createChooser(intent, "Send files").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }

    /** Launch Total Commander. Fails when it is not installed. */
    fun openTotalCommander(): Result<Unit> = runCatching {
        val launch = context.packageManager.getLaunchIntentForPackage(TC_PACKAGE)
            ?: throw IllegalStateException("Total Commander is not installed")
        context.startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    // ========== Local file operations (in-process) ==========

    /**
     * Run [operation]. Returns a description of what was done, or the failure.
     */
    suspend fun executeOperation(operation: FileOperation): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            fun destination() = requireNotNull(operation.destination) { "${operation.type} needs a destination" }
            when (operation.type) {
                OperationType.COPY -> copyFiles(operation.sources, destination(), operation.options.overwrite)
                    .let { "Copied ${it.size} item(s) to ${destination()}" }
                OperationType.MOVE -> moveFiles(operation.sources, destination(), operation.options.overwrite)
                    .let { "Moved ${it.size} item(s) to ${destination()}" }
                OperationType.DELETE -> deleteFiles(operation.sources).let { "Deleted $it item(s)" }
                OperationType.RENAME -> renameFile(operation.sources.first(), destination()).let { "Renamed to ${it.name}" }
                OperationType.MKDIR -> createDirectory(destination()).let { "Created ${it.path}" }
                OperationType.ARCHIVE -> createArchive(operation.sources, destination(), operation.options)
                    .let { "Created ${it.path}" }
                OperationType.EXTRACT -> extractArchive(operation.sources.first(), destination(), operation.options)
                    .let { "Extracted ${it.size} file(s) to ${destination()}" }
                OperationType.VIEW -> viewFile(operation.sources.first()).getOrThrow().let { "Opened ${operation.sources.first()}" }
                OperationType.EDIT -> editFile(operation.sources.first()).getOrThrow().let { "Opened ${operation.sources.first()} for editing" }
                OperationType.SEND -> sendFiles(operation.sources).getOrThrow().let { "Sent ${operation.sources.size} file(s)" }
            }
        }.onFailure { ErrorHandler.logError(TAG, "${operation.type} failed", it) }
    }

    private fun target(destinationDir: File, source: File, overwrite: Boolean): File {
        val target = File(destinationDir, source.name)
        if (target.exists() && !overwrite) throw FileAlreadyExistsException(target, reason = "already exists (overwrite not allowed)")
        return target
    }

    /** Copy files or directories (recursively) into [destination]; returns the copies. */
    fun copyFiles(sources: List<String>, destination: String, overwrite: Boolean = false): List<File> {
        val destDir = File(destination).apply { mkdirs() }
        require(destDir.isDirectory) { "Not a directory: $destination" }
        return sources.map { path ->
            val source = File(path).also { require(it.exists()) { "No such file: $path" } }
            val target = target(destDir, source, overwrite)
            if (source.isDirectory) {
                require(!destDir.canonicalPath.startsWith(source.canonicalPath + File.separator) && destDir.canonicalPath != source.canonicalPath) {
                    "Cannot copy ${source.path} into itself"
                }
                source.copyRecursively(target, overwrite)
            } else {
                source.copyTo(target, overwrite)
                target.setLastModified(source.lastModified())
            }
            target
        }
    }

    /** Move files or directories into [destination] (rename, or copy and delete across volumes). */
    fun moveFiles(sources: List<String>, destination: String, overwrite: Boolean = false): List<File> {
        val destDir = File(destination).apply { mkdirs() }
        require(destDir.isDirectory) { "Not a directory: $destination" }
        return sources.map { path ->
            val source = File(path).also { require(it.exists()) { "No such file: $path" } }
            val target = target(destDir, source, overwrite)
            if (overwrite && target.exists()) target.deleteRecursively()
            if (!source.renameTo(target)) {
                if (source.isDirectory) source.copyRecursively(target, overwrite) else source.copyTo(target, overwrite)
                check(source.deleteRecursively()) { "Copied ${source.path} but could not delete the original" }
            }
            target
        }
    }

    /** Delete files or directories (recursively); returns how many top-level items were deleted. */
    fun deleteFiles(paths: List<String>): Int = paths.count { path ->
        val file = File(path)
        require(file.exists()) { "No such file: $path" }
        check(file.deleteRecursively()) { "Could not delete $path" }
        true
    }

    /** Rename [source] to [newName] within its directory. */
    fun renameFile(source: String, newName: String): File {
        require(newName.isNotBlank() && !newName.contains('/') && newName != "." && newName != "..") { "Invalid name: $newName" }
        val file = File(source).also { require(it.exists()) { "No such file: $source" } }
        val renamed = File(file.parentFile, newName)
        require(!renamed.exists()) { "$newName already exists" }
        check(file.renameTo(renamed)) { "Could not rename $source" }
        return renamed
    }

    /** Create [path] and missing parents. */
    fun createDirectory(path: String): File {
        val dir = File(path)
        check(dir.isDirectory || dir.mkdirs()) { "Could not create $path" }
        return dir
    }

    // ========== Archive Operations ==========

    private fun requireZip(options: FileOperationOptions) {
        require(options.archiveFormat == ArchiveFormat.ZIP) { "Only ZIP archives are supported, not ${options.archiveFormat}" }
        require(options.password == null) { "Password-protected archives are not supported" }
    }

    /** Write a ZIP archive of [sources] (directories recursively) to [archivePath]. */
    fun createArchive(sources: List<String>, archivePath: String, options: FileOperationOptions = FileOperationOptions()): File {
        requireZip(options)
        val archive = File(archivePath)
        require(options.overwrite || !archive.exists()) { "$archivePath already exists" }
        archive.parentFile?.mkdirs()
        ZipOutputStream(archive.outputStream().buffered()).use { zip ->
            zip.setLevel(options.compressionLevel.coerceIn(0, 9))
            for (path in sources) {
                val root = File(path).also { require(it.exists()) { "No such file: $path" } }
                root.walkTopDown().forEach { file ->
                    if (file.canonicalPath == archive.canonicalPath) return@forEach
                    if (!options.includeHidden && file != root && file.isHidden) return@forEach
                    val name = root.name + file.relativeTo(root).path.let { if (it.isEmpty()) "" else "/$it" }
                    if (file.isDirectory) {
                        zip.putNextEntry(ZipEntry("$name/").apply { time = file.lastModified() })
                    } else {
                        zip.putNextEntry(ZipEntry(name).apply { time = file.lastModified() })
                        file.inputStream().use { it.copyTo(zip) }
                    }
                    zip.closeEntry()
                }
            }
        }
        return archive
    }

    /** Extract the ZIP archive at [archivePath] into [destination]; returns the extracted files. */
    fun extractArchive(archivePath: String, destination: String, options: FileOperationOptions = FileOperationOptions()): List<File> {
        requireZip(options)
        val archive = File(archivePath).also { require(it.isFile) { "No archive at $archivePath" } }
        val destDir = File(destination).apply { mkdirs() }
        val root = destDir.canonicalFile
        val extracted = mutableListOf<File>()
        ZipInputStream(archive.inputStream().buffered()).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                val out = File(root, ArchivePaths.safeEntryName(entry.name)).canonicalFile
                require(out.path.startsWith(root.path + File.separator)) { "Archive entry escapes the destination: ${entry.name}" }
                if (entry.isDirectory) {
                    out.mkdirs()
                } else {
                    require(options.overwrite || !out.exists()) { "${out.path} already exists" }
                    out.parentFile?.mkdirs()
                    out.outputStream().use { zip.copyTo(it) }
                    if (entry.time > 0) out.setLastModified(entry.time)
                    extracted += out
                }
            }
        }
        return extracted
    }

    // ========== Directory Operations ==========

    /**
     * List directory contents
     */
    fun listDirectory(
        path: String,
        recursive: Boolean = false,
        includeHidden: Boolean = false
    ): List<FileInfo> {
        val directory = File(path)
        if (!directory.exists() || !directory.isDirectory) {
            return emptyList()
        }

        return if (recursive) {
            directory.walkTopDown()
                .filter { includeHidden || !it.isHidden }
                .map { FileInfo.fromFile(it) }
                .toList()
        } else {
            directory.listFiles()
                ?.filter { includeHidden || !it.isHidden }
                ?.map { FileInfo.fromFile(it) }
                ?: emptyList()
        }
    }

    /**
     * Search for files
     */
    fun searchFiles(
        directory: String,
        pattern: String,
        recursive: Boolean = true,
        includeHidden: Boolean = false
    ): List<FileInfo> {
        val dir = File(directory)
        if (!dir.exists() || !dir.isDirectory) {
            return emptyList()
        }

        val regex = pattern
            .replace(".", "\\.")
            .replace("*", ".*")
            .replace("?", ".")
            .toRegex(RegexOption.IGNORE_CASE)

        return if (recursive) {
            dir.walkTopDown()
                .filter { file ->
                    (includeHidden || !file.isHidden) &&
                            regex.matches(file.name)
                }
                .map { FileInfo.fromFile(it) }
                .toList()
        } else {
            dir.listFiles()
                ?.filter { file ->
                    (includeHidden || !file.isHidden) &&
                            regex.matches(file.name)
                }
                ?.map { FileInfo.fromFile(it) }
                ?: emptyList()
        }
    }

    /**
     * Get file info
     */
    fun getFileInfo(path: String): FileInfo? {
        val file = File(path)
        return if (file.exists()) FileInfo.fromFile(file) else null
    }

    /**
     * Check if path exists
     */
    fun exists(path: String): Boolean = File(path).exists()

    /**
     * Get directory size
     */
    fun getDirectorySize(path: String): Long {
        val dir = File(path)
        return if (dir.isDirectory) {
            dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
        } else {
            dir.length()
        }
    }

    // ========== File Watching ==========

    /**
     * Watch directory for changes
     */
    fun watchDirectory(
        path: String,
        intervalMs: Long = 1000,
        recursive: Boolean = false
    ): Flow<FileChangeEvent> = flow {
        val directory = File(path)
        if (!directory.exists() || !directory.isDirectory) {
            throw IllegalArgumentException("Invalid directory: $path")
        }

        // Initial state
        val fileStates = mutableMapOf<String, Long>()

        fun scanDirectory(): Map<String, Long> {
            val files = if (recursive) {
                directory.walkTopDown().filter { it.isFile }
            } else {
                directory.listFiles()?.filter { it.isFile }?.asSequence() ?: emptySequence()
            }
            return files.associate { it.absolutePath to it.lastModified() }
        }

        // Initial scan
        fileStates.putAll(scanDirectory())

        while (true) {
            delay(intervalMs)

            val currentFiles = scanDirectory()

            // Check for new and modified files
            currentFiles.forEach { (path, modified) ->
                val previousModified = fileStates[path]
                when {
                    previousModified == null -> {
                        emit(FileChangeEvent(path, ChangeType.CREATED))
                    }
                    previousModified != modified -> {
                        emit(FileChangeEvent(path, ChangeType.MODIFIED))
                    }
                }
            }

            // Check for deleted files
            fileStates.keys
                .filter { it !in currentFiles }
                .forEach { path ->
                    emit(FileChangeEvent(path, ChangeType.DELETED))
                }

            // Update state
            fileStates.clear()
            fileStates.putAll(currentFiles)
        }
    }.flowOn(Dispatchers.IO)

    // ========== Synchronization ==========

    /**
     * Synchronize two folders
     */
    suspend fun syncFolders(
        source: String,
        destination: String,
        mode: SyncMode = SyncMode.MIRROR
    ): SyncReport = withContext(Dispatchers.IO) {
        val startTime = System.currentTimeMillis()
        var filesScanned = 0
        var filesCopied = 0
        var filesDeleted = 0
        var filesSkipped = 0
        val errors = mutableListOf<String>()

        try {
            val sourceDir = File(source)
            val destDir = File(destination)

            if (!sourceDir.exists() || !sourceDir.isDirectory) {
                return@withContext SyncReport(
                    success = false,
                    filesScanned = 0,
                    filesCopied = 0,
                    filesDeleted = 0,
                    filesSkipped = 0,
                    errors = listOf("Source directory does not exist: $source"),
                    durationMs = System.currentTimeMillis() - startTime
                )
            }

            destDir.mkdirs()

            // Get all files from source
            val sourceFiles = sourceDir.walkTopDown()
                .filter { it.isFile }
                .toList()

            filesScanned = sourceFiles.size

            // Copy/update files
            for (sourceFile in sourceFiles) {
                val relativePath = sourceFile.relativeTo(sourceDir).path
                val destFile = File(destDir, relativePath)

                try {
                    val shouldCopy = when (mode) {
                        SyncMode.MIRROR, SyncMode.BACKUP -> {
                            !destFile.exists() ||
                                    sourceFile.lastModified() > destFile.lastModified()
                        }
                        SyncMode.TWO_WAY -> {
                            !destFile.exists() ||
                                    sourceFile.lastModified() > destFile.lastModified()
                        }
                        SyncMode.UPDATE -> {
                            destFile.exists() &&
                                    sourceFile.lastModified() > destFile.lastModified()
                        }
                    }

                    if (shouldCopy) {
                        destFile.parentFile?.mkdirs()
                        sourceFile.copyTo(destFile, overwrite = true)
                        destFile.setLastModified(sourceFile.lastModified())
                        filesCopied++
                    } else {
                        filesSkipped++
                    }
                } catch (e: Exception) {
                    errors.add("Failed to copy ${sourceFile.path}: ${e.message}")
                }
            }

            // Two-way: files only in, or newer in, the destination flow back to the source
            if (mode == SyncMode.TWO_WAY) {
                for (destFile in destDir.walkTopDown().filter { it.isFile }.toList()) {
                    val sourceFile = File(sourceDir, destFile.relativeTo(destDir).path)
                    if (!sourceFile.exists() || destFile.lastModified() > sourceFile.lastModified()) {
                        try {
                            sourceFile.parentFile?.mkdirs()
                            destFile.copyTo(sourceFile, overwrite = true)
                            sourceFile.setLastModified(destFile.lastModified())
                            filesCopied++
                        } catch (e: Exception) {
                            errors.add("Failed to copy ${destFile.path}: ${e.message}")
                        }
                    }
                }
            }

            // For mirror mode, delete files not in source
            if (mode == SyncMode.MIRROR) {
                val destFiles = destDir.walkTopDown()
                    .filter { it.isFile }
                    .toList()

                for (destFile in destFiles) {
                    val relativePath = destFile.relativeTo(destDir).path
                    val sourceFile = File(sourceDir, relativePath)

                    if (!sourceFile.exists()) {
                        try {
                            check(destFile.delete()) { "delete refused" }
                            filesDeleted++
                        } catch (e: Exception) {
                            errors.add("Failed to delete ${destFile.path}: ${e.message}")
                        }
                    }
                }
            }

        } catch (e: Exception) {
            errors.add("Sync error: ${e.message}")
        }

        SyncReport(
            success = errors.isEmpty(),
            filesScanned = filesScanned,
            filesCopied = filesCopied,
            filesDeleted = filesDeleted,
            filesSkipped = filesSkipped,
            errors = errors,
            durationMs = System.currentTimeMillis() - startTime
        )
    }

    // ========== Common directories ==========

    /**
     * Common directories. On Android 13+ the public directories are only listable through
     * MediaStore or a folder the user picked ([addTree]); [File] access works for the app's own
     * directories.
     */
    object Paths {
        val downloads: String get() = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS).absolutePath
        val documents: String get() = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS).absolutePath
        val pictures: String get() = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES).absolutePath
        val music: String get() = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC).absolutePath
        val movies: String get() = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES).absolutePath
        val dcim: String get() = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM).absolutePath
        val external: String get() = Environment.getExternalStorageDirectory().absolutePath
    }

    /** The app's own external files directory (always accessible), or its internal one. */
    val appStorage: File get() = context.getExternalFilesDir(null) ?: context.filesDir

    // ========== Convenience Methods ==========

    /** Copy one file or directory into [destination]. */
    suspend fun copy(source: String, destination: String): Result<String> =
        executeOperation(FileOperation(OperationType.COPY, listOf(source), destination))

    /** Move one file or directory into [destination]. */
    suspend fun move(source: String, destination: String): Result<String> =
        executeOperation(FileOperation(OperationType.MOVE, listOf(source), destination))

    /** Delete one file or directory. */
    suspend fun delete(path: String): Result<String> =
        executeOperation(FileOperation(OperationType.DELETE, listOf(path)))

    /** ZIP [sources] into [archivePath]. */
    suspend fun zip(sources: List<String>, archivePath: String): Result<String> =
        executeOperation(FileOperation(OperationType.ARCHIVE, sources, archivePath))

    /** Extract the ZIP at [archivePath] into [destination]. */
    suspend fun unzip(archivePath: String, destination: String): Result<String> =
        executeOperation(FileOperation(OperationType.EXTRACT, listOf(archivePath), destination))

    /**
     * Find files by extension
     */
    fun findByExtension(directory: String, extension: String): List<FileInfo> {
        return searchFiles(directory, "*.$extension")
    }

    /**
     * Get all images
     */
    fun findImages(directory: String = Paths.pictures): List<FileInfo> {
        val extensions = listOf("jpg", "jpeg", "png", "gif", "webp", "bmp")
        return extensions.flatMap { findByExtension(directory, it) }
    }

    /**
     * Get all documents
     */
    fun findDocuments(directory: String = Paths.documents): List<FileInfo> {
        val extensions = listOf("pdf", "doc", "docx", "txt", "xls", "xlsx", "ppt", "pptx")
        return extensions.flatMap { findByExtension(directory, it) }
    }

    /**
     * Get all videos
     */
    fun findVideos(directory: String = Paths.movies): List<FileInfo> {
        val extensions = listOf("mp4", "mkv", "avi", "mov", "wmv", "flv", "webm")
        return extensions.flatMap { findByExtension(directory, it) }
    }

    // ========== Storage Access Framework trees ==========

    /** Operations on user-picked folders (and any other [DocumentFile]). */
    val documents: DocumentTreeOperations by lazy { DocumentTreeOperations(context.contentResolver) }

    /**
     * Remember the folder the user picked (`ACTION_OPEN_DOCUMENT_TREE` result) and keep read/write
     * access to it across restarts.
     */
    fun addTree(treeUri: Uri) {
        context.contentResolver.takePersistableUriPermission(
            treeUri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        )
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val trees = prefs.getStringSet(PREF_TREES, emptySet()).orEmpty() + treeUri.toString()
        prefs.edit().putStringSet(PREF_TREES, trees).apply()
    }

    /** Forget a picked folder and release its permission. */
    fun removeTree(treeUri: Uri) {
        runCatching {
            context.contentResolver.releasePersistableUriPermission(
                treeUri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
        }
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs.edit().putStringSet(PREF_TREES, prefs.getStringSet(PREF_TREES, emptySet()).orEmpty() - treeUri.toString()).apply()
    }

    /** Folders the user picked whose permission is still held. */
    fun trees(): List<Uri> {
        val held = context.contentResolver.persistedUriPermissions.filter { it.isWritePermission }.map { it.uri.toString() }.toSet()
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getStringSet(PREF_TREES, emptySet()).orEmpty()
            .filter { it in held }.map(Uri::parse)
    }

    /** The picked folder [treeUri] as a [DocumentFile]. */
    fun treeDocument(treeUri: Uri): DocumentFile =
        DocumentFile.fromTreeUri(context, treeUri) ?: throw IllegalArgumentException("Not a document tree: $treeUri")

    // ========== Storage statistics ==========

    /**
     * Get storage stats
     */
    fun getStorageStats(path: String = Paths.external): StorageStats {
        val file = File(path)
        return StorageStats(
            totalSpace = file.totalSpace,
            freeSpace = file.freeSpace,
            usedSpace = file.totalSpace - file.freeSpace
        )
    }

    data class StorageStats(
        val totalSpace: Long,
        val freeSpace: Long,
        val usedSpace: Long
    ) {
        val usedPercent: Float get() = (usedSpace.toFloat() / totalSpace) * 100

        fun formatSize(bytes: Long): String {
            return when {
                bytes >= 1_000_000_000 -> "%.2f GB".format(bytes / 1_000_000_000.0)
                bytes >= 1_000_000 -> "%.2f MB".format(bytes / 1_000_000.0)
                bytes >= 1_000 -> "%.2f KB".format(bytes / 1_000.0)
                else -> "$bytes B"
            }
        }

        override fun toString(): String = buildString {
            appendLine("Total: ${formatSize(totalSpace)}")
            appendLine("Used: ${formatSize(usedSpace)} (${usedPercent.toInt()}%)")
            appendLine("Free: ${formatSize(freeSpace)}")
        }
    }
}
