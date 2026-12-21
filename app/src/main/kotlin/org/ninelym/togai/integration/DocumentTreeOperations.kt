package org.ninelym.togai.integration

import android.content.ContentResolver
import android.net.Uri
import android.webkit.MimeTypeMap
import androidx.documentfile.provider.DocumentFile
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/** Validation of archive entry names. */
object ArchivePaths {
    /**
     * [name] as a relative path with `/` separators. Throws [IllegalArgumentException] for
     * absolute names and names containing `..` segments (zip-slip).
     */
    fun safeEntryName(name: String): String {
        val normalized = name.replace('\\', '/')
        require(!normalized.startsWith("/")) { "Absolute path in archive: $name" }
        val parts = normalized.split('/').filter { it.isNotEmpty() && it != "." }
        require(parts.none { it == ".." }) { "Archive entry escapes the destination: $name" }
        require(parts.isNotEmpty()) { "Empty archive entry name" }
        return parts.joinToString("/")
    }
}

/**
 * File operations on Storage Access Framework documents: folders the user picked with the system
 * folder picker (`DocumentFile.fromTreeUri`) or any other [DocumentFile].
 */
class DocumentTreeOperations(
    private val openInput: (Uri) -> InputStream?,
    private val openOutput: (Uri) -> OutputStream?
) {
    /** Operations reading and writing documents through [resolver]. */
    constructor(resolver: ContentResolver) : this({ resolver.openInputStream(it) }, { resolver.openOutputStream(it, "wt") })

    /** One child of a document folder. */
    data class Entry(
        val name: String,
        val isDirectory: Boolean,
        val size: Long,
        val lastModified: Long,
        val document: DocumentFile
    )

    /** Children of [folder] (recursively when [recursive]), names relative to [folder]. */
    fun list(folder: DocumentFile, recursive: Boolean = false): List<Entry> {
        require(folder.isDirectory) { "Not a folder: ${folder.uri}" }
        val out = mutableListOf<Entry>()
        fun walk(dir: DocumentFile, prefix: String) {
            for (child in dir.listFiles()) {
                val name = prefix + (child.name ?: continue)
                out += Entry(name, child.isDirectory, child.length(), child.lastModified(), child)
                if (recursive && child.isDirectory) walk(child, "$name/")
            }
        }
        walk(folder, "")
        return out
    }

    private fun mimeOf(name: String) =
        MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase())
            ?: "application/octet-stream"

    private fun childDirectory(parent: DocumentFile, name: String): DocumentFile {
        parent.findFile(name)?.let {
            require(it.isDirectory) { "$name exists and is not a folder" }
            return it
        }
        return parent.createDirectory(name) ?: throw IllegalStateException("Could not create folder $name")
    }

    private fun newFile(parent: DocumentFile, name: String, overwrite: Boolean): DocumentFile {
        parent.findFile(name)?.let { existing ->
            require(overwrite) { "$name already exists (overwrite not allowed)" }
            check(existing.delete()) { "Could not replace $name" }
        }
        return parent.createFile(mimeOf(name), name) ?: throw IllegalStateException("Could not create $name")
    }

    private fun write(target: DocumentFile, copy: (java.io.OutputStream) -> Unit) {
        val out = openOutput(target.uri) ?: throw IllegalStateException("Cannot write ${target.uri}")
        out.use(copy)
    }

    /**
     * Copy a local file or directory (recursively) into [folder]. Returns the number of files
     * written.
     */
    fun copyInto(source: File, folder: DocumentFile, overwrite: Boolean = false): Int {
        require(source.exists()) { "No such file: ${source.path}" }
        return if (source.isDirectory) {
            val dir = childDirectory(folder, source.name)
            source.listFiles().orEmpty().sumOf { copyInto(it, dir, overwrite) }
        } else {
            val target = newFile(folder, source.name, overwrite)
            write(target) { out -> source.inputStream().use { it.copyTo(out) } }
            1
        }
    }

    /**
     * Copy a document (file or folder, recursively) into the local directory [destination].
     * Returns the number of files written.
     */
    fun copyOut(document: DocumentFile, destination: File, overwrite: Boolean = false): Int {
        val name = document.name ?: throw IllegalArgumentException("Document has no name: ${document.uri}")
        val target = File(destination, ArchivePaths.safeEntryName(name))
        return if (document.isDirectory) {
            target.mkdirs()
            document.listFiles().sumOf { copyOut(it, target, overwrite) }
        } else {
            require(overwrite || !target.exists()) { "${target.path} already exists" }
            target.parentFile?.mkdirs()
            val input = openInput(document.uri) ?: throw IllegalStateException("Cannot read ${document.uri}")
            input.use { inp -> target.outputStream().use { inp.copyTo(it) } }
            1
        }
    }

    /** Write a ZIP of everything in [folder] to [archive]. Returns the number of files zipped. */
    fun zip(folder: DocumentFile, archive: File): Int {
        var count = 0
        archive.parentFile?.mkdirs()
        ZipOutputStream(archive.outputStream().buffered()).use { zip ->
            for (entry in list(folder, recursive = true)) {
                if (entry.isDirectory) {
                    zip.putNextEntry(ZipEntry("${entry.name}/"))
                } else {
                    zip.putNextEntry(ZipEntry(entry.name).apply { time = entry.lastModified })
                    val input = openInput(entry.document.uri) ?: throw IllegalStateException("Cannot read ${entry.name}")
                    input.use { it.copyTo(zip) }
                    count++
                }
                zip.closeEntry()
            }
        }
        return count
    }

    /** Extract the ZIP [archive] into [folder]. Returns the number of files written. */
    fun unzip(archive: File, folder: DocumentFile, overwrite: Boolean = false): Int {
        var count = 0
        ZipInputStream(archive.inputStream().buffered()).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                val parts = ArchivePaths.safeEntryName(entry.name).split('/')
                val dirParts = if (entry.isDirectory) parts else parts.dropLast(1)
                val dir = dirParts.fold(folder) { parent, name -> childDirectory(parent, name) }
                if (!entry.isDirectory) {
                    val target = newFile(dir, parts.last(), overwrite)
                    write(target) { out -> zip.copyTo(out) }
                    count++
                }
            }
        }
        return count
    }

    /**
     * Make [folder] mirror (MIRROR), receive new/changed files from (BACKUP), or update existing
     * files from (UPDATE) the local directory [source]. TWO_WAY is not supported for document
     * folders (their modification times cannot be set) and fails.
     */
    fun syncInto(source: File, folder: DocumentFile, mode: TotalCommanderService.SyncMode): TotalCommanderService.SyncReport {
        require(mode != TotalCommanderService.SyncMode.TWO_WAY) { "Two-way sync is not supported for picked folders" }
        require(source.isDirectory) { "Not a directory: ${source.path}" }
        val start = System.currentTimeMillis()
        var scanned = 0; var copied = 0; var deleted = 0; var skipped = 0
        val errors = mutableListOf<String>()
        fun sync(dir: File, target: DocumentFile) {
            val existing = target.listFiles().associateBy { it.name }
            for (file in dir.listFiles().orEmpty()) {
                try {
                    if (file.isDirectory) {
                        sync(file, childDirectory(target, file.name))
                        continue
                    }
                    scanned++
                    val current = existing[file.name]
                    val copy = when (mode) {
                        TotalCommanderService.SyncMode.UPDATE -> current != null && file.lastModified() > current.lastModified()
                        else -> current == null || file.lastModified() > current.lastModified() || file.length() != current.length()
                    }
                    if (copy) {
                        val out = newFile(target, file.name, overwrite = true)
                        write(out) { o -> file.inputStream().use { it.copyTo(o) } }
                        copied++
                    } else {
                        skipped++
                    }
                } catch (e: Exception) {
                    errors += "${file.path}: ${e.message}"
                }
            }
            if (mode == TotalCommanderService.SyncMode.MIRROR) {
                val names = dir.listFiles().orEmpty().map { it.name }.toSet()
                existing.values.filter { it.name !in names }.forEach { extra ->
                    if (extra.delete()) deleted++ else errors += "Could not delete ${extra.name}"
                }
            }
        }
        sync(source, folder)
        return TotalCommanderService.SyncReport(errors.isEmpty(), scanned, copied, deleted, skipped, errors, System.currentTimeMillis() - start)
    }
}
