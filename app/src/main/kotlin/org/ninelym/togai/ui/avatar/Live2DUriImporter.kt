package org.ninelym.togai.ui.avatar

import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import org.ninelym.animation.ImportedLive2DModel
import org.ninelym.animation.Live2DFormatException
import org.ninelym.animation.Live2DModelLibrary
import java.io.File
import java.util.UUID

/**
 * Imports Live2D models the user picked with the system file picker into [library]: a `.zip`
 * document, or a folder (document tree) that is first copied into the app's cache.
 */
class Live2DUriImporter(private val context: Context, private val library: Live2DModelLibrary) {

    /** Imports the `.zip` document [uri]. */
    fun importZip(uri: Uri): Result<ImportedLive2DModel> {
        val name = DocumentFile.fromSingleUri(context, uri)?.name ?: "the selected file"
        val input = runCatching { context.contentResolver.openInputStream(uri) }.getOrNull()
            ?: return Result.failure(Live2DFormatException("$name cannot be opened"))
        return input.use { library.importZip(it, name) }
    }

    /** Imports the folder (document tree) [treeUri]. */
    fun importFolder(treeUri: Uri): Result<ImportedLive2DModel> {
        val root = DocumentFile.fromTreeUri(context, treeUri)
            ?: return Result.failure(Live2DFormatException("The selected folder cannot be opened"))
        val name = root.name ?: "the selected folder"
        val staging = File(context.cacheDir, "live2d-import-${UUID.randomUUID()}")
        return try {
            runCatching { copyTree(root, staging, depth = 0) }.getOrElse { return Result.failure(it) }
            library.importDirectory(staging, name)
        } finally {
            staging.deleteRecursively()
        }
    }

    private fun copyTree(dir: DocumentFile, target: File, depth: Int) {
        if (depth > Live2DModelLibrary.MAX_DEPTH + 2) return
        target.mkdirs()
        for (child in dir.listFiles()) {
            val childName = child.name ?: continue
            if (childName.contains('/') || childName == ".." || childName == ".") continue
            val out = File(target, childName)
            if (child.isDirectory) {
                copyTree(child, out, depth + 1)
            } else if (child.isFile) {
                val input = context.contentResolver.openInputStream(child.uri)
                    ?: throw Live2DFormatException("$childName cannot be read")
                input.use { src -> out.outputStream().use { src.copyTo(it) } }
            }
        }
    }
}
